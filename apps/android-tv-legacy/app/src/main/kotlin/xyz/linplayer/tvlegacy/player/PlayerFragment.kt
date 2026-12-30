package xyz.linplayer.tvlegacy.player

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.SeekBar
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.bumptech.glide.Glide
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.core.Logs
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.UiPrefs
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.boolOrNull
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects

/**
 * Android 5.0–7.x 原生 View 双内核播放器页面（ExoPlayer 主内核 + libmpv 兜底 + 外部播放器逃生舱）。
 */
class PlayerFragment : BaseTvFragment(), PlayerMenuBuilder.Host {

    companion object {
        private const val TAG = "lp-tv-player"
        private const val OSD_AUTO_HIDE_MS = 5000L
        private const val PAUSE_SCREEN_OFF_MS = 60_000L
        private const val BACK_EXIT_WINDOW_MS = 2000L
        private const val SKIP_BUTTON_SHOW_MS = 10_000L

        fun newInstance(route: TvRoute.Player): PlayerFragment = PlayerFragment().apply {
            arguments = PlayerRouteCodec.toBundle(route)
        }
    }

    private lateinit var target: TvRoute.Player
    override var activeEngine: String = UiPrefs.ENGINE_EXO
    override val canSwitchEngine: Boolean get() = !target.localEntry && !target.download && target.src == null

    private lateinit var ui: PlayerViews
    private lateinit var drawer: PlayerDrawerController
    private lateinit var menuBuilder: PlayerMenuBuilder
    private lateinit var externalLauncher: ExternalPlayerLauncher
    private var audioFocus: PlayerAudioFocus? = null
    override var exoCtrl: ExoPlayerController? = null
    private var mpvCtrl: MpvSurfaceController? = null

    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideOsdTask = Runnable { hideOsd() }
    private val clearScreenOnTask = Runnable { setKeepScreenOn(false) }
    private val hideCenterTask = Runnable { if (!buffering) ui.centerIndicator.visibility = View.GONE }
    private val commitSeekTask = Runnable {
        val t = pendingSeekTarget ?: return@Runnable
        pendingSeekTarget = null
        seekRepeatCount = 0
        seekTo(t)
    }

    private var posSecs = 0.0
    private var durSecs = 0.0
    private var paused = false
    private var buffering = true
    private var everMoved = false
    override var speed = 1.0
    override var videoFit = VideoFit.Source
    private var seekEpoch = 0L
    private var lastBackPressMs = 0L
    private var pendingSeekTarget: Double? = null
    private var seekRepeatCount = 0

    private var currentPlayUrl = ""
    private var currentHeaders: Map<String, String> = emptyMap()
    private var currentLocalPath = ""
    override var mediaSourceId: String? = null
    override var mpvTracks: List<JsonObject> = emptyList()
    private var episodes: List<Item> = emptyList()
    override var versions: List<JsonObject> = emptyList()
    override var lines: List<JsonObject> = emptyList()
    override var activeLineIdx: Int = 0
    override val currentItemId: String get() = target.itemId
    override val currentTitle: String get() = target.title
    override var sourceDanmakuInput: JsonObject? = null
    private var loadedMeta: LoadedMeta? = null

    private var introRange: ClosedFloatingPointRange<Double>? = null
    private var outroRange: ClosedFloatingPointRange<Double>? = null
    private var skipAuto = false
    private var skippedIntro = false
    private var skippedOutro = false
    private var activeSkipKind: String? = null
    private var onlineSubSessionId = ""

