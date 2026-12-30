package xyz.linplayer.tvlegacy.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.data.strList
import kotlin.math.abs
import kotlin.math.exp

/** 单条弹幕数据（字段名对齐 `player.danmakuLayout`）。 */
class DmItem(
    val t: Double,
    val mode: Int,
    val lane: Int,
    val w: Double,
    val color: Int,
    val text: String,
)

/** 弹幕排版结果。 */
class DmLayout(
    val resX: Double,
    val resY: Double,
    val laneHeight: Double,
    val rollSeconds: Double,
    val fixSeconds: Double,
    val fontSize: Double,
    val opacity: Double,
    val bold: Boolean,
    val items: List<DmItem>,
) {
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

fun dmRollX(width: Double, w: Double, age: Double, roll: Double): Double =
    width - age / roll * (width + w)

fun dmFirstAtOrAfter(items: List<DmItem>, from: Double): Int {
    var lo = 0
    var hi = items.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (items[mid].t < from) lo = mid + 1 else hi = mid
    }
    return lo
}

private const val DM_BASE_SEEK_THRESHOLD_SECS = 1.0
private const val DM_BACKWARD_SEEK_SECS = 0.15
private const val DM_PULL_RATE = 5.0
private const val DM_MAX_EXTRAPOLATE_SECS = 0.5
private const val DM_DEADZONE_SECS = 0.030
private const val DM_PLL_KP = 2.0
private const val DM_PLL_MIN_GAIN = 0.95
private const val DM_PLL_MAX_GAIN = 1.05

internal fun dmSeekThreshold(speed: Double): Double {
    val s = if (speed.isFinite() && speed > 0.0) speed else 1.0
    return maxOf(DM_BASE_SEEK_THRESHOLD_SECS, 0.65 * s)
}

internal fun dmMaxExtrapolateMedia(speed: Double): Double {
    val s = if (speed.isFinite() && speed > 0.0) speed else 1.0
    return minOf(DM_MAX_EXTRAPOLATE_SECS * s, dmSeekThreshold(s) - 0.15).coerceAtLeast(0.1)
}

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

/** 带采样锚点与 PLL 平滑收敛的弹幕时钟。 */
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
        if (polledPos < lastPolled - DM_BACKWARD_SEEK_SECS) {
            pendingSeek = false
            reset(polledPos)
            return value
        }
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
            extrapolatedMedia = (extrapolatedMedia + activeDt * safeSpeed).coerceAtMost(maxMedia)
        }

        val expected = lastPolled + extrapolatedMedia
        if (expected - value > seekThresh) {
            value = expected
            return value
        }
        val stalled = sincePoll > DM_MAX_EXTRAPOLATE_SECS || extrapolatedMedia >= maxMedia
        if (stalled) {
            if (expected > value) {
                val alpha = if (safeDt > 0.0) 1.0 - exp(-DM_PULL_RATE * safeDt) else 0.08
                value = minOf(expected, value + (expected - value) * alpha)
            }
            return value
        }
        val stepped = dmPllStep(value, expected, safeDt, safeSpeed)
        val ceiling = maxOf(value, lastPolled + maxMedia)
        value = maxOf(value, minOf(stepped, ceiling))
        return value
    }
}

/** 弹幕显示设置与 Go Core 同步（零 Compose 依赖）。 */
object DanmakuStyle {
    private val _area = MutableStateFlow(1.0)
    val area: StateFlow<Double> = _area.asStateFlow()

    private val _scale = MutableStateFlow(1.0)
    val scale: StateFlow<Double> = _scale.asStateFlow()

    private val _opacity = MutableStateFlow(1.0)
    val opacity: StateFlow<Double> = _opacity.asStateFlow()

    private val _speed = MutableStateFlow(1.0)
    val speed: StateFlow<Double> = _speed.asStateFlow()

    private val _topLines = MutableStateFlow(10)
    val topLines: StateFlow<Int> = _topLines.asStateFlow()

    private val _bottomLines = MutableStateFlow(10)
    val bottomLines: StateFlow<Int> = _bottomLines.asStateFlow()

    private val _merge = MutableStateFlow(false)
    val merge: StateFlow<Boolean> = _merge.asStateFlow()

    private val _bold = MutableStateFlow(false)
    val bold: StateFlow<Boolean> = _bold.asStateFlow()

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _layout = MutableStateFlow<DmLayout?>(null)
    val layout: StateFlow<DmLayout?> = _layout.asStateFlow()

    suspend fun reloadLayout(app: AppState) {
        _layout.value = parseDmLayout(runCatching { app.call("player.danmakuLayout") }.getOrNull().obj())
    }

    suspend fun load(app: AppState) {
        val r = runCatching { app.call("player.getDanmakuStyle") }.getOrNull().obj() ?: return
        r.dbl("area")?.let { _area.value = it }
        r.dbl("scale")?.let { _scale.value = it }
        r.dbl("opacity")?.let { _opacity.value = it }
        r.dbl("speed")?.let { _speed.value = it }
        r.long("top_lines")?.let { _topLines.value = it.toInt() }
        r.long("bottom_lines")?.let { _bottomLines.value = it.toInt() }
        _merge.value = r.bool("merge")
        _bold.value = r.bool("bold")
        _enabled.value = runCatching { app.call("prefs.getPrefs") }
            .getOrNull().obj().bool("danmaku_enabled")
        reloadLayout(app)
    }

