package config

//
// 播放与全局偏好。
// ★★ **这个文件最大的坑是「默认值不是零值」。**
//
// Rust 那边一半字段带 `#[serde(default = "…")]`,缺字段时拿到的是 true / 1.0 /
// "auto-safe" / 512MB。Go 的 encoding/json 缺字段时**一律零值** ——
// 直接 `json.Unmarshal(b, &Prefs{})` 会把 sub_enabled / preview_thumbs /
// dolby_auto_sw / preload_enabled / update_auto_check 全部变成 false,
// hwdec 变成空串,倍速变成 0。
//
// 表现:老用户升级之后**字幕默认不开了、倍速是 0 放不出来、进度条预览没了**,
// 而且配置文件看上去一点问题都没有。
//
// 所以本文件的硬规矩:**解析一律从 DefaultPrefs() 起手,往上面盖**,
// 绝不 unmarshal 进一个零值结构体。

import (
	"encoding/json"
	"reflect"
	"runtime"
	"strings"
)

// 合法区间。**设置页与命令层共用** —— 别各写各的(Rust 侧的 prefetch_cache 就吃过这个亏:
// 设置页拿到 1GB、一保存就被核层按 16~32MB 拒掉,用户连「打开某台服务器」都点不动)。
const (
	SpeedMin = 0.25
	SpeedMax = 4.0

	// PrefetchCacheMin/Max 预取缓存上限的合法区间(字节)。
	//
	// ★ 2026-07-19 从 16~32MB 放开到 64MB~4GB:分段以前全在**内存**里,峰值还要乘
	// 活跃连接数,所以只敢给 32MB;现在是落盘环形缓存,内存只留传输中的那几段,
	// 这个值变成**磁盘占用上限**,GB 级才有意义。
	PrefetchCacheMin int64 = 64 * 1024 * 1024
	PrefetchCacheMax int64 = 4 * 1024 * 1024 * 1024

	// PreloadHeadMBMax 预热头部量上限(MB)。0 = 只热尾部索引;
	// 上限 512,再大就不是「预热」是「下载」了。
	PreloadHeadMBMax int64 = 512

	// WatchedMinPercent 观看阈值的下限。低于它就不是「看完」了 ——
	// 看一半退出会被标成已看完,而那意味着续播位置直接丢掉。
	WatchedMinPercent int64 = 50

	// 字幕样式的合法区间。**和 mpv 认的一致** —— 超出去 mpv 只会静默拒绝,
	// 表现是「拖到头就不动了」而没有任何提示。
	SubScaleMin = 0.2
	SubScaleMax = 4.0
	// SubPosMax 150 而不是 100:>100 是把字幕压到画面下面那条黑边上,
	// 宽银幕片子上这是最常用的一档(字不再挡画面)。
	SubPosMax    = 150
	SubBorderMax = 10.0

	// 弹幕显示的合法区间(用户 2026-09-09 点名的九项)。
	// ★ 缩放 / 透明度 / 速度三项**下限不是 0**:0 分别是「看不见」「全透明」
	//   「原地不动」,那三种状态用「关掉弹幕」表达就够了,不该占一档。
	DanmakuScaleMin = 0.1
	DanmakuScaleMax = 4.0
	DanmakuSpeedMin = 0.1
	DanmakuSpeedMax = 4.0
	DanmakuLinesMax = 999
	// DanmakuAreaMin 滚动弹幕最小占比。
	DanmakuAreaMin = 0.10

	// SearchHistoryMax 搜索历史最多记几条(D339:全局一份,Emby 与数据源共用,最多 50)。
	// 空态那一屏摆不下的由 UI 截断显示,存的仍是 50 条。
	SearchHistoryMax = 50
)

