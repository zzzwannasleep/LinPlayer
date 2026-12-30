# LinPlayer TV Legacy — 文档总览（Android 5.0 – 7.x）

> 本目录是 **LinPlayer 低版本 Android TV 客户端（`apps/android-tv-legacy/`）** 的完整设计与工程规格文档。  
> 核心目标：**100% 复用现有 Go Core (`core/`) 后端与全套业务功能，完全剥离 Compose / 实时模糊 / 华丽动效，使用 Kotlin + Android 原生 View（XML + Leanback GridView）为 Android 5.0–7.x 老旧电视盒子重写一套极致流畅、低内存占用的原生 TV 前端。**

---

## 1. 文档导航（推荐阅读顺序）

| 序号 | 文档 | 内容概要 |
| :---: | :--- | :--- |
| 1 | [ARCHITECTURE.md](ARCHITECTURE.md) | 独立工程结构、API 21 依赖清单、与 `core/` 及 `Commands.g.kt` 的契约边界、JNI 复用规则 |
| 2 | [NATIVE-BUILD.md](NATIVE-BUILD.md) | `liblpcore.so` 与 `libmpv.so` 的 API 21 构建方案、NDK/ABI 门禁与 Phase 0 验证流程 |
| 3 | [UI-DESIGN.md](UI-DESIGN.md) | 960×540dp 画布、字阶安全区、**极简动效白名单/黑名单**、D-Pad 焦点系统、Glide 防 OOM 策略 |
| 4 | [PAGES-AND-FEATURES.md](PAGES-AND-FEATURES.md) | 对照现有 TV 端的全量路由与页面规格（覆盖 Emby、本地海报墙、网盘、UHD、搜索、设置、插件等全部功能） |
| 5 | [PLAYER-SPEC.md](PLAYER-SPEC.md) | 双内置内核（ExoPlayer + FFmpeg 音频软解 + Libass / `libmpv`）+ 外部播放器兜底、弹幕与在线字幕规格 |
| 6 | [ROADMAP.md](ROADMAP.md) | Phase 0 – Phase 4 分阶段落地计划、每阶段交付物与 1GB RAM / Android 5 验收矩阵 |

---

## 2. 关联仓库真源文档

本套文档专注「低版本 TV 前端重写与 API 21 适配」，不重复定义后端协议与业务规则，以下领域以仓库既有文档为准：

- 核心架构与事件总线：[../go-migration/SPEC.md](../go-migration/SPEC.md)
- 跨端命令契约真源：[../go-migration/COMMANDS.md](../go-migration/COMMANDS.md)
- 现有 TV 端交互参考：[../go-migration/UI_TV.md](../go-migration/UI_TV.md)
- 专项业务规格：[../ONLINE-SUBTITLES-SPEC.md](../ONLINE-SUBTITLES-SPEC.md) · [../LOCAL-SCRAPER-SPEC.md](../LOCAL-SCRAPER-SPEC.md) · [../CLOUD-DRIVE-SPEC.md](../CLOUD-DRIVE-SPEC.md) · [../SYNC-DATA-SPEC.md](../SYNC-DATA-SPEC.md) · [../plugin-system/SPEC.md](../plugin-system/SPEC.md)

---

## 3. 核心设计原则与硬性红线

1. **目标系统基线**：`minSdk = 21`（Android 5.0 Lollipop），重点覆盖 **Android 5.0 – 7.1** 电视盒子（典型配置：4 核 A53/A7、1GB–2GB RAM、OpenGL ES 2.0/3.0、32 位 `armeabi-v7a`）。
2. **后端零分叉**：绝不复制或修改 Go 业务逻辑来迁就低版本前端；所有业务仍走 `liblpcore.so` 与 `bindings/kotlin/Commands.g.kt`，`Native.kt` 保持包名 `xyz.linplayer.app.core` 以直接命中既有 JNI 导出符号。
3. **工程完全隔离**：独立置于 `apps/android-tv-legacy/`，拥有独立 `settings.gradle.kts` 与 `build.gradle.kts`，**不侵入、不降级**现有 `apps/android/`（AGP 9.4 + Compose + `minSdk 24`）工程。
4. **原生视图、零 Compose**：前端 100% 使用 Kotlin + XML + `ViewBinding` + `RecyclerView` / `androidx.leanback` GridView，严禁引入 Jetpack Compose、Haze 模糊、Coil 3 等高开销或高 `minSdk` 依赖。
5. **极致克制动效**：彻底移除毛玻璃模糊、3D 轮播、背景溶解过渡、光晕/粒子动效；仅保留基础焦点缩放（1.05x）、实色高亮边框与短时淡入淡出。
6. **功能零阉割**：保留现有 TV 端全部功能（Emby 多服/线路、本地目录/海报墙/刮削、网盘与多源、UHD、下载、收藏/历史、手机扫码遥控、在线字幕、弹幕、双内核播放、Mihomo/同步设置与核心插件能力），仅在呈现形式上降噪提速。
7. **单文件体积与红线继承**：遵守仓库 [../../AGENTS.md](../../AGENTS.md) 所有红线（单文件目标 300–700 行不超 1000 行、数据源严格只读、零隐私泄露）。
