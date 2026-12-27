# LinPlayer 网盘接入技术规格说明书（SPEC v1）

> 状态：Draft（与 [LOCAL-SCRAPER-SPEC.md](./LOCAL-SCRAPER-SPEC.md) 配套，待确认后启动开发）  
> 适用范围：Go Core（`core/`）+ Windows（`apps/windows-slint/`）+ Android 手机（`apps/android/mobile/`）+ Android TV（`apps/android/tv/`）+ 局域网伴侣页（`core/companion/`）

---

## 1. 目标与核心原则

为 LinPlayer 接入市面上主流网盘，使其**直接作为原生源**支持「文件夹浏览」与「本地刮削海报墙（双模式）」、原画直链播放、外挂字幕、续播与三方同步。

### 核心设计原则
1. **统一对接 `MediaFS`，零改动复用刮削引擎**：
   - 每个网盘驱动只需实现 [LOCAL-SCRAPER-SPEC.md](./LOCAL-SCRAPER-SPEC.md) 定义的 `MediaFS` 只读接口（`ProbeRoot`、`ListDir`、`ResolvePlay`）及 `source.Backend`，即可自动获得云端规则包 + 目录聚类 + AI 识别 + TMDB 海报墙 + 播放期元信息回填 + 跨服续播/同步全套能力。
   - **纯应用内存储、对网盘严格只读**：绝不向用户网盘上传或写入任何 `.nfo`、海报或缓存文件。
2. **不做自建开发者 OAuth，全面提供用户友好登录**：
   - 主流网盘普遍关闭或严审个人开发者 `app_id / app_secret` 申请，本项目**不自建需申请开发者资质的 OAuth 应用**。
   - 对每个网盘尽可能补齐**全部免开发者申请的登录方式**（**扫码优先**，账密 / 短信 / Cookie / 复用 OpenList 认证站点 `api.oplist.org` 拿 `refresh_token` 全覆盖）。
3. **精简纯 Go 驱动实现（协议同源、零重依赖）**：
   - 参考 `OpenListTeam/OpenList`（同为 Go + AGPL-3.0）及各专项开源库（`p115client`、`p123client`、`BaiduPCS-Go`、`cloud189` 等），**只提取只读所需的「登录/刷新凭据 + 列目录 + 取直链」三段协议**，不整包引入重型外部框架，确保三端交叉编译干净轻量。
4. **严守网盘风控底线**：
   - 扫描期**绝不调用 `ResolvePlay` 换直链、绝不读取视频字节流**，仅调 `ListDir`；
   - 严格接入 `core/localmedia` 调度器（默认 2 线程、可调 2~12 线程），叠加分网盘最小请求间隔（jitter）、单源 QPS 上限、429/风控码自动降速与熔断暂停。
5. **重构 TV 端伴侣扫码页（`core/companion/`）**：
   - 彻底优化手机扫 TV 二维码打开的局域网页面（UI、移动端适配与网盘凭据提交体验），让 TV 端登录各类网盘也能一键完成，无需遥控器输入长字符。

---

## 2. 网盘接入范围与分级

> 明确**不做**：腾讯微云、蓝奏云（单文件体积限制或影视大库场景极少，维护性价比低）。

| 批次 | 网盘 | `source_kind` | 协议主要参考 |
|---|---|---|---|
| **P0（首批核心）** | **OpenList / AList（聚合网关）** | `openlist` | OpenList REST API（`/api/fs/list` + `/api/fs/get`） |
| **P0（首批核心）** | **115 网盘** | `115` | `ChenyangGao/p115client`、`OpenList/drivers/115` |
| **P0（首批核心）** | **夸克网盘** | `quark` | `OpenList/drivers/quark`、`quark_uc_tv` |
| **P0（首批核心）** | **UC 网盘** | `uc` | 与夸克同源协议，共用核心驱动 |
| **P0（首批核心）** | **阿里云盘** | `aliyun` | 阿里云盘 TV 端扫码（超会免三方包不限速）+ `api.oplist.org` |
| **P0（首批核心）** | **百度网盘** | `baidu` | `OpenList/drivers/baidu_netdisk`、`BaiduPCS-Go` |
| **P0（首批核心）** | **123 云盘** | `123pan` | `OpenList/drivers/123`、`p123client` |
| **P0（首批核心）** | **天翼云盘 (189)** | `cloud189` | `OpenList/drivers/189`、`gowsp/cloud189`（个人云 + 家庭云） |
| **P0（首批核心）** | **移动云盘 (139)** | `cloud139` | `OpenList/drivers/139`（新个人云 + 家庭云） |
| **P1（次批扩展）** | **迅雷云盘** | `thunder` | `OpenList/drivers/thunder` |
| **P1（次批扩展）** | **PikPak** | `pikpak` | `OpenList/drivers/pikpak`、`tonyflux/pkp` |
| **P2（海外可选）** | **OneDrive / Google Drive** | `onedrive` / `gdrive` | 复用 `api.oplist.org` 获取 `refresh_token` + `OpenList` 驱动 |