    suspend fun set(app: AppState, key: String, value: Any) {
        val payload = when (value) {
            is Double -> JsonObject(mapOf(key to JsonPrimitive(value)))
            is Int -> JsonObject(mapOf(key to JsonPrimitive(value.toDouble())))
            is Boolean -> JsonObject(mapOf(key to JsonPrimitive(value)))
            else -> JsonObject(emptyMap())
        }
        val r = runCatching { app.call("player.setDanmakuStyle", payload) }
            .onFailure { app.report(it) }
            .getOrNull().obj() ?: return
        r.dbl("area")?.let { _area.value = it }
        r.dbl("scale")?.let { _scale.value = it }
        r.dbl("opacity")?.let { _opacity.value = it }
        r.dbl("speed")?.let { _speed.value = it }
        r.long("top_lines")?.let { _topLines.value = it.toInt() }
        r.long("bottom_lines")?.let { _bottomLines.value = it.toInt() }
        _merge.value = r.bool("merge")
        _bold.value = r.bool("bold")
        if (key != "opacity" && key != "heatmap") {
            reloadLayout(app)
        } else {
            val cur = _layout.value
            if (cur != null && cur.opacity != _opacity.value) {
                _layout.value = cur.withOpacity(_opacity.value)
            }
        }
    }

    suspend fun toggle(
        app: AppState,
        itemId: String,
        on: Boolean,
        fallbackTitle: String = "",
        danmakuInputOverride: JsonObject? = null,
    ) {
        _enabled.value = on
        runCatching {
            app.call("player.setDanmakuEnabled", JsonObject(mapOf("enabled" to JsonPrimitive(on))))
        }.onFailure { app.report(it); return }
        if (on) {
            loadForItem(app, itemId, loud = true, fallbackTitle = fallbackTitle, danmakuInputOverride = danmakuInputOverride)
        } else {
            runCatching { app.call("player.danmakuSet", JsonObject(mapOf("items" to JsonArray(emptyList())))) }
            _layout.value = null
        }
    }

    suspend fun startForItem(
        app: AppState,
        itemId: String,
        fallbackTitle: String = "",
        danmakuInputOverride: JsonObject? = null,
    ) {
        _layout.value = null
        runCatching { app.call("player.danmakuSet", JsonObject(mapOf("items" to JsonArray(emptyList())))) }
        load(app)
        if (_enabled.value) {
            loadForItem(app, itemId, loud = false, fallbackTitle = fallbackTitle, danmakuInputOverride = danmakuInputOverride)
        }
    }

    private suspend fun loadForItem(
        app: AppState,
        itemId: String,
        loud: Boolean,
        fallbackTitle: String,
        danmakuInputOverride: JsonObject?,
    ) {
        val inputObj: JsonObject = when {
            danmakuInputOverride != null && !danmakuInputOverride.str("title").isNullOrBlank() -> danmakuInputOverride
            else -> {
                val d = runCatching {
                    app.call("emby.itemDetail", JsonObject(mapOf("item_id" to JsonPrimitive(itemId))))
                }.getOrNull().obj()
                if (d != null) {
                    val title = d.str("series_name")?.takeIf { it.isNotBlank() }
                        ?: d.str("name")?.takeIf { it.isNotBlank() }
                        ?: fallbackTitle.trim()
                    if (title.isBlank()) return
                    val alts = buildList {
                        d.str("original_title")?.takeIf { it.isNotBlank() && it != title }?.let { add(it) }
                        val name = d.str("name")
                        if (!name.isNullOrBlank() && name != title) add(name)
                    }.distinct()
                    JsonObject(
                        buildMap<String, JsonElement> {
                            put("title", JsonPrimitive(title))
                            if (alts.isNotEmpty()) put("alt_titles", JsonArray(alts.map { JsonPrimitive(it) }))
                            d.str("file_name")?.takeIf { it.isNotBlank() }?.let { put("file_name", JsonPrimitive(it)) }
                            d.long("episode_no")?.let { put("episode_no", JsonPrimitive(it)) }
                            d.long("season_no")?.let { put("season_no", JsonPrimitive(it)) }
                            put("genres", JsonArray(d.strList("genres").map { JsonPrimitive(it) }))
                            d.long("bgm_id")?.let { put("bgm_id", JsonPrimitive(it)) }
                        }
                    )
                } else {
                    val fb = fallbackTitle.trim()
                    if (fb.isBlank()) return
                    JsonObject(mapOf("title" to JsonPrimitive(fb), "file_name" to JsonPrimitive(fb)))
                }
            }
        }
        val res = runCatching { app.call("danmaku.autoLoad", JsonObject(mapOf("input" to inputObj))) }
        res.onFailure { e ->
            if (loud) app.toast((e as? CoreException)?.advice ?: e.message ?: "弹幕加载失败")
            return
        }
        val items = res.getOrNull()
        if (items == null || items is JsonNull) {
            if (loud) app.toast("这一集未匹配到弹幕")
            return
        }
        runCatching { app.call("player.danmakuSet", JsonObject(mapOf("items" to items))) }
            .onFailure { app.report(it); return }
        reloadLayout(app)
        if (loud) app.toast("已加载 ${(items as? JsonArray)?.size ?: 0} 条弹幕", ToastKind.Ok)
    }

    fun nextArea(cur: Double): Double = when {
        cur <= 0.3 -> 0.5
        cur <= 0.6 -> 1.0
        else -> 0.25
    }

    fun areaLabel(cur: Double): String = when {
        cur <= 0.3 -> "1/4 屏"
        cur <= 0.6 -> "半屏"
        else -> "全屏"
    }
}
