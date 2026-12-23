<div align="center">

# LinPlayer

A cross-platform native **Emby** client for **Windows, Android Phone, and Android TV**.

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
  <a href="../README.md">简体中文</a> ·
  <b>English</b> ·
  <a href="README.ja.md">日本語</a>
</p>

</div>

---

## What It's Like to Use

The idea behind LinPlayer is straightforward: keep the heavy lifting — Emby protocol, playback control, danmaku, upscaling & frame interpolation, prefetching, and downloads — in one shared **Go core**, and build a proper native UI for Windows, Android phones, and Android TV.

- **Plays everything reliably**
  Built around `libmpv` on every platform, with hardware decoding, HDR and Dolby Vision software fallback, PGS/SUP graphic subtitles, and full `libass` styling out of the box. Android also lets you switch to `ExoPlayer` anytime. Multi-threaded range prefetch keeps startup and seeking snappy, and you can cache single episodes or whole seasons locally.
- **Upscaling & frame interpolation built in**
  Includes all six official Anime4K presets plus FSR / CAS / NIS shaders ready to toggle. Built-in mpv GPU temporal interpolation works without extra downloads, and Windows additionally supports VapourSynth + DRBA / RIFE (DirectML / NVIDIA TensorRT) 2x–4x AI frame interpolation.
- **Built for multi-server setups**
  If you juggle multiple Emby servers, LinPlayer brings them together with an aggregated view, cross-server search, furthest-position resume across servers, multi-line switching, and Cloudflare best-IP testing. Per-origin request throttling and automatic HTTP 429 cooldown help keep your servers happy.
- **Smooth watching & tracking**
  Multi-source danmaku (including DanDanPlay) with automatic episode matching and customizable filters. TMDB / Bangumi rankings and a weekly airing calendar automatically highlight what is already playable in your library. Supports Trakt, Ducklog, and Bangumi sync — plus one-click migration from Trakt to Ducklog.
- **Native feel on each screen**
  - **Windows** (Rust + Slint): Fast native desktop app with full keyboard shortcuts. Portable zip with everything kept in `userdata/` next to the exe.
  - **Android Phone** (Jetpack Compose): Immersive poster views and a clean landscape OSD built for touch.
  - **Android TV** (Compose for TV): Full D-pad navigation, plus a QR code web remote so you can enter server URLs, search, and control playback from your phone instead of typing with a TV remote.

---

## Download

