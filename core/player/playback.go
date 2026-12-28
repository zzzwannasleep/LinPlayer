package player

// 真正的起播链:取流 → 应用播放偏好 → loadfile → 挂外挂字幕 → 上报 start。
//
// ★ 这里**只做已经移植好的那几段**。还没移植的子系统在下面各有一条 `ponytail:`
// 说明「缺什么、缺了会怎样」—— 写「待接」而不说清后果,下一个人只会照着继续拖。

import (
	"context"
	"errors"
	"fmt"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"

	"linplayer/core/bus"
	"linplayer/core/config"
	"linplayer/core/emby"
	"linplayer/core/history"
	"linplayer/core/httpx"
	"linplayer/core/imgcache"
)

// current 当前这次播放的目标。上报三件套要靠它拿 PlaySessionId。
var (
	currentMu sync.Mutex
	current   *emby.PlaybackTarget
	// pendingSubs 等 FILE_LOADED 之后才挂的外挂字幕。
	//
	// ★★ **loadfile 只是排队就返回**。紧跟着调 sub-add 必定拿到 -12(MPV_ERROR_COMMAND),
	// 而 Rust 版当年那句 `let _ =` 把它吞了 —— 表现就是「外挂字幕挂了等于没挂」。
	// 挂载必须等 FILE_LOADED,而且只能在事件线程上做。
	pendingSubs []emby.ExternalSub
)

// Current 当前播放目标(供上报三件套)。没在播返回 nil。
func Current() *emby.PlaybackTarget {
	currentMu.Lock()
	defer currentMu.Unlock()
	return current
}

// onFileLoaded 由事件线程调用。
func onFileLoaded() {
	hwdecGuardOnFileLoaded()
	cancelActiveTranslation()
	currentMu.Lock()
	subs := pendingSubs
	pendingSubs = nil
	currentMu.Unlock()
	for _, s := range subs {
		// flags=auto:挂上但**不自动切** —— 选哪条仍由用户/语言偏好决定
		if err := command("sub-add", s.URL, "auto", s.Title); err != nil {
			bus.Logf("warn", "挂外挂字幕失败 %s: %v", s.Title, err)
		}
	}
	if len(subs) > 0 {
		bus.Logf("info", "挂载外挂字幕 %d 条", len(subs))
	}
	// 外挂字幕挂完才选:它们也得在候选里
	applyTrackPrefs()
	bus.Emit("player.fileLoaded", map[string]any{"subs": len(subs)}, "")
}

// applyPlaybackDefaults 起播前应用播放偏好。
//
// ★ **每次起播都要应用一次**,不是只在启动时设一遍:mpv 的这些属性会跨文件粘连,
// 而用户可能在上一部片里临时调过倍速/解码。
func applyPlaybackDefaults(p config.Prefs, isDolbyVision bool) {
	hwdec := p.Hwdec
	if isDolbyVision && p.DolbyAutoSW {
		// ★ 杜比视界走硬解在多数 Windows 显卡上**出色偏移**(发绿/发紫),
		//   软解画面才是对的。判据用 VideoRangeType,不是 VideoRange ——
		//   只看 HDR 会把 HDR10 一起误判成 DV,白白掉进软解。
		hwdec = "no"
		bus.Logf("info", "杜比视界:自动切软解(hwdec=no)")
	}
	hwdec = hwdecGuardResolve(hwdec)
	setProp("hwdec", hwdec)
	setProp("speed", strconv.FormatFloat(p.DefaultSpeed, 'f', -1, 64))
	/* 字幕样式和弹幕样式同理。以前只在 playFile(探针那条)里压,Emby 起播不经过它 ——
	   表现是「调好的字幕大小,杀掉重开就回默认,面板上的数还是调过的」。 */
	applySubStyle()
	loadDanmakuStyle()
	// 画面增强档位跟着回来【用户定 2026-09-12:「画面增强需要支持记忆」】。
	// 和上面两项同理:mpv 的 glsl-shaders 跨文件粘连,每次起播都要重设一遍。
	applySavedShader(shaderLevelFor(p, currentScope()))
	applySavedInterp(interpLevelFor(p, currentScope()))
}

