# LinPlayer 在线字幕搜索与管理规格书 (`ONLINE-SUBTITLES-SPEC.md`)

> **状态**：定稿（待用户确认后分阶段实现）
> **范围**：Go Core (`core/subtitles/`) + Windows (Rust/Slint) + Android Mobile (Kotlin/Compose) + Android TV (Kotlin/Compose)
> **架构定位**：Go Core 作为跨平台唯一业务真源（L2），三端外壳仅负责 UI 展示、用户验证交互与播放器挂轨。

---

## 1. 背景与设计原则

### 1.1 目标
在播放页「字幕 → 轨道」面板内，支持用户直接按片名/季集/文件哈希搜索在线字幕，筛选语种并一键挂载为**主字幕**或**副字幕**（双语），支持移除已加载的在线字幕及自动清理临时文件。同时在设置页提供各字幕源的开关与个人凭据配置。

### 1.2 硬性红线与架构约束
1. **Go Core 唯一业务真源**：6 家字幕源的 HTTP 请求、HTML/JSON 解析、季集/时长/语种匹配、压缩包解包、内容校验与会话缓存全部落在 `core/subtitles/`，三端共用同一套跨端命令。
2. **轻量依赖策略**：
   - Go 侧网络/正则/哈希/ZIP 全部使用标准库 + 仓库现有 `core/httpx`；针对 `.rar`（含 RAR4/RAR5）与 `.7z` 字幕压缩包，引入两个**纯 Go、无 CGO、BSD 协议**的解压库：`github.com/nwaples/rardecode/v2`（限制 `MaxDictionarySize` 防 OOM）与 `github.com/bodgit/sevenzip`，三端天然通吃且 CI 打包零改动。
   - Windows Rust 侧**不引入** `reqwest` / `scraper` / `regex` / `tempfile` 等额外网络/HTML 解析依赖。
3. **数据源严格只读**：绝不向本地媒体目录或网盘写入任何 `.srt/.ass` 文件；下载的字幕仅存入应用缓存目录 `<CacheDir>/subtitles/<session_id>/`，换集、停止播放或移除在线字幕时自动清理。
4. **合规的人机验证交互**：严禁自动破解或绕过任何 CAPTCHA / 公众号验证 / WAF 挑战；所有需要人工验证的源统一通过标准 `Challenge` 协议把二维码或验证码图片返回给前端，由用户本人完成验证。
5. **吸收 PR #71 精华并署名**：完整吸收社区 PR #71（`@lyongwy`）中经 96 项单元测试打磨的片名/季集/时长/语种匹配规则、UTF-16/时间轴校验，以及 Windows `libmpv` 主副字幕挂轨串行锁与换集会话隔离设计，并在合并提交中保留 `Co-authored-by`。

---

## 2. 六大字幕源规格与协议

| 优先级 | Source ID | 名称 | 适用场景 | 认证 / 交互方式 |
| :---: | :--- | :--- | :--- | :--- |
| 1 | `xunlei` | 迅雷字幕库 | 全场景（本地 / Emby / 网盘） | 零配置即用；本地视频额外触发 CID 哈希查询 |
| 2 | `assrt` | 伪射手 (Assrt) | 全场景 | 内置公开演示 Token 兜底；支持用户填入个人 Token（入口：`https://assrt.net/usercp.php`） |
| 3 | `opensubtitles` | OpenSubtitles | 全场景（欧美/多语种主力） | 用户填入个人 `Api-Key`（可选账号密码登录提升每日下载配额） |
| 4 | `shooter` | 射手网 (哈希) | 仅本地视频 | 零配置即用（4 段本地文件 MD5 采样） |
| 5 | `subhd` | SubHD | 全场景（国内主力大站） | 搜索免验证；下载时复用会话展示**公众号二维码 + 验证码输入框** |
| 6 | `zimuku` | 字幕库 (Zimuku) | 全场景（国内主力大站） | 触发 WAF 挑战时弹窗展示**图形验证码**，用户手动输入一次后持久化缓存 Cookie |

