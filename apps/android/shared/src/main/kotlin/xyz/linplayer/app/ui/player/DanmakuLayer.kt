package xyz.linplayer.app.ui.player

import android.app.ActivityManager
import android.content.Context
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str

/**
 * 弹幕绘制层。
 *
 * ☠☠ **弹幕以前是交给 mpv 的 `osd-overlay` 画的,那条路整段废掉了。**
 * 它有三个各自致命的毛病:Exo 内核下 mpv 手里没有这一片(而命令照样返回成功);
 * 位置从 `time-pos` 插出来,而 time-pos 只在**视频帧边界**更新,24fps 片源上
 * 弹幕就跟着 24Hz 一顿一顿;每秒 120 条 overlay 命令全压在 mpv 的核心线程上,
 * 而那条线程同时在解封装和解图形字幕。
 *
 * 画在 View 层这三条一条都不存在:帧回调是 Compose 自己的,和内核无关。
 *
 * ★ 排版(哪条排第几轨、排不下丢哪条)仍在核心层,这里只做两件事:
 *   按帧把 x 插出来、把字画上去。见 `core/player/danmakustyle.go`。
 */

/** 一条排好版的弹幕。字段名照 `player.danmakuLayout` 的单字母键。 */
class DmItem(
    val t: Double,
    val mode: Int,
    val lane: Int,
    /** 核心层估的文本宽,单位是 1920×1080 画布的像素。 */
    val w: Double,
    val color: Int,
    val text: String,
)

/** 一整份排版结果 + 已经把缩放和速度折算进去的几何量。 */
class DmLayout(
    val resX: Double,
    val resY: Double,
    val laneHeight: Double,
    val rollSeconds: Double,
    val fixSeconds: Double,
    val fontSize: Double,
    val opacity: Double,
    val bold: Boolean,
    /** 按时刻升序 —— 每帧靠二分找起点,不遍历全表。 */
    val items: List<DmItem>,
) {
    /** 仅替换不透明度并共享同一份 [items] 引用，零 JSON 重传、零轨道重排。 */
    fun withOpacity(newOpacity: Double): DmLayout = DmLayout(
        resX = resX,
        resY = resY,
        laneHeight = laneHeight,
        rollSeconds = rollSeconds,
        fixSeconds = fixSeconds,
        fontSize = fontSize,
        opacity = newOpacity,
        bold = bold,
        items = items,
    )
}

fun parseDmLayout(r: JsonObject?): DmLayout? {
    r ?: return null
    val items = r["items"].arr().mapNotNull { e ->
        val o = e.obj() ?: return@mapNotNull null
        DmItem(
            t = o.dbl("t") ?: return@mapNotNull null,
            mode = (o.long("m") ?: 1).toInt(),
            lane = (o.long("l") ?: 0).toInt(),
            w = o.dbl("w") ?: 0.0,
            color = (o.long("c") ?: 0xFFFFFF).toInt(),
            text = o.str("u") ?: return@mapNotNull null,
        )
    }
    return DmLayout(
        resX = r.dbl("res_x") ?: 1920.0,
        resY = r.dbl("res_y") ?: 1080.0,
        laneHeight = r.dbl("lane_height") ?: 54.0,
        rollSeconds = r.dbl("roll_seconds") ?: 8.0,
        fixSeconds = r.dbl("fix_seconds") ?: 5.0,
        fontSize = r.dbl("font_size") ?: 40.0,
        opacity = r.dbl("opacity") ?: 1.0,
        bold = r.bool("bold"),
        items = items,
    )
}

/** 基准硬对齐阈值(秒):1x 及以下轮询期望位置与当前弹幕钟差过此值判定为 seek / 换片。 */
private const val DM_BASE_SEEK_THRESHOLD_SECS = 1.0

/** 轮询值显著回退阈值(秒):超过此值直接判为短向后 seek,立即硬重置(关闭短向后 seek 冻结 Bug)。 */
private const val DM_BACKWARD_SEEK_SECS = 0.15

/** 停滞收口速率(1/s):60Hz 下 `1 - exp(-5/60) ≈ 0.080`,高刷屏按 `dt` 归一化。 */
private const val DM_PULL_RATE = 5.0

/** 轮询值停滞时的最大墙钟外推时长(秒):覆盖 4Hz(0.25s) 正常抖动,真卡顿时及时停稳不飞走。 */
private const val DM_MAX_EXTRAPOLATE_SECS = 0.5

