package xyz.linplayer.tvlegacy.player

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.AppState
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.data.strList

data class OnlineSubContext(
    val query: String,
    val aliases: List<String> = emptyList(),
    val fileName: String = "",
    val localPath: String = "",
    val tmdbId: String = "",
    val imdbId: String = "",
    val isMovie: Boolean = true,
    val season: Int = 0,
    val episode: Int = 0,
    val durationMs: Long = 0L,
    val sessionId: String = "tv-legacy-sub",
) {
    val isLocal: Boolean get() = localPath.isNotBlank()
}

private data class SubHit(
    val id: String,
    val source: String,
    val title: String,
    val heading: String,
    val summary: String,
    val langTags: List<String>,
    val ext: String,
    val action: String,
) {
    val displayTitle: String get() = heading.ifBlank { title }.ifBlank { id }
}

private data class SubChallenge(
    val challengeId: String,
    val source: String,
    val kind: String,
    val title: String,
    val hint: String,
    val imageDataUri: String,
    val inputPlaceholder: String,
    val fallbackUrl: String,
    val canRefresh: Boolean,
)

/**
 * 原生深色 TV 在线字幕搜索与合规验证弹窗（接入核心层 6 大字幕源）。
 *
 * 使用 Go Core 命令：`subtitles.search`、`subtitles.expand`、`subtitles.download`、
 * `subtitles.beginVerify`、`subtitles.verifyChallenge`。
 */