// Prefs 播放与全局偏好。
type Prefs struct {
	// ---- 选轨 ----
	AudioLang  *string `json:"audio_lang"`
	SubLang    *string `json:"sub_lang"`
	SubEnabled bool    `json:"sub_enabled"` // 默认 true

	// DanmakuEnabled 弹幕开关。**默认 false** —— 弹幕要先匹配上才有内容,
	// 默认开着的表现是每起播一次就往上游打一轮匹配请求,而九成片子匹配不上。
	DanmakuEnabled bool `json:"danmaku_enabled"`

	/* ---- 弹幕显示(播放页「弹幕」面板,用户 2026-09-09 点名的九项)----

	   ☠ 和字幕样式同理:这几项决定的是**每一帧怎么画**,而渲染器在核心层
	   (core/player/danmaku.go 每拍重算 \pos)。放在 UI 侧的话 PC 和安卓
	   各存一份,同一个账号在两端看到的弹幕长得不一样。 */

	// DanmakuArea 滚动弹幕占画面高度的比例:0.25 / 0.5 / 1.0。
	// 只有滚动层受它管 —— 置顶置底本来就贴着边,再限高等于把它们挤没。
	DanmakuArea float64 `json:"danmaku_area"`

	// DanmakuScale 弹幕字号倍率。**行高跟着一起缩** ——
	// 只缩字号的话字变小了行距没变,屏幕上会出现一条条空带。
	DanmakuScale float64 `json:"danmaku_scale"`

	// DanmakuOpacity 不透明度 0..1(1 = 全不透明)。
	DanmakuOpacity float64 `json:"danmaku_opacity"`

	// DanmakuSpeed 滚动速度倍率。1 = 一条弹幕横穿画面用 8 秒。
	DanmakuSpeed float64 `json:"danmaku_speed"`

	// DanmakuTopLines / DanmakuBottomLines 置顶 / 置底弹幕最多占几行。
	// **0 是合法值**(= 这一类不显示),所以 Clamped 不能把 0 当没设。
	DanmakuTopLines    int `json:"danmaku_top_lines"`
	DanmakuBottomLines int `json:"danmaku_bottom_lines"`

	// DanmakuMerge 合并重复弹幕(同文本同类型),合并后带 ×N。
	DanmakuMerge bool `json:"danmaku_merge"`

	DanmakuBold bool `json:"danmaku_bold"`

	// DanmakuHeatmap 进度条上画弹幕密度热力图。
	DanmakuHeatmap bool `json:"danmaku_heatmap"`

	// DanmakuBlockwords / DanmakuBlockUsers 屏蔽词与屏蔽用户。
	// ★ 落在这里而不是让每个调用点自己传:漏传的那条路径**不报错**,
	//   只是屏蔽词没生效 —— 而用户会以为是词写错了。见 core/danmaku 的 filterOptionsOf。
	DanmakuBlockwords []string `json:"danmaku_blockwords"`
	DanmakuBlockUsers []string `json:"danmaku_block_users"`

	// 正则优先选择。空 = 不启用,回退到上面的语言偏好。
	// 优先级:手动选过的 ＞ 正则命中 ＞ 语言/服务端默认。
	//
	// ★ 校验必须走 core/media 的正则编译(Go regexp),**不能**用前端的 JS RegExp:
	// 两套语法集不同(都不支持前后瞻,但边界情况仍有出入),
	// JS 放行而这边编译不过的表达式会**静默失效**。
	VersionRegex string `json:"version_regex"`
	SubRegex     string `json:"sub_regex"`
	AudioRegex   string `json:"audio_regex"`

	// ---- 跨服续播 / 回传 ----
	// 跨服务器续播:在别的服务器看过同一部片时,用本地记录里的最大进度起播。
	// ★ 默认关 —— 它会让「这台服上没看过的片」也从中间起播,得用户明确要才开。
	CrossServerResume bool `json:"cross_server_resume"`
	// 跨服回传主开关:看完/进度写回**其它**服务器。
	// ★ 默认关 —— 它会往别人的服务器写数据,必须用户主动开。
	CrossServerWriteback bool `json:"cross_server_writeback"`
	// 回传范围:"all" 所有看过的服 / "first" 仅初次 / "latest" 仅最近。
	// 存 wire 字符串而非枚举:免得 config 反过来依赖观看记录模块。
	CrossServerWritebackRange string `json:"cross_server_writeback_range"` // 默认 "all"
	// 回传时是否连播放进度一起同步(关掉则只同步「已看完」标记)。默认 true。
	CrossServerWritebackProgress bool `json:"cross_server_writeback_progress"`

	// ---- 多线程加载(本地预取代理)----
	// 开在**哪些服务器**上。存 Account.server(归一化身份键),空表 = 全部关闭。
	//
	// ★ 为什么是「按服务器」而不是一个全局开关:它是**优化**不是功能 ——
	// 能不能加速取决于对端(远程 Emby 有收益;局域网/NAS 本就跑满,
	// 多开几条 Range 只是白白多占连接)。所以只能由用户按服务器主动开,不给全开的入口。
	// ★ 粒度是**服务器不是线路**:一台服的多条线路是同一个源的不同入口。
	// ★ 默认关:它仍是拿风险换速度(2026-07-15 实测开着会放不出来,根因已修,
	//   但「修好了」不等于「该默认开」)。
	PrefetchServers []string `json:"prefetch_servers"`
	// PrefetchLines 按线路粒度开启多线程预取（存归一化线路 URL，默认空表，绝不默认全开）。
	PrefetchLines []string `json:"prefetch_lines"`
	// CFPinnedLines 按线路持久化的 CF 优选 IP（归一化线路 URL → IP）。
	CFPinnedLines map[string]string `json:"cf_pinned_lines,omitempty"`
	// 预取并发线程数。引擎内部 clamp(2,4),这里存原值。默认 3。
	PrefetchThreads int `json:"prefetch_threads"`
	// 读前缓冲上限(字节)。默认 512MB。
	//
	// ★ 旧配置里存的是 1GB(那时它被误当成下限用)。引擎会把超限值钳回,
	// 但**读出来给设置页时也要钳** —— 否则设置页拿到超限值、一保存就被核层拒。
	PrefetchCacheBytes int64 `json:"prefetch_cache_bytes"`

	// ---- 预加载(详情页预热)----
	// 和上面的多线程加载**不是一回事**:那个是播放中在本地起代理喂 mpv,
	// 这个是播放**前**把路跑通(头/尾两段跑热,读完即丢)。
	//
	// ★ 默认开:只花一次几十 MB 的流量,换掉起播时那几百毫秒的冷握手 + 冷 seek,
	// 而且不改播放地址、不落盘,没有 prefetch 那种「开了放不出来」的风险面。
	PreloadEnabled bool `json:"preload_enabled"`
	// 头部预热量(MB)。0 = 只热尾部索引。默认 32。
	// ★ 别随手改小:太小盖不住起播后头几秒的解码,预热就白做了。
	PreloadHeadMB int64 `json:"preload_head_mb"`

	// ---- 播放器默认行为 ----
	// 这几项归 Prefs 而不是按服务器:它们是**播放器**行为(解码器、倍速、外部程序),
	// 跟对端服务器无关 —— 与 prefetch_servers 那种「取决于对端」的优化不是一回事。

	// 默认解码方式:"auto-safe" 硬解(默认) / "no" 软解。
	// ★ 值**直接喂 mpv 的 hwdec**,别在这里存 "hw"/"sw" 再到处翻译。
	Hwdec string `json:"hwdec"`
	// 默认倍速。起播时应用一次,播放中用户再调**不回写**这里(那是临时调整)。
	DefaultSpeed float64 `json:"default_speed"`
	// ShaderLevel 画面增强档位,起播时自动挂回来。"" / "off" = 关。
	//
	// ★ 2026-08-31 那条「档位故意不持久化」的口径**已作废**
	//   (用户 2026-09-12:「画面增强需要支持记忆」)。当时的理由是「档位跟这一片的
	//   分辨率和窗口大小绑定」,而 2026-09-07 重排之后六档都带一个不挑尺寸的锐化 pass,
	//   那个理由本身也不成立了。挂不上的那一档核心层会自己退回关闭并明说。
	ShaderLevel string `json:"shader_level"`
	// ShaderBySeries 按**剧**记的画面增强档位。键 = 服务器|剧 id,和 SkipOverrides 同一口径。
	//
	// ★ 用户 2026-09-17:「在一个番剧里面选了,后续都是使用该模型」。选的时候在放剧集就记到这部剧上,
	//   这部剧以后每一集都用它;没记过的剧和电影仍用 ShaderLevel(上一次在剧外选的那档)。
	ShaderBySeries map[string]string `json:"shader_by_series"`
	// InterpLevel / InterpBySeries 补帧档位,和画面增强同一套记法(全局 + 按剧)。
	InterpLevel    string            `json:"interp_level"`
	InterpBySeries map[string]string `json:"interp_by_series"`
	// 自动跳过片头 / 片尾。依赖**服务端章节**,没刮削章节的库自动静默不工作。
	//
	// ★ 片头片尾是**两个**开关:播放页「更多」面板里就是两行,
	// 一个字段喂两行会出现「点片头把片尾也翻了」。设置页也照这个粒度给两行。
	SkipIntro bool `json:"skip_intro"`
	SkipOutro bool `json:"skip_outro"`
	// SkipAuto 到了片头片尾**直接跳过去**,不等用户点那个按钮。
	//
	// ★ 和上面两个分开:上面两个决定「认不认这一段」,这个决定「要不要替用户按」。
	//   合成一个开关的话,想要按钮不想自动跳的人只能连按钮一起关掉。
	SkipAuto bool `json:"skip_auto"`
	// SkipUseOnline 服务端没刮章节时,允许联网去第三方片头片尾库查一次。
	//
	// ★ 单独一个开关而不是跟着 SkipIntro 走:那两个决定「跳不跳」,
	//   这个决定「要不要为此发一次外网请求」—— 后者是隐私口径,不该被前者顺带打开。
	SkipUseOnline bool `json:"skip_use_online"`
	// SkipOverrides 用户手动设定的片头片尾。键 = 服务器|剧 id(电影则是影片 id)。
	//
	// ★ 按**剧**存不按集存:一部剧的片头片尾在每一集上是同一段,
	//   按集存的话用户得为每一集设一遍,而那不是他要的。
	SkipOverrides map[string]SkipRange `json:"skip_overrides"`
	// 进度条悬停缩略图。数据来自服务端章节图,没有则退回纯时间气泡。默认 true。
	PreviewThumbs bool `json:"preview_thumbs"`
	// 杜比视界自动软解:识别到 DV 时强制 hwdec=no。默认 true ——
	// DV 走硬解在多数 Windows 显卡上出色偏移(发绿/发紫),软解画面才是对的。
	DolbyAutoSW bool `json:"dolby_auto_sw"`
	// 外部播放器可执行文件路径。配合 ExternalPlayerDefault 使用，或由详情页播放下拉菜单临时调用。
	ExternalPlayer string `json:"external_player"`
	// ExternalPlayerDefault 是否默认使用外部播放器（默认 false = 默认使用内置播放器）。
	ExternalPlayerDefault bool `json:"external_player_default"`
	// 截图保存目录。nil = 系统图片文件夹下的 LinPlayer/。
	//
	// ★ 截图是**用户要拿去用的产物**,不是程序残留 —— 所以默认落系统图片文件夹(好找),
	// 而不是跟着下载一起塞进 userdata/(那儿翻起来费劲)。
	ScreenshotDir *string `json:"screenshot_dir"`

	// ---- 快捷键 ----
	// Shortcuts 用户改过的键位:动作 id → 键谱(如 "Ctrl+H"、"空格 或 鼠标左键")。
	//
	// ★ 只存**改过的**那几条,没改的不入表 —— 全量存下来的话,以后调整默认键位
	//   对所有老用户都不生效,而他们根本没动过那一条。
	// 键谱的文法与合法性由外壳定义,核心层只做透传:这是纯 UI 概念,
	// 核心层认识它反而会出现两套解释。
	Shortcuts map[string]string `json:"shortcuts"`

	// ---- 首页合集栏 ----
	// HideCollectionServers 哪几台服务器**不显示**首页的合集栏。
	// 存 Account.server(归一化身份键),空表 = 全部显示。
	//
	// ★★ 存的是**黑名单**而不是白名单。白名单的话新加的服务器默认不显示,
	// 而用户完全不知道有这个开关 —— 他只会看到「这台服没有合集」。
	// 默认开、想关才记一笔,是这类「隐藏某个栏目」开关唯一安全的存法。
	//
	// ★ 开着也不保证看得到:服务器上**没有**合集时那一栏整条不画
	// (用户 2026-09-03:「如果该 Emby 没有 那么就不显示」)。
	HideCollectionServers []string `json:"hide_collection_servers"`

	// ---- 更新 ----
	// 更新渠道。默认 "stable" —— 不能让普通用户默认吃到每次推 main 的构建。
	UpdateChannel string `json:"update_channel"`
	// UpdateProxy GitHub 代理基址,空 = 直连【用户定 2026-09-12】。
	//
	// ★ 用法是「代理基址 + / + 原始完整 URL」,查版本和下载包**两条都要走** ——
	//   只代理下载的话,墙内用户连「有没有新版」都问不出来。
	// ★ 存的是自由文本不是枚举:用户点名要「支持用户自定义」,
	//   而这类公共代理今天能用明天就 404,写死几个等于把用户锁死在坏掉的那几个上。
	UpdateProxy string `json:"update_proxy"`
	// UpdateIgnoredVersion 用户明确忽略的更新版本 tag（如 v2.0.0-build105）。空串 = 未忽略。
	UpdateIgnoredVersion string `json:"update_ignored_version"`

	// IconSourcesExtra 用户自己加的图标源,和编译期注入的那几条**并存**
	// 【用户定 2026-09-12:「然后允许用户自己添加网络源」】。
	//
	// ★ 只存用户加的那几条。把内置的也存进来的话,编译期换了源,
	//   老用户盘上那份旧地址会一直盖着它 —— 而且没人会想起来去清。
	IconSourcesExtra []string `json:"icon_sources_extra"`
	// 启动时自动检查更新。**默认关**,用户到设置里勾上才会自动查
	// (用户 2026-09-12:「自动检查更新默认关,需用户打开自动更新再自动检查更新」)。
	//
	// ☠ JSON 键换过名(原来是 `update_auto_check`)。换名是**故意**的:
	// 这个开关从落库到 2026-09-11 之前一个消费者都没有,老配置里那个 true
	// 不是任何人的选择,只是当年的默认值被整体落了盘。沿用旧键的话,
	// 改默认值对所有存过设置的人一点用都没有 —— 他们的盘上写着 true。
	// 旧键会留在配置文件里没人读,那是死数据,不影响任何东西。
	UpdateAutoCheck bool `json:"update_auto_check_optin"`

	// ---- 窗口(只有 PC 壳用)----
	// 关掉时的窗口尺寸与最大化状态。**0 表示还没记过**,那时按 XAML 的默认值开。
	//
	// ★ 这三项是本文件里少数「零值就是正确默认值」的字段 —— 别照着文件头那条
	//   「默认值不是零值」给它们编一个 1280×800 的默认:编了的话用户拉小窗口、
	//   关掉、再打开,拿到的还是 1280×800,而他正是为这件事来提需求的。
	WindowW   int  `json:"window_w"`
	WindowH   int  `json:"window_h"`
	WindowMax bool `json:"window_max"`

	// WatchedThresholdPercent 看到百分之多少算「已观看」。默认 90。
	//
	// ★★ 它同时是**续播的上界**:进度越过这条线之后再点播放,
	// 从头开始而不是接着片尾放(用户 2026-09-03:「以后再看这集
	// 就直接从头开始播放即可」)。两件事用**同一个**阈值 ——
	// 分两个的话会出现「标了已看完却仍从 97% 续播」这种自相矛盾的状态。
	//
	// ★ 下限 50:再小就不是「看完」了，看一半退出会被当成看完，
	// 而那意味着**续播位置直接丢掉**。
	WatchedThresholdPercent int64 `json:"watched_threshold_percent"`

	// UiFont 界面字体文件的绝对路径(用户自己导入的 .ttf/.otf)。空 = 用系统默认字体。
	//
	// ★ 存**路径**不是字体名:用户导入的字体多半没装进系统,按名字找不到它。
	// ★ 它是**这台机器**的东西(路径在别的机器上不存在),但配置本来就是每份安装
	//   各一份、不跨设备同步 —— 所以放这里不会串。
	UiFont string `json:"ui_font"`

	// SearchHistory 搜过什么。搜索浮层的空态摆它(草稿 09 页第 34 条)——
	// 空态写「暂无数据」等于白占一屏,而「上次搜的那个」是这里最可能的下一步。
	SearchHistory []string `json:"search_history,omitempty"`

	// SourceLines 数据源按剧记住的线路名(`开放键#条目id` → 线路名)。再次打开默认上次的线路,
	// 线路没了退回第一条(D343)。记名字不记下标:换源、订阅刷新后线路顺序会变。
	SourceLines map[string]string `json:"source_lines,omitempty"`

	// DevMode 开发者模式(SPEC 16.4,D80):关于页连点版本号 7 次打开。
	//
	// ★ 它同时是 `debug` 命名空间的总闸:关着的时候整个命名空间不挂,
	//   插件调用当场报 unsupported。挂一个永远返回空表的版本的话,
	//   调试面板会把「这一版不收」显示成「这个插件没日志」。
	DevMode bool `json:"dev_mode,omitempty"`

	// CalendarNotify 追剧日历开播提醒:追的剧有新集发系统通知(D366)。默认开。
	CalendarNotify bool `json:"calendar_notify"`

	// CalendarUnlockOrder 追剧日历的解锁凭据:校验通过的爱发电订单号(D200)。
	//
	// ★ 存订单号而不是一个 bool:软锁的门槛就在「你手里有一个真订单号」,
	//   存 bool 的话任何人改一次配置文件就解锁了,连门槛都不剩。
	// ★ 非空 = 已解锁,**不再联网重校**(D200「只在解锁时校验一次」)——
	//   每次进页都校验的后果是断网时付过钱的人也看不了。
	CalendarUnlockOrder string `json:"calendar_unlock_order,omitempty"`

	// ActiveTheme 选中的主题插件 id(SPEC 11.6,D69:**重启生效**)。空 = 官方主题。
	ActiveTheme string `json:"active_theme,omitempty"`

	/* ThemeFailed 上次加载崩了的主题 id(D372)。
	   ☠ 记它是这条路上唯一能救回来的机制:主题坏了整个界面画不出来,
	     这时候用户连「换回官方主题」的按钮都点不到。用户手动重选时清掉。 */
	ThemeFailed string `json:"theme_failed,omitempty"`

	// ActiveWallpaper 选中的壁纸插件 id(D441:**切换不用重启**)。空 = 用主题自带的。
	ActiveWallpaper string `json:"active_wallpaper,omitempty"`

	// EpisodeDesc 选集倒序显示的剧(D332):键 = 服务器#剧 id。只影响显示,连播仍按正序。
	EpisodeDesc map[string]bool `json:"episode_desc,omitempty"`

	// LibraryView 媒体库网格用哪种版式:grid = 海报网格,list = 列表行
	// (草稿 08 页第 9 条)。空 = grid。
	//
	// ★ 存核心层是因为它是**用户的选择**,不是这一次打开的临时状态 ——
	// 每进一次库都被拨回网格的话,那颗按钮等于没有。
	LibraryView string `json:"library_view,omitempty"`

	// LibrarySort 媒体库全局默认排序(如 DateCreated / DateLastContentAdded / SortName 等)。
	// LibrarySortByView 按媒体库 ID 分别记忆的排序(优先级高于全局默认)。
	LibrarySort       string            `json:"library_sort,omitempty"`
	LibrarySortByView map[string]string `json:"library_sort_by_view,omitempty"`

	/* ---- 字幕样式(播放页「字幕」面板,用户 2026-09-08 点名的五项)----

	   ☠ **必须存在核心层。** 这几项是 mpv 的运行时属性,而 mpv 每次冷启动
	   都是新的 —— 不落库的表现是「调好了,关掉软件再打开又回默认」,
	   用户会当成没生效。 */

	// SubScale 字幕大小。**这才是那颗旋钮**,不是 sub-font-size ——
	// ASS 字幕在 mpv 默认的 sub-ass-override=scale 下完全忽略 sub-font-size
	// (实测记在 core/player/subtitle.go 的 setSubScale 上面)。0 = 用 mpv 默认。
	SubScale float64 `json:"sub_scale"`

	// SubPos 字幕竖直位置 0(顶)..150(底,>100 是压到画面外的黑边上)。
	// -1 = 不动 mpv 的默认值(100)。
	SubPos int `json:"sub_pos"`

	// SubBorderSize 描边粗细(像素)。-1 = 不动。
	// ★ 不给颜色开关:描边的用处是「压在雪地上和压在夜景上一样清楚」,
	//   而能同时做到这两件事的只有黑边。给颜色等于给用户一个把它调坏的机会。
	SubBorderSize float64 `json:"sub_border_size"`

	// SubBold 粗体。
	SubBold bool `json:"sub_bold"`

	// SubScaleByWindow 字幕缩放:字号跟着**窗口**走(true,mpv 默认)还是跟着
	// **片源分辨率**走(false)。这两者在全屏时一样,窗口化时差得很远 ——
	// 关掉它,字幕在小窗里就不会大得盖住半个画面。
	// nil = 不动 mpv 的默认值。
	SubScaleByWindow *bool `json:"sub_scale_by_window"`

	// 详情页背景图的模糊强度,0~100。默认 40。
	// 归 Prefs 是因为它是**观感偏好**不是主题 —— 换主题不该把它重置。
	DetailBlur int `json:"detail_blur"`

	// AITranslate AI 字幕翻译设置（服务商、模型、5 套预设样式、2 种排布、强制样式覆盖、术语表）。
	AITranslate *AITranslatePrefs `json:"ai_translate,omitempty"`

	// ASR 本地开源 AI 听译设置（模型、CPU/GPU 后端策略、语种、听后自动翻译、镜像基址）。
	ASR *ASRPrefs `json:"asr,omitempty"`

	// OnlineSub 在线字幕搜索与各字幕源凭据/镜像设置。
	OnlineSub *OnlineSubPrefs `json:"online_sub,omitempty"`

	// rest 这份偏好里我们还没接的键,原样透传。
	rest map[string]json.RawMessage
}

