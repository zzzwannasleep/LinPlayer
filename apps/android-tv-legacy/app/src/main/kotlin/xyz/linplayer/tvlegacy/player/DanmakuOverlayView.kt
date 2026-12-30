package xyz.linplayer.tvlegacy.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.LruCache
import android.view.Choreographer
import android.view.View
import xyz.linplayer.tvlegacy.data.UiPrefs
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 低端 Android TV 专用的原生弹幕绘制层（`View` + `Choreographer` + 8MB `LruCache<String, Bitmap>`）。
 *
 * - 复用 [DanmakuRetainer] 精确分轨与双条件防追尾碰撞检测；
 * - 单条弹幕描边文字离屏光栅化后存入 `LruCache<String, Bitmap>`（上限 8MB，低内存设备 4MB），
 *   滚动全程零重复描边计算；
 * - 遵循 [UiPrefs.danmakuMaxCount]（同屏条数上限）与 [UiPrefs.danmakuFps]（老盒子默认 30fps 限帧）。
 */
class DanmakuOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private companion object {
        const val CACHE_MAX_BYTES = 8 * 1024 * 1024
        const val CACHE_LOW_RAM_BYTES = 4 * 1024 * 1024
        const val STROKE_COLOR = 0xD9000000.toInt()
        const val SUBTITLE_PROTECT_RATIO = 0.14f
    }

    private val retainer = DanmakuRetainer()
    private val dmClock = DmClock(0.0)
    private val blitPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = STROKE_COLOR
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fontMetrics = Paint.FontMetrics()

    private val bitmapCache: LruCache<String, Bitmap> = object : LruCache<String, Bitmap>(
        if (UiPrefs.isLowRamDevice) CACHE_LOW_RAM_BYTES else CACHE_MAX_BYTES
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    private var layout: DmLayout? = null
    private var positionProvider: (() -> Double)? = null
    private var paused: Boolean = false
    private var buffering: Boolean = false
    private var speed: Double = 1.0
    private var seekEpoch: Long = 0L

    private var running = false
    private var lastFrameNanos = 0L
    private var lastDrawNanos = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            Choreographer.getInstance().postFrameCallback(this)

            val curLayout = layout
            if (curLayout == null || curLayout.items.isEmpty() || !DanmakuStyle.enabled.value) {
                return
            }

            val targetFps = UiPrefs.danmakuFps.value.coerceIn(15, 60)
            val minIntervalNanos = 1_000_000_000L / targetFps
            if (lastDrawNanos > 0L && frameTimeNanos - lastDrawNanos < minIntervalNanos) {
                return
            }

            val dt = if (lastFrameNanos > 0L) {
                ((frameTimeNanos - lastFrameNanos) / 1_000_000_000.0).coerceIn(0.0, 0.25)
            } else {
                0.0
            }
            lastFrameNanos = frameTimeNanos
            lastDrawNanos = frameTimeNanos

            val polled = positionProvider?.invoke() ?: return
            if (paused) {
                dmClock.syncPaused(polled, seekEpoch)
            } else {
                dmClock.step(polled, dt, speed, buffering, seekEpoch)
            }
            invalidate()
        }
    }

    init {
        setWillNotDraw(false)
        isFocusable = false
        isClickable = false
    }

    fun setPositionProvider(provider: (() -> Double)?) {
        positionProvider = provider
    }

    fun setLayout(dmLayout: DmLayout?) {
        layout = dmLayout
        if (dmLayout == null || dmLayout.items.isEmpty()) {
            invalidate()
        }
    }

    fun updatePlaybackState(
        paused: Boolean,
        buffering: Boolean,
        speed: Double,
        seekEpoch: Long,
    ) {
        val wasPaused = this.paused
        this.paused = paused
        this.buffering = buffering
        this.speed = speed
        this.seekEpoch = seekEpoch
        val polled = positionProvider?.invoke() ?: return
        if (wasPaused && !paused) {
            dmClock.resume(polled, seekEpoch)
        } else if (paused) {
            dmClock.syncPaused(polled, seekEpoch)
            invalidate()
        }
    }

    fun resetClock(pos: Double = 0.0) {
        dmClock.reset(pos)
        lastFrameNanos = 0L
        lastDrawNanos = 0L
    }

    fun start() {
        if (running) return
        running = true
        lastFrameNanos = 0L
        lastDrawNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stop() {
        if (!running) return
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    fun clearCache() {
        bitmapCache.evictAll()
    }

    override fun onDetachedFromWindow() {
        stop()
        clearCache()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val l = layout ?: return
        if (!DanmakuStyle.enabled.value || l.items.isEmpty()) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val maxOnScreen = UiPrefs.danmakuMaxCount.value.coerceIn(10, 120)
        val alpha = (l.opacity.coerceIn(0.0, 1.0) * 255.0).roundToInt().coerceIn(0, 255)
        if (alpha <= 0) return

        val now = dmClock.value
        val sy = h / l.resY.toFloat()
        val fontPx = (l.fontSize * sy).toFloat().roundToInt().coerceAtLeast(1).toFloat()
        val laneH = (l.laneHeight * sy).toFloat().coerceAtLeast(1f)
        val topMargin = 4f * sy
        val bottomSafe = h * SUBTITLE_PROTECT_RATIO

        retainer.prepareFrame(
            layout = l,
            now = now,
            viewW = w,
            viewH = h,
            area = DanmakuStyle.area.value,
            topLines = DanmakuStyle.topLines.value,
            bottomLines = DanmakuStyle.bottomLines.value,
            subtitleProtectBottomRatio = SUBTITLE_PROTECT_RATIO,
            maxOnScreen = maxOnScreen,
        )

        blitPaint.alpha = alpha
        val life = maxOf(l.rollSeconds, l.fixSeconds)
        val items = l.items
        var i = dmFirstAtOrAfter(items, now - life)
        var drawn = 0
        val fontPxInt = fontPx.roundToInt()

        while (i < items.size && drawn < maxOnScreen) {
            val idx = i++
            val d = items[idx]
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
                    x = dmRollX(w.toDouble(), wPx.toDouble(), age, l.rollSeconds).toFloat()
                    topPx = topMargin + lane * laneH
                }
                5 -> {
                    x = (w - wPx) * 0.5f
                    topPx = topMargin + lane * laneH
                }
                else -> {
                    x = (w - wPx) * 0.5f
                    topPx = h - bottomSafe - topMargin - (lane + 1) * laneH
                }
            }
            if (x > w || x + wPx < 0f || topPx + laneH < 0f || topPx > h) continue

            val bmp = getOrRenderBitmap(d.text, d.color, fontPxInt, l.bold)
            if (bmp != null) {
                canvas.drawBitmap(bmp, x - 4f, topPx - 2f, blitPaint)
            }
            drawn++
        }
    }

    private fun getOrRenderBitmap(text: String, color: Int, fontPxInt: Int, bold: Boolean): Bitmap? {
        if (text.isEmpty()) return null
        val rgb = color and 0xFFFFFF
        val key = "$text|$rgb|$fontPxInt|$bold"
        bitmapCache.get(key)?.let { cached ->
            if (!cached.isRecycled) return cached
        }

        val px = fontPxInt.toFloat()
        val tf = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        if (fillPaint.typeface !== tf) fillPaint.typeface = tf
        if (strokePaint.typeface !== tf) strokePaint.typeface = tf
        fillPaint.textSize = px
        strokePaint.textSize = px
        val strokeW = maxOf(2f, px * 0.08f)
        strokePaint.strokeWidth = strokeW
        val pad = ceil(strokeW * 0.5f) + 2f

        val textW = fillPaint.measureText(text)
        fillPaint.getFontMetrics(fontMetrics)
        val ascentPx = (-fontMetrics.ascent).coerceAtLeast(px * 0.8f)
        val descentPx = fontMetrics.descent.coerceAtLeast(px * 0.2f)

        val bw = ceil(textW + pad * 2f).toInt().coerceIn(1, 2048)
        val bh = ceil(ascentPx + descentPx + pad * 2f).toInt().coerceIn(1, 256)

        val bmp = runCatching {
            Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        }.getOrNull() ?: return null

        val c = Canvas(bmp)
        val baseline = pad + ascentPx
        c.drawText(text, pad, baseline, strokePaint)
        fillPaint.color = (0xFF shl 24) or rgb
        c.drawText(text, pad, baseline, fillPaint)

        bitmapCache.put(key, bmp)
        return bmp
    }
}