// PlayResult 起播回执。
//
// 具名而不是裸 map:Exo 内核靠 PlayURL / ExternalSubs 自己去播,
// 键名拼错了核心层不报错、UI 取到 null —— 表现是「点了播放没反应」。
type PlayResult struct {
	ResumeSecs    float64            `json:"resume_secs"`
	PlaySessionID string             `json:"play_session_id"`
	MediaSourceID string             `json:"media_source_id"`
	PlayMethod    string             `json:"play_method"`
	IsDolbyVision bool               `json:"is_dolby_vision"`
	ExternalSubs  []emby.ExternalSub `json:"external_subs"`
	PlayURL       string             `json:"play_url"`
	// Path 只有迁移期那条「探针直接放本地文件」的路会填。
	Path string `json:"path,omitempty"`
}

// Play 起播一个 Emby 条目。返回真正用的续播位置(秒)。
func Play(ctx context.Context, s *emby.Session, itemID string, resumeSecs float64, mediaSourceID string) (*PlayResult, error) {
	return play(ctx, s, itemID, resumeSecs, mediaSourceID, true)
}

// PlayResolve 只把「该播哪条流、从第几秒开始」算出来,**不碰 mpv**。
//
// ★★ 这是给**安卓的 ExoPlayer 内核**用的(用户 2026-09-06 点名要两个内核可切)。
// 解码渲染换了一家,但前面那一整段没得换:版本正则、跨服续播取最大、
// 「看完了的再点播放从头开始」、预取代理、start 上报 —— 全都还要走一遍,
// 而且必须和 mpv 那条**逐字一样**。所以两条路共用同一个 play(),
// 只在最后那三行分叉。各写一份的下场是「换个内核续播位置就不对了」。
func PlayResolve(ctx context.Context, s *emby.Session, itemID string, resumeSecs float64, mediaSourceID string) (*PlayResult, error) {
	return play(ctx, s, itemID, resumeSecs, mediaSourceID, false)
}

