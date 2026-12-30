package xyz.linplayer.tvlegacy.player

import android.graphics.Bitmap
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import xyz.linplayer.app.core.Logs
import xyz.linplayer.app.core.Native

/**
 * ExoPlayer 内核的特效字幕（ASS/SSA）JNI 桥接（纯原生 View 版本，零 Compose 依赖）。
 */
@OptIn(UnstableApi::class)
object Libass {

    private const val TAG = "lp-libass-kt"

    private val lock = Any()
    private val heads = LinkedHashMap<String, ByteArray?>()
    private var activeId: String? = null
    private var opened = false

    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active.asStateFlow()

    private var wanted: String? = null
    private var wantedFonts = ""
    private var pendingForce = false
    private var fed = 0
    private var drawn = 0
    private val fonts = HashSet<String>()
    private var canvasW = 0
    private var canvasH = 0
    private var storeW = 0
    private var storeH = 0

    val available: Boolean by lazy {
        val v = runCatching { Native.assVersion() }.getOrDefault(0)
        Logs.d(TAG, "libass 版本 0x%X".format(v))
        v > 0
    }

    fun isAss(f: Format?): Boolean = isAssMime(f?.sampleMimeType, f?.codecs)

    fun header(id: String, header: ByteArray?) = synchronized(lock) {
        heads[id] = header ?: heads[id]
        if (!opened && id == wanted) openLocked(id, wantedFonts)
        Unit
    }

    fun chunk(body: ByteArray, startMs: Long, durMs: Long): Unit = synchronized(lock) {
        if (!opened) return
        Native.assChunk(body, startMs, durMs)
        if (fed++ == 0) Logs.d(TAG, "第一条事件进 libass @${startMs}ms ${body.size} 字节")
    }

    fun activateTrack(id: String, fontsDir: String): Boolean = synchronized(lock) {
        if (!available) return false
        wanted = id
        wantedFonts = fontsDir
        if (activeId == id && opened) return true
        return openLocked(id, fontsDir)
    }

    private fun openLocked(id: String, fontsDir: String): Boolean {
        if (!heads.containsKey(id)) return false
        val h = heads[id]
        val rc = Native.assOpen(h, fontsDir)
        val styles = h?.let { String(it, Charsets.UTF_8).split("Style:").size - 1 } ?: 0
        Logs.d(TAG, "开轨 $id rc=$rc 头 ${h?.size ?: 0} 字节 样式 $styles 条")
        if (rc != 0) {
            opened = false
            activeId = null
            wanted = null
            _active.value = false
            return false
        }
        fed = 0
        drawn = 0
        activeId = id
        opened = true
        _active.value = true
        applySizeLocked()
        return true
    }

    fun activateFile(key: String, bytes: ByteArray, fontsDir: String): Boolean = synchronized(lock) {
        if (!available) return false
        if (wanted != null) return false
        if (activeId == key && opened) return true
        if (Native.assOpenFile(bytes, fontsDir) != 0) {
            opened = false
            activeId = null
            _active.value = false
            return false
        }
        activeId = key
        opened = true
        _active.value = true
        fed = 0
        drawn = 0
        applySizeLocked()
        return true
    }

    fun deactivate() = synchronized(lock) {
        if (opened) Native.assClose()
        opened = false
        activeId = null
        wanted = null
        _active.value = false
    }

    fun reset() = synchronized(lock) {
        if (opened) Native.assClose()
        opened = false
        activeId = null
        wanted = null
        _active.value = false
        heads.clear()
        fonts.clear()
    }

    fun addFonts(list: List<MkvFonts.Font>): Int = synchronized(lock) {
        if (!available) return 0
        var n = 0
        for (f in list) {
            if (!fonts.add(f.name)) continue
            if (runCatching { Native.assAddFont(f.name, f.data) }.getOrDefault(-1) == 0) n++
        }
        if (n > 0) pendingForce = true
        return n
    }

    val isActive: Boolean get() = synchronized(lock) { opened }

    fun setSize(frameW: Int, frameH: Int, videoW: Int, videoH: Int) = synchronized(lock) {
        canvasW = frameW
        canvasH = frameH
        storeW = videoW
        storeH = videoH
        applySizeLocked()
    }