// AITranslatePrefs AI 字幕翻译持久化偏好。
type AITranslatePrefs struct {
	Provider           string `json:"provider"`                       // deepseek | openai | siliconflow | ollama | custom
	BaseURL            string `json:"base_url"`                       // OpenAI-Compatible API 基址
	APIKey             string `json:"api_key"`                        // 密钥（本地加密/配置文件保存，绝不输出日志）
	Model              string `json:"model"`                          // 模型名
	TargetLang         string `json:"target_lang"`                    // zh-CN | zh-TW | en | ja | ko
	StylePreset        int    `json:"style_preset"`                   // 1..3 预设 | 4 自定义
	LayoutOrder        string `json:"layout_order"`                   // trans_bottom | trans_top
	ForceStyle         bool   `json:"force_style"`                    // 强制覆盖原 ASS 样式
	BilingualMode      string `json:"bilingual_mode"`                 // bilingual | target_only
	Concurrency        int    `json:"concurrency"`                    // 1..6，默认 3
	Glossary           string `json:"glossary"`                       // 专有名词术语表
	CustomOrigFont     string `json:"custom_orig_font,omitempty"`     // 自定义原文字体（空=系统默认）
	CustomTransFont    string `json:"custom_trans_font,omitempty"`    // 自定义译文字体（空=系统默认）
	CustomOrigSize     int    `json:"custom_orig_size,omitempty"`     // 自定义原文字号 28..120
	CustomTransSize    int    `json:"custom_trans_size,omitempty"`    // 自定义译文字号 28..120
	CustomLineGap      int    `json:"custom_line_gap,omitempty"`      // 自定义双语间距 -20..60
	CustomOrigColor    string `json:"custom_orig_color,omitempty"`    // 自定义原文填充色 #RRGGBB
	CustomOrigOutline  string `json:"custom_orig_outline,omitempty"`  // 自定义原文描边色 #RRGGBB
	CustomTransColor   string `json:"custom_trans_color,omitempty"`   // 自定义译文填充色 #RRGGBB
	CustomTransOutline string `json:"custom_trans_outline,omitempty"` // 自定义译文描边色 #RRGGBB
}