func play(ctx context.Context, s *emby.Session, itemID string, resumeSecs float64, mediaSourceID string, useMpv bool) (*PlayResult, error) {
	c := config.Current()
	prefs := c.PrefsOf()

	/* ★★ 观看记录判据和取流地址<b>并发打</b>。
	   两者互不依赖,而串起来是**起播路径上白白多出的一到两次网络往返**:
	     取流地址(PlaybackInfo) → 取条目判据 → 查剧的 TMDB id → 这才轮到 loadfile
	   本机上看不出来,150ms 延迟的服务器上就是黑屏多停将近半秒。
	   ★ 能并发的前提是这两条路上**没有跨网络调用持有的锁**:
	     history 的写锁在 Capture 内部(停播/进度上报时才走),buildHistoryContext
	     只读不写。真要再往里塞东西,先确认这一条还成立 ——
	     不成立的话就是两个 goroutine 抢同一把锁,症状是起播直接吊死且不报错。
	   ★ 通道要**带缓冲**:取流地址失败时这里直接 return,没人收这个值,
	     无缓冲的话那个 goroutine 会永远卡在发送上(每失败一次泄漏一个)。 */
	histCh := make(chan *historyContext, 1)
	go func() { histCh <- buildHistoryContext(ctx, s, itemID) }()

	target, err := prefsClient.ResolveStream(ctx, s, itemID, mediaSourceID, prefs.VersionRegex)
	if err != nil {
		return nil, err
	}

	/* ponytail: 下面这几段等对应子系统移植后接上,**缺了各自的后果**:
	   · 预加载取消        —— 起播那一刻预热还在拉,和播放器抢带宽,反倒更慢
	   这些**都不影响本次能不能播出来**,所以先把主链路打通;
	   但它们各自都是「功能静默不工作」,别当成可选项忘掉。 */

	/* ★ **预热到此为止**:起播那一刻带宽该全给播放器。
	   它自己跨过这一刻继续拉,就成了和播放器抢带宽 —— 反倒把起播拖慢。 */
	preloader.Cancel()

	playURL := startPrefetch(ctx, s, target, prefs)

	whCtx := <-histCh
	// 负数 = 调用方明说从头放:服务端进度、跨服续播、看完回零这一整段都不许再改它
	fromStart := resumeSecs < 0
	if fromStart {
		resumeSecs = 0
	}
	if whCtx != nil && !fromStart {
		/* ☠ **调用方没给续播位置就自己去拿**,不要默认成 0。
		   服务器上的进度本来就在 `candidate.PositionTicks` 里(取判据那一趟顺手带回来的),
		   而「让每个调用方各自传一份」的写法漏一处就是**那一端整个不续播、从头放**,
		   而且不报错 —— 安卓两个内核都栽在这上面(2026-09-07)。判据在核心层,
		   调用方传 0 的含义统一为「我不知道,你来定」。 */
		resumeSecs = resumeFor(resumeSecs, whCtx.candidate.PositionTicks)
		// ★ 调用方传进来的 resumeSecs 只是**这一台** Emby 的进度;
		//   跨服续播开着时,本地记录里别的服务器上更靠后的进度会覆盖它(取最大)。
		remote := int64(resumeSecs * float64(history.TicksPerSec))
		if t := history.Shared().ResolveResumeTicks(whCtx.scope, whCtx.candidate,
			whCtx.seriesTmdbID, &remote, whCtx.candidate.Played, prefs.CrossServerResume); t != nil {
			resumeSecs = float64(*t) / float64(history.TicksPerSec)
		}
		/* ☆☆ **看完了的片再点播放,从头开始**(用户 2026-09-03)。

		   不做这一步的表现很难归因:服务器把进度停在 99%,卸载时又没清,
		   于是 `loadfile ... start=<几乎片长>` —— mpv 当场 EOF。
		   播放页判「播完了」直接退出去,看起来像「点了播放没反应」,
		   而且全程一条错不报。上一轮自检就是被它卡了六轮。

		   ★ 判据用的是用户那条阈值,不是「等于片长」。
		     它得和「算不算已观看」完全一致:两处分开写就会出现
		     「标了已看完却仍从 97% 续播」这种自相矛盾的状态。 */
		if rt := whCtx.candidate.RunTimeTicks; rt != nil && *rt > 0 {
			runtime := float64(*rt) / float64(history.TicksPerSec)
			if prefs.WatchedAt(resumeSecs, runtime) {
				bus.Logf("info", "这一集已经看到 %.0f%%(阈值 %d%%),从头放",
					resumeSecs/runtime*100, prefs.WatchedThresholdPercent)
				resumeSecs = 0
			}
		}
	}
	currentMu.Lock()
	currentCtx = whCtx
	currentMu.Unlock()

	bus.Logf("info", "PLAY item=%s resume=%.1f psid=%s method=%s",
		itemID, resumeSecs, target.PlaySessionID, target.PlayMethod)

	// 画面增强按剧记:先定这一片属于哪部剧,applyPlaybackDefaults 才挂得对档位（使用规范账号主键）
	setShaderScope(seriesScope(sessionCanonicalServer(s), whCtx))
	if useMpv {
		if runtime.GOOS == "android" && runtime.GOARCH == "arm" {
			// 32 位低内存 TV 起播前清空 Go 图片 L1 内存缓存（磁盘 L2 仍保留），为播放器腾出物理内存
			imgcache.MemClear()
		}
		if r := ensureMpv(); r != 0 {
			return nil, errors.New(mpvDownMsg)
		}
		if !waitRenderCtx(5 * time.Second) {
			return nil, fmt.Errorf("视频通道未就绪:UI 还没调 lp_gl_init。起播必须排在它之后(SPEC §7.2 约束 6)")
		}
		applyPlaybackDefaults(prefs, target.IsDolbyVision)
	}

	// ★ 外挂字幕**先记下来,等 FILE_LOADED 再挂**。
	//   在 loadfile 之前挂会被 loadfile 冲掉;紧跟着挂拿到的是 -12。
	currentMu.Lock()
	pendingSubs = target.ExternalSubs
	current = target
	currentMu.Unlock()

	/* 起播走 loadWith 这个**唯一入口**(见 load.go)。
	   ★ Emby 这条路不需要额外的逐流头,但**仍然要走它** ——
	     loadWith 会无条件把 http-header-fields 清空、把 UA 设回 LinPlayer/{版本}。
	     不清的话,上一次放网盘源留下的 Authorization / Cookie 会**发给 Emby 服务器**,
	     而且画面照放,只有服务端日志里看得出来。 */
	if useMpv {
		ua := ""
		var playHeaders map[string]string
		// 若已走本机 127.0.0.1 流式透传代理，Headers/UA 由 Go 代理注入上游，无需再塞给 libmpv
		if !httpx.IsLoopbackURL(playURL) && len(target.Headers) > 0 {
			playHeaders = make(map[string]string, len(target.Headers))
			for k, v := range target.Headers {
				if strings.EqualFold(k, "User-Agent") {
					if ua == "" {
						ua = v
					}
					continue
				}
				playHeaders[k] = v
			}
		}
		if err := loadWith(playURL, resumeSecs, playHeaders, ua); err != nil {
			hwdecGuardDisarm()
			return nil, err
		}
	}

	// 上报 start。★ 失败**不阻断播放**，异步发送避免阻塞 player.play 返回与起播速度。
	go func(s *emby.Session, t *emby.PlaybackTarget, pos float64) {
		rctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
		defer cancel()
		if err := prefsClient.ReportStart(rctx, s, t, pos); err != nil {
			bus.Logf("warn", "report_start 失败(不影响播放): %v", err)
		}
	}(s, target, resumeSecs)

	return &PlayResult{
		ResumeSecs:    resumeSecs,
		PlaySessionID: target.PlaySessionID,
		MediaSourceID: target.MediaSourceID,
		PlayMethod:    target.PlayMethod,
		IsDolbyVision: target.IsDolbyVision,
		/* ★★ 发**整张表**而不是一个条数。
		   mpv 那条路用不着它(核心层自己 sub-add),但 **Exo 内核要靠它拿外挂 ASS** ——
		   而外挂 .ass 正是「特效字幕」最常见的形态(压制组单独发的那种)。
		   原来这里只发 `len(...)`,于是 Exo 那条路根本不知道有外挂字幕存在。
		   ★ 地址里已经带着鉴权(DeliveryUrl 或自己拼的 api_key),UI 直接取即可;
		     UA 走 ExoPlayer 那个 `LinPlayer/<版本>` 的 DataSource,和取流同一口径。 */
		ExternalSubs: target.ExternalSubs,
		// ★ 只有 engine=exo 那条路会读它。mpv 那条路里它是**同一个地址**,
		//   多发一个字段没有代价,少发一个就得让 UI 自己去拼 —— 那正是
		//   「界面自己拼地址」那一类事故的入口(反代只在 /emby/ 下处理 Range)。
		PlayURL: playURL,
	}, nil
}