---

## 3. 各网盘登录方式与协议细节

### 3.1 全网盘登录方式矩阵

| 网盘 | 支持的登录方式（均免自建开发者 AppID） | 凭据刷新 / 轮换 | 播放直链关键要求 |
|---|---|---|---|
| **OpenList / AList** | ① 服务器地址 + 账号密码<br>② 服务器地址 + Token<br>③ 游客匿名 | Token 过期自动重登 | 支持 302 跳转与原始 Headers 透传 |
| **115 网盘** | ① **App 扫码**（可选端型：`web` / `android` / `tv` / `alipaymini` 等，防互踢）<br>② **Cookie**（`UID/CID/SEID/KID`）<br>③ `api.oplist.org` 授权 Token（可选） | Cookie 长期保活；Token 自动刷新 | 取直链必须带匹配登录端型的 `User-Agent` + `Cookie`；短效直链过期回调重解析 |
| **夸克 / UC 网盘** | ① **App 扫码**（TV 端 / 网页端）<br>② **Cookie**（`__puus` / `__pus`）<br>③ 桌面/手机内置网页登录自动抓 Cookie | 检测 `401` 提示续期；支持多清晰度/原画直链 | 直链强绑定 `Cookie + User-Agent + Referer`，严禁丢弃 Headers |
| **阿里云盘** | ① **TV 端扫码登录**（获取带 TV 属性的 `refresh_token`，超会免三方权益包不限速）<br>② **`api.oplist.org` 在线授权**拿 `refresh_token`<br>③ 手动粘贴 `refresh_token` | **一次性 `refresh_token`**：必须经 `CredentialRotator` 每次刷新立即回写 `Server.Extra` | 区分资源盘 / 备份盘（`drive_id`）；直链 15 分钟左右过期自动重解析 |
| **百度网盘** | ① **Cookie 登录**（`BDUSS` + `STOKEN`）<br>② **App 扫码**（模拟网页扫码自动获取 Cookie）<br>③ 桌面/手机内置网页登录自动抓 Cookie<br>④ `api.oplist.org` Token（可选） | Cookie 过期提示重新扫码/更新 | 直链必须带指定 `User-Agent`（如 `pan.baidu.com` / 对应端 UA），否则 403 |
| **123 云盘** | ① **账号密码登录**<br>② **App 扫码登录**<br>③ **Token / Cookie** | JWT Token 过期用已保存凭据自动续签 | 接口带动态签名校验；直链稳定且限速少 |
| **天翼云盘 (189)** | ① **App 扫码登录**<br>② **账号密码登录**<br>③ **Cookie（`SSON`）登录** | 自动维护 Session Key；支持切换**个人云 / 家庭云**（列出家庭列表让用户勾选） | 家庭云需传 `familyId`；支持原画直链 |
| **移动云盘 (139)** | ① **App 扫码登录**<br>② **短信验证码登录**<br>③ **账号密码登录**（含邮箱 Cookie 回退自动续期）<br>④ **Authorization / Cookie** | 账密模式支持 Token 过期自动回退续期；支持切换**个人云 / 家庭云** | 请求带签名/加密头，参考 `OpenList/drivers/139` `personal_new` |
| **迅雷云盘** | ① **App 扫码登录**<br>② **账号密码登录**<br>③ **Token / Session** | RefreshToken 轮换落盘 | 需维护设备指纹与 `captcha_token` 续期 |
| **PikPak** | ① **账号密码登录**<br>② **RefreshToken / 扫码** | RefreshToken 轮换落盘；自动走内置 mihomo 代理 | 直链支持原画与多清晰度，走代理稳定 |
| **OneDrive / Google Drive** | ① 复用 **`api.oplist.org`** 拿 `refresh_token`（允许用户切换自定义中转站点地址） | 经中转站点自动刷新 `access_token` | 自动走内置 mihomo 代理 |

