package xyz.linplayer.tvlegacy.ui.collections

import android.app.AlertDialog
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects

class DownloadsFragment : BaseTvFragment() {

    private data class DownloadTask(
        val id: String,
        val itemId: String,
        val title: String,
        val status: String,
        val error: String?,
        val totalBytes: Long,
        val receivedBytes: Long,
        val progress: Float,
    )

    private var tvCount: TextView? = null
    private var tvEmpty: TextView? = null
    private var rvList: RecyclerView? = null
    private lateinit var adapter: DownloadAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_list_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.tvTitle).text = "下载"
        tvCount = view.findViewById(R.id.tvCount)
        tvEmpty = view.findViewById(R.id.tvEmpty)

        val actions = view.findViewById<LinearLayout>(R.id.layoutActions)
        actions.addView(makeActionButton("并发线程") { openThreadsDialog() })
        actions.addView(makeActionButton("清除已完成记录") { clearCompleted() })

        adapter = DownloadAdapter(
            onClick = { task -> onTaskClick(task) },
            onLongClick = { task -> openTaskMenu(task) },
        )
        rvList = view.findViewById<RecyclerView>(R.id.rvList).apply {
            layoutManager = LinearLayoutManager(requireContext())
            itemAnimator = null
            adapter = this@DownloadsFragment.adapter
        }

        startPolling()
    }

    private fun startPolling() {
        viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                refreshOnce()
                delay(2000)
            }
        }
    }

    private suspend fun refreshOnce() {
        val res = runCatching { appState.call("download.list") }.getOrNull() ?: return
        val tasks = res.arr().mapNotNull { it.obj() }.mapNotNull { o ->
            val id = o.str("id") ?: return@mapNotNull null
            val series = o.str("series_name")
            val sNo = o.long("season_number")
            val eNo = o.long("episode_number")
            val rawTitle = o.str("title") ?: ""
            val title = if (series != null) {
                val epTag = if (sNo != null && eNo != null) "S${sNo}E${eNo}" else null
                "$series · ${listOfNotNull(epTag, rawTitle.takeIf { it.isNotBlank() }).joinToString(" ")}"
            } else {
                rawTitle
            }
            DownloadTask(
                id = id,
                itemId = o.str("item_id") ?: "",
                title = title,
                status = o.str("status") ?: "queued",
                error = o.str("error"),
                totalBytes = o.long("total_bytes") ?: 0L,
                receivedBytes = o.long("received_bytes") ?: 0L,
                progress = (o.dbl("progress") ?: 0.0).toFloat(),
            )
        }
        val active = tasks.count { it.status != "completed" }
        val done = tasks.count { it.status == "completed" }
        tvCount?.text = "$active 进行中 · $done 已完成"
        tvEmpty?.visibility = if (tasks.isEmpty()) View.VISIBLE else View.GONE
        tvEmpty?.text = "下载队列为空，可在详情页中添加离线下载任务"
        adapter.submit(tasks)
    }

    private fun onTaskClick(task: DownloadTask) {
        if (task.status == "completed") {
            host?.openPlayer(TvRoute.Player(task.id, task.title, download = true))
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val cmd = when (task.status) {
                "paused", "failed", "canceled" -> "download.resume"
                else -> "download.pause"
            }
            runCatching { appState.call(cmd, JsonObject(mapOf("id" to JsonPrimitive(task.id)))) }
                .onFailure { appState.report(it) }
            refreshOnce()
        }
    }

    private fun openTaskMenu(task: DownloadTask) {
        val primaryLabel = when (task.status) {
            "completed" -> "离线播放"
            "paused", "failed", "canceled" -> "继续下载"
            else -> "暂停下载"
        }
        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle(task.title)
            .setItems(arrayOf(primaryLabel, "删除任务")) { _, which ->
                if (which == 0) {
                    onTaskClick(task)
                } else {
                    confirmRemove(task)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmRemove(task: DownloadTask) {
        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle("删除「${task.title}」？")
            .setMessage("任务与已下载的本地文件将一并删除，此操作无法撤销。")
            .setPositiveButton("删除") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching { appState.call("download.remove", JsonObject(mapOf("id" to JsonPrimitive(task.id)))) }
                        .onSuccess {
                            appState.toast("已删除", ToastKind.Ok)
                            refreshOnce()
                        }
                        .onFailure { appState.report(it) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openThreadsDialog() {
        viewLifecycleOwner.lifecycleScope.launch {
            val cur = (runCatching { appState.call("download.setThreads") }.getOrNull().obj().long("threads") ?: 2L).toInt()
            val opts = arrayOf("1 线程", "2 线程", "3 线程", "4 线程")
            AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
                .setTitle("下载并发线程数")
                .setSingleChoiceItems(opts, (cur - 1).coerceIn(0, 3)) { d, which ->
                    val n = which + 1
                    d.dismiss()
                    viewLifecycleOwner.lifecycleScope.launch {
                        runCatching { appState.call("download.setThreads", JsonObject(mapOf("threads" to JsonPrimitive(n)))) }
                            .onSuccess { appState.toast("已设为 $n 线程", ToastKind.Ok) }
                            .onFailure { appState.report(it) }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun clearCompleted() {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("download.clearCompleted") }
                .onSuccess {
                    appState.toast("已清除已完成记录（文件保留）", ToastKind.Ok)
                    refreshOnce()
                }
                .onFailure { appState.report(it) }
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

    override fun onDestroyView() {
        tvCount = null
        tvEmpty = null
        rvList = null
        super.onDestroyView()
    }

    private class DownloadAdapter(
        private val onClick: (DownloadTask) -> Unit,
        private val onLongClick: (DownloadTask) -> Unit,
    ) : RecyclerView.Adapter<DownloadAdapter.VH>() {

        private var items: List<DownloadTask> = emptyList()

        fun submit(list: List<DownloadTask>) {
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
            val tvDetail = TextView(ctx).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 12f
                maxLines = 1
                setPadding(0, 4, 0, 0)
            }
            left.addView(tvTitle)
            left.addView(tvDetail)
            val tvState = TextView(ctx).apply {
                textSize = 14f
                setPadding(16, 0, 0, 0)
            }
            row.addView(left)
            row.addView(tvState)
            FocusEffects.bind(row, scale = 1.02f)
            return VH(row, tvTitle, tvDetail, tvState)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val tk = items[position]
            holder.tvTitle.text = tk.title
            val detail = when (tk.status) {
                "downloading" -> "${fmtSize(tk.receivedBytes)} / ${fmtSize(tk.totalBytes)}"
                "paused" -> "已暂停 · ${fmtSize(tk.receivedBytes)} / ${fmtSize(tk.totalBytes)}"
                "queued" -> "排队中"
                "failed" -> "失败 · ${tk.error ?: "未知原因"}"
                "canceled" -> "已取消"
                else -> fmtSize(tk.totalBytes)
            }
            holder.tvDetail.text = detail
            val (stateTxt, color) = when (tk.status) {
                "completed" -> "离线播放" to "#3DD68C"
                "failed" -> "重试" to "#F26464"
                "paused", "queued", "canceled" -> "${(tk.progress * 100).toInt()}%" to "#9AA6B8"
                else -> "${(tk.progress * 100).toInt()}%" to "#D9AE5F"
            }
            holder.tvState.text = stateTxt
            holder.tvState.setTextColor(Color.parseColor(color))
            holder.itemView.setOnClickListener { onClick(tk) }
            holder.itemView.setOnLongClickListener { onLongClick(tk); true }
        }

        private fun fmtSize(bytes: Long): String {
            if (bytes <= 0L) return "0 MB"
            val gb = bytes / (1024.0 * 1024.0 * 1024.0)
            return if (gb >= 1.0) "%.1f GB".format(gb) else "%.0f MB".format(bytes / (1024.0 * 1024.0))
        }

        override fun getItemCount(): Int = items.size

        class VH(
            root: View,
            val tvTitle: TextView,
            val tvDetail: TextView,
            val tvState: TextView,
        ) : RecyclerView.ViewHolder(root)
    }

    companion object {
        fun newInstance(): DownloadsFragment = DownloadsFragment()
    }
}