/** PLL 死区半径(秒):±30ms 内不做速度修正,消除帧时间戳量化抖动。 */
private const val DM_DEADZONE_SECS = 0.030

/** PLL 比例增益(1/s)与倍速限幅区间:超出死区后以 0.95x–1.05x 丝滑收敛,永不急冲或倒退。 */
private const val DM_PLL_KP = 2.0
private const val DM_PLL_MIN_GAIN = 0.95
private const val DM_PLL_MAX_GAIN = 1.05

/** 动态适配 0.25x–4.0x 倍速的 seek 阈值(秒)。 */
internal fun dmSeekThreshold(speed: Double): Double {
    val s = if (speed.isFinite() && speed > 0.0) speed else 1.0
    return maxOf(DM_BASE_SEEK_THRESHOLD_SECS, 0.65 * s)
}

/** 动态适配 0.25x–4.0x 倍速的最大媒体外推时长(秒):完整覆盖 4Hz 轮询且严格小于 seek 阈值。 */
internal fun dmMaxExtrapolateMedia(speed: Double): Double {
    val s = if (speed.isFinite() && speed > 0.0) speed else 1.0
    return minOf(DM_MAX_EXTRAPOLATE_SECS * s, dmSeekThreshold(s) - 0.15).coerceAtLeast(0.1)
}

/** ±30ms 死区 + 限幅比例 PLL(0.95x–1.05x) 单步推进(不含硬 seek 跳转)。 */
private fun dmPllStep(clock: Double, target: Double, safeDt: Double, safeSpeed: Double): Double {
    val next = clock + safeDt * safeSpeed
    val drift = target - next
    if (abs(drift) <= DM_DEADZONE_SECS) return next
    if (safeDt <= 0.0) return clock + drift * 0.08
    if (safeSpeed <= 0.0) return clock
    val excess = if (drift > 0.0) drift - DM_DEADZONE_SECS else drift + DM_DEADZONE_SECS
    val gain = (1.0 + excess * DM_PLL_KP).coerceIn(DM_PLL_MIN_GAIN, DM_PLL_MAX_GAIN)
    val candidate = clock + safeDt * safeSpeed * gain
    return if (drift > 0.0) minOf(target, candidate) else maxOf(target, candidate)
}

/**
 * 弹幕钟走一帧。`target` 是**当前时刻**的期望播放位置,`dt` 是这一帧过了多少秒。
 *
 * 采用 ±30ms 死区 + 限幅比例 PLL(0.95x–1.05x) 软对表:
 * - 误差在 ±30ms 内纯按 `dt * speed` 匀速走表,彻底消除 24fps 时间戳量化抖动;
 * - 超出死区按 0.95x–1.05x 比例限幅平滑收敛,60Hz/120Hz/144Hz 速率一致且绝不倒退;
 * - 差过动态 seek 阈值直接硬对齐。
 */
fun dmTick(clock: Double, target: Double, dt: Double, speed: Double): Double {
    if (!clock.isFinite() || !target.isFinite()) return if (target.isFinite()) target else 0.0
    val safeDt = if (dt.isFinite() && dt > 0.0) dt else 0.0
    val safeSpeed = if (speed.isFinite() && speed > 0.0) speed else 0.0
    if (abs(target - clock) > dmSeekThreshold(safeSpeed)) return target
    val candidate = dmPllStep(clock, target, safeDt, safeSpeed)
    return if (safeDt > 0.0 && target < clock + safeDt * safeSpeed) maxOf(clock, candidate) else candidate
}

/**
 * 带采样锚点的弹幕时钟。
 *
 * ☠ **不能直接拿轮询来的 `position` 当每帧 `target`。**
 * 播放器每 250ms(4Hz) 报一次位置,两拍之间 `position` 纹丝不动;
 * 直接往滞后的 `position` 回拉,120Hz 屏上每 250ms 会出现急冲 → 刹停的周期顿挫。
 * 本时钟补齐全部 6 处边界:
 * 1. `buffering == true` 立即冻结,零超冲;
 * 2. `seekEpoch` 变化 或 `polledPos < lastPolled - 0.15` 立即硬重置,关闭短向后 seek 冻结 Bug;
 * 3. `0.25x–4.0x` 倍速动态适配 seek 阈值与外推上限,`4.0x` 不再周期误触 `stalled`;
 * 4. ±30ms 死区 + 0.95x–1.05x 限幅比例 PLL 平滑收敛;
 * 5. 非 seek 帧单调不倒退,且始终不突破 `lastPolled + maxMedia` 上界;
 * 6. 暂停原地冻结、暂停期间拖动进度条立即硬对齐。
 */
