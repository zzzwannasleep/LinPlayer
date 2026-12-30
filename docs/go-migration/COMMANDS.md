# 命令契约 · COMMANDS

> 状态:**手维护真源**(2026-09-04 起)。三端 FFI 绑定由 `scripts/gen-bindings.py` 从本文件生成。
>
> ★ 以前它是从 Tauri 注册表**自动生成**的。Rust 栈删除后数据源没了 ——
>   Go 的 handler 是 `map[string]any -> any`,没有静态签名可抽,签名列生成不出来。
> ★ 那么「表和事实分家」谁来守?`scripts/check-bindings.sh` **第 4 关**:
>   它拿本文件和 Go 注册表做**双向**比对 —— 本文件有而 Go 没注册、
>   Go 注册了而本文件没有,两个方向都红。加命令必须同时改这里。
> 三端绑定:`python scripts/gen-bindings.py` · 校验(含与 Go 注册表双向比对):`bash scripts/check-bindings.sh`
> 架构见 `SPEC.md` §5.6。

## 这份文档怎么用

1. **它是四方比对的基准。** `COMMANDS.md` ↔ Go 注册表 ↔ 三端生成的绑定,任何一方缺一条即 CI 红。
2. **三端的绑定层从这里生成,不许手写。** 266 × 3 = 798 次抄写机会,错的那几次全是运行时才发现。
3. **「移植」列是阶段 3 的进度表。** 一条命令的 Go 实现 + 单测 + 差分对账全通过,才允许打勾。

## 规范

- 新命令名统一 `<域>.<动作>`,动作用 camelCase。理由:三端各写一遍绑定时,
  `views` 这种无前缀的名字会被三个人理解成三件事。
- **命令表全平台一致。** 「安卓已注册」列标 ❌ 的,在新契约里**仍然存在**,
  只是在该平台返回 `E_UNSUPPORTED`。UI 启动时调 `system.capabilities` 拿支持集来隐藏入口。
  > 现状是安卓少注册 22 条(文件选择器 / mpv.conf / 预加载设置 / 播放窗控制)。
  > 两份不同的命令表 = 两份不同的契约测试,而漏的那份就是「安卓上点了没反应」。
- 参数与返回类型列的是**现有 Rust 签名**,是移植时的对账基准,**不是**新契约的最终类型。
  新契约的 JSON 形状在各模块移植时定稿并回填。
- 现有签名里的 `state` / `app` / `window` 参数已隐去(Tauri 注入的,新架构没有)。

## 待办:本文档自身

- [x] 绑定生成器 `scripts/gen-bindings.py`(从本文件生成三端绑定)
- [x] 生成器接进门禁(`scripts/check-bindings.sh` 第 1 关)
- [ ] 每条命令补一句语义说明(现在只有签名)
- [ ] 新契约的 JSON 形状随移植回填
- [ ] `system.capabilities` 的返回结构定稿(见 `SPEC.md` §5.6)

---

<!-- BEGIN GENERATED -->
| 域 | 前缀 | 条数 | 安卓已有 |
|---|---|--:|--:|
| Emby 浏览与详情 | `emby.*` | 44 | 40 |
| 账号与线路 | `account.*` | 21 | 21 |
| 播放器 | `player.*` | 58 | 40 |
| 媒体源与数据源 | `source.*` | 30 | 30 |
| 弹幕 | `danmaku.*` | 17 | 17 |
| 下载 | `download.*` | 9 | 8 |
| 设置与偏好 | `prefs.*` | 33 | 21 |
| 系统 | `system.*` | 20 | 10 |
| 手机扫码遥控(电视端) | `companion.*` | 4 | 0 |
| 同步账号与追剧日历 | `sync.*` | 14 | 14 |
| 插件 | `plugin.*` | 32 | 32 |
| **合计** | | **282** | **233** |

### Emby 浏览与详情 · `emby.*` — 44 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `emby.aggregateOverview` | `aggregate_overview` | `—` | `Result<Vec<SourceOverview>, String>` | ✅ |
| [x] | `emby.aggregateSearch` | `aggregate_search` | `query: String, include_episodes: Option<bool>` | `Result<Vec<ServerGroup>, String>` | ✅ |
| [x] | `emby.rankingCategories` | `ranking_categories` | `—` | `Vec<ranking::Category>` | ✅ |
| [x] | `emby.rankingFetch` | `ranking_fetch` | `category_id: String, force_refresh: Option<bool>` | `Result<Vec<ranking::Entry>, String>` | ✅ |
| [x] | `emby.aggregateVersions` | **新增** | `item_id, server_id: Option<String>, version_regex: Option<String>` | `Vec<aggregate::VersionGroup>` | — | <!-- 跨服聚合同一部片的版本表。匹配判据与跨服续播共用 history.MatchCandidates -->
| [x] | `emby.blockedList` | `blocked_list` | `—` | `Entry` | ✅ |
| [x] | `emby.counts` | **新增** | `server, token, user_id` | `Counts` | — | <!-- 媒体库规模统计。Rust 版里 emby::counts 只被 aggregate_overview 内部调用,没单独成命令 -->
| [x] | `emby.currentSession` | `current_session` | `—` | `Option<LoginResult>` | ✅ |
| [x] | `emby.getFilters` | `get_filters` | `parent_id: String` | `Result<emby::Filters, String>` | ✅ |
| [x] | `emby.isAdmin` | `is_admin` | `—` | `Result<bool, String>` | ✅ |
| [x] | `emby.itemDetail` | `item_detail` | `item_id: String, // 缺省 = true（桌面/TV 的旧调用点不传，行为不变）。 // 手机端传 false：它按季分页拉集，不需要这一坨。 with_children: Option<bool>` | `Result<emby::ItemDetail, String>` | ✅ |
| [x] | `emby.itemMedia` | `item_media` | `item_id: String` | `Result<Vec<emby::MediaVersion>, String>` | ✅ |
| [x] | `emby.listCollections` | `list_collections` | `—` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.collectionItems` | **新增** | `item_id: String` | `CollectionItems` | — | <!-- 合集成员，影片/剧集分开（合集页原来一个字都画不出来） -->
| [x] | `emby.listFavorites` | `list_favorites` | `—` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.listItems` | `list_items` | `parent_id: String` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.listItemsPage` | `list_items_page` | `parent_id: String, start_index: Option<u32>, limit: Option<u32>, sort_by: Option<String>, sort_order: Option<String>, genres: Option<Vec<String>>, tags: Option<Vec<String>>, years: Option<Vec<i32>>, studios: Option<Vec<String>>, rating_min: Option<f64>, rating_max: Option<f64>` | `Page` | ✅ |
| [x] | `emby.listLatest` | `list_latest` | `parent_id: String, limit: u32` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.listNextUp` | `list_next_up` | `limit: u32` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.listRandom` | `list_random` | `limit: u32` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.listResume` | `list_resume` | `limit: u32` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.login` | `login` | `server: String, username: String, password: String` | `Result<LoginResult, String>` | ✅ |
| [x] | `emby.logout` | **新增** | `server, token, user_id, device_id` | `{ server_ok: bool }` | — | <!-- 服务端登出。尽力而为:某 fork 该端点 404 且 token 仍可用,失败不挡本地删账号 -->
| [x] | `emby.personDetail` | `person_detail` | `person_id: String` | `Result<emby::PersonDetail, String>` | ✅ |
| [x] | `emby.personItems` | `person_items` | `person_id: String, limit: Option<u32>` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.permissions` | **新增** | `—` | `{is_admin, can_download}` | ✅ | <!-- 一次请求同时回答「是不是管理员」和「能不能下载」;缺字段一律判否 -->
| [x] | `emby.refreshItem` | `refresh_item` | `item_id: String, full: bool` | `Result<(), String>` | ✅ |
| [x] | `emby.relogin` | `relogin` | `server_id: String, username: String, password: String` | `Result<(), String>` | ✅ |
| [x] | `emby.reportProgress` | `report_progress` | `pos: f64, paused: bool` | `Result<(), String>` | ✅ |
| [x] | `emby.scanLibraries` | `scan_libraries` | `—` | `Result<(), String>` | ✅ |
| [x] | `emby.search` | `search` | `query: String, types: Option<Vec<String>>, limit: Option<u32>, parent_id: Option<String>` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.searchSuggest` | **新增** | `query: String, limit: Option<u32>` | `Vec<String>` | ✅ | <!-- 首字母 / 关键词搜索联想（爱奇艺 Suggest，无需登录会话） -->
| [x] | `emby.seasonEpisodes` | `season_episodes` | `parent_id: String, start_index: Option<i64>, limit: Option<i64>` | `Page` | ✅ |
| [x] | `emby.seriesSeasons` | `series_seasons` | `series_id: String` | `Result<Vec<emby::SeasonInfo>, String>` | ✅ |
| [x] | `emby.providers` | **新增** | `item_id: String, series_id: Option<String>` | `Map<String,String>` | ✅ | <!-- 条目的外部 id 表(tmdb/imdb/…),键小写。同步插件拿它对 Trakt 条目;分集自己没刮到就问它所属的剧 -->
| [x] | `emby.setBlocked` | `set_blocked` | `item_id: String, name: String, blocked: bool` | `()` | ✅ |
| [x] | `emby.setFavorite` | `set_favorite` | `item_id: String, fav: bool` | `Result<(), String>` | ✅ |
| [x] | `emby.setPlayed` | `set_played` | `item_id: String, played: bool` | `Result<(), String>` | ✅ |
| [x] | `emby.hideResume` | `hide_resume` | `item_id: String, hide: bool` | `Result<(), String>` | ✅ |
| [x] | `emby.similarItems` | `similar_items` | `item_id: String` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.views` | `views` | `include_blocked: Option<bool>` | `Result<Vec<Item>, String>` | ✅ |
| [x] | `emby.watchHistoryClear` | `watch_history_clear` | `—` | `()` | ✅ |
| [x] | `emby.watchHistoryDelete` | `watch_history_delete` | `record_id: String` | `()` | ✅ |
| [x] | `emby.watchHistoryList` | `watch_history_list` | `current_only: bool` | `Vec<wh::Record>` | ✅ |
| [x] | `emby.watchHistoryRestoreCandidate` | `watch_history_restore_candidate` | `candidate: wh::RestoreCandidate` | `Result<bool, String>` | ✅ |
| [x] | `emby.watchHistoryScanRestore` | `watch_history_scan_restore` | `—` | `Result<linplayer_core::watch_history_sync::RestoreReport, String>` | ✅ |
| [x] | `emby.writebackClearFinished` | **新增** | `—` | `WritebackStatus` | ✅ |
| [x] | `emby.writebackRetry` | **新增** | `task_id: Option<String>` | `WritebackStatus` | ✅ |
| [x] | `emby.writebackStatus` | **新增** | `—` | `WritebackStatus` | ✅ |

