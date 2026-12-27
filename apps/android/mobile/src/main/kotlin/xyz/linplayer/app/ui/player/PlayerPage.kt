package xyz.linplayer.app.ui.player

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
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
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.fmtTime
import xyz.linplayer.app.ui.pages.isLocalOrCloudKind
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.LpTheme
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale
import xyz.linplayer.app.ui.theme.lpTween
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val OSD_HIDE_MS = 5000L

/**
 * 定方向要攒够的距离。
 *
 * ★ 比系统的 touchSlop(约 8dp,那是「算不算拖动」的阈值)大得多 ——
 *   这里要判的是「往哪个方向拖」,而人起手的那一小段几乎必然是斜的。
 */
private val DRAG_SLOP = 28.dp

/**
 * 竖滑走完整个量程要划几屏。1.4 = 比一屏还多划四成。
 *
 * ★ 1.0(上一版)意味着划过半屏音量就从 0 到满,而看片时手是搭在屏幕上的,
 *   稍微一动就是一大格 —— 用户说的「太敏感、拖泥带水」有一半是这个数。
 */
private const val VERTICAL_TRAVEL = 1.4f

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
private const val TurnGiveUpMs = 900L

/** 退场时给系统转屏留的那一下。它只要够系统拍下「转之前那一帧」就行。 */
private const val TurnSettleMs = 150L

/**
 * 现在这个方向和想要的方向对不上,也就是「正在转 / 马上要转」。
 *
 * `want == null` 是**不知道**(strm / 网盘源拿不到宽高),那时什么都不做 ——
 * 不知道方向却把界面黑起来,是拿一个猜测去换一段黑屏。
 */
internal fun turningTo(want: Boolean?, portrait: Boolean): Boolean =
    want != null && want != !portrait

private val SPEED_PRESETS = listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0)

/** 播放器上的统一深色玻璃底色（不受浅色主题影响，保证视频画面上的高对比度）。 */
private val OsdGlassBg = Color(0xCC101012)
private val OsdHudBg = Color(0xE0101012)

private data class SkipRange(val start: Double, val end: Double)

private sealed interface GestureHud {
    data class Brightness(val value: Float) : GestureHud
    data class Volume(val value: Float) : GestureHud
    data class Seek(val target: Double, val delta: Double) : GestureHud
    data object Boost2x : GestureHud
}

private fun formatSpeed(v: Double): String {
    val s = "%.2f".format(Locale.US, v).trimEnd('0').trimEnd('.')
    return if (s.contains('.')) "${s}x" else "${s}.0x"
}

