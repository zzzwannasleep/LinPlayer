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
  <a href="README.en.md">English</a> ·
  <b>日本語</b>
</p>

**LinPlayer** はクロスプラットフォームの **Emby** サードパーティクライアントです。全プラットフォーム共通の **Go コア**（Emby プロトコル、libmpv 再生制御、弾幕、リアルタイムフレーム補間、画質強化、マルチスレッド先読み、ダウンロード、プラグインエンジン）に、各プラットフォームのネイティブ UI を組み合わせています。
**Windows / Linux / Android スマートフォン・タブレット / Android TV** に対応し、v2.0 プラグインによる拡張も利用できます。Apple 系は対応予定なしです。

---

## 各プラットフォームの状況

| プラットフォーム | UI 構成 | 状況と説明 |
|:--|:--|:--|
| **Windows（ネイティブ版・新）** | Rust + Slint (`apps/windows-slint/`) | 活発に開発中。.NET ランタイム不要、GPU レンダリングとスプリング物理の滑らかなスクロール、ネイティブ埋め込み libmpv 映像層、右ドック式 OSD パネルを搭載。`scripts/pack-win-slint.sh` から単体ポータブル ZIP をビルド可能 |
| **Windows（デスクトップ版）** | C# + Avalonia (`apps/windows/`) | 安定版（CI リリースの既定ビルド）。インストール不要の ZIP で、データはすべて実行ファイルと同じ階層の `userdata/` に保存 |
| **Linux** | C# + Avalonia（`apps/windows/` と共通） | パッケージ作成・CLI・GUI のスモークテストを CI で検証済み。再生時はシステムの `libmpv` を動的ロード |
| **Android スマホ / タブレット** | Kotlin + Jetpack Compose (`apps/android/`) | 安定して利用可能。**mpv / ExoPlayer** の 2 つの再生コアを切り替え可能 |
| **Android TV** | Kotlin + Compose for TV (`apps/android/`) | 全画面が Go コアに接続済み。リモコンのフォーカス操作および LAN 内スマホ Web リモコンに対応。TV ボックス向け 32 ビット版を配布 |

