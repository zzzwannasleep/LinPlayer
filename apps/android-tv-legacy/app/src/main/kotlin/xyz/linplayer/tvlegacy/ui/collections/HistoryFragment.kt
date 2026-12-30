package xyz.linplayer.tvlegacy.ui.collections

import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryFragment : BaseTvFragment() {

    private data class HistoryEntry(
        val title: String,
        val sub: String,
        val progressText: String,
        val isSource: Boolean,
        val itemId: String,
        val itemType: String,
        val serverId: String,
        val removed: Boolean = false,
        val lineId: String? = null,
        val episodeId: String? = null,
        val resumeSecs: Double = 0.0,
    )

    private var tvCount: TextView? = null
    private var tvEmpty: TextView? = null
    private var rvList: RecyclerView? = null
    private var btnScope: Button? = null
    private lateinit var adapter: HistoryAdapter
    private var onlyCurrent: Boolean = true
    private val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_list_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.tvTitle).text = "观看历史"
        tvCount = view.findViewById(R.id.tvCount)
        tvEmpty = view.findViewById(R.id.tvEmpty)

        val actions = view.findViewById<LinearLayout>(R.id.layoutActions)
        btnScope = makeActionButton("范围：当前服务器") {
            onlyCurrent = !onlyCurrent
            btnScope?.text = if (onlyCurrent) "范围：当前服务器" else "范围：全部服务器"
            loadHistory()
        }
        val btnRestore = makeActionButton("跨服扫描恢复") { scanRestore() }
        actions.addView(btnScope)
        actions.addView(btnRestore)

        adapter = HistoryAdapter { entry -> openHistoryEntry(entry) }
        rvList = view.findViewById<RecyclerView>(R.id.rvList).apply {
            layoutManager = LinearLayoutManager(requireContext())
            itemAnimator = null
            adapter = this@HistoryFragment.adapter
        }

        loadHistory()
    }

    private fun loadHistory() {
        viewLifecycleOwner.lifecycleScope.launch {
            val entries = mutableListOf<HistoryEntry>()

            // Source history
            val srcRows = runCatching { appState.call("source.history") }.getOrNull().arr().mapNotNull { it.obj() }
            srcRows.take(30).forEach { c ->
                val ref = c["ref"].obj() ?: return@forEach
                val item = ref["item"].obj() ?: return@forEach
                val sid = c.str("server_id") ?: ""
                val removed = c.bool("removed")
                val pos = c.dbl("position_secs") ?: 0.0
                val epName = ref.str("episodeName").orEmpty()
                entries += HistoryEntry(
                    title = listOfNotNull(item.str("title"), epName.takeIf { it.isNotBlank() }).joinToString(" · "),
                    sub = if (removed) "数据源（已移除）" else "数据源",
                    progressText = if (pos > 0) formatClock(pos) else "继续播放",
                    isSource = true,
                    itemId = item.str("id") ?: "",
                    itemType = "Source",
                    serverId = sid,
                    removed = removed,
                    lineId = ref.str("lineId"),
                    episodeId = ref.str("episodeId"),
                    resumeSecs = pos,
                )
            }

            // Emby / local global watch history
            val embyRows = runCatching {
                appState.call(
                    "emby.watchHistoryList",
                    JsonObject(mapOf("current_only" to JsonPrimitive(onlyCurrent))),
                )
            }.getOrNull().arr().mapNotNull { it.obj() }
                .sortedByDescending { it.long("last_played_at") ?: 0L }

            embyRows.take(200).forEach { rec ->
                val series = rec.str("series_title").orEmpty()
                val title = rec.str("title").orEmpty()
                val sNo = rec.long("season_number")
                val eNo = rec.long("episode_number")
                val display = buildString {
                    if (series.isNotEmpty()) append(series).append(" · ")
                    if (sNo != null && eNo != null) append("S${sNo}E${eNo} ")
                    append(title)
                }.trim().ifEmpty { title }

                val pos = (rec.long("last_position_ticks") ?: 0L) / 1e7
                val run = (rec.long("run_time_ticks") ?: 0L) / 1e7
                val right = when {
                    rec.bool("played") -> "已看完"
                    run > 0 -> "${formatClock(pos)} / ${formatClock(run)}"
                    else -> formatClock(pos)
                }
                val whenMs = rec.long("last_played_at") ?: 0L
                val dateStr = if (whenMs > 0) dateFmt.format(Date(whenMs)) else ""
                val serverName = rec.str("server_name")?.takeIf { it.isNotBlank() }
                val sub = listOfNotNull(
                    serverName?.let { if (rec.bool("removed")) "$it（已移除）" else it },
                    dateStr.takeIf { it.isNotEmpty() },
                ).joinToString(" · ")
                val scopeKey = rec.str("scope_key") ?: ""
                val sid = scopeKey.substringBeforeLast(':', "")

                entries += HistoryEntry(
                    title = display,
                    sub = sub,
                    progressText = right,
                    isSource = false,
                    itemId = rec.str("last_emby_item_id") ?: "",
                    itemType = if (series.isEmpty()) "Movie" else "Episode",
                    serverId = sid,
                )
            }

            tvCount?.text = "${entries.size} 条"
            tvEmpty?.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
            tvEmpty?.text = "还没有观看记录，看过的影片会自动记录在本机"
            adapter.submit(entries)
        }
    }

    private fun openHistoryEntry(entry: HistoryEntry) {
        if (entry.isSource) {
            if (entry.removed) {
                appState.toast("这个来源已经移除了")
            } else {
                host?.navigate(
                    TvRoute.SourceDetail(
                        serverId = entry.serverId,
                        itemId = entry.itemId,
                        autoLine = entry.lineId,
                        autoEp = entry.episodeId,
                        autoPos = entry.resumeSecs,
                    ),
                )
            }
            return
        }
        if (entry.itemId.isBlank()) {
            appState.toast("这条记录暂无当前服务器条目，请先点击「跨服扫描恢复」")
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            if (entry.serverId.isNotBlank() && appState.session.value?.server != entry.serverId) {
                val ok = runCatching {
                    appState.call("account.setActiveServer", JsonObject(mapOf("server_id" to JsonPrimitive(entry.serverId))))
                    appState.refreshSession()
                }.isSuccess
                if (!ok) {
                    appState.toast("切换服务器失败", ToastKind.Error)
                    return@launch
                }
            }
            host?.navigate(TvRoute.Detail(entry.itemId, entry.itemType))
        }
    }

    private fun scanRestore() {
        appState.toast("正在扫描并恢复跨服观看记录…")
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "emby.watchHistoryScanRestore",
                    JsonObject(mapOf("offset" to JsonPrimitive(0), "limit" to JsonPrimitive(20))),
                )
            }.onSuccess { res ->
                val obj = res.obj()
                val autoRestored = obj.long("auto_restored") ?: 0L
                val scanned = obj.long("scanned") ?: 0L
                appState.toast("扫描 $scanned 条，自动恢复 $autoRestored 条", ToastKind.Ok)
                loadHistory()
            }.onFailure { appState.report(it) }
        }
    }

    private fun formatClock(secs: Double): String {
        val s = secs.toInt().coerceAtLeast(0)
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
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

    override fun onDestroyView() {
        tvCount = null
        tvEmpty = null
        rvList = null
        btnScope = null
        super.onDestroyView()
    }

    private class HistoryAdapter(
        private val onClick: (HistoryEntry) -> Unit,
    ) : RecyclerView.Adapter<HistoryAdapter.VH>() {

        private var items: List<HistoryEntry> = emptyList()

        fun submit(list: List<HistoryEntry>) {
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
            val tvTitle = TextView(ctx).apply {
                setTextColor(Color.parseColor("#F2F5F8"))
                textSize = 15f
                maxLines = 1
            }
            val tvSub = TextView(ctx).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 12f
                maxLines = 1
                setPadding(0, 4, 0, 0)
            }
            left.addView(tvTitle)
            left.addView(tvSub)
            val tvProgress = TextView(ctx).apply {
                setTextColor(Color.parseColor("#D9AE5F"))
                textSize = 13f
                setPadding(16, 0, 0, 0)
            }
            row.addView(left)
            row.addView(tvProgress)
            FocusEffects.bind(row, scale = 1.02f)
            return VH(row, tvTitle, tvSub, tvProgress)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.title
            holder.tvSub.text = item.sub
            holder.tvProgress.text = item.progressText
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(
            root: View,
            val tvTitle: TextView,
            val tvSub: TextView,
            val tvProgress: TextView,
        ) : RecyclerView.ViewHolder(root)
    }

    companion object {
        fun newInstance(): HistoryFragment = HistoryFragment()
    }
}
