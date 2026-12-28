package xyz.linplayer.app.ui.player

import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.DisposableEffect
import android.content.pm.ActivityInfo
import android.app.Activity
import xyz.linplayer.app.player.ExoMediaMeta
import xyz.linplayer.app.player.ExoEventBridge
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.Item
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.isLocalOrCloudKind
import kotlin.math.abs
import kotlin.math.roundToLong
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal const val OSD_HIDE_MS = 5000L

/**
 * 定方向要攒够的距离。
 *
 * ★ 比系统的 touchSlop(约 8dp,那是「算不算拖动」的阈值)大得多 ——
 *   这里要判的是「往哪个方向拖」,而人起手的那一小段几乎必然是斜的。
 */
internal val DRAG_SLOP = 28.dp

/**
 * 竖滑走完整个量程要划几屏。1.4 = 比一屏还多划四成。
 *
 * ★ 1.0(上一版)意味着划过半屏音量就从 0 到满,而看片时手是搭在屏幕上的,
 *   稍微一动就是一大格 —— 用户说的「太敏感、拖泥带水」有一半是这个数。
 */
internal const val VERTICAL_TRAVEL = 1.4f

/** 手势方向。定下来就不再改。 */
internal enum class DragAxis { H, V }

/**
 * 这一次手势往哪个方向走。`null` = 还没攒够,继续攒。
 *
 * ☠ 判据是「**累计**位移谁先攒够」,不是「这一帧谁大」。后者每帧重判,
 *   手指稍斜就在两个方向之间来回跳 —— 那正是「左右滑顺带把音量也调了」。
 * ★ [ratio] 要求主方向比副方向多出一截:45° 斜划什么都不该触发,
 *   而不是随机落到其中一边。
 */
internal fun lockAxis(dx: Float, dy: Float, slop: Float, ratio: Float = 1.7f): DragAxis? {
    val ax = kotlin.math.abs(dx)
    val ay = kotlin.math.abs(dy)
    return when {
        ax >= slop && ax >= ay * ratio -> DragAxis.H
        ay >= slop && ay >= ax * ratio -> DragAxis.V
        else -> null
    }
}

/** 转屏没落定就一直黑着不行,这是上限。分屏 / 折叠屏上方向请求可能根本不生效。 */
internal const val TurnGiveUpMs = 900L

/** 退场时给系统转屏留的那一下。它只要够系统拍下「转之前那一帧」就行。 */
internal const val TurnSettleMs = 150L

/**
 * 现在这个方向和想要的方向对不上,也就是「正在转 / 马上要转」。
 *
 * `want == null` 是**不知道**(strm / 网盘源拿不到宽高),那时什么都不做 ——
 * 不知道方向却把界面黑起来,是拿一个猜测去换一段黑屏。
 */
internal fun turningTo(want: Boolean?, portrait: Boolean): Boolean =
    want != null && want != !portrait

internal val SPEED_PRESETS = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0)

/** 播放器上的统一深色玻璃底色（不受浅色主题影响，保证视频画面上的高对比度）。 */
internal val OsdGlassBg = Color(0xCC101012)
internal val OsdHudBg = Color(0xE0101012)

internal data class SkipRange(val start: Double, val end: Double)

internal sealed interface GestureHud {
    data class Brightness(val value: Float) : GestureHud
    data class Volume(val value: Float) : GestureHud
    data class Seek(val target: Double, val delta: Double) : GestureHud
    data object Boost2x : GestureHud
}

internal fun formatSpeed(v: Double): String {
    val s = "%.2f".format(Locale.US, v).trimEnd('0').trimEnd('.')
    return if (s.contains('.')) "${s}x" else "${s}.0x"
}

internal fun currentClockText(): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())