### 账号与线路 · `account.*` — 21 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `account.batchAddServers` | `batch_add_servers` | `blocks: Vec<linplayer_core::server_batch::ParsedServerBlock>, fallback_username: Option<String>, fallback_password: Option<String>, fallback_name: Option<String>` | `Result<Vec<BatchAddResult>, String>` | ✅ |
| [x] | `account.batchParse` | `batch_parse` | `text: String` | `Vec<linplayer_core::server_batch::ParsedServerBlock>` | ✅ |
| [x] | `account.clearAccountIcon` | `clear_account_icon` | `server_id: String` | `()` | ✅ |
| [x] | `account.getCrossServerResume` | `get_cross_server_resume` | `—` | `bool` | ✅ |
| [x] | `account.icon` | `account_icon` | `server_id: String` | `Result<IconData, String>` | ✅ |
| [x] | `account.listAccounts` | `list_accounts` | `—` | `Info` | ✅ |
| [x] | `account.parseDeepLink` | `parse_deep_link` | `url: String` | `DeepLink` | ✅ |
| [x] | `account.probeAccounts` | `probe_accounts` | `—` | `ProbeResult` | ✅ |
| [x] | `account.probeLine` | `probe_line` | `server_id: String, index: usize` | `Result<LineProbe, String>` | ✅ |
| [x] | `account.probeLines` | `probe_lines` | `server_id: String` | `Result<Vec<LineProbe>, String>` | ✅ |
| [x] | `account.removeAccount` | `remove_account` | `server_id: String` | `Result<(), String>` | ✅ |
| [x] | `account.reorderAccounts` | `reorder_accounts` | `from: usize, to: usize` | `Result<(), String>` | ✅ |
| [x] | `account.setAccountIconFile` | `set_account_icon_file` | `server_id: String, file_path: String` | `Result<String, String>` | ✅ |
| [x] | `account.setActiveLine` | `set_active_line` | `server_id: String, index: usize` | `Result<(), String>` | ✅ |
| [x] | `account.setActiveServer` | `set_active_server` | `server_id: String` | `Result<(), String>` | ✅ |
| [x] | `account.setCrossServerResume` | `set_cross_server_resume` | `enabled: bool` | `Result<(), String>` | ✅ |
| [x] | `account.setLines` | `set_lines` | `server_id: String, lines: Vec<linplayer_core::config::ServerLine>` | `Result<(), String>` | ✅ |
| [x] | `account.startupDeepLink` | `startup_deep_link` | `—` | `Option<String>` | ✅ |
| [x] | `account.syncLines` | `sync_lines` | `server_id: String` | `Result<SyncedLines, String>` | ✅ |
| [x] | `account.testConnection` | `test_connection` | `server: String, username: String, password: String` | `Result<account::TestResult, String>` | ✅ |
| [x] | `account.updateAccount` | `update_account` | `server_id: String, name: Option<String>, remark: Option<String>, icon_url: Option<String>, allow_insecure_tls: Option<bool>, password: Option<String>` | `Result<Vec<Info>, String>` | ✅ |