// startPrefetch 起本地代理,返回真正交给 mpv 的地址。
//
// ★★ **代理常开,开关只管「要不要超前拉」**(2026-09-06 改)。
// 从前是「开关关着 → 连代理都不起」,而缩略图和进度条上那条「哪一段有图」的带子
// 唯一的字节来源就是代理的环形缓存 —— 于是「不开多线程加载就没有缩略图」。
// 那是两个功能挂在一个开关上,用户 2026-09-06 点名。现在关着开关也起代理,
// 只是**一段都不超前拉**:mpv 读过什么,本地才有什么,缩略图也就只在那些位置有图。
//
// ★ 开关按**服务器**查(账号主键),不是全局:超前拉是**优化**,
// 能不能加速取决于对端(远程 Emby 有收益;局域网/NAS 本就跑满,多开几条 Range
// 只是白白多占连接)。所以只能由用户按服务器主动开,不给全开的入口。
//
// ★ **只代理直传流**:转码 URL 是分段流,套一层字节代理没有意义。
// ★ 起服失败一律回退直连 —— 代理是加速手段,它挂了不该让片子播不了。
func startPrefetch(ctx context.Context, s *emby.Session, target *emby.PlaybackTarget, p config.Prefs) string {
	lowURL := strings.ToLower(strings.TrimSpace(target.URL))
	isHTTP := strings.HasPrefix(lowURL, "http://") || strings.HasPrefix(lowURL, "https://")
	if target.PlayMethod != "DirectStream" || !isHTTP {
		closeSharedProxy()
		return target.URL
	}
	// 网盘直链（携带 Cookie/Referer/UA/Authorization）优先走低并发（最多双线程）4MB 有界分片代理：
	// 既避免 libavformat/mpv 超长 Cookie 挂死、绕开夸克开放式 bytes=0- 限速，又控制并发<=2防止触发 115 等网盘风控。
	// 若上游不返回文件大小导致分片代理无法启动，再回退到纯流式透传代理。
	if len(target.Headers) > 0 {
		if h := proxyForWithHeaders(ctx, target.URL, p, true, target.Headers); h != nil {
			bus.Logf("info", "网盘直链启用低并发分片代理(threads<=2, headers=%d)", len(target.Headers))
			return h.URL
		}
		if h := relayProxyForWithHeaders(ctx, target.URL, target.Headers); h != nil {
			bus.Logf("info", "网盘直链回退本机流式透传代理(headers=%d)", len(target.Headers))
			return h.URL
		}
		closeSharedProxy()
		return target.URL
	}
	acc := config.Current().ActiveAccount()
	// ★ 按当前实际生效线路判断是否启用多线程预取（兼容旧的按服务器开关）
	on := acc != nil && p.PrefetchEnabledForLine(acc.Server, acc.DirectLineURL())

	// 32 位 Android TV 已禁用进度条缩略图（thumb.go），未开启多线程预取时
	// 走 32KB 极轻量纯流式透传（无磁盘缓存、无 4MB 分片池），既避免内存尖峰，
	// 又保留 Go httpx 对 Android 9 过期证书 / Mihomo 代理 / 反代 302 的完整兼容。
	if !on && runtime.GOOS == "android" && runtime.GOARCH == "arm" {
		if h := relayProxyFor(ctx, target.URL); h != nil {
			bus.Logf("info", "32 位安卓未开多线程预取：启用轻量流式透传(32KB 缓冲)")
			return h.URL
		}
		return target.URL
	}

	/* ★★ 预热已经把这条流的头部灌进某个代理的环形缓存里了 —— 那就**必须走那个代理**,
	   否则预热白做。判据是**上游地址一致**(同一条流)。 */
	warmHit := false
	proxyMu.Lock()
	if sharedProxy != nil && sharedProxy.Upstream() == target.URL {
		warmHit = true
	}
	proxyMu.Unlock()

	h := proxyFor(ctx, target.URL, p, on)
	if h == nil {
		return target.URL
	}
	switch {
	case warmHit:
		bus.Logf("info", "复用预热好的本地代理(缓存已就位)")
	case on:
		bus.Logf("info", "多线程加载已开(%d 线程,缓存上限 %d MB)", p.PrefetchThreads, p.PrefetchCacheBytes>>20)
	default:
		bus.Logf("info", "本地代理旁路模式(不超前拉,只把读过的字节落盘给缩略图用)")
	}
	return h.URL
}