private fun currentClockText(): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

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
    var lastHostAlignRev by remember { mutableLongStateOf(-1L) }
    var lastMemberSeekAtMs by remember { mutableLongStateOf(0L) }
    var lastHostSpeedEmitAtMs by remember { mutableLongStateOf(0L) }
    var lastGuestSeekToastMs by remember { mutableLongStateOf(0L) }
    var lastWpStatusSent by remember { mutableStateOf<String?>(null) }
    var wpHostKickedOff by remember { mutableStateOf(false) }
    var wpWasRingSpeedOpen by remember { mutableStateOf(false) }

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
    LaunchedEffect(activeItemId) { startDanmakuFor(app, activeItemId) }

    // 章节与片头/片尾跳过区间
    var introRange by remember(activeItemId) { mutableStateOf<SkipRange?>(null) }
    var outroRange by remember(activeItemId) { mutableStateOf<SkipRange?>(null) }
    var skipAuto by remember(activeItemId) { mutableStateOf(false) }
    var skippedIntro by remember(activeItemId) { mutableStateOf(false) }
    var skippedOutro by remember(activeItemId) { mutableStateOf(false) }
    var chapterMarkers by remember(activeItemId) { mutableStateOf<List<Double>>(emptyList()) }

    LaunchedEffect(activeItemId, duration > 0) {
        if (route.src != null || duration <= 0) return@LaunchedEffect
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
        introRange = intro
        outroRange = outro
        skipAuto = info.bool("skip_auto")
        chapterMarkers = buildList {
            addAll(chStarts)
            intro?.let { add(it.start); add(it.end) }
            outro?.let { add(it.start); add(it.end) }
        }.distinct().sorted()
    }

    /** 跟手 seek 的预览值（手势或进度条拖动）。**松手才发命令**。 */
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
    var reportSending by remember { mutableStateOf(false) }
    var reportSent by remember { mutableStateOf(false) }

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
    LaunchedEffect(activeItemId) {
        if (route.src != null) {
            hasEpisodes = false
            prevEpisode = null
            nextEpisode = null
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
        hasEpisodes = season != null
        if (season != null) {
            val eps = Item.list(runCatching {
                app.call("emby.seasonEpisodes", args("parent_id" to season, "limit" to 40))
            }.getOrNull())
            val idx = eps.indexOfFirst { it.id == activeItemId }
            prevEpisode = if (idx > 0) eps[idx - 1] else null
            nextEpisode = if (idx >= 0 && idx + 1 < eps.size) eps[idx + 1] else null
        } else {
            prevEpisode = null
            nextEpisode = null
        }
    }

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

    // ExoPlayer 4 Hz 状态轮询（在 exo.load 完成并递增 exoLoadTick 后启动，避免重试时读到旧 playerError）
    LaunchedEffect(exo, activeItemId, exoLoadTick) {
        val e = exo ?: return@LaunchedEffect
        if (exoLoadTick == 0) return@LaunchedEffect
        while (true) {
            val p = e.currentPosition / 1000.0
            if (advancedNaturally(position, p)) everMoved = true
            position = p
            e.bufferedPosition.takeIf { it > 0 }?.let { bufferedPosition = it / 1000.0 }
            e.duration.takeIf { it > 0 }?.let { duration = it / 1000.0 }
            paused = !e.playWhenReady
            buffering = e.playbackState == androidx.media3.common.Player.STATE_BUFFERING
            e.playerError?.let { err ->
                failReason = "ExoPlayer:" + (err.errorCodeName) + " " + (err.message ?: "")
                openFailed = true
                return@LaunchedEffect
            }
            if (e.playbackState == androidx.media3.common.Player.STATE_ENDED) {
                if (everMoved) leave() else openFailed = true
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
                    ?: st?.dbl("cache_duration")?.let { position + it }
                if (buf != null && buf >= 0.0) bufferedPosition = buf
                delay(1000)
            }
        }
        app.core.events.collect { ev ->
            if (ev.name == "player.error") {
                if (!openFailed) {
                    val msg = (ev.data as? JsonObject).str("message")?.takeIf { it.isNotBlank() }
                    failReason = msg ?: failureDiag(app)
                    openFailed = true
                }
                return@collect
            }
            if (ev.name != "player.status") return@collect
            val o = ev.data as? JsonObject
            val p = o.dbl("position") ?: 0.0
            if (advancedNaturally(position, p)) everMoved = true
            position = p
            val buf = o.dbl("buffered_position")
                ?: o.dbl("buffered")
                ?: o.dbl("demuxer_cache_time")
                ?: o.dbl("cache_end")
                ?: o.dbl("cache_duration")?.let { p + it }
            if (buf != null && buf >= 0.0) bufferedPosition = buf
            duration = o.dbl("duration") ?: duration
            paused = o.bool("paused")
            buffering = o.bool("buffering")
            if (o.bool("eof")) {
                if (everMoved) leave() else {
                    failReason = failureDiag(app)
                    openFailed = true
                }
            }
        }
    }

    // 4 秒 / 12 秒兜底撤黑幕
    LaunchedEffect(activeItemId) {
        delay(4000)
        if (!buffering) everMoved = true
    }
    LaunchedEffect(activeItemId) {
        delay(12_000)
        everMoved = true
    }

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
                        put("file_id", route.versionId ?: activeItemId)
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
                        put("file_id", route.versionId ?: activeItemId)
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

    // 圆环倍速拖动结束时补发一次最终倍速，确保与成员端精确一致
    LaunchedEffect(ringSpeedOpen, wpConnected, wpIsHost) {
        if (wpWasRingSpeedOpen && !ringSpeedOpen && wpConnected && wpIsHost) {
            emitHostPlayback(latestPosition, latestPaused, latestSpeed)
        }
        wpWasRingSpeedOpen = ringSpeedOpen
    }

    // 同看面板在断开连接后自动关闭
    LaunchedEffect(wpConnected, panel) {
        if (!wpConnected && panel == "watchparty") {
            panel = null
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
            suppressWpOutbound = true
            try {
                doPause(true, fromSync = true)
            } finally {
                suppressWpOutbound = false
            }
            emitHostPlayback(latestPosition, wantPaused = true, wantSpeed = latestSpeed, stateOverride = "paused")
            app.toast("有新成员加入同看，已自动暂停对齐进度")
        } else if (wpPhase == "preparing" && everMoved && !paused && !wpHostKickedOff) {
            wpHostKickedOff = true
            emitHostPlayback(latestPosition, wantPaused = false, wantSpeed = latestSpeed, stateOverride = "playing")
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

        val localPosMs = (latestPosition.coerceAtLeast(0.0) * 1000.0).roundToLong()
        val driftMs = abs(localPosMs - targetMs)
        val nowMs = System.currentTimeMillis()
        val needSeek = driftMs > 1800L && nowMs - lastMemberSeekAtMs >= 1800L
        val needRate = abs(rate - latestSpeed) > 0.05
        val needPause = wantPaused != latestPaused

        if (!needSeek && !needRate && !needPause) return@LaunchedEffect

        suppressWpOutbound = true
        try {
            if (needSeek) {
                lastMemberSeekAtMs = nowMs
                doSeek(targetMs / 1000.0, fromSync = true)
            }
            if (needRate) {
                speed = rate
                doSpeed(rate, fromSync = true)
            }
            if (needPause) {
                doPause(wantPaused, fromSync = true)
            }
        } finally {
            suppressWpOutbound = false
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
            val posMs = (latestPosition.coerceAtLeast(0.0) * 1000.0).roundToLong().coerceAtMost(604_800_000L)
            val rev = latestWpRevision
            val payload = buildList<Pair<String, Any>> {
                add("type" to "status")
                add("status" to statusValue)
                add("position_ms" to posMs)
                if (rev > 0L) add("revision" to rev)
            }
            runCatching { app.call("uhd.watchPartyControl", args(*payload.toTypedArray())) }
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

    // 片头 / 片尾自动跳过（同看非房主成员禁用自动跳过，防止与房主进度脱节）
    LaunchedEffect(activeItemId, introRange, outroRange, skipAuto, paused, wpConnected, wpIsHost) {
        if (!skipAuto || paused || (wpConnected && !wpIsHost)) return@LaunchedEffect
        val intro = introRange
        val outro = outroRange
        if (intro == null && outro == null) return@LaunchedEffect
        snapshotFlow { position.toLong() }
            .distinctUntilChanged()
            .collect {
                val pos = position
                if (intro != null && !skippedIntro && pos in intro.start..(intro.end - 1.5)) {
                    skippedIntro = true
                    doSeek(intro.end)
                    app.toast("已跳过片头")
                }
                if (outro != null && !skippedOutro && pos in outro.start..(outro.end - 1.5)) {
                    skippedOutro = true
                    val next = nextEpisode
                    if (next != null) {
                        activeItemId = next.id
                        activeTitle = next.name
                        scope.launch { startPlayback(next.id) }
                        app.toast("已跳过片尾 · 播放下一集")
                    } else {
                        doSeek(outro.end)
                        app.toast("已跳过片尾")
                    }
                }
            }
    }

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
    LaunchedEffect(route.itemId) {
        if (route.ar > 0f) return@LaunchedEffect
        val v = runCatching { app.call("emby.itemMedia", args("item_id" to route.itemId)) }
            .getOrNull().arr().firstOrNull().obj()
        val vid = v?.get("streams").arr().map { it.obj() }
            .firstOrNull { it.str("type_") == "Video" }
        val w = vid.long("width") ?: return@LaunchedEffect
        val h = vid.long("height") ?: return@LaunchedEffect
        if (w > 0 && h > 0) {
            wantLandscape = w > h
            srcAr = w.toFloat() / h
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

    val turning = turningTo(wantLandscape, portrait)
    var turnGaveUp by remember(route.itemId) { mutableStateOf(false) }
    LaunchedEffect(turning) { if (turning) { delay(TurnGiveUpMs); turnGaveUp = true } }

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
        if (!everMoved) Box(
            Modifier.fillMaxSize().background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            if (openFailed) Column(
                Modifier.padding(horizontal = Sp.x26),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("这一片没能播起来", color = Color.White, style = Lp.type.section)
                Spacer(Modifier.height(Sp.x8))
                Dim3(failReason ?: "原因还没拿到。设置 → 存储与数据目录 → 导出日志。", maxLines = 6)
                Spacer(Modifier.height(Sp.x16))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    xyz.linplayer.app.ui.components.LpButton(
                        "重试",
                        onClick = {
                            failReason = null
                            openFailed = false
                            reportSent = false
                            playAttempt++
                        },
                        kind = xyz.linplayer.app.ui.components.BtnKind.Primary,
                    )
                    if (route.src == null) {
                        val nextEngine = if (engine == "exo") "mpv" else "exo"
                        val nextLabel = if (nextEngine == "exo") "切换 ExoPlayer" else "切换 mpv"
                        xyz.linplayer.app.ui.components.LpButton(
                            nextLabel,
                            onClick = {
                                failReason = null
                                openFailed = false
                                reportSent = false
                                engine = nextEngine
                                playAttempt++
                            },
                            kind = xyz.linplayer.app.ui.components.BtnKind.Secondary,
                        )
                    }
                    xyz.linplayer.app.ui.components.LpButton(
                        when {
                            reportSending -> "发送中…"
                            reportSent -> "已发送"
                            else -> "发送脱敏日志"
                        },
                        onClick = {
                            if (reportSending || reportSent) return@LpButton
                            reportSending = true
                            val err = failReason ?: "unknown"
                            val eng = engine
                            scope.launch {
                                val res = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    val log = xyz.linplayer.app.core.Logs.dump()
                                    xyz.linplayer.app.Telemetry.reportPlaybackError("mobile", eng, err, log)
                                }
                                reportSending = false
                                when (res) {
                                    xyz.linplayer.app.Telemetry.ReportResult.Sent -> {
                                        reportSent = true
                                        app.toast("已发送脱敏日志，谢谢", ToastKind.Ok)
                                    }
                                    xyz.linplayer.app.Telemetry.ReportResult.NotConfigured ->
                                        app.toast("当前构建未启用 Sentry 上报", ToastKind.Error)
                                    xyz.linplayer.app.Telemetry.ReportResult.Failed ->
                                        app.toast("发送失败，请稍后重试", ToastKind.Error)
                                }
                            }
                        },
                        kind = xyz.linplayer.app.ui.components.BtnKind.Secondary,
                    )
                    xyz.linplayer.app.ui.components.LpButton(
                        "返回", leave, kind = xyz.linplayer.app.ui.components.BtnKind.Secondary,
                    )
                }
            } else Dim3(if (buffering) "正在缓冲…" else "正在打开…")
        }

        // 手势层：单击 OSD、双击(左-10s / 中暂停 / 右+10s)、长按唤出右侧圆环倍速条并上下滑动调节、lockAxis 三区拖动
        if (!locked) Box(
            Modifier.fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            if (latestSpeedMenuOpen) speedMenuOpen = false
                            else osd = !latestOsd
                        },
                        onDoubleTap = { offset ->
                            val w = size.width.toFloat().coerceAtLeast(1f)
                            val dur = latestDuration
                            when {
                                dur > 0 && offset.x < w * 0.28f -> {
                                    val target = (latestPosition - 10.0).coerceAtLeast(0.0)
                                    doSeek(target)
                                    if (!(latestWpConnected && !latestWpIsHost)) {
                                        showTimedHud(GestureHud.Seek(target, -10.0))
                                    }
                                }
                                dur > 0 && offset.x > w * 0.72f -> {
                                    val target = (latestPosition + 10.0).coerceAtMost(dur)
                                    doSeek(target)
                                    if (!(latestWpConnected && !latestWpIsHost)) {
                                        showTimedHud(GestureHud.Seek(target, +10.0))
                                    }
                                }
                                else -> doPause(!latestPaused)
                            }
                        },
                    )
                }
                .pointerInput(Unit) {
                    var wheelPos = 0f
                    var lastPreset = 1.0
                    val stepPx = 42.dp.toPx()
                    val maxIdx = (SPEED_PRESETS.size - 1).toFloat()
                    detectDragGesturesAfterLongPress(
                        onDragStart = {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            wheelPos = speedToWheelPos(latestSpeed)
                            lastPreset = latestSpeed
                            speedMenuOpen = false
                            ringSpeedOpen = true
                        },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            wheelPos = (wheelPos - dragAmount.y / stepPx).coerceIn(0f, maxIdx)
                            val next = wheelPosToSpeed(wheelPos)
                            val nearPreset = SPEED_PRESETS.firstOrNull { abs(it - next) < 0.005 }
                            if (nearPreset != null && abs(nearPreset - lastPreset) > 0.01) {
                                lastPreset = nearPreset
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            if (abs(next - speed) > 0.005) {
                                speed = next
                                doSpeed(next)
                            }
                        },
                        onDragEnd = { ringSpeedOpen = false },
                        onDragCancel = { ringSpeedOpen = false },
                    )
                }
                .pointerInput(Unit) {
                    val slop = DRAG_SLOP.toPx()
                    var ax = 0f
                    var ay = 0f
                    var axis: DragAxis? = null
                    var startX = 0f
                    var vol0 = 0f
                    var bri0 = 0f
                    fun reset() { ax = 0f; ay = 0f; axis = null }
                    detectDragGestures(
                        onDragStart = { p ->
                            reset()
                            startX = p.x
                            vol0 = volume
                            bri0 = if (brightness >= 0f) brightness else 0.5f
                            seekStartPos = latestPosition
                        },
                        onDragEnd = {
                            seekPreview?.let { t -> doSeek(t) }
                            seekPreview = null
                            reset()
                        },
                        onDragCancel = { seekPreview = null; reset() },
                    ) { change, drag ->
                        change.consume()
                        ax += drag.x
                        ay += drag.y
                        if (axis == null) {
                            axis = lockAxis(ax, ay, slop) ?: return@detectDragGestures
                        }
                        if (axis == DragAxis.H) {
                            if (latestWpConnected && !latestWpIsHost) {
                                notifyGuestLockedSeek()
                            } else {
                                val dur = latestDuration
                                if (dur > 0) {
                                    val d = ax - slop * kotlin.math.sign(ax)
                                    seekPreview = (seekStartPos + d / size.width * dur * 0.6)
                                        .coerceIn(0.0, dur)
                                }
                            }
                        } else {
                            val d = (ay - slop * kotlin.math.sign(ay)) / (size.height * VERTICAL_TRAVEL)
                            if (startX > size.width / 2) {
                                volume = (vol0 - d).coerceIn(0f, 1f)
                                doVolume(volume)
                                showTimedHud(GestureHud.Volume(volume))
                            } else {
                                brightness = (bri0 - d).coerceIn(0.01f, 1f)
                                activity?.window?.let { w ->
                                    w.attributes = w.attributes.apply { screenBrightness = brightness }
                                }
                                showTimedHud(GestureHud.Brightness(brightness))
                            }
                        }
                    }
                },
        )

        // 锁屏拦截层：轻点屏幕切换解锁按钮显隐
        if (locked) Box(
            Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures { lockButtonVisible = !lockButtonVisible }
            },
        )

        // 插件覆盖层（交互）
        xyz.linplayer.app.ui.plugin.PlayerOverlays(pluginOverlays, interactive = true)

        // 出画后的缓冲提示
        if (everMoved && buffering) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                "正在缓冲…",
                Modifier.clip(RoundedCornerShape(R.pill)).background(OsdHudBg)
                    .padding(horizontal = Sp.x16, vertical = Sp.x8),
                color = Color.White,
                style = Lp.type.meta,
            )
        }

        // 顶部居中手势 HUD 胶囊（2.0x 快进 / 进度差值 / 亮度 / 音量）
        val activeHud: GestureHud? = when {
            boost2x -> GestureHud.Boost2x
            seekPreview != null -> GestureHud.Seek(seekPreview!!, seekPreview!! - seekStartPos)
            else -> timedHud
        }
        AnimatedVisibility(
            visible = activeHud != null,
            modifier = Modifier.align(Alignment.TopCenter).safeDrawingPadding().padding(top = Sp.x16),
            enter = fadeIn(lpTween(LpDuration.fast)),
            exit = fadeOut(lpTween(LpDuration.fast)),
        ) {
            activeHud?.let { TopGestureHud(it) }
        }

        // 手动跳过片头 / 片尾浮标（非自动跳过且正处于片头或片尾区间时显示）
        val manualSkipLabel: Pair<String, () -> Unit>? = remember(
            position, introRange, outroRange, skipAuto, nextEpisode, locked, panel,
        ) {
            if (locked || panel != null || skipAuto) return@remember null
            val intro = introRange
            if (intro != null && position in intro.start..(intro.end - 1.5)) {
                return@remember "跳过片头" to { doSeek(intro.end) }
            }
            val outro = outroRange
            if (outro != null && position in outro.start..(outro.end - 1.5)) {
                val next = nextEpisode
                return@remember if (next != null) {
                    "下一集" to {
                        activeItemId = next.id
                        activeTitle = next.name
                        scope.launch { startPlayback(next.id) }
                    }
                } else {
                    "跳过片尾" to { doSeek(outro.end) }
                }
            }
            null
        }
        AnimatedVisibility(
            visible = manualSkipLabel != null && everMoved,
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .safeDrawingPadding()
                .padding(end = Sp.x16, bottom = if (osd && panel == null) 96.dp else Sp.x20),
            enter = fadeIn(lpTween(LpDuration.fast)),
            exit = fadeOut(lpTween(LpDuration.fast)),
        ) {
            manualSkipLabel?.let { (label, action) ->
                Row(
                    Modifier
                        .clip(RoundedCornerShape(R.pill))
                        .background(OsdHudBg)
                        .pressable(action)
                        .padding(horizontal = Sp.x16, vertical = Sp.x8),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                ) {
                    Text(label, color = Color.White, style = Lp.type.meta, fontWeight = FontWeight.Medium)
                    Icon(LpIcons.skipNext, null, Modifier.size(14.dp), tint = Color.White)
                }
            }
        }

        // 主 OSD + 长按圆环倍速层 + 锁屏解锁 + 右侧抽屉：固定暗色玻璃质感，不随系统浅色主题漂移
        LpTheme(darkOverride = true) {
            val showOsd = osd && !locked && !ringSpeedOpen && panel == null && !(leaving || turning && !turnGaveUp)
            AnimatedVisibility(
                visible = showOsd,
                enter = fadeIn(lpTween(LpDuration.fast)),
                exit = fadeOut(lpTween(LpDuration.fast)),
            ) {
                Osd(
                    portrait = portrait,
                    netSpeed = netSpeed,
                    clockTime = clockTime,
                    title = activeTitle,
                    position = seekPreview ?: position,
                    bufferedPosition = bufferedPosition,
                    duration = duration,
                    paused = paused,
                    speed = speed,
                    speedMenuOpen = speedMenuOpen,
                    hasEpisodes = hasEpisodes,
                    hasPrevEpisode = prevEpisode != null,
                    hasNextEpisode = nextEpisode != null,
                    supportsEnhance = exo == null,
                    danmakuEnabled = DanmakuStyle.enabled.value,
                    heat = heat,
                    introRange = introRange,
                    outroRange = outroRange,
                    chapterMarkers = chapterMarkers,
                    pluginPanels = pluginPanels,
                    wpConnected = wpConnected,
                    wpMemberCount = wpMemberCount,
                    wpBusy = wpIsBusyPhase(wpPhase),
                    onBack = leave,
                    onToggle = { doPause(!paused) },
                    onPrevEpisode = {
                        val prev = prevEpisode ?: return@Osd
                        activeItemId = prev.id
                        activeTitle = prev.name
                        scope.launch { startPlayback(prev.id) }
                    },
                    onNextEpisode = {
                        val next = nextEpisode ?: return@Osd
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
                    onSeek = { t -> doSeek(t) },
                    onToggleSpeedMenu = { speedMenuOpen = !speedMenuOpen },
                    onSpeed = { v -> speed = v; doSpeed(v) },
                    onLock = { locked = true; lockButtonVisible = true; osd = false; speedMenuOpen = false },
                    onShot = {
                        scope.launch {
                            val where = Shot.take(ctx, app, activeItemId)
                            if (where != null) app.toast("已截屏 · $where", ToastKind.Ok)
                            else app.toast("这一帧截不下来", ToastKind.Error)
                        }
                    },
                    onPanel = { panel = it },
                )
            }

            // 长按视频或点击倍速后：全屏隐藏其他 HUD，仅在右侧显示圆环刻度倍速条
            AnimatedVisibility(
                visible = (ringSpeedOpen || speedMenuOpen) && !locked && panel == null,
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .displayCutoutPadding()
                    .navigationBarsPadding()
                    .padding(end = Sp.x8),
                enter = fadeIn(lpTween(LpDuration.fast)),
                exit = fadeOut(lpTween(LpDuration.fast)),
            ) {
                RingSpeedOverlay(
                    speed = speed,
                    interactive = speedMenuOpen && !ringSpeedOpen,
                    onSpeedChange = { v -> speed = v; doSpeed(v) },
                    onDismiss = { speedMenuOpen = false },
                )
            }

            // 锁屏后的干净解锁按钮（异形屏安全区 + 紧凑尺寸 + 半透明玻璃）
            AnimatedVisibility(
                visible = locked && lockButtonVisible,
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .displayCutoutPadding()
                    .navigationBarsPadding()
                    .padding(start = Sp.x12),
                enter = fadeIn(lpTween(LpDuration.fast)),
                exit = fadeOut(lpTween(LpDuration.fast)),
            ) {
                val unlockInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .size(44.dp)
                        .lpPressScale(unlockInteraction)
                        .lpGlass(shape = CircleShape, alpha = 0.72f, border = true)
                        .clickable(
                            interactionSource = unlockInteraction,
                            indication = null,
                            onClick = { locked = false; osd = true },
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LpIcons.lock, "解锁", Modifier.size(18.dp), tint = Color.White)
                }
            }

            // 右侧深色半透明玻璃抽屉（打开时主 OSD 自动淡出）
            PlayerPanel(
                visible = panel != null,
                kind = panel,
                itemId = activeItemId,
                exo = exo,
                fit = videoFit,
                position = position,
                pluginPanel = panel?.let { k ->
                    pluginPanels.firstOrNull { p ->
                        xyz.linplayer.app.ui.plugin.pluginPanelKind(p) == k
                    }
                },
                pluginPanels = pluginPanels,
                onOpen = { k -> panel = k },
                onSearch = { dmSearch = true },
                onFit = { f ->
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
                onClose = { panel = null },
            )
        }

        // 弹幕搜索居中模态弹窗
        if (dmSearch) DanmakuSearchDialog(activeItemId, activeTitle) { dmSearch = false }
    }
}