### 播放器 · `player.*` — 55 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `player.addSubtitle` | `add_subtitle` | `url: String, title: Option<String>, secondary: Option<bool>` | `Result<(), String>` | ✅ |
| [x] | `player.chapterInfo` | `chapter_info` | `item_id: String, runtime_secs: f64` | `{chapters, intro, outro, skip_source, skip_auto, thumbs}` | ✅ |
| [x] | `player.getMpvConf` | `get_mpv_conf` | `—` | `MpvConf` | ❌ |
| [x] | `player.getPlaybackPrefs` | `get_playback_prefs` | `—` | `PlaybackPrefs` | ✅ |
| [x] | `player.getScreenshotDir` | `get_screenshot_dir` | `—` | `ScreenshotDir` | ❌ |
| [x] | `player.getSkipRange` | **新增** | `item_id: String` | `SkipRangeOf` | ✅ | <!-- 这部剧手动设过的片头片尾;没设过 range 为 null -->
| [x] | `player.mpvCommand` | `mpv_command` | `args: Vec<String>` | `Result<(), String>` | ✅ |
| [x] | `player.mpvGet` | `mpv_get` | `name: String` | `Result<Option<String>, String>` | ✅ |
| [x] | `player.mpvSet` | `mpv_set` | `name: String, value: String` | `Result<(), String>` | ✅ |
| [x] | `player.opts` | `player_opts` | `—` | `Result<PlayerOpts, String>` | ✅ |
| [x] | `player.play` | `play` | `item_id: String, resume_secs: f64, from_start: Option<bool>, media_source_id: Option<String>, engine: Option<String>` | `Result<PlayResult, String>` | ✅ |
| [x] | `player.playExternal` | `play_external` | `item_id: String, resume_secs: f64, media_source_id: Option<String>, engine: Option<String>` | `Result<String, String>` | ✅ |
| [x] | `player.playLocal` | `play_local` | `id: String, resume_secs: f64` | `Result<f64, String>` | ✅ |
| [x] | `player.playUrl` | **新增** | `url: String, headers: Option<Map<String,String>>, title: Option<String>, start_secs: Option<f64>` | `{url, title}` | ✅ | <!-- 直接播一条地址(直播频道 / 插件找到的流)。不走 Emby 上报与续播记录 -->
| [x] | `player.screenshot` | `screenshot` | `dir: Option<String>` | `Result<String, String>` | ✅ |
| [x] | `player.seek` | `seek` | `pos: f64` | `Result<(), String>` | ✅ |
| [x] | `player.setAspectRatio` | `set_aspect_ratio` | `ratio: String` | `Result<(), String>` | ✅ |
| [x] | `player.setAudioDelay` | `set_audio_delay` | `secs: f64` | `Result<(), String>` | ✅ |
| [x] | `player.setHwdec` | `set_hwdec` | `mode: String` | `Result<(), String>` | ✅ |
| [x] | `player.setMpvConf` | `set_mpv_conf` | `text: String` | `Result<MpvConf, String>` | ❌ |
| [x] | `player.setMute` | `set_mute` | `mute: bool` | `Result<(), String>` | ✅ |
| [x] | `player.setPause` | `set_pause` | `paused: bool` | `Result<(), String>` | ✅ |
| [x] | `player.danmakuSet` | **新增** | `items: Vec<danmaku::Comment>` | `{count: i64}` | ✅ | <!-- 把 danmaku.autoLoad 取到的弹幕灌进核心层排版。空数组=清空,换片必须发一次 -->
| [x] | `player.setDanmakuEnabled` | **新增** | `enabled: bool` | `{enabled: bool}` | ✅ | <!-- 弹幕开关,落 prefs.danmaku_enabled。以前三端都在发一条不存在的命令 -->
| [x] | `player.setDanmakuStyle` | **新增** | `area: f64, scale: f64, opacity: f64, speed: f64, top_lines: i64, bottom_lines: i64, merge: bool, bold: bool, heatmap: bool` | `DanmakuStyle` | ✅ | <!-- 九项显示设置,只传要改的那几个;回的是钳过之后的值,UI 照它刷读数 -->
| [x] | `player.getDanmakuStyle` | **新增** | `—` | `DanmakuStyle` | ✅ | <!-- 面板打开时回显。不回显的话滑块从写死的默认值起手,和画面上的弹幕对不上 -->
| [x] | `player.danmakuLayout` | **新增** | `—` | `DanmakuLayout` | ✅ | <!-- 排好版的弹幕(时刻/模式/轨道/宽/颜色/正文)+ 折算过的字号行高滚动时长。灌完语料、改完设置各取一次,UI 自己按帧插位置 -->
| [x] | `player.danmakuHeatmap` | **新增** | `buckets: Option<i64>, duration: Option<f64>` | `Vec<f64>` | ✅ | <!-- 当前语料的密度(0..1),两端在进度条上画同一份 -->
| [x] | `player.setPlaybackPrefs` | `set_playback_prefs` | `settings: PlaybackPrefs` | `Result<(), String>` | ✅ |
| [x] | `player.setScreenshotDir` | `set_screenshot_dir` | `dir: Option<String>` | `Result<ScreenshotDir, String>` | ❌ |
| [x] | `player.setSecondarySub` | `set_secondary_sub` | `id: String` | `Result<(), String>` | ✅ |
| [x] | `player.setSecondarySubOpts` | `set_secondary_sub_opts` | `delay: Option<f64>, position: Option<f64>, ass_override: Option<String>` | `Result<(), String>` | ✅ |
| [x] | `player.setShaderLevel` | `set_shader_level` | `level: String` | `Result<ShaderApplied, String>` | ✅ |
| [x] | `player.setSkipRange` | **新增** | `item_id: String, intro_start: f64, intro_end: f64, outro_start: f64, outro_end: f64, outro_len: f64` | `SkipRangeOf` | ✅ | <!-- 手动设片头片尾;全 0 = 清掉。outro_len = 每集最后几秒。键由核心层按剧算 -->
| [x] | `player.setSpeed` | `set_speed` | `speed: f64` | `Result<(), String>` | ✅ |
| [x] | `player.setSubDelay` | `set_sub_delay` | `secs: f64` | `Result<(), String>` | ✅ |
| [x] | `player.setSubStyle` | `set_sub_style` | `font: Option<String>, scale: Option<f64>, position: Option<f64>, background: Option<bool>, blend_mode: Option<String>` | `Result<(), String>` | ✅ |
| [x] | `player.getSubStyle` | **新增** | `-` | `SubStyle` | — | <!-- 读回落库的字幕样式，面板打开时用 -->
| [x] | `player.interpLevels` | **新增** | `display_hz: Option<f64>` | `InterpState` | ❌ | <!-- 补帧面板:平台/独显支不支持、组件装没装、档位表(带 will_run + note)。安卓由 UI 报 display_hz;Linux 返回 supported=false -->
| [x] | `player.setInterpLevel` | **新增** | `level: String, display_hz: Option<f64>` | `InterpApplied` | ❌ | <!-- 挂补帧档;挂上之后跑不动由 player.interpReverted 事件通知 -->
| [x] | `player.interpInstall` | **新增** | `pack: Option<String>` | `Result<(), String>` | ❌ | <!-- 下载补帧运行时;pack=trt 装 N 卡加速包并预建引擎。阻塞到装完,进度走 player.interpInstall 事件(stage=download/prepare) -->
| [x] | `player.setTrack` | `set_track` | `kind: String, id: String` | `Result<(), String>` | ✅ |
| [x] | `player.setTrackRegexes` | `set_track_regexes` | `version_regex: String, sub_regex: String, audio_regex: String` | `Result<(), String>` | ✅ |
| [x] | `player.setVolume` | `set_volume` | `volume: f64` | `Result<(), String>` | ✅ |
| [x] | `player.shaderLevels` | `shader_levels` | `—` | `Vec<ShaderLevel>` | ✅ |
| [x] | `player.arnetState` | **新增** | `—` | `ArnetState` | ✅ | <!-- ARNet 超分状态：显卡名称、忙标志、当前激活档位及按平台算力裁剪的档位清单 -->
| [x] | `player.arnetPrepare` | **新增** | `level: String` | `ArnetPrepareResult` | ✅ | <!-- 异步下载、SHA256 校验、守卫改写并预编译指定 ARNet 档位，进度通过 player.arnetProgress 推送 -->
| [x] | `player.arnetRemove` | **新增** | `level: String` | `{ removed: bool, level: String }` | ✅ | <!-- 删除本地 ARNet 着色器与就绪标记；若当前正在使用则自动切回 off -->
| [x] | `player.status` | `status` | `—` | `Result<Status, String>` | ✅ |
| [x] | `player.stopPlayback` | `stop_playback` | `pos: f64` | `Result<(), String>` | ✅ |
| [x] | `player.takePending` | `player_take_pending` | `—` | `Option<serde_json::Value>` | ❌ |
| [x] | `player.thumbnail` | **新增** | `position: f64` | `Result<Thumbnail, String>` | — | <!-- 进度条某一点的缩略图。从**本地已缓存的字节**解,走只读缓存端点 + 第二个 mpv 实例 -->
| [x] | `player.tracks` | `tracks` | `—` | `Result<Vec<Track>, String>` | ✅ |
| [x] | `player.translateSubtitle` | **新增** | `track_id: Option<i64>, style_preset: Option<i64>, layout_order: Option<String>, bilingual_mode: Option<String>, force_style: Option<bool>, target_lang: Option<String>, media_title: Option<String>` | `TranslateStatus` | — | <!-- 启动 AI 字幕翻译（支持外挂/Emby内封/本地FFmpeg/本地缓存片段） -->
| [x] | `player.cancelTranslate` | **新增** | `—` | `TranslateStatus` | — | <!-- 取消进行中的 AI 字幕翻译 -->
| [x] | `player.translateStatus` | **新增** | `—` | `TranslateStatus` | — | <!-- 读取当前 AI 字幕翻译进度快照 -->
| [x] | `player.restyleTranslatedSub` | **新增** | `style_preset: Option<i64>, layout_order: Option<String>, bilingual_mode: Option<String>, force_style: Option<bool>` | `TranslateStatus` | — | <!-- 零重译热切换 AI 字幕的 5 套样式与 2 种排布 -->
| [x] | `player.exportTranslatedSub` | **新增** | `path: Option<String>, format: Option<String>` | `{ path, filename, format, size }` | — | <!-- 按 Emby 规范命名导出 AI 翻译后的 .ass/.srt 字幕 -->
| [x] | `player.openTranslatedSubFolder` | **新增** | `path: Option<String>` | `{ opened: String }` | — | <!-- 在系统文件管理器中定位 AI 翻译字幕所在文件夹 -->
| [x] | `player.asrTranslate` | **新增** | `model?: String, backend?: String, language?: String, auto_translate?: bool, style_preset?: i64, layout_order?: String, bilingual_mode?: String, media_title?: String` | `ASRStatus` | — | <!-- 无文本字幕时启动本地开源 AI 听译（禁用 VAD，固定 30s 缓存窗口） -->
| [x] | `player.cancelAsrTranslate` | **新增** | `—` | `ASRStatus` | — | <!-- 取消进行中的本地 AI 听译 -->
| [x] | `player.asrTranslateStatus` | **新增** | `—` | `ASRStatus` | — | <!-- 查询当前本地 AI 听译进度快照 -->
| [x] | `player.validateTrackRegex` | `validate_track_regex` | `pattern: String` | `Result<(), String>` | ✅ |
| [x] | `player.windowClose` | `player_window_close` | `—` | `Result<(), String>` | ❌ |
| [x] | `player.windowOpen` | `player_window_open` | `payload: serde_json::Value` | `Result<(), String>` | ❌ |
| [x] | `player.reportExternalState` | **新增** | `event: String, item_id?: String, pos_secs?: f64, duration_secs?: f64, paused?: bool, reason?: String` | `()` | ✅ |

