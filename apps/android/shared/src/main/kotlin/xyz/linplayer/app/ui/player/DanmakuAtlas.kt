package xyz.linplayer.app.ui.player

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * 纹理图集中的单条弹幕槽位元数据。
 *
 * @property rect 在图集 [Bitmap] 中的源像素矩形。
 * @property width 槽位绘制宽度（含描边与抗锯齿内边距）。
 * @property height 槽位绘制高度（含描边与抗锯齿内边距）。
 * @property lastUsedFrame 最近一次命中的逻辑帧号（用于 LRU 统计）。
 * @property lastUsedNanos 最近一次命中的单调纳秒时间戳（用于 2 秒过期回收）。
 * @property padX 左侧内边距（绘制时 `x - padX` 让字形左缘与逻辑坐标精准对齐）。
 * @property padY 顶部内边距（绘制时 `topPx - padY` 让字形顶缘与轨道精准对齐）。
 */
class AtlasSlot(
    val rect: Rect,
    val width: Float,
    val height: Float,
    var lastUsedFrame: Long,
    var lastUsedNanos: Long = 0L,
    val padX: Float = 0f,
    val padY: Float = 0f,
    internal val shelfIndex: Int = -1,
)

/**
 * Shelf-Packed 弹幕纹理图集（单张固定尺寸 ARGB_8888 Bitmap）。
 *
 * 设计目标：
 * 1. **硬内存上限**：默认 2048×1024 = 8MB（低内存/TV 可传 1024×1024 = 4MB），
 *    整场播放仅持有单张固定大位图，杜绝碎片化 Bitmap 分配与 GC 抖动。
 * 2. **B 站级锐利全向黑色真描边**：每条弹幕仅在首次进场时在离屏 Canvas 上光栅化一次
 *    （`Paint.Style.STROKE` + `Paint.Join.ROUND` + 85% 纯黑描边，再叠加 `Paint.Style.FILL` 正文），
 *    后续 300–960 帧内仅需单遍 `drawBitmap` 纹理采样，彻底避开每帧轮廓路径重算。
 * 3. **零帧内分配查询**：热路径使用可复用探针键查表，缓存命中时每帧 0 对象分配。
 * 4. **永不 OOM / 零帧内花屏**：按时间顺序进入的弹幕在同一行上同步过期，
 *    在每帧开始前（`beginFrame`，尚未录制本帧 DisplayList）自动清理超过 2 秒未使用的整行槽位；
 *    极端碎片化时延迟到下一帧 `beginFrame` 执行整图重整，绝不覆写本帧已录制的像素区域。
 */