### 2.1 迅雷字幕库 (`xunlei`)
- **按片名搜索（全场景）**：
  - `GET https://api-shoulei-ssl.xunlei.com/oracle/subtitle?name={query}`
  - 返回 JSON `data[]`：含 `cid`、`url`（校验域名白名单 `https://subtitle.v.geilijiasu.com/...`）、`ext`、`name`、`duration`（毫秒）、`languages[]`。
- **按 CID 哈希搜索（仅本地视频且文件 ≥ 60 KiB 时自动附带）**：
  - 取文件头 `0`、中间 `size/3`、尾部 `size-0x5000` 各 `0x5000` 字节计算大写 SHA1 得到 `cid`；
  - `GET http://sub.xmp.sandai.net:8000/subxl/{cid}.json`；
  - 网盘与 Emby 播放**禁止**为了算 CID 发起额外 Range 读请求。

### 2.2 伪射手 Assrt (`assrt`)
- **搜索**：`GET https://api.assrt.net/v1/sub/search?token={token}&q={query}&cnt=15&pos=0`
- **展开/详情**：`GET https://api.assrt.net/v1/sub/detail?token={token}&id={sub_id}`
  - 返回 `sub.subs[0]` 含直链 `url`（压缩包）与 `filelist[]`（包内单文件直链列表，优先使用 `filelist[]` 直接下载单个字幕，避免解包 RAR/7z）。
- **Token 策略**：
  - 默认内置公开演示 Token 兜底（受公共配额限制，易触发 429）；
  - 设置页提供自定义 Token 输入框 + 一键打开 `https://assrt.net/usercp.php` 查看/复制个人 Token。

### 2.3 OpenSubtitles REST API v1 (`opensubtitles`)
- **基础地址**：`https://api.opensubtitles.com/api/v1`
- **必带请求头**：`Api-Key: <user_api_key>`、`User-Agent: LinPlayer v<version>`、`Accept: application/json`。
- **搜索**：`GET /subtitles`
  - 优先传入刮削/Emby 已有的 `tmdb_id` / `imdb_id` + `season_number` / `episode_number`，无 ID 时回退 `query`；
  - 默认不限制或按用户偏好传入 `languages=zh-cn,zh-tw,en,ja`；
  - 响应携带 `file_id`、语言、下载量、帧率/时长等。
- **下载**：`POST /download` (`{"file_id": ...}`)，若配置了账号登录则附带 `Authorization: Bearer <jwt>`（通过 `POST /login` 获取），拿到临时直链后下载；解析并透出 `x-ratelimit-remaining-second` / 剩余每日下载次数提示。
- **配置入口**：设置页提供 `Api-Key` 输入框 + 一键打开 `https://www.opensubtitles.com/en/consumers` 申请免费 Key，以及可选用户名/密码。

### 2.4 射手网旧哈希 (`shooter`)
- **仅本地视频（文件 ≥ 60 KiB）自动可用**，网盘与 Emby 播放时不调用。
- **哈希算法**：在偏移 `4 KiB`、`size/3*2`、`size/3`、`size-8 KiB` 处各读 `4 KiB` 算小写 MD5，以 `;` 拼接为 `filehash`。
- **请求**：`POST https://www.shooter.cn/api/subapi.php`（表单：`filehash`, `pathinfo`, `format=json`, `lang=Chn`），直接返回带签名 `Files[].Link` 直链。

### 2.5 SubHD (`subhd`)
- **多镜像自动容灾列表**（按顺序探测，记住最近可用镜像）：
  - `https://subhd.me`、`https://subhdtw.com`、`https://subhd.one`、`https://subhd.top`、`https://subhd.cc`