### 媒体源与数据源 · `source.*` — 30 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `source.currentSource` | `current_source` | `—` | `CurrentSource` | ✅ |
| [x] | `source.listDir` | `source_list_dir` | `dir_id: Option<String>` | `Entry` | ✅ |
| [x] | `source.login` | `source_login` | `kind: SourceKind, base_url: String, username: String, password: String, cookie: Option<String>, // 令牌系源用它带 refresh_token(也可走 cookie)与可选的 oplist 地址/driver 覆盖。 // additive:老调用不传即空, 行为不变。 extra: Option<HashMap<String, String>>` | `Result<(), String>` | ✅ |
| [x] | `source.formSchema` | **新增** | `—` | `Vec<sourcecmd::SourceForm>` | ✅ | <!-- 源类型与登录表单的唯一声明。三端各写渲染器,不许再各自硬编源类型表 -->
| [x] | `source.play` | `source_play` | `entry_id: String, entry_name: String, resume_secs: f64, raw: Option<serde_json::Value>` | `Result<f64, String>` | ✅ |
| [x] | `source.search` | `source_search` | `query: String` | `Entry` | ✅ |
| [x] | `source.watchdog` | `source_watchdog` | `pos: f64` | `Result<bool, String>` | ✅ |
| [x] | `source.caps` | **新增** | `server_id` | `{home,category,search,person}` | ✅ |
| [x] | `source.home` | **新增** | `server_id` | `{categories, recommended}` | ✅ |
| [x] | `source.category` | **新增** | `server_id, category_id, filters?, cursor?` | `Page<MediaItem>` | ✅ |
| [x] | `source.searchItems` | **新增** | `server_id, keyword, cursor?` | `Page<MediaItem>` | ✅ |
| [x] | `source.person` | **新增** | `server_id, name, id?, cursor?` | `Page<MediaItem>` | ✅ |
| [x] | `source.detail` | **新增** | `server_id, item_id` | `MediaDetail` | ✅ |
| [x] | `source.playItem` | **新增** | `server_id, item, line_id, episode_id, resume_secs?` | `{resume_secs, url, parser}` | ✅ |
| [x] | `source.continueWatching` | **新增** | `server_id` | `[]ContinueEntry` | ✅ |
| [x] | `source.createSources` | **新增** | `plugin_id, type_id, form, repos?` | `{sources, repos}` | ✅ |
| [x] | `source.addSources` | **新增** | `plugin_id, type_id, sources` | `{added}` | ✅ |
| [x] | `source.setAggregate` | **新增** | `server_id, allow` | `{aggregate}` | ✅ |
| [x] | `source.setHost` | **新增** | `server_id, host` | `{host}` | ✅ |
| [x] | `source.removeGroup` | **新增** | `group` | `{removed}` | ✅ |
| [x] | `source.serverMenus` | **新增** | `plugin_id` | `[]GroupMenu` | ✅ |
| [x] | `source.runCommand` | **新增** | `plugin_id, command, args?` | `Json` | ✅ |
| [x] | `source.aggregateSearch` | **新增** | `query` | `[]SearchRow(逐行 partial)` | ✅ |
| [x] | `source.switchCandidates` | **新增** | `server_id, title, year?, episode_index?, line_id?, item?, layer_order?` | `[]Candidate(逐源 partial)` | ✅ |
| [x] | `source.checkAll` | **新增** | `group?` | `[]CheckResult(逐源 partial)` | ✅ |
| [x] | `source.setFavorite` | **新增** | `server_id, item, favorite` | `{favorite}` | ✅ |
| [x] | `source.isFavorite` | **新增** | `server_id, item_id` | `bool` | ✅ |
| [x] | `source.favorites` | **新增** | `server_id?` | `[]FavGroup` | ✅ |
| [x] | `source.history` | **新增** | `—` | `[]HistoryEntry` | ✅ |
| [x] | `source.linkSwitch` | **新增** | `from_server, from_item, to_server, to_item` | `—` | ✅ |

### 弹幕 · `danmaku.*` — 17 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `danmaku.autoLoad` | `danmaku_auto_load` | `input: danmaku::MatchInput, options: danmaku::FilterOptions, ch_convert: Option<i32>, anchor_key: Option<String>` | `Comment` | ✅ |
| [x] | `danmaku.cacheClear` | `danmaku_cache_clear` | `—` | `usize` | ✅ |
| [x] | `danmaku.cacheSize` | `danmaku_cache_size` | `—` | `u64` | ✅ |
| [x] | `danmaku.episodes` | `danmaku_episodes` | `source_id: String, anime_id: String, anime_title: String` | `Episode` | ✅ |
| [x] | `danmaku.filter` | `danmaku_filter` | `comments: Vec<DanmakuComment>, options: danmaku::FilterOptions` | `Comment` | ✅ |
| [x] | `danmaku.getDanmakuConfig` | `get_danmaku_config` | `—` | `Vec<SourceConfig>` | ✅ |
| [x] | `danmaku.getOfficialDanmaku` | `get_official_danmaku` | `—` | `OfficialDanmaku` | ✅ |
| [x] | `danmaku.importBlocklist` | `danmaku_import_blocklist` | `xml: String` | `BlocklistImported` | ✅ |
| [x] | `danmaku.load` | `danmaku_load` | `episode_id: String, source_id: Option<String>, ch_convert: Option<i32>` | `Comment` | ✅ |
| [x] | `danmaku.loadLocal` | `danmaku_load_local` | `path: String` | `Comment` | ✅ |
| [x] | `danmaku.match` | `danmaku_match` | `input: danmaku::MatchInput` | `Result<Vec<danmaku::DanmakuMatchCandidate>, String>` | ✅ |
| [x] | `danmaku.lastMatch` | **新增** | — | `Option<danmaku::MatchCandidate>` | ✅ | <!-- 上一次 autoLoad 挂上的源和集;没挂上为 null -->
| [x] | `danmaku.minAutoScore` | `danmaku_min_auto_score` | `—` | `f64` | ✅ |
| [x] | `danmaku.search` | `danmaku_search` | `keyword: String` | `SourceGroup` | ✅ |
| [x] | `danmaku.setDanmakuConfig` | `set_danmaku_config` | `sources: Vec<DanmakuServer>` | `Result<(), String>` | ✅ |
| [x] | `danmaku.getBlockwords` | **新增** | `—` | `Blocklist` | ✅ | <!-- 落库的屏蔽词与屏蔽用户。autoLoad/filter 无条件并进来,不靠调用方传 -->
| [x] | `danmaku.setBlockwords` | **新增** | `words: Vec<String>, users: Vec<String>` | `Blocklist` | ✅ | <!-- 只传要改的那一半,另一半原样留着 -->

### 下载 · `download.*` — 9 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `download.andApplyUpdate` | `download_and_apply_update` | `—` | `Result<(), String>` | ❌ |
| [x] | `download.clearCompleted` | `download_clear_completed` | `—` | `usize` | ✅ |
| [x] | `download.enqueue` | `download_enqueue` | `item_id: String, type_: String, title: String, container: String, poster_url: Option<String>, series_name: Option<String>, season_number: Option<i64>, episode_number: Option<i64>` | `Result<String, String>` | ✅ |
| [x] | `download.enqueueSeason` | **新增** | `parent_id: String, season: Option<i64>, poster_url: Option<String>` | `SeasonQueued` | ✅ | <!-- 下载整季(草稿 03 页第 13 条)。展开放核心层:三端各写一遍循环的话「已在队里的要不要跳过」迟早会分叉 -->
| [x] | `download.list` | `download_list` | `—` | `Item` | ✅ |
| [x] | `download.pause` | `download_pause` | `id: String` | `()` | ✅ |
| [x] | `download.remove` | `download_remove` | `id: String` | `()` | ✅ |
| [x] | `download.resume` | `download_resume` | `id: String` | `()` | ✅ |
| [x] | `download.setThreads` | `download_set_threads` | `threads: usize` | `ThreadsReply` | ✅ |