// resumeFor 定这一次从第几秒起播。
//
// caller <= 0 的含义统一为「我不知道,你来定」,这时用服务器给的进度。
// 调用方给了就听它的 —— 桌面端是从详情页那一份数据里读的,和服务器同源。
// resumeArg 读起播位置参数。`from_start=true` 返回负数哨兵:resume_secs=0 的含义是
// 「我不知道,你来定」,只靠它表达不了「从头」—— 会被服务端进度顶回续播,两边都不报错。
func resumeArg(a map[string]any) float64 {
	if b, _ := a["from_start"].(bool); b {
		return -1
	}
	v, _ := a["resume_secs"].(float64)
	return v
}

func resumeFor(caller float64, serverTicks int64) float64 {
	if caller > 0 || serverTicks <= 0 {
		return caller
	}
	return float64(serverTicks) / float64(history.TicksPerSec)
}

// historyContext 这次播放在观看记录里的上下文。
type historyContext struct {
	scope        string
	candidate    history.Candidate
	seriesTmdbID *string
	sourceRef    []byte // 数据源播放才有
}

var currentCtx *historyContext

// sessionCanonicalServer 返回账号稳定的规范化服务器主键（与 ActiveLineURL / CF 本地反代端口彻底解耦）。
func sessionCanonicalServer(s *emby.Session) string {
	if s == nil {
		return ""
	}
	return history.ResolveCanonicalServer(config.Snapshot(), s.Server)
}

