package xyz.linplayer.tvlegacy.plugin

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.QrCodeHelper
import xyz.linplayer.tvlegacy.ui.common.loadPoster
import java.util.Locale

class PluginUiNode(val id: Int, val type: String) {
    val props = LinkedHashMap<String, JsonElement>()
    val children = ArrayList<PluginUiNode>()
    var text: String = ""
    var parent: PluginUiNode? = null

    fun strProp(name: String): String? =
        (props[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun numProp(name: String): Double? =
        (props[name] as? JsonPrimitive)?.content?.toDoubleOrNull()

    fun boolProp(name: String): Boolean =
        (props[name] as? JsonPrimitive)?.content?.equals("true", ignoreCase = true) == true

    fun styleObj(): JsonObject? = props["style"] as? JsonObject

    fun fnId(name: String): Int? =
        (props[name] as? JsonObject)?.get("\$fn")?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() }

    fun combinedText(): String =
        text + children.filter { it.type == "#text" }.joinToString("") { it.text }
}

/**
 * 命令式插件 UI 节点树（对接 `plugin.ui.mount` / `plugin.ui` ops 协议）。
 */
class PluginSurfaceTree {
    val nodes = LinkedHashMap<Int, PluginUiNode>()
    val root = PluginUiNode(0, "#root")

    init {
        nodes[0] = root
    }

    fun applyOps(ops: List<JsonElement>) {
        for (el in ops) {
            val o = el.obj() ?: continue
            when (o.str("op")) {
                "root" -> Unit
                "create" -> {
                    val id = o.long("id")?.toInt() ?: continue
                    nodes[id] = PluginUiNode(id, o.str("type") ?: "Column")
                }
                "text" -> nodes[o.long("id")?.toInt()]?.text = o.str("value") ?: ""
                "props" -> {
                    val n = nodes[o.long("id")?.toInt()] ?: continue
                    (o["unset"] as? JsonArray)?.forEach { u ->
                        n.props.remove((u as? JsonPrimitive)?.content ?: "")
                    }
                    (o["set"] as? JsonObject)?.forEach { (k, v) -> n.props[k] = v }
                }
                "insert" -> {
                    val n = nodes[o.long("id")?.toInt()] ?: continue
                    val p = nodes[o.long("parent")?.toInt()] ?: continue
                    n.parent?.children?.remove(n)
                    val before = (o["before"] as? JsonPrimitive)?.content?.toIntOrNull()
                    val at = before?.let { b -> p.children.indexOfFirst { it.id == b } }?.takeIf { it >= 0 }
                    if (at == null) p.children.add(n) else p.children.add(at, n)
                    n.parent = p
                }
                "remove" -> {
                    val n = nodes[o.long("id")?.toInt()] ?: continue
                    n.parent?.children?.remove(n)
                    n.parent = null
                    drop(n)
                }
                "canvas" -> nodes[o.long("id")?.toInt()]?.let { n ->
                    n.props["cmds"] = o["cmds"] ?: JsonArray(emptyList())
                }
            }
        }
    }

