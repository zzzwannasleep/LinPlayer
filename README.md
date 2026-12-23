<div align="center">

# LinPlayer

一款给 **Emby** 用的跨平台原生播放器，覆盖 **Windows / Android 手机 / Android TV**。

<p>
  <a href="https://github.com/zzzwannasleep/LinPlayer/stargazers"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/stars&style=flat&logo=github&label=Stars" alt="Stars"></a>
  <a href="https://github.com/zzzwannasleep/LinPlayer/releases"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/stable&label=stable" alt="Stable"></a>
  <a href="https://github.com/zzzwannasleep/LinPlayer/releases"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/prerelease&label=pre-release" alt="Pre-release"></a>
  <a href="https://github.com/zzzwannasleep/LinPlayer/releases"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/downloads&logo=github&label=downloads" alt="Downloads"></a>
  <img src="https://img.shields.io/endpoint?url=https://291277.xyz/sentry/users&label=Active%20User" alt="Active User">
  <a href="https://github.com/zzzwannasleep/LinPlayer/blob/main/LICENSE"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/license&label=license" alt="License"></a>
</p>

<p>
  <img src="https://img.shields.io/badge/Go-1.27-00ADD8?logo=go&logoColor=white" alt="Go">
  <img src="https://img.shields.io/badge/Rust-Slint-DEA584?logo=rust&logoColor=white" alt="Rust + Slint">
  <img src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin + Compose">
  <a href="https://github.com/zzzwannasleep/LinPlayer/actions"><img src="https://img.shields.io/github/actions/workflow/status/zzzwannasleep/LinPlayer/build.yml?branch=main&label=build&logo=github" alt="Build"></a>
  <a href="https://t.me/MikudesuChannels"><img src="https://img.shields.io/badge/Telegram-MikudesuChannels-26A5E4?logo=telegram&logoColor=white" alt="Telegram"></a>
</p>

<p>
  <b>简体中文</b> ·
  <a href="docs/README.en.md">English</a> ·
  <a href="docs/README.ja.md">日本語</a>
</p>

</div>

---

## 用起来怎么样

LinPlayer 的思路很简单：把 Emby 协议、播放控制、弹幕、补帧超分、预取下载这些重逻辑都写进一套共用的 **Go 核心**里，然后给 Windows、Android 手机和 Android TV 分别做一套顺手的原生界面，不套壳。

- **能播，而且播得稳**
  全端内置 `libmpv`，硬解、HDR、杜比视界软解兜底、PGS/SUP 图形字幕和 libass 特效字幕开箱就能看；安卓端还可以随时切到 `ExoPlayer`。支持多线程并发预取，起播和拖进度条不卡顿，也能直接分段下载或整季缓存。
- **画质和补帧直接内置**
  自带 Anime4K 六档超分和 FSR / CAS / NIS 着色器，点一下就能开；自带 mpv GPU 时域补帧，Windows 端还支持 VapourSynth + DRBA / RIFE（DirectML / NVIDIA TensorRT）2x~4x AI 补帧。
- **多服管理和防风控都替你想好了**
  手上有好几个 Emby 服也没关系：支持跨服聚合视图、全局搜索、多服同一部片子自动取最新进度、多线路切换和 CF 优选 IP 测速；内置并发限流和 429 自动冷却，尽量避免把服务器刷风控。
- **追番看剧不割裂**
  弹弹play 等多来源弹幕自动匹配集数，屏蔽词、速度和显示区域都能调；内置 TMDB / Bangumi 热榜和每日新番时间表，直接标出你库里哪些已经入库、点一下就能看；支持 Trakt、Ducklog、Bangumi 观影进度同步，也能把 Trakt 记录一键迁到 Ducklog。
- **每个端按各自的使用习惯来**
  - **Windows**（Rust + Slint）：纯原生桌面端，全键盘快捷键，绿色解压即用，数据全在同级 `userdata/` 里。
  - **Android 手机**（Jetpack Compose）：沉浸式海报与横屏 OSD，单手浏览和横屏观影都顺手。
  - **Android TV**（Compose for TV）：完整遥控器焦点操作，手机扫电视上的二维码就能直接输服务器地址、搜片和当遥控器用，不用拿遥控器一个个字母按。

