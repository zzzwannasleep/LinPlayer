# LinPlayer Android 移动端 UI 精细化与外观重构设计规范（SPEC）

> **状态**：待评审（落位文档，确认后由主 Agent 分发 Helium 子 Agent 逐项实施并真机验收）  
> **适用范围**：`apps/android/mobile` + `apps/android/shared`  
> **前置基线**：`MOBILE-UI-REDESIGN-SPEC.md`、`MOBILE-UHD-UI-SPEC.md`

---

## 0. 本次优化目标总览

针对真机实测暴露出的四大体验问题进行系统性重构：

1. **首页左上角 UHD 入口与下拉菜单精简**：UHD 原生模式下不再展示服务器名称与登录用户名，直接聚焦「UHD 中心」；放大品牌图标、删除冗余副标题与「添加服务器…」项、去除多余省略号并收窄下拉菜单宽度。
2. **顶部按钮与悬浮层材质重构**：淘汰现有偏实心不透明的按钮/顶栏风格，全面切换为**透明模糊遮罩（Translucent Frosted Glass）**，在海报与内容之上呈现通透轻盈的视觉层次。
3. **浅色模式全站根治**：彻底修复浅色模式下首页 Hero 白雾糊脸、白色 ArtLogo 隐身、系统状态栏文字反色缺失、白底白卡无层次等四大破相问题。
4. **设置页「外观」功能彻底重做**：消灭空壳项（无插件时点开只有「官方主题」/「无」），构建**所见即所得、即点即生效**的移动端外观定制体系（可视化颜色模式、强调色、玻璃材质、圆角风格、本机相册壁纸、全局字号缩放等）。

---

## 1. 首页顶栏 UHD 入口与服务器下拉菜单重构

### 1.1 首页左上角胶囊按钮（`ServerChip`）

| 维度 | 现状问题 | 新规范（`activeAccount.isUhd == true`） | 非 UHD 原生模式（Emby / Jellyfin / Emby 模式 UHD） |
| :--- | :--- | :--- | :--- |
| **显示文案** | 显示 `account.name`（服务器名称） | **固定仅显示 `"UHD 中心"`**，不显示服务器名与登录用户名 | 保持显示 `account.name` |
| **左侧图标尺寸** | `20.dp`（偏小、辨识度弱） | `UhdBrandIcon` 放大至 **`28.dp`**（容器 `30.dp`），居中圆形裁剪，左内边距 `5.dp` | 维持现有 `28.dp` 服务器图标 / `20.dp` 默认图标 |
| **跑马灯描边** | 已实现 `uhdMarqueeBorder` | 保持霓虹跑马灯描边，配合下方 §2 透明模糊遮罩底面更通透 | 不触发跑马灯 |
| **同看状态** | 右侧 `6.dp` 翡翠绿呼吸点 | 保持（仅同看中出现） | 无 |
| **下拉箭头** | `14.dp` | 保持 `14.dp` | 保持 `14.dp` |

### 1.2 左上角展开的服务器下拉菜单（`ServerMenu`）

1. **整体宽度收窄**：
   - 现状：`LpMenu` 固定 `.widthIn(min = 148.dp, max = 260.dp)` 且子项 `fillMaxWidth()`，导致弹出菜单过宽、右侧大片留白。
   - 新规范：为 `LpMenu` 新增 `minWidth: Dp = 148.dp, maxWidth: Dp = 260.dp` 参数；`ServerMenu` 传入 **`minWidth = 172.dp, maxWidth = 206.dp`**，紧凑贴合内容宽度。
2. **菜单底部操作项精简（去「添加服务器」+ 去省略号）**：
   - 保持在菜单最底部（服务器列表 + `Hairline` 分隔线下方），**仅保留唯一一行 `"管理服务器"`**（**去掉省略号 `…`**），点击关闭菜单并跳转 `Route.Servers`。
   - **彻底移除 `"添加服务器…"` 这一行**（添加新服务器统一收敛至「服务器管理」页）。
