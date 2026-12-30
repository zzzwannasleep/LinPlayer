# 底层工具链与 API 21 构建规格 (`NATIVE-BUILD.md`)

> 本文规范如何复用同一份 `core/` 与 `libmpv` 为 **Android 5.0 (API 21)** 编出稳定可加载的 `.so` 产物，并建立 Phase 0 门禁避免「编译通过、装到老盒子闪退」。

---

## 1. 工具链兼容性基线

| 组件 | 仓库现状 | API 21 适配要求 |
| :--- | :--- | :--- |
| **Android NDK** | `r28c` (`28.2.13676358`，见 [scripts/toolchain.env](../../scripts/toolchain.env)) | **无需降级 NDK**：NDK r28c 最低原生支持 **API 21**，直接复用同一套工具链与 `libc++_shared.so` |
| **Go Core (`liblpcore.so`)** | `LP_ANDROID_MIN_API` 默认 `24`（见 [scripts/build-core-android.sh](../../scripts/build-core-android.sh)） | 构建时传入 `LP_ANDROID_MIN_API=21`，使用 `armv7a-linux-androideabi21-clang` / `aarch64-linux-android21-clang` |
| **`libmpv.so` + FFmpeg** | 由 `.github/workflows/libmpv-android.yml` 编译并发布为 Release `libmpv-android-<n>` | 确认或显式指定 `mpv-android` 编译时的 Android API Level 为 **21**，并校验所有 `.so` 不引用 API 22+ 专属 libc 符号 |
| **目标 ABI** | TV 端默认 `armeabi-v7a` | **主推 `armeabi-v7a`**（覆盖 Android 5–7 绝大多数 32 位盒子且兼容 64 位盒子），可选输出 `arm64-v8a` 分包 |

---

## 2. `scripts/build-core-android.sh` 轻量改造方案

为了不破坏现有 `apps/android/shared/src/main/jniLibs/` 构建流程，仅需给 [scripts/build-core-android.sh](../../scripts/build-core-android.sh) 增加一个可选输出根目录环境变量 `LP_ANDROID_JNILIBS_ROOT`：

```bash
# 默认保持现有行为（输出到 apps/android/shared/src/main/jniLibs）
JNILIBS_ROOT="${LP_ANDROID_JNILIBS_ROOT:-$ROOT/apps/android/shared/src/main/jniLibs}"
OUT="$JNILIBS_ROOT/$abi"
```

低版本 TV 端构建命令：

```bash
# 1. 拉取（或使用 API 21 编译的）libmpv
bash scripts/fetch-libmpv-android.sh armeabi-v7a

# 2. 编译 API 21 版 liblpcore.so 并连同 libmpv 系列 .so 输出到 tv-legacy
LP_ANDROID_MIN_API=21 \
LP_ANDROID_JNILIBS_ROOT="$PWD/apps/android-tv-legacy/app/src/main/jniLibs" \
bash scripts/build-core-android.sh armeabi-v7a
```

> **重要**：如果选择把 `LP_NO_MIHOMO=1` 作为精简变体，脚本已原生支持 `-tags no_mihomo`；但标准全功能版**保留 Mihomo 内核**。

---

## 3. `libmpv.so` 的 API 21 核查与构建门禁

Android 5.0 的动态链接器（`bionic`）比 Android 7+ 严格得多，常见的隐藏炸弹有两类：

### 3.1 缺失高版本 libc 符号（`cannot locate symbol ...`）
若 `libmpv.so` 或其依赖的 `libavcodec.so`、`libc++_shared.so` 在链接时使用了 API 24+ 头文件，某些函数（如 `fseeko` 64-bit 变体、`getrandom`、`pthread_condattr_setclock`、`stdin/stdout` 宏差异等）会在 Android 5.0 加载时直接触发 `UnsatisfiedLinkError`。

