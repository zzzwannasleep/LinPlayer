package xyz.linplayer.tvlegacy.ui.local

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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects

class UnmatchedFragment : BaseTvFragment() {

    private data class UnmatchedItem(
        val fileId: String,
        val fileName: String,
        val relPath: String,
        val sizeBytes: Long?,
    )

    private val serverId: String get() = arguments?.getString(ARG_SERVER_ID).orEmpty()

    private var tvCount: TextView? = null
    private var tvEmpty: TextView? = null
    private var rvList: RecyclerView? = null
    private lateinit var adapter: UnmatchedAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_list_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.tvTitle).text = "未识别文件"
        tvCount = view.findViewById(R.id.tvCount)
        tvEmpty = view.findViewById(R.id.tvEmpty)
        view.findViewById<TextView>(R.id.tvSub).apply {
            visibility = View.VISIBLE
            text = "按确认键通过 TMDB 手动重新匹配元数据"
        }

        val actions = view.findViewById<LinearLayout>(R.id.layoutActions)
        val btnRefresh = Button(requireContext(), null, 0, R.style.TvButton).apply {
            text = "刷新"
            FocusEffects.bind(this)
            setOnClickListener { loadUnmatched() }
        }
        actions.addView(btnRefresh)

        adapter = UnmatchedAdapter { item -> startRematch(item) }
        rvList = view.findViewById<RecyclerView>(R.id.rvList).apply {
            layoutManager = LinearLayoutManager(requireContext())
            itemAnimator = null
            adapter = this@UnmatchedFragment.adapter
        }

        loadUnmatched()
    }

    private fun loadUnmatched() {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "localmedia.unmatched",
                    jsonObj("server_id" to serverId, "start" to 0, "limit" to 200),
                )
            }.onSuccess { res ->
                val list = res.obj()?.get("items").arr().mapNotNull { it.obj() }.mapNotNull { o ->
                    val fid = o.str("file_id") ?: return@mapNotNull null
                    UnmatchedItem(
                        fileId = fid,
                        fileName = o.str("file_name") ?: fid,
                        relPath = o.str("rel_path") ?: "",
                        sizeBytes = o.long("size_bytes"),
                    )
                }
                tvCount?.text = "${list.size} 项"
                tvEmpty?.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                tvEmpty?.text = "当前媒体源中的所有视频均已匹配完成"
                adapter.submit(list)
            }.onFailure { e ->
                tvEmpty?.visibility = View.VISIBLE
                tvEmpty?.text = "读取未识别列表失败：${e.message}"
                adapter.submit(emptyList())
            }
        }
    }

    private fun startRematch(item: UnmatchedItem) {
        val cleaned = cleanTitle(item.fileName)
        searchTmdbCandidates(item, cleaned)
    }

    private fun searchTmdbCandidates(item: UnmatchedItem, query: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val cands = runCatching {
                appState.call("localmedia.searchMatch", jsonObj("query" to query, "media_type" to "all"))
            }.getOrNull().obj()?.get("candidates").arr().mapNotNull { it.obj() }.take(6)

            if (cands.isEmpty()) {
                openManualSearchDialog(item, query, "未找到「$query」的候选，请输入更准确的片名：")
                return@launch
            }

            val labels = cands.map { c ->
                val title = c.str("title") ?: c.str("original_title") ?: ""
                val year = c.long("year")?.takeIf { it > 0 }?.let { " ($it)" } ?: ""
                val kind = if (c.str("media_type") == "tv") "[剧集] " else "[电影] "
                "$kind$title$year"
            }.toTypedArray()

            AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
                .setTitle("为「${item.fileName}」选择匹配")
                .setItems(labels) { _, which ->
                    val c = cands[which]
                    val tmdbId = c.long("tmdb_id") ?: return@setItems
                    val mt = c.str("media_type") ?: "movie"
                    applyMatch(item, mt, tmdbId, c.str("title") ?: "")
                }
                .setNeutralButton("手动搜片名") { _, _ ->
                    openManualSearchDialog(item, query, "输入 TMDB 搜索关键词：")
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun openManualSearchDialog(item: UnmatchedItem, initial: String, hintMsg: String) {
        val ctx = requireContext()
        val et = EditText(ctx).apply {
            setText(initial)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        AlertDialog.Builder(ctx, R.style.TvDialogTheme)
            .setTitle("手动搜索 TMDB")
            .setMessage(hintMsg)
            .setView(et)
            .setPositiveButton("搜索") { _, _ ->
                val q = et.text.toString().trim()
                if (q.isNotBlank()) searchTmdbCandidates(item, q)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyMatch(item: UnmatchedItem, mediaType: String, tmdbId: Long, title: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val payload = JsonObject(
                mapOf(
                    "server_id" to JsonPrimitive(serverId),
                    "file_ids" to JsonArray(listOf(JsonPrimitive(item.fileId))),
                    "media_type" to JsonPrimitive(mediaType),
                    "tmdb_id" to JsonPrimitive(tmdbId),
                ),
            )
            runCatching { appState.call("localmedia.applyMatch", payload) }
                .onSuccess {
                    appState.toast("已匹配为「$title」", ToastKind.Ok)
                    loadUnmatched()
                }
                .onFailure { appState.report(it) }
        }
    }

    private fun cleanTitle(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("""\.[a-zA-Z0-9]{2,4}$"""), "")
        s = s.replace(Regex("""\[[^\]]*]|【[^】]*】|\([^)]*\)"""), " ")
        s = s.replace(Regex("""(?i)\bS\d{1,2}E\d{1,3}\b.*$"""), "")
        s = s.replace(Regex("""(?i)\b(2160p|1080p|720p|4K|UHD|HDR|BluRay|WEB-?DL|x264|x265|HEVC)\b.*$"""), "")
        s = s.replace(Regex("""[._]+"""), " ")
        return s.replace(Regex("""\s+"""), " ").trim().ifBlank { raw.trim() }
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
        tvCount = null
        tvEmpty = null
        rvList = null
        super.onDestroyView()
    }

    private class UnmatchedAdapter(
        private val onClick: (UnmatchedItem) -> Unit,
    ) : RecyclerView.Adapter<UnmatchedAdapter.VH>() {

        private var items: List<UnmatchedItem> = emptyList()

        fun submit(list: List<UnmatchedItem>) {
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
            val left = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvName = TextView(ctx).apply {
                setTextColor(Color.parseColor("#F2F5F8"))
                textSize = 14f
                maxLines = 2
            }
            val tvPath = TextView(ctx).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 12f
                maxLines = 1
                setPadding(0, 4, 0, 0)
            }
            left.addView(tvName)
            left.addView(tvPath)
            val tvAction = TextView(ctx).apply {
                text = "重新识别"
                setTextColor(Color.parseColor("#4DA3FF"))
                textSize = 13f
                setPadding(16, 0, 0, 0)
            }
            row.addView(left)
            row.addView(tvAction)
            FocusEffects.bind(row, scale = 1.02f)
            return VH(row, tvName, tvPath)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvName.text = item.fileName
            val sizeText = item.sizeBytes?.takeIf { it > 0 }?.let {
                val gb = it / (1024.0 * 1024.0 * 1024.0)
                if (gb >= 1.0) "%.1f GB".format(gb) else "%.0f MB".format(it / (1024.0 * 1024.0))
            }
            holder.tvPath.text = listOfNotNull(item.relPath.takeIf { it.isNotBlank() }, sizeText).joinToString(" · ")
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(root: View, val tvName: TextView, val tvPath: TextView) : RecyclerView.ViewHolder(root)
    }

    companion object {
        private const val ARG_SERVER_ID = "server_id"

        fun newInstance(serverId: String): UnmatchedFragment =
            UnmatchedFragment().apply {
                arguments = Bundle().apply { putString(ARG_SERVER_ID, serverId) }
            }
    }
}