3. **菜单内「UHD 中心」入口行（仅 `activeAccount.isUhd == true` 显示）**：
   - 图标：`UhdBrandIcon` 从 `20.dp` 放大至 **`28.dp`**。
   - 文案：**仅保留单行 `"UHD 中心"`**（`14.sp` `SemiBold`），**彻底删除 `"概览 · 测速 · 同看"` 这一行副标题**。
   - 若当前处于同看中：在 `"UHD 中心"` 右侧、右箭头左侧显示一个 `6.dp` 翡翠绿呼吸圆点，不额外增加副标题行。
   - 紧接 `Hairline` 分隔线后列出可切换服务器列表。
4. **菜单内服务器列表项**：
   - 普通 Emby/Jellyfin 账号：保持服务器名 + 备注/用户名（单行省略）。
   - UHD 原生账号项：左侧显示 `22.dp` `UhdBrandIcon`，标题简洁显示 `"UHD"`（不重复堆砌长服务器名与登录名），选中态右侧勾选。

---

## 2. 顶部按钮与浮层：透明模糊遮罩（Translucent Frosted Glass）重设计

### 2.1 现状诊断
- 现有 `lpGlass` 在顶栏按钮上使用了 `alpha = 0.72f`（深色 `0xFF1B1B1F @ 72%~78%`，浅色 `0xFFFFFFFF @ 80%`），视觉上接近不透明实心色块；
- 首页滚过 Hero 后 `HomeFloatingTopBar` 的 `barBg` 使用 `0.84f ~ 0.90f` 纯色渐变，`TopBarCapsuleIcon` 甚至直接去掉了容器材质；
- 整体缺乏「透明模糊遮罩」的轻盈通透感。

### 2.2 新材质体系：`lpFrostedGlass`（透明模糊遮罩）

#### 技术路线
- **Android 12+（API 31+）真背景模糊**：引入轻量成熟的 Compose 实时背景模糊方案（`dev.chrisbanes.haze:haze`），在首页 / 沉浸页内容根容器挂 `Modifier.hazeSource(hazeState)`，顶部按钮、悬浮顶栏、下拉菜单、底部栏挂 `Modifier.hazeEffect(hazeState, style)` 实现**真硬件级实时高斯模糊（blurRadius = `18.dp`）**。
- **Android 11 及以下（API 24–30）优雅降级**：自动回退为高通透双层玻璃遮罩（低不透明度径向/垂直微光底色 + 高光发丝描边），保证 60fps 零卡顿。
- 尊重 `LocalMotionScale` 与省电模式（必要时可自动降级模糊半径）。

#### 三类核心场景参数规范

| 组件 | 覆盖场景 | 模糊半径 (API 31+) | 遮罩底色（Tint） | 描边（Border） | 前景图标/文字色 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **首页顶栏胶囊** (`ServerChip` / 搜索 / 设置) | Hero 海报之上（无论深浅模式） | `18.dp` | 暗色透明遮罩 `Color(0xFF101014) @ 0.30f -> 0.22f` | `0.75.dp` 顶部高光渐变 `White 0.28f -> 0.08f`（UHD 模式替换为 `uhdMarqueeBorder`） | 恒定亮白 `Color(0xFFF5F5F7)`（保证任何海报上高对比可读） |
| **首页顶栏胶囊** | 滚过 Hero 进入内容区后 | `18.dp` | 深色：`#141418 @ 0.42f`<br>浅色：`#FFFFFF @ 0.56f` | 深色：`White 0.16f`<br>浅色：`Black 0.10f` | 跟随 `Lp.colors.fg` |
| **悬浮顶栏整条背景** (`HomeFloatingTopBar` / `LpImmersive` 滚过后) | 滚过 Hero/封面后渐显 | `22.dp` | 深色：`#0C0C0E @ 0.58f`<br>浅色：`#F4F5F7 @ 0.68f` | 底部 `0.5.dp` 发丝线 `c.line` | — |
| **下拉菜单** (`ServerMenu` / `LpMenu`) | 浮在页面之上 | `24.dp` | 深色：`#16161A @ 0.68f`<br>浅色：`#FFFFFF @ 0.78f` | `0.75.dp` 柔光描边 | 跟随 `Lp.colors.fg` |
| **详情页 / 媒体库页沉浸返回与操作按钮** | 封面大图之上 | `18.dp` | 同首页海报上暗色透明遮罩 (`0.30f -> 0.22f`) | `0.75.dp` `White 0.26f -> 0.08f` | 恒定亮白 |

