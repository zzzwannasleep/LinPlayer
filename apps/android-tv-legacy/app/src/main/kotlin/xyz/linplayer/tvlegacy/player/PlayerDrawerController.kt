package xyz.linplayer.tvlegacy.player

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.ui.common.FocusEffects

internal data class DrawerEntry(
    val title: String,
    val value: String = "",
    val selected: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * 播放器右侧设置抽屉控制器（对应 `view_player_panel.xml`）。
 * 支持一级菜单与子菜单（轨道 / 字幕样式 / 弹幕 / 倍速 / 画面比例 / 版本 / 线路）的层级返回。
 */
internal class PlayerDrawerController(
    private val panelRoot: View,
    private val onClosed: () -> Unit,
) {
    private val tvTitle: TextView = panelRoot.findViewById(R.id.tvPanelTitle)
    private val tvHint: TextView = panelRoot.findViewById(R.id.tvPanelHint)
    private val rvItems: RecyclerView = panelRoot.findViewById(R.id.rvPanelItems)
    private val adapter = EntryAdapter()

    private val stack = ArrayDeque<Pair<String, List<DrawerEntry>>>()

    val isVisible: Boolean get() = panelRoot.visibility == View.VISIBLE

    init {
        rvItems.layoutManager = LinearLayoutManager(panelRoot.context)
        rvItems.adapter = adapter
    }

    fun showRoot(title: String, entries: List<DrawerEntry>) {
        stack.clear()
        stack.addLast(title to entries)
        renderTop()
        if (!isVisible) {
            FocusEffects.fadeIn(panelRoot)
        }
        focusFirst()
    }

    fun pushSubmenu(title: String, entries: List<DrawerEntry>) {
        stack.addLast(title to entries)
        renderTop()
        focusFirst()
    }

    fun updateTop(title: String, entries: List<DrawerEntry>) {
        if (stack.isNotEmpty()) {
            stack.removeLast()
        }
        stack.addLast(title to entries)
        renderTop()
    }

    /** 返回上一级菜单；若已在根菜单则关闭抽屉。 */
    fun handleBack(): Boolean {
        if (!isVisible) return false
        if (stack.size > 1) {
            stack.removeLast()
            renderTop()
            focusFirst()
            return true
        }
        close()
        return true
    }

    fun close() {
        if (!isVisible) return
        stack.clear()
        FocusEffects.fadeOut(panelRoot)
        onClosed()
    }

    private fun renderTop() {
        val (title, entries) = stack.lastOrNull() ?: return
        tvTitle.text = title
        tvHint.text = if (stack.size > 1) "按返回上一级" else "按返回关闭"
        adapter.submit(entries)
    }

    private fun focusFirst() {
        rvItems.post {
            val child = rvItems.getChildAt(0)
            if (child != null) {
                child.requestFocus()
            } else {
                rvItems.requestFocus()
            }
        }
    }

    private class EntryAdapter : RecyclerView.Adapter<EntryAdapter.Holder>() {
        private var items: List<DrawerEntry> = emptyList()

        fun submit(list: List<DrawerEntry>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(20, 14, 20, 14)
                setBackgroundResource(R.drawable.bg_nav_item)
                isFocusable = true
                isClickable = true
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = 6 }
            }
            val title = TextView(parent.context).apply {
                setTextColor(Color.parseColor("#F2F5F8"))
                textSize = 14f
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val value = TextView(parent.context).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 13f
                maxLines = 1
                setPadding(12, 0, 0, 0)
            }
            row.addView(title)
            row.addView(value)
            return Holder(row, title, value)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val e = items[position]
            holder.title.text = if (e.selected) "● ${e.title}" else e.title
            holder.title.setTextColor(
                if (e.selected) Color.parseColor("#D9AE5F") else Color.parseColor("#F5F5F7")
            )
            holder.value.text = e.value
            holder.value.visibility = if (e.value.isBlank()) View.GONE else View.VISIBLE
            holder.itemView.setOnClickListener { e.onClick() }
        }

        override fun getItemCount(): Int = items.size

        class Holder(
            view: View,
            val title: TextView,
            val value: TextView,
        ) : RecyclerView.ViewHolder(view)
    }
}
