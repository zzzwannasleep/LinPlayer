<div align="center">

# LinPlayer

**Windows / Android スマホ / Android TV** 向けのクロスプラットフォーム **Emby** ネイティブクライアント。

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
  <a href="README.en.md">English</a> ·
  <b>日本語</b>
</p>

</div>

---

## 使い心地と特徴

LinPlayer の設計はシンプルです。Emby プロトコル、再生制御、弾幕、超解像・フレーム補間、先読みダウンロードといった重い処理を共通の **Go コア**にまとめ、Windows・Android スマホ・Android TV それぞれに使い慣れたネイティブ UI を用意しています。

- **何でも安定して再生できる**
  全プラットフォームに `libmpv` を内蔵。ハードウェアデコード、HDR / Dolby Vision のソフトデコード自動切替、PGS/SUP 画像字幕、libass 特効字幕にそのまま対応します。Android では設定から `ExoPlayer` にも切り替え可能。マルチスレッド先読みにより再生開始やシークも快適で、エピソード単位・シーズン一括のキャッシュにも対応しています。
- **超解像とフレーム補間を標準搭載**
  Anime4K 公式 6 プリセットと FSR / CAS / NIS シェーダーを内蔵し、ワンクリックで適用可能。追加ランタイム不要の mpv GPU 時間平滑補間に加え、Windows では VapourSynth + DRBA / RIFE（DirectML / NVIDIA TensorRT）による 2x〜4x AI フレーム補間も利用できます。
- **複数サーバー運用にも配慮**
  複数の Emby サーバーを使い分けていても、集約ビューや横断検索、同一作品の最新進捗レジューム、複数回線切替、Cloudflare 最速 IP 測定をまとめて扱えます。並列数制限と HTTP 429 自動クールダウンにより、サーバーへの負荷やレート制限も抑えます。
- **視聴と記録がシームレス**
  DanDanPlay など複数ソースの弾幕を話数に合わせて自動マッチ。TMDB / Bangumi ランキングや週間放送カレンダーでは、ライブラリ内にある再生可能な作品を自動で紐づけて表示します。Trakt・Ducklog・Bangumi の視聴進捗同期に対応し、Trakt から Ducklog へのワンクリック移行も可能です。
- **端末ごとの操作感に最適化**
  - **Windows**（Rust + Slint）：軽快なネイティブデスクトップ版。フルキーボード操作に対応し、解凍するだけで使えるポータブル構成（データは同階層の `userdata/` に保存）。
  - **Android スマホ**（Jetpack Compose）：没入感のあるポスター UI と横画面 OSD で、片手閲覧から視聴までスムーズ。
  - **Android TV**（Compose for TV）：リモコンのフォーカス操作に完全対応。画面の QR コードをスマホで読み取れば、サーバー入力・検索・リモコン操作をスマホのブラウザーから行えます。

---

## ダウンロード