> **关键设计原则**：所有叠加在海报/电影剧照上的顶部按钮，**不随浅色模式变成刺眼的白底黑字实心块**，统一使用深色透明模糊遮罩 + 亮白前景，与海报融为一体；只有当页面滚离海报进入浅色正文区后，才平滑过渡为浅霜透明毛玻璃 + 深色前景。

---

## 3. 深浅主题模式全站根治（基于全量代码审计）

> 由 Helium 审计子 Agent 对 `apps/android/mobile` + `apps/android/shared` 全量扫描后，共定位 **5 类 P0（隐身/破相）、9 类 P1（低对比/层级塌陷/默认紫泄漏）、5 类 P2（硬编码与脱节）** 问题，必须在架构层统一根治，而非单页打补丁。

### 3.1 架构级根治原则：严格分离「页面表面材质」与「媒体覆层材质」

浅色模式全站大量隐身与违和 Bug 的共同根因，是把**叠在页面底色上的卡片玻璃**和**叠在电影海报/剧照上的悬浮控件**混用了同一个 `lpGlass`。本规范确立双材质契约：

1. **媒体覆层材质（`Modifier.lpMediaGlass()` — Always-On-Media）**：
   - 专门用于**直接浮在海报、剧照、视频缩略图上**的控件：首页 Hero 上方顶栏胶囊、详情页封面顶部返回/更多浮钮、单集详情页居中播放钮（`DetailPage.kt:1258`）、海报卡未看集数/评分角标（`Cards.kt:214`）。
   - **无论深色还是浅色模式，恒定采用暗色透明模糊遮罩**（`#101014 @ 0.30f -> 0.22f` + API 31+ 实时模糊 + `0.75dp` 浅白高光描边）+ **恒定亮白前景 `Color.White`**，100% 消除「浅色白底贴白字/白图标隐身」与「白块贴电影海报」违和感。
2. **页面表面材质（`Modifier.lpGlass()` — Theme-Aware）**：
   - 仅用于页面底面上的卡片、弹窗、抽屉、下拉菜单、滚离封面后的顶底栏；起止色统一收口进 `LpColors`（`glassTop` / `glassBottom` / `glassBorderTop` / `glassBorderBottom`），消除 `Scaffold.kt` 与 `HomePage.kt` 的重复硬编码。
   - **禁止 `lpGlass` 嵌套 `lpGlass`**（排查到的 6 处：`LibraryPage.kt:378`、`ServersPage.kt:327/373/1114`、`DataSourcePages.kt:457/614`、`SourcePages.kt:292`、`DetailPage.kt:888`、`SettingsPage.kt:218`）：凡位于 `LpDialog` / `LpSheet` 内部的子分组，改用语义实底 `c.s2`（或浅色 `#F4F5F7` 轻底 + `c.line` 描边），彻底告别浅色下「白玻璃叠白玻璃」层级塌陷。

### 3.2 P0 级问题逐项根治

1. **系统状态栏 / 导航栏图标反色 + 冷启动窗口背景（`MainActivity.kt` / `Theme.kt` / `themes.xml` / `colors.xml`）**
   - 在 `LpTheme` 内通过 `SideEffect` 调用 `WindowInsetsControllerCompat(window, view)`，实时同步：
     - `isAppearanceLightNavigationBars = !dark`
     - `isAppearanceLightStatusBars = !dark && !onDarkMediaTop`（提供 `LocalDarkStatusIconsOverride` 供首页 Hero 与详情页封面在未滚过时临时保持白色状态栏图标，滚过封面进入浅色正文后自动切回深色图标）。
   - 修复静态资源：`values/colors.xml` 的 `lp_bg` 改为 `#F3F4F6`（浅色画布），`values-night/colors.xml` 改为 `#000000`（对齐 `DarkColors.bg`）；`values/themes.xml` 改为 `Theme.Material.DeviceDefault.DayNight.NoActionBar`（或配齐 `values-night/themes.xml`），去除硬编码 `windowLightStatusBar = false`，消除冷启动闪黑屏与灰黑闪纯黑。
