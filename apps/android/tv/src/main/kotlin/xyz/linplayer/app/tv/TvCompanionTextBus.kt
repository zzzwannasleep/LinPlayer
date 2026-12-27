package xyz.linplayer.app.tv

import kotlinx.coroutines.flow.MutableSharedFlow
import java.util.concurrent.atomic.AtomicInteger

/**
 * 手机伴侣页「输文字」(`/c/<tok>/api/text` -> `companion.text` 事件) 的 TV 端文本分发总线。
 *
 * - 当 TV 上某个 [TvTextField] 当前持有焦点时，直接接收并写入该输入框（`submit == true` 时同时提交）；
 * - 若当前没有任何 [TvTextField] 持焦（例如搜索页焦点落在结果或历史行上），页面自身可作为兜底监听。
 */
object TvCompanionTextBus {
    data class IncomingText(val text: String, val submit: Boolean)

    val events = MutableSharedFlow<IncomingText>(extraBufferCapacity = 16)

    private val focusedFields = AtomicInteger(0)

    val hasFocusedField: Boolean get() = focusedFields.get() > 0

    fun onFieldFocusChanged(focused: Boolean) {
        if (focused) {
            focusedFields.incrementAndGet()
        } else {
            focusedFields.updateAndGet { (it - 1).coerceAtLeast(0) }
        }
    }

    fun emit(text: String, submit: Boolean) {
        events.tryEmit(IncomingText(text = text, submit = submit))
    }
}
