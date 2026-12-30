# 全功能路由与页面规格 (`PAGES-AND-FEATURES.md`)

> 本客户端承诺 **功能零阉割**：完整保留现有 [apps/android/tv/src/main/kotlin/xyz/linplayer/app/tv/TvNav.kt](../../apps/android/tv/src/main/kotlin/xyz/linplayer/app/tv/TvNav.kt) 中定义的全部业务路由与 Go Core 能力，仅将 UI 呈现重构为低开销原生 View 布局。

---

## 1. 全量路由对照表（1:1 映射现有 `TvRoute`）

| 路由 | 导航轨索引 | 原生容器 | 核心职责 |
| :--- | :---: | :--- | :--- |
| `Onboarding` | `-1`（全屏） | `OnboardingFragment` | 首次启动引导：扫码添加服务器 / 手动输入 Emby / 挂载本地目录 |
| `Search` | `0` | `SearchFragment` | 全库/聚合搜索 + 精简 TV 键盘 + 手机扫码输字 (`TvCompanionTextBus`) |
| `Home` | `1` | `HomeFragment` | 静态头图横幅（300ms 防抖）+ 继续观看 + 媒体库入口行 + 最新入库行 |
| `Library(viewId?)` | `2` | `LibraryFragment` | 无 `viewId` 为选库网格；带 `viewId` 为媒体库海报墙 + 顶部筛选条（排序/年份/类型/标签） |
| `Favorites` | `3` | `FavoritesFragment` | 收藏影视/剧集/演职员 + 顶部入口进入全局观看历史 (`History`) |
| `History` | `3` | `HistoryFragment` | 跨服/本地全局观看历史（从收藏页下钻） |
| `Discover` | `4` | `DiscoverFragment` | 发现页、推荐与榜单（支持插件扩展源） |
| `Uhd` | `8`（按权限显隐） | `UhdFragment` | 原生 UHD 4K 中心（仅 UHD 账号在导航轨可见） |
| `Downloads` | `5` | `DownloadsFragment` | 离线下载队列管理、进度展示、下载完成直接走 `player.playLocal` |
| `Servers` | `6` | `ServersFragment` | 多服务器切换、聚合源开关、添加服务器/挂载本地目录/网盘入口 |
| `Lines(serverId)` | `6`（下钻） | `LinesFragment` | 单服务器多线路测速、优选、排序与切换 |
| `AddServer` | `6`（下钻） | `AddServerFragment` | Emby / Jellyfin 服务器添加（支持二维码手机端伴侣页输入） |
| `LocalPicker` | `6`（下钻） | `LocalPickerFragment` | 选择本机存储 / U 盘目录（兼容 Android 5–7 传统文件路径与 SAF） |
| `LocalDir(dirId, trail)` | `2`（下钻） | `LocalDirFragment` | 本机/U 盘文件树浏览、直播（走 `source.play`）与触发刮削 |
| `Unmatched(serverId)` | `2`（下钻） | `UnmatchedFragment` | 本地/网盘未匹配文件人工修正刮削条目 |
| `LocalPosterDetail` | `-1`（全屏） | `LocalPosterDetailFragment` | 本地/网盘海报墙刮削影视详情页 |
| `Detail(itemId, type)` | `-1`（全屏） | `DetailFragment` | Emby 电影 / 剧集 / 合集详情（简介、版本、音轨/字幕预选、分季分集、演职员、相似推荐） |
| `Episode(itemId)` | `-1`（全屏） | `EpisodeFragment` | 单集详情页（换集走 `replaceTop` 不叠加栈深） |
| `Person(personId)` | `-1`（全屏） | `PersonFragment` | 演职员简介与参演作品网格 |
| `SourceCategory` | `1`（下钻） | `SourceCategoryFragment` | 网盘与插件数据源分类海报墙 |
| `SourceDetail` | `-1`（全屏） | `SourceDetailFragment` | 网盘/插件数据源详情与线路/选集播放（走 `source.playItem`） |
| `Player(...)` | `-1`（全屏） | `PlayerFragment` | 全屏双内核播放器（详见 [PLAYER-SPEC.md](PLAYER-SPEC.md)） |
| `Settings` | `7` | `SettingsFragment` | 左侧分组列表 + 右侧设置项列表的双栏经典 TV 设置中心 |
| `Plugins` / `Extensions` / `PluginPage` | `7`（下钻） | `PluginsFragment` / `PluginPageFragment` | 插件管理、启停、安装与插件自定义页面原生渲染 |

---

## 2. 重点页面低开销原生改造要点

### 2.1 首页 (`HomeFragment`)
- **移除**：3D 轮播 `Hero3DShelf`、全屏高斯模糊背景、背景溶解切换。
- **改为**：
  - 顶部 `200dp` 高度静态信息区：左侧显示当前聚焦影片的 `片名 (26sp)` + `年份/评分/分辨率 meta` + `2 行简介`，右侧显示 `16:9` 静态剧照（边缘用静态 XML 渐变遮罩与 `#0E1116` 底色自然融合）。
  - 下方为单一 `VerticalGridView`，每行嵌套一个 `HorizontalGridView`（共享同一个 `RecyclerView.RecycledViewPool`，大幅降低老盒子滑动时 ViewHolder 重复 inflate 的卡顿）。
  - 行顺序：继续观看（横版 16:9 卡片 + 底部细进度条）→ 媒体库快捷入口 → 各媒体库最新入库（竖版 2:3 海报）。

