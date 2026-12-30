package xyz.linplayer.app.core

import android.view.Surface
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * UI 与业务层可见的核心层接口。真实现为 [CoreClient]；单元测试可注入假实现。
 */
interface CorePort {
    val events: SharedFlow<CoreEvent>
    val localBaseUrl: String
    val localToken: String

    suspend fun callJson(
        command: String,
        args: JsonObject? = null,
        onPartial: ((JsonElement) -> Unit)? = null,
    ): JsonElement

    fun setSurface(surface: Surface?, w: Int, h: Int): Int
}
