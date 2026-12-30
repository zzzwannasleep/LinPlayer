package xyz.linplayer.tvlegacy.player

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.Logs
import xyz.linplayer.app.core.toJsonObject
import xyz.linplayer.tvlegacy.BuildConfig
import xyz.linplayer.tvlegacy.TvLegacyApp
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.data.UiPrefs
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

/** 画面比例档位。 */
enum class VideoFit(val label: String, val mpvRatio: String) {
    Source("适应", "-1"),
    Cover("填充", "cover"),
    Stretch("拉伸", "-2"),
    R16x9("16:9", "1.7778"),
    R4x3("4:3", "1.3333");

    fun next(): VideoFit {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
}

/**
 * Media3 ExoPlayer 1.5.1 控制器（Android 5–7 老盒子主内核）。
 *
 * - `DefaultRenderersFactory` 开启 `EXTENSION_RENDERER_MODE_ON`（由 `media3-ffmpeg-decoder` 自动软解
 *   AC3 / EAC3 / DTS / TrueHD 音频，视频保持系统 `MediaCodec` 硬解）；
 * - `OkHttpDataSource.Factory(TvLegacyApp.httpClient)` 复用 TLS 1.2 / 代理 / 自签证书配置；
 * - 低内存 `DefaultLoadControl`（15s–30s 缓冲，低内存设备 16MB 目标缓冲字节）；
 * - 绑定 `SurfaceView` + [LibassOverlayView] + `SubtitleView` + [ExoEventBridge]。
 */
@OptIn(UnstableApi::class)
class ExoPlayerController(
    context: Context,
    private val appState: AppState,
    private val surfaceView: SurfaceView,
    private val libassView: LibassOverlayView,
    private val subtitleView: SubtitleView,
    private val scope: CoroutineScope,
    private val onError: (String) -> Unit,
    private val onEnded: () -> Unit,
    private val onTracksChanged: () -> Unit,
) {
    companion object {
        private const val TAG = "lp-exo-ctrl"
        private const val FONTS_DIR = "/system/fonts"
        const val TRACK_OFF = "lp:off"
    }

    val player: ExoPlayer
    private val bridge: ExoEventBridge
    private val httpFactory: OkHttpDataSource.Factory

    private var videoW = 0
    private var videoH = 0
    private var videoAr = 0f
    private var videoFit = VideoFit.Source
    private var subOff = false
    private var released = false
    private var pendingInitialSeekMs: Long = C.TIME_UNSET

    private val listener = object : Player.Listener {
        override fun onVideoSizeChanged(size: VideoSize) {
            if (size.width > 0 && size.height > 0) {
                val par = if (size.pixelWidthHeightRatio > 0f) size.pixelWidthHeightRatio else 1f
                videoW = size.width
                videoH = size.height
                videoAr = size.width * par / size.height
                applyVideoLayout()
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (videoAr <= 0f) {
                extractVideoSize(tracks)?.let { (w, h, ar) ->
                    videoW = w
                    videoH = h
                    videoAr = ar
                    applyVideoLayout()
                }
            }
            pickFallbackSubtitle(tracks)
            syncLibassTrack(tracks)
            onTracksChanged()
        }

        override fun onCues(cueGroup: CueGroup) {
            val nowMs = player.currentPosition
            val plainCues = cueGroup.cues.filter { cue ->
                val payload = assPayload(cue.text) ?: return@filter true
                Libass.chunk(payload.second.toByteArray(Charsets.UTF_8), nowMs, payload.first)
                false
            }
            subtitleView.setCues(plainCues)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_READY) {
                val target = pendingInitialSeekMs
                pendingInitialSeekMs = C.TIME_UNSET
                if (target > 1000L && player.currentPosition < target - 2000L) {
                    player.seekTo(target)
                }
            } else if (playbackState == Player.STATE_ENDED) {
                onEnded()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val msg = "ExoPlayer: ${error.errorCodeName} ${error.message.orEmpty()}".trim()
            Logs.w(TAG, msg)
            onError(msg)
        }
    }

    init {
        val appCtx = context.applicationContext
        val extMode = if (UiPrefs.audioSoftDecode.value) {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
        } else {
            DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
        }
        val renderersFactory = DefaultRenderersFactory(appCtx)
            .setExtensionRendererMode(extMode)
            .setEnableDecoderFallback(true)

        httpFactory = OkHttpDataSource.Factory(TvLegacyApp.httpClient)
            .setUserAgent("LinPlayer/${BuildConfig.VERSION_NAME}")

        val mediaSourceFactory = DefaultMediaSourceFactory(httpFactory)
            .setSubtitleParserFactory(LibassParserFactory(FONTS_DIR))

        val targetBytes = if (UiPrefs.isLowRamDevice) {
            16 * 1024 * 1024
        } else {
            32 * 1024 * 1024
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(15_000, 30_000, 2_000, 4_000)
            .setTargetBufferBytes(targetBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        player = ExoPlayer.Builder(appCtx, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setHandleAudioBecomingNoisy(true)
            .build()

        player.setVideoSurfaceView(surfaceView)
        player.addListener(listener)

        bridge = ExoEventBridge(player) { cmd, payload ->
            appState.core.callJson(cmd, toJsonObject(payload))
        }

        applySubtitleStyle()
        libassView.start { if (!released) player.currentPosition else -1L }
    }

    fun attachMeta(meta: ExoMediaMeta) {
        bridge.attach(meta)
    }

    fun updateMeta(meta: ExoMediaMeta) {
        bridge.updateMeta(meta)
    }

    fun configureSubtitlePrefs(preferredLang: String?, disableSubs: Boolean) {
        subOff = disableSubs
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredTextLanguage(preferredLang?.takeIf { it.isNotBlank() })
            .setSelectUndeterminedTextLanguage(!disableSubs)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, disableSubs)
            .build()
    }

    fun load(
        url: String,
        startSecs: Double,
        headers: Map<String, String> = emptyMap(),
        externalSubs: JsonElement? = null,
    ) {
        Libass.reset()
        subtitleView.setCues(emptyList())
        if (headers.isNotEmpty()) {
            httpFactory.setDefaultRequestProperties(headers)
        }

        val subCfgs = buildList {
            if (subOff) return@buildList
            val list = (externalSubs as? JsonArray).orEmpty()
            for (el in list) {
                val o = el as? JsonObject ?: continue
                val u = (o["url"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } ?: continue
                val low = u.substringBefore('?').lowercase()
                if (low.endsWith(".ass") || low.endsWith(".ssa")) continue
                val mime = when {
                    low.endsWith(".vtt") || low.endsWith(".webvtt") -> MimeTypes.TEXT_VTT
                    low.endsWith(".ttml") || low.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
                    else -> MimeTypes.APPLICATION_SUBRIP
                }
                val title = (o["title"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                val lang = (o["lang"] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
                val isDef = (o["is_default"] as? JsonPrimitive)?.content == "true"
                add(
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(u))
                        .setMimeType(mime)
                        .setLanguage(lang)
                        .setLabel(title ?: lang ?: "外挂字幕")
                        .setSelectionFlags(if (isDef) C.SELECTION_FLAG_DEFAULT else 0)
                        .build()
                )
            }
        }

        val startPosMs = if (startSecs > 0.5) (startSecs * 1000.0).toLong() else C.TIME_UNSET
        pendingInitialSeekMs = startPosMs
        Logs.d(TAG, "Exo load startSecs=$startSecs startPosMs=$startPosMs")

        val item = MediaItem.Builder()
            .setUri(url)
            .setSubtitleConfigurations(subCfgs)
            .build()
        if (startPosMs != C.TIME_UNSET) {
            player.setMediaItem(item, startPosMs)
        } else {
            player.setMediaItem(item)
        }
        player.prepare()
        player.playWhenReady = true

        if (!subOff && externalSubs != null) {
            scope.launch { loadExternalAss(externalSubs) }
        }
        scope.launch { loadEmbeddedFonts(url) }
    }

    fun seekTo(posMs: Long) {
        pendingInitialSeekMs = C.TIME_UNSET
        player.seekTo(posMs)
    }

    fun setVideoFit(fit: VideoFit) {
        videoFit = fit
        applyVideoLayout()
    }

    fun applyVideoLayout() {
        val parent = surfaceView.parent as? ViewGroup ?: return
        val boxW = parent.width
        val boxH = parent.height
        if (boxW <= 0 || boxH <= 0) return

        val (targetW, targetH) = computeVideoRect(boxW, boxH, videoAr, videoFit)
        val lp = (surfaceView.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
        if (lp.width != targetW || lp.height != targetH || lp.gravity != Gravity.CENTER) {
            lp.width = targetW
            lp.height = targetH
            lp.gravity = Gravity.CENTER
            surfaceView.layoutParams = lp
        }

        val subW = minOf(targetW, boxW)
        val subH = minOf(targetH, boxH)
        val subLp = (libassView.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(subW, subH, Gravity.CENTER)
        if (subLp.width != subW || subLp.height != subH) {
            subLp.width = subW
            subLp.height = subH
            subLp.gravity = Gravity.CENTER
            libassView.layoutParams = subLp
        }
        val cropped = targetW > boxW || targetH > boxH
        libassView.setVideoStorageSize(if (cropped) 0 else videoW, if (cropped) 0 else videoH)
    }

    fun applySubtitleStyle() {
        val edgeType = if (SubStyle.border.value > 0.0) {
            CaptionStyleCompat.EDGE_TYPE_OUTLINE
        } else {
            CaptionStyleCompat.EDGE_TYPE_NONE
        }
        subtitleView.setStyle(
            CaptionStyleCompat(
                SubStyle.textColor.value,
                Color.TRANSPARENT,
                Color.TRANSPARENT,
                edgeType,
                SubStyle.edgeColor.value,
                null,
            )
        )
        val fracSize = (SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * SubStyle.scale.value.toFloat())
            .coerceIn(0.02f, 0.16f)
        subtitleView.setFractionalTextSize(fracSize)
        val pad = (0.05f + SubStyle.bottomPadFraction(SubStyle.position.value) * 0.5f).coerceIn(0.02f, 0.6f)
        subtitleView.setBottomPaddingFraction(pad)
        SubStyle.pushToLibass()
        libassView.requestForceRedraw()
    }

    fun listTracks(kind: String): List<Triple<String, String?, String>> {
        val want = if (kind == "audio") C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
        val out = ArrayList<Triple<String, String?, String>>()
        if (want == C.TRACK_TYPE_TEXT) out.add(Triple(TRACK_OFF, null, "关闭字幕"))
        player.currentTracks.groups.forEachIndexed { gi, g ->
            if (g.type != want) return@forEachIndexed
            for (ti in 0 until g.length) {
                val f = g.getTrackFormat(ti)
                val name = listOfNotNull(
                    f.label,
                    f.language,
                    if (Libass.isAss(f)) "ASS" else null,
                ).joinToString(" · ").ifBlank { "轨道 ${gi + 1}-${ti + 1}" }
                out.add(Triple("$gi:$ti", f.language, name))
            }
        }
        return out
    }

    fun currentTrackId(kind: String): String? {
        val want = if (kind == "audio") C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
        player.currentTracks.groups.forEachIndexed { gi, g ->
            if (g.type != want) return@forEachIndexed
            for (ti in 0 until g.length) {
                if (g.isTrackSelected(ti)) return "$gi:$ti"
            }
        }
        return if (want == C.TRACK_TYPE_TEXT) TRACK_OFF else null
    }

    fun selectTrack(kind: String, id: String) {
        val text = C.TRACK_TYPE_TEXT
        if (id == TRACK_OFF) {
            subOff = true
            Libass.deactivate()
            subtitleView.setCues(emptyList())
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                .clearOverridesOfType(text)
                .setTrackTypeDisabled(text, true)
                .build()
            return
        }
        val gi = id.substringBefore(':').toIntOrNull() ?: return
        val ti = id.substringAfter(':').toIntOrNull() ?: return
        val g = player.currentTracks.groups.getOrNull(gi) ?: return
        if (ti !in 0 until g.length) return
        if (g.type == text) subOff = false
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(g.type, false)
            .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, ti))
            .build()
        if (g.type == text && !Libass.isAss(g.getTrackFormat(ti))) {
            Libass.deactivate()
        }
    }

    fun mountLocalSubtitle(localPath: String, title: String, ext: String): Boolean {
        val curItem = player.currentMediaItem ?: return false
        val low = ext.lowercase().removePrefix(".")
        if ((low == "ass" || low == "ssa") && Libass.available) {
            val bytes = runCatching { File(localPath).readBytes() }.getOrNull() ?: return false
            if (Libass.activateFile(localPath, bytes, FONTS_DIR)) {
                libassView.requestForceRedraw()
                return true
            }
        }
        val pos = player.currentPosition
        val play = player.playWhenReady
        val mime = when (low) {
            "vtt", "webvtt" -> MimeTypes.TEXT_VTT
            "ass", "ssa" -> MimeTypes.TEXT_SSA
            "ttml", "xml" -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
        val uri = Uri.fromFile(File(localPath))
        val existing = curItem.localConfiguration?.subtitleConfigurations.orEmpty()
            .filterNot { it.uri == uri }
        val newCfg = MediaItem.SubtitleConfiguration.Builder(uri)
            .setMimeType(mime)
            .setLabel(title.ifBlank { File(localPath).name })
            .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
            .build()
        val updated = curItem.buildUpon()
            .setSubtitleConfigurations(existing + newCfg)
            .build()
        subOff = false
        pendingInitialSeekMs = C.TIME_UNSET
        player.setMediaItem(updated, pos)
        player.prepare()
        player.playWhenReady = play
        return true
    }

    fun release() {
        if (released) return
        released = true
        pendingInitialSeekMs = C.TIME_UNSET
        libassView.stop(recycleBitmap = true)
        Libass.deactivate()
        subtitleView.setCues(emptyList())
        bridge.detach()
        runCatching { player.removeListener(listener) }
        runCatching { player.stop() }
        runCatching { player.clearVideoSurfaceView(surfaceView) }
        runCatching { player.release() }
    }

    private fun extractVideoSize(tracks: Tracks): Triple<Int, Int, Float>? {
        val f = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { g -> (0 until g.length).map { g.getTrackFormat(it) } }
            .firstOrNull { it.width > 0 && it.height > 0 } ?: return null
        val par = if (f.pixelWidthHeightRatio > 0f) f.pixelWidthHeightRatio else 1f
        return Triple(f.width, f.height, f.width * par / f.height)
    }

    private fun pickFallbackSubtitle(tracks: Tracks) {
        if (subOff) return
        val texts = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        if (texts.isEmpty() || texts.any { it.isSelected }) return
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(texts.first().mediaTrackGroup, 0))
            .build()
    }

    private fun syncLibassTrack(tracks: Tracks) {
        if (!Libass.available || subOff) {
            Libass.deactivate()
            return
        }
        val sel = tracks.groups
            .filter { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
            .flatMap { g -> (0 until g.length).filter { g.isTrackSelected(it) }.map { g.getTrackFormat(it) } }
            .firstOrNull()
        if (sel != null && Libass.isAss(sel)) {
            if (Libass.activateTrack(sel.id ?: "ass", FONTS_DIR)) {
                libassView.requestForceRedraw()
                return
            }
        }
        if (sel != null && !Libass.isAss(sel)) {
            Libass.deactivate()
        }
    }

    private suspend fun loadExternalAss(subs: JsonElement) = withContext(Dispatchers.IO) {
        if (!Libass.available) return@withContext
        val ordered = subs.arr().mapNotNull { it.obj() }.sortedByDescending { it.bool("is_default") }
        for (o in ordered) {
            val u = o.str("url")?.takeIf { it.isNotBlank() } ?: continue
            val bytes = runCatching {
                val c = URL(u).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 15000
                c.setRequestProperty("User-Agent", "LinPlayer/${BuildConfig.VERSION_NAME}")
                c.inputStream.use { it.readBytes() }
            }.getOrNull() ?: continue
            if (bytes.isEmpty() || bytes.size > (4 shl 20)) continue
            val head = String(bytes, 0, minOf(bytes.size, 512), Charsets.UTF_8)
            if (!head.contains("[Script Info]") && !head.contains("[V4+ Styles]") && !head.contains("[V4 Styles]")) {
                continue
            }
            if (Libass.activateFile(u, bytes, FONTS_DIR)) return@withContext
        }
    }

    private suspend fun loadEmbeddedFonts(url: String) = withContext(Dispatchers.IO) {
        if (!Libass.available) return@withContext
        val ua = "LinPlayer/${BuildConfig.VERSION_NAME}"
        val fonts = runCatching { MkvFonts.extract(MkvFonts.ranged(url, ua)) }.getOrDefault(emptyList())
        if (fonts.isNotEmpty()) {
            Libass.addFonts(fonts)
        }
    }

    private fun computeVideoRect(boxW: Int, boxH: Int, ar: Float, fit: VideoFit): Pair<Int, Int> {
        if (fit == VideoFit.Stretch) return boxW to boxH
        val targetAr = when (fit) {
            VideoFit.R4x3 -> 4f / 3f
            VideoFit.R16x9 -> 16f / 9f
            else -> ar
        }
        if (targetAr <= 0f || !targetAr.isFinite()) return boxW to boxH
        val boxAr = boxW.toFloat() / boxH.toFloat()
        val heightBound = if (fit == VideoFit.Cover) boxAr < targetAr else boxAr > targetAr
        return if (heightBound) {
            (boxH * targetAr).roundToInt().coerceAtLeast(1) to boxH
        } else {
            boxW to (boxW / targetAr).roundToInt().coerceAtLeast(1)
        }
    }
}