@Composable
internal fun PlayerMediaInfoReporter(
    app: xyz.linplayer.app.data.AppState,
    exo: androidx.media3.exoplayer.ExoPlayer?,
    activeItemId: String,
    versionId: String?,
    engine: String,
    exoLoadTick: Int,
    everMoved: Boolean,
    duration: Double,
) {
    // 播放期真实元信息回填（LOCAL-SCRAPER-SPEC §7 & §10.2）：
    // libmpv 与 Media3 均在媒体时长/轨道就绪后异步上报一次 localmedia.reportMediaInfo，异常静默不影响播放。
    var reportedMediaKey by remember(activeItemId, engine, exoLoadTick) { mutableStateOf<String?>(null) }
    LaunchedEffect(activeItemId, engine, exoLoadTick, everMoved, duration > 0) {
        val sess = app.session.value ?: return@LaunchedEffect
        if (!isLocalOrCloudKind(sess.sourceKind)) return@LaunchedEffect
        val key = "$engine:$activeItemId:$exoLoadTick"
        if (reportedMediaKey == key) return@LaunchedEffect
        if (!everMoved && duration <= 0.0) return@LaunchedEffect

        if (exo != null) {
            // Media3 (ExoPlayer) 路径：等待轨道和时长就绪
            var attempts = 0
            while (attempts < 10 && (exo.duration <= 0L && exo.videoSize.height <= 0)) {
                delay(400)
                attempts++
            }
            val durSecs = exo.duration.takeIf { it > 0L }?.let { it / 1000.0 } ?: duration
            val vFmt = exo.videoFormat
            val vw = (vFmt?.width?.takeIf { it > 0 } ?: exo.videoSize.width).toLong()
            val vh = (vFmt?.height?.takeIf { it > 0 } ?: exo.videoSize.height).toLong()
            if (durSecs <= 0.0 && vh <= 0L) return@LaunchedEffect

            val vCodec = (vFmt?.codecs ?: vFmt?.sampleMimeType).orEmpty()
            val vBitrate = (vFmt?.bitrate?.takeIf { it > 0 } ?: 0).toLong()
            val container = vFmt?.containerMimeType?.substringAfter('/')?.lowercase().orEmpty()
            val vRange = when (vFmt?.colorInfo?.colorTransfer) {
                androidx.media3.common.C.COLOR_TRANSFER_ST2084 -> "HDR10"
                androidx.media3.common.C.COLOR_TRANSFER_HLG -> "HLG"
                else -> if (vCodec.contains("dvhe", ignoreCase = true) || vCodec.contains("dvh1", ignoreCase = true)) "DV" else "SDR"
            }
            val audioList = mutableListOf<JsonObject>()
            val subList = mutableListOf<JsonObject>()
            var aIdx = 0
            var sIdx = 0
            runCatching {
                exo.currentTracks.groups.forEach { grp ->
                    for (i in 0 until grp.length) {
                        val fmt = grp.getTrackFormat(i)
                        when (grp.type) {
                            androidx.media3.common.C.TRACK_TYPE_AUDIO -> {
                                audioList += JsonObject(buildMap {
                                    put("index", JsonPrimitive(aIdx++))
                                    put("codec", JsonPrimitive((fmt.codecs ?: fmt.sampleMimeType).orEmpty()))
                                    fmt.language?.takeIf { it.isNotBlank() }?.let { put("language", JsonPrimitive(it)) }
                                    fmt.label?.takeIf { it.isNotBlank() }?.let { put("title", JsonPrimitive(it)) }
                                    if (fmt.channelCount > 0) put("channels", JsonPrimitive(fmt.channelCount))
                                })
                            }
                            androidx.media3.common.C.TRACK_TYPE_TEXT -> {
                                subList += JsonObject(buildMap {
                                    put("index", JsonPrimitive(sIdx++))
                                    put("codec", JsonPrimitive((fmt.codecs ?: fmt.sampleMimeType).orEmpty()))
                                    fmt.language?.takeIf { it.isNotBlank() }?.let { put("language", JsonPrimitive(it)) }
                                    fmt.label?.takeIf { it.isNotBlank() }?.let { put("title", JsonPrimitive(it)) }
                                })
                            }
                        }
                    }
                }
            }
            reportedMediaKey = key
            app.bg.launch {
                runCatching {
                    val payload = buildMap<String, Any> {
                        put("server_id", sess.server)
                        put("item_id", activeItemId)
                        put("file_id", versionId ?: activeItemId)
                        put("duration_secs", durSecs)
                        if (vw > 0) put("video_width", vw)
                        if (vh > 0) put("video_height", vh)
                        if (vCodec.isNotBlank()) put("video_codec", vCodec)
                        put("video_range", vRange)
                        if (vBitrate > 0) put("bitrate", vBitrate)
                        if (container.isNotBlank()) put("container", container)
                        if (audioList.isNotEmpty()) put("audio_tracks", JsonArray(audioList))
                        if (subList.isNotEmpty()) put("sub_tracks", JsonArray(subList))
                    }
                    app.call("localmedia.reportMediaInfo", args(*payload.toList().toTypedArray()))
                }
            }
        } else {
            // libmpv 路径：从 player.opts 与 player.tracks 采样一次真实元信息
            delay(800)
            val opts = runCatching { app.call("player.opts") }.getOrNull().obj()
            val tracks = runCatching { app.call("player.tracks") }.getOrNull().arr()
            val vw = opts.str("dwidth")?.toDoubleOrNull()?.toLong() ?: opts.long("dwidth") ?: 0L
            val vh = opts.str("dheight")?.toDoubleOrNull()?.toLong() ?: opts.long("dheight") ?: 0L
            val vCodec = opts.str("video-codec").orEmpty()
            if (duration <= 0.0 && vh <= 0L) return@LaunchedEffect

            val audioList = mutableListOf<JsonObject>()
            val subList = mutableListOf<JsonObject>()
            tracks.forEach { el ->
                val t = el.obj() ?: return@forEach
                val kind = t.str("kind").orEmpty()
                val idx = (t.long("ff_index") ?: t.long("id") ?: 0L).toInt()
                val obj = JsonObject(buildMap {
                    put("index", JsonPrimitive(idx))
                    put("codec", JsonPrimitive(t.str("codec").orEmpty()))
                    t.str("lang")?.takeIf { it.isNotBlank() }?.let { put("language", JsonPrimitive(it)) }
                    t.str("title")?.takeIf { it.isNotBlank() }?.let { put("title", JsonPrimitive(it)) }
                })
                when (kind) {
                    "audio" -> audioList += obj
                    "sub" -> subList += obj
                }
            }
            reportedMediaKey = key
            app.bg.launch {
                runCatching {
                    val payload = buildMap<String, Any> {
                        put("server_id", sess.server)
                        put("item_id", activeItemId)
                        put("file_id", versionId ?: activeItemId)
                        put("duration_secs", duration)
                        if (vw > 0) put("video_width", vw)
                        if (vh > 0) put("video_height", vh)
                        if (vCodec.isNotBlank()) put("video_codec", vCodec)
                        if (audioList.isNotEmpty()) put("audio_tracks", JsonArray(audioList))
                        if (subList.isNotEmpty()) put("sub_tracks", JsonArray(subList))
                    }
                    app.call("localmedia.reportMediaInfo", args(*payload.toList().toTypedArray()))
                }
            }
        }
    }
}