// DefaultAITranslatePrefs 返回 AI 字幕翻译默认配置。
func DefaultAITranslatePrefs() AITranslatePrefs {
	return AITranslatePrefs{
		Provider:           "deepseek",
		BaseURL:            "https://api.deepseek.com",
		Model:              "deepseek-chat",
		TargetLang:         "zh-CN",
		StylePreset:        1,
		LayoutOrder:        "trans_top",
		ForceStyle:         false,
		BilingualMode:      "bilingual",
		Concurrency:        3,
		CustomOrigSize:     72,
		CustomTransSize:    56,
		CustomLineGap:      4,
		CustomOrigColor:    "#FFD54F",
		CustomOrigOutline:  "#000000",
		CustomTransColor:   "#FFFFFF",
		CustomTransOutline: "#000000",
	}
}

// AITranslateOf 读取规范化后的 AI 字幕翻译配置。
func (p Prefs) AITranslateOf() AITranslatePrefs {
	if p.AITranslate == nil {
		return DefaultAITranslatePrefs()
	}
	return p.AITranslate.Clamped()
}

// Clamped 将 AI 字幕翻译配置钳制在合法区间内。
func (a AITranslatePrefs) Clamped() AITranslatePrefs {
	out := a
	switch strings.ToLower(strings.TrimSpace(out.Provider)) {
	case "deepseek", "openai", "siliconflow", "ollama", "custom":
		out.Provider = strings.ToLower(strings.TrimSpace(out.Provider))
	default:
		out.Provider = "deepseek"
	}
	out.BaseURL = strings.TrimRight(strings.TrimSpace(out.BaseURL), "/")
	if out.BaseURL == "" {
		switch out.Provider {
		case "deepseek":
			out.BaseURL = "https://api.deepseek.com"
		case "openai":
			out.BaseURL = "https://api.openai.com/v1"
		case "siliconflow":
			out.BaseURL = "https://api.siliconflow.cn/v1"
		case "ollama":
			out.BaseURL = "http://127.0.0.1:11434/v1"
		}
	}
	out.APIKey = strings.TrimSpace(out.APIKey)
	out.Model = strings.TrimSpace(out.Model)
	if out.Model == "" {
		switch out.Provider {
		case "deepseek":
			out.Model = "deepseek-chat"
		case "openai":
			out.Model = "gpt-4o-mini"
		case "siliconflow":
			out.Model = "Qwen/Qwen2.5-7B-Instruct"
		case "ollama":
			out.Model = "qwen2.5:7b"
		}
	}
	if strings.TrimSpace(out.TargetLang) == "" {
		out.TargetLang = "zh-CN"
	}
	if out.StylePreset < 1 || out.StylePreset > 4 {
		out.StylePreset = 1
	}
	if out.LayoutOrder != "trans_bottom" {
		out.LayoutOrder = "trans_top"
	}
	if out.BilingualMode != "target_only" {
		out.BilingualMode = "bilingual"
	}
	if out.Concurrency < 1 {
		out.Concurrency = 3
	}
	if out.Concurrency > 6 {
		out.Concurrency = 6
	}
	out.Glossary = strings.TrimSpace(out.Glossary)
	out.CustomOrigFont = strings.TrimSpace(out.CustomOrigFont)
	out.CustomTransFont = strings.TrimSpace(out.CustomTransFont)
	if out.CustomOrigSize == 0 {
		out.CustomOrigSize = 72
	} else if out.CustomOrigSize < 28 {
		out.CustomOrigSize = 28
	} else if out.CustomOrigSize > 120 {
		out.CustomOrigSize = 120
	}
	if out.CustomTransSize == 0 {
		out.CustomTransSize = 56
	} else if out.CustomTransSize < 28 {
		out.CustomTransSize = 28
	} else if out.CustomTransSize > 120 {
		out.CustomTransSize = 120
	}
	if out.CustomLineGap < -20 {
		out.CustomLineGap = -20
	} else if out.CustomLineGap > 60 {
		out.CustomLineGap = 60
	}
	out.CustomOrigColor = normalizeHexRGB(out.CustomOrigColor, "#FFD54F")
	out.CustomOrigOutline = normalizeHexRGB(out.CustomOrigOutline, "#000000")
	out.CustomTransColor = normalizeHexRGB(out.CustomTransColor, "#FFFFFF")
	out.CustomTransOutline = normalizeHexRGB(out.CustomTransOutline, "#000000")
	return out
}