> 2026-09-04 以降、本プロジェクトは旧 Rust + React/Tauri から **Go コア + 各プラットフォームのネイティブ UI** に移行しました。旧構成の最終状態はタグ [`rust-final`](https://github.com/zzzwannasleep/LinPlayer/tree/rust-final) にアーカイブされています。

---

## 主な機能

ビジネスロジックは共通の Go コア（`lpcore` 共有ライブラリ）に集約され、各プラットフォームはネイティブ UI のみを実装しています。下表の ⬜ は**コアには実装済みだが、そのプラットフォームの UI が未接続**であることを意味します。

| 機能 | 説明 | Windows | Linux | スマホ / タブレット | TV |
|:--|:--|:--:|:--:|:--:|:--:|
| **mpv フルフォーマットコア** | ハードウェアデコード；HDR / Dolby Vision のソフトデコード自動切替；PGS/SUP 画像字幕；libass フル効果；レジューム位置付き外部プレーヤー起動 | ✅ | ✅ | ✅ | ✅ |
| **ExoPlayer（第 2 コア）** | Android 専用、設定からいつでも切替可能 | — | — | ✅ | ✅ |
| **リアルタイムフレーム補間** | mpv ネイティブ GPU 時間平滑補間（追加ランタイム不要）；Windows は VapourSynth + DRBA / RIFE 2x〜4x AI 補間（DirectML / **NVIDIA TensorRT 加速パック**）；Android は OpenCL オプティカルフロー補間 | ✅ | ⬜ | ✅ | ✅ |
| **画質強化（超解像）** | Anime4K 公式 6 プリセット（Mode A / B / C / A+A / B+B / C+A）、解像度を問わず利用可能 | ✅ | ✅ | ✅ | ✅ |
| **弾幕** | DanDanPlay ほか複数ソース、話数の自動マッチング、NG ワード・速度・透明度・表示領域のカスタマイズ | ✅ | ✅ | ✅ | ✅ |
| **字幕** | Emby の内蔵 / 外部字幕切替・遅延・スタイル調整；公式プラグイン併用で AI 字幕翻訳・Whisper 文字起こしにも対応 | ✅ | ✅ | ✅ | ✅ |
| **ランキングと放送カレンダー** | TMDB / Bangumi ランキング；Bangumi / Bilibili 週間放送カレンダーと Emby ライブラリ内作品の自動照合（全ユーザーに開放） | ✅ | ✅ | ✅ | ✅ |
| **サーバー間レジュームと集約表示** | Emby への進捗報告（複数サーバーのうち最も進んだ位置を採用）；集約お気に入り、グローバル視聴履歴、横断検索 | ✅ | ✅ | ✅ | ✅ |
| **マルチスレッド先読み・ダウンロード** | 並列 Range 先読みローカルプロキシによる高速再生・シーク；マルチスレッド分割およびシーズン一括ダウンロード | ✅ | ✅ | ✅ | ✅ |
| **レート制限対策とネットワーク加速** | Emby 並列数制御・HTTP 429 クールダウン・ページング上限保護；複数回線管理、Cloudflare 最速 IP 測定 | ✅ | ✅ | ✅ | ✅ |
| **カスタムネットワークプロキシ** | 個別のプロキシ設定 | ✅ | ⬜ | ⬜ | ✅ |
| **プラグインシステム v2.0** | 組み込み goja サンドボックス、プラグインマーケット、クラッシュ時のセーフモード；データソース・ライブ・翻訳・同期・テーマ拡張に対応 | ✅ | ✅ | ✅ | ✅ |
| **ローカルフォルダー再生** | ローカルディレクトリを選んで直接閲覧・再生 | ✅ | ✅ | ✅ | ✅ |
| **サーバー一括追加・QR 移行** | 複数行テキストの一括解析インポート；クラウドを経由しない LAN 内 QR 設定移行（認証情報含む） | ✅ | ✅ | ⬜ | ⬜ |
| **スマホリモコン** | TV の QR コードを読み取り、LAN 内 Web 画面から操作・検索・サーバー追加 | — | — | — | ✅ |
| **ショートカットと CLI** | 再生画面のキーボード操作と一覧表示；ウィンドウなしの CLI（`LinPlayer call <コマンド> '<JSON>'`） | ✅ | ✅ | — | — |
| **アプリ内更新** | stable / pre-release の 2 チャンネル、プラットフォームとアーキテクチャを自動判別して上書き更新 | ✅ | ✅ | ✅ | ✅ |

<sub>✅ 利用可能 · ⬜ コア実装済み・UI 未接続 · — 対象外</sub>

---

## プラグインエコシステム

LinPlayer 本体（ホスト）は **Emby + ローカルメディア**に専念しており、クラウドストレージ、LAN ソース（SMB / WebDAV / FTP）、Ani-RSS は内蔵していません。
拡張機能は **v2.0 プラグインシステム**（仕様：[`plugin-system/SPEC.md`](plugin-system/SPEC.md)、中国語）から必要に応じて追加できます。公式リポジトリに含まれる主なプラグイン（**プラグイン自体はいかなる映像ソースも内蔵しません**）：

| プラグイン | 概要 |
|:--|:--|
| `linplayer/tvbox` | ユーザー自身の TVBox 購読設定や drpy ルールを取り込み、閲覧・横断検索・再生に対応 |
| `linplayer/live` | M3U / TXT ライブ配信、同名チャンネルの複数ソース自動切替、XMLTV 番組表・見逃し再生 |
| `linplayer/subtitle-translate` | AI 字幕翻訳（OpenAI 互換 / Anthropic / Baidu）とローカル Whisper 音声文字起こし（話数単位キャッシュ） |
| `linplayer/sync` | Trakt / Bangumi との視聴進捗・コレクション同期 |
| `linplayer/uhd` | UHD サイト向けの通信量確認・リクエスト・回線速度測定ヘルパー |
| `linplayer/rule-editor` | 隔離サンドボックス付きの drpy ルールエディター |
| `linplayer/theme-midnight` | 公式テーマプラグインのサンプル（デスクトップ / スマホ / TV） |
| `linplayer/devtools` | プラグイン開発者向けデバッグパネル（ログ・通信・UI ツリー・ストレージ） |

---

## ダウンロード

[**Releases**](https://github.com/zzzwannasleep/LinPlayer/releases) から入手できます：

| プラットフォーム | ファイル | 説明 |
|:--|:--|:--|
| Windows | `LinPlayer-Windows-v*.zip` | 解凍してそのまま実行、レジストリ非使用。同じフォルダーに上書き更新しても `userdata/` は保持されます |
| Linux | `LinPlayer-Linux-v*.zip` | x86_64 ポータブル ZIP。解凍して `./LinPlayer` を実行（システムの `libmpv` が必要） |
| Android スマホ / タブレット | `app-arm64-v8a-release.apk` | arm64-v8a |
| Android TV | `app-tv-armeabi-v7a-release.apk` | armeabi-v7a（32 ビット）。TV ボックスの対応アーキテクチャを事前にご確認ください |

**stable** と **pre-release** の 2 チャンネルがあり、「設定 → 更新を確認」から直接アップデートできます。
新しい **Rust + Slint ネイティブ Windows 版**を試す場合は、ソースから `bash scripts/pack-win-slint.sh` を実行して `LinPlayer-Windows-Native-v*.zip` をビルドできます。

### Linux には libmpv が必要

Linux 版は `libmpv` を同梱していません。実行時に `libmpv.so.2 → libmpv.so.1 → libmpv.so` の順でシステムのライブラリを探します：

| ディストリビューション | インストール |
|:--|:--|
| Debian / Ubuntu 24.04+ | `sudo apt install libmpv2` |
| Ubuntu 22.04 | `sudo apt install libmpv1` |
| Fedora | `sudo dnf install mpv-libs` |
| Arch Linux | `sudo pacman -S mpv` |

入っていなくても UI は起動します。再生時に `libmpv` 不足と上記のインストールコマンドが案内されます。

### コマンドライン

デスクトップ版の実行ファイルにはウィンドウを開かない CLI 入口があり、UI と同じ `userdata/` を共有しながらコアコマンドを直接呼び出して JSON を出力できます：

```bash
./LinPlayer commands                                     # 全コマンド一覧
./LinPlayer call system.capabilities                     # 単一コマンド実行
./LinPlayer call emby.listResume '{"limit": 5}'          # JSON 引数付き（emby.* は現在のセッションを自動付与）
echo '{"limit": 5}' | ./LinPlayer call emby.listResume - # 標準入力から引数を読む
./LinPlayer version
```

終了コード：`0` 成功、`1` コマンド失敗（stderr へ出力）、`2` 引数エラー、`130` 中断。Windows（`LinPlayer.exe`）ではリダイレクトまたはパイプ経由で出力を取得してください。

---

## スクリーンショット

### デスクトップ（Windows）

> 表示内容は [**UHD MEDIA**](https://www.uhdnow.com) によるものです。Linux 版の UI も Avalonia デスクトップ版と同じです。

<table>
  <tr>
    <td colspan="2"><img src="images/screenshots/pc-player.jpg" width="100%" alt="プレーヤー"><br><sub><b>プレーヤー</b> —— 弾幕・二言語字幕・画質強化・リアルタイム補間に対応</sub></td>
  </tr>
  <tr>
    <td width="50%"><img src="images/screenshots/pc-home.jpg" width="100%" alt="ホーム"><br><sub><b>ホーム</b></sub></td>
    <td width="50%"><img src="images/screenshots/pc-library.jpg" width="100%" alt="ライブラリ"><br><sub><b>ライブラリ</b></sub></td>
  </tr>
  <tr>
    <td><img src="images/screenshots/pc-series-detail.jpg" width="100%" alt="シリーズ詳細"><br><sub><b>シリーズ詳細</b></sub></td>
    <td><img src="images/screenshots/pc-movie-detail.jpg" width="100%" alt="映画詳細"><br><sub><b>映画詳細</b></sub></td>
  </tr>
  <tr>
    <td><img src="images/screenshots/pc-episode-detail.jpg" width="100%" alt="エピソード詳細"><br><sub><b>エピソード詳細</b></sub></td>
    <td><img src="images/screenshots/pc-add-server.jpg" width="100%" alt="サーバー追加"><br><sub><b>サーバー追加</b> —— 初回ログインと一括取り込み</sub></td>
  </tr>
</table>

### タブレット（Android）

> 表示内容は [**稳健115**](https://shop.wenjian.de) によるものです。

<table>
  <tr>
    <td width="33%"><img src="images/screenshots/tablet-home.jpg" width="100%" alt="ホーム"><br><sub><b>ホーム</b></sub></td>
    <td width="33%"><img src="images/screenshots/tablet-series-detail.jpg" width="100%" alt="シリーズ詳細"><br><sub><b>シリーズ詳細</b></sub></td>
    <td width="33%"><img src="images/screenshots/tablet-episode-detail.jpg" width="100%" alt="エピソード詳細"><br><sub><b>エピソード詳細</b></sub></td>
  </tr>
  <tr>
    <td><img src="images/screenshots/tablet-player.jpg" width="100%" alt="プレーヤー"><br><sub><b>プレーヤー</b></sub></td>
  </tr>
</table>

### スマートフォン（Android）

> 表示内容は [**ME MEDIA**](https://shop.mebimmer.de) によるものです。

<table>
  <tr>
    <td colspan="3"><img src="images/screenshots/phone-player.jpg" width="100%" alt="プレーヤー"><br><sub><b>プレーヤー</b> —— 横画面 OSD（画面比率 / バージョンと回線 / 音声トラック / 弾幕 / 字幕スタイル）</sub></td>
  </tr>
  <tr>
    <td width="33%"><img src="images/screenshots/phone-home.jpg" width="100%" alt="ホーム"><br><sub><b>ホーム</b></sub></td>
    <td width="33%"><img src="images/screenshots/phone-aggregate.jpg" width="100%" alt="集約ビュー"><br><sub><b>集約ビュー</b> —— サーバー横断のお気に入り・ダウンロード</sub></td>
    <td width="33%"><img src="images/screenshots/phone-series-detail.jpg" width="100%" alt="シリーズ詳細"><br><sub><b>シリーズ詳細</b></sub></td>
  </tr>
  <tr>
    <td><img src="images/screenshots/phone-settings.jpg" width="100%" alt="設定"><br><sub><b>設定</b></sub></td>
  </tr>
</table>

---

## 開発とリポジトリ構成

ローカルビルド、ツールチェーン、品質ゲートについては **[開発ドキュメント](DEVELOPMENT.md)**（中国語）を参照してください：

```text
core/                Go コア（lpcore 共有ライブラリ、C ABI 経由で各プラットフォームから利用）
apps/
  windows-slint/     Rust + Slint 新ネイティブ Windows クライアント
  windows/           C# + Avalonia デスクトップ版（Windows / Linux 共通）
  android/           Kotlin + Compose（スマホ / タブレット / TV 単一プロジェクト）
bindings/            docs/go-migration/COMMANDS.md から自動生成される C# / Kotlin / Rust バインディング
plugins/             公式プラグインソース（tvbox / live / subtitle-translate / sync / uhd / テーマ等）
scripts/             ビルド・パッケージ・ゲートスクリプト（pack-win.sh / pack-win-slint.sh / pack-linux.sh / pack-android.sh）
docs/                アーキテクチャ設計・コマンド契約・プラグイン仕様・開発ノート
```

---

## 免責事項

### コンテンツ・リソースについて

- LinPlayer は**純粋なローカルプレーヤー / サードパーティクライアント**であり、それ自体は**いかなる映像リソースも提供・保存・ホスト・配布しません**。コンテンツソースも内蔵していません。
- アプリ内で表示・再生されるすべてのメディアは、**ユーザー自身が追加したサーバー（Emby など）またはユーザー自身が設定した提供元**に由来し、その出所・著作権・適法性は**すべてユーザー自身の責任**です。
- **合法的に所有している、または利用を許諾されている**コンテンツのみを再生し、お住まいの国・地域の法令を遵守してください。利用者の不適切な使用に起因するいかなる紛争・損失・法的責任も**利用者自身が負う**ものとし、本プロジェクトおよび開発者とは一切関係ありません。
- 本プロジェクトは**無料・オープンソース・非営利**のソフトウェアであり、コンテンツの伝播からいかなる形でも利益を得ません。権利者の方がコンテンツを不適切とお考えの場合、問題は提供元にありますので、該当するリソース／サーバーの提供者へお問い合わせください。

### テレメトリとプライバシーについて

- **配布版（Windows / Linux / Android / Android TV）には匿名のクラッシュ報告（Sentry）が含まれます**：クラッシュ時にスタックトレース、OS とアプリのバージョン、ランダム生成の匿名インストール識別子（アクティブ端末数の集計のみに使用）を送信します。送信前にユーザーフォルダのパスを `~` に、URL 内の token / api_key を伏せ字に置き換えます。パフォーマンス計測・画面録画は行いません。ご自身でビルドした版には送信先が含まれず、一切送信しません。
- **クラッシュ後の次回起動時、クラッシュ情報と直近のログを自動で開発者に送信します**。エラー表示や設定のフィードバック機能も同じ経路を使い、送信前にサーバーアドレス・アカウント・トークン・ユーザー名を削除します。
- 私たちは**個人を特定できる情報を一切収集しません**：アカウント、パスワード、Cookie、トークン、サーバーアドレス、ライブラリの内容、視聴履歴、IP アドレスのいずれも収集せず、**画面録画も行動追跡も行いません**。
- クラッシュデータは**販売・共有したり、広告その他いかなる商業目的にも使用しません**。Sentry の保持ポリシー（既定で最長 90 日）に従って自動削除されます。

---

## ライセンス

[LICENSE](../LICENSE)

---

## 謝辞

LinPlayer は以下のオープンソースプロジェクト、メディアサービス、コアの肩の上に立っています：

### 再生・映像エンジン

- [mpv](https://github.com/mpv-player/mpv) / libmpv — 全フォーマット再生コア
- [shinchiro mpv-winbuild](https://github.com/shinchiro/mpv-winbuild-cmake) — Windows 向けフル機能 libmpv プリビルド（PGS/SUP デコーダー込み）
- [AndroidX Media3 / ExoPlayer](https://github.com/androidx/media) — Android で切り替えられる第 2 の再生コア
- [Anime4K](https://github.com/bloc97/Anime4K) — アニメ向けリアルタイム超解像 GLSL シェーダー
- [VapourSynth](https://github.com/vapoursynth/vapoursynth) / [RIFE](https://github.com/megvii-research/ECCV2022-RIFE) / [DRBA](https://github.com/routineLife1/DRBA) / [NVIDIA TensorRT](https://github.com/NVIDIA/TensorRT) — Windows AI リアルタイムフレーム補間パイプライン
- [mpv_PlayKit](https://github.com/hooke007/mpv_PlayKit) — 画質プリセットシェーダーの移植とドキュメント
- [AMD FidelityFX (FSR / CAS)](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK) — アップスケールとシャープ化シェーダー
- [NVIDIA Image Scaling](https://github.com/NVIDIAGameWorks/NVIDIAImageScaling) — NVScaler / NVSharpen シェーダー

### UI とランタイム

- [Go](https://go.dev) — 全プラットフォーム共通のビジネスコア
- [Rust](https://www.rust-lang.org) / [Slint](https://github.com/slint-ui/slint) — Windows 新ネイティブ版 UI フレームワーク
- [.NET 10](https://dotnet.microsoft.com) / [Avalonia](https://avaloniaui.net) — Windows と Linux のデスクトップ版
- [Kotlin](https://kotlinlang.org) / [Jetpack Compose](https://developer.android.com/compose) / Compose for TV — Android スマホ版と TV 版
- [goja](https://github.com/dop251/goja) — プラグインシステム組み込み JavaScript ランタイム
- [Fluent UI System Icons](https://github.com/microsoft/fluentui-system-icons)（MIT）— Linux 版アイコンフォントのグリフ提供元

### サービスとデータソース

- [Emby](https://emby.media/) — メディアサーバー
- [DanDanPlay](https://www.dandanplay.com/) — 弾幕データ
- [Bangumi (bgm.tv)](https://bgm.tv/) — 作品メタデータおよび放送カレンダーデータ

### Emby サーバー

UI デモと長期的なサポートを提供いただいた以下の Emby サーバーに感謝します：

- [UHD MEDIA](https://www.uhdnow.com) — デスクトップのスクリーンショット提供
- [稳健115](https://shop.wenjian.de) — タブレットのスクリーンショット提供
- [ME MEDIA](https://shop.mebimmer.de) — スマートフォンのスクリーンショット提供

### ネットワークとツール

- [CloudflareSpeedTest](https://github.com/XIU2/CloudflareSpeedTest) — Cloudflare 最速 IP 機能の着想元

> DanDanPlay のコンテンツの著作権はそれぞれの権利者に帰属します。本プロジェクトは集約・表示を行うのみで、著作権保護されたメディアの保存や配布は行いません。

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

## プロジェクトの活動

![Alt](https://repobeats.axiom.co/api/embed/4858243f2148dfeaa4e82f119fa918f3ec581a11.svg "Repobeats analytics image")

## スポンサー

[Afdian（爱发电）](https://afdian.com/a/zzzwannasleep) で LinPlayer を支援してくださっている皆様に感謝します（リストはリアルタイム更新）：

<p align="center">
  <a href="https://afdian.com/a/zzzwannasleep"><img src="https://291277.xyz/afdian/sponsors.svg" alt="Afdian スポンサー"></a>
</p>

## チャンネル

Telegram チャンネル [**@MikudesuChannels**](https://t.me/MikudesuChannels) —— リリース、更新予告、ディスカッション。
