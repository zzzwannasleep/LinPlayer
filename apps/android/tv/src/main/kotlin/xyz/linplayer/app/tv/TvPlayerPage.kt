package xyz.linplayer.app.tv

import android.app.Activity
import android.graphics.BitmapFactory
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.core.toJsonObject
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.UiPrefs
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
import xyz.linplayer.app.ui.pages.Version
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.player.DanmakuLayer
import xyz.linplayer.app.ui.player.DanmakuStyle
import xyz.linplayer.app.ui.player.ExoSurface
import xyz.linplayer.app.ui.player.Libass
import xyz.linplayer.app.ui.player.SubStyle
import xyz.linplayer.app.ui.player.VideoFit
import xyz.linplayer.app.ui.player.VideoSurface
import xyz.linplayer.app.ui.player.advancedNaturally
import xyz.linplayer.app.ui.player.failureDiag
import xyz.linplayer.app.ui.player.load
import xyz.linplayer.app.ui.player.loadEmbeddedFonts
import xyz.linplayer.app.ui.player.loadExternalAss
import xyz.linplayer.app.ui.player.rememberExoPlayer
import xyz.linplayer.app.ui.player.sampleNetSpeed
import xyz.linplayer.app.ui.player.startDanmakuFor
import xyz.linplayer.app.ui.plugin.PluginKeys
import xyz.linplayer.app.ui.plugin.rememberPluginKeyTaken

/** OSD 自动收起:进度条层 5 秒,展开版本/选集/季度/杂项抽屉时延长到 12 秒防打断浏览。 */
private const val OsdHideMs = 5000L
private const val DeckHideMs = 12_000L
/** 进度条游标松手多久才真的 seek(§8.3)。 */
private const val SeekCommitMs = 700L
/** 跳过片头按钮停留多久(§8.5)。 */
private const val SkipShowMs = 8000L

/** 遥控器下键逐级展开的播控层栈。 */
internal enum class PlayerDeck(val label: String) {
    PROGRESS("进度"),
    VERSIONS("版本"),
    EPISODES("选集"),
    SEASONS("季度"),
    MISC("杂项"),
}

/** 播放页的全部可变状态。拆成一个对象是为了 OSD / 面板两个文件共用,不是为了复用。 */
internal class PlayerUi {
    var position by mutableDoubleStateOf(0.0)
    var duration by mutableDoubleStateOf(0.0)
    var paused by mutableStateOf(false)
    var buffering by mutableStateOf(true)
    /** ☠ 「时间真的往前走了」才撤黑幕,不是 `position > 0`。 */
    var everMoved by mutableStateOf(false)
    var buffered by mutableDoubleStateOf(0.0)
    var speed by mutableDoubleStateOf(1.0)
    /** -1 = 纯净全屏播放; 0 = 进度条; 1..N = 版本 / 选集 / 季度 / 杂项逐级抽屉。 */
    var deckIndex by mutableIntStateOf(0)
    /** 最近一次切层方向:+1 往下展开,-1 往上收拢,驱动垂直抽屉动效方向。 */
    var lastDeckDir by mutableIntStateOf(1)
    var osd: Boolean
        get() = deckIndex >= 0
        set(v) {
            if (v) {
                if (deckIndex < 0) { lastDeckDir = 1; deckIndex = 0 }
            } else {
                if (deckIndex >= 0) { lastDeckDir = -1; deckIndex = -1 }
            }
        }
    var skipFocused by mutableStateOf(false)
    var failed by mutableStateOf<String?>(null)
    var noVideo by mutableStateOf<String?>(null)
    var netSpeed by mutableStateOf("")
    var title by mutableStateOf("")
    var spec by mutableStateOf("")
    var chapters by mutableStateOf<List<Pair<Double, String>>>(emptyList())
    var intro by mutableStateOf<ClosedFloatingPointRange<Double>?>(null)
    var outro by mutableStateOf<ClosedFloatingPointRange<Double>?>(null)
    var skipAuto by mutableStateOf(false)
    var skipWhat by mutableStateOf<String?>(null)
    var preview by mutableStateOf<Double?>(null)
    var thumb by mutableStateOf<ImageBitmap?>(null)
    var hold by mutableStateOf(false)
    var flash by mutableStateOf<Boolean?>(null)
    var seasonId by mutableStateOf<String?>(null)
    var seriesId by mutableStateOf<String?>(null)
    var episodes by mutableStateOf<List<Item>>(emptyList())
    var seasons by mutableStateOf<List<Season>>(emptyList())
    var browseSeasonId by mutableStateOf<String?>(null)
    var browseEpisodes by mutableStateOf<List<Item>>(emptyList())
    var nextCard by mutableStateOf(false)
    var countdown by mutableIntStateOf(5)
    var tracks by mutableStateOf<List<JsonObject>>(emptyList())
    var exoTrackTick by mutableIntStateOf(0)
    var heat by mutableStateOf<List<Float>>(emptyList())
    var fit by mutableStateOf(VideoFit.Source)
    var versions by mutableStateOf<List<Version>>(emptyList())
    var mediaSourceId by mutableStateOf<String?>(null)
    var skipIntroPref by mutableStateOf<Boolean?>(null)
    var skipOutroPref by mutableStateOf<Boolean?>(null)
    var shaderName by mutableStateOf<String?>(null)
    var lineName by mutableStateOf<String?>(null)
    var onlineSubSessionId by mutableStateOf("")
    var onlineSubs by mutableStateOf<List<LoadedOnlineSub>>(emptyList())
    var suggestedZhHit by mutableStateOf<SubtitleHitUi?>(null)
    var suggestedZhLoading by mutableStateOf(false)
    var itemOriginalTitle by mutableStateOf("")
    var itemFileName by mutableStateOf("")
    var itemLocalPath by mutableStateOf("")
    var itemTmdbId by mutableStateOf("")
    var itemImdbId by mutableStateOf("")
    var itemIsMovie by mutableStateOf(true)
    var itemSeason by mutableIntStateOf(0)
    var itemEpisode by mutableIntStateOf(0)
    var sourceDanmakuInput by mutableStateOf<JsonObject?>(null)
    val hasEpisodes get() = seasonId != null || seriesId != null

    fun onlineSubMediaContext(target: TvRoute.Player): OnlineSubMediaContext {
        val baseTitle = title.substringBefore(" · ").trim().ifBlank { target.title.substringBefore(" · ").trim() }
        val aliases = listOf(baseTitle, itemOriginalTitle, target.title)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
        return OnlineSubMediaContext(
            query = baseTitle.ifBlank { target.title },
            aliases = aliases,
            fileName = itemFileName.ifBlank { target.title },
            localPath = itemLocalPath,
            tmdbId = itemTmdbId,
            imdbId = itemImdbId,
            isMovie = itemIsMovie,
            season = itemSeason,
            episode = itemEpisode,
            durationMs = (duration * 1000.0).toLong().coerceAtLeast(0L),
            sessionId = onlineSubSessionId.ifBlank { "tv-${target.itemId}" },
        )
    }

    /** 当前片源实际可用的层栈:无版本/无分集/无季度时自动跳过对应层,不留空抽屉。 */
    fun decks(): List<PlayerDeck> = buildList {
        add(PlayerDeck.PROGRESS)
        if (versions.isNotEmpty()) add(PlayerDeck.VERSIONS)
        if (hasEpisodes) add(PlayerDeck.EPISODES)
        if (seasons.isNotEmpty()) add(PlayerDeck.SEASONS)
        add(PlayerDeck.MISC)
    }

    val safeDeckIndex: Int
        get() = if (deckIndex < 0) -1 else deckIndex.coerceAtMost(decks().lastIndex)

    val activeDeck: PlayerDeck?
        get() = safeDeckIndex.takeIf { it >= 0 }?.let { decks().getOrNull(it) }

    fun next(cur: String) = episodes.indexOfFirst { it.id == cur }.let { i -> if (i >= 0) episodes.getOrNull(i + 1) else null }
    fun prev(cur: String) = episodes.indexOfFirst { it.id == cur }.let { i -> if (i > 0) episodes.getOrNull(i - 1) else null }
}

internal fun isOk(k: Key) = k == Key.DirectionCenter || k == Key.Enter || k == Key.NumPadEnter || k == Key.ButtonA

