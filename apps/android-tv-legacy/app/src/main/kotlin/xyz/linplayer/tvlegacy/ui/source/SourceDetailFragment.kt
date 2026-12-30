package xyz.linplayer.tvlegacy.ui.source

import android.app.AlertDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.data.strList
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.clearGlide
import xyz.linplayer.tvlegacy.ui.common.loadBackdrop
import xyz.linplayer.tvlegacy.ui.common.loadPoster

class SourceDetailFragment : BaseTvFragment() {

    private val serverId: String get() = arguments?.getString(ARG_SERVER_ID).orEmpty()
    private val itemId: String get() = arguments?.getString(ARG_ITEM_ID).orEmpty()
    private val autoLine: String? get() = arguments?.getString(ARG_AUTO_LINE)
    private val autoEp: String? get() = arguments?.getString(ARG_AUTO_EP)
    private val autoPos: Double get() = arguments?.getDouble(ARG_AUTO_POS, 0.0) ?: 0.0
    private val autoIndex: Int get() = arguments?.getInt(ARG_AUTO_INDEX, 0) ?: 0

    private var ivBackdrop: ImageView? = null
    private var ivPoster: ImageView? = null
    private var tvTitle: TextView? = null
    private var tvMeta: TextView? = null
    private var tvOverview: TextView? = null
    private var tvStatus: TextView? = null
    private var layoutButtons: LinearLayout? = null
    private var tvSectionLines: TextView? = null
    private var rvLines: RecyclerView? = null
    private var tvSectionEpisodes: TextView? = null
    private var rvEpisodes: RecyclerView? = null

    private lateinit var lineAdapter: LineChipAdapter
    private lateinit var epAdapter: SourceEpisodeAdapter

    private var detailObj: JsonObject? = null
    private var lines: List<JsonObject> = emptyList()
    private var selectedLineId: String = ""
    private var autoPlayed: Boolean = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_source_detail, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ivBackdrop = view.findViewById(R.id.ivBackdrop)
        ivPoster = view.findViewById(R.id.ivPoster)
        tvTitle = view.findViewById(R.id.tvTitle)
        tvMeta = view.findViewById(R.id.tvMeta)
        tvOverview = view.findViewById(R.id.tvOverview)
        tvStatus = view.findViewById(R.id.tvStatus)
        layoutButtons = view.findViewById(R.id.layoutButtons)
        tvSectionLines = view.findViewById(R.id.tvSectionLines)
        rvLines = view.findViewById(R.id.rvLines)
        tvSectionEpisodes = view.findViewById(R.id.tvSectionEpisodes)
        rvEpisodes = view.findViewById(R.id.rvEpisodes)

        lineAdapter = LineChipAdapter { lid ->
            selectedLineId = lid
            lineAdapter.submit(lines, selectedLineId)
            renderEpisodes()
        }
        rvLines?.apply {
            layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            adapter = lineAdapter
        }

        epAdapter = SourceEpisodeAdapter { ep ->
            val x = detailObj ?: return@SourceEpisodeAdapter
            playEpisode(x, selectedLineId, ep, 0.0)
        }
        rvEpisodes?.apply {
            layoutManager = GridLayoutManager(requireContext(), 5)
            itemAnimator = null
            adapter = epAdapter
        }