@Composable
internal fun PlayerWatchPartySyncEffects(
    app: xyz.linplayer.app.data.AppState,
    wp: JsonObject?,
    wpConnected: Boolean,
    wpIsHost: Boolean,
    wpPhase: String,
    wpRevision: Long,
    wpSnapshotWallMs: Long,
    everMoved: Boolean,
    paused: Boolean,
    buffering: Boolean,
    ringSpeedOpen: Boolean,
    panel: String?,
    latestPosition: () -> Double,
    latestPaused: () -> Boolean,
    latestSpeed: () -> Double,
    latestWpRevision: () -> Long,
    onSuppressOutbound: (Boolean) -> Unit,
    onEmitHostPlayback: (posSecs: Double, wantPaused: Boolean, wantSpeed: Double, stateOverride: String?) -> Unit,
    onSeekFromSync: (Double) -> Unit,
    onPauseFromSync: (Boolean) -> Unit,
    onSpeedFromSync: (Double) -> Unit,
    onCloseWatchPartyPanel: () -> Unit,
) {
    var lastHostAlignRev by remember { mutableLongStateOf(-1L) }
    var lastMemberSeekAtMs by remember { mutableLongStateOf(0L) }
    var lastWpStatusSent by remember { mutableStateOf<String?>(null) }
    var wpHostKickedOff by remember { mutableStateOf(false) }
    var wpWasRingSpeedOpen by remember { mutableStateOf(false) }

    // 圆环倍速拖动结束时补发一次最终倍速，确保与成员端精确一致
    LaunchedEffect(ringSpeedOpen, wpConnected, wpIsHost) {
        if (wpWasRingSpeedOpen && !ringSpeedOpen && wpConnected && wpIsHost) {
            onEmitHostPlayback(latestPosition(), latestPaused(), latestSpeed(), null)
        }
        wpWasRingSpeedOpen = ringSpeedOpen
    }

    // 同看面板在断开连接后自动关闭
    LaunchedEffect(wpConnected, panel) {
        if (!wpConnected && panel == "watchparty") {
            onCloseWatchPartyPanel()
        }
    }

    // 房主：处理新成员加入引发的 aligning 对齐暂停，以及 preparing 状态首次起播
    LaunchedEffect(wp, wpConnected, wpIsHost, everMoved, paused) {
        if (!wpConnected || !wpIsHost) {
            wpHostKickedOff = false
            return@LaunchedEffect
        }
        if (wpPhase == "aligning" && wpRevision > 0L && lastHostAlignRev != wpRevision) {
            lastHostAlignRev = wpRevision
            onSuppressOutbound(true)
            try {
                onPauseFromSync(true)
            } finally {
                onSuppressOutbound(false)
            }
            onEmitHostPlayback(latestPosition(), true, latestSpeed(), "paused")
            app.toast("有新成员加入同看，已自动暂停对齐进度")
        } else if (wpPhase == "preparing" && everMoved && !paused && !wpHostKickedOff) {
            wpHostKickedOff = true
            onEmitHostPlayback(latestPosition(), false, latestSpeed(), "playing")
        } else if (wpPhase != "preparing") {
            wpHostKickedOff = false
        }
    }

    // 成员：监听房间快照自动对齐播放态、倍速与进度（drift > 1.8s）
    LaunchedEffect(wp, everMoved) {
        val snap = wp ?: return@LaunchedEffect
        if (!snap.bool("connected") || isWatchPartyHost(snap) || !everMoved) return@LaunchedEffect
        val phase = snap.str("phase").orEmpty()
        val posMs = snap.long("position_ms") ?: 0L
        val serverMs = snap.long("server_ms") ?: 0L
        val clockOffsetMs = snap.long("clock_offset_ms") ?: 0L
        val rate = (snap.dbl("rate") ?: 1.0).takeIf { it > 0.0 }?.coerceIn(0.25, 3.0) ?: 1.0
        val wantPaused = phase != "playing"
        val targetMs = if (phase == "playing") {
            val elapsed = if (serverMs > 0L) {
                val estServerNow = System.currentTimeMillis() + clockOffsetMs
                (estServerNow - serverMs).coerceAtLeast(0L)
            } else {
                (System.currentTimeMillis() - wpSnapshotWallMs).coerceAtLeast(0L)
            }
            posMs + (elapsed * rate).roundToLong()
        } else {
            posMs
        }.coerceAtLeast(0L)

        val localPosMs = (latestPosition().coerceAtLeast(0.0) * 1000.0).roundToLong()
        val driftMs = abs(localPosMs - targetMs)
        val nowMs = System.currentTimeMillis()
        val needSeek = driftMs > 1800L && nowMs - lastMemberSeekAtMs >= 1800L
        val needRate = abs(rate - latestSpeed()) > 0.05
        val needPause = wantPaused != latestPaused()

        if (!needSeek && !needRate && !needPause) return@LaunchedEffect

        onSuppressOutbound(true)
        try {
            if (needSeek) {
                lastMemberSeekAtMs = nowMs
                onSeekFromSync(targetMs / 1000.0)
            }
            if (needRate) {
                onSpeedFromSync(rate)
            }
            if (needPause) {
                onPauseFromSync(wantPaused)
            }
        } finally {
            onSuppressOutbound(false)
        }
    }

    // 周期性上报客户端就绪 / 缓冲状态（状态变化时立即上报，其余每 ~3 秒心跳）
    LaunchedEffect(wpConnected, buffering) {
        if (!wpConnected) {
            lastWpStatusSent = null
            return@LaunchedEffect
        }
        val statusValue = if (buffering) "buffering" else "ready"
        val sendStatus: suspend () -> Unit = {
            val posMs = (latestPosition().coerceAtLeast(0.0) * 1000.0).roundToLong().coerceAtMost(604_800_000L)
            val rev = latestWpRevision()
            val payload = buildList<Pair<String, Any>> {
                add("type" to "status")
                add("status" to statusValue)
                add("position_ms" to posMs)
                if (rev > 0L) add("revision" to rev)
            }
            runCatching { app.call("uhd.watchPartyControl", args(*payload.toList().toTypedArray())) }
            lastWpStatusSent = statusValue
        }
        if (lastWpStatusSent != statusValue) {
            sendStatus()
        }
        while (true) {
            delay(3000)
            sendStatus()
        }
    }
}