---

## 下载

去 [**Releases**](https://github.com/zzzwannasleep/LinPlayer/releases) 下对应平台的包就行：

- **Windows**：下载 `LinPlayer-Windows-*.zip`，解压直接运行。不写注册表，账号和配置全在同目录的 `userdata/` 里，以后升级直接覆盖，不会丢数据。
- **Android 手机**：下载 `app-arm64-v8a-release.apk`（64 位）。
- **Android TV**：下载 `app-tv-armeabi-v7a-release.apk`（32 位，照顾大多数电视盒子）。

装好之后在「设置 → 检查更新」里就能在线升级，可以按需切换 `stable`（稳定版）和 `pre-release`（尝鲜版）。

---

## 界面预览

### 桌面端（Windows）

> 截图内容来自 [**UHD MEDIA**](https://www.uhdnow.com)。

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="docs/images/screenshots/pc-player.jpg" width="100%" alt="Windows 播放页"><br>
      <sub><b>播放页</b> — 弹幕、双语字幕、画面增强与实时补帧</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/images/screenshots/pc-home.jpg" width="100%" alt="Windows 首页"><br>
      <sub><b>首页</b></sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/images/screenshots/pc-library.jpg" width="100%" alt="Windows 媒体库"><br>
      <sub><b>媒体库</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="docs/images/screenshots/pc-series-detail.jpg" width="100%" alt="Windows 剧集详情"><br>
      <sub><b>剧集详情</b></sub>
    </td>
    <td align="center">
      <img src="docs/images/screenshots/pc-episode-detail.jpg" width="100%" alt="Windows 分集详情"><br>
      <sub><b>分集列表</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="docs/images/screenshots/pc-discover.jpg" width="100%" alt="Windows 探索榜单"><br>
      <sub><b>探索榜单</b></sub>
    </td>
    <td align="center">
      <img src="docs/images/screenshots/pc-calendar.jpg" width="100%" alt="Windows 新番时间表"><br>
      <sub><b>新番时间表</b></sub>
    </td>
  </tr>
</table>

### 电视端（Android TV）

> 截图内容来自 [**稳健115**](https://shop.wenjian.de)。

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="docs/images/screenshots/tv-player.jpg" width="100%" alt="TV 播放页"><br>
      <sub><b>播放页</b> — 按下键展开版本、选集、季度与杂项底栏</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/images/screenshots/tv-home.jpg" width="100%" alt="TV 首页"><br>
      <sub><b>首页</b></sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/images/screenshots/tv-library.jpg" width="100%" alt="TV 媒体库"><br>
      <sub><b>媒体库</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="docs/images/screenshots/tv-discover.jpg" width="100%" alt="TV 海报墙"><br>
      <sub><b>海报墙与筛选</b></sub>
    </td>
    <td align="center">
      <img src="docs/images/screenshots/tv-series-detail.jpg" width="100%" alt="TV 剧集详情"><br>
      <sub><b>剧集详情与相似推荐</b></sub>
    </td>
  </tr>
</table>

### 手机端（Android）

> 截图内容来自 [**ME MEDIA**](https://shop.mebimmer.de)。

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="docs/images/screenshots/phone-player.jpg" width="100%" alt="手机播放页"><br>
      <sub><b>播放页</b> — 横屏 OSD，右侧可直接切换比例、版本线路、音轨、弹幕与字幕样式</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="docs/images/screenshots/phone-home.jpg" width="100%" alt="手机首页"><br>
      <sub><b>首页</b></sub>
    </td>
    <td width="50%" align="center">
      <img src="docs/images/screenshots/phone-series-detail.jpg" width="100%" alt="手机详情页"><br>
      <sub><b>详情页</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="docs/images/screenshots/phone-aggregate.jpg" width="100%" alt="手机聚合视界"><br>
      <sub><b>聚合视界</b></sub>
    </td>
    <td align="center">
      <img src="docs/images/screenshots/phone-settings.jpg" width="100%" alt="手机设置"><br>
      <sub><b>设置</b></sub>
    </td>
  </tr>
</table>

---

## 开发与仓库结构

环境搭建、门禁检查与构建说明见 **[docs/DEVELOPMENT.md](docs/DEVELOPMENT.md)**。

```text
LinPlayer/
├── core/                  # Go 核心层，编译为 lpcore 动态库，经 C ABI 给各端调用
├── apps/
│   ├── windows-slint/     # Rust + Slint Windows 原生桌面端
│   └── android/           # Kotlin + Compose（Android 手机 / TV 统一工程）
├── bindings/              # 由 docs/go-migration/COMMANDS.md 自动生成的命令绑定（Rust / Kotlin）
├── scripts/               # 构建、打包与门禁脚本（pack-win-slint.sh / pack-android.sh）
└── docs/                  # 架构设计、命令契约与开发文档
```

---

## 免责声明与隐私

### 内容与资源

- LinPlayer 是一款**纯本地播放器 / 第三方客户端**，自身**不提供、不存储、不托管、不分发任何影视资源**，也不内置任何内容源。
- 应用内展示与播放的所有媒体均来自**用户自行添加的服务器（如 Emby）或本地文件**，资源的来源、版权与合法性**由用户自行负责**。
- 请仅用于播放你**依法拥有或已获授权**的内容，并遵守所在国家 / 地区的法律法规。因不当使用产生的任何纠纷、损失或法律责任**由使用者自行承担**，与本项目及开发者无关。
- 本项目为**免费开源、非营利**软件，不以任何形式从内容传播中获利。如有版权方认为相关内容不妥，请联系对应的资源 / 服务器提供者。

### 遥测与隐私

- **匿名崩溃上报（Sentry）**：官方发行版在崩溃时会上报错误堆栈、系统与应用版本以及一个随机生成的匿名安装标识（仅用于统计活跃设备数）；出站前会自动抹除本机用户目录（替换为 `~`）及 URL 中的 `token` / `api_key`，不开性能追踪、不录屏。自行编译的版本不含上报地址，完全不上报。
- **崩溃现场与主动反馈**：崩溃后下次启动会自动发送崩溃现场与最近日志；出错提示的「反馈」与设置中的「发送日志给开发者」走同一通道。日志离开本机前会自动脱敏，抹除服务器地址、账号、令牌与用户名。
- **零个人身份采集**：绝不采集账号、密码、Cookie、Token、服务器地址、媒体库内容、观看记录或 IP，不追踪用户行为轨迹。
- **数据保留策略**：崩溃数据绝不出售、共享或用于商业用途，按 Sentry 默认保留策略（最长 90 天）自动删除。

---

## 致谢

LinPlayer 的实现离不开以下开源项目、工具、服务与社区伙伴的支持，在此一并致谢：

### 播放内核与画质引擎

- [**mpv**](https://github.com/mpv-player/mpv) / **libmpv** — 全格式音视频播放核心
- [**shinchiro mpv-winbuild-cmake**](https://github.com/shinchiro/mpv-winbuild-cmake) — Windows 完整版 libmpv 预编译构建（含 PGS/SUP 解码器）
- [**AndroidX Media3 / ExoPlayer**](https://github.com/androidx/media) — Android 端可切换的第二播放内核
- [**Anime4K**](https://github.com/bloc97/Anime4K) — 动漫实时超分辨率 GLSL 着色器
- [**VapourSynth**](https://github.com/vapoursynth/vapoursynth) / [**RIFE**](https://github.com/megvii-research/ECCV2022-RIFE) / [**DRBA**](https://github.com/routineLife1/DRBA) / [**NVIDIA TensorRT**](https://github.com/NVIDIA/TensorRT) — Windows AI 实时补帧推理链路
- [**mpv_PlayKit**](https://github.com/hooke007/mpv_PlayKit) — 画质档位着色器移植与文档参考
- [**AMD FidelityFX (FSR / CAS)**](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK) — 画面放大与锐化着色器
- [**NVIDIA Image Scaling**](https://github.com/NVIDIAGameWorks/NVIDIAImageScaling) — NVScaler / NVSharpen 着色器

### 语言、界面框架与核心库

- [**Go**](https://go.dev) — 全平台共用的核心业务层
- [**Rust**](https://www.rust-lang.org) / [**Slint**](https://github.com/slint-ui/slint) — Windows 原生桌面端界面框架
- [**Kotlin**](https://kotlinlang.org) / [**Jetpack Compose**](https://developer.android.com/compose) / **Compose for TV** — Android 手机与 TV 端界面框架
- [**Coil**](https://github.com/coil-kt/coil) — Android 端异步图片加载与缓存
- [**Haze**](https://github.com/chrisbanes/haze) — Android Compose 毛玻璃模糊效果
- [**goja**](https://github.com/dop251/goja) — 嵌入式 JavaScript 沙盒运行时
- [**esbuild**](https://github.com/evanw/esbuild) — 前端脚本打包与构建工具
- [**mihomo (Clash Meta)**](https://github.com/MetaCubeX/mihomo) — 内置自定义网络代理核心

### 服务、同步与数据源

- [**Emby**](https://emby.media/) — 媒体服务器与协议生态
- [**Ducklog**](https://ducklog.feifeiduck.cn/?ref=LINPLAYER) — 兼容 Trakt API 的追剧观影记录服务，支持在 LinPlayer 中直连同步并从 Trakt 一键迁移；通过专属链接注册或使用推广码 `LINPLAYER` 可支持项目持续维护
- [**Trakt**](https://trakt.tv/) — 观影进度与收藏同步服务
- [**TMDB (The Movie Database)**](https://www.themoviedb.org/) — 影视元数据与发现页热门榜单
- [**Bangumi (bgm.tv)**](https://bgm.tv/) — 番剧条目、热门榜单、追番日历与进度同步
- [**弹弹play (DanDanPlay)**](https://www.dandanplay.com/) — 弹幕聚合数据源
- [**Sentry**](https://sentry.io/) — 发行版匿名崩溃收集与诊断

### 网络与工具

- [**CloudflareSpeedTest**](https://github.com/XIU2/CloudflareSpeedTest) — CF 优选 IP 测速思路与参考
- [**Whisper**](https://github.com/openai/whisper) — 本地 AI 语音转写字幕能力支持

### Emby 服支持

感谢以下 Emby 服为 LinPlayer 提供界面演示素材与长期支持：

- [**UHD MEDIA**](https://www.uhdnow.com) — 桌面端截图内容来源
- [**稳健115**](https://shop.wenjian.de) — TV 端截图内容来源
- [**ME MEDIA**](https://shop.mebimmer.de) — 手机端截图内容来源

> <sub>各数据源（如弹弹play、TMDB、Bangumi 等）的内容版权归各自所有；本项目仅作聚合展示，不存储或分发任何受版权保护的媒体。</sub>

---

## 许可证

本项目基于 [**GNU Affero General Public License v3.0 (AGPL-3.0)**](LICENSE) 开源。

---

## 社区与赞助

### 加入频道

Telegram 频道 [**@MikudesuChannels**](https://t.me/MikudesuChannels) — 版本发布、更新预告与交流反馈。

### 赞助支持

感谢在 [**爱发电**](https://afdian.com/a/zzzwannasleep) 支持 LinPlayer 的各位（名单实时更新）：

<p align="center">
  <a href="https://afdian.com/a/zzzwannasleep"><img src="https://291277.xyz/afdian/sponsors.svg" alt="爱发电赞助者"></a>
</p>

### Star History

<!-- 自建实时图(oauth-proxy/functions/star/history.svg.js)。
     不用 star-history.com:它没命中缓存就现场去 GitHub 拉,超过自己 10 秒上限就回 500。 -->
<a href="https://github.com/zzzwannasleep/LinPlayer/stargazers">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://291277.xyz/star/history.svg?theme=dark" />
    <source media="(prefers-color-scheme: light)" srcset="https://291277.xyz/star/history.svg" />
    <img alt="Star History Chart" src="https://291277.xyz/star/history.svg" width="100%" />
  </picture>
</a>

### 项目活跃度

![Repobeats analytics](https://repobeats.axiom.co/api/embed/4858243f2148dfeaa4e82f119fa918f3ec581a11.svg "Repobeats analytics image")