### 设置与偏好 · `prefs.*` — 30 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `prefs.applyPrefs` | `apply_prefs` | `—` | `Result<(Option<String>, Option<String>), String>` | ✅ |
| [x] | `prefs.cfProxyDisable` | `cf_proxy_disable` | `line_url: String` | `Result<(), String>` | ✅ |
| [x] | `prefs.cfProxyEnable` | `cf_proxy_enable` | `line_url: String, ip: String` | `Result<String, String>` | ✅ |
| [x] | `prefs.cfProxyStatus` | `cf_proxy_status` | `—` | `Result<Vec<CfProxyStatus>, String>` | ✅ |
| [x] | `prefs.cfSpeedTest` | `cf_speed_test` | `validate_host: Option<String>, test_url: Option<String>` | `Result<Vec<linplayer_core::net::cf::CfTestResult>, String>` | ✅ |
| [x] | `prefs.configExportQr` | `config_export_qr` | `—` | `String` | ✅ |
| [x] | `prefs.configImportQr` | `config_import_qr` | `payload: String` | `Result<usize, String>` | ✅ |
| [x] | `prefs.backupExport` | **新增** | `accounts: Option<bool>, settings: Option<bool>, path: Option<String>` | `BackupExported` | — | <!-- 备份与还原：导出 -->
| [x] | `prefs.backupImport` | **新增** | `content: Option<String>, path: Option<String>, accounts: Option<bool>, settings: Option<bool>` | `BackupImported` | — | <!-- 备份与还原：导入（合并不覆盖） -->
| [x] | `prefs.backupPreview` | **新增** | `content: Option<String>, path: Option<String>` | `BackupPreview` | — | <!-- 导入前看清楚要还原什么 -->
| [x] | `prefs.getHomeSettings` | **新增** | `-` | `HomeSettings` | — | <!-- 首页栏目设置(合集栏按服开关等) -->
| [x] | `prefs.getPrefetchSettings` | `get_prefetch_settings` | `—` | `PrefetchSettings` | ✅ |
| [x] | `prefs.getPrefs` | `get_prefs` | `—` | `Prefs` | ✅ |
| [x] | `prefs.getPreloadSettings` | `get_preload_settings` | `—` | `PreloadSettings` | ❌ |
| [x] | `prefs.getProxy` | `get_proxy` | `—` | `linplayer_core::ProxyConfig` | ✅ |
| [x] | `prefs.getUpdateSettings` | `get_update_settings` | `—` | `UpdateSettings` | ✅ |
| [x] | `prefs.getWritebackSettings` | `get_writeback_settings` | `—` | `WritebackSettings` | ✅ |
| [x] | `prefs.iconLibrary` | `icon_library` | `—` | `IconLibraryReply` | ✅ |
| [x] | `prefs.setIconSources` | `—` | `—` | `()` | ✅ |
| [x] | `prefs.preloadCancel` | `preload_cancel` | `—` | `()` | ❌ |
| [x] | `prefs.preloadItem` | `preload_item` | `item_id: String, media_source_id: Option<String>` | `Result<(), String>` | ❌ |
| [x] | `prefs.setDetailBlur` | `set_detail_blur` | `value: u8` | `Result<(), String>` | ✅ |
| [x] | `prefs.setHomeSettings` | **新增** | `settings: HomeSettings` | `Result<(), String>` | — | <!-- 写回首页栏目设置 -->
| [x] | `prefs.setPrefetchSettings` | `set_prefetch_settings` | `settings: PrefetchSettings` | `Result<(), String>` | ✅ |
| [x] | `prefs.setPrefs` | `set_prefs` | `audio_lang: Option<String>, sub_lang: Option<String>, sub_enabled: bool, search_history: Option<Vec<String>>, library_view: Option<String>` | `Prefs` | ✅ |
| [x] | `prefs.pushSearch` | **新增** | `query: String` | `SearchHistory` | ✅ | <!-- 记一次搜索。去重/置顶/封顶都在核心层 —— 三端各写一遍的话「同一个词搜两次会不会出两条」迟早分叉 -->
| [x] | `prefs.setPreloadSettings` | `set_preload_settings` | `settings: PreloadSettings` | `Result<(), String>` | ❌ |
| [x] | `prefs.setProxy` | `set_proxy` | `config: linplayer_core::ProxyConfig` | `Result<(), String>` | ✅ |
| [x] | `prefs.setUpdateSettings` | `set_update_settings` | `channel: String, auto_check: bool, proxy: String` | `Result<(), String>` | ✅ |
| [x] | `prefs.setWritebackSettings` | `set_writeback_settings` | `settings: WritebackSettings` | `Result<(), String>` | ✅ |
| [x] | `prefs.getAiTranslate` | **新增** | `—` | `AiTranslateSettings` | — | <!-- 读取 AI 字幕翻译设置与内置服务商/样式预设 -->
| [x] | `prefs.setAiTranslate` | **新增** | `provider?, base_url?, api_key?, model?, target_lang?, style_preset?, layout_order?, force_style?, bilingual_mode?, concurrency?, glossary?` | `AiTranslateSettings` | — | <!-- 保存 AI 字幕翻译设置 -->
| [x] | `prefs.testAiTranslate` | **新增** | `provider?, base_url?, api_key?, model?` | `TestResult` | — | <!-- 测试 AI 字幕翻译接口连通性 -->
| [x] | `prefs.getAsr` | **新增** | `—` | `AsrSettings` | — | <!-- 读取本地 AI 听译设置与 3 款主力模型/CPU/GPU 引擎状态 -->
| [x] | `prefs.setAsr` | **新增** | `enabled?, default_model?, backend?, language?, auto_translate?, mirror_base?` | `AsrSettings` | — | <!-- 保存本地 AI 听译设置 -->
| [x] | `prefs.probeAsrHardware` | **新增** | `—` | `{ hardware, engine }` | — | <!-- 探测本机 Vulkan/CUDA 能力与推荐引擎下载方案 -->
| [x] | `prefs.downloadAsrEngine` | **新增** | `mode: String` | `AsrSettings` | — | <!-- 按 cpu/gpu/both 下载本地听译推理引擎 -->
| [x] | `prefs.downloadAsrModel` | **新增** | `model: String, mirror_base?: String` | `AsrSettings` | — | <!-- 下载 3 款主力 ASR 模型之一 -->
| [x] | `prefs.deleteAsrModel` | **新增** | `model: String` | `AsrSettings` | — | <!-- 删除已下载的 ASR 模型权重 -->
| [x] | `prefs.purgeLegacyWhisperModels` | **新增** | `—` | `{ removed, freed_bytes, settings }` | — | <!-- 一键清理旧版 tiny/base/medium/large-v3 权重 -->

### 系统 · `system.*` — 20 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `system.cacheSize` | `cache_size` | `—` | `Result<CacheSize, String>` | ✅ |
| [x] | `system.cancelUpdate` | **新增** | `-` | `Result<system::UpdateProgress, String>` | ✅ | <!-- 掐掉在跑的更新下载 -->
| [x] | `system.capabilities` | **新增** | `-` | `{ commands: string[], ... }` | — | <!-- 本平台支持哪些命令。UI 启动时拿它隐藏入口(SPEC 5.6) -->
| [x] | `system.checkUpdate` | `check_update` | `—` | `CheckResult` | ✅ |
| [x] | `system.clearCache` | `clear_cache` | `—` | `Result<CacheSize, String>` | ✅ |
| [x] | `system.dataPaths` | `data_paths` | `—` | `DataPaths` | ✅ |
| [x] | `system.downloadUpdate` | **新增** | `-` | `Result<system::UpdateProgress, String>` | ✅ | <!-- 开下载,立刻返回;进度轮询 system.updateProgress -->
| [x] | `system.exportDiagnostics` | **新增** | `-` | `{ ... }` | — | <!-- 诊断导出(SPEC 5.6)。**不许带凭据** -->
| [x] | `system.installUpdate` | **新增** | `-` | `Result<system::InstallResult, String>` | ✅ | <!-- 装上。桌面端返回 restart 后宿主自己退出;安卓端返回 apk 路径交系统装包器 -->
| [x] | `system.sendReport` | **新增** | `kind: "crash"|"feedback", text, crash?, log?, dry?` | `Result<Option<String>, String>` | ❌ | <!-- 崩溃报告 / 问题反馈:脱敏后经自建代理转 Telegram(代理 /api/report);dry=true 只返回脱敏后的文本不发 -->
| [x] | `system.openDataDir` | `open_data_dir` | `sub: Option<String>` | `Result<(), String>` | ❌ |
| [x] | `system.shortcutStatus` | **新增** | `—` | `ShortcutStatus` | ❌ | <!-- 桌面快捷方式体检：指向哪、还指不指得到。非 Windows 回 supported=false -->
| [x] | `system.makeShortcut` | **新增** | `—` | `ShortcutStatus` | ❌ | <!-- 建/修桌面快捷方式。绿色包挪一次文件夹，手搓的 .lnk 就指坏了（用户 2026-09-12）-->
| [x] | `system.pickDirectory` | `pick_directory` | `start: Option<String>` | `Result<Option<String>, String>` | ❌ |
| [x] | `system.pickFile` | `pick_file` | `start: Option<String>, filter_name: Option<String>, extensions: Option<Vec<String>>` | `Result<Option<String>, String>` | ❌ |
| [x] | `system.pickLocalFolder` | `pick_local_folder` | `—` | `Result<Option<String>, String>` | ❌ |
| [x] | `system.ping` | **新增** | `-` | `{ pong: true, ... }` | — | <!-- 核心层活着吗。契约测试的第一条 -->
| [x] | `system.updateProgress` | **新增** | `-` | `Result<system::UpdateProgress, String>` | ✅ | <!-- 轮询下载进度 -->
| [x] | `system.afdianSponsorUrl` | `afdian_sponsor_url` | `—` | `String` | ✅ |
| [x] | `system.afdianVerify` | `afdian_verify` | `order_no: String` | `Result<linplayer_core::sync::AfdianVerifyResult, String>` | ✅ |