@Composable
internal fun PlayerMetadataEffects(
    app: xyz.linplayer.app.data.AppState,
    activeItemId: String,
    activeTitle: String,
    hasExternalSrc: Boolean,
    duration: Double,
    exoBridge: ExoEventBridge?,
    onChapterInfoLoaded: (intro: SkipRange?, outro: SkipRange?, skipAuto: Boolean, markers: List<Double>) -> Unit,
    onEpisodeInfoLoaded: (hasEpisodes: Boolean, prev: Item?, next: Item?) -> Unit,
) {
    LaunchedEffect(activeItemId, duration > 0) {
        if (hasExternalSrc || duration <= 0) return@LaunchedEffect
        val info = runCatching {
            app.call("player.chapterInfo", args("item_id" to activeItemId, "runtime_secs" to duration))
        }.getOrNull().obj() ?: return@LaunchedEffect
        val intro = info["intro"].obj()?.let { o ->
            val s = o.dbl("start") ?: return@let null
            val e = o.dbl("end") ?: return@let null
            if (e > s) SkipRange(s, e) else null
        }
        val outro = info["outro"].obj()?.let { o ->
            val s = o.dbl("start") ?: return@let null
            val e = o.dbl("end") ?: return@let null
            if (e > s) SkipRange(s, e) else null
        }
        val chStarts = info["chapters"].arr().mapNotNull { it.obj().dbl("start_secs") }.filter { it > 1.0 }
        val markers = buildList {
            addAll(chStarts)
            intro?.let { add(it.start); add(it.end) }
            outro?.let { add(it.start); add(it.end) }
        }.distinct().sorted()
        onChapterInfoLoaded(intro, outro, info.bool("skip_auto"), markers)
    }

    LaunchedEffect(activeItemId) {
        if (hasExternalSrc) {
            onEpisodeInfoLoaded(false, null, null)
            return@LaunchedEffect
        }
        val d = runCatching { app.call("emby.itemDetail", args("item_id" to activeItemId)) }
            .getOrNull().obj()
        if (d != null) {
            exoBridge?.updateMeta(
                ExoMediaMeta(
                    itemId = activeItemId,
                    title = d.str("name").takeUnless { it.isNullOrBlank() } ?: activeTitle,
                    seriesName = d.str("series_name").orEmpty(),
                    season = d.long("season_no")?.toInt() ?: 0,
                    episode = d.long("episode_no")?.toInt() ?: 0,
                )
            )
        }
        val season = d.str("season_id")
        if (season != null) {
            val eps = Item.list(runCatching {
                app.call("emby.seasonEpisodes", args("parent_id" to season, "limit" to 40))
            }.getOrNull())
            val idx = eps.indexOfFirst { it.id == activeItemId }
            val prev = if (idx > 0) eps[idx - 1] else null
            val next = if (idx >= 0 && idx + 1 < eps.size) eps[idx + 1] else null
            onEpisodeInfoLoaded(true, prev, next)
        } else {
            onEpisodeInfoLoaded(false, null, null)
        }
    }
}

