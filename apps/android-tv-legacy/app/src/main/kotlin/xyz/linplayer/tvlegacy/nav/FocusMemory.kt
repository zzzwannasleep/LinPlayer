package xyz.linplayer.tvlegacy.nav

import android.view.View

/**
 * 单个路由条目的焦点记忆：记录离开页面前的 `(viewId, adapterPosition)` 以及可选的嵌套子列表位置。
 *
 * 从下级页面返回或关闭弹窗时，Fragment 可依据 [viewId] 与 [adapterPosition] 精确恢复 D-Pad 焦点，
 * 避免焦点丢失导致遥控器失灵。
 */
class FocusMemory {
    var viewId: Int = View.NO_ID
        private set

    var adapterPosition: Int = NO_POSITION
        private set

    /** 嵌套横向行（例如首页 VerticalGridView 内嵌 HorizontalGridView）的子项位置。 */
    var childPosition: Int = NO_POSITION
        private set

    /** 可选语义标签（如自定义卡片 key）。 */
    var tag: String? = null
        private set

    val hasSavedFocus: Boolean
        get() = viewId != View.NO_ID || adapterPosition != NO_POSITION || !tag.isNullOrEmpty()

    fun save(
        viewId: Int,
        adapterPosition: Int = NO_POSITION,
        childPosition: Int = NO_POSITION,
        tag: String? = null,
    ) {
        this.viewId = viewId
        this.adapterPosition = adapterPosition
        this.childPosition = childPosition
        this.tag = tag
    }

    /** 尝试将焦点恢复到 `root` 树下对应 [viewId] 的 View。 */
    fun restoreView(root: View?): Boolean {
        if (root == null || viewId == View.NO_ID) return false
        val target = root.findViewById<View>(viewId) ?: return false
        return target.requestFocus()
    }

    fun clear() {
        viewId = View.NO_ID
        adapterPosition = NO_POSITION
        childPosition = NO_POSITION
        tag = null
    }

    companion object {
        const val NO_POSITION: Int = -1
    }
}