class DmClock(initialPos: Double, initialSeekEpoch: Long = 0L) {
    var value: Double = if (initialPos.isFinite()) initialPos else 0.0
        private set
    private var lastPolled: Double = value
    private var sincePoll: Double = 0.0
    private var extrapolatedMedia: Double = 0.0
    private var lastSpeed: Double = 1.0
    private var lastSeekEpoch: Long = initialSeekEpoch
    private var pendingSeek: Boolean = false
    private var seekOriginPolled: Double = value

    fun reset(pos: Double) {
        val safe = if (pos.isFinite()) pos else 0.0
        value = safe
        lastPolled = safe
        sincePoll = 0.0
        extrapolatedMedia = 0.0
    }

    /** 暂停态同步:仅在轮询位置真正变化或 seekEpoch 递增时硬对齐,避免刚点暂停就回退到旧轮询值。 */
    fun syncPaused(polledPos: Double, seekEpoch: Long = lastSeekEpoch): Double {
        if (!polledPos.isFinite()) return value
        if (seekEpoch != lastSeekEpoch) {
            lastSeekEpoch = seekEpoch
            pendingSeek = (polledPos == lastPolled)
            seekOriginPolled = lastPolled
            reset(polledPos)
            return value
        }
        if (polledPos != lastPolled) {
            pendingSeek = false
            reset(polledPos)
        }
        return value
    }

    /** 恢复播放:若轮询值或 seekEpoch 已变则硬对齐;否则原地续走并保留当前超前量,避免恢复瞬间回跳。 */
    fun resume(polledPos: Double, seekEpoch: Long = lastSeekEpoch): Double {
        if (!polledPos.isFinite()) return value
        if (seekEpoch != lastSeekEpoch) {
            lastSeekEpoch = seekEpoch
            pendingSeek = (polledPos == lastPolled)
            seekOriginPolled = lastPolled
            reset(polledPos)
            return value
        }
        if (polledPos != lastPolled) {
            pendingSeek = false
            reset(polledPos)
        } else {
            // 正常暂停恢复留足一拍轮询余量;若暂停前已处于缓冲停滞态则不续命
            if (sincePoll < DM_MAX_EXTRAPOLATE_SECS) {
                sincePoll = minOf(sincePoll, 0.25)
            }
            extrapolatedMedia = (value - lastPolled).coerceIn(0.0, dmMaxExtrapolateMedia(lastSpeed))
        }
        return value
    }

    fun step(
        polledPos: Double,
        dt: Double,
        speed: Double,
        buffering: Boolean = false,
        seekEpoch: Long = lastSeekEpoch,
    ): Double {
        if (!polledPos.isFinite()) return value
        val safeDt = if (dt.isFinite() && dt > 0.0) dt else 0.0
        val safeSpeed = if (speed.isFinite() && speed > 0.0) speed else 0.0
        if (safeSpeed > 0.0) lastSpeed = safeSpeed

        val refSpeed = if (safeSpeed > 0.0) safeSpeed else lastSpeed
        val seekThresh = dmSeekThreshold(refSpeed)
        val maxMedia = dmMaxExtrapolateMedia(refSpeed)

        // 1. 显式 seekEpoch 变化:立即重置;若底层异步轮询尚未回传新位置,挂起 pendingSeek 等首拍到位
        if (seekEpoch != lastSeekEpoch) {
            lastSeekEpoch = seekEpoch
            pendingSeek = (polledPos == lastPolled)
            seekOriginPolled = lastPolled
            reset(polledPos)
            return value
        }
        if (pendingSeek && polledPos != seekOriginPolled) {
            pendingSeek = false
            reset(polledPos)
            return value
        }

        // 2. 轮询位置显著回退(> 150ms):短向后 seek 立即硬重置,绝不冻结等待
        if (polledPos < lastPolled - DM_BACKWARD_SEEK_SECS) {
            pendingSeek = false
            reset(polledPos)
            return value
        }

        // 3. 缓冲中立即冻结,零超冲(若缓冲中发生大幅 seek 仍立即对齐)
        if (buffering) {
            if (abs(polledPos - value) > seekThresh) {
                pendingSeek = false
                reset(polledPos)
            } else if (polledPos != lastPolled) {
                lastPolled = polledPos
                sincePoll = 0.0
                extrapolatedMedia = (value - lastPolled).coerceIn(0.0, maxMedia)
            }
            return value
        }

        if (polledPos != lastPolled) {
            lastPolled = polledPos
            sincePoll = 0.0
            extrapolatedMedia = 0.0
        } else {
            val remainWall = (DM_MAX_EXTRAPOLATE_SECS - sincePoll).coerceAtLeast(0.0)
            val activeDt = minOf(safeDt, remainWall)
            sincePoll += safeDt
            if (pendingSeek && sincePoll > 1.0) pendingSeek = false
            extrapolatedMedia = (extrapolatedMedia + activeDt * safeSpeed)
                .coerceAtMost(maxMedia)
        }

        val expected = lastPolled + extrapolatedMedia
        if (expected - value > seekThresh) {
            value = expected
            return value
        }

        val stalled = sincePoll > DM_MAX_EXTRAPOLATE_SECS || extrapolatedMedia >= maxMedia
        if (stalled) {
            // 已达外推上限:只允许正向收口到 expected,绝不倒退向右滑
            if (expected > value) {
                val alpha = if (safeDt > 0.0) 1.0 - exp(-DM_PULL_RATE * safeDt) else 0.08
                value = minOf(expected, value + (expected - value) * alpha)
            }
            return value
        }

        val stepped = dmPllStep(value, expected, safeDt, safeSpeed)
        // 归纳上界:连续缓冲也不会把时钟推高过 lastPolled + maxMedia,
        // 既杜绝再次触发 stalled 时的回弹,也保证恢复时绝不误触 seek 硬跳
        val ceiling = maxOf(value, lastPolled + maxMedia)
        value = maxOf(value, minOf(stepped, ceiling))
        return value
    }
}

