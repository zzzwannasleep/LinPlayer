package xyz.linplayer.tvlegacy.player

import android.graphics.Paint
import android.graphics.Typeface
import kotlin.math.abs
import kotlin.math.roundToInt

/** 运行时精确分轨与双条件防追尾碰撞检测（零 Compose 依赖）。 */
class DanmakuRetainer {
    companion object {
        const val LANE_DROPPED = -1
        private const val MAX_WIDTH_CACHE = 2048
        private const val BASE_MIN_GAP_1080P = 48f
    }

    private val measurePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textWidthCache = HashMap<String, Float>(256)

    private var assignedLane = IntArray(0)
    private var assignedGen = IntArray(0)
    private var measuredWidth = FloatArray(0)
    private var widthGen = IntArray(0)
    private var laneGeneration = 1
    private var widthGeneration = 1

    private var rollUsed = BooleanArray(0)
    private var rollPrevTime = DoubleArray(0)
    private var rollPrevWidth = DoubleArray(0)
    private var topFree = DoubleArray(0)
    private var botFree = DoubleArray(0)

    private var nextAssignIdx = 0
    private var activeScanStart = 0
    private var lastNow = Double.NaN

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
        if (needResetWidths) bumpWidthGeneration()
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
            if (d.t + span <= now) {
                assignedLane[idx] = LANE_DROPPED
                assignedGen[idx] = laneGeneration
                continue
            }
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

    fun laneOf(index: Int): Int {
        if (index < 0 || index >= assignedGen.size) return LANE_DROPPED
        return if (assignedGen[index] == laneGeneration) assignedLane[index] else LANE_DROPPED
    }

    fun widthOf(index: Int): Float {
        if (index < 0 || index >= widthGen.size) return 0f
        return if (widthGen[index] == widthGeneration) measuredWidth[index] else 0f
    }

    private fun measureItemWidth(idx: Int, text: String): Float {
        if (widthGen[idx] == widthGeneration) return measuredWidth[idx]
        val cached = textWidthCache[text]
        val w = cached ?: measurePaint.measureText(text).also {
            if (textWidthCache.size < MAX_WIDTH_CACHE) textWidthCache[text] = it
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
            if (canPlaceRollDanmaku(rollPrevTime[i], rollPrevWidth[i], now, width, viewWidth, minGap, rollSeconds)) {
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
        if (topFree.size < topCount) topFree = DoubleArray(topCount)
        if (botFree.size < botCount) botFree = DoubleArray(botCount)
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
    return now >= tNoCatchup
}
