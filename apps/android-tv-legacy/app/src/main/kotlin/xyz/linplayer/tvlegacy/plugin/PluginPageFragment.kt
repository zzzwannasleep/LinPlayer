package xyz.linplayer.tvlegacy.plugin

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.toJsonObject
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects

class PluginPageFragment : BaseTvFragment() {

    private lateinit var tvTitle: TextView
    private lateinit var tvState: TextView
    private lateinit var btnRefresh: Button
    private lateinit var container: FrameLayout

    private lateinit var pluginId: String
    private lateinit var pageTarget: String
    private lateinit var pageTitle: String

    private var tree = PluginSurfaceTree()
    private var surfaceId: String? = null
    private var eventJob: Job? = null
    private lateinit var renderer: NativePluginRenderer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pluginId = arguments?.getString(ARG_ID).orEmpty()
        pageTarget = arguments?.getString(ARG_PAGE).orEmpty().ifBlank { "main" }
        pageTitle = arguments?.getString(ARG_TITLE).orEmpty().ifBlank { pluginId }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_plugin_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        tvTitle = view.findViewById(R.id.tvPluginPageTitle)
        tvState = view.findViewById(R.id.tvPluginPageState)
        btnRefresh = view.findViewById(R.id.btnPluginPageRefresh)
        container = view.findViewById(R.id.flPluginSurfaceContainer)

        tvTitle.text = pageTitle
        FocusEffects.bind(btnRefresh, scale = 1.04f)
        btnRefresh.setOnClickListener { mountSurface() }

        renderer = NativePluginRenderer(requireContext()) { fnId, args ->
            dispatchPluginEvent(fnId, args)
        }

        mountSurface()
    }

    override fun onDestroyView() {
        eventJob?.cancel()
        eventJob = null
        val sid = surfaceId
        surfaceId = null
        if (!sid.isNullOrBlank()) {
            appState.bg.launch {
                runCatching { appState.call("plugin.ui.unmount", toJsonObject(mapOf("surface" to sid))) }
            }
        }
        super.onDestroyView()
    }

    private fun mountSurface() {
        eventJob?.cancel()
        val prevSid = surfaceId
        surfaceId = null
        if (!prevSid.isNullOrBlank()) {
            appState.bg.launch {
                runCatching { appState.call("plugin.ui.unmount", toJsonObject(mapOf("surface" to prevSid))) }
            }
        }

        tree = PluginSurfaceTree()
        container.removeAllViews()
        tvState.visibility = View.VISIBLE
        tvState.text = "正在加载插件页面…"

        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "plugin.ui.mount",
                    toJsonObject(
                        mapOf(
                            "plugin" to pluginId,
                            "target" to pageTarget,
                            "kind" to "page",
                        )
                    ),
                )
            }.onSuccess { res ->
                val obj = res.obj()
                val sid = obj.str("surface")
                surfaceId = sid
                tree.applyOps(obj?.get("ops").arr())
                renderTree()
                if (!sid.isNullOrBlank()) {
                    sendViewport(sid)
                    observeSurfaceEvents(sid)
                }
            }.onFailure { err ->
                tvState.visibility = View.VISIBLE
                tvState.text = "插件页面加载失败：${err.message ?: "未知错误"}"
            }
        }
    }

    private fun sendViewport(sid: String) {
        val cfg = resources.configuration
        val w = cfg.screenWidthDp
        val h = cfg.screenHeightDp
        val bp = if (w < 600) "compact" else if (w < 1000) "medium" else "expanded"
        appState.bg.launch {
            runCatching {
                appState.call(
                    "plugin.ui.viewport",
                    JsonObject(
                        mapOf(
                            "surface" to JsonPrimitive(sid),
                            "width" to JsonPrimitive(w),
                            "height" to JsonPrimitive(h),
                            "breakpoint" to JsonPrimitive(bp),
                            "formFactor" to JsonPrimitive("tv"),
                            "insets" to JsonObject(
                                mapOf(
                                    "top" to JsonPrimitive(0),
                                    "right" to JsonPrimitive(0),
                                    "bottom" to JsonPrimitive(0),
                                    "left" to JsonPrimitive(0),
                                )
                            ),
                        )
                    ),
                )
            }
        }
    }

    private fun observeSurfaceEvents(sid: String) {
        eventJob = viewLifecycleOwner.lifecycleScope.launch {
            core.events.collectLatest { ev ->
                val o = ev.data as? JsonObject ?: return@collectLatest
                if (o.str("surface") != sid) return@collectLatest
                when (ev.name) {
                    "plugin.ui" -> {
                        tree.applyOps(o["ops"].arr())
                        renderTree()
                    }
                    "plugin.ui.surface" -> {
                        val st = o.str("state")
                        if (st == "error") {
                            tvState.visibility = View.VISIBLE
                            tvState.text = "插件运行出错：${o["error"].obj().str("message") ?: "未知错误"}"
                        }
                    }
                }
            }
        }
    }

    private fun renderTree() {
        container.removeAllViews()
        if (tree.root.children.isEmpty()) {
            tvState.visibility = View.VISIBLE
            tvState.text = "插件页面暂无可渲染内容"
            return
        }
        tvState.visibility = View.GONE
        val rendered = renderer.render(tree.root)
        container.addView(rendered)
    }

    private fun dispatchPluginEvent(fnId: Int, args: List<Any?>) {
        val sid = surfaceId ?: return
        appState.bg.launch {
            runCatching {
                appState.call(
                    "plugin.ui.event",
                    JsonObject(
                        mapOf(
                            "surface" to JsonPrimitive(sid),
                            "fn" to JsonPrimitive(fnId),
                            "args" to JsonArray(args.map { toJsonElem(it) }),
                        )
                    ),
                )
            }.onFailure { err ->
                activity?.runOnUiThread { host?.showToast("插件操作失败：${err.message}") }
            }
        }
    }

    private fun toJsonElem(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is JsonElement -> v
        is Boolean -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is String -> JsonPrimitive(v)
        is Map<*, *> -> JsonObject(v.entries.associate { (k, x) -> k.toString() to toJsonElem(x) })
        is Iterable<*> -> JsonArray(v.map { toJsonElem(it) })
        else -> JsonPrimitive(v.toString())
    }

    companion object {
        private const val ARG_ID = "id"
        private const val ARG_PAGE = "page"
        private const val ARG_TITLE = "title"

        fun newInstance(id: String, page: String, title: String): PluginPageFragment =
            PluginPageFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_ID, id)
                    putString(ARG_PAGE, page)
                    putString(ARG_TITLE, title)
                }
            }
    }
}