/**
 * 一条滚动弹幕在 `now` 时刻的左边缘。
 *
 * 从右沿出发,走到整条完全离开左边为止 —— 走的距离是 `width + w`,不是 `width`。
 * 少算这一截的表现是长弹幕还没走完就在左边被瞬间抹掉。
 */
fun dmRollX(width: Double, w: Double, age: Double, roll: Double): Double =
    width - age / roll * (width + w)

/** 二分找第一条 `t >= from` 的下标。列表按 t 升序。 */
fun dmFirstAtOrAfter(items: List<DmItem>, from: Double): Int {
    var lo = 0
    var hi = items.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (items[mid].t < from) lo = mid + 1 else hi = mid
    }
    return lo
}

/**
 * @param positionProvider 播放位置提供者(秒)。通过 lambda 延迟到帧循环读取,彻底避免父 Composable 4Hz 重组。
 * @param buffering 播放器是否处于缓冲态;为 true 时弹幕钟立即冻结,零超冲。
 * @param seekEpoch 每次主动 seek 递增的代数,触发弹幕钟立即硬重置。
 * @param mediaKey 媒体标识(如 itemId),切集时自动重置弹幕钟。
 * @param clockProvider 可选高精度直读时钟(如 ExoPlayer `exo.currentPosition / 1000.0`)。
 * @param maxOnScreen 单帧最大绘制条数上限,防高能弹幕潮掉帧。
 * @param subtitleProtectBottomRatio 底部字幕保护区占比(默认 14%),底部弹幕自动避开该区域。
 */