func normalizeHexRGB(raw, fallback string) string {
	s := strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(raw), "#"))
	if len(s) != 6 {
		return fallback
	}
	for _, r := range s {
		if !((r >= '0' && r <= '9') || (r >= 'a' && r <= 'f') || (r >= 'A' && r <= 'F')) {
			return fallback
		}
	}
	return "#" + strings.ToUpper(s)
}

// ASRPrefs 本地开源 AI 听译持久化偏好（绝不存任何敏感 Key）。
type ASRPrefs struct {
	Enabled       bool   `json:"enabled"`        // 是否允许无字幕时使用 AI 听译
	DefaultModel  string `json:"default_model"`  // sensevoice-small | kotoba-whisper | whisper-turbo
	Backend       string `json:"backend"`        // auto | cpu | gpu
	Language      string `json:"language"`       // auto | ja | ko | en | zh
	AutoTranslate bool   `json:"auto_translate"` // 听出原文后自动送入 AI 翻译出双语
	MirrorBase    string `json:"mirror_base"`    // 可选 Hugging Face / GitHub 镜像基址
}

// DefaultASRPrefs 返回本地 AI 听译默认配置。
func DefaultASRPrefs() ASRPrefs {
	return ASRPrefs{
		Enabled:       true,
		DefaultModel:  "whisper-turbo",
		Backend:       "auto",
		Language:      "auto",
		AutoTranslate: true,
		MirrorBase:    "",
	}
}

