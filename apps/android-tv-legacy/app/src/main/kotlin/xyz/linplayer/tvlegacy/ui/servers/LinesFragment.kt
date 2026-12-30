package xyz.linplayer.tvlegacy.ui.servers

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects

class LinesFragment : BaseTvFragment() {

    private data class LineRow(val index: Int, val name: String, val url: String)

    private val serverId: String get() = arguments?.getString(ARG_SERVER_ID).orEmpty()
    private val serverName: String get() = arguments?.getString(ARG_NAME).orEmpty()

    private var rvList: RecyclerView? = null
    private var tvCount: TextView? = null
    private var tvEmpty: TextView? = null
    private lateinit var adapter: LinesAdapter

    private var lines: List<LineRow> = emptyList()
    private var hasRealLines: Boolean = false
    private var activeIndex: Int = 0
    private val latencyMap = mutableMapOf<Int, Long>() // -1 = testing, -2 = unreachable

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_list_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.tvTitle).text = "线路管理"
        tvCount = view.findViewById(R.id.tvCount)
        tvEmpty = view.findViewById(R.id.tvEmpty)
        view.findViewById<TextView>(R.id.tvSub).apply {
            visibility = View.VISIBLE
            text = "${serverName.ifBlank { serverId }} · 选中的线路对该服务器的所有请求生效"
        }

        val actions = view.findViewById<LinearLayout>(R.id.layoutActions)
        val btnProbeAll = makeActionButton("全部测速") { probeAll() }
        val btnSync = makeActionButton("同步线路") { syncLines() }
        val btnAdd = makeActionButton("+ 添加线路") { openAddLineDialog() }
        actions.addView(btnProbeAll)
        actions.addView(btnSync)
        actions.addView(btnAdd)

        adapter = LinesAdapter(
            onClick = { row -> switchLine(row) },
            onLongClick = { row -> openLineMenu(row) },
        )
        rvList = view.findViewById<RecyclerView>(R.id.rvList).apply {
            layoutManager = LinearLayoutManager(requireContext())
            itemAnimator = null
            adapter = this@LinesFragment.adapter
        }

        btnProbeAll.post { btnProbeAll.requestFocus() }
        loadLines()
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

    private fun loadLines() {
        viewLifecycleOwner.lifecycleScope.launch {
            val acc = runCatching { appState.call("account.listAccounts") }
                .getOrNull().arr().mapNotNull { it.obj() }
                .firstOrNull { it.str("server") == serverId }
            val rawLines = acc?.get("lines").arr()
            hasRealLines = rawLines.isNotEmpty()
            activeIndex = (acc.long("active_line") ?: 0L).toInt()
            lines = rawLines.mapIndexedNotNull { i, e ->
                val o = e.obj() ?: return@mapIndexedNotNull null
                LineRow(i, o.str("name")?.takeIf { it.isNotBlank() } ?: "线路 ${i + 1}", o.str("url") ?: "")
            }.ifEmpty {
                if (acc != null) listOf(LineRow(0, "主线路", serverId)) else emptyList()
            }
            tvCount?.text = "${lines.size} 条线路"
            tvEmpty?.visibility = if (lines.isEmpty()) View.VISIBLE else View.GONE
            tvEmpty?.text = "未找到服务器线路信息"
            adapter.submit(lines, activeIndex, latencyMap)
        }
    }

    private fun probeAll() {
        lines.forEach { probeSingle(it.index) }
    }

    private fun probeSingle(index: Int) {
        latencyMap[index] = -1L
        adapter.submit(lines, activeIndex, latencyMap)
        viewLifecycleOwner.lifecycleScope.launch {
            val ms = runCatching {
                appState.call(
                    "account.probeLine",
                    JsonObject(mapOf("server_id" to JsonPrimitive(serverId), "index" to JsonPrimitive(index))),
                )
            }.getOrNull().obj().dbl("ms")
            latencyMap[index] = ms?.toLong() ?: -2L
            adapter.submit(lines, activeIndex, latencyMap)
        }
    }

    private fun syncLines() {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("account.syncLines", JsonObject(mapOf("server_id" to JsonPrimitive(serverId))))
            }.onSuccess { v ->
                appState.toast("线路已同步 · 新增 ${v.obj().long("added") ?: 0} 条", ToastKind.Ok)
                loadLines()
            }.onFailure { e ->
                val code = (e as? CoreException)?.code
                if (code == "E_NOTFOUND" || code == "E_UNSUPPORTED") {
                    appState.toast("该服务器未提供线路同步服务", ToastKind.Info)
                } else {
                    appState.report(e)
                }
            }
        }
    }

    private fun switchLine(row: LineRow) {
        if (row.index == activeIndex) return
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "account.setActiveLine",
                    JsonObject(mapOf("server_id" to JsonPrimitive(serverId), "index" to JsonPrimitive(row.index))),
                )
            }.onSuccess {
                appState.refreshSession()
                appState.toast("已切换到 ${row.name}", ToastKind.Ok)
                loadLines()
            }.onFailure { appState.report(it) }
        }
    }

    private fun openLineMenu(row: LineRow) {
        val actions = mutableListOf<Pair<String, () -> Unit>>(
            "单独测速" to { probeSingle(row.index) },
        )
        if (hasRealLines) {
            actions += "修改名称" to { openRenameLineDialog(row) }
        }
        if (hasRealLines && lines.size > 1) {
            actions += "删除线路" to { deleteLine(row) }
        }
        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle(row.name)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openRenameLineDialog(row: LineRow) {
        val et = EditText(requireContext()).apply {
            setText(row.name)
            setTextColor(Color.WHITE)
        }
        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle("修改线路名称")
            .setView(et)
            .setPositiveButton("保存") { _, _ ->
                val newName = et.text.toString().trim().ifBlank { row.name }
                saveLines(lines.map { if (it.index == row.index) newName to it.url else it.name to it.url })
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openAddLineDialog() {
        val ctx = requireContext()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 16, 32, 12)
        }
        val etName = EditText(ctx).apply {
            hint = "线路名称（可选）"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val etUrl = EditText(ctx).apply {
            hint = "https://example.com/emby"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        box.addView(etName)
        box.addView(etUrl)
        AlertDialog.Builder(ctx, R.style.TvDialogTheme)
            .setTitle("添加线路")
            .setView(box)
            .setPositiveButton("添加") { _, _ ->
                val url = etUrl.text.toString().trim()
                if (url.isBlank()) return@setPositiveButton
                val fullUrl = if (url.startsWith("http://", true) || url.startsWith("https://", true)) url else "http://$url"
                val base = if (hasRealLines) lines.map { it.name to it.url } else emptyList()
                val label = etName.text.toString().trim().ifBlank { "线路 ${base.size + 1}" }
                saveLines(base + (label to fullUrl.trimEnd('/')))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteLine(row: LineRow) {
        saveLines(lines.filter { it.index != row.index }.map { it.name to it.url })
    }

    private fun saveLines(next: List<Pair<String, String>>) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "account.setLines",
                    JsonObject(
                        mapOf(
                            "server_id" to JsonPrimitive(serverId),
                            "lines" to JsonArray(
                                next.map { (n, u) ->
                                    JsonObject(mapOf("name" to JsonPrimitive(n), "url" to JsonPrimitive(u)))
                                },
                            ),
                        ),
                    ),
                )
            }.onSuccess {
                loadLines()
            }.onFailure { appState.report(it) }
        }
    }

    override fun onDestroyView() {
        rvList = null
        tvCount = null
        tvEmpty = null
        super.onDestroyView()
    }

    private class LinesAdapter(
        private val onClick: (LineRow) -> Unit,
        private val onLongClick: (LineRow) -> Unit,
    ) : RecyclerView.Adapter<LinesAdapter.VH>() {

        private var data: List<LineRow> = emptyList()
        private var activeIdx: Int = 0
        private var latencies: Map<Int, Long> = emptyMap()

        fun submit(rows: List<LineRow>, active: Int, map: Map<Int, Long>) {
            data = rows
            activeIdx = active
            latencies = map.toMap()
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
            val left = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvName = TextView(ctx).apply {
                setTextColor(Color.parseColor("#F2F5F8"))
                textSize = 15f
            }
            val tvUrl = TextView(ctx).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 12f
                maxLines = 1
            }
            left.addView(tvName)
            left.addView(tvUrl)
            val tvLatency = TextView(ctx).apply {
                textSize = 14f
                setPadding(16, 0, 0, 0)
            }
            row.addView(left)
            row.addView(tvLatency)
            FocusEffects.bind(row, scale = 1.02f)
            return VH(row, tvName, tvUrl, tvLatency)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = data[position]
            val active = item.index == activeIdx
            holder.tvName.text = if (active) "${item.name}  [当前使用]" else item.name
            holder.tvName.setTextColor(if (active) Color.parseColor("#4DA3FF") else Color.parseColor("#F2F5F8"))
            holder.tvUrl.text = item.url

            val ms = latencies[item.index]
            val (txt, color) = when {
                ms == null -> "未测速" to "#6E7B8F"
                ms == -1L -> "测速中…" to "#F5B942"
                ms < 0L -> "不可达" to "#F26464"
                ms < 200L -> "$ms ms" to "#3DD68C"
                else -> "$ms ms" to "#9AA6B8"
            }
            holder.tvLatency.text = txt
            holder.tvLatency.setTextColor(Color.parseColor(color))

            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener { onLongClick(item); true }
        }

        override fun getItemCount(): Int = data.size

        class VH(
            root: View,
            val tvName: TextView,
            val tvUrl: TextView,
            val tvLatency: TextView,
        ) : RecyclerView.ViewHolder(root)
    }

    companion object {
        private const val ARG_SERVER_ID = "server_id"
        private const val ARG_NAME = "name"

        fun newInstance(serverId: String, name: String): LinesFragment =
            LinesFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SERVER_ID, serverId)
                    putString(ARG_NAME, name)
                }
            }
    }
}