2. **海报卡「未看集数」角标隐身（`Cards.kt:214-225`）**
   - 从 `lpGlass` 切换为 `lpMediaGlass()`（恒深透明模糊 + `Color.White`），同时评分角标（`Cards.kt:238`）同步走 `lpMediaGlass()` + 亮香槟金，在深浅模式下均锐利通透。
3. **单集详情页居中播放按钮隐身（`DetailPage.kt:1258-1273`）**
   - 从 `lpGlass` 切换为 `lpMediaGlass()`（恒深透明模糊圆钮 + `Color.White` 播放图标）。
4. **首页 Hero & 详情页 `SeriesHero` 白雾糊脸 + 白色 ArtLogo 隐身（`Hero3DShelfMobile.kt:227` / `DetailPage.kt:1054-1145`）**
   - **首页 `Hero3DShelfMobile`**：
     - 内部永远使用影院暗幕渐变（顶部 `Black 0.42f -> Transparent`；底部 `Transparent -> Black 0.48f -> Black 0.78f`），前景文字固定亮白体系（`#F5F5F7` / `White 78%` / `#F2C97D`），保护白色 ArtLogo 100% 清晰。
     - 深色模式继续全出血融入纯黑 `#000000`；**浅色模式改为底部 `24.dp` 圆角影院画框**，干净落在 `#F3F4F6` 浅灰画布上（彻底消灭白雾）。
     - 同步修复 `Hero3DShelfMobile.kt:277`：`app.imageUrl` → `app.itemImageUrl(film, "Logo", 280)`。
   - **详情页 `DetailPage.SeriesHero`**：
     - 浅色模式下不再把海报用 `.dissolve(0.46f, 0.99f)` 融进纯白底（否则白色 ArtLogo 与顶部黑幕割裂且隐身）；改为与首页一致的**底部影院暗幕 + 浅色模式 `24.dp` 底部圆角画框**，白色 ArtLogo 与片名稳落暗幕之上，下方简介/播放按钮区干净承接浅色画布；顶部返回/更多浮钮统一切换为 `lpMediaGlass()` 并联动 `onDarkMediaTop` 状态栏白色图标。

### 3.3 P1 & P2 级全站问题逐项根治

1. **重构 `LightColors` 画廊灰白阶梯 & 补齐 M3 `ColorScheme`（`Theme.kt`）**
   - `bg = #F3F4F6`（温润浅灰画布）、`bgElevated = #FFFFFF`、`s1 = #FFFFFF`（纯白浮起卡片，与浅灰画布形成清晰层级）、`s2 = #E9ECF0`、`s3 = #DCE0E6`、`line = Black 7%`、`line2 = Black 13%`、`fg = #141518`、`fg2 = #525660`、`fg3 = #8A909B`。
   - **完整覆写 M3 `ColorScheme`**（补齐 `secondary`、`secondaryContainer`、`onSecondaryContainer`、`tertiary`、`surfaceContainer*` 全量映射到中性灰阶），彻底根治 `SettingsPage.kt:1733` `LinearProgressIndicator` 漏出 M3 默认薰衣草紫的问题。
2. **弹窗/抽屉遮罩极性统一 & `LpField` 输入框边界可见（`Base.kt`）**
   - `LpDialog`（L783）与 `LpSheet`（L828）统一采用**深色半透明遮罩**（`Color.Black.copy(alpha = if (c.isDark) 0.76f else 0.42f)`），淘汰 `LpDialog` 的 72% 白雾糊脸（`LightColors.scrim` 同步修正为 `Color(0x6B000000)`）。
   - `LpField`（L388-400）：底色改用 `c.s2`（浅色 `#E9ECF0` 在白色弹窗/卡片上边界清晰），并给 `unfocusedIndicatorColor = c.line`、聚焦态 `c.acc`，彻底解决弹窗内输入框与白玻璃同色隐身。