- **验证前置（推荐路径）**：在「设置 → 播放与字幕 → 在线字幕」中提供 SubHD「提前扫码验证」与状态展示（已验证 / 未验证 / 已过期），提前完成公众号扫码并持久化保存 Session Cookie；播放页直接免打扰下载，仅在 Cookie 过期或未验证时提示/弹窗。
- **三步流程（共享持久化 `http.CookieJar`）**：
  1. **搜索**：`GET {mirror}/search/{query}` → 解析影片列表 `/d/{movie_id}`；
  2. **展开**：`GET {mirror}/d/{movie_id}` → 解析字幕列表 `/a/{sid}`（标题、语言标签、格式、字幕组、下载量）；
  3. **准备与验证下载**：
     - `POST {mirror}/api/sub/prepare-download` (`{"sid":"..."}`) → 返回 `{"success":true,"url":"/down/{sid}"}`；
     - 用同一 `CookieJar` 请求 `GET {mirror}/down/{sid}`：
       - 若已通过验证且有直链，直接下载；
       - 若需要公众号扫码输码，则提取页面中的**公众号二维码图片**与表单参数，返回统一 `Challenge`（类型 `wechat_qr_code`）给前端；
       - 用户扫码关注发送关键字获取验证码后填入提交，后端调用 `subtitles.verifyChallenge` 提交验证码并获取真实下载链接。

### 2.6 字幕库 Zimuku (`zimuku`)
- **多镜像列表**：`https://srtku.com`、`https://zimuku.org`、`https://zmk.pw`（支持设置页自定义镜像域名以防未来换域）。
- **验证前置（推荐路径）**：在「设置 → 播放与字幕 → 在线字幕」中提供字幕库「提前验证」按钮与状态展示（已验证 / 未验证 / 已过期），用户可预先手动输入一次图形验证码并持久化保存 Cookie，看片时直接无感搜索下载。
- **云锁 WAF 验证码合规协议（不引入自动 OCR/绕过，由用户本人输入）**：
  - **触发判定**：首次访问或 Cookie 失效时返回 HTTP `404` 防火墙页，响应包含标记：`security_verify_img`、`class="verifyimg"` 或 `网站访问认证页面`；
  - **图片提取与转码**：正则提取 `<img class="verifyimg" src="data:image/bmp;base64,...">`，Go 侧用纯标准库解码 BMP（支持 24bpp / 8bpp / 1bpp 调色板及正负高度）并编码为 **PNG Data URI**，通过统一 `Challenge`（`kind: "image_captcha"`）返回给三端 UI（兼容 Slint / Android Compose，并提供「换一张」按钮）；
  - **提交与 Cookie 持久化**：用户输入 4~5 位字符后，后端将字符串按字节逐位转小写十六进制（`stringToHex`）请求 `GET {mirror}/?security_verify_img=<hex>`；若响应包含 `YunSuoAutoJump` 或不再命中 WAF 标记，再回访首页确认过墙，并将 `security_session_high_verify` 等 Cookie 持久化保存到 `<CacheDir>/subtitles/cookies.json`，后续搜索/详情/下载全程复用；
  - **正常业务链路**：`GET {mirror}/search?q={query}` → 影片页 `/subs/{id}.html` → 字幕详情 `/detail/{id}.html` → 下载页 `/dld/{id}.html` → 线路直链 `/download/...`。

---

## 3. 核心匹配、解包与安全校验管线

完整移植并增强 PR #71 的匹配与校验逻辑（所有边界用例均转写为 Go 单元测试）：

### 3.1 多语言片名与季集提取
- **关键词自动构造**：从当前播放上下文的「中文标题」、「Emby/TMDB 原名」、「文件名」中去重提取最多 3 个搜索别名；支持用户在搜索框用 `|` 手动分隔多个别名。
- **剧集匹配规则**：
  - 支持 `S01E02`、`1x02`、`EP02`、`第2集`、`[02]` 及**四位数集号**（如 `1000`）；
  - 先剥离已知片名与别名（兼容空格、`.`、`_` 分隔符），防止数字片名（`86`、`Station 19`）与罗马数字片名（`Lupin III`）被误判为季集；
  - 方括号数字优先跳过年份（如 `[2024][02]` 正确识别为第 2 集）。
- **电影匹配规则**：
  - 结合可用视频时长过滤明显不匹配的字幕（如预告片/剪辑版），时长未知的结果保留并标注「时长未知」；
  - 剥离已知片名和别名后再检查 `Trailer` / `Teaser` / `Episode` 标记，避免误杀片名自带此类词的正片（如 `Star Wars Episode 1`、`Trailer Park Boys`）。