// seriesScope 剧集的「服务器|剧 id」;电影、取不到判据时回空串。
func seriesScope(server string, h *historyContext) string {
	if h == nil || h.candidate.SeriesID == nil || *h.candidate.SeriesID == "" {
		return ""
	}
	return server + "|" + *h.candidate.SeriesID
}

// buildHistoryContext 取「带全部匹配判据的条目」+ 剧的 TMDB id。
//
// ★ 取不到判据(网络抖 / 权限)**不该拦住播放** —— 返回 nil,
// 这次播放就不进本地记录,但片子照放。
func buildHistoryContext(ctx context.Context, s *emby.Session, itemID string) *historyContext {
	it, err := prefsClient.ItemForHistory(ctx, s, itemID)
	if err != nil || it == nil {
		bus.Logf("warn", "取观看记录判据失败(本次播放不进本地记录): %v", err)
		return nil
	}
	cand := history.CandidateFromItem(*it)
	var seriesTmdb *string
	if cand.SeriesID != nil && *cand.SeriesID != "" {
		// ponytail: 这里每次起播都打一次。Rust 侧按 seriesId 缓存(含「查过但没有」的
		// 负缓存)—— 没有缓存的表现是对没刮削的剧反复打服务器。接 net 层时补上。
		seriesTmdb = prefsClient.SeriesTmdbID(ctx, s, *cand.SeriesID)
	}
	return &historyContext{
		scope:        history.ScopeKey(sessionCanonicalServer(s), s.UserID),
		candidate:    cand,
		seriesTmdbID: seriesTmdb,
	}
}

// captureHistory 落一次观看记录。force=true 用于停播那一下。
func captureHistory(posSecs float64, force bool) *history.Record {
	currentMu.Lock()
	c := currentCtx
	currentMu.Unlock()
	if c == nil {
		return nil
	}
	if c.candidate.RunTimeTicks == nil && c.sourceRef != nil {
		// 数据源多半不给片长:取 mpv 的,不然进度百分比与「看完」都判不了
		if d := propF("duration"); d > 0 {
			t := int64(d * float64(history.TicksPerSec))
			currentMu.Lock()
			c.candidate.RunTimeTicks = &t
			currentMu.Unlock()
		}
	}
	return history.Shared().Capture(history.CaptureOpts{
		ScopeKey: c.scope, Candidate: c.candidate, SeriesTmdbID: c.seriesTmdbID, SourceRef: c.sourceRef,
		PositionTicks: int64(posSecs * float64(history.TicksPerSec)),
		Source:        history.SourceInternal,
		// ★ 阈值由用户定(设置页「看完多少算已观看」)。
		//   它和「下次从头放」用的是**同一个**值 —— 见 config.Prefs.WatchedAt。
		WatchedThresholdPercent: config.Current().PrefsOf().WatchedThresholdPercent,
		Force:                   force,
	})
}

