package xyz.linplayer.app.ui.player

import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * UI 运行时精确分轨与双条件防追尾碰撞检测。
 *
 * 解决 Go 侧固定 1920×1080 画布 + 字符估宽预排带来的问题：
 * - 20:9 / 21:9 宽屏、竖屏、分屏、折叠屏与平板下实际可视宽高比与 16:9 不同，
 *   按真实视口像素宽 + `Paint.measureText` 精确测量宽重新分配可视轨道，彻底消除错位与重叠。
 * - 滚动弹幕严格满足双条件防追尾（进场间距 + 离场不追尾 + 最小水平安全间距 `48f * sy`）。
 * - 顶部/底部定屏弹幕防重叠分轨，并自动避让底部字幕保护区（默认 14% 高度）。
 * - 增量滑动窗 + 代数标记（`laneGeneration` / `widthGeneration`）：正常前向播放每帧仅分配
 *   0–3 条新入场弹幕；seek 或转屏/改字号时仅重算当前可视窗，每帧热路径零对象分配。
 */
class DanmakuRetainer {
    companion object {
        const val LANE_DROPPED = -1
        private const val MAX_WIDTH_CACHE = 4096
        private const val BASE_MIN_GAP_1080P = 48f
    }

    private val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textWidthCache = HashMap<String, Float>(512)

    // 并行原始数组：避免每条弹幕装箱对象，消除 GC
    private var assignedLane = IntArray(0)
    private var assignedGen = IntArray(0)
    private var measuredWidth = FloatArray(0)
    private var widthGen = IntArray(0)

    private var laneGeneration = 1
    private var widthGeneration = 1

    // 轨道占用状态（仅随轨道数按需扩容，跨帧复用）
    private var rollUsed = BooleanArray(0)
    private var rollPrevTime = DoubleArray(0)
    private var rollPrevWidth = DoubleArray(0)
    private var topFree = DoubleArray(0)
    private var botFree = DoubleArray(0)

    // 增量分配游标
    private var nextAssignIdx = 0
    private var activeScanStart = 0
    private var lastNow = Double.NaN

    // 上一帧配置指纹（仅影响排版的量进入指纹；opacity 不进入，改透明度零重排）
    private var lastItemsRef: List<DmItem>? = null
    private var lastItemsSize = -1
    private var lastViewW = -1f
    private var lastViewH = -1f
    private var lastFontPxInt = -1
    private var lastBold = false
    private var lastLaneH = -1f
    private var lastRollSeconds = -1.0
    private var lastFixSeconds = -1.0
    private var lastRollLaneCount = -1
    private var lastTopLaneCount = -1
    private var lastBotLaneCount = -1
    private var lastMaxOnScreen = -1