### 3.2 混合搜索模式与语种筛选
- **混合搜索模式**：
  - 默认提供「**聚合**」Tab：并发搜索所有已启用的免验证源（`xunlei` + `assrt` + `opensubtitles` + 本地视频时的 `shooter`），合并去重并按匹配度排序；
  - 同时保留单个源 Tab，其中 **SubHD** 与 **字幕库** 为独立 Tab 按需点击（若已在设置页提前验证且 Cookie 有效则直接直出，避免刚打开面板就弹验证码）。
- 内置 8 档语种筛选：`全部` / `双语` / `简中` / `繁中` / `英语` / `日语` / `韩语` / `其他`；
- 切换语种筛选在本地过滤已有结果，**不重新联网**。

### 3.3 压缩包处理与内容校验
- **单文件上限**：单字幕文件 ≤ **5 MiB**，压缩包 ≤ **20 MiB**。
- **跨平台全格式压缩包解包**：
  - `.zip` 使用 Go 标准库 `archive/zip`；
  - `.rar`（含 RAR4 / RAR5）使用纯 Go `github.com/nwaples/rardecode/v2`（强制限制 `MaxDictionarySize` 防恶意压缩包 OOM）；
  - `.7z` 使用纯 Go `github.com/bodgit/sevenzip`；
  - 所有解包路径严格防 Zip Slip / 路径穿越，忽略非字幕文件；
  - 若包内仅 1 个字幕文件直接挂载；若含多个字幕文件（如整季打包），优先按当前季集号自动定位最匹配文件，同时可返回文件列表供用户展开选择；Assrt 仍优先使用 `filelist` 单文件直链减少下载体积。
- **内容合法性校验**：
  - 支持 UTF-8、UTF-16LE/BE（带 BOM）解码校验（保留原始字节用于播放和去重）；
  - 严格校验 SRT / VTT / ASS / SSA 时间轴格式，拒绝 HTML 错误页或仅含注释的无效文件。
- **去重与清理**：
  - 同一播放会话按 `URL` + `SHA256(content)` 去重；
  - 临时文件写入 `<CacheDir>/subtitles/<session_id>/`，移除在线字幕、换集或停止播放时调用 `subtitles.cleanup` 清理对应目录。

### 3.4 自动匹配中文字幕提示（可选开关）
- 设置项：`auto_suggest_zh`（位于「设置 → 播放与字幕 → 在线字幕」，**默认关闭**）。
- 触发条件：开启后，起播完成且 `track-list` 检测当前视频**无中文字幕轨**（不含 `zh`/`chi`/`chs`/`cht`/`简`/`繁`/`双语`）时，后台静默向免验证源（迅雷 / Assrt / OpenSubtitles / 本地射手）发起一次低优先级聚合查询；
- 展示方式：命中高置信度中文字幕时，在播放页弹出非阻塞轻量提示条（如「找到匹配中文字幕：xxx · 点击加载」），用户点击即挂载为主字幕；忽略或换集时自动取消并丢弃过期回调，绝不强行抢占或阻塞起播。

---

## 4. Go Core 模块拆分与跨端命令契约

### 4.1 `core/subtitles/` 文件规划（单文件严格控制 300–700 行）
```
core/subtitles/
├── types.go                   # 请求/响应、Candidate、Challenge、Config、Session 数据结构
├── service.go                 # 统一编排、去重、临时文件生命周期、Cookie 持久化
├── match.go                   # 多语言别名、季集/四位数集号、电影时长、语种标签匹配
├── validate.go                # UTF-8/UTF-16 编码检测、SRT/VTT/ASS/SSA 时间轴校验
├── archive.go                 # ZIP/RAR4/RAR5/7z 安全解包（防 Zip Slip & OOM）与多文件集数精选
├── bmp.go                     # 纯标准库 BMP(24/8/1bpp) 解码转 PNG Data URI（用于 Zimuku 验证码）
├── provider_xunlei.go         # 迅雷按名搜索 + 本地 CID 哈希
├── provider_assrt.go          # 伪射手 Assrt 搜索与 detail/filelist 展开
├── provider_opensubtitles.go  # OpenSubtitles REST API v1（含限流头解析与登录）
├── provider_shooter.go        # 射手网本地 4 段 MD5 哈希查询
├── provider_subhd.go          # SubHD 多镜像搜索/展开/公众号二维码 Challenge 流程
├── provider_zimuku.go         # Zimuku 多镜像搜索/展开/WAF 图形验证码 Challenge 流程
├── commands.go                # 跨端命令注册（同步 docs/go-migration/COMMANDS.md）
└── subtitles_test.go          # 完整单元测试（移植 PR #71 全部边界用例 + 各源 mock 测试）
```