/* ── OSD ──────────────────────────────────────────────────────────────────── */

private val TopVeil = Brush.verticalGradient(
    listOf(Color.Black.copy(alpha = .66f), Color.Transparent),
)
private val BottomVeil = Brush.verticalGradient(
    listOf(Color.Transparent, Color.Black.copy(alpha = .78f)),
)

@Composable
private fun Osd(
    portrait: Boolean,
    netSpeed: String,
    clockTime: String,
    title: String,
    position: Double,
    bufferedPosition: Double,
    duration: Double,
    paused: Boolean,
    speed: Double,
    speedMenuOpen: Boolean,
    hasEpisodes: Boolean,
    hasPrevEpisode: Boolean,
    hasNextEpisode: Boolean,
    supportsEnhance: Boolean,
    danmakuEnabled: Boolean,
    heat: List<Float>,
    introRange: SkipRange?,
    outroRange: SkipRange?,
    chapterMarkers: List<Double>,
    pluginPanels: List<xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo>,
    wpConnected: Boolean,
    wpMemberCount: Int,
    wpBusy: Boolean,
    onBack: () -> Unit,
    onToggle: () -> Unit,
    onPrevEpisode: () -> Unit,
    onNextEpisode: () -> Unit,
    onScrubPreview: (Double?) -> Unit,
    onSeek: (Double) -> Unit,
    onToggleSpeedMenu: () -> Unit,
    onSpeed: (Double) -> Unit,
    onLock: () -> Unit,
    onShot: () -> Unit,
    onPanel: (String) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        // 顶栏：异形屏横向避让，时间严格贴顶且以整个屏幕正中居中；左返回+标题；右1行快捷按钮+2行网速
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(TopVeil)
                .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.statusBars).only(WindowInsetsSides.Horizontal))
                .padding(start = Sp.x6, end = Sp.x8, top = 4.dp, bottom = Sp.x10),
        ) {
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth(0.36f)
                    .padding(top = Sp.x4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LpIconButton(LpIcons.back, "返回", size = 18, tint = Color.White, onClick = onBack)
                Marquee(title, Modifier.weight(1f).padding(end = Sp.x4))
            }

            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Sp.x4),
            ) {
                Text(
                    clockTime,
                    color = Color.White.copy(alpha = 0.92f),
                    style = Lp.type.metaNum,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                if (wpConnected) {
                    WatchPartyTopPill(
                        memberCount = wpMemberCount,
                        busy = wpBusy,
                        onClick = { onPanel("watchparty") },
                    )
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = Sp.x4),
                horizontalAlignment = Alignment.End,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x4),
                ) {
                    TopQuickButton(LpIcons.line, "线路切换") { onPanel("line") }
                    TopQuickButton(LpIcons.version, "源切换") { onPanel("source") }
                    if (supportsEnhance) {
                        TopQuickButton(LpIcons.sparkle, "超分/超帧") { onPanel("quality") }
                    }
                    TopQuickButton(LpIcons.more, "更多") { onPanel("more") }
                }
                if (netSpeed.isNotEmpty()) {
                    Text(
                        netSpeed,
                        Modifier.padding(end = Sp.x4, top = Sp.x2),
                        color = Color.White.copy(alpha = 0.72f),
                        style = Lp.type.metaNum,
                        maxLines = 1,
                    )
                }
            }
        }

        // 左边缘：异形屏安全区 + 紧凑半透明深色玻璃胶囊（锁屏 + 截图）
        Column(
            Modifier
                .align(Alignment.CenterStart)
                .displayCutoutPadding()
                .navigationBarsPadding()
                .padding(start = Sp.x12)
                .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.72f, border = true),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            EdgeIconButton(LpIcons.unlock, "锁屏", onClick = onLock)
            Box(Modifier.width(20.dp).height(Dim.hairline).background(Color.White.copy(alpha = 0.16f)))
            EdgeIconButton(LpIcons.camera, "截图", onClick = onShot)
        }

        // 底栏：含缓冲进度轨的动态进度条 + 左下上一集/播放/下一集 + 右下精简控制项（含倍速入口）
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(BottomVeil)
                .displayCutoutPadding()
                .navigationBarsPadding()
                .padding(top = Sp.x10, bottom = Sp.x4),
        ) {
            DynamicProgressBar(
                position = position,
                bufferedPosition = bufferedPosition,
                duration = duration,
                heat = heat,
                introRange = introRange,
                outroRange = outroRange,
                chapterMarkers = chapterMarkers,
                onScrubPreview = onScrubPreview,
                onSeek = onSeek,
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Sp.x6),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasPrevEpisode) {
                    LpIconButton(
                        LpIcons.skipPrev,
                        "上一集",
                        size = 18,
                        tint = Color.White,
                        onClick = onPrevEpisode,
                    )
                }
                LpIconButton(
                    if (paused) LpIcons.play else LpIcons.pause,
                    if (paused) "播放" else "暂停",
                    size = 22,
                    tint = Color.White,
                    onClick = onToggle,
                )
                if (hasNextEpisode) {
                    LpIconButton(
                        LpIcons.skipNext,
                        "下一集",
                        size = 18,
                        tint = Color.White,
                        onClick = onNextEpisode,
                    )
                }
                Spacer(Modifier.weight(1f))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x2),
                ) {
                    OsdAction(
                        label = formatSpeed(speed),
                        activeDot = abs(speed - 1.0) > 0.01,
                        onClick = onToggleSpeedMenu,
                    )
                    if (hasEpisodes) OsdAction("选集") { onPanel("episodes") }
                    OsdAction("音频") { onPanel("audio") }
                    OsdAction("字幕") { onPanel("subtitle") }
                    OsdAction("弹幕", activeDot = danmakuEnabled) { onPanel("danmaku") }
                    OsdAction("源") { onPanel("source") }
                    pluginPanels.forEach { p ->
                        OsdAction(
                            label = p.title.ifBlank { p.target },
                            icon = xyz.linplayer.app.ui.plugin.iconByName(p.icon),
                        ) {
                            onPanel(xyz.linplayer.app.ui.plugin.pluginPanelKind(p))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WatchPartyTopPill(
    memberCount: Int,
    busy: Boolean,
    onClick: () -> Unit,
) {
    val dotColor = if (busy) WpAmber else WpEmerald
    val interaction = remember { MutableInteractionSource() }
    val pillShape = RoundedCornerShape(LpRadius.pill)
    Row(
        Modifier
            .lpPressScale(interaction)
            .lpGlass(shape = pillShape, alpha = 0.68f, border = true)
            .border(Dim.hairline, dotColor.copy(alpha = 0.35f), pillShape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = Sp.x10, vertical = Sp.x4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x6),
    ) {
        WpBreathingDot(color = dotColor, sizeDp = 6)
        Text(
            "同看 · ${memberCount}人",
            color = Color.White.copy(alpha = 0.95f),
            style = Lp.type.metaNum,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun TopQuickButton(icon: ImageVector, desc: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(32.dp)
            .lpPressScale(interaction)
            .lpGlass(shape = CircleShape, alpha = 0.56f, border = true)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(15.dp), tint = Color.White)
    }
}

@Composable
private fun EdgeIconButton(icon: ImageVector, desc: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(42.dp)
            .lpPressScale(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(18.dp), tint = Color.White)
    }
}

private fun speedToWheelPos(speed: Double): Float {
    val s = speed.coerceIn(SPEED_PRESETS.first(), SPEED_PRESETS.last())
    for (i in 0 until SPEED_PRESETS.lastIndex) {
        val a = SPEED_PRESETS[i]
        val b = SPEED_PRESETS[i + 1]
        if (s <= b || i == SPEED_PRESETS.lastIndex - 1) {
            return i + ((s - a) / (b - a)).toFloat()
        }
    }
    return 0f
}

private fun wheelPosToSpeed(pos: Float): Double {
    val maxIdx = (SPEED_PRESETS.size - 1).toFloat()
    val p = pos.coerceIn(0f, maxIdx)
    val i = p.toInt().coerceIn(0, SPEED_PRESETS.lastIndex - 1)
    val frac = p - i
    val raw = SPEED_PRESETS[i] + (SPEED_PRESETS[i + 1] - SPEED_PRESETS[i]) * frac
    // 贴近常用档位时自动精确吸附，否则保留 0.05x 细粒度调节
    val nearest = SPEED_PRESETS.minByOrNull { abs(it - raw) }
    if (nearest != null && abs(nearest - raw) < 0.022) return nearest
    return ((raw * 20.0).roundToInt() / 20.0).coerceIn(SPEED_PRESETS.first(), SPEED_PRESETS.last())
}

/**
 * 右侧圆环状（弧形刻度尺）倍速调节浮层：
 * 长按屏幕或点击底栏倍速时隐藏其余 HUD，仅在右侧显示半圆弧形刻度尺，上下滑动即可丝滑调节。
 */
@Composable
private fun RingSpeedOverlay(
    speed: Double,
    interactive: Boolean,
    onSpeedChange: (Double) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val motionScale = LocalMotionScale.current
    val textMeasurer = rememberTextMeasurer()

    val maxIdx = (SPEED_PRESETS.size - 1).toFloat()
    val animPos = remember { Animatable(speedToWheelPos(speed)) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(speed, dragging) {
        if (!dragging) {
            val target = speedToWheelPos(speed)
            if (motionScale <= 0f) animPos.snapTo(target)
            else animPos.animateTo(target, LpSpring.snappy())
        }
    }

    val stepPx = with(density) { 42.dp.toPx() }
    val latestOnSelect by rememberUpdatedState(onSpeedChange)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        val readoutSrc = remember { MutableInteractionSource() }
        Box(
            Modifier
                .lpPressScale(readoutSrc)
                .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.80f, border = true)
                .then(
                    if (interactive) {
                        Modifier.clickable(interactionSource = readoutSrc, indication = null, onClick = onDismiss)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = Sp.x12, vertical = Sp.x6),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = formatSpeed(speed),
                color = Lp.colors.gold,
                style = Lp.type.metaNum,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }

        Box(
            Modifier
                .width(104.dp)
                .height(236.dp)
                .then(
                    if (interactive) {
                        Modifier.pointerInput(Unit) {
                            var lastPreset = speed
                            detectVerticalDragGestures(
                                onDragStart = {
                                    dragging = true
                                    lastPreset = speed
                                },
                                onDragEnd = {
                                    dragging = false
                                    val snapped = wheelPosToSpeed(animPos.value)
                                    latestOnSelect(snapped)
                                    scope.launch {
                                        animPos.animateTo(speedToWheelPos(snapped), LpSpring.snappy())
                                    }
                                },
                                onDragCancel = { dragging = false },
                            ) { change, dragAmount ->
                                change.consume()
                                val nextPos = (animPos.value - dragAmount / stepPx).coerceIn(0f, maxIdx)
                                scope.launch { animPos.snapTo(nextPos) }
                                val nextSpeed = wheelPosToSpeed(nextPos)
                                val nearPreset = SPEED_PRESETS.firstOrNull { abs(it - nextSpeed) < 0.005 }
                                if (nearPreset != null && abs(nearPreset - lastPreset) > 0.01) {
                                    lastPreset = nearPreset
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                latestOnSelect(nextSpeed)
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            val gold = Lp.colors.gold
            Canvas(Modifier.fillMaxSize()) {
                // 圆心放在右侧偏外，使左半弧线自然贴合右侧边缘
                val radius = size.height * 0.56f
                val cx = size.width + radius * 0.58f
                val cy = size.height / 2f

                // 半透明弧形外环底轨
                drawCircle(
                    color = Color.Black.copy(alpha = 0.52f),
                    radius = radius + 18.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 48.dp.toPx()),
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.14f),
                    radius = radius + 42.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 0.8.dp.toPx()),
                )

                val currentPos = animPos.value
                val degPerPreset = 13.5f
                val totalSubTicks = SPEED_PRESETS.lastIndex * 4

                for (sub in 0..totalSubTicks) {
                    val tickPos = sub / 4f
                    val isMajor = sub % 4 == 0
                    val deltaDeg = (tickPos - currentPos) * degPerPreset
                    if (abs(deltaDeg) > 48f) continue

                    // 180° 为正左方水平中线；向上为顺时针增量（角度减小/增大视方向而定）
                    val rad = (180.0 - deltaDeg) * PI / 180.0
                    val distRatio = (abs(deltaDeg) / 48f).coerceIn(0f, 1f)
                    val alpha = (1f - distRatio * 0.78f).coerceIn(0.15f, 1f)

                    val rOuter = radius + 24.dp.toPx()
                    val tickLen = if (isMajor) 14.dp.toPx() else 7.dp.toPx()
                    val rInner = rOuter - tickLen

                    val x1 = cx + (rOuter * cos(rad)).toFloat()
                    val y1 = cy + (rOuter * sin(rad)).toFloat()
                    val x2 = cx + (rInner * cos(rad)).toFloat()
                    val y2 = cy + (rInner * sin(rad)).toFloat()

                    val isCenter = abs(tickPos - currentPos) < 0.16f
                    drawLine(
                        color = when {
                            isCenter -> gold
                            isMajor -> Color.White.copy(alpha = alpha * 0.92f)
                            else -> Color.White.copy(alpha = alpha * 0.42f)
                        },
                        start = Offset(x1, y1),
                        end = Offset(x2, y2),
                        strokeWidth = if (isCenter) 2.4.dp.toPx() else if (isMajor) 1.6.dp.toPx() else 1.dp.toPx(),
                        cap = StrokeCap.Round,
                    )

                    if (isMajor) {
                        val presetIdx = sub / 4
                        val label = formatSpeed(SPEED_PRESETS[presetIdx])
                        val measured = textMeasurer.measure(
                            text = label,
                            style = TextStyle(
                                fontSize = if (isCenter) 11.sp else 9.sp,
                                fontWeight = if (isCenter) FontWeight.Bold else FontWeight.Medium,
                            ),
                        )
                        val rText = rInner - 18.dp.toPx()
                        val tx = cx + (rText * cos(rad)).toFloat() - measured.size.width / 2f
                        val ty = cy + (rText * sin(rad)).toFloat() - measured.size.height / 2f
                        if (ty in 4f..(size.height - measured.size.height - 4f)) {
                            drawText(
                                textLayoutResult = measured,
                                color = if (isCenter) gold else Color.White.copy(alpha = alpha * 0.78f),
                                topLeft = Offset(tx, ty),
                            )
                        }
                    }
                }

                // 固定中央红色/金色指针三角线
                val needleOuter = radius + 30.dp.toPx()
                val needleInner = radius + 2.dp.toPx()
                drawLine(
                    color = gold,
                    start = Offset(cx - needleOuter, cy),
                    end = Offset(cx - needleInner, cy),
                    strokeWidth = 2.6.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

/**
 * 右边缘 iPhone 相机变焦滚轮式倍速刻度尺（`Canvas` 刻度 + 纵向拖拽 + 弹簧吸附）。
 * 折叠态显示半透明玻璃胶囊；展开态呈现可跟手滑动的刻度尺与常用档位平滑吸附。
 */
@Composable
private fun RightEdgeSpeedBar(
    speed: Double,
    expanded: Boolean,
    onToggle: () -> Unit,
    onSelect: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val motionScale = LocalMotionScale.current
    val textMeasurer = rememberTextMeasurer()

    val maxIdx = (SPEED_PRESETS.size - 1).toFloat()
    val animPos = remember { Animatable(speedToWheelPos(speed)) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(speed, dragging) {
        if (!dragging) {
            val target = speedToWheelPos(speed)
            if (motionScale <= 0f) animPos.snapTo(target)
            else animPos.animateTo(target, LpSpring.smooth())
        }
    }

    val stepPx = with(density) { 36.dp.toPx() }
    val latestOnSelect by rememberUpdatedState(onSelect)

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        // 展开态左侧悬浮当前倍速读数胶囊（点击收起）
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(lpTween(LpDuration.fast)),
            exit = fadeOut(lpTween(LpDuration.fast)),
        ) {
            val readoutInteraction = remember { MutableInteractionSource() }
            val liveSpeed = wheelPosToSpeed(animPos.value)
            Box(
                Modifier
                    .lpPressScale(readoutInteraction)
                    .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.78f, border = true)
                    .clickable(interactionSource = readoutInteraction, indication = null, onClick = onToggle)
                    .padding(horizontal = Sp.x12, vertical = Sp.x6),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    formatSpeed(liveSpeed),
                    color = Lp.colors.gold,
                    style = Lp.type.metaNum,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }

        Column(
            modifier = Modifier.lpGlass(
                shape = RoundedCornerShape(if (expanded) LpRadius.panel else LpRadius.pill),
                alpha = 0.72f,
                border = true,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedVisibility(
                visible = !expanded,
                enter = fadeIn(lpTween(LpDuration.fast)) + expandVertically(LpSpring.snappy()),
                exit = fadeOut(lpTween(LpDuration.fast)) + shrinkVertically(LpSpring.snappy()),
            ) {
                val pillInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .widthIn(min = 52.dp)
                        .heightIn(min = 52.dp)
                        .lpPressScale(pillInteraction)
                        .clickable(interactionSource = pillInteraction, indication = null, onClick = onToggle)
                        .padding(horizontal = Sp.x10, vertical = Sp.x12),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        formatSpeed(speed),
                        color = if (abs(speed - 1.0) > 0.01) Lp.colors.gold else Color.White.copy(alpha = 0.90f),
                        style = Lp.type.metaNum,
                        fontWeight = if (abs(speed - 1.0) > 0.01) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(lpTween(LpDuration.fast)) + expandVertically(LpSpring.snappy()),
                exit = fadeOut(lpTween(LpDuration.fast)) + shrinkVertically(LpSpring.snappy()),
            ) {
                val gold = Lp.colors.gold
                val labelStyle = remember {
                    TextStyle(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        fontFeatureSettings = "tnum",
                    )
                }
                Box(
                    Modifier
                        .width(64.dp)
                        .height(228.dp)
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                val dy = offset.y - size.height / 2f
                                val targetPos = (animPos.value + dy / stepPx).coerceIn(0f, maxIdx)
                                val nearestIdx = targetPos.roundToInt().coerceIn(0, SPEED_PRESETS.lastIndex)
                                val snappedPos = if (abs(targetPos - nearestIdx) < 0.35f) nearestIdx.toFloat() else targetPos
                                val nextSpeed = wheelPosToSpeed(snappedPos)
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                latestOnSelect(nextSpeed)
                                scope.launch {
                                    if (motionScale <= 0f) animPos.snapTo(speedToWheelPos(nextSpeed))
                                    else animPos.animateTo(speedToWheelPos(nextSpeed), LpSpring.snappy())
                                }
                            }
                        }
                        .pointerInput(Unit) {
                            val tracker = VelocityTracker()
                            var lastCrossedPreset = -1
                            detectVerticalDragGestures(
                                onDragStart = {
                                    dragging = true
                                    tracker.resetTracking()
                                    lastCrossedPreset = animPos.value.roundToInt()
                                },
                                onDragEnd = {
                                    val vy = tracker.calculateVelocity().y
                                    val projected = (animPos.value + (-vy / stepPx) * 0.10f).coerceIn(0f, maxIdx)
                                    val nearestIdx = projected.roundToInt().coerceIn(0, SPEED_PRESETS.lastIndex)
                                    val finalPos = if (abs(projected - nearestIdx) < 0.24f) {
                                        nearestIdx.toFloat()
                                    } else {
                                        speedToWheelPos(wheelPosToSpeed(projected))
                                    }
                                    val finalSpeed = wheelPosToSpeed(finalPos)
                                    latestOnSelect(finalSpeed)
                                    scope.launch {
                                        if (motionScale <= 0f) animPos.snapTo(finalPos)
                                        else animPos.animateTo(finalPos, LpSpring.snappy())
                                        dragging = false
                                    }
                                },
                                onDragCancel = { dragging = false },
                            ) { change, dragAmount ->
                                change.consume()
                                tracker.addPosition(change.uptimeMillis, change.position)
                                val nextPos = (animPos.value - dragAmount / stepPx).coerceIn(0f, maxIdx)
                                val nearestIdx = nextPos.roundToInt()
                                if (abs(nextPos - nearestIdx) < 0.12f && nearestIdx != lastCrossedPreset) {
                                    lastCrossedPreset = nearestIdx
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                scope.launch { animPos.snapTo(nextPos) }
                                latestOnSelect(wheelPosToSpeed(nextPos))
                            }
                        },
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        val cy = size.height / 2f
                        val halfH = cy.coerceAtLeast(1f)
                        val curPos = animPos.value
                        val subDivs = 5
                        val totalTicks = (SPEED_PRESETS.size - 1) * subDivs
                        val rightMargin = 8.dp.toPx()

                        for (t in 0..totalTicks) {
                            val tickPos = t.toFloat() / subDivs
                            val y = cy + (tickPos - curPos) * stepPx
                            if (y < -16f || y > size.height + 16f) continue

                            val edgeAlpha = (1f - (abs(y - cy) / halfH).let { it * it }).coerceIn(0.08f, 1f)
                            val isMajor = t % subDivs == 0
                            val tickW = if (isMajor) 14.dp.toPx() else 7.dp.toPx()
                            val strokeW = if (isMajor) 1.5.dp.toPx() else 1.dp.toPx()
                            val isNearCenter = abs(y - cy) < stepPx * 0.22f
                            val tickColor = when {
                                isMajor && isNearCenter -> gold.copy(alpha = edgeAlpha)
                                isMajor -> Color.White.copy(alpha = 0.90f * edgeAlpha)
                                else -> Color.White.copy(alpha = 0.34f * edgeAlpha)
                            }

                            drawLine(
                                color = tickColor,
                                start = Offset(size.width - rightMargin - tickW, y),
                                end = Offset(size.width - rightMargin, y),
                                strokeWidth = strokeW,
                                cap = StrokeCap.Round,
                            )

                            if (isMajor) {
                                val presetIdx = t / subDivs
                                val label = formatSpeed(SPEED_PRESETS[presetIdx])
                                val measured = textMeasurer.measure(
                                    label,
                                    labelStyle.copy(
                                        color = if (isNearCenter) gold.copy(alpha = edgeAlpha)
                                        else Color.White.copy(alpha = 0.72f * edgeAlpha),
                                    ),
                                )
                                drawText(
                                    textLayoutResult = measured,
                                    topLeft = Offset(
                                        x = size.width - rightMargin - tickW - 6.dp.toPx() - measured.size.width,
                                        y = y - measured.size.height / 2f,
                                    ),
                                )
                            }
                        }

                        // 中心固定指示标线（iPhone 相机变焦准星）
                        drawLine(
                            color = gold,
                            start = Offset(size.width - rightMargin - 20.dp.toPx(), cy),
                            end = Offset(size.width - 3.dp.toPx(), cy),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 顶部居中深色玻璃手势 HUD 胶囊。
 * 统一承载亮度、音量、拖拽/双击进度差值与长按 2.0x 快进反馈，全部数字启用 `tnum`。
 */
@Composable
private fun TopGestureHud(hud: GestureHud) {
    Row(
        Modifier
            .clip(RoundedCornerShape(R.pill))
            .background(OsdHudBg)
            .padding(horizontal = Sp.x16, vertical = Sp.x8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x10),
    ) {
        when (hud) {
            is GestureHud.Brightness -> {
                Icon(LpIcons.sun, "亮度", Modifier.size(16.dp), tint = Color.White)
                HudMeterBar(hud.value)
                Text(
                    "${(hud.value * 100).toInt()}%",
                    color = Color.White,
                    style = Lp.type.metaNum,
                    modifier = Modifier.widthIn(min = 34.dp),
                )
            }
            is GestureHud.Volume -> {
                Icon(LpIcons.audio, "音量", Modifier.size(16.dp), tint = Color.White)
                HudMeterBar(hud.value)
                Text(
                    "${(hud.value * 100).toInt()}%",
                    color = Color.White,
                    style = Lp.type.metaNum,
                    modifier = Modifier.widthIn(min = 34.dp),
                )
            }
            is GestureHud.Seek -> {
                val sign = if (hud.delta >= 0) "+" else "−"
                Text(
                    fmtTime(hud.target),
                    color = Color.White,
                    style = Lp.type.bodyNum,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "$sign${fmtTime(kotlin.math.abs(hud.delta))}",
                    color = Color.White.copy(alpha = .72f),
                    style = Lp.type.metaNum,
                )
            }
            GestureHud.Boost2x -> {
                Icon(LpIcons.forward, null, Modifier.size(15.dp), tint = Color.White)
                Text(
                    "2.0x 快进中",
                    color = Color.White,
                    style = Lp.type.metaNum,
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
private fun HudMeterBar(value: Float) {
    Box(
        Modifier
            .width(88.dp)
            .height(4.dp)
            .clip(RoundedCornerShape(R.pill))
            .background(Color.White.copy(alpha = .24f)),
    ) {
        Box(
            Modifier
                .fillMaxWidth(value.coerceIn(0f, 1f))
                .height(4.dp)
                .clip(RoundedCornerShape(R.pill))
                .background(Color.White),
        )
    }
}

/** OSD 底排文字按钮（≥44dp 命中区，无底块补丁，支持弹幕启用状态点）。 */
@Composable
private fun OsdAction(
    label: String,
    icon: ImageVector? = null,
    activeDot: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .heightIn(min = Dim.tap)
            .clip(RoundedCornerShape(R.pill))
            .pressable(onClick)
            .padding(horizontal = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(15.dp), tint = Color.White)
            Spacer(Modifier.width(Sp.x4))
        }
        Text(
            label,
            color = Color.White.copy(alpha = .92f),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
        if (activeDot) {
            Spacer(Modifier.width(Sp.x4))
            Box(Modifier.size(4.dp).clip(CircleShape).background(Color.White))
        }
    }
}

/**
 * 动态细→粗进度条：
 * - 空闲态 `3.dp` 纤细轨道 → 拖动时 `LpSpring.snappy()` 弹性展开至 `8.dp`；
 * - 保留片头/片尾高亮段 + 章节刻度点，拖动经过章节/片头片尾边界时触发触觉反馈；
 * - 左右时间读数采用等宽数字 (`Lp.type.metaNum`)。
 */
@Composable
private fun DynamicProgressBar(
    position: Double,
    bufferedPosition: Double,
    duration: Double,
    heat: List<Float>,
    introRange: SkipRange?,
    outroRange: SkipRange?,
    chapterMarkers: List<Double>,
    onScrubPreview: (Double?) -> Unit,
    onSeek: (Double) -> Unit,
) {
    val enabled = duration > 0
    val haptic = LocalHapticFeedback.current
    val gold = Lp.colors.gold

    var scrubbing by remember { mutableStateOf(false) }
    var scrubPos by remember { mutableDoubleStateOf(position) }
    var trackWidthPx by remember { mutableFloatStateOf(1f) }

    val displayPos = if (scrubbing) scrubPos else position
    val fraction = if (enabled) (displayPos / duration).toFloat().coerceIn(0f, 1f) else 0f
    val bufferedFraction = if (enabled) {
        (maxOf(bufferedPosition, displayPos) / duration).toFloat().coerceIn(0f, 1f)
    } else {
        0f
    }

    val trackHeight by animateDpAsState(
        targetValue = if (scrubbing) 8.dp else 3.dp,
        animationSpec = LpSpring.snappy(),
        label = "trackH",
    )
    val thumbRadius by animateDpAsState(
        targetValue = if (scrubbing) 7.dp else 5.dp,
        animationSpec = LpSpring.snappy(),
        label = "thumbR",
    )

    val latestDuration by rememberUpdatedState(duration)
    val latestMarkers by rememberUpdatedState(chapterMarkers)
    val latestOnSeek by rememberUpdatedState(onSeek)
    val latestOnScrubPreview by rememberUpdatedState(onScrubPreview)

    fun crossedMarker(a: Double, b: Double): Boolean {
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        return latestMarkers.any { it > lo && it <= hi }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.x16),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            fmtTime(displayPos),
            color = Color.White.copy(alpha = .92f),
            style = Lp.type.metaNum,
            maxLines = 1,
        )
        Box(
            Modifier
                .weight(1f)
                .padding(horizontal = Sp.x12)
                .height(if (heat.isNotEmpty()) 40.dp else 32.dp)
                .onSizeChanged { trackWidthPx = it.width.toFloat().coerceAtLeast(1f) }
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures { offset ->
                        val frac = (offset.x / trackWidthPx).coerceIn(0f, 1f)
                        val target = frac * latestDuration
                        latestOnSeek(target)
                    }
                }
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            scrubbing = true
                            val frac = (offset.x / trackWidthPx).coerceIn(0f, 1f)
                            scrubPos = frac * latestDuration
                            latestOnScrubPreview(scrubPos)
                        },
                        onDragEnd = {
                            val target = scrubPos
                            scrubbing = false
                            latestOnScrubPreview(null)
                            latestOnSeek(target)
                        },
                        onDragCancel = {
                            scrubbing = false
                            latestOnScrubPreview(null)
                        },
                    ) { change, _ ->
                        change.consume()
                        val frac = (change.position.x / trackWidthPx).coerceIn(0f, 1f)
                        val next = frac * latestDuration
                        if (crossedMarker(scrubPos, next)) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        scrubPos = next
                        latestOnScrubPreview(next)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (heat.isNotEmpty()) {
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .align(Alignment.TopCenter),
                ) {
                    val cw = size.width / heat.size
                    heat.forEachIndexed { i, v ->
                        val h = v.coerceIn(0f, 1f) * size.height
                        if (h > 0.5f) drawRect(
                            gold.copy(alpha = .45f),
                            topLeft = Offset(i * cw, size.height - h),
                            size = Size(cw + .5f, h),
                        )
                    }
                }
            }

            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(24.dp)
                    .align(if (heat.isNotEmpty()) Alignment.BottomCenter else Alignment.Center),
            ) {
                val th = trackHeight.toPx()
                val cy = size.height / 2f
                val corner = CornerRadius(th / 2f, th / 2f)

                // 底轨
                drawRoundRect(
                    color = Color.White.copy(alpha = .18f),
                    topLeft = Offset(0f, cy - th / 2f),
                    size = Size(size.width, th),
                    cornerRadius = corner,
                )

                // 缓冲 / 缓存进度轨（Buffer Track）
                val bufferW = size.width * bufferedFraction
                if (bufferW > 0f) {
                    drawRoundRect(
                        color = Color.White.copy(alpha = .50f),
                        topLeft = Offset(0f, cy - th / 2f),
                        size = Size(bufferW, th),
                        cornerRadius = corner,
                    )
                }

                // 片头 / 片尾高亮区间
                if (enabled) {
                    listOfNotNull(introRange, outroRange).forEach { seg ->
                        val sx = ((seg.start / duration).toFloat().coerceIn(0f, 1f)) * size.width
                        val ex = ((seg.end / duration).toFloat().coerceIn(0f, 1f)) * size.width
                        if (ex > sx) {
                            drawRoundRect(
                                color = gold.copy(alpha = .78f),
                                topLeft = Offset(sx, cy - th / 2f),
                                size = Size(ex - sx, th),
                                cornerRadius = corner,
                            )
                        }
                    }
                }

                // 已播放进度
                val activeW = size.width * fraction
                if (activeW > 0f) {
                    drawRoundRect(
                        color = Color.White,
                        topLeft = Offset(0f, cy - th / 2f),
                        size = Size(activeW, th),
                        cornerRadius = corner,
                    )
                }

                // 章节刻度点
                if (enabled && chapterMarkers.isNotEmpty()) {
                    chapterMarkers.forEach { sec ->
                        val mx = ((sec / duration).toFloat().coerceIn(0f, 1f)) * size.width
                        drawLine(
                            color = Color.Black.copy(alpha = .45f),
                            start = Offset(mx, cy - th / 2f),
                            end = Offset(mx, cy + th / 2f),
                            strokeWidth = 1.5.dp.toPx(),
                            cap = StrokeCap.Butt,
                        )
                    }
                }

                // 拖动手柄圆点
                if (enabled) {
                    drawCircle(
                        color = Color.White,
                        radius = thumbRadius.toPx(),
                        center = Offset(activeW.coerceIn(0f, size.width), cy),
                    )
                }
            }
        }
        Text(
            if (enabled) fmtTime(duration) else "--:--",
            color = Color.White.copy(alpha = .72f),
            style = Lp.type.metaNum,
            maxLines = 1,
        )
    }
}

/**
 * 标题跑马灯。放得下就不滚，速度 30 dp/s，两头留停顿。
 */
@Composable
private fun Marquee(text: String, m: Modifier = Modifier) {
    Text(
        text,
        m.basicMarqueeCompat(),
        color = Color.White,
        style = Lp.type.body,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Clip,
    )
}

private fun Modifier.basicMarqueeCompat(): Modifier =
    this.basicMarquee(iterations = Int.MAX_VALUE, repeatDelayMillis = 2000, velocity = 30.dp)