@Composable
internal fun PlayerEngineStatusEffects(
    app: xyz.linplayer.app.data.AppState,
    exo: androidx.media3.exoplayer.ExoPlayer?,
    engine: String,
    activeItemId: String,
    exoLoadTick: Int,
    getPosition: () -> Double,
    getDuration: () -> Double,
    getEverMoved: () -> Boolean,
    getOpenFailed: () -> Boolean,
    onEverMoved: () -> Unit,
    onPosition: (Double) -> Unit,
    onBufferedPosition: (Double) -> Unit,
    onDuration: (Double) -> Unit,
    onPaused: (Boolean) -> Unit,
    onBuffering: (Boolean) -> Unit,
    onError: (String) -> Unit,
    onEnded: () -> Unit,
) {
    // ExoPlayer 4 Hz 状态轮询（在 exo.load 完成并递增 exoLoadTick 后启动，避免重试时读到旧 playerError）
    LaunchedEffect(exo, activeItemId, exoLoadTick) {
        val e = exo ?: return@LaunchedEffect
        if (exoLoadTick == 0) return@LaunchedEffect
        while (true) {
            val p = e.currentPosition / 1000.0
            if (advancedNaturally(getPosition(), p)) onEverMoved()
            onPosition(p)
            e.bufferedPosition.takeIf { it > 0 }?.let { onBufferedPosition(it / 1000.0) }
            e.duration.takeIf { it > 0 }?.let { onDuration(it / 1000.0) }
            onPaused(!e.playWhenReady)
            onBuffering(e.playbackState == androidx.media3.common.Player.STATE_BUFFERING)
            e.playerError?.let { err ->
                onError("ExoPlayer:" + (err.errorCodeName) + " " + (err.message ?: ""))
                return@LaunchedEffect
            }
            if (e.playbackState == androidx.media3.common.Player.STATE_ENDED) {
                onEnded()
                return@LaunchedEffect
            }
            delay(250)
        }
    }

    // 补帧撤档事件
    LaunchedEffect(engine) {
        if (exo != null) return@LaunchedEffect
        app.core.events.collect { ev ->
            if (ev.name != "player.interpReverted") return@collect
            app.toast((ev.data as? JsonObject).str("note") ?: "补帧已关闭", ToastKind.Error)
        }
    }

    // 订阅 mpv player.status(4 Hz) + 1 Hz RPC 补充缓冲进度
    LaunchedEffect(engine) {
        if (exo != null) return@LaunchedEffect
        launch {
            while (true) {
                val st = runCatching { app.call("player.status") }.getOrNull().obj()
                val buf = st?.dbl("buffered")
                    ?: st?.dbl("buffered_position")
                    ?: st?.dbl("demuxer_cache_time")
                    ?: st?.dbl("cache_end")
                    ?: st?.dbl("cache_duration")?.let { getPosition() + it }
                if (buf != null && buf >= 0.0) onBufferedPosition(buf)
                delay(1000)
            }
        }
        app.core.events.collect { ev ->
            if (ev.name == "player.error") {
                if (!getOpenFailed()) {
                    val msg = (ev.data as? JsonObject).str("message")?.takeIf { it.isNotBlank() }
                    onError(msg ?: failureDiag(app))
                }
                return@collect
            }
            if (ev.name != "player.status") return@collect
            val o = ev.data as? JsonObject
            val p = o.dbl("position") ?: 0.0
            if (advancedNaturally(getPosition(), p)) onEverMoved()
            onPosition(p)
            val buf = o.dbl("buffered_position")
                ?: o.dbl("buffered")
                ?: o.dbl("demuxer_cache_time")
                ?: o.dbl("cache_end")
                ?: o.dbl("cache_duration")?.let { p + it }
            if (buf != null && buf >= 0.0) onBufferedPosition(buf)
            onDuration(o.dbl("duration") ?: getDuration())
            onPaused(o.bool("paused"))
            onBuffering(o.bool("buffering"))
            if (o.bool("eof")) {
                if (getEverMoved()) onEnded() else onError(failureDiag(app))
            }
        }
    }
}