[**Releases**](https://github.com/zzzwannasleep/LinPlayer/releases) からお使いの端末向けのビルドをダウンロードしてください：

- **Windows**：`LinPlayer-Windows-*.zip` を解凍して実行するだけです。レジストリは使用せず、設定とアカウントはすべて同階層の `userdata/` に保存されるため、アップデート時はそのまま上書きできます。
- **Android スマホ**：`app-arm64-v8a-release.apk`（64 ビット）。
- **Android TV**：`app-tv-armeabi-v7a-release.apk`（32 ビット、多くの TV ボックス向け）。

導入後は「設定 → 更新を確認」からアプリ内で直接アップデートでき、`stable`（安定版）と `pre-release`（先行版）を自由に切り替えられます。

---

## スクリーンショット

### デスクトップ（Windows）

> スクリーンショット内のコンテンツ提供：[**UHD MEDIA**](https://www.uhdnow.com)

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="images/screenshots/pc-player.jpg" width="100%" alt="Windows 再生画面"><br>
      <sub><b>再生画面</b> — 弾幕・二言語字幕・画質強化・リアルタイムフレーム補間</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="images/screenshots/pc-home.jpg" width="100%" alt="Windows ホーム"><br>
      <sub><b>ホーム</b></sub>
    </td>
    <td width="50%" align="center">
      <img src="images/screenshots/pc-library.jpg" width="100%" alt="Windows ライブラリ"><br>
      <sub><b>ライブラリ</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="images/screenshots/pc-series-detail.jpg" width="100%" alt="Windows シリーズ詳細"><br>
      <sub><b>シリーズ詳細</b></sub>
    </td>
    <td align="center">
      <img src="images/screenshots/pc-episode-detail.jpg" width="100%" alt="Windows エピソード一覧"><br>
      <sub><b>エピソード一覧</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="images/screenshots/pc-discover.jpg" width="100%" alt="Windows ランキング"><br>
      <sub><b>ランキング</b></sub>
    </td>
    <td align="center">
      <img src="images/screenshots/pc-calendar.jpg" width="100%" alt="Windows 放送カレンダー"><br>
      <sub><b>放送カレンダー</b></sub>
    </td>
  </tr>
</table>

### テレビ（Android TV）

> スクリーンショット内のコンテンツ提供：[**稳健115**](https://shop.wenjian.de)

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="images/screenshots/tv-player.jpg" width="100%" alt="TV 再生画面"><br>
      <sub><b>再生画面</b> — リモコンの下キーでバージョン・エピソード・シーズン・各種設定のボトムドックを展開</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="images/screenshots/tv-home.jpg" width="100%" alt="TV ホーム"><br>
      <sub><b>ホーム</b></sub>
    </td>
    <td width="50%" align="center">
      <img src="images/screenshots/tv-library.jpg" width="100%" alt="TV ライブラリ"><br>
      <sub><b>ライブラリ</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="images/screenshots/tv-discover.jpg" width="100%" alt="TV ポスターウォール"><br>
      <sub><b>ポスターウォール・絞り込み</b></sub>
    </td>
    <td align="center">
      <img src="images/screenshots/tv-series-detail.jpg" width="100%" alt="TV シリーズ詳細"><br>
      <sub><b>シリーズ詳細・関連作品</b></sub>
    </td>
  </tr>
</table>

### スマートフォン（Android）

> スクリーンショット内のコンテンツ提供：[**ME MEDIA**](https://shop.mebimmer.de)

<table>
  <tr>
    <td colspan="2" align="center">
      <img src="images/screenshots/phone-player.jpg" width="100%" alt="スマホ再生画面"><br>
      <sub><b>再生画面</b> — 横画面 OSD、右パネルからアスペクト比・回線・音声・弾幕・字幕スタイルを調整可能</sub>
    </td>
  </tr>
  <tr>
    <td width="50%" align="center">
      <img src="images/screenshots/phone-home.jpg" width="100%" alt="スマホホーム"><br>
      <sub><b>ホーム</b></sub>
    </td>
    <td width="50%" align="center">
      <img src="images/screenshots/phone-series-detail.jpg" width="100%" alt="スマホ詳細画面"><br>
      <sub><b>詳細画面</b></sub>
    </td>
  </tr>
  <tr>
    <td align="center">
      <img src="images/screenshots/phone-aggregate.jpg" width="100%" alt="スマホ集約ビュー"><br>
      <sub><b>集約ビュー</b></sub>
    </td>
    <td align="center">
      <img src="images/screenshots/phone-settings.jpg" width="100%" alt="スマホ設定"><br>
      <sub><b>設定</b></sub>
    </td>
  </tr>
</table>

---

## 開発とリポジトリ構成

環境構築、チェック項目、ビルド手順は **[docs/DEVELOPMENT.md](DEVELOPMENT.md)** をご覧ください。

```text
LinPlayer/
├── core/                  # C ABI 経由で各端末から呼び出される共通 Go コア（lpcore）
├── apps/
│   ├── windows-slint/     # Rust + Slint Windows ネイティブフロントエンド
│   └── android/           # Kotlin + Compose（Android スマホ / TV 統合プロジェクト）
├── bindings/              # docs/go-migration/COMMANDS.md から自動生成されるバインディング（Rust / Kotlin）
├── scripts/               # ビルド・パッケージング・検証スクリプト（pack-win-slint.sh / pack-android.sh）
└── docs/                  # アーキテクチャ設計、コマンド契約、開発ドキュメント
```

---

## 免責事項とプライバシー

### コンテンツに関する免責事項

- LinPlayer は**ローカルプレーヤー兼サードパーティクライアント**であり、**いかなる映像コンテンツも提供・保存・ホスティング・配信せず**、コンテンツソースも内蔵しません。
- アプリ内で表示・再生されるメディアはすべて**ユーザーが自身で追加したサーバー（Emby 等）またはローカルファイル**に由来し、その出所・著作権・適法性については**ユーザーが単独で責任を負います**。
- **正当に所有または利用許諾を得たコンテンツ**の再生にのみ使用し、お住まいの国・地域の法令を遵守してください。不適切な使用により生じた紛争・損害・法的責任はすべて利用者に帰属します。
- 本プロジェクトは**無料・オープンソース・非営利**のソフトウェアです。コンテンツの権利に関するお問い合わせは、該当するサーバーまたはソース提供元へ直接ご連絡ください。

### テレメトリとプライバシー

- **匿名クラッシュ報告（Sentry）**：公式リリース版ではクラッシュ時にエラーのスタックトレース、OS・アプリバージョン、およびランダム生成された匿名インストール ID（アクティブ台数集計のみに使用）を送信します。送信前にローカルのユーザーパスを `~` に置換し、URL 内の `token` / `api_key` を除去します。パフォーマンス計測や画面録画は行いません。ソースから独自ビルドしたバイナリには送信先が含まれず、一切送信されません。
- **クラッシュ診断ログとフィードバック**：クラッシュ後の次回起動時に診断ログが自動送信され、エラー画面の「フィードバック」や設定の「開発者へログを送信」も同じ経路を使用します。送信前にサーバーアドレス・アカウント・トークン・ユーザー名は端末内でマスク処理されます。
- **個人情報の非収集**：アカウント、パスワード、Cookie、トークン、サーバー URL、ライブラリ内容、視聴履歴、IP アドレス、行動トラッキング情報は一切収集しません。
- **保持期間**：クラッシュデータを販売・共有・広告利用することはなく、Sentry の規定（最長 90 日）に従い自動削除されます。

---

## 謝辞

LinPlayer は以下のオープンソースプロジェクト、ツール、サービス、コミュニティの支えによって成り立っています。心より感謝申し上げます。

### 再生コア・画質エンジン

- [**mpv**](https://github.com/mpv-player/mpv) / **libmpv** — フルフォーマット再生コア
- [**shinchiro mpv-winbuild-cmake**](https://github.com/shinchiro/mpv-winbuild-cmake) — Windows 向け完全版 libmpv プリビルド（PGS/SUP デコーダー含む）
- [**AndroidX Media3 / ExoPlayer**](https://github.com/androidx/media) — Android 版で切り替え可能な第 2 再生コア
- [**Anime4K**](https://github.com/bloc97/Anime4K) — アニメ向けリアルタイム超解像 GLSL シェーダー
- [**VapourSynth**](https://github.com/vapoursynth/vapoursynth) / [**RIFE**](https://github.com/megvii-research/ECCV2022-RIFE) / [**DRBA**](https://github.com/routineLife1/DRBA) / [**NVIDIA TensorRT**](https://github.com/NVIDIA/TensorRT) — Windows AI リアルタイムフレーム補間パイプライン
- [**mpv_PlayKit**](https://github.com/hooke007/mpv_PlayKit) — 画質プリセットシェーダー移植とドキュメント参考
- [**AMD FidelityFX (FSR / CAS)**](https://github.com/GPUOpen-LibrariesAndSDKs/FidelityFX-SDK) — アップスケールおよびシャープニングシェーダー
- [**NVIDIA Image Scaling**](https://github.com/NVIDIAGameWorks/NVIDIAImageScaling) — NVScaler / NVSharpen シェーダー

### 言語・UI フレームワーク・主要ライブラリ

- [**Go**](https://go.dev) — 全プラットフォーム共通のコアロジック
- [**Rust**](https://www.rust-lang.org) / [**Slint**](https://github.com/slint-ui/slint) — Windows ネイティブデスクトップ UI フレームワーク
- [**Kotlin**](https://kotlinlang.org) / [**Jetpack Compose**](https://developer.android.com/compose) / **Compose for TV** — Android スマホ・TV 向け UI フレームワーク
- [**Coil**](https://github.com/coil-kt/coil) — Android 向け非同期画像読み込み・キャッシュ
- [**Haze**](https://github.com/chrisbanes/haze) — Jetpack Compose 向けすりガラスブラー表現
- [**goja**](https://github.com/dop251/goja) — 組み込み JavaScript サンドボックスランタイム
- [**esbuild**](https://github.com/evanw/esbuild) — スクリプトのバンドル・ビルドツール
- [**mihomo (Clash Meta)**](https://github.com/MetaCubeX/mihomo) — 内蔵カスタムネットワークプロキシコア

### サービス・同期・データソース

- [**Emby**](https://emby.media/) — メディアサーバーおよびプロトコルエコシステム
- [**Ducklog**](https://ducklog.feifeiduck.cn/?ref=LINPLAYER) — Trakt API 互換の視聴記録サービス。LinPlayer からの直接同期と Trakt からのワンクリック移行に対応（専用リンクからの登録または紹介コード `LINPLAYER` の利用で本プロジェクトの継続開発を支援いただけます）
- [**Trakt**](https://trakt.tv/) — 視聴進捗・コレクション同期サービス
- [**TMDB (The Movie Database)**](https://www.themoviedb.org/) — 作品メタデータおよび人気ランキング
- [**Bangumi (bgm.tv)**](https://bgm.tv/) — アニメ作品情報、ランキング、放送カレンダー、進捗同期
- [**DanDanPlay（弹弹play）**](https://www.dandanplay.com/) — 弾幕データ集約ソース
- [**Sentry**](https://sentry.io/) — リリース版の匿名クラッシュ収集・診断

### ネットワーク・ツール

- [**CloudflareSpeedTest**](https://github.com/XIU2/CloudflareSpeedTest) — Cloudflare 最速 IP 測定の着想と参考
- [**Whisper**](https://github.com/openai/whisper) — ローカル AI 音声文字起こし字幕機能

### Emby サーバー協力

スクリーンショットのデモ素材提供および継続的なサポートに感謝いたします：

- [**UHD MEDIA**](https://www.uhdnow.com) — デスクトップ版スクリーンショット素材
- [**稳健115**](https://shop.wenjian.de) — TV 版スクリーンショット素材
- [**ME MEDIA**](https://shop.mebimmer.de) — スマートフォン版スクリーンショット素材

> <sub>各データソース（DanDanPlay、TMDB、Bangumi 等）の著作権はそれぞれの権利者に帰属します。本プロジェクトはメタデータの集約表示のみを行い、著作物メディアの保存・配信は行いません。</sub>

---

## ライセンス

[**GNU Affero General Public License v3.0 (AGPL-3.0)**](../LICENSE) の下で公開されています。

---

## コミュニティ・スポンサー

### Telegram チャンネル

[**@MikudesuChannels**](https://t.me/MikudesuChannels) — リリース情報・アップデート予告・交流。

### スポンサー

[**Afdian（愛発電）**](https://afdian.com/a/zzzwannasleep) で LinPlayer をご支援くださっている皆様に感謝いたします（リアルタイム更新）：

<p align="center">
  <a href="https://afdian.com/a/zzzwannasleep"><img src="https://291277.xyz/afdian/sponsors.svg" alt="Afdian スポンサー"></a>
</p>

### Star History

<a href="https://github.com/zzzwannasleep/LinPlayer/stargazers">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="https://291277.xyz/star/history.svg?theme=dark" />
    <source media="(prefers-color-scheme: light)" srcset="https://291277.xyz/star/history.svg" />
    <img alt="Star History Chart" src="https://291277.xyz/star/history.svg" width="100%" />
  </picture>
</a>

### リポジトリアクティビティ

![Repobeats analytics](https://repobeats.axiom.co/api/embed/4858243f2148dfeaa4e82f119fa918f3ec581a11.svg "Repobeats analytics image")