    /**
     * 在每帧绘制前推进/同步轨道分配。
     *
     * - 仅在首次、换语料、视口/样式变更或 seek 跳转时重置轨道状态；
     * - 正常顺序播放仅对 `items[idx].t <= now` 的新入场弹幕做增量测量与分轨。
     */
    fun prepareFrame(
        layout: DmLayout,
        now: Double,
        viewW: Float,
        viewH: Float,
        area: Double,
        topLines: Int,
        bottomLines: Int,
        subtitleProtectBottomRatio: Float,
        maxOnScreen: Int,
    ) {
        val items = layout.items
        val n = items.size
        if (n == 0 || viewW <= 0f || viewH <= 0f || maxOnScreen <= 0) return

        val sy = (viewH / layout.resY.toFloat()).coerceAtLeast(0.01f)
        val fontPxInt = (layout.fontSize * sy).toFloat().roundToInt().coerceAtLeast(1)
        val laneH = (layout.laneHeight * sy).toFloat().coerceAtLeast(1f)
        val topMargin = 4f * sy
        val bottomSafe = viewH * subtitleProtectBottomRatio.coerceIn(0f, 0.5f)
        val safeArea = area.coerceIn(0.25, 1.0).toFloat()

        // 滚动区域高度受 area 与底部字幕保护区双重约束
        val usableH = (viewH - bottomSafe).coerceAtLeast(laneH)
        val rollH = minOf(viewH * safeArea, usableH)
        val rollLaneCount = (rollH / laneH).toInt().coerceAtLeast(1)
        val maxFixLanes = ((usableH - topMargin) / laneH).toInt().coerceAtLeast(0)
        val topLaneCount = topLines.coerceIn(0, maxFixLanes)
        val botLaneCount = bottomLines.coerceIn(0, maxFixLanes)

        val minGap = (BASE_MIN_GAP_1080P * sy).coerceAtMost(viewW * 0.45f)
        val maxLife = maxOf(layout.rollSeconds, layout.fixSeconds)

        var needResetLanes = false
        var needResetWidths = false

        if (lastItemsRef !== items || lastItemsSize != n) {
            ensureItemCapacity(n)
            lastItemsRef = items
            lastItemsSize = n
            needResetLanes = true
            needResetWidths = true
        }

        if (lastFontPxInt != fontPxInt || lastBold != layout.bold) {
            lastFontPxInt = fontPxInt
            lastBold = layout.bold
            val tf = if (layout.bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            if (measurePaint.typeface !== tf) measurePaint.typeface = tf
            measurePaint.textSize = fontPxInt.toFloat()
            textWidthCache.clear()
            needResetWidths = true
            needResetLanes = true
        }

        if (abs(lastViewW - viewW) > 0.5f ||
            abs(lastViewH - viewH) > 0.5f ||
            abs(lastLaneH - laneH) > 0.05f ||
            lastRollSeconds != layout.rollSeconds ||
            lastFixSeconds != layout.fixSeconds ||
            lastRollLaneCount != rollLaneCount ||
            lastTopLaneCount != topLaneCount ||
            lastBotLaneCount != botLaneCount ||
            lastMaxOnScreen != maxOnScreen
        ) {
            lastViewW = viewW
            lastViewH = viewH
            lastLaneH = laneH
            lastRollSeconds = layout.rollSeconds
            lastFixSeconds = layout.fixSeconds
            lastRollLaneCount = rollLaneCount
            lastTopLaneCount = topLaneCount
            lastBotLaneCount = botLaneCount
            lastMaxOnScreen = maxOnScreen
            needResetLanes = true
        }

        if (needResetWidths) {
            bumpWidthGeneration()
        }

        // 向后 seek 或大幅前向跳转：仅重排当前时间窗
        if (lastNow.isNaN() || now < lastNow - 1e-6 || now - lastNow > maxLife) {
            needResetLanes = true
        }

        if (needResetLanes) {
            bumpLaneGeneration()
            ensureLaneCapacity(rollLaneCount, topLaneCount, botLaneCount)
            for (i in 0 until rollLaneCount) rollUsed[i] = false
            for (i in 0 until topLaneCount) topFree[i] = Double.NEGATIVE_INFINITY
            for (i in 0 until botLaneCount) botFree[i] = Double.NEGATIVE_INFINITY
            nextAssignIdx = dmFirstAtOrAfter(items, now - maxLife)
            activeScanStart = nextAssignIdx
        }

        val viewWD = viewW.toDouble()
        val minGapD = minGap.toDouble()
        val rollSec = layout.rollSeconds
        val fixSec = layout.fixSeconds

        while (nextAssignIdx < n) {
            val idx = nextAssignIdx
            val d = items[idx]
            if (d.t > now) break
            nextAssignIdx++

            val span = if (d.mode == 1) rollSec else fixSec
            // seek 重建窗口时，跳过在当前时刻已完全过期的定屏弹幕，避免顶/底部出现空行
            if (d.t + span <= now) {
                assignedLane[idx] = LANE_DROPPED
                assignedGen[idx] = laneGeneration
                continue
            }

            // 统计此时刻仍同屏活跃的已分配弹幕数，超限时丢弃而不虚占轨道
            while (activeScanStart < idx && items[activeScanStart].t < d.t - maxLife) {
                activeScanStart++
            }
            var activeCount = 0
            for (j in activeScanStart until idx) {
                if (assignedGen[j] == laneGeneration && assignedLane[j] >= 0) {
                    val prev = items[j]
                    val prevSpan = if (prev.mode == 1) rollSec else fixSec
                    if (d.t - prev.t <= prevSpan) {
                        activeCount++
                        if (activeCount >= maxOnScreen) break
                    }
                }
            }
            if (activeCount >= maxOnScreen) {
                assignedLane[idx] = LANE_DROPPED
                assignedGen[idx] = laneGeneration
                continue
            }

            val w = measureItemWidth(idx, d.text)
            val lane = when (d.mode) {
                1 -> {
                    val picked = pickRollLane(d.t, w.toDouble(), viewWD, minGapD, rollSec, rollLaneCount)
                    if (picked >= 0) {
                        rollUsed[picked] = true
                        rollPrevTime[picked] = d.t
                        rollPrevWidth[picked] = w.toDouble()
                    }
                    picked
                }
                5 -> {
                    val picked = pickFixedLane(topFree, topLaneCount, d.t)
                    if (picked >= 0) topFree[picked] = d.t + fixSec
                    picked
                }
                else -> {
                    val picked = pickFixedLane(botFree, botLaneCount, d.t)
                    if (picked >= 0) botFree[picked] = d.t + fixSec
                    picked
                }
            }
            assignedLane[idx] = lane
            assignedGen[idx] = laneGeneration
        }

        lastNow = now
    }

    /** 查询第 [index] 条弹幕已分配的可视轨道；未分配或被防重叠丢弃时返回 [LANE_DROPPED] (-1)。 */
    fun laneOf(index: Int): Int {
        if (index < 0 || index >= assignedGen.size) return LANE_DROPPED
        return if (assignedGen[index] == laneGeneration) assignedLane[index] else LANE_DROPPED
    }

    /** 查询第 [index] 条弹幕经 `Paint.measureText` 精确测量的像素宽。 */
    fun widthOf(index: Int): Float {
        if (index < 0 || index >= widthGen.size) return 0f
        return if (widthGen[index] == widthGeneration) measuredWidth[index] else 0f
    }

    private fun measureItemWidth(idx: Int, text: String): Float {
        if (widthGen[idx] == widthGeneration) return measuredWidth[idx]
        val cached = textWidthCache[text]
        val w = if (cached != null) {
            cached
        } else {
            val measured = measurePaint.measureText(text)
            if (textWidthCache.size < MAX_WIDTH_CACHE) {
                textWidthCache[text] = measured
            }
            measured
        }
        measuredWidth[idx] = w
        widthGen[idx] = widthGeneration
        return w
    }

    private fun pickRollLane(
        now: Double,
        width: Double,
        viewWidth: Double,
        minGap: Double,
        rollSeconds: Double,
        laneCount: Int,
    ): Int {
        for (i in 0 until laneCount) {
            if (!rollUsed[i]) return i
            if (canPlaceRollDanmaku(
                    prevTime = rollPrevTime[i],
                    prevWidth = rollPrevWidth[i],
                    now = now,
                    width = width,
                    viewWidth = viewWidth,
                    minGap = minGap,
                    rollSeconds = rollSeconds,
                )
            ) {
                return i
            }
        }
        return LANE_DROPPED
    }

    private fun pickFixedLane(free: DoubleArray, laneCount: Int, now: Double): Int {
        for (i in 0 until laneCount) {
            if (now >= free[i]) return i
        }
        return LANE_DROPPED
    }

    private fun ensureItemCapacity(n: Int) {
        if (assignedLane.size < n) {
            assignedLane = IntArray(n)
            assignedGen = IntArray(n)
            measuredWidth = FloatArray(n)
            widthGen = IntArray(n)
        }
    }

    private fun ensureLaneCapacity(rollCount: Int, topCount: Int, botCount: Int) {
        if (rollUsed.size < rollCount) {
            rollUsed = BooleanArray(rollCount)
            rollPrevTime = DoubleArray(rollCount)
            rollPrevWidth = DoubleArray(rollCount)
        }
        if (topFree.size < topCount) {
            topFree = DoubleArray(topCount)
        }
        if (botFree.size < botCount) {
            botFree = DoubleArray(botCount)
        }
    }

    private fun bumpLaneGeneration() {
        laneGeneration++
        if (laneGeneration <= 0) {
            assignedGen.fill(0)
            laneGeneration = 1
        }
    }

    private fun bumpWidthGeneration() {
        widthGeneration++
        if (widthGeneration <= 0) {
            widthGen.fill(0)
            widthGeneration = 1
        }
    }
}

/**
 * 滚动弹幕双条件防追尾纯函数判定：
 * - 条件 1（进场间距）：后一条进场时，前一条尾巴已完全进入画面且留出至少 [minGap]。
 * - 条件 2（离场防追尾）：前一条尾巴离开左边缘时，后一条头部仍距左边缘至少 [minGap]，
 *   防止长弹幕（速度更快）在中途追上并撞穿前一条短弹幕。
 */
internal fun canPlaceRollDanmaku(
    prevTime: Double,
    prevWidth: Double,
    now: Double,
    width: Double,
    viewWidth: Double,
    minGap: Double,
    rollSeconds: Double,
): Boolean {
    if (viewWidth <= 0.0 || rollSeconds <= 0.0) return false
    val tTailIn = prevTime + (prevWidth + minGap) / (viewWidth + prevWidth) * rollSeconds
    if (now < tTailIn) return false
    val tNoCatchup = prevTime + (width + minGap) / (viewWidth + width) * rollSeconds
    if (now < tNoCatchup) return false
    return true
}