// ASROf 读取规范化后的 AI 听译配置。
func (p Prefs) ASROf() ASRPrefs {
	if p.ASR == nil {
		return DefaultASRPrefs()
	}
	return p.ASR.Clamped()
}

// GPURenderActive 返回当前是否开启了超分或 GPU 补帧（用于 auto 模式下避开显存竞争）。
func (p Prefs) GPURenderActive() bool {
	s := strings.ToLower(strings.TrimSpace(p.ShaderLevel))
	i := strings.ToLower(strings.TrimSpace(p.InterpLevel))
	return (s != "" && s != "off") || (i != "" && i != "off")
}

// Clamped 将 AI 听译配置钳制在合法区间内（兼容旧模型键回落到 whisper-turbo）。
func (a ASRPrefs) Clamped() ASRPrefs {
	out := a
	switch strings.ToLower(strings.TrimSpace(out.DefaultModel)) {
	case "sensevoice-small", "kotoba-whisper", "whisper-turbo":
		out.DefaultModel = strings.ToLower(strings.TrimSpace(out.DefaultModel))
	default:
		out.DefaultModel = "whisper-turbo"
	}
	switch strings.ToLower(strings.TrimSpace(out.Backend)) {
	case "auto", "cpu", "gpu":
		out.Backend = strings.ToLower(strings.TrimSpace(out.Backend))
	default:
		out.Backend = "auto"
	}
	switch strings.ToLower(strings.TrimSpace(out.Language)) {
	case "auto", "ja", "ko", "en", "zh":
		out.Language = strings.ToLower(strings.TrimSpace(out.Language))
	default:
		out.Language = "auto"
	}
	out.MirrorBase = strings.TrimRight(strings.TrimSpace(out.MirrorBase), "/")
	return out
}

// OnlineSubPrefs 在线字幕搜索与各字幕源持久化偏好。
type OnlineSubPrefs struct {
	EnabledSources      []string `json:"enabled_sources"`
	AssrtToken          string   `json:"assrt_token,omitempty"`
	OpenSubtitlesAPIKey string   `json:"opensubtitles_api_key,omitempty"`
	OpenSubtitlesUser   string   `json:"opensubtitles_user,omitempty"`
	OpenSubtitlesPass   string   `json:"opensubtitles_pass,omitempty"`
	ZimukuMirror        string   `json:"zimuku_mirror,omitempty"`
	SubHDMirror         string   `json:"subhd_mirror,omitempty"`
	AutoSuggestZh       bool     `json:"auto_suggest_zh"`
}

// KnownOnlineSubSources 所有受支持的在线字幕源 ID（按默认优先级排序）。
var KnownOnlineSubSources = []string{
	"xunlei",
	"assrt",
	"opensubtitles",
	"shooter",
	"subhd",
	"zimuku",
}

// DefaultOnlineSubPrefs 返回在线字幕默认配置。
func DefaultOnlineSubPrefs() OnlineSubPrefs {
	src := make([]string, len(KnownOnlineSubSources))
	copy(src, KnownOnlineSubSources)
	return OnlineSubPrefs{
		EnabledSources: src,
		AutoSuggestZh:  false,
	}
}

// OnlineSubOf 读取规范化后的在线字幕配置。
func (p Prefs) OnlineSubOf() OnlineSubPrefs {
	if p.OnlineSub == nil {
		return DefaultOnlineSubPrefs()
	}
	return p.OnlineSub.Clamped()
}

// Clamped 将在线字幕配置规范化（去重、过滤未知源、清理空白）。
func (o OnlineSubPrefs) Clamped() OnlineSubPrefs {
	out := o
	if out.EnabledSources == nil {
		out.EnabledSources = append([]string(nil), KnownOnlineSubSources...)
	} else {
		known := make(map[string]bool, len(KnownOnlineSubSources))
		for _, k := range KnownOnlineSubSources {
			known[k] = true
		}
		seen := make(map[string]bool, len(out.EnabledSources))
		cleaned := make([]string, 0, len(out.EnabledSources))
		for _, s := range out.EnabledSources {
			id := strings.ToLower(strings.TrimSpace(s))
			if known[id] && !seen[id] {
				seen[id] = true
				cleaned = append(cleaned, id)
			}
		}
		out.EnabledSources = cleaned
	}
	out.AssrtToken = strings.TrimSpace(out.AssrtToken)
	out.OpenSubtitlesAPIKey = strings.TrimSpace(out.OpenSubtitlesAPIKey)
	out.OpenSubtitlesUser = strings.TrimSpace(out.OpenSubtitlesUser)
	out.OpenSubtitlesPass = strings.TrimSpace(out.OpenSubtitlesPass)
	out.ZimukuMirror = strings.TrimRight(strings.TrimSpace(out.ZimukuMirror), "/")
	out.SubHDMirror = strings.TrimRight(strings.TrimSpace(out.SubHDMirror), "/")
	return out
}