    private fun applySizeLocked() {
        if (!opened || canvasW <= 0 || canvasH <= 0) return
        Native.assSetSize(canvasW, canvasH, storeW, storeH)
        pendingForce = true
    }

    fun changed(posMs: Long): Boolean = synchronized(lock) {
        opened && (pendingForce || Native.assChanged(posMs))
    }

    fun render(bmp: Bitmap, posMs: Long, force: Boolean): Int = synchronized(lock) {
        if (!opened) return -1
        val f = force || pendingForce
        pendingForce = false
        val rc = Native.assRender(bmp, posMs, f)
        if (rc > 0 && drawn++ == 0) Logs.d(TAG, "libass 画出第一帧 @${posMs}ms")
        return rc
    }
}

@OptIn(UnstableApi::class)
class LibassParserFactory(private val fontsDir: String) : SubtitleParser.Factory {
    private val fallback = DefaultSubtitleParserFactory()

    override fun supportsFormat(format: Format) = fallback.supportsFormat(format)

    override fun getCueReplacementBehavior(format: Format) =
        fallback.getCueReplacementBehavior(format)

    override fun create(format: Format): SubtitleParser =
        if (Libass.available && Libass.isAss(format)) {
            LibassParser(format.id ?: "ass", format)
        } else {
            SafeParser(fallback.create(format), format.sampleMimeType ?: "?")
        }
}

@OptIn(UnstableApi::class)
class SafeParser(
    private val inner: SubtitleParser,
    private val mime: String,
    private val log: (String) -> Unit = { Logs.d("lp-subparse", it) },
) : SubtitleParser {

    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        try {
            inner.parse(data, offset, length, outputOptions, output)
        } catch (e: Exception) {
            log("字幕这一句解不出来,跳过($mime):$e")
        }
    }

    override fun reset() = inner.reset()

    override fun getCueReplacementBehavior() = inner.cueReplacementBehavior
}

@OptIn(UnstableApi::class)
private class LibassParser(private val id: String, format: Format) : SubtitleParser {

    init {
        Libass.header(id, assHeaderOf(format.initializationData))
    }

    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>,
    ) {
        val ev = splitMedia3Dialogue(String(data, offset, length, Charsets.UTF_8)) ?: return
        output.accept(
            CuesWithTiming(
                listOf(Cue.Builder().setText(assCarrier(ev.durMs, ev.body)).build()),
                0L,
                ev.durMs * 1000,
            )
        )
    }

    override fun getCueReplacementBehavior() = Format.CUE_REPLACEMENT_BEHAVIOR_MERGE

    override fun reset() = Unit
}

fun assHeaderOf(data: List<ByteArray>): ByteArray? =
    data.lastOrNull { String(it, Charsets.UTF_8).contains("[Script Info]", true) }
        ?: data.lastOrNull()

data class AssEvent(val durMs: Long, val body: String)

private const val MARK = " lp-ass "

fun assCarrier(durMs: Long, body: String): String = "$MARK$durMs$MARK$body"

fun assPayload(text: CharSequence?): Pair<Long, String>? {
    val s = text?.toString() ?: return null
    if (!s.startsWith(MARK)) return null
    val end = s.indexOf(MARK, MARK.length)
    if (end < 0) return null
    val dur = s.substring(MARK.length, end).toLongOrNull() ?: return null
    return dur to s.substring(end + MARK.length)
}

fun splitMedia3Dialogue(line: String): AssEvent? {
    val body = line.removePrefix("Dialogue: ")
    if (body.length == line.length) return null
    val c1 = body.indexOf(',')
    if (c1 < 0) return null
    val c2 = body.indexOf(',', c1 + 1)
    if (c2 < 0) return null
    val dur = assTimeMs(body.substring(c1 + 1, c2))
    if (dur < 0) return null
    return AssEvent(dur, body.substring(c2 + 1))
}

fun assTimeMs(s: String): Long {
    val p = s.trim().split(':')
    if (p.size != 4) return -1
    return try {
        p[0].toLong() * 3_600_000 + p[1].toLong() * 60_000 +
            p[2].toLong() * 1_000 + p[3].toLong() * 10
    } catch (_: NumberFormatException) {
        -1
    }
}

fun isAssMime(sampleMime: String?, codecs: String?): Boolean =
    sampleMime == MimeTypes.TEXT_SSA || codecs == MimeTypes.TEXT_SSA