@Composable
fun DanmakuLayer(
    layout: DmLayout?,
    positionProvider: () -> Double,
    paused: Boolean,
    speed: Double,
    modifier: Modifier = Modifier,
    buffering: Boolean = false,
    seekEpoch: Long = 0L,
    mediaKey: Any? = null,
    clockProvider: (() -> Double)? = null,
    maxOnScreen: Int = 100,
    subtitleProtectBottomRatio: Float = 0.14f,
    area: Double = DanmakuStyle.area.doubleValue,
    topLines: Int = DanmakuStyle.topLines.intValue,
    bottomLines: Int = DanmakuStyle.bottomLines.intValue,
) {
    if (layout == null || layout.items.isEmpty()) return

    /* ★ 使用 positionProvider + Snapshot.withoutReadObservation 隔离重组作用域:
       position 在帧循环或 snapshotFlow 中读取,不进入 DanmakuLayer 与父级的组合阶段。 */
    val dmClock = remember(mediaKey) {
        val initPos = Snapshot.withoutReadObservation {
            clockProvider?.invoke()?.takeIf { it.isFinite() && it >= 0.0 } ?: positionProvider()
        }
        DmClock(initPos, seekEpoch)
    }
    val clock = remember(mediaKey) { mutableDoubleStateOf(dmClock.value) }
    val currentPositionProvider = rememberUpdatedState(positionProvider)
    val currentClockProvider = rememberUpdatedState(clockProvider)
    val currentSpeed = rememberUpdatedState(speed)
    val currentBuffering = rememberUpdatedState(buffering)
    val currentSeekEpoch = rememberUpdatedState(seekEpoch)

    LaunchedEffect(paused, mediaKey) {
        if (paused) return@LaunchedEffect
        val resumePos = currentClockProvider.value?.invoke()?.takeIf { it.isFinite() && it >= 0.0 }
            ?: currentPositionProvider.value()
        clock.doubleValue = dmClock.resume(resumePos, currentSeekEpoch.value)
        var last = withFrameNanos { it }
        while (true) {
            withFrameNanos { n ->
                val dt = ((n - last) / 1_000_000_000.0).coerceIn(0.0, 0.25)
                last = n
                val sample = currentClockProvider.value?.invoke()?.takeIf { it.isFinite() && it >= 0.0 }
                    ?: currentPositionProvider.value()
                clock.doubleValue = dmClock.step(
                    polledPos = sample,
                    dt = dt,
                    speed = currentSpeed.value,
                    buffering = currentBuffering.value,
                    seekEpoch = currentSeekEpoch.value,
                )
            }
        }
    }
    // 暂停时原地冻结;仅在暂停期间拖了进度条(position 或 seekEpoch 变化)才硬对
    LaunchedEffect(paused, mediaKey) {
        if (!paused) return@LaunchedEffect
        snapshotFlow {
            val polled = currentPositionProvider.value()
            val epoch = currentSeekEpoch.value
            val exact = currentClockProvider.value?.invoke()?.takeIf { it.isFinite() && it >= 0.0 } ?: polled
            Triple(exact, polled, epoch)
        }.distinctUntilChanged().collect { (exact, _, epoch) ->
            clock.doubleValue = dmClock.syncPaused(exact, epoch)
        }
    }

    // 低内存设备按 1024×1024 (4MB) 分配图集，常规设备按 2048×1024 (8MB) 硬上限分配
    val context = LocalContext.current
    val lowMem = remember(context) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        am?.isLowRamDevice == true || (am?.memoryClass ?: 256) <= 128
    }
    val atlas = remember(lowMem) {
        if (lowMem) {
            DanmakuAtlas(DanmakuAtlas.LOW_MEM_WIDTH, DanmakuAtlas.LOW_MEM_HEIGHT)
        } else {
            DanmakuAtlas(DanmakuAtlas.DEFAULT_WIDTH, DanmakuAtlas.DEFAULT_HEIGHT)
        }
    }
    DisposableEffect(atlas) {
        onDispose { atlas.release() }
    }

    // 运行时精确分轨器与跨帧复用绘制对象：每帧热路径 0 对象分配 / 0 GC
    val retainer = remember { DanmakuRetainer() }
    val blitPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG) }
    val fallbackFill = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val fallbackStroke = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
    }
    val fallbackFm = remember { Paint.FontMetrics() }
    val dstRect = remember { RectF() }

    Canvas(modifier) {
        drawDanmaku(
            l = layout,
            now = clock.doubleValue,
            atlas = atlas,
            retainer = retainer,
            blitPaint = blitPaint,
            fallbackFill = fallbackFill,
            fallbackStroke = fallbackStroke,
            fallbackFm = fallbackFm,
            dstRect = dstRect,
            maxOnScreen = maxOnScreen,
            subtitleProtectBottomRatio = subtitleProtectBottomRatio,
            area = area,
            topLines = topLines,
            bottomLines = bottomLines,
        )
    }
}

/**
 * 基于 [DanmakuAtlas] 纹理图集 + [DanmakuRetainer] 运行时精确分轨的高性能渲染路径：
 * - 常规弹幕仅在首次入场时离屏光栅化一次（全向纯黑 85% 真描边 + 正文），
 *   后续数百帧单遍 `drawBitmap` 采样（复用 [dstRect] / [blitPaint]，每帧 0 对象分配）；
 * - 单条超宽超过图集宽度或极端回退场景，优雅回退为直接双遍 `drawText`（描边 + 正文）。
 */