3. **业务页面浅色高对比适配**：
   - **排行榜 Top-3 领奖台徽章（`DiscoverPages.kt:94-96`）**：改为深浅双态色值（浅色模式：金 `#A67312`、银 `#5E6472`、铜 `#9A5B25`），保证在浅色卡片上 ≥ 4.5:1 对比度。
   - **UHD 测速仪表盘 Canvas 与进度条（`UhdPage.kt:1634-1818`）**：引入深浅双态仪表盘色板（浅色模式使用饱和度更高的深翡翠 `#059669` / 深海蓝 `#0284C7` / 炭灰 `#64748B`；刻度 `c.line2`、主弧底轨 `c.s3`），确保白卡上刻度、指针、进度条清晰锐利。
   - **UHD 跑马灯底轨与品牌图标描边（`UhdChrome.kt:93, 100-110`）**：`UhdBrandIcon` 内描边改用 `if (c.isDark) White 22% else Black 14%`；`uhdMarqueeBorder` 非彩虹段 58% 底轨按深浅模式切换（深色 `White 10%` / 浅色 `Black 12%`），并按浅色底面微调色带饱和度。
   - **缩略图进度条补齐暗幕（`DetailPage.kt:2267` `AllEpisodesSheet`、`DataSourcePages.kt:127` `SourceCard`）**：统一像 `Cards.kt` 一样垫 `Black 0.65f` 底部暗幕 + `White 0.30f` 轨 + `Color.White` 进度条，深浅模式/亮暗画面均清晰可见。
   - **零散硬编码清理**：`ServersPage.kt:748`（`White 4%` → `c.s2.copy(alpha = 0.55f)`）、`HomePage.kt:584`（硬编码荧光绿 → `c.ok`）、`PluginTheme.kt:101`（双模式主题数值 token 按 `isDark` 读取而非恒取 dark）。

---

## 4. 设置页「外观」模块彻底重新设计

### 4.1 现状问题
- 「颜色模式」藏在二级弹窗里，且浅色模式不可用；
- 「界面主题」无主题插件时点开只有 1 个「官方主题」，形同虚设；
- 「壁纸」无壁纸插件时点开只有 1 个「无」，无法选本机相册图片；
- 缺少真正实用的移动端外观定制项（强调色、材质通透度、圆角风格、全局字号缩放）。

### 4.2 新「外观」页面信息架构（自上而下，零空壳、全即时生效）

#### 区块 0：实时外观预览卡（Live Preview Card）
- 置于页面最上方，高度约 `132.dp`，内部实时渲染一个微缩画布：
  - 模拟迷你顶部透明模糊胶囊（含搜索圆按钮）
  - 模拟一张带评分角标的迷你海报卡 + 进度条 + 主操作按钮
- 用户点击下方任意设置（深浅模式、强调色、玻璃材质、圆角风格、字号、海报角标），预览卡**原地 60fps 实时响应**。

#### 区块 1：色彩与主题
1. **颜色模式（三卡横排直选，取消二级弹窗）**
   - 三张等宽可视化示意卡：**跟随系统**（左右深浅双拼示意）/ **深色**（纯黑画布示意）/ **浅色**（浅灰+白卡示意），选中态高对比边框 + 强调色对勾，点击即时生效。
2. **强调色（Accent Color，即点即生效）**
   - 正式打通 `UiPrefs.accent` -> `LpTheme(accentOverride = ...)`（此前 `LpTheme` 虽有参数但 `MainActivity` 未传）。
   - 单行 6 枚精选画廊色点（圆形 `32.dp`，选中态外圈环 + 内勾）：
     - `default`：极简原色（暗色纯白 / 亮色炭黑）
     - `gold`：香槟金 (`#D9AE5F`)
     - `cyan`：极光青 (`#00C8E8`)
     - `blue`：深海蓝 (`#3B82F6`)
     - `purple`：霓虹紫 (`#A855F7`)
     - `rose`：绯红 (`#F43F5E`)

#### 区块 2：界面材质与版式
1. **顶部与浮层材质**（分段控件 `SegRow`，即时生效）
   - **透明模糊**（默认，§2 透明模糊遮罩风格） / **深邃雾面**（更高遮罩对比度，适合极高亮度海报或偏好更稳重底色的用户）。
   - 持久化至 `UiPrefs.glassStyle`（`"frosted"` / `"tinted"`）。
