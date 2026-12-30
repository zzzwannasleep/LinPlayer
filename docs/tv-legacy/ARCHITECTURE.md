# 总体架构与工程规范 (`ARCHITECTURE.md`)

---

## 1. 为什么采用独立根目录工程 (`apps/android-tv-legacy/`)

现有 `apps/android/` 的构建配置与低版本 TV 目标存在结构性冲突：

| 维度 | 现有 `apps/android/` | 新建 `apps/android-tv-legacy/` |
| :--- | :--- | :--- |
| **AGP / Kotlin** | AGP 9.4.0 + Kotlin 2.4.10 | AGP 8.7.x + Kotlin 2.0.21（API 21 生态最稳） |
| **SDK 基线** | `minSdk = 24`, `compileSdk = 37` | `minSdk = 21`, `compileSdk = 35`, `targetSdk = 35` |
| **UI 体系** | Jetpack Compose + `tv-material` + `haze` | 原生 XML + `ViewBinding` + `Leanback GridView` |
| **共享模块** | `:shared` 强绑定 Compose / Material3 / Coil 3 | 独立轻量 `core-bridge` 包，零 Compose 依赖 |

**结论**：将 `apps/android-tv-legacy/` 作为与 `apps/android/`、`apps/windows-slint/` 平级的独立 Gradle 工程，可以：
1. 零风险隔离——不破坏现有 Mobile / TV (Android 7+) 的编译、单测与 CI；
2. 自由锁定对 Android 5.0 (API 21) 最友好的 AndroidX / Media3 / Glide 版本；
3. 依然通过相对路径直接消费仓库唯一的 `core/` 与 `bindings/kotlin/Commands.g.kt`。

---

## 2. 模块与包目录规划

```text
apps/android-tv-legacy/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle.properties
├── gradle/wrapper/
└── app/
    ├── build.gradle.kts
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── jniLibs/
        │   ├── armeabi-v7a/             # 构建脚本产出的 liblpcore.so + libmpv 系列 .so
        │   └── arm64-v8a/               # 可选 64 位分包
        ├── res/
        │   ├── drawable/                # 焦点边框 selector、纯色圆角背景、矢量图标
        │   ├── layout/                  # Activity / Fragment / ItemCard / Dialog XML
        │   ├── values/                  # colors / dimens / styles / themes（960x540dp B档）
        │   └── anim/                    # 极简淡入淡出动画（仅 120ms）
        └── kotlin/
            └── xyz/linplayer/
                ├── app/core/            # ★ 严格锁定包名：JNI 桥接层
                │   ├── Native.kt        # 对接 Java_xyz_linplayer_app_core_Native_*
                │   ├── CorePort.kt      # 核心调用接口
                │   ├── CoreClient.kt    # 单例事件循环 + 命令派发
                │   ├── Logs.kt          # 统一日志脱敏
                │   └── KeystoreMasterKeyHelper.kt # API 21 兼容密钥（Android 5 回退方案）
                └── tvlegacy/
                    ├── TvLegacyApp.kt   # Application：Core 初始化、Glide 内存限制、代理桥接
                    ├── TvLegacyActivity.kt # 单 Activity 宿主：导航轨 + Fragment 容器 + 全局按键
                    ├── data/            # Models / AppState / PageCache / UiPrefs
                    ├── nav/             # TvRoute / TvNavBackStack / FocusMemory
                    ├── ui/
                    │   ├── common/      # BaseFragment / PosterCardAdapter / FocusFrame / Dialogs
                    │   ├── home/        # 首页 + 静态头图横幅 + 横向行
                    │   ├── library/     # 媒体库 / 筛选列表 / 发现 / UHD
                    │   ├── detail/      # 影视详情 / 剧集 / 演职员
                    │   ├── search/      # 搜索 + 扫码输字接收
                    │   ├── local/       # 本机目录 / 海报墙 / 刮削 / 未匹配
                    │   ├── source/      # 网盘 / 多数据源分类与详情
                    │   ├── servers/     # 启动引导 / 服务器列表 / 线路管理 / 添加服务器
                    │   ├── collections/ # 收藏 / 历史 / 下载管理
                    │   └── settings/    # 双栏设置中心 / Mihomo / 在线字幕 / WebDAV / 同步 / 关于
                    ├── player/          # PlayerFragment / ExoPlayerWrapper / MpvSurfaceView /
                    │                    # LibassOverlayView / DanmakuView / ExternalPlayerLauncher
                    └── plugin/          # PluginHost / NativePluginRenderer（精简原生渲染）
```

---

## 3. 与现有后端的契约与复用边界

### 3.1 `Commands.g.kt` 自动同步（零手写协议）

在 `apps/android-tv-legacy/app/build.gradle.kts` 中复用与 [apps/android/shared/build.gradle.kts](../../apps/android/shared/build.gradle.kts) 相同的 Gradle 拷贝任务：

- 源文件：`../../../bindings/kotlin/Commands.g.kt`
- 目标目录：`layout.buildDirectory.dir("generated/bindings")`
- 加入 `android.sourceSets["main"].java.srcDir(bindingsDir)`（或 `kotlin.srcDir`）
- 每次 `scripts/gen-bindings.py` 更新跨端命令后，低版本 TV 端编译即自动获得最新强类型命令封装。

### 3.2 JNI 符号硬性约束