private fun DrawScope.drawDanmaku(
    l: DmLayout,
    now: Double,
    atlas: DanmakuAtlas,
    retainer: DanmakuRetainer,
    blitPaint: Paint,
    fallbackFill: Paint,
    fallbackStroke: Paint,
    fallbackFm: Paint.FontMetrics,
    dstRect: RectF,
    maxOnScreen: Int,
    subtitleProtectBottomRatio: Float,
    area: Double,
    topLines: Int,
    bottomLines: Int,
) {
    if (size.height <= 0f || size.width <= 0f || maxOnScreen <= 0) return
    val sy = size.height / l.resY.toFloat()
    val fontPx = (l.fontSize * sy).toFloat().roundToInt().coerceAtLeast(1).toFloat()
    val laneH = (l.laneHeight * sy).toFloat().coerceAtLeast(1f)
    val topMargin = 4f * sy
    val bottomSafe = size.height * subtitleProtectBottomRatio.coerceIn(0f, 0.5f)
    val alpha = (l.opacity.coerceIn(0.0, 1.0) * 255.0).roundToInt().coerceIn(0, 255)
    if (alpha <= 0) return

    // 1. 帧首推进图集维护与运行时精确分轨（均在录制本帧 drawBitmap 之前完成）
    atlas.beginFrame(System.nanoTime(), fontPx, l.bold)
    retainer.prepareFrame(
        layout = l,
        now = now,
        viewW = size.width,
        viewH = size.height,
        area = area,
        topLines = topLines,
        bottomLines = bottomLines,
        subtitleProtectBottomRatio = subtitleProtectBottomRatio,
        maxOnScreen = maxOnScreen,
    )

    blitPaint.alpha = alpha
    val atlasBmp = atlas.bitmap
    val life = maxOf(l.rollSeconds, l.fixSeconds)
    val items = l.items
    var i = dmFirstAtOrAfter(items, now - life)
    var drawn = 0
    var fallbackConfigured = false
    var fallbackAscent = 0f

    drawIntoCanvas { c ->
        val nc = c.nativeCanvas
        while (i < items.size) {
            if (drawn >= maxOnScreen) break
            val idx = i
            val d = items[idx]
            i++
            if (d.t > now) break
            val age = now - d.t
            val span = if (d.mode == 1) l.rollSeconds else l.fixSeconds
            if (age > span) continue

            val lane = retainer.laneOf(idx)
            if (lane < 0) continue
            val wPx = retainer.widthOf(idx)

            val x: Float
            val topPx: Float
            when (d.mode) {
                1 -> {
                    x = dmRollX(size.width.toDouble(), wPx.toDouble(), age, l.rollSeconds).toFloat()
                    topPx = topMargin + lane * laneH
                }
                5 -> {
                    x = (size.width - wPx) * 0.5f
                    topPx = topMargin + lane * laneH
                }
                else -> {
                    x = (size.width - wPx) * 0.5f
                    topPx = size.height - bottomSafe - topMargin - (lane + 1) * laneH
                }
            }
            if (x > size.width || x + wPx < 0f || topPx + laneH < 0f || topPx > size.height) continue

            val slot = if (atlasBmp != null) {
                atlas.getOrRasterize(d.text, d.color, fontPx, l.bold)
            } else {
                null
            }
            if (slot != null && atlasBmp != null) {
                val drawLeft = x - slot.padX
                val drawTop = topPx - slot.padY
                dstRect.set(drawLeft, drawTop, drawLeft + slot.width, drawTop + slot.height)
                nc.drawBitmap(atlasBmp, slot.rect, dstRect, blitPaint)
            } else {
                // 单条弹幕超宽超过图集宽度或图集临时满载：优雅回退直接双遍 drawText（描边 + 正文）
                if (!fallbackConfigured) {
                    val tf = if (l.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    if (fallbackFill.typeface !== tf) fallbackFill.typeface = tf
                    if (fallbackStroke.typeface !== tf) fallbackStroke.typeface = tf
                    fallbackFill.textSize = fontPx
                    fallbackStroke.textSize = fontPx
                    fallbackStroke.strokeWidth = maxOf(2f, fontPx * 0.08f)
                    fallbackStroke.color = ((alpha * 217 / 255) shl 24)
                    fallbackFill.getFontMetrics(fallbackFm)
                    fallbackAscent = (-fallbackFm.ascent).coerceAtLeast(fontPx * 0.8f)
                    fallbackConfigured = true
                }
                val baseline = topPx + fallbackAscent
                fallbackFill.color = (alpha shl 24) or (d.color and 0xFFFFFF)
                nc.drawText(d.text, x, baseline, fallbackStroke)
                nc.drawText(d.text, x, baseline, fallbackFill)
            }
            drawn++
        }
    }
}