2. **界面圆角**（分段控件 `SegRow`，即时生效，无需重启）
   - **硬朗**（`0.65x`）/ **标准**（`1.0x`，默认）/ **圆润**（`1.35x`）。
   - 技术改造：将 `LpR` 升级为由 Compose State / `LocalLpRadius` 驱动，切换时全站卡片、胶囊、弹窗即时平滑过渡，**不再需要重启应用**。
3. **海报显示**
   - **显示评分角标**（开关，默认开启）：控制海报卡片上的评分角标显示与否（`UiPrefs.showRatingBadge`）。
   - **卡片标题行数**（分段控件：**单行** / **双行**，默认单行，`UiPrefs.cardTitleLines`）。

#### 区块 3：背景壁纸（支持本机相册 + 插件壁纸）
1. **壁纸来源行**：
   - 显示当前壁纸缩略图（若已设置）与名称（`无` / `本机图片` / `<插件壁纸名>`）。
   - 点击直接打开「背景壁纸」底部抽屉，内置：
     - **从相册选择图片**（调用系统 `PickVisualMedia(ImageOnly)`，复制到 `filesDir/ui-wallpaper.jpg` 持久化，冷启动自动恢复，即时生效）
     - **插件壁纸列表**（仅当 `plugin.wallpapers` 非空时展示，不再为空插件画空列表）
     - **清除壁纸**（仅当前有壁纸时显示，红字快捷恢复纯色画廊）
2. **壁纸模糊 & 壁纸压暗滑块**：
   - 当本机壁纸或插件壁纸任一生效时自动展开（模糊滑块仍按 Android 12+ 可用性条件显示），拖动松手即时生效。

#### 区块 4：字体与字号
1. **界面字号**（分段控件 `SegRow`，即时生效）
   - **紧凑（0.92x）** / **标准（1.00x，默认）** / **大号（1.10x）**。
   - 持久化至 `UiPrefs.fontScale`，在 `LpTheme` 内通过调整 `LocalDensity` 的 `fontScale` 实现全局文字与行高按比例平滑缩放。
2. **自定义字体**：
   - 保留 `.ttf / .otf` 导入功能，优化文件选择 MIME 过滤并在行内增加一行简短样例文字预览（`"LinPlayer 影音画廊 · 12345"`），支持一键「恢复默认字体」。

#### 区块 5：主题插件（条件显示）
- **仅当 `plugin.themes` 返回非空列表时才显示本分组**；未安装第三方主题插件时整组隐藏，彻底消除「点开只有一个官方主题」的无效交互。

---

## 5. 持久化与架构边界检查

- 新增外观偏好项均属于「纯本机呈现偏好」（`SPEC.md §8.5` 既有白名单例外，与现有 `theme` / `uiFont` / `wallBlur` / `wallDim` 同级），统一收口于 `apps/android/shared/src/main/kotlin/xyz/linplayer/app/data/UiPrefs.kt`：
  - `accent: String`（`"default"` / `"gold"` / `"cyan"` / `"blue"` / `"purple"` / `"rose"`）
  - `glassStyle: String`（`"frosted"` / `"tinted"`）
  - `radiusStyle: String`（`"sharp"` / `"standard"` / `"round"`）
  - `fontScale: Float`（`0.92f` / `1.0f` / `1.10f`）
  - `localWallpaper: String`（应用私有目录图片绝对路径，空字符串表示无）
  - `showRatingBadge: Boolean`（默认 `true`）
  - `cardTitleLines: Int`（`1` / `2`，默认 `1`）
- 与 `WallpaperLayer.kt` 联动：优先渲染用户选定的本机壁纸（若 `UiPrefs.localWallpaper` 非空且文件存在），否则回退到插件壁纸 / 主题默认壁纸；有本机壁纸时 `pageBg()` 同样让开透明底色，且保留 `wallBlur` 与 `wallDim` 调节。

---

## 6. 实施分期与验收清单

待用户确认本 SPEC 后，由主 Agent 拆分为 4 个边界清晰、无文件冲突的 Helium 子 Agent 阶段任务落地：

