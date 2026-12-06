# LinPlayer

<p align="center">
  <a href="https://github.com/zzzwannasleep/LinPlayer/stargazers"><img src="https://img.shields.io/github/stars/zzzwannasleep/LinPlayer?style=flat&logo=github&label=Stars" alt="Stars"></a>
  <a href="https://github.com/zzzwannasleep/LinPlayer/releases"><img src="https://img.shields.io/github/v/release/zzzwannasleep/LinPlayer?label=stable&color=blue" alt="Stable"></a>
  <a href="https://github.com/zzzwannasleep/LinPlayer/releases"><img src="https://img.shields.io/github/v/release/zzzwannasleep/LinPlayer?include_prereleases&label=pre-release&color=orange" alt="Pre-release"></a>
  <a href="https://github.com/zzzwannasleep/LinPlayer/releases"><img src="https://img.shields.io/github/downloads/zzzwannasleep/LinPlayer/total?label=downloads&color=green&logo=github" alt="Downloads"></a>
  <img src="https://img.shields.io/endpoint?url=https://291277.xyz/sentry/users&label=Active%20User" alt="Active User">
  <a href="https://github.com/zzzwannasleep/LinPlayer/blob/main/LICENSE"><img src="https://img.shields.io/github/license/zzzwannasleep/LinPlayer" alt="License"></a>
  <img src="https://img.shields.io/badge/Go-1.27-00ADD8?logo=go&logoColor=white" alt="Go">
  <img src="https://img.shields.io/badge/Rust-Slint-DEA584?logo=rust&logoColor=white" alt="Rust + Slint">
  <img src="https://img.shields.io/badge/C%23-.NET%2010-512BD4?logo=dotnet&logoColor=white" alt="C#">
  <img src="https://img.shields.io/badge/Avalonia-11-8B44AC" alt="Avalonia">
  <img src="https://img.shields.io/badge/Kotlin-Compose-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin">
  <a href="https://github.com/zzzwannasleep/LinPlayer/actions"><img src="https://img.shields.io/github/actions/workflow/status/zzzwannasleep/LinPlayer/build.yml?branch=main&label=build&logo=github" alt="Build"></a>
  <a href="https://t.me/MikudesuChannels"><img src="https://img.shields.io/badge/Telegram-MikudesuChannels-26A5E4?logo=telegram&logoColor=white" alt="Telegram"></a>
</p>

<p align="center">
  <a href="../README.md">简体中文</a> ·
  <b>English</b> ·
  <a href="README.ja.md">日本語</a>
</p>

**LinPlayer** is a cross-platform third-party **Emby** client: one shared **Go core** (handling Emby protocol, libmpv playback control, danmaku, real-time frame interpolation, image enhancement, multi-threaded prefetching, downloads, and the plugin runtime) paired with a native UI on each platform.
It supports **Windows / Linux / Android phone & tablet / Android TV**, with an extensible v2.0 plugin system. Apple platforms are not planned.

---

## Platform Status

| Platform | UI Stack | Status |
|:--|:--|:--|
| **Windows (Native · New)** | Rust + Slint (`apps/windows-slint/`) | Active development. Zero .NET runtime dependency, GPU-rendered spring-smooth scrolling, native embedded libmpv video surface, and right-docked animated OSD drawer; build standalone portable zips via `scripts/pack-win-slint.sh` |
| **Windows (Desktop)** | C# + Avalonia (`apps/windows/`) | Stable, default CI release target. Portable zip with all data stored in `userdata/` next to the executable |
| **Linux** | C# + Avalonia (shared with `apps/windows/`) | Packaging, CLI, and GUI smoke tests verified in CI; loads the system `libmpv` dynamically at runtime |
| **Android phone / tablet** | Kotlin + Jetpack Compose (`apps/android/`) | Stable. Dual playback engines (**mpv / ExoPlayer**) switchable in Settings |
| **Android TV** | Kotlin + Compose for TV (`apps/android/`) | Every page wired to the Go core, full remote-control focus navigation, and LAN phone web remote; ships a 32-bit build for TV boxes |