### 手机扫码遥控(电视端) · `companion.*` — 4 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `companion.start` | **新增** | `—` | `{enabled, running, url, port, error, ip_error, connected}` | — | <!-- 开关为开且没在跑就起局域网监听;幂等。电视端开机调一次,手机形态不调(UI_TV §9.3) -->
| [x] | `companion.status` | **新增** | `—` | `{enabled, running, url, port, error, ip_error, connected}` | — | <!-- url 拿不到 IP 时为空串;error 是起服失败原话;connected = 15 秒内收到过手机页请求 -->
| [x] | `companion.setEnabled` | **新增** | `enabled: bool` | `{enabled, running, url, port, error, ip_error, connected}` | — | <!-- 持久化 companion_enabled;关=停监听,开=换新 token 起 -->
| [x] | `companion.setNowPlaying` | **新增** | `title: String` | `{title}` | — | <!-- 播放页起播/离页时报片名,空串=清空。事件:companion.key{key} / companion.open{item_id,type,server_id} / companion.status / account.status{} -->

### 同步账号与追剧日历 · `sync.*` — 14 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `sync.traktAccount` | `trakt_account` | `—` | `Option<linplayer_core::sync::SyncAccount>` | ✅ |
| [x] | `sync.traktDeviceCode` | `trakt_device_code` | `—` | `Result<trakt::TraktDeviceCode, String>` | ✅ |
| [x] | `sync.traktPoll` | `trakt_poll` | `device_code: String` | `Result<trakt::TraktPollResult, String>` | ✅ |
| [x] | `sync.traktLogout` | `trakt_logout` | `—` | `()` | ✅ |
| [x] | `sync.traktCalendar` | `trakt_calendar` | `only_mine: Option<bool>` | `Result<Vec<linplayer_core::sync::calendar::CalendarEntry>, String>` | ✅ |
| [x] | `sync.ducklogAccount` | **新增** | `—` | `Option<PublicAccount>` | ✅ |
| [x] | `sync.ducklogDeviceCode` | **新增** | `—` | `Result<TraktDeviceCode, String>` | ✅ |
| [x] | `sync.ducklogPoll` | **新增** | `device_code: String` | `Result<TraktPollResult, String>` | ✅ |
| [x] | `sync.ducklogLogout` | **新增** | `—` | `()` | ✅ |
| [x] | `sync.ducklogCalendar` | **新增** | `—` | `Result<Vec<CalendarEntry>, String>` | ✅ |
| [x] | `sync.migrateTraktToDucklog` | **新增** | `include_history?: bool, include_watchlist?: bool, include_favorites?: bool` | `MigrateTraktToDucklogResult` | ✅ |
| [x] | `sync.bangumiAccount` | `bangumi_account` | `—` | `Option<linplayer_core::sync::SyncAccount>` | ✅ |
| [x] | `sync.bangumiAuthorizeUrl` | `bangumi_authorize_url` | `redirect_uri: Option<String>` | `String` | ✅ |
| [x] | `sync.bangumiExchange` | `bangumi_exchange` | `code: String, redirect_uri: Option<String>` | `Result<linplayer_core::sync::SyncAccount, String>` | ✅ |
| [x] | `sync.bangumiLoginToken` | `bangumi_login_token` | `token: String` | `Result<linplayer_core::sync::SyncAccount, String>` | ✅ |
| [x] | `sync.bangumiLogout` | `bangumi_logout` | `—` | `()` | ✅ |
| [x] | `sync.bangumiSummary` | `bangumi_summary` | `subject_id: i64` | `Result<Option<String>, String>` | ✅ |
| [x] | `sync.bangumiCalendar` | `bangumi_calendar` | `only_mine: Option<bool>` | `Result<Vec<linplayer_core::sync::calendar::CalendarEntry>, String>` | ✅ |
| [x] | `sync.calendarLibrary` | **新增** | `entries: [{key, title, tmdb_id?, season?, episode?}]` | `{key: LibraryHit}` | ✅ | <!-- 追剧日历「已入库 / 可播」(D366) -->
| [x] | `sync.calendarDue` | **新增** | `—` | `Vec<CalendarEntry>` | ✅ | <!-- 开播提醒:新开播且没提醒过的(D366) -->
| [x] | `sync.webdavGetConfig` | **新增** | `—` | `WebDAVConfigView` | ✅ | <!-- 获取 WebDAV 云同步配置视图 -->
| [x] | `sync.webdavSetConfig` | **新增** | `enabled?, endpoint?, username?, password?, passphrase?, wifi_only?, scopes?` | `{config, enabled, endpoint, ..., remote_summary?}` | ✅ | <!-- 保存 WebDAV 云同步配置 -->
| [x] | `sync.webdavTest` | **新增** | `endpoint, username, password?, passphrase?` | `WebDAVTestResult` | ✅ | <!-- 测试 WebDAV 连通性与加密口令 -->
| [x] | `sync.webdavResolveInitial` | **新增** | `mode: String` | `WebDAVStatus` | ✅ | <!-- 解决首次同步远端已有数据冲突(merge/local/remote) -->
| [x] | `sync.webdavSyncNow` | **新增** | `force_full?: bool` | `WebDAVStatus` | ✅ | <!-- 立即执行一次 WebDAV 同步 -->
| [x] | `sync.webdavStatus` | **新增** | `—` | `WebDAVStatus` | ✅ | <!-- 查询 WebDAV 云同步当前状态 -->
| [x] | `sync.webdavChangePassphrase` | **新增** | `old_passphrase: String, new_passphrase: String` | `{ok: bool}` | ✅ | <!-- 更换 WebDAV 端到端加密口令 -->
| [x] | `sync.webdavDisable` | **新增** | `wipe_local_state?: bool` | `WebDAVStatus` | ✅ | <!-- 关闭 WebDAV 云同步 -->
| [x] | `sync.webdavDisconnect` | **新增** | `wipe_local_state?: bool` | `WebDAVStatus` | ✅ | <!-- 断开 WebDAV 云同步（默认清除本地同步状态） -->
| [x] | `sync.webdavResetBackoff` | **新增** | `—` | `WebDAVStatus` | ✅ | <!-- 重置 WebDAV 失败退避计数 -->