class DanmakuAtlas(
    width: Int = DEFAULT_WIDTH,
    height: Int = DEFAULT_HEIGHT,
) {
    companion object {
        const val DEFAULT_WIDTH = 2048
        const val DEFAULT_HEIGHT = 1024
        const val LOW_MEM_WIDTH = 1024
        const val LOW_MEM_HEIGHT = 1024

        /** 槽位与行之间的透明隔离间隙（px），防止硬件双线性采样时邻槽串色。 */
        private const val SLOT_GAP = 2

        /** 行高复用容差（px），兼顾高空间利用率与减少碎片。 */
        private const val SHELF_HEIGHT_TOLERANCE = 16

        /** 超过 2 秒未使用的槽位视为过期可回收。 */
        private const val EXPIRE_NANOS = 2_000_000_000L

        /** 定期扫描过期行的最小间隔（500ms）。 */
        private const val SWEEP_INTERVAL_NANOS = 500_000_000L

        /** 85% 不透明纯黑描边色（0.85 * 255 ≈ 217 = 0xD9）。 */
        private const val STROKE_COLOR = 0xD9000000.toInt()

        /** 生成规范缓存键字符串（用于调试或外部校验）。 */
        fun cacheKey(text: String, color: Int, fontPxInt: Int, bold: Boolean): String =
            "$text|${color and 0xFFFFFF}|$fontPxInt|$bold"
    }

    /**
     * 可变探针 / 不可变入表共用的复合键。
     * 仅 [lookupKey] 会被原地改写且永不插入 [slots]，保证热路径缓存命中零分配。
     */
    private class AtlasKey(
        var text: String,
        var color: Int,
        var fontPxInt: Int,
        var bold: Boolean,
    ) {
        private var cachedHash: Int = computeHash()

        private fun computeHash(): Int {
            var h = text.hashCode()
            h = 31 * h + color
            h = 31 * h + fontPxInt
            h = 31 * h + if (bold) 1231 else 1237
            return h
        }

        fun set(text: String, color: Int, fontPxInt: Int, bold: Boolean) {
            this.text = text
            this.color = color
            this.fontPxInt = fontPxInt
            this.bold = bold
            this.cachedHash = computeHash()
        }

        fun copy(): AtlasKey = AtlasKey(text, color, fontPxInt, bold)

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AtlasKey) return false
            return color == other.color &&
                fontPxInt == other.fontPxInt &&
                bold == other.bold &&
                text == other.text
        }

        override fun hashCode(): Int = cachedHash
    }

    private class Shelf(
        val y: Int,
        val height: Int,
        var cursorX: Int = 0,
        var maxLastUsedNanos: Long = 0L,
        val keys: ArrayList<AtlasKey> = ArrayList(8),
    )

    val atlasWidth: Int
    val atlasHeight: Int

    private var atlasBitmap: Bitmap?
    private var atlasCanvas: Canvas?

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = STROKE_COLOR
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val clearPaint = Paint().apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
    private val fontMetrics = Paint.FontMetrics()
    private val lookupKey = AtlasKey("", 0, 0, false)

    private val slots = HashMap<AtlasKey, AtlasSlot>(256)
    private val shelves = ArrayList<Shelf>(32)
    private var nextShelfY: Int = 0

    private var currentFrame: Long = 0L
    private var currentNanos: Long = 0L
    private var lastSweepNanos: Long = 0L
    private var lastFontPxInt: Int = 0
    private var lastBold: Boolean = false
    private var needsCompaction: Boolean = false
    private var released: Boolean = false

    init {
        val reqW = width.coerceAtLeast(256)
        val reqH = height.coerceAtLeast(256)
        val bmp = allocateBitmapSafe(reqW, reqH)
        atlasBitmap = bmp
        if (bmp != null) {
            atlasWidth = bmp.width
            atlasHeight = bmp.height
            atlasCanvas = Canvas(bmp)
        } else {
            atlasWidth = 0
            atlasHeight = 0
            atlasCanvas = null
        }
    }

    private fun allocateBitmapSafe(w: Int, h: Int): Bitmap? {
        return try {
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            if (w > LOW_MEM_WIDTH || h > LOW_MEM_HEIGHT) {
                try {
                    Bitmap.createBitmap(LOW_MEM_WIDTH, LOW_MEM_HEIGHT, Bitmap.Config.ARGB_8888)
                } catch (_: OutOfMemoryError) {
                    null
                }
            } else {
                null
            }
        }
    }

    /** 当前可用的底层图集位图；已释放或内存不足时返回 null（调用方优雅回退直绘）。 */
    val bitmap: Bitmap?
        get() {
            val bmp = atlasBitmap
            return if (released || bmp == null || bmp.isRecycled) null else bmp
        }

    /**
     * 每帧绘制开始前调用（此时尚未向 RenderThread DisplayList 录制本帧任何 drawBitmap）。
     * 负责推进帧号、响应字号/粗体变更、定期清理超过 2 秒未使用的过期行或在满载时重整图集。
     */
    fun beginFrame(frameNanos: Long, fontPx: Float, bold: Boolean) {
        if (released || bitmap == null) return
        currentFrame++
        currentNanos = frameNanos
        val fontPxInt = fontPx.roundToInt().coerceAtLeast(1)

        if (lastFontPxInt != 0 && (lastFontPxInt != fontPxInt || lastBold != bold)) {
            resetAtlas()
        }
        lastFontPxInt = fontPxInt
        lastBold = bold

        if (needsCompaction) {
            val recycled = recycleExpiredShelves(frameNanos)
            if (recycled < 2) {
                // 所有行均含活跃复用弹幕或行高不匹配：在帧首安全重整整张图集
                resetAtlas()
            }
            needsCompaction = false
            lastSweepNanos = frameNanos
        } else if (lastSweepNanos == 0L || frameNanos - lastSweepNanos >= SWEEP_INTERVAL_NANOS) {
            lastSweepNanos = frameNanos
            recycleExpiredShelves(frameNanos)
        }
    }

    /**
     * 查询或光栅化指定弹幕到图集中。
     *
     * @return 命中或新分配的 [AtlasSlot]；若文本为空、单条超宽超过图集宽度、
     *         或本帧图集暂时满载则返回 null，调用方应优雅回退到直接 `drawText`。
     */
    fun getOrRasterize(text: String, color: Int, fontPx: Float, bold: Boolean): AtlasSlot? {
        if (released || text.isEmpty()) return null
        val canvas = atlasCanvas ?: return null
        val bmp = bitmap ?: return null
        if (bmp.isRecycled) return null

        val rgb = color and 0xFFFFFF
        val fontPxInt = fontPx.roundToInt().coerceAtLeast(1)

        // 1. 零分配热路径查表
        lookupKey.set(text, rgb, fontPxInt, bold)
        val hit = slots[lookupKey]
        if (hit != null) {
            hit.lastUsedFrame = currentFrame
            hit.lastUsedNanos = currentNanos
            val sIdx = hit.shelfIndex
            if (sIdx in 0 until shelves.size) {
                val shelf = shelves[sIdx]
                if (currentNanos > shelf.maxLastUsedNanos) {
                    shelf.maxLastUsedNanos = currentNanos
                }
            }
            return hit
        }

        // 2. 缓存未命中：准备画笔并计算精确槽位尺寸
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

        val slotW = ceil(textW + pad * 2f).toInt()
        val slotH = ceil(ascentPx + descentPx + pad * 2f).toInt()
        if (slotW <= 0 || slotH <= 0 || slotW > atlasWidth || slotH > atlasHeight) {
            // 单条超宽超过图集宽度：交由调用方回退直绘
            return null
        }

        // 3. Shelf-Packing 行式分配
        val shelfIndex = pickOrCreateShelf(slotW, slotH)
        if (shelfIndex < 0) {
            // 帧中空间满：标记下一帧 beginFrame 时清理重整，避免覆写本帧已录制 DisplayList 的像素
            needsCompaction = true
            return null
        }

        val shelf = shelves[shelfIndex]
        val rect = Rect(shelf.cursorX, shelf.y, shelf.cursorX + slotW, shelf.y + slotH)
        shelf.cursorX += slotW + SLOT_GAP

        // 4. 离屏光栅化：先画全向 85% 纯黑真描边，再画 100% 不透明正文
        canvas.save()
        canvas.clipRect(rect)
        val drawX = rect.left + pad
        val baselineY = rect.top + pad + ascentPx
        canvas.drawText(text, drawX, baselineY, strokePaint)
        fillPaint.color = (0xFF shl 24) or rgb
        canvas.drawText(text, drawX, baselineY, fillPaint)
        canvas.restore()

        val key = lookupKey.copy()
        val slot = AtlasSlot(
            rect = rect,
            width = slotW.toFloat(),
            height = slotH.toFloat(),
            lastUsedFrame = currentFrame,
            lastUsedNanos = currentNanos,
            padX = pad,
            padY = pad,
            shelfIndex = shelfIndex,
        )
        slots[key] = slot
        shelf.keys.add(key)
        if (currentNanos > shelf.maxLastUsedNanos) {
            shelf.maxLastUsedNanos = currentNanos
        }
        return slot
    }

    private fun pickOrCreateShelf(slotW: Int, slotH: Int): Int {
        // 优先匹配行高最贴近且剩余宽度足够的现有行
        for (i in 0 until shelves.size) {
            val s = shelves[i]
            if (s.height >= slotH &&
                s.height <= slotH + SHELF_HEIGHT_TOLERANCE &&
                s.cursorX + slotW <= atlasWidth
            ) {
                return i
            }
        }
        // 其次开辟新行
        if (nextShelfY + slotH <= atlasHeight) {
            val idx = shelves.size
            shelves.add(Shelf(y = nextShelfY, height = slotH))
            nextShelfY += slotH + SLOT_GAP
            return idx
        }
        // 最后放宽行高容差复用任意能放下的现有行
        for (i in 0 until shelves.size) {
            val s = shelves[i]
            if (s.height >= slotH && s.cursorX + slotW <= atlasWidth) {
                return i
            }
        }
        return -1
    }

    /** 回收整行均超过 2 秒未使用的过期行，仅擦除死像素、零活跃项重绘。 */
    private fun recycleExpiredShelves(nowNanos: Long): Int {
        val canvas = atlasCanvas ?: return 0
        var recycled = 0
        for (i in 0 until shelves.size) {
            val s = shelves[i]
            if (s.keys.isNotEmpty() && nowNanos - s.maxLastUsedNanos > EXPIRE_NANOS) {
                for (k in 0 until s.keys.size) {
                    slots.remove(s.keys[k])
                }
                s.keys.clear()
                s.cursorX = 0
                s.maxLastUsedNanos = 0L
                canvas.drawRect(
                    0f,
                    s.y.toFloat(),
                    atlasWidth.toFloat(),
                    (s.y + s.height).toFloat(),
                    clearPaint,
                )
                recycled++
            }
        }
        return recycled
    }

    private fun resetAtlas() {
        slots.clear()
        shelves.clear()
        nextShelfY = 0
        val bmp = atlasBitmap
        if (bmp != null && !bmp.isRecycled) {
            bmp.eraseColor(Color.TRANSPARENT)
        }
    }

    /** 安全释放底层 Bitmap 与缓存引用。 */
    fun release() {
        if (released) return
        released = true
        slots.clear()
        shelves.clear()
        nextShelfY = 0
        atlasCanvas = null
        val bmp = atlasBitmap
        atlasBitmap = null
        if (bmp != null && !bmp.isRecycled) {
            bmp.recycle()
        }
    }
}