// DefaultPrefs 全新安装的默认偏好。
//
// ★ **解析必须从这里起手。** 见文件头:Go 的缺字段是零值,不是 Rust 的 serde default。
// SkipRange 手动设定的片头片尾区间(秒)。某一段的两个值都是 0 表示这一段没设。
type SkipRange struct {
	IntroStart float64 `json:"intro_start"`
	IntroEnd   float64 `json:"intro_end"`
	OutroStart float64 `json:"outro_start"`
	OutroEnd   float64 `json:"outro_end"`
	// OutroLen 片尾开始距离每集结尾的秒数(即 duration - outro_start)。每集长短不一,存绝对时间的话
	// 换一集片尾就落进正片里。非 0 时压过 OutroStart/OutroEnd。
	OutroLen float64 `json:"outro_len,omitempty"`
	// OutroTail 片尾结束距离每集结尾的秒数(即保留的结尾预告/彩蛋时长,duration - outro_end)。
	// 0 表示片尾一直持续到本集结束;>0 且 < OutroLen 时跳过片尾后精准落到结尾预告起点。
	OutroTail float64 `json:"outro_tail,omitempty"`
}

func DefaultPrefs() Prefs {
	return Prefs{
		SubEnabled:                   true,
		CalendarNotify:               true,
		DanmakuEnabled:               false,
		DanmakuArea:                  1.0,
		DanmakuScale:                 1.0,
		DanmakuOpacity:               1.0,
		DanmakuSpeed:                 1.0,
		DanmakuTopLines:              10,
		DanmakuBottomLines:           10,
		DanmakuBlockwords:            []string{},
		DanmakuBlockUsers:            []string{},
		CrossServerWritebackRange:    "all",
		CrossServerWritebackProgress: true,
		PrefetchThreads:              3,
		PrefetchCacheBytes:           512 * 1024 * 1024,
		PreloadEnabled:               true,
		PreloadHeadMB:                32,
		Hwdec:                        "auto-safe",
		DefaultSpeed:                 1.0,
		PreviewThumbs:                true,
		SkipUseOnline:                true,
		DolbyAutoSW:                  true,
		UpdateChannel:                "stable",
		// 这里**不写** UpdateAutoCheck —— 零值 false 就是要的默认值(默认不自动查)
		DetailBlur: 40,
		// ★ 三个哨兵都是「不动 mpv 的默认值」,不是 0 —— 0 在这三项上分别是
		//   「字幕缩到看不见」「字幕顶到画面最上沿」「一点描边都没有」。
		SubPos:                  -1,
		SubBorderSize:           -1,
		WatchedThresholdPercent: 90,
		PrefetchServers:         []string{},
		PrefetchLines:           []string{},
		CFPinnedLines:           map[string]string{},
		HideCollectionServers:   []string{},
		rest:                    map[string]json.RawMessage{},
	}
}

/*
prefsTypedKeys 结构体上**接了**的键名。没接的键原样留着(见 MarshalJSON)。

☠ 必须按 json tag 反射出来,不能拿「marshal 一个零值再看有哪些键」——

	带 `omitempty` 的字段零值时根本不出现在那份 JSON 里,于是它会被当成「没接的键」
	收进 rest;之后把它**清空**时,结构体这边省略了,rest 那边又把旧值贴回来,
	表现是「这一项怎么都清不掉」。2026-09-21 在主题回退那条路上撞上:
	`theme_failed` 置空之后重选主题,旧值原地复活,主题被永久拉黑。
*/
var prefsTypedKeys = func() map[string]bool {
	m := map[string]bool{}
	t := reflect.TypeOf(Prefs{})
	for i := 0; i < t.NumField(); i++ {
		tag := t.Field(i).Tag.Get("json")
		if tag == "" || tag == "-" {
			continue
		}
		if c := strings.IndexByte(tag, ','); c >= 0 {
			tag = tag[:c]
		}
		if tag != "" {
			m[tag] = true
		}
	}
	return m
}()

// ParsePrefs 从配置里的 prefs 段解出偏好。
//
// ★ **从默认值起手往上盖**,不是 unmarshal 进零值 —— 那会把一半开关静默关掉。
// 解不动时返回默认值:偏好坏了不该让整个应用起不来(和账号不同,偏好丢了是可恢复的)。
func ParsePrefs(raw json.RawMessage) Prefs {
	p := DefaultPrefs()
	if len(raw) == 0 {
		return p
	}
	if err := json.Unmarshal(raw, &p); err != nil {
		return DefaultPrefs()
	}
	var all map[string]json.RawMessage
	if json.Unmarshal(raw, &all) == nil {
		p.rest = map[string]json.RawMessage{}
		for k, v := range all {
			if !prefsTypedKeys[k] {
				p.rest[k] = v
			}
		}
	}
	return p.Clamped()
}

// MarshalJSON 把强类型字段和没接的键合回一个对象。
func (p Prefs) MarshalJSON() ([]byte, error) {
	type plain Prefs
	b, err := json.Marshal(plain(p))
	if err != nil {
		return nil, err
	}
	out := map[string]json.RawMessage{}
	if err := json.Unmarshal(b, &out); err != nil {
		return nil, err
	}
	for k, v := range p.rest {
		if _, taken := out[k]; !taken {
			out[k] = v
		}
	}
	return json.Marshal(out)
}

