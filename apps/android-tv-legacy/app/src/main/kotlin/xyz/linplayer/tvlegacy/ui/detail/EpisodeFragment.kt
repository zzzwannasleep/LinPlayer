package xyz.linplayer.tvlegacy.ui.detail

import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.leanback.widget.HorizontalGridView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Block
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.block
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.LandscapeCardAdapter
import xyz.linplayer.tvlegacy.ui.common.LandscapeCardModel
import xyz.linplayer.tvlegacy.ui.common.TvDialogs
import xyz.linplayer.tvlegacy.ui.common.clearGlide
import xyz.linplayer.tvlegacy.ui.common.loadBackdrop

/**
 * Single episode detail page.
 * Switching to a sibling episode uses `host?.nav?.replaceTop(TvRoute.Episode(...))`
 * so pressing Back returns directly to the Series detail page.
 */
class EpisodeFragment : BaseTvFragment() {

    companion object {
        private const val ARG_ITEM_ID = "item_id"

        fun newInstance(itemId: String): EpisodeFragment = EpisodeFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_ITEM_ID, itemId)
            }
        }
    }

    private data class EpStream(
        val index: Long,
        val type: String,
        val codec: String,
        val title: String?,
        val display: String?,
        val lang: String?,
        val height: Long?,
        val isDefault: Boolean,
    )

    private data class EpVersion(
        val id: String,
        val name: String,
        val preferred: Boolean,
        val streams: List<EpStream>,
    ) {
        fun of(kind: String): List<EpStream> = streams.filter { it.type == kind }
        fun resLabel(): String {
            val h = of("Video").firstOrNull()?.height ?: 0L
            return when {
                h >= 2000 -> "4K"
                h >= 1000 -> "1080p"
                h >= 700 -> "720p"
                h > 0 -> "${h}p"
                else -> name
            }
        }
    }

    private val itemId: String get() = arguments?.getString(ARG_ITEM_ID).orEmpty()

    private lateinit var detailBackdrop: ImageView
    private lateinit var detailSideImage: ImageView
    private lateinit var detailEyebrow: TextView
    private lateinit var detailTitle: TextView
    private lateinit var detailMeta: TextView
    private lateinit var detailOverview: TextView
    private lateinit var actionRow: LinearLayout
    private lateinit var pickerRow: LinearLayout
    private lateinit var shelvesContainer: LinearLayout
    private lateinit var stateContainer: View
    private lateinit var stateMessage: TextView
    private lateinit var stateAction: Button

    private var loadJob: Job? = null
    private var detailJson: JsonObject? = null
    private var isFavorite = false
    private var isPlayed = false
    private var hasPlayedKey = false

    private var versions: List<EpVersion> = emptyList()
    private var pickedVersion: EpVersion? = null
    private var pickedAudioIdx: Long? = null
    private var pickedSubIdx: Long? = null
    private var subOff: Boolean = false

    private var siblings: List<Item> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_episode, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        detailBackdrop = view.findViewById(R.id.detailBackdrop)
        detailSideImage = view.findViewById(R.id.detailSideImage)
        detailEyebrow = view.findViewById(R.id.detailEyebrow)
        detailTitle = view.findViewById(R.id.detailTitle)
        detailMeta = view.findViewById(R.id.detailMeta)
        detailOverview = view.findViewById(R.id.detailOverview)
        actionRow = view.findViewById(R.id.actionRow)
        pickerRow = view.findViewById(R.id.pickerRow)
        shelvesContainer = view.findViewById(R.id.shelvesContainer)
        stateContainer = view.findViewById(R.id.stateContainer)
        stateMessage = view.findViewById(R.id.stateMessage)
        stateAction = view.findViewById(R.id.stateAction)

        // Resize side image to 16:9 episode still
        val lp = detailSideImage.layoutParams
        lp.width = resources.getDimensionPixelSize(R.dimen.tv_landscape_card_width)
        lp.height = resources.getDimensionPixelSize(R.dimen.tv_landscape_card_height)
        detailSideImage.layoutParams = lp

        loadEpisode()
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        detailBackdrop.clearGlide()
        detailSideImage.clearGlide()
        super.onDestroyView()
    }

    private fun loadEpisode() {
        loadJob?.cancel()
        showState("正在加载单集详情…", showButton = false)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val res = appState.block(
                "emby.itemDetail",
                buildJsonObject { put("item_id", JsonPrimitive(itemId)) },
            )
            when (res) {
                is Block.Fail -> showState("加载失败：${res.message}", showButton = true) { loadEpisode() }
                is Block.Ok -> {
                    val d = res.value.obj() ?: JsonObject(emptyMap())
                    detailJson = d
                    isFavorite = d.bool("is_favorite")
                    hasPlayedKey = d.containsKey("played")
                    isPlayed = d.bool("played")
                    hideState()
                    bindHeader(d)

                    launch {
                        val media = appState.block(
                            "emby.itemMedia",
                            buildJsonObject { put("item_id", JsonPrimitive(itemId)) },
                        ).valueOrNull
                        versions = parseVersions(media)
                        rebuildPickers()
                    }

                    val parent = d.str("season_id") ?: d.str("series_id")
                    if (!parent.isNullOrBlank()) {
                        launch {
                            val raw = appState.block(
                                "emby.seasonEpisodes",
                                buildJsonObject {
                                    put("parent_id", JsonPrimitive(parent))
                                    put("limit", JsonPrimitive(200))
                                },
                            ).valueOrNull
                            siblings = Item.list(raw)
                            rebuildSiblingsShelf()
                        }
                    }
                }
                else -> Unit
            }
        }
    }

    private fun bindHeader(d: JsonObject) {
        val seriesId = d.str("series_id") ?: itemId
        val backdropUrl = appState.detailImageUrl(d, seriesId, "Backdrop", 540)
            ?: appState.imageUrl(seriesId, "Backdrop", 540)
        detailBackdrop.loadBackdrop(backdropUrl, 640, 360)

        val stillUrl = appState.detailImageUrl(d, itemId, "Primary", 360)
        if (!stillUrl.isNullOrBlank()) {
            detailSideImage.visibility = View.VISIBLE
            detailSideImage.loadBackdrop(stillUrl, 480, 270)
        } else {
            detailSideImage.visibility = View.GONE
        }

        val seriesName = d.str("series_name")
        val seasonNo = d.long("season_no")
        val epNo = d.long("episode_no")
        val epCode = epNo?.let { "E%02d".format(it) }
        val eyebrow = listOfNotNull(seriesName, seasonNo?.let { "第 $it 季" }, epCode).joinToString("  ·  ")
        if (eyebrow.isNotBlank()) {
            detailEyebrow.visibility = View.VISIBLE
            detailEyebrow.text = eyebrow
        } else {
            detailEyebrow.visibility = View.GONE
        }

        detailTitle.text = d.str("name")?.trim().orEmpty().ifBlank { epCode ?: "第 ${epNo ?: "?"} 集" }

        val runtime = d.dbl("runtime_secs") ?: 0.0
        val resume = d.dbl("resume_secs") ?: 0.0
        val metaBits = buildList {
            if (runtime > 0) add("${(runtime / 60).toInt()} 分钟")
            if (resume > 0 && runtime > 0) {
                add("已看 ${Math.round(resume * 100 / runtime)}%")
            }
        }
        detailMeta.text = metaBits.joinToString("  ·  ")
        detailOverview.text = d.str("overview").orEmpty()

        rebuildActionButtons()
    }

    private fun buildPlayTitle(d: JsonObject): String {
        val series = d.str("series_name")
        val s = d.long("season_no")
        val e = d.long("episode_no")
        val raw = d.str("name")?.trim().orEmpty()
        return listOfNotNull(
            series,
            if (s != null && e != null) "S${s}E$e" else null,
            raw.takeIf { it.isNotEmpty() },
        ).joinToString(" · ").ifBlank { "播放" }
    }

    private fun rebuildActionButtons() {
        val ctx = context ?: return
        val d = detailJson ?: return
        actionRow.removeAllViews()
        val gap = resources.getDimensionPixelSize(R.dimen.tv_card_gap)
        val resume = d.dbl("resume_secs") ?: 0.0
        val playTitle = buildPlayTitle(d)

        fun addBtn(label: String, requestFocus: Boolean = false, onClick: () -> Unit) {
            val btn = Button(ContextThemeWrapper(ctx, R.style.TvButton), null, 0).apply {
                text = label
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = gap }
            actionRow.addView(btn, lp)
            if (requestFocus) btn.post { btn.requestFocus() }
        }

        addBtn(if (resume > 0) "继续播放 ${fmtTime(resume)}" else "播放", requestFocus = true) {
            launchPlayer(playTitle, fromStart = false)
        }
        if (resume > 0) {
            addBtn("从头播放") { launchPlayer(playTitle, fromStart = true) }
        }
        if (hasPlayedKey) {
            addBtn(if (isPlayed) "已看" else "标记已看") { togglePlayed() }
        }
        addBtn(if (isFavorite) "已收藏" else "收藏") { toggleFavorite() }
    }

    private fun launchPlayer(title: String, fromStart: Boolean) {
        // Strict rule: ONLY pass versionId if user explicitly picked one!
        host?.openPlayer(
            TvRoute.Player(
                itemId = itemId,
                title = title,
                versionId = pickedVersion?.id,
                audioIndex = pickedAudioIdx,
                subIndex = pickedSubIdx,
                subOff = subOff,
                fromStart = fromStart,
            )
        )
    }

    private fun shownVersion(): EpVersion? =
        pickedVersion ?: versions.firstOrNull { it.preferred } ?: versions.firstOrNull()

    private fun rebuildPickers() {
        val ctx = context ?: return
        val v = shownVersion()
        if (v == null) {
            pickerRow.visibility = View.GONE
            return
        }
        pickerRow.visibility = View.VISIBLE
        pickerRow.removeAllViews()
        val gap = resources.getDimensionPixelSize(R.dimen.tv_card_gap)

        fun addBtn(label: String, onClick: () -> Unit) {
            val btn = Button(ContextThemeWrapper(ctx, R.style.TvButton), null, 0).apply {
                text = label
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = gap }
            pickerRow.addView(btn, lp)
        }

        val verLabel = pickedVersion?.resLabel() ?: "自动(${v.resLabel()})"
        addBtn("版本：$verLabel") {
            val opts = versions.map { "${it.resLabel()} · ${it.name}" }
            val cur = versions.indexOfFirst { it.id == shownVersion()?.id }
            TvDialogs.showChoiceDialog(ctx, "选择版本", opts, cur) { idx ->
                val chosen = versions.getOrNull(idx) ?: return@showChoiceDialog
                pickedVersion = chosen
                pickedAudioIdx = null
                pickedSubIdx = null
                subOff = false
                rebuildPickers()
            }
        }

        val audios = v.of("Audio")
        val curAudio = audios.firstOrNull { it.index == pickedAudioIdx }
            ?: audios.firstOrNull { it.isDefault } ?: audios.firstOrNull()
        addBtn("音轨：${streamLabel(curAudio) ?: "默认"}") {
            if (audios.isEmpty()) {
                host?.showToast("该版本没有可选音轨")
                return@addBtn
            }
            TvDialogs.showChoiceDialog(ctx, "选择音轨", audios.map { streamLabel(it) ?: "音轨" }, audios.indexOf(curAudio)) { idx ->
                pickedAudioIdx = audios.getOrNull(idx)?.index
                rebuildPickers()
            }
        }

        val subs = v.of("Subtitle")
        val curSub = if (subOff) null else subs.firstOrNull { it.index == pickedSubIdx }
            ?: subs.firstOrNull { it.isDefault } ?: subs.firstOrNull()
        val subText = if (subOff) "关闭" else streamLabel(curSub) ?: if (subs.isEmpty()) "无" else "默认"
        addBtn("字幕：$subText") {
            if (subs.isEmpty()) {
                host?.showToast("该版本没有内封字幕")
                return@addBtn
            }
            val opts = subs.map { streamLabel(it) ?: "字幕" } + "关闭字幕"
            val cur = if (subOff) subs.size else subs.indexOf(curSub)
            TvDialogs.showChoiceDialog(ctx, "选择字幕", opts, cur) { idx ->
                if (idx == subs.size) {
                    subOff = true
                    pickedSubIdx = null
                } else {
                    subOff = false
                    pickedSubIdx = subs.getOrNull(idx)?.index
                }
                rebuildPickers()
            }
        }
    }

    private fun rebuildSiblingsShelf() {
        val inflater = LayoutInflater.from(context ?: return)
        shelvesContainer.removeAllViews()
        if (siblings.isEmpty()) return

        val rowView = inflater.inflate(R.layout.item_section_row, shelvesContainer, false)
        rowView.findViewById<TextView>(R.id.rowTitle).text = "选集"
        val metaView = rowView.findViewById<TextView>(R.id.rowMeta)
        metaView.visibility = View.VISIBLE
        metaView.text = "共 ${siblings.size} 集"

        val grid = rowView.findViewById<HorizontalGridView>(R.id.rowList)
        grid.itemAnimator = null
        grid.setNumRows(1)
        val rowHeightPx = resources.getDimensionPixelSize(R.dimen.tv_landscape_card_height) +
            (58 * resources.displayMetrics.density).toInt()
        grid.setRowHeight(rowHeightPx)
        grid.layoutParams = grid.layoutParams.apply { height = rowHeightPx + (12 * resources.displayMetrics.density).toInt() }
        grid.setHorizontalSpacing(resources.getDimensionPixelSize(R.dimen.tv_card_gap))

        val adapter = LandscapeCardAdapter(
            onClick = { card, _ ->
                val ep = card.payload as? Item ?: return@LandscapeCardAdapter
                if (ep.id != itemId) {
                    host?.nav?.replaceTop(TvRoute.Episode(ep.id))
                }
            },
        )
        adapter.submitList(
            siblings.map { ep ->
                val isCurrent = ep.id == itemId
                LandscapeCardModel(
                    id = ep.id,
                    title = ep.name.ifBlank { "第 ${ep.episodeNo ?: "?"} 集" },
                    subtitle = ep.runtimeSecs.takeIf { it > 0 }?.let { "${(it / 60).toInt()} 分钟" },
                    imageUrl = appState.itemImageUrl(ep, "Primary", 360),
                    topBadge = ep.episodeNo?.let { "E%02d".format(it) },
                    rightBadge = when {
                        isCurrent -> "当前"
                        ep.played -> "已看"
                        else -> null
                    },
                    progress = if (ep.resumeSecs > 0 && !ep.played) ep.progress else 0f,
                    dimmed = ep.played && !isCurrent,
                    payload = ep,
                )
            }
        )
        grid.adapter = adapter
        val curIdx = siblings.indexOfFirst { it.id == itemId }
        if (curIdx > 0) {
            grid.scrollToPosition(curIdx)
        }
        shelvesContainer.addView(rowView)
    }

    private fun toggleFavorite() {
        val want = !isFavorite
        isFavorite = want
        rebuildActionButtons()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "emby.setFavorite",
                    buildJsonObject {
                        put("item_id", JsonPrimitive(itemId))
                        put("fav", JsonPrimitive(want))
                    },
                )
            }.onFailure {
                isFavorite = !want
                rebuildActionButtons()
                appState.report(it)
            }
        }
    }

    private fun togglePlayed() {
        val want = !isPlayed
        isPlayed = want
        rebuildActionButtons()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "emby.setPlayed",
                    buildJsonObject {
                        put("item_id", JsonPrimitive(itemId))
                        put("played", JsonPrimitive(want))
                    },
                )
            }.onFailure {
                isPlayed = !want
                rebuildActionButtons()
                appState.report(it)
            }
        }
    }

    private fun parseVersions(e: JsonElement?): List<EpVersion> = e.arr().mapNotNull { el ->
        val o = el.obj() ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val streams = o["streams"].arr().mapNotNull { se ->
            val s = se.obj() ?: return@mapNotNull null
            EpStream(
                index = s.long("index") ?: 0L,
                type = s.str("type_") ?: "",
                codec = s.str("codec") ?: "",
                title = s.str("title"),
                display = s.str("display_title"),
                lang = s.str("language"),
                height = s.long("height"),
                isDefault = s.bool("is_default"),
            )
        }
        EpVersion(
            id = id,
            name = o.str("name") ?: "版本",
            preferred = o.bool("preferred"),
            streams = streams,
        )
    }

    private fun streamLabel(s: EpStream?): String? {
        if (s == null) return null
        return s.display?.takeIf { it.isNotBlank() }
            ?: s.title?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(s.lang?.uppercase(), s.codec.uppercase().takeIf { it.isNotBlank() })
                .joinToString(" ")
                .takeIf { it.isNotBlank() }
    }

    private fun fmtTime(secs: Double): String {
        val total = secs.toLong().coerceAtLeast(0L)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun showState(msg: String, showButton: Boolean, onClick: (() -> Unit)? = null) {
        stateContainer.visibility = View.VISIBLE
        stateMessage.text = msg
        stateAction.visibility = if (showButton) View.VISIBLE else View.GONE
        stateAction.setOnClickListener { onClick?.invoke() }
    }

    private fun hideState() {
        stateContainer.visibility = View.GONE
    }
}
