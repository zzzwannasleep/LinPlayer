# 分阶段实施计划与验收门禁 (`ROADMAP.md`)

> 本路线图坚持 **「先通底层、再建闭环、后补全功能、最后低端机压测」** 的推进原则，确保每个阶段都有可编译、可上机实测的里程碑，避免堆积大量未验证代码。

---

## Phase 0：API 21 底层通路验证（必须最先完成）

**目标**：验证 `core/`（Go Core）与 `libmpv` 在 Android 5.0 (API 21, `armeabi-v7a`) 上的二进制兼容性，扫清最大技术风险。

- [ ] 改造 [scripts/build-core-android.sh](../../scripts/build-core-android.sh)：支持 `LP_ANDROID_JNILIBS_ROOT` 自定义输出目录（默认保持原路径不变）。
- [ ] 检查 [.github/workflows/libmpv-android.yml](../../.github/workflows/libmpv-android.yml) 产出的 `armeabi-v7a` `.so` 是否为 API 21 基线，补齐符号校验门禁。
- [ ] 创建最小 `apps/android-tv-legacy/` 工程骨架（含 `Native.kt` 显式顺序加载 `.so` 与 `Commands.g.kt` 自动拷贝任务）。
- [ ] **验收标准**：在 Android 5.0/5.1（API 21/22, `armeabi-v7a`）模拟器或真机上，冷启动加载全部 `.so` 成功、`lp_init` 返回正常、完成一次真实 Emby 登录接口调用不崩溃。

---

## Phase 1：工程基础设施 + 核心浏览闭环（MVP）

**目标**：跑通「启动 → 添加/切换服务器 → 首页 → 媒体库 → 详情/选集」完整浏览链路。

- [ ] 搭建 `core-bridge` 非 UI 层（移植 `CoreClient`、`CorePort`、`Models`、`PageCache`、`UiPrefs`、`Logs`、API 21 兼容 `KeystoreMasterKeyHelper`）。
- [ ] 搭建 `TvLegacyActivity` 双区骨架：左侧固定导航轨 + 右侧 `FragmentContainerView` + 自管理 `TvNavStack` 与 `FocusMemory`。
- [ ] 封装基础原生 UI 套件：统一 2dp 实色焦点框、100ms 1.05x 缩放助手、Glide `AppGlideModule`（低内存 `RGB_565` + 尺寸限制）、通用海报卡/横卡 Adapter 与共享 `RecycledViewPool`。
- [ ] 完成首批页面：`Onboarding`、`Servers`、`AddServer`（含扫码）、`Lines`、`Home`（静态头图 300ms 防抖 + 多行推荐）、`Library`（选库 + 海报墙 + 筛选）、`Detail`、`Episode`、`Person`。
- [ ] **验收标准**：遥控器全程单手操作无焦点丢失、无死角；连续快速滑动 500+ 海报内存平稳无 OOM。

---

## Phase 2：双内核 + 外部播放器闭环

**目标**：打造老盒子上极稳的全功能播放体验。

- [ ] 实现 `PlayerFragment` 容器（进入清 Glide 内存、屏幕常亮、API 21 音频焦点、统一遥控器快捷键）。
- [ ] 接入 **主内核 ExoPlayer (Media3)**：`OkHttpDataSource` + FFmpeg 音频软解扩展 + 低内存 `DefaultLoadControl` + `ExoEventBridge`。
- [ ] 接入 **`LibassOverlayView`**：复用 `Libass.kt` / `MkvFonts.kt`，单 Bitmap 复用 + `assChanged` 按需重绘。
- [ ] 接入 **兜底内核 `libmpv`**：`SurfaceView` 同步阻塞解绑屏障 + 默认 `mediacodec-copy` + 播放中无缝切核（`resumeAt`）。
- [ ] 接入 **外部播放器 Intent** 调起与返回标记。
- [ ] 接入 **播控面板与增强功能**：音轨/字幕/双字幕/版本/线路切换、在线字幕搜索挂载面板、原生 `DanmakuView`（带低端机限帧/上限保护）、片头片尾跳过。
- [ ] **验收标准**：H.264/HEVC/AC3/DTS/ASS 特效字幕在 Android 5–7 设备流畅播放，反复进出播放器 20 次无原生内存泄漏或 `surfaceDestroyed` 崩溃。

---

## Phase 3：全功能 1:1 补齐

**目标**：补齐现有 TV 端剩余全部功能，达成「功能零阉割」。

- [ ] **搜索**：`SearchFragment`（内置精简虚拟键盘 + 系统 IME + 手机扫码输字 `TvCompanionTextBus`）。
- [ ] **收藏 / 历史 / 下载**：`FavoritesFragment`、`HistoryFragment`、`DownloadsFragment`（支持 `player.playLocal`）。
- [ ] **发现与 UHD**：`DiscoverFragment`、`UhdFragment`。
- [ ] **本地媒体与海报墙**：`LocalPicker`（API 21–25 权限适配）、`LocalDir`、`LocalPosterDetail`、`Unmatched` 与刮削触发。
- [ ] **网盘与多数据源**：`SourceCategory`、`SourceDetail` 与扫码伴侣授权页。
- [ ] **设置中心**：双栏 `SettingsFragment`（播放、在线字幕、网络/Mihomo 代理与局域网配置接收、刮削、WebDAV/云同步、界面性能开关、关于与更新）。
- [ ] **插件系统**：`PluginsFragment`、`PluginPageFragment` 与 `NativePluginRenderer`。
- [ ] **验收标准**：逐条核对 [PAGES-AND-FEATURES.md](PAGES-AND-FEATURES.md) 全部路由均可到达、可用、可正常返回。

---

## Phase 4：低端机专项压测与发版集成

**目标**：面向真实老电视盒子环境做最后一道稳定性与体积把关。

- [ ] **测试矩阵**：
  - Android 5.0 / 5.1（API 21/22, `armeabi-v7a`, 1GB RAM）
  - Android 6.0（API 23, `armeabi-v7a`, 1GB–2GB RAM）
  - Android 7.1（API 25, `armeabi-v7a` / `arm64-v8a`, 2GB RAM）
- [ ] **性能与内存门禁**：
  - 冷启动到首页可操作 `< 2.5s`（中低端四核 A53 盒子）；
  - 列表页滑动帧率稳定、无明显 GC 掉帧；
  - 连续浏览 + 播放 30 分钟峰值内存不触发 LMK 杀进程；
  - 单 `armeabi-v7a` Release APK 体积控制在 `35–45 MB` 内。
- [ ] **CI 与发版接入**：在 GitHub Actions 增加独立构建/发版 job（产出 `LinPlayer-tv-legacy-armeabi-v7a.apk`），不阻塞现有主线构建。