// Clamped 把越界值钳回合法区间。
//
// ★ **读出来给设置页时也要钳**,不只是保存时钳 —— 否则设置页拿到一个越界值,
// 用户什么都没改点一下保存就被核层拒,而他根本不知道哪儿不对。
func (p Prefs) Clamped() Prefs {
	if p.DefaultSpeed < SpeedMin || p.DefaultSpeed > SpeedMax {
		p.DefaultSpeed = 1.0
	}
	if p.PrefetchThreads < 2 {
		p.PrefetchThreads = 2
	}
	if p.PrefetchThreads > 4 {
		p.PrefetchThreads = 4
	}
	if p.PrefetchCacheBytes < PrefetchCacheMin {
		p.PrefetchCacheBytes = PrefetchCacheMin
	}
	if p.PrefetchCacheBytes > PrefetchCacheMax {
		p.PrefetchCacheBytes = PrefetchCacheMax
	}
	if p.PreloadHeadMB < 0 {
		p.PreloadHeadMB = 0
	}
	if p.PreloadHeadMB > PreloadHeadMBMax {
		p.PreloadHeadMB = PreloadHeadMBMax
	}
	if p.DetailBlur < 0 {
		p.DetailBlur = 0
	}
	if p.DetailBlur > 100 {
		p.DetailBlur = 100
	}
	switch strings.ToLower(strings.TrimSpace(p.CrossServerWritebackRange)) {
	case "all", "first", "latest":
	default:
		p.CrossServerWritebackRange = "all"
	}
	// hwdec 直接喂 mpv:空串会让 mpv 用它自己的默认(软解),
	// 用户看到的是「我没关硬解啊怎么这么卡」。空了就回默认值。
	// 安卓端将老配置残留的激进值 auto / mediacodec 归一为 auto-safe，降低 32 位盒子硬解崩溃风险。
	if strings.TrimSpace(p.Hwdec) == "" {
		p.Hwdec = "auto-safe"
	} else if runtime.GOOS == "android" {
		switch strings.ToLower(strings.TrimSpace(p.Hwdec)) {
		case "auto", "mediacodec":
			p.Hwdec = "auto-safe"
		}
	}
	if p.UpdateChannel != "stable" && p.UpdateChannel != "prerelease" {
		p.UpdateChannel = "stable"
	}
	if p.PrefetchServers == nil {
		p.PrefetchServers = []string{} // 空切片不是 nil:前端 .map() 拿到 null 会抛错
	}
	if p.PrefetchLines == nil {
		p.PrefetchLines = []string{}
	}
	if p.CFPinnedLines == nil {
		p.CFPinnedLines = map[string]string{}
	}
	if p.HideCollectionServers == nil {
		p.HideCollectionServers = []string{}
	}
	/* ★ 观看阈值。老配置里**没有这个键**,解出来是 0 ——
	   而 0 的含义是「放第一帧就算看完」:每一集刚起播就被标已看完,
	   续播位置全部作废。所以 0 必须回默认值,不能当成用户的选择。 */
	if p.WatchedThresholdPercent < WatchedMinPercent || p.WatchedThresholdPercent > 100 {
		p.WatchedThresholdPercent = 90
	}
	/* 字幕样式:**越界一律回哨兵**,不夹到边界。
	   夹的话老配置里那个不存在的键解出 0,会被当成用户选的「0 号字幕大小」——
	   那是一屏看不见的字幕,而用户什么都没设过。 */
	if p.SubScale != 0 && (p.SubScale < SubScaleMin || p.SubScale > SubScaleMax) {
		p.SubScale = 0
	}
	if p.SubPos < 0 || p.SubPos > SubPosMax {
		p.SubPos = -1
	}
	if p.SubBorderSize < 0 || p.SubBorderSize > SubBorderMax {
		p.SubBorderSize = -1
	}
	/* 弹幕显示:越界回**默认值**,不是回 0。
	   老配置里没有这几个键 —— 但 ParsePrefs 是从 DefaultPrefs 起手的,
	   所以走到这里的 0 只可能来自「前端算错了」或「手改配置改坏了」,
	   那两种情况都该回到能看的那一档,而不是一个看不见的画面。 */
	if p.DanmakuArea < DanmakuAreaMin || p.DanmakuArea > 1.0 {
		p.DanmakuArea = 1.0
	}
	if p.DanmakuScale < DanmakuScaleMin || p.DanmakuScale > DanmakuScaleMax {
		p.DanmakuScale = 1.0
	}
	if p.DanmakuOpacity <= 0 || p.DanmakuOpacity > 1.0 {
		p.DanmakuOpacity = 1.0
	}
	if p.DanmakuSpeed < DanmakuSpeedMin || p.DanmakuSpeed > DanmakuSpeedMax {
		p.DanmakuSpeed = 1.0
	}
	// ★ 这两项**只夹不回默认**:0 是「不显示这一类」,是用户真会选的一档。
	if p.DanmakuTopLines < 0 || p.DanmakuTopLines > DanmakuLinesMax {
		p.DanmakuTopLines = DanmakuLinesMax
	}
	if p.DanmakuBottomLines < 0 || p.DanmakuBottomLines > DanmakuLinesMax {
		p.DanmakuBottomLines = DanmakuLinesMax
	}
	if p.DanmakuBlockwords == nil {
		p.DanmakuBlockwords = []string{}
	}
	if p.DanmakuBlockUsers == nil {
		p.DanmakuBlockUsers = []string{}
	}
	if p.AITranslate != nil {
		clamped := p.AITranslate.Clamped()
		p.AITranslate = &clamped
	}
	if p.OnlineSub != nil {
		clamped := p.OnlineSub.Clamped()
		p.OnlineSub = &clamped
	}
	return p
}

// PrefsOf 取当前偏好。
func (c *AppConfig) PrefsOf() Prefs { return ParsePrefs(c.Prefs) }

// SetPrefs 写回偏好(钳过区间)。调用方负责 Save。
func (c *AppConfig) SetPrefs(p Prefs) error {
	b, err := json.Marshal(p.Clamped())
	if err != nil {
		return err
	}
	c.Prefs = b
	return nil
}

// CollectionsEnabledFor 这台服务器的首页要不要画合集栏。
//
// ★ 默认**开**:表里记的是「关掉的那几台」。理由见 HideCollectionServers 的注释。
// ★ 它只管「用户想不想看」,不管「服务器有没有」—— 没有合集时那一栏由 UI 整条不画。
func (p Prefs) CollectionsEnabledFor(server string) bool {
	for _, s := range p.HideCollectionServers {
		if s == server {
			return false
		}
	}
	return true
}

// WatchedAt 位置 pos(秒)在片长 runtime(秒)里算不算「已经看完」。
//
// ★ 片长不知道时一律返回 false —— 猜一个的下场是「刚起播就被标已看完」。
func (p Prefs) WatchedAt(pos, runtime float64) bool {
	if runtime <= 0 || pos <= 0 {
		return false
	}
	return pos/runtime*100 >= float64(p.WatchedThresholdPercent)
}

// PrefetchEnabledFor 这台服务器开了多线程加载吗。
func (p Prefs) PrefetchEnabledFor(server string) bool {
	for _, s := range p.PrefetchServers {
		if s == server {
			return true
		}
	}
	return false
}

// PrefetchEnabledForLine 指定线路是否开启多线程预取（优先按线路粒度匹配，兼容旧按服务器配置）。
func (p Prefs) PrefetchEnabledForLine(server, lineURL string) bool {
	want := NormLineURL(lineURL)
	for _, l := range p.PrefetchLines {
		if NormLineURL(l) == want {
			return true
		}
	}
	if len(p.PrefetchLines) == 0 {
		return p.PrefetchEnabledFor(server)
	}
	return false
}

/*
ClampSearchHistory 搜索历史的规矩:去空、去重(保留先出现的那个)、封顶。

★ 封顶放这儿不放界面:三端各写一遍的话,「记多少条」迟早会说不一样的话,
而这份表是**跨端共用同一份配置**的。
*/
func ClampSearchHistory(in []string) []string {
	seen := map[string]bool{}
	out := []string{}
	for _, s := range in {
		s = strings.TrimSpace(s)
		if s == "" || seen[s] {
			continue
		}
		seen[s] = true
		out = append(out, s)
		if len(out) >= SearchHistoryMax {
			break
		}
	}
	return out
}