// watchedNow 停在 pos 秒算不算「已经看完」。**调用方必须已经持有 currentMu**。
//
// ★ 片长从当前这次播放的观看记录判据里取,不问 mpv ——
// stop 之后 mpv 的 duration 立刻变 0,在那儿读到的是「片长未知」,
// 于是永远判不出看完(而且不报错)。
func watchedNow(pos float64) bool {
	if currentCtx == nil || currentCtx.candidate.RunTimeTicks == nil {
		return false
	}
	runtime := float64(*currentCtx.candidate.RunTimeTicks) / float64(history.TicksPerSec)
	return config.Current().PrefsOf().WatchedAt(pos, runtime)
}

// Stop 停播并上报。pos 是停在哪一秒。
func Stop(ctx context.Context, s *emby.Session, pos float64) error {
	hwdecGuardDisarm()
	cancelActiveTranslation()
	t := Current()
	currentMu.Lock()
	current = nil
	pendingSubs = nil
	currentMu.Unlock()
	setShaderScope("")
	_ = command("stop")
	closeSharedProxy() // 停播就把代理停掉:端口、goroutine、缓存文件一起收
	thumbs.close()     // 缩略图那个实例也收掉:它装的是这一片
	// ★ 停播这一下**必须落盘**(force):不 force 的话会被 10 秒节流吃掉,
	//   最后那段进度就丢了 —— 而用户下次进来看到的正是那个旧位置。
	rec := captureHistory(pos, true)
	if rec != nil {
		history.SharedWriteback().EnqueueFromRecord(*rec)
	}
	currentMu.Lock()
	watched := watchedNow(pos)
	currentCtx = nil
	currentMu.Unlock()
	if t == nil {
		return nil
	}
	// ★ 上报失败不该让「停止播放」这个动作看起来失败了
	// UHD 后端的 ReportStopped 已携带 finished=watched，不再重复调 SetPlayed。
	if p := emby.BackendForSession(s); p != nil {
		if err := p.ReportStopped(ctx, s, t, pos, watched); err != nil {
			bus.Logf("warn", "report_stopped 失败: %v", err)
		} else if watched {
			bus.Logf("info", "看到 %.0fs 越过阈值,已标记为看完 item=%s", pos, t.ItemID)
		}
		return nil
	}
	/* ★★ 越过用户那条阈值就**明着告诉服务器已看完**。

	   不能只靠 ReportStopped:服务器按**它自己**的阈值判(Emby 默认 90,
	   fork 各改各的),于是设置页里那个数字对用户看到的「已观看」标记
	   毫无影响 —— 一个设了没反应的开关。
	   ★ 只往「已看完」一个方向写,不写 false:没到阈值不代表用户想取消已看标记。 */
	if watched {
		if err := prefsClient.SetPlayed(ctx, s, t.ItemID, true); err != nil {
			bus.Logf("warn", "标记已观看失败(不影响播放): %v", err)
		} else {
			bus.Logf("info", "看到 %.0fs 越过阈值,已标记为看完 item=%s", pos, t.ItemID)
		}
	}
	if err := prefsClient.ReportStopped(ctx, s, t, pos); err != nil {
		bus.Logf("warn", "report_stopped 失败: %v", err)
	}
	return nil
}