Grab the build for your platform from [**Releases**](https://github.com/zzzwannasleep/LinPlayer/releases):

- **Windows**: Download `LinPlayer-Windows-*.zip`, unzip, and run. No registry entries — accounts and settings stay in `userdata/` next to the executable, so upgrading is just extracting over the same folder.
- **Android Phone**: Download `app-arm64-v8a-release.apk` (64-bit).
- **Android TV**: Download `app-tv-armeabi-v7a-release.apk` (32-bit, compatible with most TV boxes).

Once installed, you can update in place via *Settings → Check for updates* and switch between `stable` and `pre-release` channels anytime.

---

## Screenshots

### Desktop (Windows)

> Media shown in screenshots is from [**UHD MEDIA**](https://www.uhdnow.com).

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="images/screenshots/pc-player.jpg" width="100%" alt="Windows Player"><br>
      <sub><b>Player</b> — Danmaku, bilingual subtitles, upscaling, and real-time frame interpolation</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="images/screenshots/pc-home.jpg" width="100%" alt="Windows Home"><br>
      <sub><b>Home</b></sub>
    </td>
    <td width="50%" align="center">
      <img src="images/screenshots/pc-library.jpg" width="100%" alt="Windows Library"><br>
      <sub><b>Library</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="images/screenshots/pc-series-detail.jpg" width="100%" alt="Windows Series Detail"><br>
      <sub><b>Series Detail</b></sub>
    </td>
    <td align="center">
      <img src="images/screenshots/pc-episode-detail.jpg" width="100%" alt="Windows Episode List"><br>
      <sub><b>Episode List</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="images/screenshots/pc-discover.jpg" width="100%" alt="Windows Discover"><br>
      <sub><b>Discover Rankings</b></sub>
    </td>
    <td align="center">
      <img src="images/screenshots/pc-calendar.jpg" width="100%" alt="Windows Airing Calendar"><br>
      <sub><b>Airing Calendar</b></sub>
    </td>
  </tr>
</table>

### TV (Android TV)

> Media shown in screenshots is from [**稳健115**](https://shop.wenjian.de).

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="images/screenshots/tv-player.jpg" width="100%" alt="TV Player"><br>
      <sub><b>Player</b> — Press Down on the remote to open the version, episodes, season, and settings dock</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="images/screenshots/tv-home.jpg" width="100%" alt="TV Home"><br>
      <sub><b>Home</b></sub>
    </td>
    <td width="50%" align="center">
      <img src="images/screenshots/tv-library.jpg" width="100%" alt="TV Library"><br>
      <sub><b>Libraries</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="images/screenshots/tv-discover.jpg" width="100%" alt="TV Poster Wall"><br>
      <sub><b>Poster Wall & Filters</b></sub>
    </td>
    <td align="center">
      <img src="images/screenshots/tv-series-detail.jpg" width="100%" alt="TV Series Detail"><br>
      <sub><b>Series Detail & Similar</b></sub>
    </td>
  </tr>
</table>

### Phone (Android)

> Media shown in screenshots is from [**ME MEDIA**](https://shop.mebimmer.de).

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="images/screenshots/phone-player.jpg" width="100%" alt="Phone Player"><br>
      <sub><b>Player</b> — Landscape OSD with quick panels for aspect ratio, version/line, audio, danmaku, and subtitles</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="images/screenshots/phone-home.jpg" width="100%" alt="Phone Home"><br>
      <sub><b>Home</b></sub>
    </td>
    <td width="50%" align="center">
      <img src="images/screenshots/phone-series-detail.jpg" width="100%" alt="Phone Detail"><br>
      <sub><b>Detail</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="images/screenshots/phone-aggregate.jpg" width="100%" alt="Phone Aggregate View"><br>
      <sub><b>Aggregate View</b></sub>
    </td>
    <td align="center">
      <img src="images/screenshots/phone-settings.jpg" width="100%" alt="Phone Settings"><br>
      <sub><b>Settings</b></sub>
    </td>
  </tr>
</table>

---

## Development & Repository Layout

See **[docs/DEVELOPMENT.md](DEVELOPMENT.md)** for environment setup, checks, and build instructions.

```text
LinPlayer/
├── core/                  # Shared Go core compiled into lpcore via C ABI
├── apps/
│   ├── windows-slint/     # Rust + Slint native Windows frontend
│   └── android/           # Kotlin + Compose (Android Phone / TV unified project)
├── bindings/              # Generated command bindings from docs/go-migration/COMMANDS.md (Rust / Kotlin)
├── scripts/               # Build, packaging, and gate check scripts (pack-win-slint.sh / pack-android.sh)
└── docs/                  # Architecture docs, command contracts, and guides
```

---

## Disclaimer & Privacy

### Content & Media

- LinPlayer is a **local media player and third-party client**. It **does not provide, store, host, or distribute any media content**, nor does it bundle any content sources.
- All media displayed and played originates from **servers (such as Emby) or local files configured by the user**. Users are solely responsible for the origin, copyright, and legality of their media.
- Please use LinPlayer only for content you **legally own or are authorized to access**, and comply with local laws and regulations. Any disputes, losses, or legal liabilities resulting from misuse rest solely with the user.
- This project is **free, open-source, and non-profit**. If any copyright holder has concerns regarding specific content, please contact the corresponding media server or source provider directly.

### Telemetry & Privacy

- **Anonymous Crash Reporting (Sentry)**: Official release builds submit crash stack traces, OS/app version, and a randomly generated anonymous installation ID (used solely to count active installations). Local user paths are redacted to `~` and `token` / `api_key` parameters are stripped before transmission. Performance tracing and session replay are disabled. Self-built binaries contain no reporting endpoint and send nothing.
- **Crash Logs & Feedback**: On the next launch after a crash, diagnostic logs are sent automatically; the in-app *Feedback* and *Send logs to developer* actions use the same channel. Server URLs, accounts, tokens, and usernames are scrubbed locally before upload.
- **Zero Personal Data Collection**: We never collect accounts, passwords, cookies, tokens, server addresses, library contents, watch history, IP addresses, or behavioral analytics.
- **Retention**: Crash reports are never sold, shared, or used for advertising, and are automatically deleted under Sentry's retention policy (up to 90 days).

---

## Acknowledgments

LinPlayer stands on the shoulders of the following open-source projects, tools, services, and community partners:

### Playback & Video Engines

- [**mpv**](https://github.com/mpv-player/mpv) / **libmpv** — Full-format playback core
- [**shinchiro mpv-winbuild-cmake**](https://github.com/shinchiro/mpv-winbuild-cmake) — Pre-built Windows libmpv binaries (including PGS/SUP decoders)
- [**AndroidX Media3 / ExoPlayer**](https://github.com/androidx/media) — Alternate playback engine on Android
- [**Anime4K**](https://github.com/bloc97/Anime4K) — Real-time anime upscaling GLSL shaders
- [**VapourSynth**](https://github.com/vapoursynth/vapoursynth) / [**RIFE**](https://github.com/megvii-research/ECCV2022-RIFE) / [**DRBA**](https://github.com/routineLife1/DRBA) / [**NVIDIA TensorRT**](https://github.com/NVIDIA/TensorRT) — Windows AI real-time frame interpolation pipeline
- [**mpv_PlayKit**](https://github.com/hooke007/mpv_PlayKit) — Quality preset shader ports and documentation
- [**AMD FidelityFX (FSR / CAS)**](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK) — Upscaling and sharpening shaders
- [**NVIDIA Image Scaling**](https://github.com/NVIDIAGameWorks/NVIDIAImageScaling) — NVScaler / NVSharpen shaders

### Languages, UI Frameworks & Core Libraries

- [**Go**](https://go.dev) — Shared cross-platform business core
- [**Rust**](https://www.rust-lang.org) / [**Slint**](https://github.com/slint-ui/slint) — Native Windows desktop UI framework
- [**Kotlin**](https://kotlinlang.org) / [**Jetpack Compose**](https://developer.android.com/compose) / **Compose for TV** — Android phone and TV UI frameworks
- [**Coil**](https://github.com/coil-kt/coil) — Asynchronous image loading and caching on Android
- [**Haze**](https://github.com/chrisbanes/haze) — Glassmorphism blur effects for Jetpack Compose
- [**goja**](https://github.com/dop251/goja) — Embedded JavaScript sandbox runtime
- [**esbuild**](https://github.com/evanw/esbuild) — JavaScript bundler and build toolchain
- [**mihomo (Clash Meta)**](https://github.com/MetaCubeX/mihomo) — Built-in custom network proxy core

### Services, Sync & Data Sources

- [**Emby**](https://emby.media/) — Media server platform and protocol ecosystem
- [**Ducklog**](https://ducklog.feifeiduck.cn/?ref=LINPLAYER) — Trakt API-compatible watch-tracking service with direct sync and one-click Trakt migration in LinPlayer; signing up via the link or using referral code `LINPLAYER` helps support ongoing maintenance
- [**Trakt**](https://trakt.tv/) — Watch progress and collection sync service
- [**TMDB (The Movie Database)**](https://www.themoviedb.org/) — Metadata and Discover trending lists
- [**Bangumi (bgm.tv)**](https://bgm.tv/) — Anime titles, rankings, airing calendar, and progress sync
- [**DanDanPlay**](https://www.dandanplay.com/) — Danmaku data aggregation source
- [**Sentry**](https://sentry.io/) — Anonymous crash reporting for release builds

### Networking & Tools

- [**CloudflareSpeedTest**](https://github.com/XIU2/CloudflareSpeedTest) — Inspiration and reference for Cloudflare best-IP speed testing
- [**Whisper**](https://github.com/openai/whisper) — Local AI speech-to-text subtitle transcription support

### Emby Server Partners

Thanks to the following Emby servers for providing demo media for screenshots and ongoing support:

- [**UHD MEDIA**](https://www.uhdnow.com) — Desktop screenshots
- [**稳健115**](https://shop.wenjian.de) — TV screenshots
- [**ME MEDIA**](https://shop.mebimmer.de) — Phone screenshots

> <sub>All third-party data (such as DanDanPlay, TMDB, and Bangumi) remains the copyright of its respective owners; LinPlayer only aggregates and displays metadata without storing or distributing copyrighted media.</sub>

---

## License

Released under the [**GNU Affero General Public License v3.0 (AGPL-3.0)**](../LICENSE).

---

## Community & Sponsors

### Telegram Channel

[**@MikudesuChannels**](https://t.me/MikudesuChannels) — release announcements, previews, and discussion.

### Sponsors

Thanks to everyone supporting LinPlayer on [**Afdian**](https://afdian.com/a/zzzwannasleep) (updated live):

<p align="center">
  <a href="https://afdian.com/a/zzzwannasleep"><img src="https://291277.xyz/afdian/sponsors.svg" alt="Afdian Sponsors"></a>
</p>

### Star History

<a href="https://github.com/zzzwannasleep/LinPlayer/stargazers">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://291277.xyz/star/history.svg?theme=dark" />
    <source media="(prefers-color-scheme: light)" srcset="https://291277.xyz/star/history.svg" />
    <img alt="Star History Chart" src="https://291277.xyz/star/history.svg" width="100%" />
  </picture>
</a>

### Repository Activity

![Repobeats analytics](https://repobeats.axiom.co/api/embed/4858243f2148dfeaa4e82f119fa918f3ec581a11.svg "Repobeats analytics image")