### 4.2 跨端命令契约（`docs/go-migration/COMMANDS.md`）

| 命令 | 入参摘要 | 返回摘要 |
| :--- | :--- | :--- |
| `subtitles.search` | `source`, `query`, `aliases[]`, `file_name`, `local_path?`, `tmdb_id?`, `imdb_id?`, `is_movie`, `season`, `episode`, `duration_ms`, `session_id` | `{ hits: SubtitleHit[], challenge?: SubtitleChallenge, message?: string }` |
| `subtitles.expand` | `source`, `hit_id`, `session_id` | `{ hits: SubtitleHit[], challenge?: SubtitleChallenge }`（用于展开影片页、Assrt `filelist` 或多文件 zip 包） |
| `subtitles.download` | `source`, `hit_id`, `session_id` | `{ status: "ok" \| "challenge" \| "duplicate", local_path?, ext?, title?, lang?, sha256?, challenge? }` |
| `subtitles.verifyChallenge` | `challenge_id`, `code` | `{ ok: bool, retry_ready: bool, local_path?, message? }`（用户提交验证码后自动续跑原搜索或下载） |
| `subtitles.getConfig` | `{}` | `{ enabled_sources[], assrt_token, opensubtitles_api_key, opensubtitles_user, zimuku_mirror, subhd_mirror, ... }` |
| `subtitles.setConfig` | 同上（部分更新） | `{ ok: bool }` |
| `subtitles.cleanup` | `session_id`（空则清理所有过期缓存） | `{ removed_files: int }` |

### 4.3 统一 `SubtitleChallenge` 交互结构
让 SubHD（公众号二维码）和 Zimuku（WAF 图形验证码）共用一套前端验证弹窗：
```json
{
  "challenge_id": "ch_xxx",
  "source": "subhd | zimuku",
  "kind": "wechat_qr_code | image_captcha",
  "title": "SubHD 下载验证",
  "hint": "请使用微信扫码关注公众号并发送关键词获取验证码",
  "image_data_uri": "data:image/png;base64,...",
  "input_placeholder": "输入 6 位验证码",
  "fallback_url": "https://subhd.me/down/aSy1pt"
}
```

---

## 5. 三端外壳 UI 与播放器集成方案

### 5.1 Windows (`apps/windows-slint`)
- **播放页字幕面板**（落在重构后的 `ui/pages/player/` 字幕子面板与 `src/pages/player/`）：
  - 顶部保留「本地导入」「AI 翻译」与已有字幕轨道列表（标明主/副字幕状态，在线挂载的轨道提供移除按钮）；
  - 下方嵌入在线字幕搜索区：搜索框（支持 `|` 多别名）+ 6 个源切换（无本地路径时自动隐藏/灰显 `shooter`）+ 8 档语种筛选条 + 结果列表（操作按钮：`加载为主` / `加载为副` / `展开`）；
  - **主副挂轨与并发保护**（吸收 PR #71）：引入播放会话代数 `playback_gen` 与后台播放命令串行锁，下载不持锁、挂载/切换/移除持锁并二次校验 `playback_gen`；挂载后按 `track-list` 的 `external-filename` 精确绑定 `track_id`。