### 插件 · `plugin.*` — 32 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `plugin.list` | **新增** | `with_updates?` | `{plugins, pending_restart, safe_mode, safe_banner, safe_suspect, disabled_all}` | ✅ |
| [x] | `plugin.pendingRestart` | **新增** | `—` | `bool` | ✅ |
| [x] | `plugin.inspect` | **新增** | `path` | `Inspection` | ✅ |
| [x] | `plugin.installFile` | **新增** | `path` | `{id,name,version}` | ✅ |
| [x] | `plugin.installFromRepo` | **新增** | `repo, id, version?` | `{id,name,version}` | ✅ |
| [x] | `plugin.uninstall` | **新增** | `id, delete_data` | `—` | ✅ |
| [x] | `plugin.cancelUninstall` | **新增** | `id` | `—` | ✅ |
| [x] | `plugin.setEnabled` | **新增** | `id, enabled` | `—` | ✅ |
| [x] | `plugin.disableAll` | **新增** | `—` | `—` | ✅ |
| [x] | `plugin.restoreAll` | **新增** | `—` | `—` | ✅ |
| [x] | `plugin.rollback` | **新增** | `id` | `—` | ✅ |
| [x] | `plugin.setLocked` | **新增** | `id, locked` | `—` | ✅ |
| [x] | `plugin.skipVersion` | **新增** | `id, version` | `—` | ✅ |
| [x] | `plugin.detail` | **新增** | `id` | `{info, manifest, settings, values, usage, contributes}` | ✅ |
| [x] | `plugin.setSetting` | **新增** | `id, key, value` | `—` | ✅ |
| [x] | `plugin.clearData` | **新增** | `id, cache_only` | `—` | ✅ |
| [x] | `plugin.errorDetail` | **新增** | `id` | `{logs, requests, version, issues}` | ✅ |
| [x] | `plugin.market` | **新增** | `refresh?` | `Market` | ✅ |
| [x] | `plugin.repos` | **新增** | `—` | `{repos, github_prefix, auto_update}` | ✅ |
| [x] | `plugin.addRepo` | **新增** | `url` | `RepoInfo` | ✅ |
| [x] | `plugin.removeRepo` | **新增** | `url` | `—` | ✅ |
| [x] | `plugin.setGithubPrefix` | **新增** | `prefix` | `—` | ✅ |
| [x] | `plugin.setAutoUpdate` | **新增** | `on` | `—` | ✅ |
| [x] | `plugin.updates` | **新增** | `refresh?` | `{id: version}` | ✅ |
| [x] | `plugin.updateAll` | **新增** | `ids?` | `{ok, failed}` | ✅ |
| [x] | `plugin.takeovers` | **新增** | `—` | `[]Slot` | ✅ |
| [x] | `plugin.setTakeover` | **新增** | `slot, plugin_id` | `—` | ✅ |
| [x] | `plugin.devLoad` | **新增** | `dir` | `{id,name,version}` | ✅ |
| [x] | `plugin.devUnload` | **新增** | `id` | `—` | ✅ |
| [x] | `plugin.devList` | **新增** | `—` | `{id: dir}` | ✅ |
| [x] | `plugin.setCapabilities` | **新增** | `webview, spider_jar, spider_py` | `—` | ✅ |
| [x] | `plugin.appEvent` | **新增** | `name, data?` | `—` | — | <!-- 壳报的应用事件(导航 / 服务器切换 / 前后台,SPEC 9.1 的事件表);播放类由核心层自己推导 -->
| [x] | `plugin.anchors` | **新增** | `anchor?` | `[{plugin_id,name,anchor,mode,block}]` | — | <!-- 官方页锚点上有哪些插件块(SPEC 6.1 6.2 D155 D159);只列启用中的 -->
| [x] | `plugin.settingsSections` | **新增** | `anchor?` | `[{plugin_id,name,anchor,title,settings,block}]` | — | <!-- 官方设置页里的插件分节(D286 D289) -->
| [x] | `sync.traktRequest` | **新增** | `method, path, body?` | `Json` | — | <!-- Trakt 代发(SPEC 17.3 18.2 D365):宿主带 token 发,插件拿不到 token -->
| [x] | `sync.bangumiRequest` | **新增** | `method, path, body?` | `Json` | — | <!-- 同上,Bangumi -->
| [x] | `sync.ducklogRequest` | **新增** | `method, path, body?` | `Json` | — | <!-- 同上,Ducklog -->
| [x] | `player.getSubtitleText` | **新增** | `track_id?` | `{format,text}` | — | <!-- 字幕轨全文(SPEC 9.7 D487):宿主带 token 拉,插件拿不到地址 -->
| [x] | `plugin.setEnv` | **新增** | `theme_mode, theme_tokens, reduced_motion` | `—` | ✅ |
| [x] | `plugin.shellResult` | **新增** | `id, ok, data?, error?` | `—` | ✅ |
| [x] | `plugin.themes` | **新增** | `platform: Option<String>` | `Vec<ThemeInfo>` | ✅ | <!-- 这一端能选的主题。一包一端(D72),platform 不匹配的不列 -->
| [x] | `plugin.activeTheme` | **新增** | `platform: Option<String>` | `Option<ThemeInfo>` | ✅ | <!-- 当前该用哪个;上次加载崩过的不再自动用(D372) -->
| [x] | `plugin.setActiveTheme` | **新增** | `id: String` | `—` | ✅ | <!-- 空串 = 官方主题。重启生效(D69) -->
| [x] | `plugin.themeFailed` | **新增** | `id: String, detail: Option<String>` | `—` | ✅ | <!-- 壳加载主题失败时报一次:下次启动直接用官方 -->
| [x] | `plugin.wallpapers` | **新增** | `—` | `Vec<WallpaperInfo>` | ✅ | <!-- 能选的壁纸接管位(D441) -->
| [x] | `plugin.activeWallpaper` | **新增** | `—` | `{id}` | ✅ |
| [x] | `plugin.initialWallpaper` | **新增** | `—` | `Option<WallpaperContent>` | ✅ | <!-- 问当前壁纸插件要初始内容。只实现 definePlugin({wallpaper}) 从不调 set 的插件靠它才画得出来 -->
| [x] | `plugin.setActiveWallpaper` | **新增** | `id: String` | `—` | ✅ | <!-- 切换即时生效,不重启(D441) -->
| [x] | `plugin.playerSurfaces` | **新增** | `kind: Option<String>` | `Vec<PlayerSurface>` | ✅ | <!-- 播放页上要挂的插件覆盖层与侧栏页。没有这张表的话壳根本不知道该挂谁 -->
| [x] | `plugin.sidebar` | **新增** | `—` | `Vec<SidebarEntry>` | ✅ | <!-- 侧栏入口(D158 D305);id 是「插件id:入口id」 -->
| [x] | `plugin.homeSections` | **新增** | `—` | `Vec<HomeSection>` | ✅ | <!-- 首页栏目(D156 D303);kind=items 由宿主画海报行,custom 挂插件的 block -->
| [x] | `plugin.homeItems` | **新增** | `plugin_id: String, id: String` | `Vec<MediaItem>` | ✅ | <!-- kind=items 那一栏的数据。壳不直接调插件:预算与连错计数都在 Host.Call 里 -->
| [x] | `plugin.pageTakeovers` | **新增** | `—` | `Vec<PageTakeover>` | ✅ | <!-- 用户选中的整页接管(D15 D29 D586)。壳画官方页之前问一次;以前只能选不能生效 -->
| [x] | `plugin.searchActions` | **新增** | `q: String` | `Vec<SearchAction>` | ✅ | <!-- 搜索页快捷动作(D242)。并发问,2 秒不回当这个插件没给 -->
| [x] | `plugin.backRequest` | **新增** | `plugin: Option<String>` | `{handled: bool}` | ✅ | <!-- 壳按下返回键时问一次:有插件用 nav.onBack 接走就回 true(D85) -->
| [x] | `plugin.playerKey` | **新增** | `key: String, repeat: Option<bool>, plugin: Option<String>` | `{consumed: bool}` | ✅ | <!-- 播放器按键问一次:插件的 player.onKey 接走就回 true(D563)。TV 直播换台/数字键靠它 -->
| [x] | `plugin.setCookies` | **新增** | `plugin_id, jar, url, cookies` | `—` | ✅ |
| [x] | `plugin.ui.mount` | **新增** | `plugin, target, kind, props?` | `{surface,frame,ops}` | ✅ |
| [x] | `plugin.ui.unmount` | **新增** | `surface` | `—` | ✅ |
| [x] | `plugin.ui.event` | **新增** | `surface, fn, args?` | `—` | ✅ |
| [x] | `plugin.ui.viewport` | **新增** | `surface, width, height, breakpoint, formFactor, insets` | `—` | ✅ |