### 2.2 详情页 (`DetailFragment` / `LocalPosterDetailFragment` / `SourceDetailFragment`)
- **布局**：单 `VerticalGridView` 驱动全页（Header ViewType + 按钮条 + 分季/分集横向行 + 演职员横向行 + 相似推荐行）。
- **无模糊背景**：顶部放置一张低分辨率横版剧照叠加静态暗色渐变遮罩（`#CC0E1116 → #FF0E1116`），零实时模糊开销。
- **版本与轨道预选**：保留完整的版本选择、音轨/字幕预选（严格遵守「仅用户主动确认过才传 `versionId`，否则交给核心层版本正则」的既定规则）。

### 2.3 本地媒体、海报墙与刮削 (`Local*`)
- 完整复用 `core/localmedia` 后端（严格只读，绝不向用户目录写入任何 `.nfo` / 图片）。
- **Android 5–7 存储权限适配**：
  - Android 5.0–5.1（API 21–22）：安装时即获 `READ_EXTERNAL_STORAGE`，可直接扫描 `/storage/` 与挂载的 U 盘路径。
  - Android 6.0–7.1（API 23–25）：首次进入 `LocalPicker` 时申请运行时 `READ_EXTERNAL_STORAGE` 权限，同时支持输入自定义路径。
- 本地海报墙直接复用通用的 `VerticalGridView` 海报网格 + 顶部轻量筛选 Chip，不再单独维护复杂的覆层组件。

### 2.4 网盘与多数据源 (`CloudDrive` / `Source*`)
- 13 家网盘驱动、扫码/伴侣页授权、只读风控（预取并发 1–2 线程）全部由 Go Core (`core/clouddrive`) 完成。
- TV 端只负责展示核心返回的授权二维码（`zxing` 生成静态黑白 Bitmap）与目录/影视卡片列表，完全无浏览器内嵌负担。

### 2.5 搜索与手机扫码输入 (`SearchFragment`)
- 电视遥控器打字痛点保留双重解法：
  1. 左侧内置极简 T9 / 26 键原生虚拟键盘（`GridLayout` + 纯文本按键，点击响应快于系统输入法弹出）+ 系统 IME 输入框兜底；
  2. 右上角/侧边保留「手机扫码输字」二维码，复用 `TvCompanionTextBus` 实时同步手机端输入的关键词。

### 2.6 设置中心 (`SettingsFragment`)
采用经典 **左分类（`220dp`）+ 右列表** 双栏布局，覆盖现有全部设置分组：
1. **播放设置**：默认内核（ExoPlayer / libmpv / 外部播放器）、硬解策略（`mediacodec-copy` / `mediacodec` / 软解）、默认音频软解开关、片头片尾跳过、自动连播、字幕样式与字体大小、弹幕开关与低端机限流。
2. **在线字幕设置**：6 大字幕源开关与优先级、语言偏好、自动搜索与下载策略（对齐 [../ONLINE-SUBTITLES-SPEC.md](../ONLINE-SUBTITLES-SPEC.md)）。
3. **网络与代理**：Mihomo 代理启停与局域网配置接收（复用 `MihomoManager` / `MihomoLanReceiver`）、自定义代理、忽略不受信任 HTTPS 证书开关、CF 优选。
4. **本地刮削**：TMDB / MoviePilot 识别词配置、AI 兜底配置、刮削并发数（老盒子建议默认低并发）。
5. **WebDAV 与云同步**：WebDAV 备份/恢复、多端云同步（对齐 [../SYNC-DATA-SPEC.md](../SYNC-DATA-SPEC.md)）。
6. **界面与性能**：关闭所有过渡动画开关、海报省内存模式（`RGB_565`）、清除图片缓存、查看存储占用。
7. **插件与扩展**：插件仓库管理、插件启停、设置段展示。
8. **关于与更新**：版本号、`liblpcore` ABI 版本、`libmpv` 版本、日志导出（脱敏）、应用内检查更新。

### 2.7 插件系统原生精简渲染 (`PluginPageFragment` / `NativePluginRenderer`)
- 保留 `core/plugin` 全部数据源、搜索、详情、弹窗与设置段能力。
- 依据 [../plugin-system/spec/07-ui.md](../plugin-system/spec/07-ui.md) 的 UI 协议，实现轻量原生 View 映射器，支持核心组件：`Column/Row`、`Text`、`Button`、`Card/PosterGrid`、`ListItem`、`Switch`、`Select`、`Dialog`、`QrCode`。
- 插件声明的动态壁纸 / 复杂特效在低版本 TV 端默认降级为静态纯色或静态图，保证稳定不卡顿。