**门禁检查方法（构建脚本与 CI 必跑）**：
1. 在 `.github/workflows/libmpv-android.yml` 中检查 `mpv-android/buildscripts/include/path.sh` 的 `android_api` 默认值；若高于 21，显式 patch 为 `21`。
2. 对产出的 `liblpcore.so`、`libmpv.so`、`libav*.so`、`libsw*.so`、`libc++_shared.so` 执行 `llvm-readelf -d` 与 `llvm-nm -D -u` 检查：
   - 不应出现 `DT_RUNPATH` / `DT_RPATH` 异常；
   - 不应引用 API 22+ 才引入的符号（如 `getrandom`、`aligned_alloc`、`fgetpos64` 等）。
3. **Android 5.0 (API 21) `DT_NEEDED` 加载顺序陷阱**：
   - Android 5.0 / 5.1 的系统 `linker` 在 `System.loadLibrary("lpcore")` 时，**有时不会自动按深度依赖顺序提前解析同目录下的非系统共享库**（如 `libc++_shared.so`、`libavutil.so`、`libavcodec.so`、`libmpv.so`）。
   - **硬性规定**：在 `Native.kt` 的 `init` 块中，必须按依赖自底向上显式 `System.loadLibrary(...)`：
     1. `c++_shared`
     2. `avutil` → `swresample` → `swscale` → `avcodec` → `avformat` → `avfilter`（按实际打包的动态库清单，存在即加载）
     3. `mpv`
     4. `lpcore`

### 3.2 `arm64-v8a` 16KB 页对齐兼容性
若同时提供 `arm64-v8a` 分包，保留现有 `-Wl,-z,max-page-size=16384` 参数；该参数完全向下兼容 Android 5.0 的 4KB 页设备，无副作用。

---

## 4. TLS 1.2 与证书链兼容性（Android 5.0–7.0 专项）

虽然 Go Core 内部使用 Go 标准库 `crypto/tls`（自带现代 TLS 1.2/1.3 与根证书校验，**不受老系统 OpenSSL 拖累**），但前端仍有两处走 Java/Android 网络栈：
1. **ExoPlayer (Media3)** 播放 HTTPS 直链
2. **Glide** 加载 Emby / TMDB / 网盘海报

**统一解法**：
- ExoPlayer 与 Glide **全部绑定同一个 `OkHttpClient`**（`OkHttp 4.12.x` + `media3-datasource-okhttp` + `glide-okhttp3-integration`），并配置 `ConnectionSpec.MODERN_TLS` + `COMPATIBLE_TLS`。
- Android 5.0 默认已启用 TLS 1.2，但部分魔改国产电视固件缺失 Let's Encrypt 新根证书（ISRG Root X1）：
  - 优先让海报与元数据走 Go Core 代理或本地图片缓存（`imgcache`），彻底绕开老系统根证书过期问题；
  - 对直连 Emby 的播放流，支持在设置中复用核心层的「忽略自签/不受信任证书」选项（对应 `OkHttpClient` 信任管理器开关，仅在用户显式开启时生效）。

---

## 5. Phase 0 验证清单（写任何业务 UI 前必须通过）

在启动 Phase 1 UI 开发前，必须在一台 **Android 5.0 (API 21) 或 5.1 (API 22) 模拟器/真机（`armeabi-v7a`）** 上通过以下 5 项冒烟验证：

- [ ] 显式顺序 `System.loadLibrary` 成功加载 `libc++_shared` → FFmpeg → `libmpv` → `liblpcore`，无 `UnsatisfiedLinkError`
- [ ] `Native.abiVersion()` 返回预期版本号
- [ ] `Native.init(...)` 成功启动 Go Core，不发生 SIGSEGV / SIGSYS
- [ ] 调通一次 `system.info` 与一次真实 Emby HTTPS 登录请求
- [ ] `SurfaceView` 绑定 `Native.setSurface(...)` 并用 `libmpv` 与 `ExoPlayer` 分别成功播放一段 H.264 + AC3 测试片源且正常退出不崩溃