/**
 * 播放页(UI_TV.md §8)。
 *
 * ☠ **这一层和它上面的层不许有铺满的不透明底色**:SurfaceView 是在窗口上抠洞透出画面的,
 *   Compose 刷一块不透明背景 = 有声音、没画面、一条错都不报。黑底交给 Activity 的 windowBackground。
 * ☠ **根节点必须可聚焦并持有焦点**:OSD 收起时树上没有别的可聚焦件,不这么做「整屏黑着按什么都没反应」。
 * ★ 换集 / 换版本 / 换内核 / 换线路都在**这一页里**换目标,先等 stopPlayback 回来再起下一个 ——
 *   出栈再入栈的话,旧页的停播和新页的起播在核心层 worker 上并发,停播可能落在起播后面。
 */
@Composable
fun TvPlayerPage(r: TvRoute.Player) {
    val app = LocalApp.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    val overlay = rememberOverlay()
    val mem = LocalFocusMemory.current
    val ui = remember { PlayerUi() }
    var seekEpoch by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        runCatching { coil3.SingletonImageLoader.get(ctx).memoryCache?.clear() }
    }

    /* 壁纸的三个暂停条件之一(D443)。取**页面在不在**而不是插件的
       `player.start` / `player.end`:那两条事件只在核心层的插件运行时里发,过不了 FFI。 */
    DisposableEffect(Unit) {
        xyz.linplayer.app.ui.plugin.WallpaperGate.set(xyz.linplayer.app.ui.plugin.WallpaperGate.PLAYER, true)
        onDispose { xyz.linplayer.app.ui.plugin.WallpaperGate.set(xyz.linplayer.app.ui.plugin.WallpaperGate.PLAYER, false) }
    }
    var target by remember { mutableStateOf(r) }
    var attempt by remember { mutableIntStateOf(0) }
    var autoRetried by remember(target) { mutableStateOf(false) }
    val engine = if (target.localEntry || target.download || target.src != null) "mpv" else target.engine ?: UiPrefs.engine.value
    var subLangPref by remember { mutableStateOf<String?>(null) }
    var subOffPref by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!SubStyle.loaded.value) SubStyle.load(app)
        val p = runCatching { app.call("prefs.getPrefs") }.getOrNull().obj()
        subLangPref = p.str("sub_lang") ?: ""
        subOffPref = p.boolOrNull("sub_enabled") == false
    }
    val exo = rememberExoPlayer(engine == "exo", subLangPref)
    val exoBridge = remember(exo) {
        exo?.let { ExoEventBridge(it) { cmd, payload -> app.core.callJson(cmd, toJsonObject(payload)) } }
    }
    DisposableEffect(exoBridge) {
        val bridge = exoBridge ?: return@DisposableEffect onDispose { }
        bridge.attach(ExoMediaMeta(itemId = target.itemId, title = target.title))
        onDispose { bridge.detach() }
    }
    LaunchedEffect(exoBridge, target.itemId, target.title) {
        exoBridge?.updateMeta(ExoMediaMeta(itemId = target.itemId, title = target.title))
    }
    DisposableEffect(exo) {
        val e = exo ?: return@DisposableEffect onDispose { }
        val l = object : androidx.media3.common.Player.Listener {
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                ui.exoTrackTick++
            }
        }
        e.addListener(l)
        onDispose { e.removeListener(l) }
    }
    val root = remember { FocusRequester() }
    var leaving by remember { mutableStateOf(false) }
    var switching by remember { mutableStateOf(false) }
    val leave: () -> Unit = { if (!leaving) { leaving = true; nav.pop() } }

    var seekCommitJob by remember { mutableStateOf<Job?>(null) }
    fun cancelPreview() {
        seekCommitJob?.cancel()
        seekCommitJob = null
        ui.preview = null
    }

    suspend fun switchTo(next: TvRoute.Player) {
        if (switching) return
        switching = true
        try {
            cancelPreview()
            val prevSessionId = ui.onlineSubSessionId
            ui.tracks = emptyList()
            ui.onlineSubs = emptyList()
            ui.suggestedZhHit = null
            ui.suggestedZhLoading = false
            if (prevSessionId.isNotBlank()) {
                app.bg.launch { callSubtitlesCleanup(app, prevSessionId) }
            }
            runCatching { app.call("player.stopPlayback", args("pos" to ui.position)) }
            overlay.close()
            target = next
        } finally {
            switching = false
        }
    }

    fun doSeek(t: Double) {
        val to = t.coerceIn(0.0, if (ui.duration > 0) ui.duration else Double.MAX_VALUE)
        seekEpoch++
        if (exo != null) exo.seekTo((to * 1000).toLong())
        else scope.launch { runCatching { app.call("player.seek", args("pos" to to)) } }
    }
    fun doPause(want: Boolean) {
        ui.paused = want
        if (exo != null) exo.playWhenReady = !want
        else scope.launch { runCatching { app.call("player.setPause", args("paused" to want)) } }
    }
    fun doSpeed(v: Double) {
        if (exo != null) exo.setPlaybackSpeed(v.toFloat())
        else scope.launch { runCatching { app.call("player.setSpeed", args("speed" to v)) } }
    }

    val ctl = PlayerCtl(::doSeek, ::doPause, ::doSpeed) { scope.launch { switchTo(it) } }

    // ---------------------------------------------------------------- 起播
    LaunchedEffect(target, attempt) {
        ui.everMoved = false; ui.buffering = true; ui.position = 0.0; ui.duration = 0.0
        ui.failed = null; ui.noVideo = null; ui.nextCard = false; ui.skipWhat = null; ui.osd = true
        ui.title = target.title
        ui.onlineSubSessionId = "tv-${target.itemId}-${System.currentTimeMillis()}"
        ui.onlineSubs = emptyList()
        ui.suggestedZhHit = null
        ui.suggestedZhLoading = false
        ui.itemOriginalTitle = ""
        ui.itemFileName = target.title
        ui.itemLocalPath = ""
        ui.itemTmdbId = ""
        ui.itemImdbId = ""
        ui.itemIsMovie = true
        ui.itemSeason = 0
        ui.itemEpisode = 0
        ui.sourceDanmakuInput = null
        Libass.reset()
        runCatching {
            when {
                target.download -> {
                    val r = app.call("player.playLocal", args("id" to target.itemId)).obj()
                    val lp = r.str("local_path") ?: r.str("path") ?: ""
                    if (lp.isNotBlank()) ui.itemLocalPath = lp
                }
                // 数据源:取流、解析、请求头都在核心层(source.playItem)
                target.src != null -> app.call("source.playItem", kotlinx.serialization.json.Json.parseToJsonElement(target.src!!) as kotlinx.serialization.json.JsonObject)
                target.localEntry -> {
                    val r = app.call("source.play", args("entry_id" to target.itemId, "entry_name" to target.title,
                        "resume_secs" to (target.resumeAt ?: 0.0))).obj()
                    val lp = r.str("local_path") ?: r.str("path") ?: ""
                    if (lp.isNotBlank()) ui.itemLocalPath = lp
                    ui.sourceDanmakuInput = r?.get("danmaku_input").obj()
                }
                else -> {
                    // 没按过版本确认就不传 media_source_id(§11.2):否则核心层的版本正则整个被跳过
                    val a = buildMap<String, Any> {
                        put("item_id", target.itemId)
                        put("engine", engine)
                        target.versionId?.let { put("media_source_id", it) }
                        if (target.fromStart) put("from_start", true)
                        target.resumeAt?.let { put("resume_secs", it) }
                    }
                    val res = app.call("player.play", args(*a.toList().toTypedArray())).obj()
                    ui.mediaSourceId = res.str("media_source_id")
                    val url = res.str("play_url")
                    if (exo != null) {
                        if (url.isNullOrBlank()) {
                            ui.failed = "未获取到播放地址"
                        } else {
                            exo.load(url, res.dbl("resume_secs") ?: 0.0, if (subOffPref) null else res?.get("external_subs"))
                            if (!subOffPref) loadExternalAss(app, res?.get("external_subs"))
                            loadEmbeddedFonts(url)
                        }
                    }
                }
            }
        }.onFailure { e ->
            // 可重试的错(服务端 500、网络抖一下)先自己重来一次:多数时候第二次就起来了,不必让用户看失败页
            if (!autoRetried && (e as? CoreException)?.retryable == true) { autoRetried = true; attempt++; return@LaunchedEffect }
            // 第二行写核心层原话(§8.6),给人看的那句在第一行
            ui.failed = e.message ?: "起播失败"
        }
        runCatching { app.call("companion.setNowPlaying", args("title" to target.title)) }
        launch {
            startDanmakuFor(
                app,
                target.itemId,
                fallbackTitle = target.title,
                danmakuInputOverride = ui.sourceDanmakuInput,
            )
        }
    }

    // 剧集上下文、季度列表、规格行、杂项当前值、章节 / 片头片尾
    LaunchedEffect(target.itemId) {
        ui.seasons = emptyList(); ui.browseSeasonId = null; ui.browseEpisodes = emptyList()
        ui.episodes = emptyList(); ui.versions = emptyList(); ui.seasonId = null; ui.seriesId = null
        launch {
            val p = runCatching { app.call("player.getPlaybackPrefs") }.getOrNull().obj()
            ui.skipIntroPref = p?.boolOrNull("skip_intro")
            ui.skipOutroPref = p?.boolOrNull("skip_outro")
        }
        if (exo == null) launch {
            ui.shaderName = runCatching { app.call("player.shaderLevels") }.getOrNull().arr().mapNotNull { it.obj() }
                .firstOrNull { it.bool("selected") }.str("name")
        }
        if (!target.localEntry && !target.download) launch {
            val a = runCatching { app.call("account.listAccounts") }.getOrNull().arr().mapNotNull { it.obj() }.firstOrNull { it.bool("active") }
            val lines = a?.get("lines").arr()
            val idx = a.long("active_line")?.toInt() ?: 0
            ui.lineName = lines.getOrNull(idx).obj()?.str("name")?.takeIf { it.isNotBlank() } ?: if (lines.isEmpty()) "主线路" else "线路 ${idx + 1}"
        }
        if (target.localEntry || target.download) return@LaunchedEffect
        val d = runCatching { app.call("emby.itemDetail", args("item_id" to target.itemId)) }.getOrNull().obj()
        if (d != null) {
            ui.itemOriginalTitle = d.str("original_title").orEmpty()
            ui.itemFileName = d.str("file_name")?.takeIf { it.isNotBlank() }
                ?: d.str("path")?.substringAfterLast('/')?.substringAfterLast('\\')?.takeIf { it.isNotBlank() }
                ?: d.str("name").orEmpty()
            val providers = d["provider_ids"].obj()
            ui.itemTmdbId = d.str("tmdb_id")?.takeIf { it.isNotBlank() }
                ?: providers.str("Tmdb") ?: providers.str("tmdb") ?: ""
            ui.itemImdbId = d.str("imdb_id")?.takeIf { it.isNotBlank() }
                ?: providers.str("Imdb") ?: providers.str("imdb") ?: ""
            ui.itemIsMovie = d.str("type_") != "Episode"
            ui.itemSeason = d.long("season_no")?.toInt() ?: 0
            ui.itemEpisode = d.long("episode_no")?.toInt() ?: 0
            exoBridge?.updateMeta(
                ExoMediaMeta(
                    itemId = target.itemId,
                    title = d.str("name").takeUnless { it.isNullOrBlank() } ?: target.title,
                    seriesName = d.str("series_name").orEmpty(),
                    season = d.long("season_no")?.toInt() ?: 0,
                    episode = d.long("episode_no")?.toInt() ?: 0,
                )
            )
        }
        ui.seasonId = d.str("season_id"); ui.seriesId = d.str("series_id")
        ui.browseSeasonId = ui.seasonId
        if (d.str("type_") == "Episode") {
            ui.title = listOfNotNull(d.str("series_name"),
                d.long("season_no")?.let { s -> d.long("episode_no")?.let { e -> "S${s}E%02d".format(e) } }, d.str("name")).joinToString(" · ")
            (ui.seasonId ?: ui.seriesId)?.let { p ->
                launch {
                    val list = Item.list(runCatching { app.call("emby.seasonEpisodes", args("parent_id" to p, "limit" to 200)) }.getOrNull())
                    ui.episodes = list
                    if (ui.browseSeasonId == ui.seasonId) ui.browseEpisodes = list
                }
            }
            ui.seriesId?.let { s ->
                launch { ui.seasons = seasonsOf(runCatching { app.call("emby.seriesSeasons", args("series_id" to s)) }.getOrNull()) }
            }
        }
        ui.versions = Version.list(runCatching { app.call("emby.itemMedia", args("item_id" to target.itemId)) }.getOrNull())
        val v = ui.versions.firstOrNull { it.id == ui.mediaSourceId } ?: ui.versions.firstOrNull()
        ui.spec = listOfNotNull(v?.let(::resLabel)?.takeIf { it != "—" },
            v?.of("Audio")?.firstOrNull()?.let { a -> listOfNotNull(codecName(a.codec), a.layout).joinToString(" ") }).joinToString(" · ")
    }
    LaunchedEffect(ui.browseSeasonId, ui.episodes) {
        val bid = ui.browseSeasonId
        if (bid == null || bid == ui.seasonId) {
            ui.browseEpisodes = ui.episodes
        } else {
            ui.browseEpisodes = Item.list(
                runCatching { app.call("emby.seasonEpisodes", args("parent_id" to bid, "limit" to 200)) }.getOrNull()
            )
        }
    }
    LaunchedEffect(target.itemId, ui.duration > 0) {
        if (ui.duration <= 0 || target.localEntry || target.download) return@LaunchedEffect
        val c = runCatching { app.call("player.chapterInfo", args("item_id" to target.itemId, "runtime_secs" to ui.duration)) }.getOrNull().obj()
        ui.chapters = c?.get("chapters").arr().mapNotNull { it.obj() }.mapNotNull { o -> o.dbl("start_secs")?.let { it to (o.str("name") ?: "") } }
        fun range(k: String) = c?.get(k).obj()?.let { o -> val s = o.dbl("start"); val e = o.dbl("end"); if (s != null && e != null && e > s) s..e else null }
        ui.intro = range("intro"); ui.outro = range("outro"); ui.skipAuto = c.bool("skip_auto")
    }

    // ---------------------------------------------------------------- 状态来源
    LaunchedEffect(engine, target) {
        if (exo != null) return@LaunchedEffect
        app.core.events.collect { ev ->
            if (ev.name == "player.fileLoaded") {
                launch {
                    val list = runCatching { app.call("player.tracks") }.getOrNull().arr().mapNotNull { it.obj() }
                    if (list.isNotEmpty()) {
                        ui.tracks = list
                        applyPickedTracks(app, target, list)
                    }
                }
                return@collect
            }
            if (ev.name == "player.error") {
                if (!ui.nextCard && ui.failed == null) {
                    val msg = ev.data.obj().str("message")?.takeIf { it.isNotBlank() }
                    ui.failed = msg ?: failureDiag(app)
                }
                return@collect
            }
            if (ev.name != "player.status") return@collect
            val o = ev.data.obj()
            val p = o.dbl("position") ?: 0.0
            if (advancedNaturally(ui.position, p)) ui.everMoved = true
            ui.position = p
            o.dbl("duration")?.takeIf { it > 0 }?.let { ui.duration = it }
            ui.paused = o.bool("paused")
            ui.buffering = o.bool("buffering")
            // ☠ keep-open 下 END_FILE 永远不发,判播完读 eof;**只收尾一次**
            if (o.bool("eof") && !ui.nextCard && ui.failed == null) {
                if (ui.everMoved) onFinished(app, ui, target, scope) { leave() }
                else ui.failed = failureDiag(app)
            }
        }
    }
    LaunchedEffect(exo, target, attempt) {
        val e = exo ?: return@LaunchedEffect
        while (true) {
            val p = e.currentPosition / 1000.0
            if (advancedNaturally(ui.position, p)) ui.everMoved = true
            ui.position = p
            e.duration.takeIf { it > 0 }?.let { ui.duration = it / 1000.0 }
            ui.paused = !e.playWhenReady
            ui.buffering = e.playbackState == androidx.media3.common.Player.STATE_BUFFERING
            e.playerError?.let { err -> ui.failed = "ExoPlayer:" + err.errorCodeName + " " + (err.message ?: ""); return@LaunchedEffect }
            if (e.playbackState == androidx.media3.common.Player.STATE_ENDED && !ui.nextCard) {
                if (ui.everMoved) onFinished(app, ui, target, scope) { leave() } else ui.failed = "ExoPlayer 一帧都没放出来就结束了"
                return@LaunchedEffect
            }
            delay(250)
        }
    }
    // 黑幕兜底:4 秒且不在缓冲 → 撤;12 秒无条件撤(状态事件发不出来时 buffering 停在初值 true)
    LaunchedEffect(target) { delay(4000); if (!ui.buffering) ui.everMoved = true }
    LaunchedEffect(target) { delay(12_000); ui.everMoved = true }
    LaunchedEffect(Unit) { sampleNetSpeed { ui.netSpeed = it } }
    // 缓冲末端只在 OSD 亮着时要:事件里没有这个字段,命令版才有
    LaunchedEffect(ui.osd, exo) {
        while (ui.osd) {
            ui.buffered = if (exo != null) exo.bufferedPosition / 1000.0
            else runCatching { app.call("player.status") }.getOrNull().obj().dbl("buffered") ?: ui.buffered
            delay(1000)
        }
    }
    // 有声音没画面:时间在走,但 vo 没建 / 没解出帧 —— 用 player.opts 分诊,不编原因
    LaunchedEffect(ui.everMoved, target) {
        if (!ui.everMoved || exo != null) return@LaunchedEffect
        delay(6000)
        val o = runCatching { app.call("player.opts") }.getOrNull().obj() ?: return@LaunchedEffect
        if (o.str("current-vo").isNullOrBlank() || (o.str("dwidth")?.toIntOrNull() ?: 0) <= 0) ui.noVideo = failureDiag(app)
    }
    // 轨表**轮询到稳定**:每 700ms 一次,约 11 秒兜底;不在「第一次非空」时就停(音轨先出来、字幕永远进不了面板)
    LaunchedEffect(target) {
        if (exo != null) return@LaunchedEffect
        var stable = 0
        var applied = false
        repeat(16) {
            delay(700)
            val list = runCatching { app.call("player.tracks") }.getOrNull().arr().mapNotNull { it.obj() }
            if (list.size == ui.tracks.size && list.isNotEmpty()) stable++ else stable = 0
            ui.tracks = list
            if (stable >= 2 && !applied) {
                applied = true
                applyPickedTracks(app, target, list)
            }
        }
    }
    // 播放期真实元信息回填（LOCAL-SCRAPER-SPEC.md §7）：每个加载文件异步上报一次，绝不阻塞播放
    val scrapeSource = LocalSourceScrapeState.current
    var reportedMediaInfo by remember(target, attempt) { mutableStateOf(false) }
    LaunchedEffect(target, attempt, exo, ui.duration > 0, ui.tracks.size, ui.exoTrackTick, scrapeSource?.serverId) {
        if (reportedMediaInfo || scrapeSource == null || target.download || target.src != null || ui.duration <= 0) {
            return@LaunchedEffect
        }
        val sid = scrapeSource.serverId
        val itemId = if (target.localEntry) "" else target.itemId
        val fileId = if (target.localEntry) target.itemId else (ui.mediaSourceId ?: "")
        if (exo == null) {
            if (ui.tracks.isEmpty()) return@LaunchedEffect
            reportedMediaInfo = true
            val tracksSnap = ui.tracks
            val durationSnap = ui.duration
            app.bg.launch {
                runCatching {
                    val opts = runCatching { app.call("player.opts") }.getOrNull().obj()
                    val vTrack = tracksSnap.firstOrNull { it.str("type") == "video" && it.bool("selected") }
                        ?: tracksSnap.firstOrNull { it.str("type") == "video" }
                    val w = opts.str("dwidth")?.toLongOrNull() ?: vTrack.long("demux-w") ?: 0L
                    val h = opts.str("dheight")?.toLongOrNull() ?: vTrack.long("demux-h") ?: 0L
                    val vCodec = opts.str("video-codec")?.takeIf { it.isNotBlank() } ?: vTrack.str("codec").orEmpty()
                    val gamma = opts.str("video-params/gamma")?.lowercase().orEmpty()
                    val vRange = when {
                        vCodec.lowercase().contains("dvhe") || vCodec.lowercase().contains("dovi") -> "DV"
                        gamma.contains("pq") || gamma.contains("st2084") -> "HDR10"
                        gamma.contains("hlg") -> "HLG"
                        else -> "SDR"
                    }
                    val bitrate = opts.str("video-bitrate")?.toDoubleOrNull()?.toLong() ?: 0L
                    val container = opts.str("file-format").orEmpty()
                    val audioArr = kotlinx.serialization.json.JsonArray(
                        tracksSnap.filter { it.str("type") == "audio" }.mapIndexed { idx, tr ->
                            JsonObject(buildMap {
                                put("index", kotlinx.serialization.json.JsonPrimitive((tr.long("id") ?: (idx + 1).toLong()).toInt()))
                                put("codec", kotlinx.serialization.json.JsonPrimitive(tr.str("codec").orEmpty()))
                                tr.str("lang")?.takeIf { it.isNotBlank() }?.let { put("language", kotlinx.serialization.json.JsonPrimitive(it)) }
                                tr.str("title")?.takeIf { it.isNotBlank() }?.let { put("title", kotlinx.serialization.json.JsonPrimitive(it)) }
                                tr.long("demux-channel-count")?.takeIf { it > 0 }?.let { put("channels", kotlinx.serialization.json.JsonPrimitive(it.toInt())) }
                            })
                        },
                    )
                    val subArr = kotlinx.serialization.json.JsonArray(
                        tracksSnap.filter { it.str("type") == "sub" }.mapIndexed { idx, tr ->
                            JsonObject(buildMap {
                                put("index", kotlinx.serialization.json.JsonPrimitive((tr.long("id") ?: (idx + 1).toLong()).toInt()))
                                put("codec", kotlinx.serialization.json.JsonPrimitive(tr.str("codec").orEmpty()))
                                tr.str("lang")?.takeIf { it.isNotBlank() }?.let { put("language", kotlinx.serialization.json.JsonPrimitive(it)) }
                                tr.str("title")?.takeIf { it.isNotBlank() }?.let { put("title", kotlinx.serialization.json.JsonPrimitive(it)) }
                            })
                        },
                    )
                    val payload = JsonObject(mapOf(
                        "server_id" to kotlinx.serialization.json.JsonPrimitive(sid),
                        "item_id" to kotlinx.serialization.json.JsonPrimitive(itemId),
                        "file_id" to kotlinx.serialization.json.JsonPrimitive(fileId),
                        "duration_secs" to kotlinx.serialization.json.JsonPrimitive(durationSnap),
                        "video_width" to kotlinx.serialization.json.JsonPrimitive(w),
                        "video_height" to kotlinx.serialization.json.JsonPrimitive(h),
                        "video_codec" to kotlinx.serialization.json.JsonPrimitive(vCodec),
                        "video_range" to kotlinx.serialization.json.JsonPrimitive(vRange),
                        "bitrate" to kotlinx.serialization.json.JsonPrimitive(bitrate),
                        "container" to kotlinx.serialization.json.JsonPrimitive(container),
                        "audio_tracks" to audioArr,
                        "sub_tracks" to subArr,
                    ))
                    app.call("localmedia.reportMediaInfo", payload)
                }
            }
        } else {
            val vf = exo.videoFormat
            val groups = exo.currentTracks.groups
            if (vf == null && groups.isEmpty()) return@LaunchedEffect
            reportedMediaInfo = true
            val durationSnap = ui.duration
            val w = (vf?.width ?: 0).coerceAtLeast(0).toLong()
            val h = (vf?.height ?: 0).coerceAtLeast(0).toLong()
            val vCodec = vf?.codecs?.takeIf { it.isNotBlank() } ?: vf?.sampleMimeType.orEmpty()
            val vRange = when (vf?.colorInfo?.colorTransfer) {
                androidx.media3.common.C.COLOR_TRANSFER_ST2084 -> "HDR10"
                androidx.media3.common.C.COLOR_TRANSFER_HLG -> "HLG"
                else -> if (vCodec.lowercase().contains("dvhe") || vCodec.lowercase().contains("dvh1")) "DV" else "SDR"
            }
            val bitrate = (vf?.bitrate ?: 0).coerceAtLeast(0).toLong()
            val container = vf?.containerMimeType.orEmpty()
            val audioList = mutableListOf<JsonObject>()
            val subList = mutableListOf<JsonObject>()
            groups.forEach { g ->
                for (i in 0 until g.length) {
                    val f = g.getTrackFormat(i)
                    when (g.type) {
                        androidx.media3.common.C.TRACK_TYPE_AUDIO -> audioList += JsonObject(buildMap {
                            put("index", kotlinx.serialization.json.JsonPrimitive(audioList.size + 1))
                            put("codec", kotlinx.serialization.json.JsonPrimitive(f.codecs ?: f.sampleMimeType.orEmpty()))
                            f.language?.takeIf { it.isNotBlank() }?.let { put("language", kotlinx.serialization.json.JsonPrimitive(it)) }
                            f.label?.takeIf { it.isNotBlank() }?.let { put("title", kotlinx.serialization.json.JsonPrimitive(it)) }
                            if (f.channelCount > 0) put("channels", kotlinx.serialization.json.JsonPrimitive(f.channelCount))
                        })
                        androidx.media3.common.C.TRACK_TYPE_TEXT -> subList += JsonObject(buildMap {
                            put("index", kotlinx.serialization.json.JsonPrimitive(subList.size + 1))
                            put("codec", kotlinx.serialization.json.JsonPrimitive(f.codecs ?: f.sampleMimeType.orEmpty()))
                            f.language?.takeIf { it.isNotBlank() }?.let { put("language", kotlinx.serialization.json.JsonPrimitive(it)) }
                            f.label?.takeIf { it.isNotBlank() }?.let { put("title", kotlinx.serialization.json.JsonPrimitive(it)) }
                        })
                    }
                }
            }
            val payload = JsonObject(mapOf(
                "server_id" to kotlinx.serialization.json.JsonPrimitive(sid),
                "item_id" to kotlinx.serialization.json.JsonPrimitive(itemId),
                "file_id" to kotlinx.serialization.json.JsonPrimitive(fileId),
                "duration_secs" to kotlinx.serialization.json.JsonPrimitive(durationSnap),
                "video_width" to kotlinx.serialization.json.JsonPrimitive(w),
                "video_height" to kotlinx.serialization.json.JsonPrimitive(h),
                "video_codec" to kotlinx.serialization.json.JsonPrimitive(vCodec),
                "video_range" to kotlinx.serialization.json.JsonPrimitive(vRange),
                "bitrate" to kotlinx.serialization.json.JsonPrimitive(bitrate),
                "container" to kotlinx.serialization.json.JsonPrimitive(container),
                "audio_tracks" to kotlinx.serialization.json.JsonArray(audioList),
                "sub_tracks" to kotlinx.serialization.json.JsonArray(subList),
            ))
            app.bg.launch { runCatching { app.call("localmedia.reportMediaInfo", payload) } }
        }
    }
    // 无中文字幕时静默自动匹配推荐字幕（auto_suggest_zh，换集自动取消）
    var suggestChecked by remember(target) { mutableStateOf(false) }
    LaunchedEffect(target, ui.everMoved, ui.tracks.size, ui.exoTrackTick) {
        if (suggestChecked || !ui.everMoved) return@LaunchedEffect
        if (exo == null && ui.tracks.isEmpty()) return@LaunchedEffect
        delay(2200)
        if (suggestChecked) return@LaunchedEffect
        suggestChecked = true
        val cfg = runCatching { callSubtitlesGetConfig(app) }.getOrNull() ?: return@LaunchedEffect
        if (!cfg.autoSuggestZh) return@LaunchedEffect
        if (hasChineseSubtitleTrack(ui.tracks, exo)) return@LaunchedEffect
        val suggested = runCatching {
            callSubtitlesSuggestZh(app, ui.onlineSubMediaContext(target))
        }.getOrNull() ?: return@LaunchedEffect
        if (suggested.found && suggested.hit != null && ui.onlineSubs.isEmpty()) {
            ui.suggestedZhHit = suggested.hit
        }
    }

    fun acceptSuggestedZh() {
        val hit = ui.suggestedZhHit ?: return
        if (ui.suggestedZhLoading) return
        ui.suggestedZhLoading = true
        val sid = ui.onlineSubSessionId
        scope.launch {
            runCatching { callSubtitlesDownload(app, hit.source, hit.id, sid) }
                .onSuccess { dl ->
                    ui.suggestedZhLoading = false
                    if (dl.localPath.isNotBlank()) {
                        val mounted = runCatching {
                            mountOnlineSubtitle(
                                app = app,
                                ui = ui,
                                exo = exo,
                                localPath = dl.localPath,
                                title = dl.title.ifBlank { hit.displayTitle },
                                ext = dl.ext.ifBlank { hit.ext },
                                secondary = false,
                            )
                        }.onFailure { app.report(it) }.getOrNull()
                        ui.suggestedZhHit = null
                        if (mounted != null) {
                            app.toast("已加载匹配中文字幕：${mounted.title}", xyz.linplayer.app.data.ToastKind.Ok)
                        }
                    } else {
                        ui.suggestedZhHit = null
                        app.toast(dl.message.ifBlank { "加载匹配字幕失败" }, xyz.linplayer.app.data.ToastKind.Error)
                    }
                }
                .onFailure { err ->
                    ui.suggestedZhLoading = false
                    ui.suggestedZhHit = null
                    app.report(err)
                }
        }
    }

    // 进度上报:播放中每 10s 一次
    LaunchedEffect(target) {
        if (target.localEntry || target.download) return@LaunchedEffect
        while (true) {
            delay(10_000)
            if (!ui.paused && ui.position > 0) runCatching {
                app.call("emby.reportProgress", args("pos" to ui.position, "paused" to ui.paused))
            }
        }
    }
    // 弹幕密度热力图:跟着弹幕开关、热力图开关、排版和时长走,静态拉取不轮询
    LaunchedEffect(DanmakuStyle.enabled.value, DanmakuStyle.heatmap.value, DanmakuStyle.layout.value, ui.duration) {
        ui.heat = if (!DanmakuStyle.enabled.value || !DanmakuStyle.heatmap.value || ui.duration <= 0) emptyList()
        else runCatching {
            app.call("player.danmakuHeatmap", args("buckets" to 120, "duration" to ui.duration))
        }.getOrNull().arr().mapNotNull {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content?.toFloatOrNull()
        }
    }
    // 跳过片头 / 片尾:每片各跳一次;倒回去看片头不许被再踹走
    // 用 snapshotFlow 订阅秒级进度,彻底避免 ui.position 进入根作用域导致 4Hz 整页重组
    var skippedIntro by remember(target) { mutableStateOf(false) }
    var skippedOutro by remember(target) { mutableStateOf(false) }
    LaunchedEffect(target, ui.intro, ui.outro) {
        val intro = ui.intro
        val outro = ui.outro
        if (intro == null && outro == null) return@LaunchedEffect
        snapshotFlow { ui.position.toLong() }
            .distinctUntilChanged()
            .collect {
                val p = ui.position
                when {
                    intro != null && !skippedIntro && p >= intro.start && p < intro.endInclusive - 1 -> {
                        skippedIntro = true
                        if (ui.skipAuto) {
                            doSeek(intro.endInclusive)
                            app.toast("已跳过片头")
                        } else {
                            ui.skipWhat = "intro"
                            launch { delay(SkipShowMs); if (ui.skipWhat == "intro") ui.skipWhat = null }
                        }
                    }
                    // 片尾只在后面还有内容时才跳【继承 PC A-18】:片尾就是片子最后一段时,跳过去等于直接播完
                    outro != null && !skippedOutro && p >= outro.start && p < outro.endInclusive - 1 &&
                        (outro.endInclusive < ui.duration - 2 || ui.next(target.itemId) != null) -> {
                        skippedOutro = true
                        if (ui.skipAuto) {
                            skipOutro(ui, target) { doSeek(it) }
                        } else {
                            ui.skipWhat = "outro"
                            launch { delay(SkipShowMs); if (ui.skipWhat == "outro") ui.skipWhat = null }
                        }
                    }
                }
            }
    }
    // 下一集卡的倒计时。「自动播放下一集」关着:照样出卡,但没有倒计时、不自动播
    LaunchedEffect(ui.nextCard) {
        if (!ui.nextCard || !UiPrefs.tvAutoNext.value) return@LaunchedEffect
        ui.countdown = 5
        while (ui.countdown > 0) { delay(1000); ui.countdown-- }
        ui.next(target.itemId)?.let { n -> switchTo(TvRoute.Player(n.id, cardTitleOf(n))) }
    }

    // ---------------------------------------------------------------- OSD 显隐、层栈焦点与预览防抖
    var poke by remember { mutableIntStateOf(0) }
    LaunchedEffect(ui.skipWhat) {
        if (ui.skipWhat == null && ui.skipFocused) {
            ui.skipFocused = false
            if (ui.osd) mem.requesters["osd.bar"]?.let { runCatching { it.requestFocus() } }
        }
    }
    fun commitPreviewNow() {
        seekCommitJob?.cancel()
        seekCommitJob = null
        val t = ui.preview ?: return
        ui.preview = null
        doSeek(t)
    }
    fun stepPreview(right: Boolean, repeatCount: Int) {
        val d = ui.duration
        if (d <= 0) return
        seekCommitJob?.cancel()
        val step = when {
            repeatCount < 3 -> UiPrefs.tvSeekStep.value.toDouble()
            repeatCount < 10 -> 30.0
            repeatCount < 20 -> 60.0
            else -> 300.0
        }
        ui.preview = ((ui.preview ?: ui.position) + if (right) step else -step).coerceIn(0.0, d)
    }
    fun armPreviewCommit() {
        if (ui.preview == null) return
        seekCommitJob?.cancel()
        seekCommitJob = scope.launch {
            delay(SeekCommitMs)
            val t = ui.preview
            ui.preview = null
            if (t != null) doSeek(t)
        }
    }

    LaunchedEffect(ui.deckIndex, overlay.isOpen, ui.paused, ui.preview != null, poke) {
        if (!ui.osd || overlay.isOpen || ui.paused || ui.preview != null) return@LaunchedEffect
        delay(if (ui.safeDeckIndex == 0) OsdHideMs else DeckHideMs)
        ui.lastDeckDir = -1
        ui.deckIndex = -1
    }
    var fromPanel by remember { mutableStateOf(false) }
    var hasRootFocus by remember { mutableStateOf(false) }
    LaunchedEffect(overlay.isOpen) { if (overlay.isOpen) fromPanel = true }
    LaunchedEffect(ui.safeDeckIndex) { if (!overlay.isOpen) fromPanel = false }
    val activeDeck = ui.activeDeck
    LaunchedEffect(
        ui.safeDeckIndex,
        activeDeck,
        overlay.isOpen,
        ui.nextCard,
        ui.failed,
        ui.browseSeasonId,
        ui.versions.size,
        ui.browseEpisodes.size,
        ui.browseEpisodes.firstOrNull()?.id,
        ui.seasons.size,
        hasRootFocus,
    ) {
        if (overlay.isOpen || ui.failed != null) return@LaunchedEffect
        fun want(k: String) = mem.requesters[k]?.let { fr -> runCatching { fr.requestFocus() }.getOrDefault(false) } ?: false
        repeat(12) {
            withFrameNanos { }
            val ok = when {
                ui.nextCard -> want("next.card")
                !ui.osd -> runCatching { root.requestFocus() }.getOrDefault(false)
                fromPanel -> {
                    fromPanel = false
                    mem.restore() || when (activeDeck) {
                        PlayerDeck.PROGRESS -> want("osd.bar")
                        PlayerDeck.VERSIONS -> want("deck.ver.cur") || want("deck.ver.0")
                        PlayerDeck.EPISODES -> want("deck.ep.cur") || want("deck.ep.0")
                        PlayerDeck.SEASONS -> want("deck.season.cur") || want("deck.season.0")
                        PlayerDeck.MISC -> want("deck.misc.0")
                        else -> want("osd.bar")
                    }
                }
                activeDeck == PlayerDeck.PROGRESS -> want("osd.bar")
                activeDeck == PlayerDeck.VERSIONS -> want("deck.ver.cur") || want("deck.ver.0")
                activeDeck == PlayerDeck.EPISODES -> want("deck.ep.cur") || want("deck.ep.0")
                activeDeck == PlayerDeck.SEASONS -> want("deck.season.cur") || want("deck.season.0")
                activeDeck == PlayerDeck.MISC -> want("deck.misc.0")
                else -> want("osd.bar")
            }
            if (ok) { fromPanel = false; return@LaunchedEffect }
        }
        if (!hasRootFocus) runCatching { root.requestFocus() }
    }
    // 预览游标的缩略图:没有本地字节时核心层回 available=false,只显示时间
    LaunchedEffect(ui.preview?.let { (it / 5).toLong() }) {
        val p = ui.preview ?: run { ui.thumb = null; return@LaunchedEffect }
        if (exo != null) return@LaunchedEffect
        delay(250)
        val o = runCatching { app.call("player.thumbnail", args("position" to p)) }.getOrNull().obj()
        ui.thumb = if (o.bool("available")) o.str("jpeg")?.let { b64 ->
            runCatching {
                val bytes = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        } else null
    }

    DisposableEffect(ui.paused) {
        val w = activity?.window
        if (!ui.paused) w?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else w?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { w?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    // 主页键离开应用 → 暂停 + 落库 + 停止(TV 不做后台播放)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) { doPause(true); leave() } }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    DisposableEffect(Unit) {
        onDispose {
            cancelPreview()
            Libass.reset()
            // ★ 收尾走 app.bg:页面的协程作用域正被取消,挂在它上面的上报一件都不跑。**落库失败也要离页**
            val pos = if (ui.duration > 0 && ui.position >= ui.duration - 2) ui.duration else ui.position
            val sid = ui.onlineSubSessionId
            app.bg.launch {
                if (sid.isNotBlank()) callSubtitlesCleanup(app, sid)
                runCatching { app.call("player.stopPlayback", args("pos" to pos)) }
                runCatching { app.call("companion.setNowPlaying", args("title" to "")) }
            }
        }
    }

    // ---------------------------------------------------------------- 返回键(§4.4 播放页那一列)
    // 初值不能是 0:开机两秒内 uptime 本身就小于 2000,第一下返回会被当成「再按一次」
    var backArmedAt by remember { mutableStateOf(Long.MIN_VALUE / 2) }
    fun handleBack() {
        val now = android.os.SystemClock.uptimeMillis()
        when {
            ui.preview != null -> cancelPreview()
            ui.suggestedZhHit != null && !ui.osd -> {
                ui.suggestedZhHit = null
            }
            ui.osd -> {
                ui.lastDeckDir = -1
                ui.deckIndex = -1
                backArmedAt = Long.MIN_VALUE / 2
            }
            now - backArmedAt < 2000 -> leave()
            else -> {
                backArmedAt = now
                app.toast("再按一次返回退出播放")
            }
        }
    }
    BackHandler(enabled = ui.nextCard || ui.failed != null) { leave() }
    BackHandler(enabled = !ui.nextCard && ui.failed == null) { handleBack() }

    /* 插件的 `player.openPanel` / `setOsdVisible`(D67 D162)。和手机端同一个 host 口子,
       翻的是 TV 自己那套面板名 —— 两端面板不是一套,合成一套只会两边都错。 */
    DisposableEffect(exo, target.itemId) {
        PluginPlayer.host = object : PluginPlayer.Host {
            override fun openPanel(which: String) {
                val kind = PluginPlayer.tvKind(which)
                ui.osd = true
                openPanel(kind, app, nav, scope, overlay, ui, target, engine, exo, ctl)
            }
            override fun setOsdVisible(visible: Boolean) { ui.osd = visible }
        }
        onDispose { PluginPlayer.host = null }
    }

    // ---------------------------------------------------------------- 遥控器与键盘按键:下键逐级展开层栈
    var holdJob by remember { mutableStateOf<Job?>(null) }
    fun togglePauseWithFeedback(want: Boolean = !ui.paused) {
        doPause(want)
        if (!ui.osd) {
            if (want) {
                ui.lastDeckDir = 1
                ui.deckIndex = 0
            } else {
                scope.launch { ui.flash = true; delay(600); ui.flash = null }
            }
        }
    }
    fun defaultKey(e: KeyEvent): Boolean {
        poke++
        val down = e.type == KeyEventType.KeyDown
        val isRepeat = e.nativeKeyEvent.repeatCount > 0
        when (e.key) {
            Key.MediaPlayPause, Key.MediaPlay, Key.MediaPause -> {
                if (down && !isRepeat) {
                    val want = when (e.key) {
                        Key.MediaPlay -> false
                        Key.MediaPause -> true
                        else -> !ui.paused
                    }
                    togglePauseWithFeedback(want)
                }
                return true
            }
            Key.MediaFastForward -> { if (down) doSeek(ui.position + UiPrefs.tvSeekStep.value); return true }
            Key.MediaRewind -> { if (down) doSeek(ui.position - UiPrefs.tvSeekStep.value); return true }
            Key.MediaNext -> { if (down && !isRepeat) ui.next(target.itemId)?.let { n -> scope.launch { switchTo(TvRoute.Player(n.id, cardTitleOf(n))) } }; return true }
            Key.MediaPrevious -> { if (down && !isRepeat) ui.prev(target.itemId)?.let { n -> scope.launch { switchTo(TvRoute.Player(n.id, cardTitleOf(n))) } }; return true }
            Key.MediaStop -> { if (down && !isRepeat) leave(); return true }
        }
        if (overlay.isOpen || ui.nextCard || ui.failed != null) return false

        // 键盘快捷键:空格 / P / K 随时暂停播放,J / L 快捷步进,Esc 等同返回
        when (e.key) {
            Key.Spacebar, Key.P, Key.K -> {
                if (down && !isRepeat) togglePauseWithFeedback()
                return true
            }
            Key.J -> {
                if (down) {
                    if (!ui.osd) { ui.lastDeckDir = 1; ui.deckIndex = 0 }
                    stepPreview(false, e.nativeKeyEvent.repeatCount)
                } else armPreviewCommit()
                return true
            }
            Key.L -> {
                if (down) {
                    if (!ui.osd) { ui.lastDeckDir = 1; ui.deckIndex = 0 }
                    stepPreview(true, e.nativeKeyEvent.repeatCount)
                } else armPreviewCommit()
                return true
            }
            Key.Escape -> {
                if (!down) handleBack()
                return true
            }
        }

        val decks = ui.decks()
        val curIdx = ui.safeDeckIndex

        if (e.key == Key.Menu || e.key == Key.M) {
            if (!down) {
                cancelPreview()
                val miscIdx = decks.indexOf(PlayerDeck.MISC).coerceAtLeast(0)
                if (curIdx == miscIdx) {
                    openPanel("more", app, nav, scope, overlay, ui, target, engine, exo, ctl)
                } else {
                    ui.lastDeckDir = 1
                    ui.deckIndex = miscIdx
                }
            }
            return true
        }

        // ---- 1. 纯净全屏播放态 (deckIndex == -1) ----
        if (curIdx < 0) {
            if (isOk(e.key)) {
                if (down && e.nativeKeyEvent.repeatCount == 0) {
                    holdJob = scope.launch {
                        delay(600)
                        ui.hold = true
                        doSpeed(UiPrefs.tvHoldSpeed.value)
                    }
                }
                if (down) return true
                holdJob?.cancel()
                if (ui.hold) { ui.hold = false; doSpeed(ui.speed); return true }
                if (ui.skipWhat != null) {
                    skipNow(ui, target, ::doSeek)
                } else if (ui.suggestedZhHit != null) {
                    acceptSuggestedZh()
                } else {
                    val wantPause = !ui.paused
                    doPause(wantPause)
                    if (wantPause) {
                        ui.lastDeckDir = 1
                        ui.deckIndex = 0
                    } else {
                        scope.launch { ui.flash = true; delay(600); ui.flash = null }
                    }
                }
                return true
            }
            return when (e.key) {
                Key.DirectionDown -> {
                    if (down) { ui.lastDeckDir = 1; ui.deckIndex = 0 }
                    true
                }
                Key.DirectionUp -> {
                    if (down) {
                        if (ui.skipWhat != null) skipNow(ui, target, ::doSeek)
                        else { ui.lastDeckDir = 1; ui.deckIndex = 0 }
                    }
                    true
                }
                Key.DirectionLeft, Key.DirectionRight -> {
                    if (down) {
                        ui.lastDeckDir = 1
                        ui.deckIndex = 0
                        stepPreview(e.key == Key.DirectionRight, e.nativeKeyEvent.repeatCount)
                    } else {
                        armPreviewCommit()
                    }
                    true
                }
                else -> false
            }
        }

        // ---- 2. 进度条层 (deckIndex == 0) ----
        if (curIdx == 0) {
            if (isOk(e.key)) {
                if (ui.skipFocused) return false
                if (down && e.nativeKeyEvent.repeatCount == 0) {
                    holdJob = scope.launch {
                        delay(600)
                        ui.hold = true
                        doSpeed(UiPrefs.tvHoldSpeed.value)
                    }
                }
                if (down) return true
                holdJob?.cancel()
                if (ui.hold) { ui.hold = false; doSpeed(ui.speed); return true }
                if (ui.preview != null) {
                    commitPreviewNow()
                } else {
                    doPause(!ui.paused)
                }
                return true
            }
            return when (e.key) {
                Key.DirectionDown -> {
                    if (down) {
                        if (ui.skipFocused) {
                            mem.requesters["osd.bar"]?.let { runCatching { it.requestFocus() } }
                        } else {
                            cancelPreview()
                            if (decks.size > 1) {
                                ui.lastDeckDir = 1
                                ui.deckIndex = 1
                            }
                        }
                    }
                    true
                }
                Key.DirectionUp -> {
                    if (down) {
                        if (ui.skipWhat != null && !ui.skipFocused) {
                            mem.requesters["osd.skip"]?.let { runCatching { it.requestFocus() } }
                        } else {
                            cancelPreview()
                            ui.lastDeckDir = -1
                            ui.deckIndex = -1
                        }
                    }
                    true
                }
                Key.DirectionLeft, Key.DirectionRight -> {
                    if (ui.skipFocused) return false
                    if (down) stepPreview(e.key == Key.DirectionRight, e.nativeKeyEvent.repeatCount)
                    else armPreviewCommit()
                    true
                }
                else -> false
            }
        }

        // ---- 3. 逐级抽屉层 (deckIndex >= 1: 版本 / 选集 / 季度 / 杂项) ----
        return when (e.key) {
            Key.DirectionDown -> {
                if (down && curIdx < decks.lastIndex) {
                    ui.lastDeckDir = 1
                    ui.deckIndex = curIdx + 1
                }
                true
            }
            Key.DirectionUp -> {
                if (down) {
                    ui.lastDeckDir = -1
                    ui.deckIndex = (curIdx - 1).coerceAtLeast(0)
                }
                true
            }
            else -> false
        }
    }

    /* 插件覆盖层开着时这一下键先归插件(D563)。没开着就一句都不问 —— 判断在
       PluginKeys.gate 里,遥控器上每按一下都要过它。 */
    val taken = rememberPluginKeyTaken()
    fun onKey(e: KeyEvent): Boolean = PluginKeys.gate(app, scope, taken, e, ::defaultKey)

    // 插件的两个挂载点(SPEC 9.5)。拉不到是空表,播放页照放
    val pluginOverlays = xyz.linplayer.app.ui.plugin.rememberPlayerSurfaces("overlay")
    val pluginPanels = xyz.linplayer.app.ui.plugin.rememberPlayerSurfaces("panel")

    Box(
        Modifier
            .fillMaxSize()
            .onFocusChanged { hasRootFocus = it.hasFocus }
            .onPreviewKeyEvent(::onKey)
            .testTag("player.root")
            .focusRequester(root)
            .focusable()
    ) {
        if (exo != null) ExoSurface(exo, subOff = subOffPref, fit = ui.fit, m = Modifier.fillMaxSize())
        else VideoSurface(app.core, Modifier.fillMaxSize())
        val exoClockProvider = remember(exo) { exo?.let { e -> { e.currentPosition / 1000.0 } } }
        if (DanmakuStyle.enabled.value) DanmakuLayer(
            layout = DanmakuStyle.layout.value,
            positionProvider = { ui.position },
            paused = ui.paused,
            speed = if (ui.hold) UiPrefs.tvHoldSpeed.value else ui.speed,
            modifier = Modifier.fillMaxSize(),
            buffering = ui.buffering,
            seekEpoch = seekEpoch,
            mediaKey = target.itemId,
            clockProvider = exoClockProvider,
            maxOnScreen = 60,
        )

        /* 插件覆盖层。摆在 OSD **之前**:盖住控制条等于把暂停和进度条一起弄没,
           接管控制条是 `osd[]` 贡献点的事。不声明 interactive 的那批连焦点都进不去。 */
        xyz.linplayer.app.ui.plugin.PlayerOverlays(pluginOverlays, interactive = false)
        xyz.linplayer.app.ui.plugin.PlayerOverlays(pluginOverlays, interactive = true)
        val failed = ui.failed
        var reportSending by remember(failed) { mutableStateOf(false) }
        var reportSent by remember(failed) { mutableStateOf(false) }
        if (failed != null) PlayerFailure(
            failed,
            retried = autoRetried,
            onRetry = { attempt++ },
            onSwitchEngine = if (target.localEntry || target.download) null else ({
                scope.launch { switchTo(target.copy(engine = if (engine == "exo") "mpv" else "exo")) }
            }),
            onLines = if (target.localEntry || target.download) null else ({
                scope.launch {
                    val id = xyz.linplayer.app.data.Account.list(runCatching { app.call("account.listAccounts") }.getOrNull())
                        .firstOrNull { it.isActive }?.id ?: return@launch
                    nav.push(TvRoute.Lines(id, ""))
                }
            }),
            reportLabel = when {
                reportSending -> "发送中…"
                reportSent -> "已发送"
                else -> "发送脱敏日志"
            },
            onReport = {
                if (reportSending || reportSent) return@PlayerFailure
                reportSending = true
                val eng = engine
                scope.launch {
                    val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        val log = xyz.linplayer.app.core.Logs.dump()
                        xyz.linplayer.app.Telemetry.reportPlaybackError("tv", eng, failed, log)
                    }
                    reportSending = false
                    when (res) {
                        xyz.linplayer.app.Telemetry.ReportResult.Sent -> {
                            reportSent = true
                            app.toast("已发送脱敏日志，谢谢", xyz.linplayer.app.data.ToastKind.Ok)
                        }
                        xyz.linplayer.app.Telemetry.ReportResult.NotConfigured ->
                            app.toast("当前构建未启用 Sentry 上报", xyz.linplayer.app.data.ToastKind.Error)
                        xyz.linplayer.app.Telemetry.ReportResult.Failed ->
                            app.toast("发送失败，请稍后重试", xyz.linplayer.app.data.ToastKind.Error)
                    }
                }
            },
        )
        else if (!ui.everMoved) Curtain(ui)
        if (failed == null) {
            PlayerOsd(
                visible = ui.osd && !overlay.isOpen && !ui.nextCard,
                ui = ui,
                target = target,
                engine = engine,
                exo = exo,
                pluginPanels = pluginPanels,
                onPickVersion = { v ->
                    if (v.id == ui.mediaSourceId) {
                        ui.osd = false
                    } else {
                        scope.launch {
                            switchTo(
                                target.copy(
                                    versionId = v.id,
                                    resumeAt = ui.position,
                                    fromStart = false,
                                    audioIndex = null,
                                    subIndex = null,
                                    subOff = false,
                                ),
                            )
                        }
                    }
                },
                onPickEpisode = { ep ->
                    if (ep.id == target.itemId) {
                        ui.osd = false
                    } else {
                        scope.launch { switchTo(TvRoute.Player(ep.id, cardTitleOf(ep))) }
                    }
                },
                onPickSeason = { s ->
                    if (ui.browseSeasonId != s.id) {
                        ui.browseEpisodes = emptyList()
                        ui.browseSeasonId = s.id
                    }
                    val epIdx = ui.decks().indexOf(PlayerDeck.EPISODES)
                    if (epIdx >= 0) {
                        ui.lastDeckDir = -1
                        ui.deckIndex = epIdx
                    }
                },
                onPanel = { which ->
                    openPanel(which, app, nav, scope, overlay, ui, target, engine, exo, ctl,
                        pluginPanels.firstOrNull { xyz.linplayer.app.ui.plugin.pluginPanelKind(it) == which })
                },
                onToggleSkipIntro = {
                    val cur = ui.skipIntroPref ?: false
                    ui.skipIntroPref = !cur
                    scope.launch {
                        runCatching { app.call("player.setPlaybackPrefs", args("skip_intro" to !cur)) }
                            .onFailure { ui.skipIntroPref = cur; app.report(it) }
                    }
                },
                onToggleSkipOutro = {
                    val cur = ui.skipOutroPref ?: false
                    ui.skipOutroPref = !cur
                    scope.launch {
                        runCatching { app.call("player.setPlaybackPrefs", args("skip_outro" to !cur)) }
                            .onFailure { ui.skipOutroPref = cur; app.report(it) }
                    }
                },
                onSwitchEngine = {
                    scope.launch {
                        switchTo(target.copy(engine = if (engine == "exo") "mpv" else "exo", resumeAt = ui.position, fromStart = false))
                    }
                },
                onTogglePause = { togglePauseWithFeedback() },
                onSkip = { skipNow(ui, target, ::doSeek) },
            )
            if (ui.skipWhat != null && !ui.osd && !overlay.isOpen) SkipButton(ui) { skipNow(ui, target, ::doSeek) }
            else ui.suggestedZhHit?.let { hit ->
                if (!ui.osd && !overlay.isOpen && !ui.nextCard) {
                    TvOnlineSubSuggestBanner(
                        hit = hit,
                        loading = ui.suggestedZhLoading,
                        onAccept = { acceptSuggestedZh() },
                        onDismiss = { ui.suggestedZhHit = null },
                    )
                }
            }
            ui.noVideo?.let { NoVideoCard(ui, it) }
            if (ui.nextCard) ui.next(target.itemId)?.let { n ->
                NextCard(n, if (UiPrefs.tvAutoNext.value) ui.countdown else null) {
                    scope.launch { switchTo(TvRoute.Player(n.id, cardTitleOf(n))) }
                }
            }
            Moments(ui)
        }
        OverlayHost(overlay)
    }
    LaunchedEffect(Unit) { runCatching { root.requestFocus() } }
}

