package xyz.linplayer.tvlegacy.ui.settings

import android.content.Context
import android.graphics.Bitmap
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.annotation.ColorRes
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.ui.common.FocusEffects

sealed class SettingRow {
    abstract val id: String

    data class Header(
        override val id: String,
        val title: String,
    ) : SettingRow()

    data class Toggle(
        override val id: String,
        val title: String,
        val subtitle: String? = null,
        val checked: Boolean,
        val enabled: Boolean = true,
        val onToggle: (Boolean) -> Unit,
    ) : SettingRow()

    data class Choice(
        override val id: String,
        val title: String,
        val subtitle: String? = null,
        val value: String,
        val enabled: Boolean = true,
        val onClick: () -> Unit,
    ) : SettingRow()

    data class Action(
        override val id: String,
        val title: String,
        val subtitle: String? = null,
        val value: String? = null,
        val danger: Boolean = false,
        val enabled: Boolean = true,
        val onClick: () -> Unit,
    ) : SettingRow()

    data class Value(
        override val id: String,
        val title: String,
        val subtitle: String? = null,
        val value: String = "",
    ) : SettingRow()
}

class SettingsRowsAdapter(
    private val onLeftEdge: () -> Unit,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private val items = ArrayList<SettingRow>()

    fun submitList(rows: List<SettingRow>) {
        items.clear()
        items.addAll(rows)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is SettingRow.Header -> TYPE_HEADER
        else -> TYPE_ROW
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        if (viewType == TYPE_HEADER) {
            val tv = TextView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                setPadding(dp(parent.context, 12), dp(parent.context, 14), dp(parent.context, 12), dp(parent.context, 6))
                textSize = 12f
                setTextColor(resolveAttrColor(parent.context, R.attr.lpTextMuted, R.color.tv_text_muted))
                isFocusable = false
            }
            return HeaderVH(tv)
        }
        val view = inflater.inflate(R.layout.item_setting_row, parent, false)
        return RowVH(view, onLeftEdge)
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = items[position]) {
            is SettingRow.Header -> (holder as HeaderVH).tv.text = row.title
            else -> (holder as RowVH).bind(row)
        }
    }

    private class HeaderVH(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private class RowVH(
        itemView: View,
        private val onLeftEdge: () -> Unit,
    ) : RecyclerView.ViewHolder(itemView) {
        private val titleView: TextView = itemView.findViewById(R.id.tvRowTitle)
        private val subView: TextView = itemView.findViewById(R.id.tvRowSubtitle)
        private val valueView: TextView = itemView.findViewById(R.id.tvRowValue)

        init {
            FocusEffects.bind(itemView)
            itemView.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    onLeftEdge()
                    true
                } else {
                    false
                }
            }
        }

        fun bind(row: SettingRow) {
            val ctx = itemView.context
            val primaryColor = resolveAttrColor(ctx, R.attr.lpTextPrimary, R.color.tv_text_primary)
            val secondaryColor = resolveAttrColor(ctx, R.attr.lpTextSecondary, R.color.tv_text_secondary)
            val mutedColor = resolveAttrColor(ctx, R.attr.lpTextMuted, R.color.tv_text_muted)
            val okColor = resolveAttrColor(ctx, R.attr.lpStatusOk, R.color.tv_status_ok)
            val dangerColor = resolveAttrColor(ctx, R.attr.lpStatusError, R.color.tv_status_error)

            itemView.setBackgroundResource(R.drawable.bg_nav_item)
            itemView.alpha = 1f
            itemView.isEnabled = true
            itemView.isFocusable = true

            when (row) {
                is SettingRow.Toggle -> {
                    titleView.text = row.title
                    titleView.setTextColor(if (row.enabled) primaryColor else mutedColor)
                    bindSubtitle(row.subtitle)
                    valueView.visibility = View.VISIBLE
                    valueView.text = if (row.checked) "开启" else "关闭"
                    valueView.setTextColor(if (row.checked) okColor else secondaryColor)
                    itemView.isEnabled = row.enabled
                    itemView.alpha = if (row.enabled) 1f else 0.55f
                    itemView.setOnClickListener { if (row.enabled) row.onToggle(!row.checked) }
                }
                is SettingRow.Choice -> {
                    titleView.text = row.title
                    titleView.setTextColor(if (row.enabled) primaryColor else mutedColor)
                    bindSubtitle(row.subtitle)
                    valueView.visibility = View.VISIBLE
                    valueView.text = "${row.value}  >"
                    valueView.setTextColor(secondaryColor)
                    itemView.isEnabled = row.enabled
                    itemView.alpha = if (row.enabled) 1f else 0.55f
                    itemView.setOnClickListener { if (row.enabled) row.onClick() }
                }
                is SettingRow.Action -> {
                    titleView.text = row.title
                    titleView.setTextColor(
                        when {
                            !row.enabled -> mutedColor
                            row.danger -> dangerColor
                            else -> primaryColor
                        }
                    )
                    bindSubtitle(row.subtitle)
                    if (!row.value.isNullOrBlank()) {
                        valueView.visibility = View.VISIBLE
                        valueView.text = row.value
                        valueView.setTextColor(if (row.danger) dangerColor else secondaryColor)
                    } else {
                        valueView.visibility = View.GONE
                    }
                    itemView.isEnabled = row.enabled
                    itemView.alpha = if (row.enabled) 1f else 0.55f
                    itemView.setOnClickListener { if (row.enabled) row.onClick() }
                }
                is SettingRow.Value -> {
                    itemView.setBackgroundResource(R.drawable.bg_card_focus)
                    titleView.text = row.title
                    titleView.setTextColor(primaryColor)
                    bindSubtitle(row.subtitle)
                    if (row.value.isNotBlank()) {
                        valueView.visibility = View.VISIBLE
                        valueView.text = row.value
                        valueView.setTextColor(secondaryColor)
                    } else {
                        valueView.visibility = View.GONE
                    }
                    itemView.setOnClickListener(null)
                }
                is SettingRow.Header -> Unit
            }
        }

        private fun bindSubtitle(sub: String?) {
            if (sub.isNullOrBlank()) {
                subView.visibility = View.GONE
            } else {
                subView.visibility = View.VISIBLE
                subView.text = sub
            }
        }
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ROW = 1
    }
}

