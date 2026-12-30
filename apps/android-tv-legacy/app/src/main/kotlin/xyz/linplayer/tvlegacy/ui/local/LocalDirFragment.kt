package xyz.linplayer.tvlegacy.ui.local

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects

class LocalDirFragment : BaseTvFragment() {

    private data class DirEntry(val id: String, val name: String, val isDir: Boolean, val size: Long?)

    private val dirId: String get() = arguments?.getString(ARG_DIR_ID).orEmpty()
    private val trail: List<Pair<String?, String>> by lazy { parseTrail() }

    private var tvTitle: TextView? = null
    private var tvCount: TextView? = null
    private var tvSub: TextView? = null
    private var tvEmpty: TextView? = null
    private var progressBar: ProgressBar? = null
    private var rvList: RecyclerView? = null
    private lateinit var adapter: DirAdapter

    private var activeServerId: String = ""

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_list_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        tvTitle = view.findViewById(R.id.tvTitle)
        tvCount = view.findViewById(R.id.tvCount)
        tvSub = view.findViewById(R.id.tvSub)
        tvEmpty = view.findViewById(R.id.tvEmpty)
        progressBar = view.findViewById(R.id.progressBar)

        tvTitle?.text = trail.lastOrNull()?.second?.takeIf { it.isNotBlank() } ?: "本地文件夹"
        if (trail.isNotEmpty()) {
            tvSub?.visibility = View.VISIBLE
            tvSub?.text = trail.joinToString(" / ") { it.second }
        }

        val actions = view.findViewById<LinearLayout>(R.id.layoutActions)
        actions.addView(makeActionButton("触发刮削") { triggerScrape() })
        actions.addView(makeActionButton("未识别") { openUnmatched() })
        actions.addView(makeActionButton("刷新") { loadEntries() })

        adapter = DirAdapter(
            onClick = { entry ->
                if (entry.isDir) {
                    val nextTrail = trail.ifEmpty { listOf(null to (tvTitle?.text?.toString() ?: "根目录")) } +
                        (entry.id to entry.name)
                    host?.navigate(TvRoute.LocalDir(entry.id, nextTrail))
                } else {
                    host?.openPlayer(TvRoute.Player(entry.id, entry.name, localEntry = true))
                }
            },
            onLongClick = { entry ->
                if (!entry.isDir) showVideoMenu(entry)
            },
        )
        rvList = view.findViewById<RecyclerView>(R.id.rvList).apply {
            layoutManager = LinearLayoutManager(requireContext())
            itemAnimator = null
            adapter = this@LocalDirFragment.adapter
        }