/** 播完(`eof` 且时间走过):有下一集就出下一集卡,没有就退回去并 Toast。 */
private fun onFinished(app: AppState, ui: PlayerUi, target: TvRoute.Player, scope: kotlinx.coroutines.CoroutineScope, leave: () -> Unit) {
    if (ui.next(target.itemId) != null) { ui.osd = false; ui.nextCard = true }
    else { app.toast("播放完毕"); leave() }
}

private fun skipNow(ui: PlayerUi, target: TvRoute.Player, seek: (Double) -> Unit) {
    when (ui.skipWhat) {
        "intro" -> ui.intro?.let { seek(it.endInclusive) }
        "outro" -> skipOutro(ui, target, seek)
    }
    ui.skipWhat = null
}

private fun skipOutro(ui: PlayerUi, target: TvRoute.Player, seek: (Double) -> Unit) {
    val o = ui.outro ?: return
    if (o.endInclusive < ui.duration - 2) seek(o.endInclusive)
    else if (ui.next(target.itemId) != null) { ui.osd = false; ui.nextCard = true }
}

/**
 * 详情页选过的音轨 / 字幕:轨表稳定后按 **ff_index**(= Emby 的 MediaStream.Index)对上 mpv 的轨 id。
 * `picked` 为空时**什么都不设**,交给核心层的偏好。
 */
private suspend fun applyPickedTracks(app: AppState, target: TvRoute.Player, tracks: List<JsonObject>) {
    fun idOf(kind: String, index: Long?) = tracks.firstOrNull { it.str("kind") == kind && it.long("ff_index") == index }?.str("id")
    target.audioIndex?.let { idOf("audio", it) }?.let { runCatching { app.call("player.setTrack", args("kind" to "audio", "id" to it)) } }
    if (target.subOff) runCatching { app.call("player.setTrack", args("kind" to "sub", "id" to "")) }
    else target.subIndex?.let { idOf("sub", it) }?.let { runCatching { app.call("player.setTrack", args("kind" to "sub", "id" to it)) } }
}