@Composable
internal fun PlayerAutoSkipEffect(
    app: xyz.linplayer.app.data.AppState,
    activeItemId: String,
    introRange: SkipRange?,
    outroRange: SkipRange?,
    skipAuto: Boolean,
    paused: Boolean,
    wpConnected: Boolean,
    wpIsHost: Boolean,
    nextEpisode: Item?,
    getPosition: () -> Double,
    onSeek: (Double) -> Unit,
    onNextEpisode: (Item) -> Unit,
) {
    var skippedIntro by remember(activeItemId) { mutableStateOf(false) }
    var skippedOutro by remember(activeItemId) { mutableStateOf(false) }
    LaunchedEffect(activeItemId, introRange, outroRange, skipAuto, paused, wpConnected, wpIsHost) {
        if (!skipAuto || paused || (wpConnected && !wpIsHost)) return@LaunchedEffect
        val intro = introRange
        val outro = outroRange
        if (intro == null && outro == null) return@LaunchedEffect
        snapshotFlow { getPosition().toLong() }
            .distinctUntilChanged()
            .collect {
                val pos = getPosition()
                if (intro != null && !skippedIntro && pos in intro.start..(intro.end - 1.5)) {
                    skippedIntro = true
                    onSeek(intro.end)
                    app.toast("已跳过片头")
                }
                if (outro != null && !skippedOutro && pos in outro.start..(outro.end - 1.5)) {
                    skippedOutro = true
                    if (nextEpisode != null) {
                        onNextEpisode(nextEpisode)
                        app.toast("已跳过片尾 · 播放下一集")
                    } else {
                        onSeek(outro.end)
                        app.toast("已跳过片尾")
                    }
                }
            }
    }
}