    private fun drop(n: PluginUiNode) {
        nodes.remove(n.id)
        n.children.forEach { drop(it) }
    }
}

/**
 * 轻量级原生 Android View 插件渲染器（零 Compose，动态壁纸与复杂特效降级为静态暗色表面）。
 */
class NativePluginRenderer(
    private val context: Context,
    private val onAction: (fnId: Int, args: List<Any?>) -> Unit,
) {
    fun render(rootNode: PluginUiNode): View = buildView(rootNode)

    private fun buildView(node: PluginUiNode): View {
        val kind = node.type.lowercase(Locale.ROOT)
        return when (kind) {
            "#root", "column", "view", "scrollview", "settingsgroup", "stack" -> buildLinear(node, LinearLayout.VERTICAL)
            "row", "chipgroup", "tabs", "linetabs" -> buildLinear(node, LinearLayout.HORIZONTAL)
            "text", "#text", "markdown", "badge" -> buildText(node)
            "button", "chip" -> buildButton(node)
            "pressable" -> buildPressable(node)
            "card", "postercard", "servercard" -> buildCard(node)
            "grid", "postergrid", "episodegrid", "virtualgrid" -> buildGridOrList(node, isGrid = true)
            "list", "virtuallist", "posterrow" -> buildGridOrList(node, isGrid = false)
            "settingsrow" -> buildSettingsRow(node)
            "switch", "checkbox" -> buildSwitch(node)
            "select" -> buildSelect(node)
            "dialog" -> buildDialogPanel(node)
            "qrcode" -> buildQrCode(node)
            "image" -> buildImage(node)
            "divider" -> View(context).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    topMargin = dp(8); bottomMargin = dp(8)
                }
                setBackgroundColor(color(R.color.tv_divider))
            }
            "wallpaper", "canvas", "webview", "player" -> buildDegradedSurface(node.type)
            else -> if (node.children.isNotEmpty()) buildLinear(node, LinearLayout.VERTICAL) else buildDegradedSurface(node.type)
        }
    }

    private fun buildLinear(node: PluginUiNode, defaultOrientation: Int): View {
        val style = node.styleObj()
        val isRow = style.str("direction") == "row" || defaultOrientation == LinearLayout.HORIZONTAL
        val gap = dp((style?.get("gap")?.let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() } ?: 8.0).toInt())
        val container = LinearLayout(context).apply {
            orientation = if (isRow) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            val pad = dp((style?.get("padding")?.let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() } ?: 0.0).toInt())
            if (pad > 0) setPadding(pad, pad, pad, pad)
        }
        node.children.filter { it.type != "#text" || it.text.isNotBlank() }.forEachIndexed { idx, child ->
            val childView = buildView(child)
            val lp = (childView.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(
                    if (isRow) ViewGroup.LayoutParams.WRAP_CONTENT else ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            if (idx > 0 && gap > 0) {
                if (isRow) lp.leftMargin = gap else lp.topMargin = gap
            }
            val grow = child.styleObj()?.get("grow")?.let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() } ?: 0.0
            if (grow > 0.0) {
                lp.weight = grow.toFloat()
                if (isRow) lp.width = 0 else lp.height = 0
            }
            container.addView(childView, lp)
        }
        return container
    }

    private fun buildText(node: PluginUiNode): TextView {
        val style = node.styleObj()
        val sizeSp = (style?.get("fontSize")?.let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() } ?: 14.0).toFloat()
        val weight = style.str("fontWeight")
        return TextView(context).apply {
            text = node.strProp("text") ?: node.strProp("label") ?: node.combinedText()
            textSize = sizeSp.coerceIn(11f, 28f)
            setTextColor(parseColorOrDefault(style.str("color"), color(R.color.tv_text_primary)))
            if (weight in listOf("bold", "600", "700")) setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun buildButton(node: PluginUiNode): Button {
        val label = node.strProp("title") ?: node.strProp("label") ?: node.combinedText().ifBlank { "确定" }
        val fn = node.fnId("onPress") ?: node.fnId("onClick")
        val disabled = node.boolProp("disabled")
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            minHeight = dp(40)
            setTextColor(color(R.color.tv_text_primary))
            setBackgroundResource(R.drawable.bg_button_focus)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isEnabled = !disabled
            alpha = if (disabled) 0.5f else 1f
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            FocusEffects.bind(this, scale = 1.04f)
            setOnClickListener { if (!disabled && fn != null) onAction(fn, emptyList()) }
        }
    }

    private fun buildPressable(node: PluginUiNode): View {
        val fn = node.fnId("onPress") ?: node.fnId("onClick")
        val disabled = node.boolProp("disabled")
        return buildLinear(node, LinearLayout.VERTICAL).apply {
            setBackgroundResource(R.drawable.bg_nav_item)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isEnabled = !disabled
            FocusEffects.bind(this, scale = 1.02f)
            setOnClickListener { if (!disabled && fn != null) onAction(fn, emptyList()) }
        }
    }

    private fun buildCard(node: PluginUiNode): View {
        val itemObj = node.props["item"].obj()
        val title = node.strProp("title") ?: itemObj.str("name") ?: itemObj.str("title") ?: node.combinedText()
        val sub = node.strProp("subtitle") ?: itemObj.str("sub") ?: itemObj.str("year")
        val poster = node.strProp("poster") ?: node.strProp("image") ?: itemObj.str("poster_url") ?: itemObj.str("poster")
        val fn = node.fnId("onPress") ?: node.fnId("onClick")

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card_focus)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT)
            if (!poster.isNullOrBlank()) {
                addView(ImageView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(134), dp(196)).apply { bottomMargin = dp(6) }
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    loadPoster(poster, 240, 360)
                })
            }
            if (title.isNotBlank()) {
                addView(TextView(context).apply {
                    text = title
                    textSize = 14f
                    maxLines = 1
                    setTextColor(color(R.color.tv_text_primary))
                })
            }
            if (!sub.isNullOrBlank()) {
                addView(TextView(context).apply {
                    text = sub
                    textSize = 12f
                    maxLines = 1
                    setTextColor(color(R.color.tv_text_secondary))
                })
            }
            node.children.filter { it.type != "#text" }.forEach { addView(buildView(it)) }
            FocusEffects.bind(this, scale = 1.05f)
            setOnClickListener { if (fn != null) onAction(fn, emptyList()) }
        }
    }

    private fun buildGridOrList(node: PluginUiNode, isGrid: Boolean): RecyclerView {
        val rawItems = node.props["items"].arr().mapNotNull { it.obj() }
        val childNodes = node.children.filter { it.type != "#text" }
        val fnPress = node.fnId("onItemPress") ?: node.fnId("onPress")
        val cols = (node.numProp("columns")?.toInt() ?: 4).coerceIn(2, 6)

        return RecyclerView(context).apply {
            itemAnimator = null
            isNestedScrollingEnabled = false
            layoutManager = if (isGrid) GridLayoutManager(context, cols) else LinearLayoutManager(context)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            adapter = if (rawItems.isNotEmpty()) {
                JsonItemsAdapter(rawItems, isGrid) { idx, obj ->
                    if (fnPress != null) onAction(fnPress, listOf(obj, idx))
                }
            } else {
                ChildNodesAdapter(childNodes)
            }
        }
    }

    private fun buildSettingsRow(node: PluginUiNode): View {
        val label = node.strProp("label") ?: node.strProp("title").orEmpty()
        val value = node.strProp("value") ?: node.strProp("subtitle").orEmpty()
        val fn = node.fnId("onPress") ?: node.fnId("onClick")
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setBackgroundResource(R.drawable.bg_nav_item)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(TextView(context).apply {
                text = label
                textSize = 14f
                setTextColor(color(R.color.tv_text_primary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            if (value.isNotBlank()) {
                addView(TextView(context).apply {
                    text = value
                    textSize = 14f
                    setTextColor(color(R.color.tv_text_secondary))
                })
            }
            FocusEffects.bind(this, scale = 1.02f)
            setOnClickListener { if (fn != null) onAction(fn, emptyList()) }
        }
    }

    private fun buildSwitch(node: PluginUiNode): View {
        val label = node.strProp("label") ?: node.strProp("title") ?: "开关"
        val checked = node.boolProp("value") || node.boolProp("checked")
        val fn = node.fnId("onChange") ?: node.fnId("onToggle")
        val disabled = node.boolProp("disabled")
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setBackgroundResource(R.drawable.bg_nav_item)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(TextView(context).apply {
                text = label
                textSize = 14f
                setTextColor(color(R.color.tv_text_primary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(context).apply {
                text = if (checked) "开启" else "关闭"
                textSize = 14f
                setTextColor(color(if (checked) R.color.tv_status_ok else R.color.tv_text_secondary))
            })
            isEnabled = !disabled
            FocusEffects.bind(this, scale = 1.02f)
            setOnClickListener { if (!disabled && fn != null) onAction(fn, listOf(!checked)) }
        }
    }

    private fun buildSelect(node: PluginUiNode): View {
        val label = node.strProp("label") ?: node.strProp("title") ?: "选择"
        val cur = node.strProp("value").orEmpty()
        val options = node.props["options"].arr().mapNotNull { el ->
            val o = el.obj()
            if (o != null) {
                val v = o.str("value") ?: o.str("id") ?: return@mapNotNull null
                val l = o.str("label") ?: o.str("name") ?: v
                l to v
            } else {
                val s = (el as? JsonPrimitive)?.content ?: return@mapNotNull null
                s to s
            }
        }
        val curLabel = options.firstOrNull { it.second == cur }?.first ?: cur.ifBlank { "请选择" }
        val fn = node.fnId("onChange") ?: node.fnId("onSelect")

        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setBackgroundResource(R.drawable.bg_nav_item)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(TextView(context).apply {
                text = label
                textSize = 14f
                setTextColor(color(R.color.tv_text_primary))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(TextView(context).apply {
                text = "$curLabel  >"
                textSize = 14f
                setTextColor(color(R.color.tv_text_secondary))
            })
            FocusEffects.bind(this, scale = 1.02f)
            setOnClickListener {
                if (options.isEmpty()) return@setOnClickListener
                val labels = options.map { it.first }.toTypedArray()
                val idx = options.indexOfFirst { it.second == cur }.coerceAtLeast(0)
                AlertDialog.Builder(context, R.style.TvDialogTheme)
                    .setTitle(label)
                    .setSingleChoiceItems(labels, idx) { dlg, which ->
                        dlg.dismiss()
                        options.getOrNull(which)?.let { picked ->
                            if (fn != null) onAction(fn, listOf(picked.second))
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }

    private fun buildDialogPanel(node: PluginUiNode): View {
        val title = node.strProp("title").orEmpty()
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_panel)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            if (title.isNotBlank()) {
                addView(TextView(context).apply {
                    text = title
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(color(R.color.tv_text_primary))
                    setPadding(0, 0, 0, dp(8))
                })
            }
            node.children.filter { it.type != "#text" }.forEach { addView(buildView(it)) }
        }
    }

    private fun buildQrCode(node: PluginUiNode): View {
        val content = node.strProp("value") ?: node.strProp("text") ?: node.strProp("url") ?: node.combinedText()
        val sizeDp = (node.numProp("size")?.toInt() ?: 180).coerceIn(96, 320)
        val sizePx = dp(sizeDp)
        return ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            setBackgroundColor(Color.WHITE)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            QrCodeHelper.generate(content, sizePx)?.let { setImageBitmap(it) }
        }
    }

    private fun buildImage(node: PluginUiNode): ImageView {
        val src = node.strProp("src") ?: node.strProp("url")
        val w = dp((node.styleObj()?.get("width")?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() } ?: 240))
        val h = dp((node.styleObj()?.get("height")?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() } ?: 140))
        return ImageView(context).apply {
            layoutParams = LinearLayout.LayoutParams(w, h)
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(color(R.color.tv_bg_surface))
            loadPoster(src, w.coerceAtMost(640), h.coerceAtMost(360))
        }
    }

    private fun buildDegradedSurface(typeName: String): View = TextView(context).apply {
        text = "[$typeName 已降级为静态暗色表面]"
        textSize = 12f
        setTextColor(color(R.color.tv_text_muted))
        setBackgroundColor(color(R.color.tv_bg_surface))
        setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private inner class ChildNodesAdapter(
        private val nodes: List<PluginUiNode>,
    ) : RecyclerView.Adapter<ChildNodesAdapter.VH>() {
        override fun getItemCount(): Int = nodes.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val box = LinearLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            }
            return VH(box)
        }
        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.box.removeAllViews()
            holder.box.addView(buildView(nodes[position]))
        }
        inner class VH(val box: LinearLayout) : RecyclerView.ViewHolder(box)
    }

    private inner class JsonItemsAdapter(
        private val items: List<JsonObject>,
        private val isGrid: Boolean,
        private val onClick: (Int, JsonObject) -> Unit,
    ) : RecyclerView.Adapter<JsonItemsAdapter.VH>() {
        override fun getItemCount(): Int = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val root = LinearLayout(parent.context).apply {
                orientation = if (isGrid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = if (isGrid) Gravity.START else Gravity.CENTER_VERTICAL
                setBackgroundResource(if (isGrid) R.drawable.bg_card_focus else R.drawable.bg_nav_item)
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
            }
            val img = ImageView(parent.context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    if (isGrid) ViewGroup.LayoutParams.MATCH_PARENT else dp(48),
                    if (isGrid) dp(160) else dp(48),
                ).apply { if (isGrid) bottomMargin = dp(6) else rightMargin = dp(10) }
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val tv = TextView(parent.context).apply {
                textSize = 14f
                maxLines = 2
                setTextColor(color(R.color.tv_text_primary))
            }
            root.addView(img)
            root.addView(tv)
            FocusEffects.bind(root, scale = if (isGrid) 1.04f else 1.02f)
            return VH(root, img, tv)
        }
        override fun onBindViewHolder(holder: VH, position: Int) {
            val obj = items[position]
            holder.tv.text = obj.str("name") ?: obj.str("title") ?: obj.str("label") ?: "#${position + 1}"
            val imgUrl = obj.str("poster_url") ?: obj.str("poster") ?: obj.str("image")
            if (imgUrl.isNullOrBlank()) {
                holder.img.visibility = View.GONE
            } else {
                holder.img.visibility = View.VISIBLE
                holder.img.loadPoster(imgUrl, 240, 360)
            }
            holder.itemView.setOnClickListener { onClick(position, obj) }
        }
        inner class VH(v: View, val img: ImageView, val tv: TextView) : RecyclerView.ViewHolder(v)
    }

    private fun parseColorOrDefault(raw: String?, fallback: Int): Int {
        if (raw.isNullOrBlank()) return fallback
        if (raw.startsWith("token:")) {
            return when (raw.removePrefix("token:")) {
                "color.accent" -> color(R.color.tv_accent)
                "color.ink2", "color.ink3" -> color(R.color.tv_text_secondary)
                "color.ok" -> color(R.color.tv_status_ok)
                "color.warn" -> color(R.color.tv_status_warn)
                "color.danger" -> color(R.color.tv_status_error)
                else -> fallback
            }
        }
        return runCatching { Color.parseColor(raw) }.getOrDefault(fallback)
    }

    private fun color(resId: Int): Int = ContextCompat.getColor(context, resId)
    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()
}