1. **Helium-1（主题底座、材质引擎与共用组件根治 — `shared`）**：
   - 引入 Haze 实时模糊依赖 + 在 `Base.kt` 建立 `lpMediaGlass`（媒体覆层恒暗模糊）与升级 `lpGlass`（读取 `LpColors` 玻璃色值并支持模糊）；
   - 重构 `Theme.kt`（新 `LightColors` 画廊灰白阶梯、完整 M3 `ColorScheme` 消除默认紫、`accentOverride` / `fontScale` / `LocalLpRadius` 即时重组、`WindowInsetsControllerCompat` 系统栏动态反色）；
   - 修复 `values/colors.xml`、`values-night/colors.xml`、`values/themes.xml` 冷启动闪屏；
   - 修复 `Base.kt`（`LpDialog`/`LpSheet` 遮罩统一深色、`LpField` 浅色边界清晰、`LpMenu` 支持自定义宽度）、`Cards.kt`（未看集数与评分角标切 `lpMediaGlass`、接入 `showRatingBadge` & `cardTitleLines`）；
   - 扩展 `UiPrefs.kt` 与 `WallpaperLayer.kt`（支持本机相册壁纸 + 实时模糊/压暗）、修复 `PluginTheme.kt` 双模式数值 token。
2. **Helium-2（首页顶栏、下拉菜单、Hero 与壳层 — `HomePage` / `Hero3DShelfMobile` / `Scaffold` / `UhdChrome`）**：
   - 改造 `HomePage.kt`（UHD 胶囊固定「UHD 中心」+ `28.dp` 放大图标 + 透明模糊遮罩按钮 + 收窄 `ServerMenu` 至 `172–206dp` + 菜单内 `UHD 中心` 图标放大至 `28dp` 并删掉 `概览 · 测速 · 同看` + 菜单最底部仅保留无省略号的「管理服务器」+ 移除「添加服务器…」+ 同看点改用 `c.ok`）；
   - 改造 `Hero3DShelfMobile.kt`（双模式影院暗幕保护白色 ArtLogo + 浅色模式 `24.dp` 圆角画框 + `itemImageUrl` Logo 修复 + 状态栏暗顶联动）；
   - 改造 `Scaffold.kt`（顶底栏复用透明模糊玻璃，去除硬编码玻璃色）与 `UhdChrome.kt`（跑马灯 58% 底轨与圆形图标描边适配浅色）。
3. **Helium-3（详情页、发现页、UHD 中心、服务器页等全站浅色与嵌套玻璃修复）**：
   - 修复 `DetailPage.kt`（`SeriesHero` 浅色圆角画框+影院暗幕、单集居中播放钮切 `lpMediaGlass`、顶部浮钮切 `lpMediaGlass`+状态栏联动、`AllEpisodesSheet` 进度条补暗幕、去 `LpSheet` 内嵌套 `lpGlass`）；
   - 修复 `DiscoverPages.kt`（领奖台徽章双态高对比）、`UhdPage.kt`（测速仪表盘 Canvas 与刻度双态高对比）、`ServersPage.kt`（去 `White 4%` 硬编码与嵌套 `lpGlass`）、`LibraryPage.kt` / `DataSourcePages.kt` / `SourcePages.kt`（去嵌套 `lpGlass`、`SourceCard` 进度条补暗幕）。
4. **Helium-4（设置页「外观」模块彻底重构 — `SettingsPage` / `ThemePicker`）**：
   - 重写 `AppearancePanel`：顶部实时外观预览卡 + 三卡颜色模式直选 + 6 枚强调色圆点 + 透明模糊/深邃雾面材质切换 + 硬朗/标准/圆润圆角即时切换 + 海报评分角标与标题行数 + 本机相册选图壁纸（含缩略图/一键清除/模糊与压暗滑块）+ 全局字号缩放 + 优化自定义字体预览 + 无主题插件时隐藏空壳主题行。
5. **主 Agent 验收**：`check-plugin-ui.py` + `LogicTest` + Release APK 构建安装到真机 `d78155f9`，对深色/浅色首页、下拉菜单、详情页、UHD 中心、设置「外观」页逐页截屏肉眼验收。