`liblpcore.so` 导出的全部 17 个 JNI 符号均绑定在 `xyz.linplayer.app.core.Native` 类名下：
- 核心通道：`abiVersion`, `init`, `call`, `cancel`, `nextEvent`, `shutdown`, `setSurface`
- 字幕通道：`assOpen`, `assOpenFile`, `assChunk`, `assSetSize`, `assSetStyle`, `assChanged`, `assRender`, `assClose`, `assVersion`, `assAddFont`

因此 **`apps/android-tv-legacy` 中 `Native.kt` 必须保留 `package xyz.linplayer.app.core` 与完全一致的方法签名**，不得改名或移动包路径。

### 3.3 从 `apps/android/shared` 复用的非 UI 资产清单

以下文件不含 Compose 依赖（或仅需极少量剥离），可直接移植到 `apps/android-tv-legacy` 并适配 API 21：

| 源文件（位于 `apps/android/shared`） | 移植说明 |
| :--- | :--- |
| `core/Native.kt`, `core/CorePort.kt`, `core/CoreClient.kt`, `core/Logs.kt` | 原样复用 |
| `core/KeystoreMasterKeyHelper.kt` | **需适配 API 21–22**：`KeyGenParameterSpec` 仅在 API 23+ 可用；API 21–22 回退使用 `KeyPairGeneratorSpec` (RSA) 包裹 AES 密钥或应用私有目录 0600 权限密钥 |
| `data/Models.kt`, `data/PageCache.kt`, `data/UiPrefs.kt` | 去除 Compose `mutableStateOf`，改用标准 Kotlin `StateFlow` / `LiveData` 或普通数据类 |
| `net/AppProxyBridge.kt` | 原样复用（对接 Mihomo / 系统代理） |
| `player/ExoEventBridge.kt` | 原样复用 |
| `ui/player/Libass.kt`, `ui/player/MkvFonts.kt` | 原样复用 |
| `ui/player/DanmakuAtlas.kt`, `ui/player/DanmakuRetainer.kt`, `ui/player/DanmakuStyle.kt` | 复用排版与碰撞检测算法；渲染层从 Compose `Canvas` 改为原生 `android.graphics.Canvas` |
| `ui/player/Progress.kt`, `ui/player/SubStyle.kt` | 剥离 Compose `Color/Dp`，改用 `Int` ARGB 与 `px/dp` 工具 |
| `apps/android/tv/.../mihomo/*` | 复用 `MihomoApi.kt`、`MihomoConfigPatcher.kt`、`MihomoManager.kt`、`MihomoLanReceiver.kt` |
| `apps/android/tv/.../TvCompanionTextBus.kt` | 原样复用（手机扫码输入同步） |

---

## 4. 依赖清单（API 21 友好基线）

> 所有依赖均需确认 `minSdk <= 21`；严禁引入 Compose、Material3-Expressive、Haze、Coil 3 等高开销库。

| 类别 | 推荐依赖 | 选型理由 |
| :--- | :--- | :--- |
| **基础兼容** | `androidx.core:core-ktx`、`androidx.appcompat:appcompat`、`androidx.fragment:fragment-ktx` | API 21 全兼容，Fragment 轻量切换 |
| **TV 布局** | `androidx.leanback:leanback`（仅使用 `VerticalGridView` / `HorizontalGridView`）、`androidx.recyclerview:recyclerview`、`androidx.constraintlayout:constraintlayout` | 成熟 D-Pad 焦点对齐与回收机制 |
| **生命周期与协程** | `androidx.lifecycle:lifecycle-runtime-ktx`、`androidx.lifecycle:lifecycle-viewmodel-ktx`、`org.jetbrains.kotlinx:kotlinx-coroutines-android` | 清晰管理异步请求与取消 |
| **序列化与网络** | `org.jetbrains.kotlinx:kotlinx-serialization-json`、`com.squareup.okhttp3:okhttp:4.12.x` | 对接 `Commands.g.kt`；OkHttp 4.12 原生支持 API 21+ |
| **图片加载** | `com.github.bumptech.glide:glide:4.16.x` + `okhttp3-integration` | 老设备 Bitmap 复用池最稳，支持 `RGB_565` 与严格尺寸裁剪 |
| **视频播放** | `androidx.media3:media3-exoplayer`（锁定支持 `minSdk 21` 的稳定版，如 `1.5.x` / `1.6.x`）+ `media3-datasource-okhttp` + FFmpeg 音频软解扩展（`jellyfin-androidx-media3-ffmpeg-decoder` 或自编 `media3-decoder-ffmpeg`） | 硬件解码视频 + 软解 AC3/EAC3/DTS/TrueHD 音频 |
| **二维码** | `com.google.zxing:core:3.5.3` | 服务器添加/手机扫码遥控生成二维码 |
| **Java 8+ 脱糖** | `com.android.tools:desugar_jdk_libs:2.1.x` | 让 `java.time`、`Optional` 等 API 在 Android 5–7 安全运行 |

---

## 5. 包名与共存策略

- **ApplicationId**：`xyz.linplayer.app.tvlegacy`（Debug 版后缀 `.debug`）
  - 允许与现有新版 TV 端（`xyz.linplayer.app`）在同一台设备上**并存安装对比测试**，互不覆盖。
- **版本号公式**：沿用仓库统一的 `LP_VERSION` / `LP_VERSION_CODE` 规则（参考 [../APP-UPDATE-SPEC.md](../APP-UPDATE-SPEC.md)），便于发版流水线统一管理。
- **R8 混淆与资源压缩**：Release 默认开启 `isMinifyEnabled = true`、`isShrinkResources = true`，配合 `useLegacyPackaging = true` 压缩 `.so`，将单 ABI（`armeabi-v7a`）APK 控制在 **35–45 MB** 以内。