        observeScanEvents()
        loadEntries()
    }

    private fun loadEntries() {
        viewLifecycleOwner.lifecycleScope.launch {
            if (activeServerId.isBlank()) {
                val cur = runCatching { appState.call("source.currentSource") }.getOrNull().obj()
                activeServerId = cur.str("server_id") ?: appState.activeAccount.value?.server.orEmpty()
                val rootName = cur.str("server_name")
                if (dirId.isBlank() && !rootName.isNullOrBlank()) {
                    tvTitle?.text = rootName
                }
            }
            val args = if (dirId.isNotBlank()) jsonObj("dir_id" to dirId) else null
            runCatching { appState.call("source.listDir", args) }
                .onSuccess { res ->
                    val list = res.arr().mapNotNull { it.obj() }
                        .filter { it.bool("is_dir") || it.bool("is_video") }
                        .mapNotNull { o ->
                            val id = o.str("id") ?: return@mapNotNull null
                            DirEntry(id, o.str("name") ?: "", o.bool("is_dir"), o.long("size"))
                        }
                    tvCount?.text = "${list.size} 项"
                    tvEmpty?.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    tvEmpty?.text = "这个文件夹是空的（没有影片或子目录）"
                    adapter.submit(list)
                }
                .onFailure { e ->
                    tvEmpty?.visibility = View.VISIBLE
                    tvEmpty?.text = "目录离线或无法访问：${(e as? CoreException)?.advice ?: e.message ?: "未知错误"}"
                    adapter.submit(emptyList())
                }
        }
    }

    private fun triggerScrape() {
        val sid = activeServerId.ifBlank { appState.activeAccount.value?.server.orEmpty() }
        if (sid.isBlank()) {
            appState.toast("未找到当前媒体源 ID", ToastKind.Error)
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "localmedia.setSourceConfig",
                    jsonObj("server_id" to sid, "enabled" to true, "default_view" to "library"),
                )
            }
            runCatching { appState.call("localmedia.scan", jsonObj("server_id" to sid)) }
                .onSuccess { res ->
                    val started = res.obj().bool("started")
                    appState.toast(if (started) "已开始只读刮削扫描" else "当前已在扫描中", ToastKind.Info)
                }
                .onFailure { appState.report(it) }
        }
    }

    private fun openUnmatched() {
        val sid = activeServerId.ifBlank { appState.activeAccount.value?.server.orEmpty() }
        if (sid.isBlank()) return
        host?.navigate(TvRoute.Unmatched(sid))
    }

    private fun observeScanEvents() {
        viewLifecycleOwner.lifecycleScope.launch {
            core.events.collect { ev ->
                if (ev.name != "localmedia.scanProgress" && ev.name != "localmedia.scanFinished") return@collect
                val o = ev.data.obj() ?: return@collect
                val sid = o.str("server_id")
                if (!sid.isNullOrBlank() && activeServerId.isNotBlank() && sid != activeServerId) return@collect
                val state = o.str("state") ?: "idle"
                val scanned = o.long("scanned_files") ?: 0L
                val total = o.long("total_discovered") ?: 0L
                val matched = o.long("matched") ?: 0L
                val unmatched = o.long("unmatched") ?: 0L
                if (state == "scanning") {
                    progressBar?.visibility = View.VISIBLE
                    if (total > 0) {
                        progressBar?.isIndeterminate = false
                        progressBar?.progress = ((scanned * 100) / total).toInt().coerceIn(0, 100)
                    } else {
                        progressBar?.isIndeterminate = true
                    }
                    tvSub?.visibility = View.VISIBLE
                    tvSub?.text = "正在刮削 · 已扫 $scanned / $total · 匹配 $matched · 未识别 $unmatched"
                } else {
                    progressBar?.visibility = View.GONE
                    if (ev.name == "localmedia.scanFinished") {
                        appState.toast("刮削完成：匹配 $matched · 未识别 $unmatched", ToastKind.Ok)
                    }
                }
            }
        }
    }

    private fun showVideoMenu(entry: DirEntry) {
        val opts = arrayOf("继续播放", "从头播放")
        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle(entry.name)
            .setItems(opts) { _, which ->
                if (which == 0) {
                    host?.openPlayer(TvRoute.Player(entry.id, entry.name, localEntry = true))
                } else {
                    host?.openPlayer(TvRoute.Player(entry.id, entry.name, localEntry = true, resumeAt = 0.0))
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun parseTrail(): List<Pair<String?, String>> {
        val ids = arguments?.getStringArrayList(ARG_TRAIL_IDS) ?: return emptyList()
        val names = arguments?.getStringArrayList(ARG_TRAIL_NAMES) ?: return emptyList()
        return ids.indices.map { i ->
            val id = ids[i].takeIf { it.isNotEmpty() }
            id to (names.getOrNull(i) ?: "")
        }
    }

    private fun makeActionButton(label: String, onClick: () -> Unit): Button =
        Button(requireContext(), null, 0, R.style.TvButton).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                resources.getDimensionPixelSize(R.dimen.tv_control_height),
            ).apply { leftMargin = 10 }
            FocusEffects.bind(this)
            setOnClickListener { onClick() }
        }

    private fun jsonObj(vararg pairs: Pair<String, Any>): JsonObject =
        JsonObject(pairs.associate { (k, v) ->
            k to when (v) {
                is JsonElement -> v
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        })

    override fun onDestroyView() {
        tvTitle = null
        tvCount = null
        tvSub = null
        tvEmpty = null
        progressBar = null
        rvList = null
        super.onDestroyView()
    }

    private class DirAdapter(
        private val onClick: (DirEntry) -> Unit,
        private val onLongClick: (DirEntry) -> Unit,
    ) : RecyclerView.Adapter<DirAdapter.VH>() {

        private var items: List<DirEntry> = emptyList()

        fun submit(list: List<DirEntry>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_nav_item)
                setPadding(20, 14, 20, 14)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = 8 }
            }
            val tvName = TextView(ctx).apply {
                setTextColor(Color.parseColor("#F2F5F8"))
                textSize = 15f
                maxLines = 2
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvSize = TextView(ctx).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 12f
                setPadding(16, 0, 0, 0)
            }
            row.addView(tvName)
            row.addView(tvSize)
            FocusEffects.bind(row, scale = 1.02f)
            return VH(row, tvName, tvSize)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvName.text = if (item.isDir) "📁  ${item.name}" else "🎬  ${item.name}"
            holder.tvSize.text = if (item.isDir) "文件夹" else fmtSize(item.size)
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener { onLongClick(item); true }
        }

        private fun fmtSize(bytes: Long?): String {
            if (bytes == null || bytes <= 0L) return ""
            val gb = bytes / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 1.0) "%.1f GB".format(gb) else "%.0f MB".format(bytes / (1024.0 * 1024.0))
        }

        override fun getItemCount(): Int = items.size

        class VH(root: View, val tvName: TextView, val tvSize: TextView) : RecyclerView.ViewHolder(root)
    }

    companion object {
        private const val ARG_DIR_ID = "dir_id"
        private const val ARG_TRAIL_IDS = "trail_ids"
        private const val ARG_TRAIL_NAMES = "trail_names"

        fun newInstance(dirId: String, trail: List<Pair<String?, String>> = emptyList()): LocalDirFragment =
            LocalDirFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_DIR_ID, dirId)
                    putStringArrayList(ARG_TRAIL_IDS, ArrayList(trail.map { it.first.orEmpty() }))
                    putStringArrayList(ARG_TRAIL_NAMES, ArrayList(trail.map { it.second }))
                }
            }
    }
}
