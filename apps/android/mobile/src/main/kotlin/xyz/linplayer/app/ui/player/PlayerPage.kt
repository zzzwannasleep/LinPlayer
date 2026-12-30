package xyz.linplayer.app.ui.player

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.toJsonObject
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.boolOrNull
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.player.ExoEventBridge
import xyz.linplayer.app.player.ExoMediaMeta
import xyz.linplayer.app.plugin.PluginPlayer
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpTween
import kotlin.math.roundToLong

/**
 * 播放页 + OSD(U1.6)。
 *
 * ★ **两个内核**【用户定 2026-09-06】:mpv(核心层里的 libmpv)与 ExoPlayer。
 *   分叉点**只有「谁去解码渲染」这一处** —— 取流、续播位置、上报全都还走核心层的
 *   `player.play`(带 `engine`)。
 */
@Composable
fun PlayerPage(nav: NavController, entry: NavBackStackEntry) {
    val route = entry.toRoute<Route.Player>()
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    val haptic = LocalHapticFeedback.current
    val portrait = LocalConfiguration.current.orientation == Configuration.ORIENTATION_PORTRAIT

    /* 壁纸的三个暂停条件之一(D443)。 */
    DisposableEffect(Unit) {
        xyz.linplayer.app.ui.plugin.WallpaperGate.set(xyz.linplayer.app.ui.plugin.WallpaperGate.PLAYER, true)
        onDispose { xyz.linplayer.app.ui.plugin.WallpaperGate.set(xyz.linplayer.app.ui.plugin.WallpaperGate.PLAYER, false) }
    }

    // 支持在播放页内无缝切集 / 跨服换源时更新当前条目标识与标题
    var activeItemId by remember(route.itemId) { mutableStateOf(route.itemId) }
    var activeTitle by remember(route.itemId) { mutableStateOf(route.title) }

    // 在线字幕会话与自动匹配提示状态（换集/退播自动取消并调用 subtitles.cleanup）
    val subtitleSessionId = remember(activeItemId) { "mob_${activeItemId}_${System.currentTimeMillis()}" }
    var loadedOnlineSubs by remember(activeItemId) { mutableStateOf<List<LoadedOnlineSubtitle>>(emptyList()) }
    var suggestedSubHit by remember(activeItemId) { mutableStateOf<OnlineSubtitleHit?>(null) }
    var suggestLoading by remember(activeItemId) { mutableStateOf(false) }
    var suggestChallenge by remember(activeItemId) { mutableStateOf<OnlineSubtitleChallenge?>(null) }

    DisposableEffect(subtitleSessionId) {
        onDispose {
            app.bg.launch {
                runCatching { app.call("subtitles.cleanup", args("session_id" to subtitleSessionId)) }
            }
        }
    }

    var position by remember { mutableDoubleStateOf(0.0) }
    var bufferedPosition by remember { mutableDoubleStateOf(0.0) }
    var duration by remember { mutableDoubleStateOf(0.0) }
    var paused by remember { mutableStateOf(false) }
    var buffering by remember { mutableStateOf(true) }
    var seekEpoch by remember { mutableLongStateOf(0L) }
    /** ☠ 「时间真的往前走了」才撤黑幕,不是 `position > 0`。 */
    var everMoved by remember { mutableStateOf(false) }
    var speed by remember { mutableDoubleStateOf(1.0) }
    var osd by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    var lockButtonVisible by remember { mutableStateOf(true) }
    var speedMenuOpen by remember { mutableStateOf(false) }
    var ringSpeedOpen by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf<String?>(null) }
    var dmSearch by remember { mutableStateOf(false) }
    var srcSwitch by remember { mutableStateOf(false) }

    // 同看房间（Watch Party）实时快照与同步守卫
    val wp by app.watchParty.collectAsStateWithLifecycle()
    val wpConnected = wp != null && wp.bool("connected")
    val wpIsHost = wpConnected && isWatchPartyHost(wp)
    val wpPhase = wp.str("phase").orEmpty()
    val wpMemberCount = (wp?.get("members").arr().size).coerceAtLeast(if (wpConnected) 1 else 0)
    val wpRevision = wp.long("revision") ?: 0L
    val wpSnapshotWallMs = remember(wp) { System.currentTimeMillis() }

    var suppressWpOutbound by remember { mutableStateOf(false) }
    var lastHostSpeedEmitAtMs by remember { mutableLongStateOf(0L) }
    var lastGuestSeekToastMs by remember { mutableLongStateOf(0L) }

    // 弹幕密度热力图
    var heat by remember { mutableStateOf<List<Float>>(emptyList()) }
    LaunchedEffect(DanmakuStyle.enabled.value, DanmakuStyle.heatmap.value, duration, activeItemId) {
        heat = if (!DanmakuStyle.enabled.value || !DanmakuStyle.heatmap.value) emptyList()
        else runCatching {
            app.call("player.danmakuHeatmap", args("buckets" to 120, "duration" to duration))
        }.getOrNull().arr().mapNotNull {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toFloatOrNull()
        }
    }
    LaunchedEffect(activeItemId, activeTitle) {
        startDanmakuFor(app, activeItemId, fallbackTitle = activeTitle)
    }

    // 章节与片头/片尾跳过区间
    var introRange by remember(activeItemId) { mutableStateOf<SkipRange?>(null) }
    var outroRange by remember(activeItemId) { mutableStateOf<SkipRange?>(null) }
    var skipAuto by remember(activeItemId) { mutableStateOf(false) }
    var chapterMarkers by remember(activeItemId) { mutableStateOf<List<Double>>(emptyList()) }

    var seekPreview by remember { mutableStateOf<Double?>(null) }
    var seekStartPos by remember { mutableDoubleStateOf(0.0) }
    var volume by remember { mutableFloatStateOf(1f) }
    var brightness by remember { mutableFloatStateOf(-1f) }
    /** 定时消失的手势 HUD（亮度 / 音量 / 双击快进快退）。 */
    var timedHud by remember { mutableStateOf<GestureHud?>(null) }
    var hudSeq by remember { mutableIntStateOf(0) }
    /** 长按 2.0x 快进状态。 */
    var boost2x by remember { mutableStateOf(false) }
    var speedBeforeBoost by remember { mutableDoubleStateOf(1.0) }

    /** 起播失败(一次都没出画就 eof)。**不许静默退回去**。 */
    var openFailed by remember { mutableStateOf(false) }
    var failReason by remember { mutableStateOf<String?>(null) }

    // 退场:先松方向锁、等屏幕转回去,再 pop
    var leaving by remember { mutableStateOf(false) }
    val leave: () -> Unit = { leaving = true }
    LaunchedEffect(leaving) {
        if (!leaving) return@LaunchedEffect
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        delay(TurnSettleMs)
        nav.popBackStack()
    }

    // 内核:默认进播放页时读一次，失败页允许页内切换 mpv / exo 并重试
    var engine by remember(route.itemId) {
        mutableStateOf(
            if (route.src != null) "mpv" else route.engine ?: xyz.linplayer.app.data.UiPrefs.engine.value
        )
    }
    var playAttempt by remember(route.itemId) { mutableIntStateOf(0) }
    var exoLoadTick by remember(route.itemId) { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { if (!SubStyle.loaded.value) SubStyle.load(app) }
    var subLangPref by remember { mutableStateOf<String?>(null) }
    var subOff by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val p = runCatching { app.call("prefs.getPrefs") }.getOrNull().obj()
        subLangPref = p.str("sub_lang") ?: ""
        subOff = p.boolOrNull("sub_enabled") == false
    }
    val exo = rememberExoPlayer(engine == "exo", subLangPref)
    val exoBridge = remember(exo) {
        exo?.let { ExoEventBridge(it) { cmd, payload -> app.core.callJson(cmd, toJsonObject(payload)) } }
    }
    DisposableEffect(exoBridge) {
        val bridge = exoBridge ?: return@DisposableEffect onDispose { }
        bridge.attach(ExoMediaMeta(itemId = activeItemId, title = activeTitle))
        onDispose { bridge.detach() }
    }
    LaunchedEffect(exoBridge, activeItemId, activeTitle) {
        exoBridge?.updateMeta(ExoMediaMeta(itemId = activeItemId, title = activeTitle))
    }
    var videoFit by remember { mutableStateOf(VideoFit.Source) }
    var srcAr by remember(route.itemId) { mutableFloatStateOf(route.ar) }

    // 是否有选集 + 上一集 / 下一集
    var hasEpisodes by remember(activeItemId) { mutableStateOf(false) }
    var prevEpisode by remember(activeItemId) { mutableStateOf<Item?>(null) }
    var nextEpisode by remember(activeItemId) { mutableStateOf<Item?>(null) }
    PlayerMetadataEffects(
        app = app,
        activeItemId = activeItemId,
        activeTitle = activeTitle,
        hasExternalSrc = route.src != null,
        duration = duration,
        exoBridge = exoBridge,
        onChapterInfoLoaded = { intro, outro, auto, markers ->
            introRange = intro
            outroRange = outro
            skipAuto = auto
            chapterMarkers = markers
        },
        onEpisodeInfoLoaded = { hasEp, prev, next ->
            hasEpisodes = hasEp
            prevEpisode = prev
            nextEpisode = next
        },
    )

    // 沉浸式
    DisposableEffect(activity) {
        val w = activity?.window
        val ctl = w?.let { androidx.core.view.WindowInsetsControllerCompat(it, it.decorView) }
        ctl?.systemBarsBehavior =
            androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl?.hide(androidx.core.view.WindowInsetsCompat.Type.systemBars())
        onDispose { ctl?.show(androidx.core.view.WindowInsetsCompat.Type.systemBars()) }
    }

    // 屏幕常亮(U1.24)
    DisposableEffect(paused) {
        val w = activity?.window
        if (!paused) w?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else w?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { w?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // 统一的起播/切源函数（同时覆盖 mpv 与 ExoPlayer）
    suspend fun startPlayback(
        targetItemId: String,
        mediaSourceId: String? = null,
        serverId: String? = null,
        resumeSecs: Double? = null,
    ) {
        everMoved = false; buffering = true; position = 0.0; bufferedPosition = 0.0; duration = 0.0; openFailed = false; failReason = null
        Libass.reset()
        runCatching {
            val a = buildMap<String, Any> {
                put("item_id", targetItemId)
                put("engine", engine)
                mediaSourceId?.let { put("media_source_id", it) }
                serverId?.let { put("server_id", it) }
                if (resumeSecs != null && resumeSecs > 0) put("resume_secs", resumeSecs)
            }
            val r = app.call("player.play", args(*a.toList().toTypedArray())).obj()
            val url = r.str("play_url")
            if (exo != null) {
                if (url.isNullOrBlank()) {
                    failReason = "未获取到播放地址"
                    openFailed = true
                } else {
                    exo.load(url, r.dbl("resume_secs") ?: (resumeSecs ?: 0.0), if (subOff) null else r?.get("external_subs"))
                    exoLoadTick++
                    if (!subOff) loadExternalAss(app, r?.get("external_subs"))
                    loadEmbeddedFonts(url)
                }
            }
        }.onFailure {
            app.report(it)
            failReason = it.message ?: "起播失败"
            openFailed = true
        }
    }

    // 首次起播 / 重试 / 页内切换内核
    LaunchedEffect(route.itemId, engine, playAttempt) {
        everMoved = false; buffering = true; position = 0.0; bufferedPosition = 0.0; duration = 0.0; openFailed = false; failReason = null
        Libass.reset()
        (activity as? xyz.linplayer.app.MainActivity)?.askNotificationPermission()
        app.wantsPip = true
        if (playAttempt > 0) {
            runCatching { app.call("player.stopPlayback", args("pos" to 0.0)) }
        }
        runCatching {
            val src = route.src?.let { kotlinx.serialization.json.Json.parseToJsonElement(it).obj() }
            if (src != null) {
                val pos = src["resume_secs"]?.let {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull()
                } ?: 0.0
                app.call("source.playItem", JsonObject(src.filterKeys { k -> k != "resume_secs" || pos > 0 }))
                return@runCatching
            }
            val a = buildMap<String, Any> {
                put("item_id", activeItemId)
                put("engine", engine)
                if (activeItemId == route.itemId) route.versionId?.let { put("media_source_id", it) }
            }
            val r = app.call("player.play", args(*a.toList().toTypedArray())).obj()
            val url = r.str("play_url")
            if (exo != null) {
                if (url.isNullOrBlank()) {
                    failReason = "未获取到播放地址"
                    openFailed = true
                } else {
                    exo.load(url, r.dbl("resume_secs") ?: 0.0, if (subOff) null else r?.get("external_subs"))
                    exoLoadTick++
                    if (!subOff) loadExternalAss(app, r?.get("external_subs"))
                    loadEmbeddedFonts(url)
                }
            }
        }.onFailure {
            app.report(it)
            if (route.src != null) srcSwitch = true
            else {
                failReason = it.message ?: "起播失败"
                openFailed = true
            }
        }
    }

    if (srcSwitch) route.src?.let { raw ->
        xyz.linplayer.app.ui.pages.SourcePlayFailed(nav, raw, position) { srcSwitch = false }
    }

    PlayerEngineStatusEffects(
        app = app,
        exo = exo,
        engine = engine,
        activeItemId = activeItemId,
        exoLoadTick = exoLoadTick,
        getPosition = { position },
        getDuration = { duration },
        getEverMoved = { everMoved },
        getOpenFailed = { openFailed },
        onEverMoved = { everMoved = true },
        onPosition = { position = it },
        onBufferedPosition = { bufferedPosition = it },
        onDuration = { duration = it },
        onPaused = { paused = it },
        onBuffering = { buffering = it },
        onError = { msg -> failReason = msg; openFailed = true },
        onEnded = { if (everMoved) leave() else openFailed = true },
    )

    // 4 秒 / 12 秒兜底撤黑幕
    LaunchedEffect(activeItemId) {
        delay(4000)
        if (!buffering) everMoved = true
    }
    LaunchedEffect(activeItemId) {
        delay(12_000)
        everMoved = true
    }

    PlayerMediaInfoReporter(
        app = app,
        exo = exo,
        activeItemId = activeItemId,
        versionId = route.versionId,
        engine = engine,
        exoLoadTick = exoLoadTick,
        everMoved = everMoved,
        duration = duration,
    )

    // 无中文字幕自动提示浮条（开启 auto_suggest_zh 且起播后检测到无中文字幕轨时异步匹配，换集自动取消）
    LaunchedEffect(activeItemId, everMoved, engine) {
        if (!everMoved) return@LaunchedEffect
        suggestedSubHit = null
        delay(1200)
        val cfg = parseSubtitleConfig(runCatching { app.call("subtitles.getConfig") }.getOrNull().obj())
        if (cfg?.autoSuggestZh != true) return@LaunchedEffect
        val subTracks: List<Pair<String?, String?>> = if (exo != null) {
            exoTracks(exo, "subtitle")
                .filter { it.first != "lp:off" }
                .map { it.second to it.third }
        } else {
            runCatching { app.call("player.tracks") }.getOrNull().arr()
                .mapNotNull { it.obj() }
                .filter { it.str("kind") == "sub" }
                .map { it.str("lang") to it.str("title") }
        }
        if (hasChineseSubtitleTrack(subTracks)) return@LaunchedEffect

        val detail = runCatching { app.call("emby.itemDetail", args("item_id" to activeItemId)) }
            .getOrNull().obj()
        val subCtx = buildOnlineSubtitleContext(detail, activeTitle, duration)
        val req = buildSubtitlesSearchArgs(
            source = "all",
            query = subCtx.query,
            aliases = subCtx.aliases,
            ctx = subCtx,
            sessionId = subtitleSessionId,
        )
        val res = runCatching { app.call("subtitles.suggestZh", req).obj() }.getOrNull() ?: return@LaunchedEffect
        if (res.bool("found")) {
            suggestedSubHit = parseSubtitleHit(res["hit"].obj())
        }
    }

    // OSD 自动收起 5000ms（面板开着 / 暂停 / 倍速菜单展开时不收）
    LaunchedEffect(osd, panel, paused, speedMenuOpen) {
        if (!osd || panel != null || paused || speedMenuOpen) return@LaunchedEffect
        delay(OSD_HIDE_MS)
        osd = false
    }

    // 面板打开或 OSD 隐藏时自动收起右侧倍速展开菜单
    LaunchedEffect(panel, osd) {
        if (panel != null || !osd) speedMenuOpen = false
    }

    // 锁屏按钮在 3.5 秒后自动淡出，点屏幕再次呼出
    LaunchedEffect(locked, lockButtonVisible) {
        if (!locked || !lockButtonVisible) return@LaunchedEffect
        delay(3500)
        lockButtonVisible = false
    }

    // 进度上报:播放中每 10s 一次
    LaunchedEffect(activeItemId) {
        while (true) {
            delay(10_000)
            if (!paused && position > 0) runCatching {
                app.call("emby.reportProgress", args("pos" to position, "paused" to paused))
            }
        }
    }
    DisposableEffect(route.itemId) {
        onDispose {
            app.wantsPip = false
            Libass.reset()
            app.bg.launch {
                runCatching {
                    val p = if (duration > 0 && position >= duration - 2) duration else position
                    app.call("player.stopPlayback", args("pos" to p))
                }
            }
        }
    }

    // 最新状态快照供手势与同看同步读取，避免因高频变化重启 pointerInput / 读到旧值
    val latestPosition by rememberUpdatedState(position)
    val latestDuration by rememberUpdatedState(duration)
    val latestPaused by rememberUpdatedState(paused)
    val latestSpeed by rememberUpdatedState(speed)
    val latestWpConnected by rememberUpdatedState(wpConnected)
    val latestWpIsHost by rememberUpdatedState(wpIsHost)
    val latestWpRevision by rememberUpdatedState(wpRevision)
    val latestRingSpeedOpen by rememberUpdatedState(ringSpeedOpen)

    fun notifyGuestLockedSeek() {
        val now = System.currentTimeMillis()
        if (now - lastGuestSeekToastMs >= 1500L) {
            lastGuestSeekToastMs = now
            app.toast("当前由房主控制同步进度")
        }
    }

    fun emitHostPlayback(
        posSecs: Double,
        wantPaused: Boolean,
        wantSpeed: Double,
        stateOverride: String? = null,
    ) {
        if (!latestWpConnected || !latestWpIsHost || suppressWpOutbound) return
        val stateStr = stateOverride ?: if (wantPaused) "paused" else "playing"
        val posMs = (posSecs.coerceAtLeast(0.0) * 1000.0).roundToLong().coerceAtMost(604_800_000L)
        val clampedRate = wantSpeed.coerceIn(0.25, 3.0)
        val rev = latestWpRevision
        val payload = buildList<Pair<String, Any>> {
            add("type" to "playback")
            add("state" to stateStr)
            add("position_ms" to posMs)
            add("rate" to clampedRate)
            if (rev > 0L) add("revision" to rev)
        }
        scope.launch {
            runCatching { app.call("uhd.watchPartyControl", args(*payload.toTypedArray())) }
        }
    }

    // 控制分派
    fun doSeek(t: Double, fromSync: Boolean = false) {
        if (!fromSync && latestWpConnected && !latestWpIsHost) {
            notifyGuestLockedSeek()
            return
        }
        val clamped = if (duration > 0) t.coerceIn(0.0, duration) else t.coerceAtLeast(0.0)
        seekEpoch++
        if (exo != null) exo.seekTo((clamped * 1000).toLong())
        else scope.launch { runCatching { app.call("player.seek", args("pos" to clamped)) } }
        if (!fromSync && latestWpConnected && latestWpIsHost) {
            emitHostPlayback(clamped, latestPaused, latestSpeed)
        }
    }
    fun doPause(want: Boolean, fromSync: Boolean = false) {
        if (exo != null) exo.playWhenReady = !want
        else scope.launch { runCatching { app.call("player.setPause", args("paused" to want)) } }
        if (!fromSync && latestWpConnected && latestWpIsHost) {
            emitHostPlayback(latestPosition, want, latestSpeed)
        }
    }
    fun doSpeed(v: Double, fromSync: Boolean = false) {
        if (exo != null) exo.setPlaybackSpeed(v.toFloat())
        else scope.launch { runCatching { app.call("player.setSpeed", args("speed" to v)) } }
        if (!fromSync && latestWpConnected && latestWpIsHost) {
            val now = System.currentTimeMillis()
            if (!latestRingSpeedOpen || now - lastHostSpeedEmitAtMs >= 250L) {
                lastHostSpeedEmitAtMs = now
                emitHostPlayback(latestPosition, latestPaused, v)
            }
        }
    }

    PlayerWatchPartySyncEffects(
        app = app,
        wp = wp,
        wpConnected = wpConnected,
        wpIsHost = wpIsHost,
        wpPhase = wpPhase,
        wpRevision = wpRevision,
        wpSnapshotWallMs = wpSnapshotWallMs,
        everMoved = everMoved,
        paused = paused,
        buffering = buffering,
        ringSpeedOpen = ringSpeedOpen,
        panel = panel,
        latestPosition = { latestPosition },
        latestPaused = { latestPaused },
        latestSpeed = { latestSpeed },
        latestWpRevision = { latestWpRevision },
        onSuppressOutbound = { suppressWpOutbound = it },
        onEmitHostPlayback = { pos, wantPaused, wantSpeed, stateOverride ->
            emitHostPlayback(pos, wantPaused, wantSpeed, stateOverride)
        },
        onSeekFromSync = { doSeek(it, fromSync = true) },
        onPauseFromSync = { doPause(it, fromSync = true) },
        onSpeedFromSync = { rate -> speed = rate; doSpeed(rate, fromSync = true) },
        onCloseWatchPartyPanel = { panel = null },
    )
    fun doVolume(v: Float) {
        if (exo != null) exo.volume = v
        else scope.launch {
            runCatching { app.call("player.setVolume", args("volume" to (v * 100).toInt())) }
        }
    }
    fun showTimedHud(h: GestureHud) {
        timedHud = h
        hudSeq++
    }

    // 注册 PlaybackService 活跃控制回调（ExoPlayer 与 mpv 均可响应媒体控制键与音频焦点变化）
    DisposableEffect(exo) {
        val controller = object : ActivePlaybackController {
            override fun onPlay() = doPause(false)
            override fun onPause() = doPause(true)
            override fun onSeekTo(posSecs: Double) = doSeek(posSecs)
            override fun onStop() = leave()
            override fun onSetVolume(volume01: Float) {
                volume = volume01
                doVolume(volume01)
            }
        }
        PlaybackService.registerController(controller)
        onDispose { PlaybackService.unregisterController(controller) }
    }

    PlayerAutoSkipEffect(
        app = app,
        activeItemId = activeItemId,
        introRange = introRange,
        outroRange = outroRange,
        skipAuto = skipAuto,
        paused = paused,
        wpConnected = wpConnected,
        wpIsHost = wpIsHost,
        nextEpisode = nextEpisode,
        getPosition = { position },
        onSeek = { doSeek(it) },
        onNextEpisode = { next ->
            activeItemId = next.id
            activeTitle = next.name
            scope.launch { startPlayback(next.id) }
        },
    )

    // 插件宿主登记
    DisposableEffect(exo) {
        PluginPlayer.host = object : PluginPlayer.Host {
            override fun openPanel(which: String) {
                panel = PluginPlayer.phoneKind(which, exo != null)
            }
            override fun setOsdVisible(visible: Boolean) { osd = visible }
        }
        onDispose { PluginPlayer.host = null }
    }

    // 返回键四级:倍速展开 / 侧边面板 → OSD → 退出播放
    BackHandler {
        when {
            speedMenuOpen -> speedMenuOpen = false
            panel != null -> panel = null
            osd -> osd = false
            else -> leave()
        }
    }

    // 方向跟随视频比例
    var wantLandscape by remember(route.itemId) {
        mutableStateOf(if (route.ar > 0f) route.ar > 1f else null)
    }
    val turning = turningTo(wantLandscape, portrait)
    var turnGaveUp by remember(route.itemId) { mutableStateOf(false) }
    PlayerOrientationEffect(
        app = app,
        activity = activity,
        routeItemId = route.itemId,
        routeAr = route.ar,
        wantLandscape = wantLandscape,
        turning = turning,
        onDetectedAspect = { landscape, ar -> wantLandscape = landscape; srcAr = ar },
        onTurnGaveUp = { turnGaveUp = true },
    )

    // 常驻网速采样 + 顶部时钟
    var netSpeed by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { sampleNetSpeed { netSpeed = it } }
    var clockTime by remember { mutableStateOf(currentClockText()) }
    LaunchedEffect(Unit) {
        while (true) {
            clockTime = currentClockText()
            delay(15_000)
        }
    }

    // 定时 HUD 自动消失
    LaunchedEffect(hudSeq) {
        if (timedHud != null) {
            delay(900)
            timedHud = null
        }
    }

    // 插件挂载点
    val pluginOverlays = xyz.linplayer.app.ui.plugin.rememberPlayerSurfaces("overlay")
    val pluginPanels = xyz.linplayer.app.ui.plugin.rememberPlayerSurfaces("panel")

    // 最新 UI 状态快照供手势 lambda 读取
    val latestSpeedMenuOpen by rememberUpdatedState(speedMenuOpen)
    val latestOsd by rememberUpdatedState(osd)

    /* ☠☠ 这一层不许有不透明底色: SurfaceView 的画面从窗口下面透上来。 */
    Box(Modifier.fillMaxSize()) {
        // 视频层
        if (exo != null)
            ExoSurface(exo, subOff = subOff, fit = videoFit, hintAr = srcAr, m = Modifier.fillMaxSize())
        else VideoSurface(app.core, Modifier.fillMaxSize())

        // 弹幕层
        val exoClockProvider = remember(exo) { exo?.let { e -> { e.currentPosition / 1000.0 } } }
        if (DanmakuStyle.enabled.value) DanmakuLayer(
            layout = DanmakuStyle.layout.value,
            positionProvider = { position },
            paused = paused,
            speed = if (boost2x) 2.0 else speed,
            modifier = Modifier.fillMaxSize(),
            buffering = buffering,
            seekEpoch = seekEpoch,
            mediaKey = activeItemId,
            clockProvider = exoClockProvider,
        )

        // 插件覆盖层（非交互）
        xyz.linplayer.app.ui.plugin.PlayerOverlays(pluginOverlays, interactive = false)

        // 未出画时的黑幕
        if (!everMoved) PlayerOpeningCurtain(
            app = app,
            openFailed = openFailed,
            buffering = buffering,
            failReason = failReason,
            allowEngineSwitch = route.src == null,
            engine = engine,
            onRetry = {
                failReason = null
                openFailed = false
                playAttempt++
            },
            onSwitchEngine = { nextEngine ->
                failReason = null
                openFailed = false
                engine = nextEngine
                playAttempt++
            },
            onLeave = leave,
        )

        // 手势层：单击 OSD、双击(左-10s / 中暂停 / 右+10s)、长按唤出右侧圆环倍速条并上下滑动调节、lockAxis 三区拖动
        if (!locked) PlayerGestureLayer(
            haptic = haptic,
            activity = activity,
            latestSpeedMenuOpen = { latestSpeedMenuOpen },
            latestOsd = { latestOsd },
            latestDuration = { latestDuration },
            latestPosition = { latestPosition },
            latestPaused = { latestPaused },
            latestSpeed = { latestSpeed },
            latestWpConnected = { latestWpConnected },
            latestWpIsHost = { latestWpIsHost },
            getVolume = { volume },
            getBrightness = { brightness },
            getSpeed = { speed },
            getSeekPreview = { seekPreview },
            onToggleSpeedMenuOff = { speedMenuOpen = false },
            onToggleOsd = { osd = !latestOsd },
            onSeek = { doSeek(it) },
            onPause = { doPause(it) },
            onRingSpeedStart = { speedMenuOpen = false; ringSpeedOpen = true },
            onRingSpeedChange = { next -> speed = next; doSpeed(next) },
            onRingSpeedEnd = { ringSpeedOpen = false },
            onSeekStart = { seekStartPos = it },
            onSeekPreview = { seekPreview = it },
            onNotifyGuestLockedSeek = { notifyGuestLockedSeek() },
            onVolumeChange = { volume = it; doVolume(it) },
            onBrightnessChange = { brightness = it },
            onShowTimedHud = { showTimedHud(it) },
        )

        // 锁屏拦截层：轻点屏幕切换解锁按钮显隐
        if (locked) Box(
            Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { lockButtonVisible = !lockButtonVisible }
            },
        )

        // 插件覆盖层（交互）
        xyz.linplayer.app.ui.plugin.PlayerOverlays(pluginOverlays, interactive = true)

        PlayerStatusOverlays(
            everMoved = everMoved,
            buffering = buffering,
            boost2x = boost2x,
            seekPreview = seekPreview,
            seekStartPos = seekStartPos,
            timedHud = timedHud,
            position = position,
            introRange = introRange,
            outroRange = outroRange,
            skipAuto = skipAuto,
            nextEpisode = nextEpisode,
            locked = locked,
            panel = panel,
            osd = osd,
            onSkipIntro = { doSeek(it) },
            onSkipOutro = { doSeek(it) },
            onNextEpisode = { next ->
                activeItemId = next.id
                activeTitle = next.name
                scope.launch { startPlayback(next.id) }
            },
        )

        PlayerHudAndPanels(
            portrait = portrait,
            netSpeed = netSpeed,
            clockTime = clockTime,
            activeItemId = activeItemId,
            activeTitle = activeTitle,
            position = position,
            seekPreview = seekPreview,
            bufferedPosition = bufferedPosition,
            duration = duration,
            paused = paused,
            speed = speed,
            speedMenuOpen = speedMenuOpen,
            ringSpeedOpen = ringSpeedOpen,
            osd = osd,
            locked = locked,
            lockButtonVisible = lockButtonVisible,
            leaving = leaving,
            turning = turning,
            turnGaveUp = turnGaveUp,
            panel = panel,
            hasEpisodes = hasEpisodes,
            hasPrevEpisode = prevEpisode != null,
            hasNextEpisode = nextEpisode != null,
            exo = exo,
            videoFit = videoFit,
            danmakuEnabled = DanmakuStyle.enabled.value,
            heat = heat,
            introRange = introRange,
            outroRange = outroRange,
            chapterMarkers = chapterMarkers,
            pluginPanels = pluginPanels,
            wpConnected = wpConnected,
            wpMemberCount = wpMemberCount,
            wpBusy = wpIsBusyPhase(wpPhase),
            subtitleSessionId = subtitleSessionId,
            loadedOnlineSubs = loadedOnlineSubs,
            onOnlineSubAttached = { loaded ->
                loadedOnlineSubs = loadedOnlineSubs.filterNot { it.key == loaded.key } + loaded
            },
            onOnlineSubRemoved = { removed ->
                loadedOnlineSubs = loadedOnlineSubs.filterNot { it.key == removed.key }
            },
            onBack = leave,
            onTogglePause = { doPause(!paused) },
            onPrevEpisode = {
                val prev = prevEpisode ?: return@PlayerHudAndPanels
                activeItemId = prev.id
                activeTitle = prev.name
                scope.launch { startPlayback(prev.id) }
            },
            onNextEpisode = {
                val next = nextEpisode ?: return@PlayerHudAndPanels
                activeItemId = next.id
                activeTitle = next.name
                scope.launch { startPlayback(next.id) }
            },
            onScrubPreview = { preview ->
                if (preview != null && latestWpConnected && !latestWpIsHost) {
                    notifyGuestLockedSeek()
                    seekPreview = null
                } else {
                    if (preview != null && seekPreview == null) seekStartPos = position
                    seekPreview = preview
                }
            },
            onSeek = { doSeek(it) },
            onToggleSpeedMenu = { speedMenuOpen = !speedMenuOpen },
            onSpeedChange = { v -> speed = v; doSpeed(v) },
            onDismissSpeedMenu = { speedMenuOpen = false },
            onLock = { locked = true; lockButtonVisible = true; osd = false; speedMenuOpen = false },
            onUnlock = { locked = false; osd = true },
            onShot = {
                scope.launch {
                    val where = Shot.take(ctx, app, activeItemId)
                    if (where != null) app.toast("已截屏 · $where", ToastKind.Ok)
                    else app.toast("这一帧截不下来", ToastKind.Error)
                }
            },
            onOpenPanel = { panel = it },
            onClosePanel = { panel = null },
            onSearchDanmaku = { dmSearch = true },
            onFitChange = { f ->
                videoFit = f
                if (exo == null) scope.launch {
                    runCatching { app.call("player.setAspectRatio", args("ratio" to f.mpvRatio)) }
                }
            },
            onSwitchItem = { targetId, newTitle, mediaSourceId, serverId, resumeSecs ->
                activeItemId = targetId
                if (!newTitle.isNullOrBlank()) activeTitle = newTitle
                scope.launch { startPlayback(targetId, mediaSourceId, serverId, resumeSecs) }
            },
        )

        // 无中文字幕自动提示浮条（非阻塞轻量提示，点击加载或关闭）
        AnimatedVisibility(
            visible = suggestedSubHit != null && everMoved && !locked && panel == null,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .safeDrawingPadding()
                .padding(horizontal = Sp.x16, vertical = if (osd) 84.dp else Sp.x20)
                .widthIn(max = 420.dp),
            enter = fadeIn(lpTween(LpDuration.fast)),
            exit = fadeOut(lpTween(LpDuration.fast)),
        ) {
            suggestedSubHit?.let { hit ->
                OnlineSubSuggestBanner(
                    hit = hit,
                    loading = suggestLoading,
                    onLoad = {
                        if (suggestLoading) return@OnlineSubSuggestBanner
                        suggestLoading = true
                        scope.launch {
                            val res = runCatching {
                                app.call(
                                    "subtitles.download",
                                    args(
                                        "source" to hit.source,
                                        "hit_id" to hit.id,
                                        "session_id" to subtitleSessionId,
                                    ),
                                ).obj()
                            }
                            suggestLoading = false
                            res.onFailure { err ->
                                app.toast(err.message ?: "加载推荐字幕失败", ToastKind.Error)
                            }.onSuccess { obj ->
                                val dl = parseDownloadResult(obj)
                                if (dl.status == "challenge" && dl.challenge != null) {
                                    suggestChallenge = dl.challenge
                                } else if (dl.localPath.isNotBlank()) {
                                    attachSubtitleToPlayer(
                                        app = app,
                                        exo = exo,
                                        localPath = dl.localPath,
                                        title = dl.title.ifBlank { hit.displayHeading },
                                        lang = dl.lang.ifBlank { hit.langLabel.ifBlank { hit.lang } },
                                        source = hit.source,
                                        asSecondary = false,
                                    ).onSuccess { loaded ->
                                        loadedOnlineSubs = loadedOnlineSubs.filterNot { it.key == loaded.key } + loaded
                                        suggestedSubHit = null
                                        app.toast("已加载推荐字幕：${loaded.title}", ToastKind.Ok)
                                    }.onFailure { err ->
                                        app.toast(err.message ?: "挂载字幕失败", ToastKind.Error)
                                    }
                                } else {
                                    app.toast(dl.message.ifBlank { "未能获取字幕文件" }, ToastKind.Error)
                                }
                            }
                        }
                    },
                    onDismiss = { suggestedSubHit = null },
                )
            }
        }

        // 自动提示字幕触发人机验证时弹出统一验证弹窗
        suggestChallenge?.let { ch ->
            OnlineSubChallengeDialog(
                initialChallenge = ch,
                onDismiss = { suggestChallenge = null },
                onVerified = { vr ->
                    val hit = suggestedSubHit
                    suggestChallenge = null
                    if (vr.localPath.isNotBlank()) {
                        scope.launch {
                            attachSubtitleToPlayer(
                                app = app,
                                exo = exo,
                                localPath = vr.localPath,
                                title = vr.title.ifBlank { hit?.displayHeading.orEmpty() },
                                lang = vr.lang.ifBlank { hit?.langLabel.orEmpty() },
                                source = hit?.source.orEmpty(),
                                asSecondary = false,
                            ).onSuccess { loaded ->
                                loadedOnlineSubs = loadedOnlineSubs.filterNot { it.key == loaded.key } + loaded
                                suggestedSubHit = null
                                app.toast("已加载推荐字幕：${loaded.title}", ToastKind.Ok)
                            }.onFailure { err ->
                                app.toast(err.message ?: "挂载字幕失败", ToastKind.Error)
                            }
                        }
                    }
                },
            )
        }

        // 弹幕搜索居中模态弹窗
        if (dmSearch) DanmakuSearchDialog(activeItemId, activeTitle) { dmSearch = false }
    }
}