        loadDetail()
    }

    private fun loadDetail() {
        tvStatus?.visibility = View.VISIBLE
        tvStatus?.text = "正在加载详情…"
        viewLifecycleOwner.lifecycleScope.launch {
            val res = runCatching {
                appState.call("source.detail", jsonObj("server_id" to serverId, "item_id" to itemId)).obj()
            }
            val x = res.getOrNull()
            if (x == null) {
                tvStatus?.text = "加载失败：${res.exceptionOrNull()?.message ?: "未知错误"}"
                layoutButtons?.removeAllViews()
                layoutButtons?.addView(makeBtn("重试") { loadDetail() })
                return@launch
            }

            detailObj = x
            tvStatus?.visibility = View.GONE

            val title = x.str("title") ?: ""
            tvTitle?.text = title
            val year = (x.dbl("year") ?: 0.0).toInt().takeIf { it > 0 }?.toString()
            val meta = listOfNotNull(
                year,
                x.strList("countries").joinToString(" ").takeIf { it.isNotBlank() },
                x.strList("genres").joinToString(" ").takeIf { it.isNotBlank() },
                x.str("remarks")?.takeIf { it.isNotBlank() },
            ).joinToString(" · ")
            tvMeta?.text = meta
            tvOverview?.text = x.str("overview")?.takeIf { it.isNotBlank() } ?: "暂无简介"

            val posterRaw = x["poster"].obj().str("url")
            val backdropRaw = x["backdrop"].obj().str("url") ?: posterRaw
            ivPoster?.loadPoster(appState.proxiedImage(posterRaw, 360), 240, 360)
            ivBackdrop?.loadBackdrop(appState.proxiedImage(backdropRaw, 720), 640, 360)

            lines = extractLines(x)
            selectedLineId = autoLine?.takeIf { l -> lines.any { it.str("id") == l } }
                ?: lines.firstOrNull { it.str("name") == x.str("lastLine") }?.str("id")
                ?: lines.firstOrNull()?.str("id").orEmpty()

            renderButtons(x)

            if (lines.size > 1) {
                tvSectionLines?.visibility = View.VISIBLE
                tvSectionLines?.text = "播放线路 (${lines.size})"
                rvLines?.visibility = View.VISIBLE
                lineAdapter.submit(lines, selectedLineId)
            } else {
                tvSectionLines?.visibility = View.GONE
                rvLines?.visibility = View.GONE
            }

            renderEpisodes()
            maybeAutoPlay(x)
        }
    }

    private fun renderButtons(x: JsonObject) {
        val box = layoutButtons ?: return
        box.removeAllViews()

        val btnPlay = makeBtn("立即播放") {
            val eps = episodesForLine(selectedLineId)
            val first = eps.firstOrNull()
            if (first != null) {
                playEpisode(x, selectedLineId, first, 0.0)
            } else {
                appState.toast("当前线路暂无可播放剧集")
            }
        }
        val btnFav = makeBtn("收藏") {
            viewLifecycleOwner.lifecycleScope.launch {
                val payload = JsonObject(
                    mapOf(
                        "server_id" to JsonPrimitive(serverId),
                        "item" to x,
                        "favorite" to JsonPrimitive(true),
                    ),
                )
                runCatching { appState.call("source.setFavorite", payload) }
                    .onSuccess { appState.toast("已收藏", ToastKind.Ok) }
                    .onFailure { appState.report(it) }
            }
        }
        val btnSwitch = makeBtn("换源") { openSwitchSourceDialog(x) }

        box.addView(btnPlay)
        box.addView(btnFav)
        box.addView(btnSwitch)
        btnPlay.post { btnPlay.requestFocus() }
    }

    private fun renderEpisodes() {
        val eps = episodesForLine(selectedLineId)
        tvSectionEpisodes?.visibility = View.VISIBLE
        tvSectionEpisodes?.text = "选集 (${eps.size})"
        rvEpisodes?.visibility = View.VISIBLE
        epAdapter.submit(eps)
    }

    private fun maybeAutoPlay(x: JsonObject) {
        if (autoPlayed || selectedLineId.isEmpty() || (autoEp == null && autoIndex == 0)) return
        autoPlayed = true
        val eps = episodesForLine(selectedLineId)
        val ep = eps.firstOrNull { it.str("id") == autoEp }
            ?: eps.firstOrNull { autoIndex > 0 && (it.long("index") ?: 0L).toInt() == autoIndex }
            ?: eps.singleOrNull()
        if (ep == null) {
            appState.toast("上次观看的集数已变更，请手动选择")
        } else {
            playEpisode(x, selectedLineId, ep, autoPos)
        }
    }

    private fun playEpisode(x: JsonObject, lineId: String, ep: JsonObject, pos: Double) {
        val epId = ep.str("id") ?: ""
        val srcPayload = JsonObject(
            mapOf(
                "server_id" to JsonPrimitive(serverId),
                "item" to x,
                "line_id" to JsonPrimitive(lineId),
                "episode_id" to JsonPrimitive(epId),
                "resume_secs" to JsonPrimitive(pos),
            ),
        )
        val title = "${x.str("title") ?: ""} ${ep.str("name") ?: ""}".trim()
        host?.openPlayer(TvRoute.Player(itemId, title, src = srcPayload.toString()))
    }

    private fun openSwitchSourceDialog(x: JsonObject) {
        viewLifecycleOwner.lifecycleScope.launch {
            val payload = JsonObject(
                mapOf(
                    "server_id" to JsonPrimitive(serverId),
                    "item" to x,
                    "line_id" to JsonPrimitive(selectedLineId),
                    "episode_index" to JsonPrimitive(0),
                    "title" to JsonPrimitive(x.str("title") ?: ""),
                    "year" to JsonPrimitive(x.dbl("year") ?: 0.0),
                ),
            )
            val cands = runCatching { appState.call("source.switchCandidates", payload) }
                .getOrNull().arr().mapNotNull { it.obj() }
            if (cands.isEmpty()) {
                appState.toast("其它来源里未找到该影片")
                return@launch
            }
            val labels = cands.map { c ->
                val layer = (c.long("layer") ?: 0L).toInt()
                val sName = c.str("server_name") ?: "本源线路"
                val title = when (layer) {
                    1 -> c.str("line_name") ?: ""
                    3 -> c["emby_item"].obj().str("name") ?: ""
                    else -> c["item"].obj().str("title") ?: ""
                }
                "$sName · $title"
            }.toTypedArray()

            AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
                .setTitle("换源")
                .setItems(labels) { _, which ->
                    val c = cands[which]
                    val layer = (c.long("layer") ?: 0L).toInt()
                    val targetSid = c.str("server_id") ?: ""
                    when (layer) {
                        1 -> {
                            val src = JsonObject(
                                mapOf(
                                    "server_id" to JsonPrimitive(serverId),
                                    "item" to x,
                                    "line_id" to JsonPrimitive(c.str("line_id") ?: ""),
                                    "episode_id" to JsonPrimitive(c.str("episode_id") ?: ""),
                                ),
                            )
                            host?.openPlayer(TvRoute.Player(itemId, x.str("title") ?: "", src = src.toString()))
                        }
                        3 -> {
                            viewLifecycleOwner.lifecycleScope.launch {
                                runCatching {
                                    appState.call("account.setActiveServer", jsonObj("server_id" to targetSid))
                                    appState.refreshSession()
                                }.onSuccess {
                                    val embyItem = c["emby_item"].obj()
                                    host?.navigate(TvRoute.Detail(embyItem.str("id") ?: "", embyItem.str("type_") ?: "Series"))
                                }.onFailure { appState.report(it) }
                            }
                        }
                        else -> {
                            val targetItem = c["item"].obj()
                            val targetItemId = targetItem.str("id") ?: return@setItems
                            appState.bg.launch {
                                runCatching {
                                    appState.call(
                                        "source.linkSwitch",
                                        jsonObj(
                                            "from_server" to serverId,
                                            "from_item" to itemId,
                                            "to_server" to targetSid,
                                            "to_item" to targetItemId,
                                        ),
                                    )
                                }
                            }
                            host?.navigate(TvRoute.SourceDetail(targetSid, targetItemId, autoIndex = autoIndex))
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun extractLines(d: JsonObject): List<JsonObject> =
        d["lines"].arr().mapNotNull { it.obj() } +
            d["seasons"].arr().flatMap { s -> s.obj()?.get("lines").arr().mapNotNull { it.obj() } }

    private fun episodesForLine(lineId: String): List<JsonObject> =
        lines.firstOrNull { it.str("id") == lineId }?.get("episodes").arr().mapNotNull { it.obj() }

    private fun makeBtn(label: String, onClick: () -> Unit): Button =
        Button(requireContext(), null, 0, R.style.TvButton).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                resources.getDimensionPixelSize(R.dimen.tv_control_height),
            ).apply { rightMargin = 12 }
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
        ivBackdrop?.clearGlide()
        ivPoster?.clearGlide()
        ivBackdrop = null
        ivPoster = null
        tvTitle = null
        tvMeta = null
        tvOverview = null
        tvStatus = null
        layoutButtons = null
        tvSectionLines = null
        rvLines = null
        tvSectionEpisodes = null
        rvEpisodes = null
        super.onDestroyView()
    }

    private class LineChipAdapter(
        private val onSelect: (String) -> Unit,
    ) : RecyclerView.Adapter<LineChipAdapter.VH>() {

        private var data: List<JsonObject> = emptyList()
        private var activeId: String = ""

        fun submit(list: List<JsonObject>, active: String) {
            data = list
            activeId = active
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val btn = Button(parent.context, null, 0, R.style.TvButton).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    parent.resources.getDimensionPixelSize(R.dimen.tv_control_height),
                ).apply { rightMargin = 10 }
                FocusEffects.bind(this)
            }
            return VH(btn)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val l = data[position]
            val id = l.str("id") ?: ""
            val epCount = l["episodes"].arr().size
            holder.btn.text = "${l.str("name") ?: "线路 ${position + 1}"} ($epCount)"
            holder.btn.isSelected = id == activeId
            holder.btn.setOnClickListener { onSelect(id) }
        }

        override fun getItemCount(): Int = data.size

        class VH(val btn: Button) : RecyclerView.ViewHolder(btn)
    }

    private class SourceEpisodeAdapter(
        private val onClick: (JsonObject) -> Unit,
    ) : RecyclerView.Adapter<SourceEpisodeAdapter.VH>() {

        private var data: List<JsonObject> = emptyList()

        fun submit(list: List<JsonObject>) {
            data = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val btn = Button(parent.context, null, 0, R.style.TvButton).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    parent.resources.getDimensionPixelSize(R.dimen.tv_control_height),
                ).apply { setMargins(6, 6, 6, 6) }
                maxLines = 1
                FocusEffects.bind(this, scale = 1.04f)
            }
            return VH(btn)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ep = data[position]
            holder.btn.text = ep.str("name") ?: "第 ${position + 1} 集"
            holder.btn.setOnClickListener { onClick(ep) }
        }

        override fun getItemCount(): Int = data.size

        class VH(val btn: Button) : RecyclerView.ViewHolder(btn)
    }

    companion object {
        private const val ARG_SERVER_ID = "server_id"
        private const val ARG_ITEM_ID = "item_id"
        private const val ARG_AUTO_LINE = "auto_line"
        private const val ARG_AUTO_EP = "auto_ep"
        private const val ARG_AUTO_POS = "auto_pos"
        private const val ARG_AUTO_INDEX = "auto_index"

        fun newInstance(route: TvRoute.SourceDetail): SourceDetailFragment =
            SourceDetailFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SERVER_ID, route.serverId)
                    putString(ARG_ITEM_ID, route.itemId)
                    route.autoLine?.let { putString(ARG_AUTO_LINE, it) }
                    route.autoEp?.let { putString(ARG_AUTO_EP, it) }
                    putDouble(ARG_AUTO_POS, route.autoPos)
                    putInt(ARG_AUTO_INDEX, route.autoIndex)
                }
            }
    }
}
