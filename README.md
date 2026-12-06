# LinPlayer

<p align="center">
  <a href="https://github.com/zzzwannasleep/LinPlayer/stargazers"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/stars&style=flat&logo=github&label=Stars" alt="Stars"></a>
  <a href="https://github.com/zzzwannasleep/LinPlayer/releases"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/stable&label=stable" alt="Stable"></a>
  <a href="https://github.com/zzzwannasleep/LinPlayer/releases"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/prerelease&label=pre-release" alt="Pre-release"></a>
  <a href="https://github.com/zzzwannasleep/LinPlayer/releases"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/downloads&logo=github&label=downloads" alt="Downloads"></a>
  <img src="https://img.shields.io/endpoint?url=https://291277.xyz/sentry/users&label=Active%20User" alt="Active User">
  <a href="https://github.com/zzzwannasleep/LinPlayer/blob/main/LICENSE"><img src="https://img.shields.io/endpoint?url=https://291277.xyz/gh/license&label=license" alt="License"></a>
  <img src="https://img.shields.io/badge/Go-1.27-00ADD8?logo=go&logoColor=white" alt="Go">
  <img src="https://img.shields.io/badge/Rust-Slint-DEA584?logo=rust&logoColor=white" alt="Rust + Slint">
  <img src="https://img.shields.io/badge/C%23-.NET%2010-512BD4?logo=dotnet&logoColor=white" alt="C#">
  <img src="https://img.shields.io/badge/Avalonia-11-8B44AC" alt="Avalonia">
  <img src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin">
  <a href="https://github.com/zzzwannasleep/LinPlayer/actions"><img src="https://img.shields.io/github/actions/workflow/status/zzzwannasleep/LinPlayer/build.yml?branch=main&label=build&logo=github" alt="Build"></a>
  <a href="https://t.me/MikudesuChannels"><img src="https://img.shields.io/badge/Telegram-MikudesuChannels-26A5E4?logo=telegram&logoColor=white" alt="Telegram"></a>
</p>

<p align="center">
  <b>简体中文</b> ·
  <a href="docs/README.en.md">English</a> ·
  <a href="docs/README.ja.md">日本語</a>
</p>

**LinPlayer** 是一款面向 **Emby** 的跨平台第三方媒体客户端：一套全平台共用的 **Go 核心层**（负责 Emby 协议、libmpv 播放控制、弹幕、实时补帧、画面增强、多线程预取、下载与插件引擎），搭配各端原生界面。
覆盖 **Windows / Linux / Android 手机与平板 / Android TV**，支持插件扩展。苹果全线暂不做。

---

## 各端状态

| 端 | 界面技术栈 | 状态与说明 |
|:--|:--|:--|
| **Windows（原生版 · 新）** | Rust + Slint (`apps/windows-slint/`) | 活跃开发中。零 .NET 运行时依赖，GPU 渲染与弹簧物理平滑滚动、原生内嵌 libmpv 视频层、右侧抽屉式播放控制面板；支持通过 `scripts/pack-win-slint.sh` 构建独立绿色包 |
| **Windows（桌面版）** | C# + Avalonia (`apps/windows/`) | 稳定可用，当前 CI 发行包默认构建。免安装绿色包，数据全在主程序同级的 `userdata/` |
| **Linux** | C# + Avalonia（与 `apps/windows/` 同源） | CI 验证出包与命令行 / 窗口冒烟，运行时按顺序动态加载系统 `libmpv`；如遇桌面环境问题欢迎反馈 |
| **Android 手机 / 平板** | Kotlin + Jetpack Compose (`apps/android/`) | 稳定可用。支持 **mpv / ExoPlayer** 双播放内核切换 |
| **Android TV** | Kotlin + Compose for TV (`apps/android/`) | 全页面已接入核心层，完整遥控器焦点导航与局域网手机网页遥控；提供面向电视盒子的 32 位包 |