@Composable
internal fun PlayerOrientationEffect(
    app: xyz.linplayer.app.data.AppState,
    activity: Activity?,
    routeItemId: String,
    routeAr: Float,
    wantLandscape: Boolean?,
    turning: Boolean,
    onDetectedAspect: (landscape: Boolean, ar: Float) -> Unit,
    onTurnGaveUp: () -> Unit,
) {
    LaunchedEffect(routeItemId) {
        if (routeAr > 0f) return@LaunchedEffect
        val v = runCatching { app.call("emby.itemMedia", args("item_id" to routeItemId)) }
            .getOrNull().arr().firstOrNull().obj()
        val vid = v?.get("streams").arr().map { it.obj() }
            .firstOrNull { it.str("type_") == "Video" }
        val w = vid.long("width") ?: return@LaunchedEffect
        val h = vid.long("height") ?: return@LaunchedEffect
        if (w > 0 && h > 0) {
            onDetectedAspect(w > h, w.toFloat() / h)
        }
    }
    DisposableEffect(wantLandscape) {
        val a = activity
        val want = wantLandscape
        if (a != null && want != null) {
            a.requestedOrientation = if (want)
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        onDispose {
            a?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    LaunchedEffect(turning) {
        if (turning) {
            delay(TurnGiveUpMs)
            onTurnGaveUp()
        }
    }
}