### 3.2 复用 OpenList 认证站点配置
- 默认配置 `auth_proxy_base = "https://api.oplist.org"`，**允许用户在设置中替换为自建或其他公益认证站点地址**。
- 仅在用户主动选择「通过认证站点授权」的网盘（如阿里云盘标准 Open、OneDrive、Google Drive 或可选的 115/百度）时调用，且明确提示用户域名安全。

---

## 4. 网盘风控与限流参数规范

各驱动在 `MediaFS.Capabilities()` 中声明默认风控基线，由 `core/localmedia/scheduler.go` 统一执行：

| 网盘 | 默认单源 `MinDelay`（含随机抖动） | 建议扫描线程上限 | 特殊风控保护策略 |
|---|---|---|---|
| **115 网盘** | `600ms ~ 1200ms` | 建议 `2`（用户上限 12，超 4 弹风控警告） | 严格单账号 QPS ≤ 1.5；遇到 `405` / `429` / 风控提示立即**熔断暂停**扫描，绝不重试死磕；默认开启增量指纹缓存 |
| **夸克 / UC** | `300ms ~ 600ms` | `2 ~ 4` | 同目录分页合并；429 指数退避 + 降并发至 1 |
| **阿里云盘** | `250ms ~ 500ms` | `2 ~ 6` | `refresh_token` 刷新加互斥锁（防多协程并发刷新把一次性 token 刷废） |
| **百度 / 123 / 189 / 139** | `250ms ~ 600ms` | `2 ~ 6` | 遇到 `429` / `403` / 验证码要求自动降速并触发熔断提示 |
| **OpenList** | `100ms ~ 300ms` | `2 ~ 12` | OpenList 自身带目录缓存，但仍建议尊重用户线程设置（默认 2） |

### 关键并发安全约束（必须落实）
- **凭据刷新单飞锁（Singleflight Refresh）**：当多个扫描协程或播放请求同时遇到 `401` 时，必须按 `server_id` 加锁只刷新一次凭据，刷新后立刻经 `CredentialRotator` 持久化，防止阿里云盘/迅雷/PikPak 等一次性 `refresh_token` 被并发刷失效。
- **直链仅在播放时实时解析**：列表浏览、详情页加载、刮削扫描全程**严禁**调用 `ResolvePlay`，只在实际点击播放或短效直链过期续播时触发一次。

---

## 5. 三端「零门槛」登录体验 & TV 伴侣页重构

### 5.1 通用扫码登录状态机（Go Core 统一驱动）
对所有支持扫码的网盘，Go 层抽象统一的扫码会话状态机，三端只需渲染一张二维码并轮询/监听事件：
1. `clouddrive.startQR({ kind, login_mode? })` → 返回 `{ session_id, qr_url, qr_png_base64, expires_in, tip }`
2. `clouddrive.pollQR({ session_id })` → 返回 `{ status: "waiting" | "scanned" | "confirmed" | "expired" | "error", account?, message? }`
3. `confirmed` 时自动创建/更新 `Account` 并落盘，前端直接关闭弹窗进入网盘。

### 5.2 Windows / Android 手机：内置网页登录自动抓 Cookie
- 针对支持 Cookie 登录的网盘（百度、夸克、UC、115、189、139），除了「手动粘贴 Cookie」，提供 **「网页登录（自动提取）」** 按钮：
  - **Android 手机**：使用原生 `WebView` 打开对应网盘登录页，拦截 CookieStore 检测到关键键（如百度的 `BDUSS`、夸克的 `__puus`、115 的 `UID/CID/SEID`）后自动提取、清理 WebView 缓存并传给 `clouddrive.loginCookie`。
  - **Windows**：通过独立登录窗口或本地回调（视 WebView2 可用性）完成同样自动提取，彻底免除普通用户按 `F12` 抓包的门槛。

### 5.3 重构 `core/companion/`：手机扫 TV 伴侣页（遥控器 + 完整电视控制台）
> 定位：**替代并超越实体遥控器**，既是顺手的模拟遥控器，也是电视端的移动端完整控制台（播放、搜索、服务器/网盘、全量 TV 设置项）。仍保持**纯单文件零外部 CDN 依赖**，局域网断外网秒开。

1. **视觉风格与基础规范（shadcn/ui Zinc 纯黑白极简）**：
   - 严格采用 **shadcn/ui Zinc 纯黑白灰**配色体系（自动跟随系统深色/浅色，支持手动切换；1px 细边框、黑白反转主按钮、无彩色渐变与发光特效）；
   - **左上角徽标**：直接复用 LinPlayer 官方播放器图标（`core/companion` 通过 `//go:embed` 暴露 `/c/<tok>/icon.png`）；
   - **纯线性 SVG 图标**：全站使用统一 1.75px Lucide 风格内联 SVG，**禁止使用 Emoji**；
   - **移动端与宽屏适配**：完整 `viewport-fit=cover` 安全区适配（刘海/底部指示条）、触控目标 ≥ 44px、平板/PC 浏览器打开时居中限宽不拉变形。