class OnlineSubtitlesDialog(
    private val context: Context,
    private val appState: AppState,
    private val scope: CoroutineScope,
    private val media: OnlineSubContext,
    private val supportsSecondary: Boolean,
    private val onMount: (localPath: String, title: String, ext: String, secondary: Boolean) -> Unit,
) {
    private val sources = listOf(
        "all" to "聚合",
        "xunlei" to "迅雷",
        "assrt" to "伪射手",
        "opensubtitles" to "OpenSubtitles",
        "subhd" to "SubHD",
        "zimuku" to "字幕库",
        "shooter" to "射手哈希",
    ).filter { it.first != "shooter" || media.isLocal }

    private var selectedSource = "all"
    private var hits: List<SubHit> = emptyList()
    private var expandedHits: List<SubHit> = emptyList()
    private var expandedTitle: String? = null
    private var activeJob: Job? = null

    private lateinit var dialog: Dialog
    private lateinit var tvTitle: TextView
    private lateinit var etQuery: EditText
    private lateinit var btnSearch: Button
    private lateinit var sourceRow: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var rvResults: RecyclerView
    private lateinit var adapter: HitAdapter

    fun show() {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_online_subs, null)
        tvTitle = view.findViewById(R.id.tvOnlineSubTitle)
        etQuery = view.findViewById(R.id.etOnlineSubQuery)
        btnSearch = view.findViewById(R.id.btnOnlineSubSearch)
        sourceRow = view.findViewById(R.id.llOnlineSubSources)
        tvStatus = view.findViewById(R.id.tvOnlineSubStatus)
        rvResults = view.findViewById(R.id.rvOnlineSubResults)

        etQuery.setText(media.query)
        etQuery.setOnEditorActionListener { _, _, _ ->
            runSearch(selectedSource, etQuery.text.toString())
            true
        }
        btnSearch.setOnClickListener { runSearch(selectedSource, etQuery.text.toString()) }

        buildSourceChips()

        adapter = HitAdapter { hit -> onHitClick(hit) }
        rvResults.layoutManager = LinearLayoutManager(context)
        rvResults.adapter = adapter

        dialog = Dialog(context, R.style.TvDialogTheme).apply {
            setContentView(view)
            setOnDismissListener { activeJob?.cancel() }
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && expandedTitle != null) {
                    expandedTitle = null
                    expandedHits = emptyList()
                    refreshList()
                    true
                } else {
                    false
                }
            }
            window?.setLayout(
                (context.resources.displayMetrics.widthPixels * 0.78f).toInt(),
                (context.resources.displayMetrics.heightPixels * 0.82f).toInt(),
            )
            window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
        }
        dialog.show()
        btnSearch.requestFocus()
        if (media.query.isNotBlank()) {
            runSearch(selectedSource, media.query)
        }
    }

    private fun buildSourceChips() {
        sourceRow.removeAllViews()
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = 8 }
        sources.forEach { (id, label) ->
            val btn = Button(context, null, 0, R.style.TvButton).apply {
                text = label
                minWidth = 0
                minimumWidth = 0
                setPadding(20, 6, 20, 6)
                isSelected = (id == selectedSource)
                setTextColor(if (id == selectedSource) Color.parseColor("#4DA3FF") else Color.parseColor("#F2F5F8"))
                setOnClickListener {
                    selectedSource = id
                    buildSourceChips()
                    runSearch(id, etQuery.text.toString())
                }
            }
            sourceRow.addView(btn, lp)
        }
    }

    private fun refreshList() {
        val list = if (expandedTitle != null) expandedHits else hits
        tvTitle.text = expandedTitle ?: "在线字幕"
        adapter.submit(list, selectedSource == "all")
    }

    private fun runSearch(source: String, rawQuery: String) {
        val q = rawQuery.trim()
        if (q.isEmpty() && source != "shooter") {
            tvStatus.text = "请输入片名或关键词"
            return
        }
        activeJob?.cancel()
        expandedTitle = null
        expandedHits = emptyList()
        tvStatus.text = "正在搜索 ${sourceLabel(source)}…"
        activeJob = scope.launch {
            runCatching {
                val payload = JsonObject(
                    buildMap<String, JsonElement> {
                        put("source", JsonPrimitive(source))
                        put("query", JsonPrimitive(q))
                        if (media.aliases.isNotEmpty()) {
                            put("aliases", JsonArray(media.aliases.map { JsonPrimitive(it) }))
                        }
                        if (media.fileName.isNotBlank()) put("file_name", JsonPrimitive(media.fileName))
                        if (media.localPath.isNotBlank()) put("local_path", JsonPrimitive(media.localPath))
                        if (media.tmdbId.isNotBlank()) put("tmdb_id", JsonPrimitive(media.tmdbId))
                        if (media.imdbId.isNotBlank()) put("imdb_id", JsonPrimitive(media.imdbId))
                        put("is_movie", JsonPrimitive(media.isMovie))
                        if (media.season > 0) put("season", JsonPrimitive(media.season))
                        if (media.episode > 0) put("episode", JsonPrimitive(media.episode))
                        if (media.durationMs > 0L) put("duration_ms", JsonPrimitive(media.durationMs))
                        put("session_id", JsonPrimitive(media.sessionId))
                    }
                )
                appState.call("subtitles.search", payload)
            }.onSuccess { el ->
                val o = el.obj()
                val challenge = parseChallenge(o?.get("challenge").obj())
                val msg = o.str("message").orEmpty()
                if (challenge != null) {
                    tvStatus.text = msg.ifBlank { "需要完成人机验证后继续搜索" }
                    showChallengeDialog(challenge) { runSearch(source, q) }
                } else {
                    hits = o?.get("hits").arr().mapNotNull { parseHit(it.obj()) }
                    tvStatus.text = when {
                        hits.isEmpty() -> msg.ifBlank { "未找到匹配字幕，可换关键词或切换来源" }
                        msg.isNotBlank() -> msg
                        else -> "找到 ${hits.size} 条字幕"
                    }
                    refreshList()
                }
            }.onFailure { err ->
                tvStatus.text = (err as? CoreException)?.advice ?: err.message ?: "搜索失败"
            }
        }
    }

    private fun onHitClick(hit: SubHit) {
        if (hit.action == "expand") {
            runExpand(hit)
            return
        }
        if (!supportsSecondary) {
            runDownload(hit, secondary = false)
            return
        }
        AlertDialog.Builder(context, R.style.TvDialogTheme)
            .setTitle("选择挂载方式")
            .setMessage(hit.displayTitle)
            .setPositiveButton("加载为主字幕") { d, _ ->
                d.dismiss()
                runDownload(hit, secondary = false)
            }
            .setNeutralButton("加载为副字幕") { d, _ ->
                d.dismiss()
                runDownload(hit, secondary = true)
            }
            .setNegativeButton("取消") { d, _ -> d.dismiss() }
            .show()
    }

    private fun runExpand(hit: SubHit) {
        activeJob?.cancel()
        tvStatus.text = "正在展开「${hit.displayTitle}」…"
        activeJob = scope.launch {
            runCatching {
                appState.call(
                    "subtitles.expand",
                    JsonObject(
                        mapOf(
                            "source" to JsonPrimitive(hit.source),
                            "hit_id" to JsonPrimitive(hit.id),
                            "session_id" to JsonPrimitive(media.sessionId),
                        )
                    ),
                )
            }.onSuccess { el ->
                val o = el.obj()
                val challenge = parseChallenge(o?.get("challenge").obj())
                val msg = o.str("message").orEmpty()
                if (challenge != null) {
                    tvStatus.text = msg.ifBlank { "需要完成人机验证后继续展开" }
                    showChallengeDialog(challenge) { runExpand(hit) }
                } else {
                    val list = o?.get("hits").arr().mapNotNull { parseHit(it.obj()) }
                    if (list.isNotEmpty()) {
                        expandedTitle = hit.displayTitle
                        expandedHits = list
                        tvStatus.text = msg.ifBlank { "共 ${list.size} 个字幕文件（按返回键返回列表）" }
                        refreshList()
                    } else {
                        tvStatus.text = msg.ifBlank { "该条目下暂无可加载文件" }
                    }
                }
            }.onFailure { err ->
                tvStatus.text = (err as? CoreException)?.advice ?: err.message ?: "展开失败"
            }
        }
    }

    private fun runDownload(hit: SubHit, secondary: Boolean) {
        activeJob?.cancel()
        tvStatus.text = "正在下载「${hit.displayTitle}」…"
        activeJob = scope.launch {
            runCatching {
                appState.call(
                    "subtitles.download",
                    JsonObject(
                        mapOf(
                            "source" to JsonPrimitive(hit.source),
                            "hit_id" to JsonPrimitive(hit.id),
                            "session_id" to JsonPrimitive(media.sessionId),
                        )
                    ),
                )
            }.onSuccess { el ->
                val o = el.obj()
                val challenge = parseChallenge(o?.get("challenge").obj())
                val localPath = o.str("local_path").orEmpty()
                val archiveFiles = o?.get("archive_files").arr().mapNotNull { parseHit(it.obj()) }
                val msg = o.str("message").orEmpty()
                when {
                    challenge != null -> {
                        tvStatus.text = msg.ifBlank { "需要完成人机验证后下载" }
                        showChallengeDialog(challenge) { runDownload(hit, secondary) }
                    }
                    localPath.isNotBlank() -> {
                        val title = o.str("title").orEmpty().ifBlank { hit.displayTitle }
                        val ext = o.str("ext").orEmpty().ifBlank { hit.ext }
                        dialog.dismiss()
                        onMount(localPath, title, ext, secondary)
                    }
                    archiveFiles.isNotEmpty() -> {
                        expandedTitle = "${hit.displayTitle} · 压缩包"
                        expandedHits = archiveFiles
                        tvStatus.text = msg.ifBlank { "请选择压缩包内的字幕文件" }
                        refreshList()
                    }
                    else -> tvStatus.text = msg.ifBlank { "下载失败，未返回字幕文件" }
                }
            }.onFailure { err ->
                tvStatus.text = (err as? CoreException)?.advice ?: err.message ?: "下载失败"
            }
        }
    }

    private fun showChallengeDialog(initial: SubChallenge, onRetry: () -> Unit) {
        var cur = initial
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 16)
        }
        val tvHint = TextView(context).apply {
            text = cur.hint.ifBlank { "请完成人机验证后继续" }
            setTextColor(Color.parseColor("#9AA6B8"))
            textSize = 14f
        }
        val ivImg = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.WHITE)
            setPadding(12, 12, 12, 12)
        }
        val etCode = EditText(context).apply {
            hint = cur.inputPlaceholder
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#6E7B8F"))
            isSingleLine = true
        }
        val tvErr = TextView(context).apply {
            setTextColor(Color.parseColor("#F26464"))
            textSize = 12f
        }

        fun bindChallenge(c: SubChallenge) {
            cur = c
            tvHint.text = c.hint.ifBlank { "请完成人机验证" }
            etCode.hint = c.inputPlaceholder
            etCode.setText("")
            val raw = c.imageDataUri.substringAfter("base64,", c.imageDataUri).trim()
            val bmp = runCatching {
                val bytes = Base64.decode(raw, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
            if (bmp != null) {
                ivImg.visibility = View.VISIBLE
                ivImg.setImageBitmap(bmp)
            } else {
                ivImg.visibility = View.GONE
            }
        }

        container.addView(tvHint)
        container.addView(
            ivImg,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 240).apply { topMargin = 16 },
        )
        container.addView(
            etCode,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = 16
            },
        )
        container.addView(tvErr)
        bindChallenge(initial)

        val dlg = AlertDialog.Builder(context, R.style.TvDialogTheme)
            .setTitle(cur.title)
            .setView(container)
            .setPositiveButton("提交验证", null)
            .setNegativeButton("取消") { d, _ -> d.dismiss() }
            .apply {
                if (cur.canRefresh) setNeutralButton("换一张", null)
            }
            .create()

        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val code = etCode.text.toString().trim()
                if (cur.kind != "wechat_qr_code" && code.isEmpty()) {
                    tvErr.text = "请输入验证码"
                    return@setOnClickListener
                }
                tvErr.text = "正在提交…"
                scope.launch {
                    runCatching {
                        appState.call(
                            "subtitles.verifyChallenge",
                            JsonObject(
                                mapOf(
                                    "challenge_id" to JsonPrimitive(cur.challengeId),
                                    "code" to JsonPrimitive(code),
                                )
                            ),
                        )
                    }.onSuccess { el ->
                        val o = el.obj()
                        if (o.bool("ok")) {
                            dlg.dismiss()
                            val lp = o.str("local_path").orEmpty()
                            if (lp.isNotBlank()) {
                                dialog.dismiss()
                                onMount(lp, o.str("title").orEmpty().ifBlank { "在线字幕" }, o.str("ext").orEmpty(), false)
                            } else {
                                onRetry()
                            }
                        } else {
                            tvErr.text = o.str("message").orEmpty().ifBlank { "验证失败，请重试" }
                            parseChallenge(o?.get("challenge").obj())?.let(::bindChallenge)
                        }
                    }.onFailure { err ->
                        tvErr.text = (err as? CoreException)?.advice ?: err.message ?: "提交失败"
                    }
                }
            }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                tvErr.text = "正在刷新…"
                scope.launch {
                    runCatching {
                        appState.call(
                            "subtitles.beginVerify",
                            JsonObject(
                                mapOf(
                                    "source" to JsonPrimitive(cur.source),
                                    "refresh" to JsonPrimitive(true),
                                )
                            ),
                        )
                    }.onSuccess { el ->
                        val o = el.obj()
                        if (o.bool("verified")) {
                            dlg.dismiss()
                            onRetry()
                        } else {
                            parseChallenge(o?.get("challenge").obj())?.let {
                                bindChallenge(it)
                                tvErr.text = ""
                            }
                        }
                    }.onFailure { err ->
                        tvErr.text = (err as? CoreException)?.advice ?: err.message ?: "刷新失败"
                    }
                }
            }
        }
        dlg.show()
    }

    private fun parseHit(o: JsonObject?): SubHit? {
        if (o == null) return null
        val id = o.str("id").orEmpty()
        if (id.isBlank()) return null
        return SubHit(
            id = id,
            source = o.str("source").orEmpty(),
            title = o.str("title").orEmpty(),
            heading = o.str("heading").orEmpty(),
            summary = o.str("summary").orEmpty(),
            langTags = o.strList("lang_tags"),
            ext = o.str("ext").orEmpty(),
            action = o.str("action")?.ifBlank { "download" } ?: "download",
        )
    }

    private fun parseChallenge(o: JsonObject?): SubChallenge? {
        if (o == null) return null
        val id = o.str("challenge_id").orEmpty()
        if (id.isBlank()) return null
        return SubChallenge(
            challengeId = id,
            source = o.str("source").orEmpty(),
            kind = o.str("kind").orEmpty(),
            title = o.str("title")?.ifBlank { "人机验证" } ?: "人机验证",
            hint = o.str("hint").orEmpty(),
            imageDataUri = o.str("image_data_uri").orEmpty(),
            inputPlaceholder = o.str("input_placeholder")?.ifBlank { "请输入验证码" } ?: "请输入验证码",
            fallbackUrl = o.str("fallback_url").orEmpty(),
            canRefresh = o.bool("can_refresh"),
        )
    }

    private fun sourceLabel(id: String): String =
        sources.firstOrNull { it.first == id }?.second ?: id

    private inner class HitAdapter(
        private val onClick: (SubHit) -> Unit,
    ) : RecyclerView.Adapter<HitAdapter.Holder>() {
        private var items: List<SubHit> = emptyList()
        private var showSource = false

        fun submit(list: List<SubHit>, showSourcePrefix: Boolean) {
            items = list
            showSource = showSourcePrefix
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val row = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 14, 24, 14)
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
                textSize = 15f
                maxLines = 1
            }
            val sub = TextView(parent.context).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 12f
                maxLines = 1
            }
            row.addView(title)
            row.addView(sub)
            return Holder(row, title, sub)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val badge = if (item.action == "expand") "[展开] " else if (item.ext.isNotBlank()) "[${item.ext.uppercase()}] " else ""
            holder.title.text = "$badge${item.displayTitle}"
            val meta = listOfNotNull(
                sourceLabel(item.source).takeIf { showSource },
                item.summary.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            holder.sub.text = meta
            holder.sub.visibility = if (meta.isBlank()) View.GONE else View.VISIBLE
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        inner class Holder(
            view: View,
            val title: TextView,
            val sub: TextView,
        ) : RecyclerView.ViewHolder(view)
    }
}