### UHD 原生流媒体 · `uhd.*` — 36 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `uhd.login` | **新增** | `server, username, password, name?` | `{server, api_base, user_id, user_name, expires_at, line_count, source_kind}` | — |
| [x] | `uhd.loginCode` | **新增** | `server, code, name?` | `{server, api_base, user_id, user_name, expires_at, line_count, source_kind}` | — |
| [x] | `uhd.buildAuthorizeUrl` | **新增** | `server, callback?, client?` | `{url, state}` | — |
| [x] | `uhd.logout` | **新增** | `server_id?` | `{ok}` | — |
| [x] | `uhd.traffic` | **新增** | `server_id?` | `TrafficDTO` | — |
| [x] | `uhd.subscription` | **新增** | `server_id?` | `Subscription` | — |
| [x] | `uhd.getLibraryPrefs` | **新增** | `server_id?` | `LibraryOverview` | — |
| [x] | `uhd.setLibraryPrefs` | **新增** | `server_id?, mode, collection_ids?` | `LibraryPreferences` | — |
| [x] | `uhd.hot` | **新增** | `server_id?, mode?, type?, limit?` | `[]emby.Item` | — |
| [x] | `uhd.calendarDays` | **新增** | `server_id?, mode?` | `[]CalendarDay` | — |
| [x] | `uhd.calendarItems` | **新增** | `server_id?, mode?, weekday` | `[]CalendarMediaItem` | — |
| [x] | `uhd.speedTestNetworkInfo` | **新增** | `server_id?, domain_id?` | `SpeedTestNetworkInfo` | — |
| [x] | `uhd.speedTestRun` | **新增** | `server_id?, domain_id?, domain_name?, size_mib?` | `SpeedTestResult` | — |
| [x] | `uhd.watchPartyCreate` | **新增** | `server_id?, asset_id?, item_id?, max_members?` | `WatchPartyCreated` | — |
| [x] | `uhd.watchPartyJoin` | **新增** | `server_id?, invite` | `WatchPartyJoined` | — |
| [x] | `uhd.watchPartyStatus` | **新增** | `—` | `WatchPartySnapshot?` | — |
| [x] | `uhd.watchPartyControl` | **新增** | `type, ...` | `{ok}` | — |
| [x] | `uhd.watchPartyLeave` | **新增** | `server_id?, room_id?` | `{ok}` | — |
| [x] | `uhd.watchPartyKick` | **新增** | `server_id?, room_id?, user_id` | `{ok}` | — |
| [x] | `uhd.watchPartySetLocked` | **新增** | `server_id?, room_id?, locked` | `{locked}` | — |
| [x] | `uhd.watchPartyTransferHost` | **新增** | `server_id?, room_id?, user_id` | `{ok}` | — |
| [x] | `uhd.watchPartyClose` | **新增** | `server_id?, room_id?` | `{ok}` | — |
| [x] | `uhd.teamSetApiKey` | **新增** | `server_id?, api_key` | `{has_key}` | — |
| [x] | `uhd.teamHasApiKey` | **新增** | `server_id?` | `{has_key}` | — |
| [x] | `uhd.teamOverview` | **新增** | `server_id?` | `TeamOverview` | — |
| [x] | `uhd.teamUpdateSettings` | **新增** | `server_id?, active_video_delivery_limit?, allow_download?` | `TeamSettings` | — |
| [x] | `uhd.teamCollections` | **新增** | `server_id?` | `[]TeamCollection` | — |
| [x] | `uhd.teamUploadCollectionCover` | **新增** | `server_id?, collection_id, file_path` | `{poster_url}` | — |
| [x] | `uhd.teamDeleteCollectionCover` | **新增** | `server_id?, collection_id` | `{ok}` | — |
| [x] | `uhd.teamMembers` | **新增** | `server_id?, q?, expired?, sort_by?, sort_order?, limit?, cursor?` | `TeamMemberPage` | — |
| [x] | `uhd.teamCreateMember` | **新增** | `server_id?, username, password, expires_at, traffic_limit_bytes, renew_day?, active_video_delivery_limit?, allow_download?` | `TeamMember` | — |
| [x] | `uhd.teamGetMember` | **新增** | `server_id?, member_id` | `TeamMember` | — |
| [x] | `uhd.teamUpdateMember` | **新增** | `server_id?, member_id, expires_at?, traffic_limit_bytes?, renew_day?, active_video_delivery_limit?, allow_download?` | `TeamMember` | — |
| [x] | `uhd.teamDeleteMember` | **新增** | `server_id?, member_id` | `{ok}` | — |
| [x] | `uhd.teamSetMemberPassword` | **新增** | `server_id?, member_id, password` | `{ok}` | — |
| [x] | `uhd.teamSetMemberTraffic` | **新增** | `server_id?, member_id, traffic_used_bytes` | `{ok}` | — |

### 内置 Mihomo 代理内核 · `mihomo.*` — 4 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `mihomo.start` | **新增** | `config_yaml, controller?, secret?, home_dir?` | `{running, version, controller, home_dir}` | ✅ |
| [x] | `mihomo.stop` | **新增** | `—` | `{running, version}` | ✅ |
| [x] | `mihomo.status` | **新增** | `—` | `{running, version, controller, home_dir}` | ✅ |
| [x] | `mihomo.logs` | **新增** | `—` | `{lines}` | ✅ |

### 本地与网盘刮削 · `localmedia.*` — 13 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `localmedia.getSettings` | **新增** | `—` | `{threads, ai_mode, ai_model_override, rules_url, rules_version, rules_updated_at}` | ✅ |
| [x] | `localmedia.setSettings` | **新增** | `threads?, ai_mode?, ai_model_override?, rules_url?` | `{threads, ai_mode, ai_model_override, rules_url, rules_version, rules_updated_at}` | ✅ |
| [x] | `localmedia.getSourceConfig` | **新增** | `server_id` | `SourceScrapeConfig` | ✅ |
| [x] | `localmedia.setSourceConfig` | **新增** | `server_id, enabled, scan_roots?, default_view?` | `SourceScrapeConfig` | ✅ |
| [x] | `localmedia.scan` | **新增** | `server_id, full?` | `{started}` | ✅ |
| [x] | `localmedia.cancelScan` | **新增** | `server_id` | `{canceled}` | ✅ |
| [x] | `localmedia.scanStatus` | **新增** | `server_id` | `{state, phase, scanned_files, matched, unmatched, total_discovered, current_name, error?}` | ✅ |
| [x] | `localmedia.unmatched` | **新增** | `server_id, start?, limit?` | `{items, total}` | ✅ |
| [x] | `localmedia.aiRecognizeUnmatched` | **新增** | `server_id?` | `{started, total}` | ✅ |
| [x] | `localmedia.searchMatch` | **新增** | `query, media_type?, year?` | `{candidates}` | ✅ |
| [x] | `localmedia.applyMatch` | **新增** | `server_id, target_id, file_ids?, media_type, tmdb_id, season?, episode?` | `{ok, new_item_id}` | ✅ |
| [x] | `localmedia.reportMediaInfo` | **新增** | `server_id, item_id, file_id, duration_secs, video_width?, video_height?, video_codec?, video_range?, bitrate?, container?, audio_tracks?, sub_tracks?` | `{updated}` | ✅ |
| [x] | `localmedia.refreshRules` | **新增** | `—` | `{version, updated}` | ✅ |

### 网盘接入 · `clouddrive.*` — 11 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `clouddrive.listDrivers` | **新增** | `—` | `{drivers}` | ✅ |
| [x] | `clouddrive.startQR` | **新增** | `kind, qr_client?` | `{session_id, qr_url, qr_png_base64, expires_in, tip}` | ✅ |
| [x] | `clouddrive.pollQR` | **新增** | `session_id` | `{status, account?, message?}` | ✅ |
| [x] | `clouddrive.cancelQR` | **新增** | `session_id` | `{ok}` | ✅ |
| [x] | `clouddrive.loginPassword` | **新增** | `kind, base_url?, username, password, extra?` | `{account}` | ✅ |
| [x] | `clouddrive.sendSMS` | **新增** | `kind, phone` | `{session_id, cooldown_secs}` | ✅ |
| [x] | `clouddrive.loginSMS` | **新增** | `kind, session_id, phone, code` | `{account}` | ✅ |
| [x] | `clouddrive.loginCookie` | **新增** | `kind, cookie, name?, extra?` | `{account}` | ✅ |
| [x] | `clouddrive.loginToken` | **新增** | `kind, refresh_token, auth_proxy_base?, name?` | `{account}` | ✅ |
| [x] | `clouddrive.listSpaces` | **新增** | `server_id` | `{spaces}` | ✅ |
| [x] | `clouddrive.setSpace` | **新增** | `server_id, space_id` | `{ok}` | ✅ |

### 在线字幕 · `subtitles.*` — 9 条

| 移植 | 新命令名 | 现有名 | 参数 | 返回 | 安卓已注册 |
|:--:|---|---|---|---|:--:|
| [x] | `subtitles.search` | **新增** | `source, query, aliases?, file_name?, local_path?, tmdb_id?, imdb_id?, is_movie, season?, episode?, duration_ms?, session_id?` | `{hits, challenge?, message?}` | ✅ |
| [x] | `subtitles.expand` | **新增** | `source, hit_id, session_id?` | `{hits, challenge?, message?}` | ✅ |
| [x] | `subtitles.download` | **新增** | `source, hit_id, session_id?` | `{status, local_path?, ext?, title?, lang?, sha256?, challenge?, archive_files?, message?}` | ✅ |
| [x] | `subtitles.beginVerify` | **新增** | `source, refresh?` | `{verified, challenge?, status, message?}` | ✅ |
| [x] | `subtitles.verifyChallenge` | **新增** | `challenge_id, code` | `{ok, retry_ready, local_path?, ext?, title?, lang?, sha256?, challenge?, message?}` | ✅ |
| [x] | `subtitles.getConfig` | **新增** | `—` | `ConfigResponse` | ✅ |
| [x] | `subtitles.setConfig` | **新增** | `enabled_sources?, assrt_token?, opensubtitles_api_key?, opensubtitles_user?, opensubtitles_pass?, zimuku_mirror?, subhd_mirror?, auto_suggest_zh?` | `ConfigResponse` | ✅ |
| [x] | `subtitles.cleanup` | **新增** | `session_id?` | `{removed_files}` | ✅ |
| [x] | `subtitles.suggestZh` | **新增** | `query, aliases?, file_name?, local_path?, tmdb_id?, imdb_id?, is_movie, season?, episode?, duration_ms?, session_id?` | `{found, hit?}` | ✅ |
<!-- END GENERATED -->