2. **底栏精简为 4 格（遥控与播放融合，不再割裂）**：
   - **① 遥控（融合正在播放）**：
     - 顶部「正在播放」卡片：播放中自动展开，支持**真正可拖动的进度条**、`-10m / -15s / 暂停继续 / +15s / +10m`，展开「更多」可切字幕轨、音轨、停止播放；空闲时自动折叠为一行极简状态；
     - **方向盘 + 触控板双模式**（Tabs 切换）：
       - 方向盘：极简黑白环形 D-Pad（按压扇形高亮 + 按住连发）+ 中心黑白反转 `OK` 键；
       - 触控板：点阵手势板，单指上下左右轻滑移焦、轻点确认；
     - 下方功能键：`返回`、`首页`、`菜单`、`播/停`；
     - 顶栏常驻 **「输文字」** 按钮：手机输入法直接把文字推送到电视当前聚焦输入框（后端新增 `/api/text` 触发 `companion.text` 事件）。
   - **② 搜索**：
     - 聚合搜索 Emby / 本地刮削 / 网盘影片，点击结果直接在电视打开详情页。
   - **③ 媒体源（已添加 / 添加网盘 / Emby 与批量）**：
     - 「已添加」列表：展示全部 Emby、本地刮削、网盘源，支持切换、一键触发刮削扫描、删除；
     - 「添加网盘」：网盘网格选择（115 / 夸克 / 阿里云盘 / 百度 / 123 / 天翼 189 / 移动 139 / OpenList 等）→ 自动切换对应凭据表单，提供**一键粘贴 + 关键字段实时校验**（如 115 检查 `UID/CID/SEID`、百度检查 `BDUSS`）+ `api.oplist.org` 授权跳转指引，一键推送给电视登录并实时反馈结果；
     - 「Emby / 批量」：完整保留原有单台添加 Emby 与分享文本批量解析预览登录。
   - **④ 设置（3×3 全览居中网格，完整对齐 TV 端设置分类）**：
     - 顶部采用 **3×3 规整居中网格**（**无横向滑动**，一眼看全全部 9 个分类，选中项黑白反转高亮），避免左右划找分类的麻烦：
       1. `播放`（播放内核 libmpv/Media3、硬解、自动连播、多线程预取、多版本优先正则）
       2. `跳过片头尾`（自动跳过开关、默认片头/片尾秒数）
       3. `字幕与音轨`（首选音轨/字幕语言、默认开字幕、字幕字号缩放）
       4. `弹幕`（弹幕开关、不透明度、弹幕屏蔽词）
       5. `网络代理`（类型、主机、端口）
       6. `Mihomo`（内置代理开关、订阅链接粘贴拉取、测速）
       7. `刮削与 AI`（扫描并发线程 2~12、AI 识别模式、AI API Key 粘贴、更新规则包）
       8. `云同步`（WebDAV 地址/账号/密码、拉取与推送）
       9. `存储`（电视缓存占用统计与清空）
     - 所有开关、滑块、表单改动即时同步至电视端并反馈结果。
3. **`core/companion/companion.go` 后端配合改动**：
   - 新增路由：`/c/<tok>/icon.png`（内嵌压缩版官方图标）、`/c/<tok>/api/text`（广播 `companion.text` 给 TV 端填入焦点输入框）；
   - 按白名单机制逐步放开上述新增的设置、网盘登录（`clouddrive.*`）与刮削管理（`localmedia.*`）命令，并在账号变更时统一广播 `account.status`；
   - 保持一次性会话 Token 绑定局域网 URL，不落盘明文敏感日志。

---

## 6. 核心包结构与 Bus 命令契约