- **统一验证弹窗**：当命令返回 `challenge` 时弹出轻量模态框，渲染 `image_data_uri`（二维码或图形验证码）+ 验证码输入框 + 「打开网页」兜底按钮。
- **设置页**：新增「在线字幕」分区，配置 6 源开关、Assrt Token（附 `https://assrt.net/usercp.php` 跳转按钮）、OpenSubtitles `Api-Key`（附申请链接与可选账号）、Zimuku/SubHD 自定义镜像地址。

### 5.2 Android Mobile (`apps/android/mobile`)
- **播放器字幕面板**（`ui/player/`）：在现有字幕轨道 BottomSheet 增加「在线搜索」Tab 或折叠区，支持源切换、语种 Chip 筛选、点选加载为主字幕/副字幕（ExoPlayer / mpv 按当前引擎挂载）、移除在线字幕与换集清理。
- **验证弹窗**：Compose `AlertDialog` 展示二维码/验证码图片与输入框（SubHD 扫码时支持长按保存二维码到相册或直接跳转浏览器，解决手机端无法自己扫自己屏幕的痛点！）。
- **设置页**（`ui/pages/settings/`）：新增「在线字幕」设置子页，与 Windows 保持字段 100% 一致。

### 5.3 Android TV (`apps/android/tv`)
- **播放器字幕抽屉**（`tv/`）：D-Pad 焦点的两级横向选择（来源 Chip → 语种 Chip → 结果列表），支持主/副字幕挂载与移除；支持通过现有**手机伴侣页**推送搜索词或输入验证码（遥控器不用慢慢打字）。
- **验证弹窗**：TV 大屏直接展示高清二维码/图形验证码（SubHD 扫码在 TV 上反而最顺手！），下方提供焦点输入框提交验证码。
- **设置页**（`Settings*.kt`）：新增「在线字幕」配置项，Token / Api-Key 支持通过手机伴侣页远程填写。

---

## 6. 实施阶段规划（定稿后执行）

1. **Phase 1 — Go Core `core/subtitles/` + 命令契约**：实现全部 6 源、匹配/校验/zip 解包、Cookie 持久化、完整单测（覆盖 PR #71 全部边界 case），同步 `docs/go-migration/COMMANDS.md` 与 `bindings/{rust,kotlin,csharp}`。
2. **Phase 2 — Windows 外壳**：适配 `src/pages/player/`、`ui/pages/player/`、设置页与验证弹窗，吸收 PR #71 挂轨并发锁并跑通 `cargo test`。
3. **Phase 3 — Android Mobile 外壳**：接入播放器在线字幕面板、验证弹窗（含保存二维码/浏览器兜底）与设置页，跑通 `:mobile:compileDebugKotlin :mobile:testDebugUnitTest`。
4. **Phase 4 — Android TV 外壳**：接入 TV 播放器在线字幕抽屉、大屏验证弹窗、设置页与伴侣页辅助输入，跑通 `:tv:compileDebugKotlin` 与单测。
5. **Phase 5 — 全套门禁与实机验收**：`go test`、`cargo test`、Android 双端编译单测、`gen-bindings.py --check`、`check-bindings.sh`、`check-core.sh`。

---

## 7. 已拍板决策记录

1. **压缩包解压**：采用纯 Go 方案（`archive/zip` + `github.com/nwaples/rardecode/v2` + `github.com/bodgit/sevenzip`），全格式支持 ZIP/RAR4/RAR5/7z，三端统一、零 CGO、CI 零额外打包成本。
2. **验证码与扫码交互**：全部前置到 **「设置 → 播放与字幕 → 在线字幕」** 支持提前验证与 Cookie 持久化（显示已验证/未验证/已过期状态），播放页仅在 Cookie 失效时按需弹窗；严禁自动 OCR/绕过验证码，均由用户本人完成。
3. **搜索模式**：混合模式（默认「聚合」并发搜免验证源 + 独立源 Tab 按需切换 SubHD/字幕库）。
4. **自动匹配提示**：新增可选开关 `auto_suggest_zh`（默认关闭），无中文字幕轨时静默搜一条高匹配度字幕并以轻量浮条提示加载。
5. **Assrt 个人 Token 入口**：设置为 `https://assrt.net/usercp.php`。
