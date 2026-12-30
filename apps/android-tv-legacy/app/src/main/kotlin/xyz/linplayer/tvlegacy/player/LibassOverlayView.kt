package xyz.linplayer.tvlegacy.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import xyz.linplayer.app.core.Logs
import xyz.linplayer.app.core.Native
import xyz.linplayer.tvlegacy.data.UiPrefs
import kotlin.math.abs

/**
 * 原生 View 架构的 libass 特效字幕叠加层（叠放在 `SurfaceView` 上方）。
 *
 * - 复用单张按渲染分辨率分配的 `ARGB_8888` [Bitmap]（宽封顶 1920px，低内存设备封顶 1280px），
 *   彻底避免 Android 5–7 Dalvik/ART 每帧分配导致 GC 卡顿；
 * - 每拍先调用 [Native.assChanged] / [Libass.changed]，未变化时直接跳过渲染与 `invalidate()`，
 *   静止字幕行 0 CPU 开销。
 */
class LibassOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private companion object {
        const val TAG = "lp-libass-view"
        const val FRAME_INTERVAL_MS = 33L
    }

    private val handler = Handler(Looper.getMainLooper())
    private val dstRect = Rect()

    private var buffer: Bitmap? = null
    private var videoW = 0
    private var videoH = 0
    private var lastPosMs = -1L
    private var forceNext = true
    private var running = false
    private var positionProvider: (() -> Long)? = null

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            renderTick()
            if (running) {
                handler.postDelayed(this, FRAME_INTERVAL_MS)
            }
        }
    }

    init {
        setWillNotDraw(false)
        isFocusable = false
        isClickable = false
    }

    /** 绑定播放时间提供者（毫秒）并启动 30Hz 字幕帧驱动。 */
    fun start(provider: () -> Long) {
        positionProvider = provider
        if (!running) {
            running = true
            forceNext = true
            handler.removeCallbacks(tick)
            handler.post(tick)
        }
    }

    /** 停止帧驱动并清空画面（保留或释放位图）。 */
    fun stop(recycleBitmap: Boolean = false) {
        running = false
        handler.removeCallbacks(tick)
        positionProvider = null
        lastPosMs = -1L
        if (recycleBitmap) {
            releaseBitmap()
        } else {
            buffer?.eraseColor(0)
            invalidate()
        }
    }

    /** 通知片源存储尺寸变化（`0` 表示被裁切，按方像素计算）。 */
    fun setVideoStorageSize(w: Int, h: Int) {
        if (videoW == w && videoH == h) return
        videoW = w
        videoH = h
        syncLibassSize()
    }

    fun requestForceRedraw() {
        forceNext = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        dstRect.set(0, 0, w, h)
        if (w <= 0 || h <= 0) {
            releaseBitmap()
            return
        }
        ensureBitmap(w, h)
        syncLibassSize()
    }

    override fun onDetachedFromWindow() {
        stop(recycleBitmap = true)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val bmp = buffer ?: return
        if (bmp.isRecycled || !Libass.isActive) return
        if (dstRect.width() > 0 && dstRect.height() > 0) {
            canvas.drawBitmap(bmp, null, dstRect, null)
        }
    }

    private fun renderTick() {
        if (!Libass.available || !Libass.isActive) {
            if (buffer != null) {
                releaseBitmap()
                invalidate()
            }
            return
        }
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return

        val bmp = ensureBitmap(w, h) ?: return
        val posMs = positionProvider?.invoke() ?: return
        if (posMs < 0L) return

        if (lastPosMs >= 0L && abs(posMs - lastPosMs) > 1000L) {
            forceNext = true
        }
        lastPosMs = posMs

        val changed = forceNext || Libass.changed(posMs)
        if (!changed) return

        val force = forceNext
        forceNext = false
        val rc = Libass.render(bmp, posMs, force)
        if (rc > 0) {
            invalidate()
        }
    }

    private fun ensureBitmap(viewW: Int, viewH: Int): Bitmap? {
        if (!Libass.isActive) return buffer
        val maxW = if (UiPrefs.isLowRamDevice) 1280 else 1920
        val scale = if (viewW > maxW) maxW.toFloat() / viewW.toFloat() else 1f
        val bw = (viewW * scale).toInt().coerceAtLeast(1)
        val bh = (viewH * scale).toInt().coerceAtLeast(1)

        val cur = buffer
        if (cur != null && !cur.isRecycled && cur.width == bw && cur.height == bh) {
            return cur
        }
        releaseBitmap()
        val created = runCatching {
            Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        }.onFailure { err ->
            Logs.w(TAG, "分配 libass 位图失败 (${bw}x$bh): ${err.message}")
        }.getOrNull()
        buffer = created
        if (created != null) {
            Logs.d(TAG, "libass 单缓冲位图 ${bw}x$bh (view ${viewW}x$viewH)")
            Libass.setSize(bw, bh, videoW, videoH)
            forceNext = true
        }
        return created
    }

    private fun syncLibassSize() {
        val bmp = buffer
        if (bmp != null && !bmp.isRecycled && Libass.isActive) {
            Libass.setSize(bmp.width, bmp.height, videoW, videoH)
            forceNext = true
        }
    }

    private fun releaseBitmap() {
        val old = buffer
        buffer = null
        if (old != null && !old.isRecycled) {
            old.recycle()
        }
    }
}