internal class SettingsCategoryAdapter(
    private val categories: List<String>,
    private val onSelect: (Int) -> Unit,
    private val onRightEdge: () -> Unit,
    private val onLeftEdge: () -> Unit,
) : RecyclerView.Adapter<SettingsCategoryAdapter.CatVH>() {

    var selectedIndex: Int = 0
        set(value) {
            if (field == value) return
            val prev = field
            field = value
            notifyItemChanged(prev)
            notifyItemChanged(value)
        }

    override fun getItemCount(): Int = categories.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CatVH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_setting_category, parent, false) as TextView
        return CatVH(view)
    }

    override fun onBindViewHolder(holder: CatVH, position: Int) {
        val tv = holder.tv
        tv.text = categories[position]
        tv.isActivated = position == selectedIndex
        tv.setOnClickListener {
            selectedIndex = position
            onSelect(position)
        }
        tv.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (selectedIndex != position) {
                            selectedIndex = position
                            onSelect(position)
                        }
                        onRightEdge()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        onLeftEdge()
                        true
                    }
                    else -> false
                }
            } else {
                false
            }
        }
    }

    class CatVH(val tv: TextView) : RecyclerView.ViewHolder(tv) {
        init {
            FocusEffects.bind(tv)
        }
    }
}

internal fun showChoiceDialog(
    ctx: Context,
    title: String,
    options: List<Pair<String, String>>,
    currentValue: String,
    onPick: (String) -> Unit,
) {
    val labels = options.map { it.first }.toTypedArray()
    val checkedIdx = options.indexOfFirst { it.second == currentValue }.coerceAtLeast(0)
    AlertDialog.Builder(ctx)
        .setTitle(title)
        .setSingleChoiceItems(labels, checkedIdx) { dlg, which ->
            dlg.dismiss()
            options.getOrNull(which)?.let { onPick(it.second) }
        }
        .setNegativeButton("取消", null)
        .show()
}

internal fun showTextInputDialog(
    ctx: Context,
    title: String,
    initial: String,
    hint: String,
    password: Boolean = false,
    onSave: (String) -> Unit,
) {
    val input = EditText(ctx).apply {
        setText(initial)
        setHint(hint)
        setTextColor(resolveAttrColor(ctx, R.attr.lpTextPrimary, R.color.tv_text_primary))
        setHintTextColor(resolveAttrColor(ctx, R.attr.lpTextMuted, R.color.tv_text_muted))
        setBackgroundColor(resolveAttrColor(ctx, R.attr.lpBgSurface, R.color.tv_bg_surface))
        val p = dp(ctx, 12)
        setPadding(p, p, p, p)
        if (password) {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
    }
    val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        val p = dp(ctx, 16)
        setPadding(p, dp(ctx, 8), p, dp(ctx, 8))
        addView(input)
    }
    AlertDialog.Builder(ctx)
        .setTitle(title)
        .setView(box)
        .setPositiveButton("保存") { _, _ -> onSave(input.text?.toString().orEmpty()) }
        .setNegativeButton("取消", null)
        .show()
}

internal fun showQrInfoDialog(
    ctx: Context,
    title: String,
    message: String,
    bitmap: Bitmap?,
    onDismiss: (() -> Unit)? = null,
) {
    val container = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val p = dp(ctx, 16)
        setPadding(p, p, p, p)
        if (bitmap != null) {
            addView(ImageView(ctx).apply {
                setImageBitmap(bitmap)
                val sz = dp(ctx, 220)
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply { bottomMargin = dp(ctx, 12) }
            })
        }
        addView(TextView(ctx).apply {
            text = message
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(resolveAttrColor(ctx, R.attr.lpTextSecondary, R.color.tv_text_secondary))
        })
    }
    AlertDialog.Builder(ctx)
        .setTitle(title)
        .setView(container)
        .setPositiveButton("关闭", null)
        .setOnDismissListener { onDismiss?.invoke() }
        .show()
}

internal fun resolveAttrColor(ctx: Context, @AttrRes attr: Int, @ColorRes fallback: Int): Int {
    val tv = TypedValue()
    if (ctx.theme.resolveAttribute(attr, tv, true)) {
        if (tv.resourceId != 0) {
            return ContextCompat.getColor(ctx, tv.resourceId)
        }
        if (tv.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT) {
            return tv.data
        }
    }
    return ContextCompat.getColor(ctx, fallback)
}

internal fun dp(ctx: Context, value: Int): Int =
    (value * ctx.resources.displayMetrics.density + 0.5f).toInt()

internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
    bytes < 1024L * 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    else -> String.format(java.util.Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
}