    private var playJob: Job? = null
    private var pollJob: Job? = null
    private var mpvEventsJob: Job? = null
    private var progressJob: Job? = null
    private var danmakuCollectJob: Job? = null
    private var switching = false
    private var leaving = false
    private var autoFallbackItemId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        target = PlayerRouteCodec.fromBundle(arguments)
        externalLauncher = ExternalPlayerLauncher(this) {
            if (canSwitchEngine) {
                appState.bg.launch {
                    runCatching {
                        appState.call(
                            "emby.markPlayed",
                            JsonObject(mapOf("item_id" to JsonPrimitive(target.itemId), "played" to JsonPrimitive(true))),
                        )
                    }
                    appState.refreshResumeItems()
                }
                host?.showToast("已标记为已看")
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        runCatching { Glide.get(requireContext()).clearMemory() }
        return inflater.inflate(R.layout.fragment_player, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ui = PlayerViews(view)
        drawer = PlayerDrawerController(ui.panelRoot) { ui.root.requestFocus() }
        menuBuilder = PlayerMenuBuilder(requireContext(), appState, viewLifecycleOwner.lifecycleScope, drawer)
        setupControls()
        audioFocus = PlayerAudioFocus(requireContext()) { setPaused(true) }.also { it.request() }
        setKeepScreenOn(true)

        ui.danmaku.setPositionProvider { currentPosSecs() }
        ui.danmaku.start()
        danmakuCollectJob = viewLifecycleOwner.lifecycleScope.launch {
            DanmakuStyle.layout.collect { ui.danmaku.setLayout(it) }
        }
        startPlayback(target)
    }

    override fun onPause() {
        super.onPause()
        if (!leaving) setPaused(true)
    }

    override fun onDestroyView() {
        leaving = true
        uiHandler.removeCallbacksAndMessages(null)
        playJob?.cancel(); pollJob?.cancel(); mpvEventsJob?.cancel(); progressJob?.cancel(); danmakuCollectJob?.cancel()
        val finalPos = currentPosSecs()
        val sessionId = onlineSubSessionId
        ui.danmaku.stop()
        releaseEngines()
        audioFocus?.abandon(); audioFocus = null
        setKeepScreenOn(false)
        appState.bg.launch {
            runCatching { appState.call("player.stopPlayback", JsonObject(mapOf("pos" to JsonPrimitive(finalPos)))) }
            if (sessionId.isNotBlank()) {
                runCatching { appState.call("subtitles.cleanup", JsonObject(mapOf("session_id" to JsonPrimitive(sessionId)))) }
            }
            runCatching { appState.refreshResumeItems() }
        }
        super.onDestroyView()
    }

    private fun setupControls() {
        ui.btnPlayPause.setOnClickListener { togglePause(); scheduleOsdHide() }
        ui.btnPrevEp.setOnClickListener { playAdjacentEpisode(-1) }
        ui.btnNextEp.setOnClickListener { playAdjacentEpisode(1) }
        ui.btnEpisodes.setOnClickListener {
            if (episodes.isNotEmpty()) {
                ui.rvQuickEpisodes.visibility = if (ui.rvQuickEpisodes.visibility != View.VISIBLE) View.VISIBLE else View.GONE
                scheduleOsdHide()
            }
        }
        ui.btnSpeed.setOnClickListener {
            val s = PlayerMenuBuilder.SPEEDS
            onSpeedChanged(s[(s.indexOfFirst { it >= speed - 0.01 } + 1) % s.size])
            scheduleOsdHide()
        }
        ui.btnDanmaku.setOnClickListener {
            viewLifecycleOwner.lifecycleScope.launch {
                DanmakuStyle.toggle(appState, target.itemId, !DanmakuStyle.enabled.value, target.title, sourceDanmakuInput)
                onDanmakuToggled()
            }
            scheduleOsdHide()
        }
        ui.btnMenu.setOnClickListener { hideOsd(); menuBuilder.openRoot(this) }
        ui.btnSkipSegment.setOnClickListener { performSkipSegment() }
        ui.btnErrorRetry.setOnClickListener {
            val resume = currentPosSecs().takeIf { it > 1.0 } ?: target.resumeAt
            startPlayback(target.copy(resumeAt = resume, fromStart = if (resume != null) false else target.fromStart))
        }
        ui.btnErrorSwitchEngine.setOnClickListener {
            onSwitchEngine(if (activeEngine == UiPrefs.ENGINE_EXO) UiPrefs.ENGINE_MPV else UiPrefs.ENGINE_EXO)
        }
        ui.btnErrorExternal.setOnClickListener { onLaunchExternal() }
        ui.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && durSecs > 0.0) {
                    ui.tvPosTime.text = formatTime(durSecs * progress / 1000.0)
                    scheduleOsdHide()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) {
                if (durSecs > 0.0) seekTo(durSecs * (sb?.progress ?: 0) / 1000.0)
            }
        })
        ui.rvQuickEpisodes.layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
    }

    private fun cancelPlaybackJobs() {
        playJob?.cancel(); playJob = null
        pollJob?.cancel(); pollJob = null
        mpvEventsJob?.cancel(); mpvEventsJob = null
        progressJob?.cancel(); progressJob = null
    }

    private fun createExclusiveSurfaceView(): SurfaceView {
        val sv = SurfaceView(requireContext())
        ui.surfaceHost.addView(
            sv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            ),
        )
        return sv
    }

    private fun startPlayback(route: TvRoute.Player) {
        cancelPlaybackJobs()
        target = route
        posSecs = route.resumeAt ?: 0.0; durSecs = 0.0; paused = false; buffering = true; everMoved = false
        skippedIntro = false; skippedOutro = false; activeSkipKind = null; introRange = null; outroRange = null
        currentPlayUrl = ""; currentHeaders = emptyMap(); currentLocalPath = ""; mpvTracks = emptyList()
        onlineSubSessionId = "tv-${route.itemId}-${System.currentTimeMillis()}"

        ui.errorOverlay.visibility = View.GONE
        ui.btnSkipSegment.visibility = View.GONE
        ui.tvTitle.text = route.title.ifBlank { "正在播放" }
        showBuffering(true, "正在加载…")
        ui.danmaku.resetClock(posSecs)

        val chosen = PlayerSession.resolveEngine(route)
        if (chosen == UiPrefs.ENGINE_EXTERNAL) {
            activeEngine = UiPrefs.ENGINE_EXO; ui.tvEngineBadge.text = "外部"; releaseEngines(); onLaunchExternal(); return
        }

        activeEngine = chosen
        ui.tvEngineBadge.text = if (chosen == UiPrefs.ENGINE_EXO) "ExoPlayer" else "libmpv"
        releaseEngines()

        val surfaceView = createExclusiveSurfaceView()
        if (chosen == UiPrefs.ENGINE_EXO) {
            ui.subtitle.visibility = View.VISIBLE; ui.libass.visibility = View.VISIBLE
            exoCtrl = ExoPlayerController(
                requireContext(), appState, surfaceView, ui.libass, ui.subtitle,
                viewLifecycleOwner.lifecycleScope, { handleExoError(it) }, { handlePlaybackEnded() }, {},
            ).also {
                it.setVideoFit(videoFit)
                it.attachMeta(ExoMediaMeta(itemId = route.itemId, title = route.title))
            }
        } else {
            ui.subtitle.visibility = View.GONE; ui.libass.visibility = View.GONE
            mpvCtrl = MpvSurfaceController(core, surfaceView).also { it.bind() }
            // 先订阅核心层事件再起播，防止漏接 player.fileLoaded / player.error / 首帧 player.status
            startMpvEventsLoop()
        }

        playJob = viewLifecycleOwner.lifecycleScope.launch {
            if (!SubStyle.loaded.value) SubStyle.load(appState)
            val prefs = runCatching { appState.call("prefs.getPrefs") }.getOrNull().obj()
            val subDisabled = route.subOff || prefs.boolOrNull("sub_enabled") == false
            exoCtrl?.configureSubtitlePrefs(prefs.str("sub_lang") ?: "", subDisabled)

            if (activeEngine == UiPrefs.ENGINE_MPV) {
                val ready = mpvCtrl?.awaitSurfaceReady() == true
                if (!ready) {
                    showError("视频渲染通道未就绪")
                    return@launch
                }
            }

            val started = runCatching { PlayerSession.startCorePlay(appState, route, activeEngine) }
                .onFailure { showError((it as? CoreException)?.advice ?: it.message ?: "起播失败") }
                .getOrNull() ?: return@launch

            mediaSourceId = started.mediaSourceId; currentPlayUrl = started.playUrl
            currentHeaders = started.headers; currentLocalPath = started.localPath
            sourceDanmakuInput = started.danmakuInput

            if (activeEngine == UiPrefs.ENGINE_EXO) {
                if (currentPlayUrl.isBlank()) { showError("未获取到播放地址"); return@launch }
                exoCtrl?.load(currentPlayUrl, started.resumeSecs, currentHeaders, if (subDisabled) null else started.externalSubs)
                startExoPollLoop()
            } else {
                // 在 player.play 成功后覆盖低版本 TV 专项 mpv 参数（避免早于 ensureMpv 或被 applyPlaybackDefaults 覆盖）
                mpvCtrl?.applyLegacyDefaults(appState)
            }

            startProgressLoop()
            launch { loadMetadataAndSegments(route) }
            launch {
                DanmakuStyle.startForItem(appState, route.itemId, route.title, sourceDanmakuInput)
                onDanmakuToggled()
            }
        }
    }

    private fun releaseEngines() {
        exoCtrl?.release(); exoCtrl = null
        mpvCtrl?.release(); mpvCtrl = null
        ui.surfaceHost.removeAllViews()
    }

    private fun startExoPollLoop() {
        pollJob?.cancel()
        pollJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                val p = exoCtrl?.player ?: break
                val cur = p.currentPosition / 1000.0
                if (advancedNaturally(posSecs, cur)) everMoved = true
                posSecs = cur
                if (p.duration > 0L) durSecs = p.duration / 1000.0
                paused = !p.playWhenReady
                buffering = p.playbackState == androidx.media3.common.Player.STATE_BUFFERING
                onPlaybackTick()
                delay(250)
            }
        }
    }

    private fun startMpvEventsLoop() {
        mpvEventsJob?.cancel()
        mpvEventsJob = viewLifecycleOwner.lifecycleScope.launch {
            core.events.collect { ev ->
                when (ev.name) {
                    "player.fileLoaded" -> launch { refreshMpvTracks() }
                    "player.error" -> showError(ev.data.obj().str("message")?.takeIf { it.isNotBlank() } ?: "libmpv 播放出错")
                    "player.status" -> {
                        val o = ev.data.obj() ?: return@collect
                        val p = o.dbl("position") ?: 0.0
                        if (advancedNaturally(posSecs, p)) everMoved = true
                        posSecs = p
                        o.dbl("duration")?.takeIf { it > 0.0 }?.let { durSecs = it }
                        paused = o.bool("paused"); buffering = o.bool("buffering")
                        onPlaybackTick()
                        if (o.bool("eof")) {
                            if (everMoved) handlePlaybackEnded()
                            else if (ui.errorOverlay.visibility != View.VISIBLE) showError("libmpv 播放未出帧即结束")
                        }
                    }
                }
            }
        }
    }

    private fun startProgressLoop() {
        progressJob?.cancel()
        if (!canSwitchEngine) return
        progressJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                delay(10_000)
                if (!paused && posSecs > 0.0) {
                    runCatching {
                        appState.call("emby.reportProgress", JsonObject(mapOf("pos" to JsonPrimitive(posSecs), "paused" to JsonPrimitive(paused))))
                    }
                }
            }
        }
    }

    private fun handleExoError(detail: String) {
        val isDecodeUnsupported = detail.contains("ERROR_CODE_DECODING_FAILED") ||
            detail.contains("ERROR_CODE_DECODER_INIT_FAILED") ||
            detail.contains("NO_EXCEEDS_CAPABILITIES") ||
            detail.contains("MediaCodecVideoRenderer")
        if (isDecodeUnsupported && canSwitchEngine && autoFallbackItemId != target.itemId) {
            autoFallbackItemId = target.itemId
            Logs.w(TAG, "ExoPlayer decode unsupported, auto-falling back to libmpv: $detail")
            host?.showToast("硬件解码不支持该格式，自动切换至 libmpv…")
            onSwitchEngine(UiPrefs.ENGINE_MPV)
            return
        }
        showError(detail)
    }

    private fun onPlaybackTick() {
        val stillLoading = buffering || !everMoved
        showBuffering(stillLoading, if (!everMoved) "正在解码首帧…" else "正在缓冲…")
        ui.btnPlayPause.text = if (paused) "播放" else "暂停"
        if (pendingSeekTarget == null && durSecs > 0.0) {
            ui.tvPosTime.text = formatTime(posSecs)
            ui.tvDurTime.text = formatTime(durSecs)
            ui.seekBar.progress = ((posSecs / durSecs) * 1000.0).toInt().coerceIn(0, 1000)
        }
        ui.danmaku.updatePlaybackState(paused, buffering, speed, seekEpoch)
        checkSkipSegments()
    }

    private suspend fun loadMetadataAndSegments(route: TvRoute.Player) {
        if (!canSwitchEngine) return
        val meta = PlayerSession.loadMetadata(appState, route)
        loadedMeta = meta; ui.tvTitle.text = meta.displayTitle
        exoCtrl?.updateMeta(ExoMediaMeta(route.itemId, meta.rawName, meta.seriesName, meta.season, meta.episode))
        episodes = meta.episodes; versions = meta.versions; lines = meta.lines; activeLineIdx = meta.activeLineIdx
        updateEpisodeButtons()

        repeat(20) { if (durSecs > 0.0) return@repeat; delay(300) }
        if (durSecs > 0.0) {
            val seg = PlayerSession.loadSegments(appState, route.itemId, durSecs)
            introRange = seg.intro; outroRange = seg.outro; skipAuto = seg.skipAuto
        }
    }

    private fun checkSkipSegments() {
        val p = posSecs; val intro = introRange; val outro = outroRange
        when {
            intro != null && !skippedIntro && p >= intro.start && p < intro.endInclusive - 1.0 -> {
                skippedIntro = true
                if (skipAuto) { seekTo(intro.endInclusive); host?.showToast("已自动跳过片头") }
                else showSkipButton("intro", "按 OK 跳过片头")
            }
            outro != null && !skippedOutro && p >= outro.start && p < outro.endInclusive - 1.0 -> {
                skippedOutro = true
                if (skipAuto) { if (nextEpisode() != null) playAdjacentEpisode(1) else seekTo(outro.endInclusive) }
                else showSkipButton("outro", if (nextEpisode() != null) "按 OK 下一集" else "按 OK 跳过片尾")
            }
        }
    }

    private fun showSkipButton(kind: String, label: String) {
        activeSkipKind = kind; ui.btnSkipSegment.text = label; FocusEffects.fadeIn(ui.btnSkipSegment)
        uiHandler.postDelayed({
            if (activeSkipKind == kind) { activeSkipKind = null; FocusEffects.fadeOut(ui.btnSkipSegment) }
        }, SKIP_BUTTON_SHOW_MS)
    }

    private fun performSkipSegment() {
        val kind = activeSkipKind ?: return
        activeSkipKind = null; FocusEffects.fadeOut(ui.btnSkipSegment)
        if (kind == "intro") introRange?.let { seekTo(it.endInclusive) }
        else if (nextEpisode() != null) playAdjacentEpisode(1) else outroRange?.let { seekTo(it.endInclusive) }
    }

    override fun onTvMenuPressed(): Boolean {
        if (drawer.isVisible) drawer.close() else { hideOsd(); menuBuilder.openRoot(this) }
        return true
    }

    override fun onTvBackPressed(): Boolean {
        if (drawer.isVisible) return drawer.handleBack()
        if (isOsdVisible()) { hideOsd(); return true }
        val now = System.currentTimeMillis()
        if (now - lastBackPressMs <= BACK_EXIT_WINDOW_MS) { leaving = true; host?.goBack(); return true }
        lastBackPressMs = now
        host?.showToast("再按一次退出播放")
        return true
    }

    override fun onTvKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (drawer.isVisible || ui.errorOverlay.visibility == View.VISIBLE) return false
        if (isOsdVisible()) {
            scheduleOsdHide()
            return if (keyCode == KeyEvent.KEYCODE_MENU) onTvMenuPressed() else false
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (activeSkipKind != null && keyCode != KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) performSkipSegment()
                else togglePause()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val dir = if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                seekRepeatCount = if (event.repeatCount > 0) seekRepeatCount + 1 else 0
                val mult = when { seekRepeatCount > 12 -> 4.0; seekRepeatCount > 5 -> 2.0; else -> 1.0 }
                val base = pendingSeekTarget ?: currentPosSecs()
                val next = (base + dir * UiPrefs.tvSeekStep.value * mult).coerceIn(0.0, if (durSecs > 0.0) durSecs else Double.MAX_VALUE)
                pendingSeekTarget = next
                showCenterStatus("${if (dir > 0) "快进" else "快退"} ${formatTime(next)} / ${formatTime(durSecs)}")
                uiHandler.removeCallbacks(commitSeekTask)
                uiHandler.postDelayed(commitSeekTask, 450L)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> { showOsd(showEpisodes = episodes.isNotEmpty()); true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { showOsd(showEpisodes = false); true }
            KeyEvent.KEYCODE_MENU -> onTvMenuPressed()
            else -> false
        }
    }

    override suspend fun refreshMpvTracks() {
        mpvTracks = runCatching { appState.call("player.tracks") }.getOrNull().arr().mapNotNull { it.obj() }
    }

    override fun onSwitchEngine(nextEngine: String) {
        if (nextEngine == activeEngine || switching) return
        switching = true
        val resume = currentPosSecs().takeIf { it > 1.0 } ?: target.resumeAt
        val stopPos = resume ?: 0.0
        cancelPlaybackJobs()
        releaseEngines()
        showBuffering(true, "正在切换内核…")
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                runCatching { appState.call("player.stopPlayback", JsonObject(mapOf("pos" to JsonPrimitive(stopPos)))) }
                if (leaving) return@launch
                startPlayback(target.copy(engine = nextEngine, resumeAt = resume, fromStart = if (resume != null) false else target.fromStart))
                host?.showToast("已切换至 ${if (nextEngine == UiPrefs.ENGINE_EXO) "ExoPlayer" else "libmpv"}")
            } finally {
                switching = false
            }
        }
    }

    override fun onOpenOnlineSubtitles() {
        val m = loadedMeta
        val ctx = OnlineSubContext(
            query = ui.tvTitle.text.toString().substringBefore(" · ").ifBlank { target.title },
            aliases = listOf(target.title).filter { it.isNotBlank() },
            fileName = m?.fileName ?: target.title, localPath = currentLocalPath,
            tmdbId = m?.tmdbId.orEmpty(), imdbId = m?.imdbId.orEmpty(),
            isMovie = m?.itemIsMovie ?: true, season = m?.season ?: 0, episode = m?.episode ?: 0,
            durationMs = (durSecs * 1000.0).toLong().coerceAtLeast(0L), sessionId = onlineSubSessionId,
        )
        OnlineSubtitlesDialog(requireContext(), appState, viewLifecycleOwner.lifecycleScope, ctx, exoCtrl == null) { lp, t, ext, sec ->
            mountOnlineSubtitle(lp, t, ext, sec)
        }.show()
    }

    override fun onSpeedChanged(newSpeed: Double) {
        speed = newSpeed; ui.btnSpeed.text = "${newSpeed}x"
        if (exoCtrl != null) exoCtrl?.player?.setPlaybackSpeed(newSpeed.toFloat())
        else viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("player.setSpeed", JsonObject(mapOf("speed" to JsonPrimitive(newSpeed)))) }
        }
    }

    override fun onVideoFitChanged(fit: VideoFit) {
        videoFit = fit
        if (exoCtrl != null) exoCtrl?.setVideoFit(fit)
        else viewLifecycleOwner.lifecycleScope.launch { PlayerSession.applyMpvVideoFit(appState, fit) }
    }

    override fun onVersionSelected(versionId: String) {
        val resume = currentPosSecs().takeIf { it > 1.0 } ?: target.resumeAt
        startPlayback(target.copy(versionId = versionId, resumeAt = resume, fromStart = if (resume != null) false else target.fromStart))
    }

    override fun onLineSelected(index: Int) {
        val resume = currentPosSecs().takeIf { it > 1.0 } ?: target.resumeAt
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("account.switchLine", JsonObject(mapOf("index" to JsonPrimitive(index)))) }
            activeLineIdx = index
            startPlayback(target.copy(resumeAt = resume, fromStart = if (resume != null) false else target.fromStart))
        }
    }

    override fun onLaunchExternal() {
        viewLifecycleOwner.lifecycleScope.launch {
            val (url, headers) = PlayerSession.resolveExternalUrl(
                appState, target.itemId, currentPlayUrl, currentHeaders, currentLocalPath, canSwitchEngine,
            )
            if (url.isBlank()) { host?.showToast("无法获取外部播放直链"); return@launch }
            setPaused(true)
            val ok = externalLauncher.launch(
                requireContext(), url, ui.tvTitle.text.toString().ifBlank { target.title },
                headers, currentPosSecs(), canSwitchEngine,
            )
            if (!ok) host?.showToast("未找到可用的外部播放器")
        }
    }

    override fun onDanmakuToggled() {
        ui.btnDanmaku.text = if (DanmakuStyle.enabled.value) "弹幕:开" else "弹幕:关"
    }

    private fun mountOnlineSubtitle(localPath: String, title: String, ext: String, secondary: Boolean) {
        exoCtrl?.let { exo ->
            if (exo.mountLocalSubtitle(localPath, title, ext)) host?.showToast("已加载字幕：$title")
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val res = runCatching {
                appState.call(
                    "player.addSubtitle",
                    JsonObject(mapOf("url" to JsonPrimitive(localPath), "title" to JsonPrimitive(title), "select" to JsonPrimitive(!secondary))),
                )
            }.getOrNull().obj()
            val id = res?.get("id")?.let { (it as? JsonPrimitive)?.content }.orEmpty()
            if (secondary && id.isNotBlank()) {
                runCatching { appState.call("player.setSecondarySub", JsonObject(mapOf("id" to JsonPrimitive(id)))) }
            }
            host?.showToast("已加载${if (secondary) "副字幕" else "主字幕"}：$title")
        }
    }

    private fun isOsdVisible(): Boolean = ui.osdBottomBar.visibility == View.VISIBLE

    private fun showOsd(showEpisodes: Boolean) {
        if (!isOsdVisible()) { FocusEffects.fadeIn(ui.osdTopBar); FocusEffects.fadeIn(ui.osdBottomBar) }
        ui.rvQuickEpisodes.visibility = if (showEpisodes && episodes.isNotEmpty()) View.VISIBLE else View.GONE
        if (showEpisodes && episodes.isNotEmpty()) ui.rvQuickEpisodes.post { ui.rvQuickEpisodes.getChildAt(0)?.requestFocus() ?: ui.btnPlayPause.requestFocus() }
        else ui.btnPlayPause.requestFocus()
        scheduleOsdHide()
    }

    private fun hideOsd() {
        uiHandler.removeCallbacks(hideOsdTask)
        if (isOsdVisible()) { FocusEffects.fadeOut(ui.osdTopBar); FocusEffects.fadeOut(ui.osdBottomBar) }
        ui.rvQuickEpisodes.visibility = View.GONE
        ui.root.requestFocus()
    }

    private fun scheduleOsdHide() {
        uiHandler.removeCallbacks(hideOsdTask)
        uiHandler.postDelayed(hideOsdTask, OSD_AUTO_HIDE_MS)
    }

    private fun currentPosSecs(): Double = exoCtrl?.player?.currentPosition?.takeIf { it >= 0L }?.div(1000.0) ?: posSecs

    private fun togglePause() { setPaused(!paused); showCenterStatus(if (paused) "已暂停" else "继续播放") }

    private fun setPaused(wantPaused: Boolean) {
        paused = wantPaused; ui.btnPlayPause.text = if (wantPaused) "播放" else "暂停"
        exoCtrl?.player?.playWhenReady = !wantPaused
        if (exoCtrl == null) {
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching { appState.call("player.setPause", JsonObject(mapOf("paused" to JsonPrimitive(wantPaused)))) }
            }
        } else if (wantPaused && canSwitchEngine) {
            val reportPos = currentPosSecs()
            if (reportPos > 1.0) {
                appState.bg.launch {
                    runCatching {
                        appState.call(
                            "emby.reportProgress",
                            JsonObject(mapOf("pos" to JsonPrimitive(reportPos), "paused" to JsonPrimitive(true))),
                        )
                    }
                }
            }
        }
        uiHandler.removeCallbacks(clearScreenOnTask)
        if (wantPaused) uiHandler.postDelayed(clearScreenOnTask, PAUSE_SCREEN_OFF_MS) else setKeepScreenOn(true)
    }

    private fun seekTo(targetSecs: Double) {
        val clamped = targetSecs.coerceIn(0.0, if (durSecs > 0.0) durSecs else Double.MAX_VALUE)
        posSecs = clamped; seekEpoch++
        if (exoCtrl != null) {
            exoCtrl?.seekTo((clamped * 1000.0).toLong())
            if (clamped > 1.0 && canSwitchEngine) {
                val isPaused = paused
                appState.bg.launch {
                    runCatching {
                        appState.call(
                            "emby.reportProgress",
                            JsonObject(mapOf("pos" to JsonPrimitive(clamped), "paused" to JsonPrimitive(isPaused))),
                        )
                    }
                }
            }
        } else viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("player.seek", JsonObject(mapOf("pos" to JsonPrimitive(clamped)))) }
        }
    }

    private fun handlePlaybackEnded() {
        val next = nextEpisode()
        if (UiPrefs.tvAutoNext.value && next != null) {
            host?.showToast("即将连播：${next.name}")
            startPlayback(target.copy(itemId = next.id, title = next.name, resumeAt = null, fromStart = true))
        } else host?.goBack()
    }

    private fun nextEpisode(): Item? = episodes.indexOfFirst { it.id == target.itemId }.let { if (it >= 0) episodes.getOrNull(it + 1) else null }

    private fun playAdjacentEpisode(delta: Int) {
        val ep = episodes.indexOfFirst { it.id == target.itemId }.let { if (it >= 0) episodes.getOrNull(it + delta) else null }
        if (ep == null) { host?.showToast(if (delta > 0) "已经是最后一集" else "已经是第一集"); return }
        startPlayback(target.copy(itemId = ep.id, title = ep.name, resumeAt = null, fromStart = true))
    }

    private fun updateEpisodeButtons() {
        ui.btnEpisodes.visibility = if (episodes.isNotEmpty()) View.VISIBLE else View.GONE
        val idx = episodes.indexOfFirst { it.id == target.itemId }
        ui.btnPrevEp.visibility = if (idx > 0) View.VISIBLE else View.GONE
        ui.btnNextEp.visibility = if (idx >= 0 && idx < episodes.lastIndex) View.VISIBLE else View.GONE
        ui.rvQuickEpisodes.adapter = QuickEpisodeAdapter(episodes, target.itemId) { ep ->
            hideOsd()
            startPlayback(target.copy(itemId = ep.id, title = ep.name, resumeAt = null, fromStart = true))
        }
    }

    private fun showBuffering(show: Boolean, text: String) {
        if (ui.errorOverlay.visibility == View.VISIBLE) { ui.centerIndicator.visibility = View.GONE; return }
        if (show) {
            uiHandler.removeCallbacks(hideCenterTask)
            ui.pbBuffering.visibility = View.VISIBLE; ui.tvCenterStatus.text = text; ui.centerIndicator.visibility = View.VISIBLE
        } else if (ui.pbBuffering.visibility == View.VISIBLE) {
            ui.pbBuffering.visibility = View.GONE; ui.centerIndicator.visibility = View.GONE
        }
    }

    private fun showCenterStatus(text: String) {
        uiHandler.removeCallbacks(hideCenterTask)
        ui.pbBuffering.visibility = View.GONE; ui.tvCenterStatus.text = text; ui.centerIndicator.visibility = View.VISIBLE
        uiHandler.postDelayed(hideCenterTask, 1200L)
    }

    private fun showError(detail: String) {
        Logs.w(TAG, "Playback error: $detail")
        buffering = false; ui.centerIndicator.visibility = View.GONE
        ui.tvErrorDetail.text = detail; ui.errorOverlay.visibility = View.VISIBLE
        ui.btnErrorRetry.requestFocus()
    }

    private fun setKeepScreenOn(on: Boolean) {
        val win = activity?.window ?: return
        if (on) win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else win.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