> Since 2026-09-04 the project runs on a **Go core + native UI per platform** instead of the legacy Rust + React/Tauri stack; the last legacy commit is archived at tag [`rust-final`](https://github.com/zzzwannasleep/LinPlayer/tree/rust-final).

---

## Features

Business logic lives in a single shared Go core (`lpcore` shared library) while each platform provides a native UI. A ⬜ below means **implemented in the core, not yet wired to that platform's UI**.

| Feature | Notes | Windows | Linux | Phone / tablet | TV |
|:--|:--|:--:|:--:|:--:|:--:|
| **mpv full-format core** | Hardware decode; HDR / Dolby Vision software-decode fallback; PGS/SUP graphic subtitles; full libass effects; external player launch with resume position | ✅ | ✅ | ✅ | ✅ |
| **ExoPlayer second engine** | Android only, switchable in Settings | — | — | ✅ | ✅ |
| **Frame interpolation** | Built-in mpv GPU temporal smoothing (zero extra downloads); Windows VapourSynth + DRBA / RIFE 2x–4x AI interpolation (DirectML / **NVIDIA TensorRT acceleration pack**); Android OpenCL optical flow | ✅ | ⬜ | ✅ | ✅ |
| **Image enhancement** | Six official Anime4K presets (Mode A / B / C / A+A / B+B / C+A), usable on any resolution | ✅ | ✅ | ✅ | ✅ |
| **Danmaku** | DanDanPlay and multiple sources, smart episode matching, block words, speed, opacity and display-area controls | ✅ | ✅ | ✅ | ✅ |
| **Subtitles** | Embedded / external Emby subtitles, track switching, delay, styling; AI translation & Whisper transcription via official plugin | ✅ | ✅ | ✅ | ✅ |
| **Discover & Airing Calendar** | TMDB / Bangumi rankings; Bangumi / Bilibili weekly schedule with automatic matching against playable Emby items (open to all users) | ✅ | ✅ | ✅ | ✅ |
| **Cross-server resume & aggregation** | Emby progress reporting where the furthest position across servers wins; aggregated favorites, global watch history & multi-source search | ✅ | ✅ | ✅ | ✅ |
| **Multi-threaded prefetch & downloads** | Local concurrent Range prefetch proxy for fast startup/seeking; multi-threaded ranged & whole-season downloads | ✅ | ✅ | ✅ | ✅ |
| **Rate-limit protection & networking** | Per-origin Emby request throttling, HTTP 429 cooldown & paging cap; multi-line management and Cloudflare best-IP speed test | ✅ | ✅ | ✅ | ✅ |
| **Custom network proxy** | Configurable proxy rules | ✅ | ⬜ | ⬜ | ✅ |
| **Plugin system v2.0** | Sandboxed goja JS runtime, plugin marketplace, crash safe-mode; supports sources, live TV, subtitle translation, sync & themes | ✅ | ✅ | ✅ | ✅ |
| **Local folder playback** | Pick any local directory to browse and play directly | ✅ | ✅ | ✅ | ✅ |
| **Bulk import & QR migration** | Paste multi-line server configs for one-pass import; LAN QR config transfer (credentials included, no cloud) | ✅ | ✅ | ⬜ | ⬜ |
| **Phone remote** | Scan the TV QR code to control, search, and add servers from a LAN web page | — | — | — | ✅ |
| **Shortcuts & CLI** | Full keyboard shortcuts + cheat sheet; windowless CLI (`LinPlayer call <command> '<JSON>'`) | ✅ | ✅ | — | — |
| **In-app updates** | Dual channels (stable / pre-release), picks the matching platform & ABI automatically | ✅ | ✅ | ✅ | ✅ |

<sub>✅ wired and usable · ⬜ in the core, UI not wired on this platform · — not applicable</sub>

---

## Plugin Ecosystem

The LinPlayer host focuses strictly on **Emby + local folders**; cloud drives, LAN protocols (SMB / WebDAV / FTP), and Ani-RSS are not built in.
Additional features live in the **v2.0 plugin system** (see [`plugin-system/SPEC.md`](plugin-system/SPEC.md), Chinese). Official plugins in `plugins/` (**none bundle any media sources**):

| Plugin | Description |
|:--|:--|
| `linplayer/tvbox` | Import user-supplied TVBox subscriptions or drpy rules for browsing, aggregated search, and playback |
| `linplayer/live` | M3U / TXT live streams, multi-source channel merging with failover, XMLTV EPG & catch-up |
| `linplayer/subtitle-translate` | AI subtitle translation (OpenAI-compatible / Anthropic / Baidu) and local Whisper transcription with per-episode caching |
| `linplayer/sync` | Trakt / Bangumi watch progress & collection sync |
| `linplayer/uhd` | Traffic quota, media requests, and line speed test helper for UHD sites |
| `linplayer/rule-editor` | Interactive drpy rule editor with an isolated test sandbox |
| `linplayer/theme-midnight` | Official theme plugin examples (Desktop / Phone / TV) |
| `linplayer/devtools` | Plugin developer inspector (logs, network, UI tree, and storage) |

---

## Download

Grab release builds from [**Releases**](https://github.com/zzzwannasleep/LinPlayer/releases):

| Platform | File | Notes |
|:--|:--|:--|
| Windows | `LinPlayer-Windows-v*.zip` | Portable zip, no registry writes; overwrite the same folder to upgrade while keeping `userdata/` |
| Linux | `LinPlayer-Linux-v*.zip` | x86_64 portable zip; unzip and run `./LinPlayer`. Requires system `libmpv` (see below) |
| Android phone / tablet | `app-arm64-v8a-release.apk` | arm64-v8a |
| Android TV | `app-tv-armeabi-v7a-release.apk` | armeabi-v7a (32-bit); verify your TV box supports this ABI |

Two update channels: **stable** and **pre-release**. Use *Settings → Check for updates* to upgrade in place.
To try the new native **Rust + Slint Windows** client from source, run `bash scripts/pack-win-slint.sh` to build `LinPlayer-Windows-Native-v*.zip`.

### Linux needs libmpv

The Linux package does not bundle `libmpv`. At runtime it searches for `libmpv.so.2 → libmpv.so.1 → libmpv.so`:

| Distro | Install |
|:--|:--|
| Debian / Ubuntu 24.04+ | `sudo apt install libmpv2` |
| Ubuntu 22.04 | `sudo apt install libmpv1` |
| Fedora | `sudo dnf install mpv-libs` |
| Arch Linux | `sudo pacman -S mpv` |

Without it the UI still opens; starting playback reports missing `libmpv` along with the commands above.

### Command line

The desktop executable includes a windowless CLI that calls core commands directly and prints JSON, sharing the same `userdata/` as the UI:

```bash
./LinPlayer commands                                     # list every command
./LinPlayer call system.capabilities                     # call one command
./LinPlayer call emby.listResume '{"limit": 5}'          # JSON args; emby.* auto-attaches current session
echo '{"limit": 5}' | ./LinPlayer call emby.listResume - # read arguments from stdin
./LinPlayer version
```

Exit codes: `0` success, `1` command failed (error on stderr), `2` usage error, `130` interrupted. On Windows (`LinPlayer.exe`), read stdout via redirect or pipe.

---

## Screenshots

### Desktop (Windows)

> Content shown courtesy of [**UHD MEDIA**](https://www.uhdnow.com). The Linux UI matches the Avalonia desktop edition.

<table>
  <tr>
    <td colspan="2"><img src="images/screenshots/pc-player.jpg" width="100%" alt="Player"><br><sub><b>Player</b> — danmaku, dual subtitles, image enhancement, and frame interpolation</sub></td>
  </tr>
  <tr>
    <td width="50%"><img src="images/screenshots/pc-home.jpg" width="100%" alt="Home"><br><sub><b>Home</b></sub></td>
    <td width="50%"><img src="images/screenshots/pc-library.jpg" width="100%" alt="Library"><br><sub><b>Library</b></sub></td>
  </tr>
  <tr>
    <td><img src="images/screenshots/pc-series-detail.jpg" width="100%" alt="Series detail"><br><sub><b>Series Detail</b></sub></td>
    <td><img src="images/screenshots/pc-movie-detail.jpg" width="100%" alt="Movie detail"><br><sub><b>Movie Detail</b></sub></td>
  </tr>
  <tr>
    <td><img src="images/screenshots/pc-episode-detail.jpg" width="100%" alt="Episode detail"><br><sub><b>Episode Detail</b></sub></td>
    <td><img src="images/screenshots/pc-add-server.jpg" width="100%" alt="Add server"><br><sub><b>Add Server</b> — first-run login and bulk import</sub></td>
  </tr>
</table>

### Tablet (Android)

> Content shown courtesy of [**稳健115**](https://shop.wenjian.de).

<table>
  <tr>
    <td width="33%"><img src="images/screenshots/tablet-home.jpg" width="100%" alt="Home"><br><sub><b>Home</b></sub></td>
    <td width="33%"><img src="images/screenshots/tablet-series-detail.jpg" width="100%" alt="Series detail"><br><sub><b>Series Detail</b></sub></td>
    <td width="33%"><img src="images/screenshots/tablet-episode-detail.jpg" width="100%" alt="Episode detail"><br><sub><b>Episode Detail</b></sub></td>
  </tr>
  <tr>
    <td><img src="images/screenshots/tablet-player.jpg" width="100%" alt="Player"><br><sub><b>Player</b></sub></td>
  </tr>
</table>

### Phone (Android)

> Content shown courtesy of [**ME MEDIA**](https://shop.mebimmer.de).

<table>
  <tr>
    <td colspan="3"><img src="images/screenshots/phone-player.jpg" width="100%" alt="Player"><br><sub><b>Player</b> — landscape OSD with aspect ratio, version &amp; line, audio tracks, danmaku, and subtitle styling</sub></td>
  </tr>
  <tr>
    <td width="33%"><img src="images/screenshots/phone-home.jpg" width="100%" alt="Home"><br><sub><b>Home</b></sub></td>
    <td width="33%"><img src="images/screenshots/phone-aggregate.jpg" width="100%" alt="Aggregate"><br><sub><b>Aggregate View</b> — favorites and downloads across servers</sub></td>
    <td width="33%"><img src="images/screenshots/phone-series-detail.jpg" width="100%" alt="Series detail"><br><sub><b>Series Detail</b></sub></td>
  </tr>
  <tr>
    <td><img src="images/screenshots/phone-settings.jpg" width="100%" alt="Settings"><br><sub><b>Settings</b></sub></td>
  </tr>
</table>

---

## Development

See the **[development docs](DEVELOPMENT.md)** (Chinese) for local builds, toolchains, and quality gates. Repository overview:

```text
core/                Go core, compiled to the lpcore shared library via C ABI
apps/
  windows-slint/     New native Rust + Slint Windows client
  windows/           C# + Avalonia desktop client (Windows & Linux)
  android/           Kotlin + Compose client (phone, tablet & TV)
bindings/            Generated C# / Kotlin / Rust command bindings from docs/go-migration/COMMANDS.md
plugins/             Official plugins (tvbox, live, subtitle-translate, sync, uhd, themes, etc.)
scripts/             Build, packaging, and gate scripts (pack-win.sh / pack-win-slint.sh / pack-linux.sh / pack-android.sh)
docs/                Architecture specs, command contracts, plugin docs, and engineering notes
```

---

## Disclaimer

### About Content & Media

- LinPlayer is a **purely local player / third-party client**. It **does not provide, store, host, or distribute any video content**, and ships with no built-in content sources.
- All media shown and played inside the app comes from **servers the user adds themselves (e.g. Emby) or sources the user configures themselves**. The origin, copyright, and legality of that content **are solely the user's responsibility**.
- Please only play content you **lawfully own or are authorized to access**, and comply with the laws and regulations of your country/region. Any dispute, loss, or legal liability arising from improper use **is borne solely by the user** and is unrelated to this project or its developers.
- This project is **free, open-source, and non-profit**; it makes no money from content distribution in any form. If a rights holder finds certain content inappropriate, the issue lies with the content's source — please contact the corresponding resource/server provider.

### About Telemetry & Privacy

- **Releases (Windows / Linux / Android / Android TV) include anonymous crash reporting (Sentry)**: on a crash they send the stack trace, OS and app version, and a randomly generated anonymous install ID (used only to count active devices). Your home-folder path is replaced with `~` and tokens / api_keys in URLs are stripped before anything leaves the device; no performance tracing, no screen recording. Builds you compile yourself carry no reporting address and report nothing.
- **After a crash, the next launch automatically sends the crash details and recent logs to the developer**; the feedback action on errors and Settings use the same path. Server addresses, accounts, tokens, and your username are stripped first.
- We **never collect any information that can identify you personally**: no accounts, passwords, cookies, tokens, server addresses, library contents, watch history, or IP addresses. **No screen recording, no behavior tracking.**
- Crash data **is never sold, shared, or used for advertising or any commercial purpose**, and is deleted per Sentry's retention policy (up to 90 days by default).

---

## License

[LICENSE](../LICENSE)

---

## Acknowledgements

LinPlayer stands on the shoulders of these open-source projects, media services, and engines:

### Player & Video Engines

- [mpv](https://github.com/mpv-player/mpv) / libmpv — full-format playback core
- [shinchiro mpv-winbuild](https://github.com/shinchiro/mpv-winbuild-cmake) — full-featured libmpv prebuilds for Windows (with PGS/SUP decoders)
- [AndroidX Media3 / ExoPlayer](https://github.com/androidx/media) — switchable second engine on Android
- [Anime4K](https://github.com/bloc97/Anime4K) — real-time anime upscaling GLSL shaders
- [VapourSynth](https://github.com/vapoursynth/vapoursynth) / [RIFE](https://github.com/megvii-research/ECCV2022-RIFE) / [DRBA](https://github.com/routineLife1/DRBA) / [NVIDIA TensorRT](https://github.com/NVIDIA/TensorRT) — Windows AI real-time frame interpolation pipeline
- [mpv_PlayKit](https://github.com/hooke007/mpv_PlayKit) — quality-preset shader ports and documentation
- [AMD FidelityFX (FSR / CAS)](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK) — upscaling and sharpening shaders
- [NVIDIA Image Scaling](https://github.com/NVIDIAGameWorks/NVIDIAImageScaling) — NVScaler / NVSharpen shaders

### UI & Runtimes

- [Go](https://go.dev) — shared business core across all platforms
- [Rust](https://www.rust-lang.org) / [Slint](https://github.com/slint-ui/slint) — new native Windows UI framework
- [.NET 10](https://dotnet.microsoft.com) / [Avalonia](https://avaloniaui.net) — Windows and Linux desktop app
- [Kotlin](https://kotlinlang.org) / [Jetpack Compose](https://developer.android.com/compose) / Compose for TV — Android phone and TV apps
- [goja](https://github.com/dop251/goja) — embedded JavaScript runtime for the plugin system
- [Fluent UI System Icons](https://github.com/microsoft/fluentui-system-icons) (MIT) — glyph source for the Linux icon font

### Services & Data Sources

- [Emby](https://emby.media/) — media server
- [DanDanPlay](https://www.dandanplay.com/) — danmaku data
- [Bangumi (bgm.tv)](https://bgm.tv/) — anime metadata and airing calendar data

### Emby Servers

Thanks to the following Emby servers for providing UI demos and long-term support:

- [UHD MEDIA](https://www.uhdnow.com) — desktop screenshots content
- [稳健115](https://shop.wenjian.de) — tablet screenshots content
- [ME MEDIA](https://shop.mebimmer.de) — phone screenshots content

### Network & Tools

- [CloudflareSpeedTest](https://github.com/XIU2/CloudflareSpeedTest) — inspiration for Cloudflare best-IP testing

> Content from DanDanPlay remains the copyright of its respective owners; this project only aggregates and displays it, and does not store or distribute copyrighted media.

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

## Project Activity

![Alt](https://repobeats.axiom.co/api/embed/4858243f2148dfeaa4e82f119fa918f3ec581a11.svg "Repobeats analytics image")

## Sponsors

Thanks to everyone supporting LinPlayer on [Afdian](https://afdian.com/a/zzzwannasleep) (list updated in real time):

<p align="center">
  <a href="https://afdian.com/a/zzzwannasleep"><img src="https://291277.xyz/afdian/sponsors.svg" alt="Afdian sponsors"></a>
</p>

## Join the Channel

Telegram channel [**@MikudesuChannels**](https://t.me/MikudesuChannels) — releases, previews and discussion.