### 6.1 Go Core 包结构
```text
core/clouddrive/
├── registry.go         # 网盘驱动注册表（同时桥接 source.Backend 与 localmedia.MediaFS）
├── auth_qr.go          # 统一扫码登录会话管理与超时清理
├── auth_proxy.go       # OpenList 认证站点 (api.oplist.org) 客户端封装
├── ratelimit.go        # 分网盘 QPS 限流、抖动与 429 熔断公共原语
├── commands.go         # Bus 命令注册 (clouddrive.*)
└── drivers/
    ├── openlist/       # OpenList / AList 聚合网关
    ├── pan115/         # 115 网盘（多端型扫码 + Cookie + 风控）
    ├── quark/          # 夸克 / UC 共用核心驱动
    ├── aliyun/         # 阿里云盘（TV 扫码 + api.oplist.org + 一次性 token 轮换）
    ├── baidu/          # 百度网盘（Cookie + 网页扫码）
    ├── pan123/         # 123 云盘（账密 + 扫码 + Token）
    ├── cloud189/       # 天翼云盘（扫码 + 账密 + Cookie；个人/家庭云）
    ├── cloud139/       # 移动云盘（扫码 + 短信 + 账密自动续期 + Token；个人/家庭云）
    ├── thunder/        # 迅雷云盘（P1）
    ├── pikpak/         # PikPak（P1）
    └── overseas/       # OneDrive / Google Drive（P2，走 api.oplist.org）
```

### 6.2 Bus 命令清单（同步生成 `bindings/`）
| 命令名 | 参数 | 返回 | 说明 |
|---|---|---|---|
| `clouddrive.listDrivers` | `{}` | `{ drivers: [{ kind, name, login_modes, supports_spaces, default_safe_threads }] }` | 列出可用网盘及其支持的登录方式 |
| `clouddrive.startQR` | `{ kind, qr_client? }` | `{ session_id, qr_url, qr_png_base64, expires_in, tip }` | 发起扫码登录（115 支持选 `qr_client` 端型） |
| `clouddrive.pollQR` | `{ session_id }` | `{ status, account?, message? }` | 轮询扫码状态，确认后自动入库 |
| `clouddrive.cancelQR` | `{ session_id }` | `{ ok: true }` | 取消扫码会话 |
| `clouddrive.loginPassword` | `{ kind, base_url?, username, password, extra? }` | `{ account }` | 账密登录（OpenList / 123 / 189 / 139 / 迅雷 / PikPak） |
| `clouddrive.sendSMS` | `{ kind, phone }` | `{ session_id, cooldown_secs }` | 发送登录短信验证码（139 等） |
| `clouddrive.loginSMS` | `{ kind, session_id, phone, code }` | `{ account }` | 短信验证码登录 |
| `clouddrive.loginCookie` | `{ kind, cookie, name?, extra? }` | `{ account }` | Cookie / Authorization 登录（自动校验有效性） |
| `clouddrive.loginToken` | `{ kind, refresh_token, auth_proxy_base?, name? }` | `{ account }` | `refresh_token` / `api.oplist.org` 授权登录 |
| `clouddrive.listSpaces` | `{ server_id }` | `{ spaces: [{ id, name, type }] }` | 列出多空间（如天翼/移动的个人云与家庭云列表、阿里资源盘/备份盘） |
| `clouddrive.setSpace` | `{ server_id, space_id }` | `{ ok: true }` | 切换当前网盘源挂载的空间 |

---

## 7. 实施分期与验收标准

### Stage 1：基础底座 + 伴侣页重构 + 首批 3 个高价值网盘
- [ ] `core/clouddrive` 注册表、统一扫码状态机、单飞 Token 刷新锁、`MediaFS` 桥接
- [ ] 重构 `core/companion/` 手机扫 TV 伴侣页（移动端 UI 适配 + 网盘凭据推送 + 实时结果反馈）
- [ ] 接入首批 3 个验证驱动：**OpenList**、**115（扫码+Cookie+风控）**、**夸克 / UC（扫码+Cookie）**
- [ ] 打通「网盘添加 → 文件夹浏览 / 开启本地刮削海报墙 → 原画直链播放 + 播放期元信息回填」三端全链路

### Stage 2：补齐国内主力网盘
- [ ] 接入 **阿里云盘（TV 扫码不限速 + `api.oplist.org`）**
- [ ] 接入 **百度网盘（Cookie + 网页扫码）**
- [ ] 接入 **123 云盘（账密 + 扫码 + Token）**
- [ ] 接入 **天翼云盘 189（全登录方式 + 个人/家庭云）**
- [ ] 接入 **移动云盘 139（扫码 + 短信 + 账密续期 + Token + 个人/家庭云）**
- [ ] Windows / Android 手机端补齐「内置网页登录自动抓 Cookie」

### Stage 3：扩展网盘
- [ ] 接入 **迅雷云盘**、**PikPak**
- [ ] 按需接入 **OneDrive / Google Drive**（复用 `api.oplist.org`）
