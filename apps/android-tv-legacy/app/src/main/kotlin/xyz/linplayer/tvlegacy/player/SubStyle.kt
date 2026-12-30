package xyz.linplayer.tvlegacy.player

import android.graphics.Color
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.Native
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj

/**
 * 字幕样式配置（纯 Kotlin / Int ARGB 颜色，零 Compose 依赖）。
 * 统一同步到 Go Core (`player.setSubStyle`) 与 libass (`Native.assSetStyle`)。
 */
object SubStyle {

    private val _scale = MutableStateFlow(1.0)
    val scale: StateFlow<Double> = _scale.asStateFlow()

    private val _position = MutableStateFlow(100)
    val position: StateFlow<Int> = _position.asStateFlow()

    private val _border = MutableStateFlow(3.0)
    val border: StateFlow<Double> = _border.asStateFlow()

    private val _bold = MutableStateFlow(false)
    val bold: StateFlow<Boolean> = _bold.asStateFlow()

    private val _scaleByWindow = MutableStateFlow(true)
    val scaleByWindow: StateFlow<Boolean> = _scaleByWindow.asStateFlow()

    private val _textColor = MutableStateFlow(Color.WHITE)
    val textColor: StateFlow<Int> = _textColor.asStateFlow()

    private val _edgeColor = MutableStateFlow(Color.BLACK)
    val edgeColor: StateFlow<Int> = _edgeColor.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    suspend fun load(app: AppState) {
        val r = runCatching { app.call("player.getSubStyle") }.getOrNull().obj() ?: return
        r.dbl("scale")?.takeIf { it > 0 }?.let { _scale.value = it }
        r.long("position")?.takeIf { it >= 0 }?.let { _position.value = it.toInt() }
        r.dbl("border_size")?.takeIf { it >= 0 }?.let { _border.value = it }
        _bold.value = r.bool("bold")
        if (r.containsKey("scale_by_window")) _scaleByWindow.value = r.bool("scale_by_window")
        _loaded.value = true
        pushToLibass()
    }

    suspend fun set(app: AppState, key: String, value: Any) {
        when (key) {
            "scale" -> _scale.value = value as Double
            "position" -> _position.value = value as Int
            "border_size" -> _border.value = value as Double
            "bold" -> _bold.value = value as Boolean
            "scale_by_window" -> _scaleByWindow.value = value as Boolean
        }
        val payload = when (value) {
            is Double -> JsonObject(mapOf(key to JsonPrimitive(value)))
            is Int -> JsonObject(mapOf(key to JsonPrimitive(value.toDouble())))
            is Boolean -> JsonObject(mapOf(key to JsonPrimitive(value)))
            else -> JsonObject(emptyMap())
        }
        runCatching { app.call("player.setSubStyle", payload) }.onFailure { app.report(it) }
        pushToLibass()
    }

    fun stepScale(cur: Double, up: Boolean): Double =
        Math.round((cur + if (up) 0.1 else -0.1).coerceIn(0.2, 4.0) * 100) / 100.0

    fun stepPos(cur: Int, up: Boolean): Int = (cur + if (up) 5 else -5).coerceIn(0, 150)

    fun stepBorder(cur: Double, up: Boolean): Double =
        Math.round((cur + if (up) 0.5 else -0.5).coerceIn(0.0, 10.0) * 10) / 10.0

    fun bottomPadFraction(position: Int): Float =
        ((100 - position).coerceIn(0, 100)) / 100f

    fun pushToLibass() {
        if (!Libass.available) return
        runCatching { Native.assSetStyle(_scale.value, _position.value) }
    }
}