> 项目于 2026-09-04 完成核心层重构，由旧版 Rust + React/Tauri 迁移至 **Go 核心层 + 各端原生界面**；历史归档见 tag [`rust-final`](https://github.com/zzzwannasleep/LinPlayer/tree/rust-final)。

---

## 核心特性

业务逻辑全部沉淀在各端共用的 Go 核心层（`lpcore` 动态库），各端只负责原生 UI 渲染与交互；下表标记 ⬜ 代表**核心层已实现、该端界面尚未接线**。

| 功能 | 说明 | Windows | Linux | 手机 / 平板 | TV |
|:--|:--|:--:|:--:|:--:|:--:|
| **mpv 全格式内核** | 硬解 / HDR / 杜比视界自动软解兜底；PGS/SUP 图形字幕；libass 完整特效；支持调用外部播放器（自动带续播进度） | ✅ | ✅ | ✅ | ✅ |
| **ExoPlayer 第二内核** | 安卓专有，可在设置中随时切换 | — | — | ✅ | ✅ |
| **实时补帧** | 内置 mpv 原生 GPU 时域平滑补帧（免下载运行库）；Windows 支持 VapourSynth + DRBA / RIFE 2x~4x AI 补帧（DirectML / **NVIDIA TensorRT 加速包**）；安卓支持 OpenCL 光流补帧 | ✅ | ⬜ | ✅ | ✅ |
| **画面增强（超分）** | Anime4K 官方六档（Mode A / B / C / A+A / B+B / C+A），任意片源与分辨率可直接启用 | ✅ | ✅ | ✅ | ✅ |
| **弹幕** | 弹弹play 等多来源聚合，智能集数匹配，屏蔽词、速度、透明度与显示区域可调 | ✅ | ✅ | ✅ | ✅ |
| **字幕** | Emby 内封 / 外挂字幕切换、时间偏移、字体样式；配合官方插件可做 AI 字幕翻译与 Whisper 转写 | ✅ | ✅ | ✅ | ✅ |
| **发现页与追剧日历** | TMDB / Bangumi 热门榜单；Bangumi / Bilibili 每日追番日历并自动匹配 Emby 库内可播资源（全部免费开放） | ✅ | ✅ | ✅ | ✅ |
| **跨服续播与聚合视图** | Emby 进度上报，多台服务器同一影片自动取最靠后的进度；支持聚合收藏、全局观看历史与跨源聚合搜索 | ✅ | ✅ | ✅ | ✅ |
| **多线程预取与下载** | 本地并发 Range 预取代理加速起播与拖动；内置多线程分段下载与整季下载 | ✅ | ✅ | ✅ | ✅ |
| **流控与网络加速** | Emby 请求并发限流、429 自动冷却与分页上限保护（防服务端风控）；多线路管理、CF 优选 IP 测速 | ✅ | ✅ | ✅ | ✅ |
| **自定义网络代理** | 独立配置代理规则 | ✅ | ⬜ | ⬜ | ✅ |
| **插件系统 v2.0** | 内置 goja 沙盒运行时、插件市场、连崩安全模式；支持数据源、直播、字幕翻译、进度同步、主题等扩展 | ✅ | ✅ | ✅ | ✅ |
| **本机文件夹播放** | 直接选取本地目录浏览并播放 | ✅ | ✅ | ✅ | ✅ |
| **批量导入与扫码迁移** | 多行文本一键解析导入服务器；局域网扫码直传服务器配置（含凭据，不经云端） | ✅ | ✅ | ⬜ | ⬜ |
| **手机遥控** | 电视展示二维码，手机扫码后在局域网网页遥控、搜索、添加服务器 | — | — | — | ✅ |
| **快捷键与命令行** | 播放页全键盘操控与快捷键提示层；支持无窗口 CLI `LinPlayer call <命令> '<JSON>'` | ✅ | ✅ | — | — |
| **应用内更新** | stable / pre-release 双渠道，按平台与架构自动挑包覆盖更新 | ✅ | ✅ | ✅ | ✅ |

<sub>✅ 已接入可用 · ⬜ 核心层已有，该端界面待接线 · — 该端不适用</sub>

---

## 插件生态

LinPlayer 宿主专注 **Emby + 本机媒体**；网盘、局域网源（SMB / WebDAV / FTP）与 Ani-RSS 不再内置。
其余扩展能力通过 **v2.0 插件系统**按需安装（详见 [`docs/plugin-system/SPEC.md`](docs/plugin-system/SPEC.md)），官方仓库提供以下内置 / 示例插件（**插件本身不内置任何影视内容源**）：

| 插件 | 能力说明 |
|:--|:--|
| `linplayer/tvbox` | 导入用户自行配置的 TVBox 订阅或 drpy 规则，接入浏览、聚合搜索与播放 |
| `linplayer/live` | M3U / TXT 直播源管理、同名频道多源自动切换、XMLTV 节目单与回看 / 时移 |
| `linplayer/subtitle-translate` | AI 字幕翻译（OpenAI 兼容 / Anthropic / 百度翻译）与本地 Whisper 语音转写，按集缓存结果 |
| `linplayer/sync` | Trakt / Bangumi 观看进度与收藏同步 |
| `linplayer/uhd` | UHD 站点流量查询、求片 / 追新与线路测速助手 |
| `linplayer/rule-editor` | drpy 规则在线编写与隔离沙盒测试工具 |
| `linplayer/theme-midnight` | 官方主题插件示例（覆盖桌面 / 手机 / TV 三端） |
| `linplayer/devtools` | 插件开发者调试面板（日志、网络、UI 树与存储查看） |

---

## 下载与使用

前往 [**Releases**](https://github.com/zzzwannasleep/LinPlayer/releases) 获取预编译发行包：

| 端 | 发布文件 | 说明 |
|:--|:--|:--|
| Windows | `LinPlayer-Windows-v*.zip` | 解压即用，不写注册表；升级直接覆盖同目录，`userdata/` 内的账号与配置会自动保留 |
| Linux | `LinPlayer-Linux-v*.zip` | x86_64 绿色包，解压后运行 `./LinPlayer`；需系统已安装 `libmpv`（见下） |
| Android 手机 / 平板 | `app-arm64-v8a-release.apk` | arm64-v8a |
| Android TV | `app-tv-armeabi-v7a-release.apk` | armeabi-v7a（32 位），安装前请确认电视盒子架构 |

提供 **stable**（稳定）与 **pre-release**（尝鲜）两个更新渠道，安装后在「设置 → 检查更新」即可一键升级。
如需体验全新 **Rust + Slint 原生 Windows 版**，可拉取源码执行 `bash scripts/pack-win-slint.sh` 构建独立绿色包 `LinPlayer-Windows-Native-v*.zip`。

### Linux 安装 libmpv

Linux 包不捆绑 `libmpv`，运行时按 `libmpv.so.2 → libmpv.so.1 → libmpv.so` 顺序加载系统库：

| 发行版 | 安装命令 |
|:--|:--|
| Debian / Ubuntu 24.04+ | `sudo apt install libmpv2` |
| Ubuntu 22.04 | `sudo apt install libmpv1` |
| Fedora | `sudo dnf install mpv-libs` |
| Arch Linux | `sudo pacman -S mpv` |

未安装时界面仍可正常启动，起播时会提示缺少 `libmpv` 及对应安装命令。

### 命令行入口（CLI）

桌面端主程序自带无窗口命令行入口，直接调用核心层命令并以 JSON 输出，和图形界面共享同一份 `userdata/`：

```bash
./LinPlayer commands                                     # 列出全部核心层命令
./LinPlayer call system.capabilities                     # 调用单条命令
./LinPlayer call emby.listResume '{"limit": 5}'          # 传 JSON 参数（emby.* 自动附带当前会话）
echo '{"limit": 5}' | ./LinPlayer call emby.listResume - # 从标准输入读取参数
./LinPlayer version
```

退出码：`0` 成功，`1` 命令失败（错误写到 stderr），`2` 用法错误，`130` 中断。Windows 上（`LinPlayer.exe`）需通过管道或重定向读取输出。

---

## 界面预览

### 桌面端（Windows）

> 截图内容来自 [**UHD MEDIA**](https://www.uhdnow.com)。Linux 端界面与 Avalonia 桌面版一致。

<table>
  <tr>
    <td colspan="2"><img src="docs/images/screenshots/pc-player.jpg" width="100%" alt="播放页"><br><sub><b>播放页</b> —— 弹幕、双语字幕、画面增强与实时补帧均在此层完成</sub></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/images/screenshots/pc-home.jpg" width="100%" alt="首页"><br><sub><b>首页</b></sub></td>
    <td width="50%"><img src="docs/images/screenshots/pc-library.jpg" width="100%" alt="媒体库"><br><sub><b>媒体库</b></sub></td>
  </tr>
  <tr>
    <td><img src="docs/images/screenshots/pc-series-detail.jpg" width="100%" alt="剧集详情"><br><sub><b>剧集详情</b></sub></td>
    <td><img src="docs/images/screenshots/pc-movie-detail.jpg" width="100%" alt="电影详情"><br><sub><b>电影详情</b></sub></td>
  </tr>
  <tr>
    <td><img src="docs/images/screenshots/pc-episode-detail.jpg" width="100%" alt="集详情"><br><sub><b>集详情</b></sub></td>
    <td><img src="docs/images/screenshots/pc-add-server.jpg" width="100%" alt="添加服务器"><br><sub><b>添加服务器</b> —— 首次启动登录与批量导入</sub></td>
  </tr>
</table>

### 平板（Android）

> 截图内容来自 [**稳健115**](https://shop.wenjian.de)。

<table>
  <tr>
    <td width="33%"><img src="docs/images/screenshots/tablet-home.jpg" width="100%" alt="首页"><br><sub><b>首页</b></sub></td>
    <td width="33%"><img src="docs/images/screenshots/tablet-series-detail.jpg" width="100%" alt="剧集详情"><br><sub><b>剧集详情</b></sub></td>
    <td width="33%"><img src="docs/images/screenshots/tablet-episode-detail.jpg" width="100%" alt="集详情"><br><sub><b>集详情</b></sub></td>
  </tr>
  <tr>
    <td><img src="docs/images/screenshots/tablet-player.jpg" width="100%" alt="播放页"><br><sub><b>播放页</b></sub></td>
  </tr>
</table>

### 手机（Android）

> 截图内容来自 [**ME MEDIA**](https://shop.mebimmer.de)。

<table>
  <tr>
    <td colspan="3"><img src="docs/images/screenshots/phone-player.jpg" width="100%" alt="播放页"><br><sub><b>播放页</b> —— 横屏 OSD，右侧提供画面比例 / 版本与线路 / 音轨 / 弹幕 / 字幕样式面板</sub></td>
  </tr>
  <tr>
    <td width="33%"><img src="docs/images/screenshots/phone-home.jpg" width="100%" alt="首页"><br><sub><b>首页</b></sub></td>
    <td width="33%"><img src="docs/images/screenshots/phone-aggregate.jpg" width="100%" alt="聚合视界"><br><sub><b>聚合视界</b> —— 跨服务器收藏与下载</sub></td>
    <td width="33%"><img src="docs/images/screenshots/phone-series-detail.jpg" width="100%" alt="剧集详情"><br><sub><b>剧集详情</b></sub></td>
  </tr>
  <tr>
    <td><img src="docs/images/screenshots/phone-settings.jpg" width="100%" alt="设置"><br><sub><b>设置</b></sub></td>
  </tr>
</table>

---

## 开发与仓库结构

完整的环境搭建、门禁检查与构建说明见 **[开发文档](docs/DEVELOPMENT.md)**：

```text
core/                Go 核心层，编成 lpcore 动态库，经 C ABI 给各端调用
apps/
  windows-slint/     Rust + Slint 新版 Windows 原生外壳
  windows/           C# + Avalonia 桌面端（Windows 与 Linux 共用）
  android/           Kotlin + Compose（手机 / 平板 / TV 同工程）
bindings/            由 docs/go-migration/COMMANDS.md 自动生成的 C# / Kotlin / Rust 命令绑定
plugins/             官方插件源码（tvbox / live / subtitle-translate / sync / uhd / 主题等）
scripts/             构建、打包与门禁脚本（pack-win.sh / pack-win-slint.sh / pack-linux.sh / pack-android.sh）
docs/                架构设计、命令契约、插件规范与排坑文档
```

---

## 免责声明

### 关于内容与资源

- LinPlayer 是一款**纯本地播放器 / 第三方客户端**，自身**不提供、不存储、不托管、不分发任何影视资源**，也不内置任何内容源。
- 应用内展示与播放的所有媒体，均来自**用户自行添加的服务器（如 Emby）或用户自行配置的来源**，资源的来源、版权与合法性**由用户自行负责**。
- 请仅用于播放你**依法拥有或已获授权**的内容，并遵守你所在国家 / 地区的法律法规。因使用者不当使用而产生的任何纠纷、损失或法律责任，**由使用者自行承担**，与本项目及开发者无关。
- 本项目为**免费开源、非营利**软件，不以任何形式从内容传播中获利。如有版权方认为相关内容不妥，问题在于内容来源方，请联系对应的资源 / 服务器提供者。

### 关于遥测与隐私

- **发行版（Windows / Linux / Android / Android TV）带匿名崩溃上报（Sentry）**：程序崩溃时上报错误堆栈、操作系统与应用版本，以及一个随机生成的匿名安装标识（只用来统计活跃设备数）。
  出站前会把本机用户目录抹成 `~`、把链接里的 token / api_key 抹掉；不开性能追踪、不录屏。自己编译的版本不带上报地址，完全不上报。
- **崩溃后下次启动，会自动把崩溃现场和最近的日志发给开发者**；出错提示上的「反馈」、设置里的「发送日志给开发者」也走同一条路。日志离开本机前会抹掉服务器地址、账号、令牌和你的用户名。
- 我们**绝不采集任何可识别你个人身份的信息**：不采集账号、密码、Cookie、Token、服务器地址、媒体库内容、观看记录或 IP；**不录屏、不追踪行为轨迹**。
- 崩溃数据**绝不出售、共享或用于广告及任何商业用途**，按 Sentry 的保留策略（默认最长 90 天）自动删除。

---

## 许可证

[LICENSE](LICENSE)

---

## 致谢

感谢以下开源项目、媒体服务与内核，LinPlayer 站在它们的肩膀上：

### 播放与画质引擎

- [mpv](https://github.com/mpv-player/mpv) / libmpv — 全格式播放核心
- [shinchiro mpv-winbuild](https://github.com/shinchiro/mpv-winbuild-cmake) — Windows 完整版 libmpv 预编译（含 PGS/SUP 解码器）
- [AndroidX Media3 / ExoPlayer](https://github.com/androidx/media) — 安卓端可切换的第二播放内核
- [Anime4K](https://github.com/bloc97/Anime4K) — 动漫实时超分辨率 GLSL 着色器
- [VapourSynth](https://github.com/vapoursynth/vapoursynth) / [RIFE](https://github.com/megvii-research/ECCV2022-RIFE) / [DRBA](https://github.com/routineLife1/DRBA) / [NVIDIA TensorRT](https://github.com/NVIDIA/TensorRT) — Windows AI 实时补帧推理链路
- [mpv_PlayKit](https://github.com/hooke007/mpv_PlayKit) — 画质档位 shader 移植与文档
- [AMD FidelityFX (FSR / CAS)](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK) — 放大与锐化着色器
- [NVIDIA Image Scaling](https://github.com/NVIDIAGameWorks/NVIDIAImageScaling) — NVScaler / NVSharpen 着色器

### 界面与运行时框架

- [Go](https://go.dev) — 各端共用的业务核心
- [Rust](https://www.rust-lang.org) / [Slint](https://github.com/slint-ui/slint) — Windows 新版原生桌面端界面框架
- [.NET 10](https://dotnet.microsoft.com) / [Avalonia](https://avaloniaui.net) — Windows 与 Linux 桌面端
- [Kotlin](https://kotlinlang.org) / [Jetpack Compose](https://developer.android.com/compose) / Compose for TV — 安卓手机与 TV 端
- [goja](https://github.com/dop251/goja) — 插件系统嵌入式 JavaScript 运行时
- [Fluent UI System Icons](https://github.com/microsoft/fluentui-system-icons)（MIT）— Linux 端图标字体的字形来源

### 服务与数据源

- [Emby](https://emby.media/) — 媒体服务器
- [弹弹play (DanDanPlay)](https://www.dandanplay.com/) — 弹幕数据
- [Bangumi (bgm.tv)](https://bgm.tv/) — 番剧条目名与追番日历数据源

### Emby 服

感谢以下 Emby 服为 LinPlayer 提供界面演示与长期支持：

- [UHD MEDIA](https://www.uhdnow.com) — 桌面端截图内容来源
- [稳健115](https://shop.wenjian.de) — 平板截图内容来源
- [ME MEDIA](https://shop.mebimmer.de) — 手机端截图内容来源

### 网络与工具

- [CloudflareSpeedTest](https://github.com/XIU2/CloudflareSpeedTest) — CF 优选 IP 的灵感来自 XIU2 的这个项目

> 数据来源弹弹play 的内容版权归各自所有；本项目仅作聚合展示，不存储或分发受版权保护的媒体。

---

## Star History

<!-- 自建实时图(oauth-proxy/functions/star/history.svg.js)。
     不用 star-history.com:它没命中缓存就现场去 GitHub 拉,超过自己 10 秒上限就回 500。 -->
<a href="https://github.com/zzzwannasleep/LinPlayer/stargazers">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://291277.xyz/star/history.svg?theme=dark" />
   <source media="(prefers-color-scheme: light)" srcset="https://291277.xyz/star/history.svg" />
   <img alt="Star History Chart" src="https://291277.xyz/star/history.svg" width="100%" />
 </picture>
</a>

## 项目活跃度

![Alt](https://repobeats.axiom.co/api/embed/4858243f2148dfeaa4e82f119fa918f3ec581a11.svg "Repobeats analytics image")

## 赞助

感谢在 [爱发电](https://afdian.com/a/zzzwannasleep) 支持 LinPlayer 的各位（名单实时更新）：

<p align="center">
  <a href="https://afdian.com/a/zzzwannasleep"><img src="https://291277.xyz/afdian/sponsors.svg" alt="爱发电赞助者"></a>
</p>

## 加入频道

Telegram 频道 [**@MikudesuChannels**](https://t.me/MikudesuChannels) —— 版本发布、更新预告与讨论。
