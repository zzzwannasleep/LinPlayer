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
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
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
import xyz.linplayer.tvlegacy.data.strList
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.LandscapeCardAdapter
import xyz.linplayer.tvlegacy.ui.common.LandscapeCardModel
import xyz.linplayer.tvlegacy.ui.common.PosterCardAdapter
import xyz.linplayer.tvlegacy.ui.common.PosterCardModel
import xyz.linplayer.tvlegacy.ui.common.TvDialogs
import xyz.linplayer.tvlegacy.ui.common.clearGlide
import xyz.linplayer.tvlegacy.ui.common.loadBackdrop
import xyz.linplayer.tvlegacy.ui.common.loadPoster

class DetailFragment : BaseTvFragment() {

    companion object {
        private const val ARG_ITEM_ID = "item_id"
        private const val ARG_TYPE = "type"
        private const val VIEW_TYPE_HEADER = 0
        private const val VIEW_TYPE_SHELF = 1

        fun newInstance(itemId: String, type: String): DetailFragment = DetailFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_ITEM_ID, itemId)
                putString(ARG_TYPE, type)
            }
        }
    }

    private data class MediaStream(
        val index: Long,
        val type: String,
        val codec: String,
        val title: String?,
        val display: String?,
        val lang: String?,
        val height: Long?,
        val isDefault: Boolean,
    )

    private data class MediaVersion(
        val id: String,
        val name: String,
        val preferred: Boolean,
        val streams: List<MediaStream>,
    ) {
        fun of(kind: String): List<MediaStream> = streams.filter { it.type == kind }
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

    private data class SeasonInfo(val id: String, val name: String, val index: Long?, val unplayed: Long)
    private data class PersonInfo(val id: String, val navId: String?, val name: String, val role: String, val avatarUrl: String?)

    private data class ShelfModel(
        val id: String,
        val title: String,
        val meta: String?,
        val isLandscape: Boolean,
        val posters: List<PosterCardModel> = emptyList(),
        val landscapes: List<LandscapeCardModel> = emptyList(),
    )

    private val itemId: String get() = arguments?.getString(ARG_ITEM_ID).orEmpty()
    private val initialType: String get() = arguments?.getString(ARG_TYPE) ?: "Movie"

    private lateinit var detailBackdrop: ImageView
    private lateinit var detailList: VerticalGridView
    private lateinit var stateContainer: View
    private lateinit var stateMessage: TextView
    private lateinit var stateAction: Button

    private val sharedPool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(PosterCardAdapter.VIEW_TYPE_POSTER, 24)
        setMaxRecycledViews(LandscapeCardAdapter.VIEW_TYPE_LANDSCAPE, 16)
    }
    private lateinit var pageAdapter: DetailPageAdapter
    private var boundHeader: HeaderHolder? = null
    private var didInitialFocus = false
    private var loadJob: Job? = null

    private var detailJson: JsonObject? = null
    private var isFavorite = false
    private var isPlayed = false

    // Strict rule: pickedVersion stays null unless user explicitly picks a version.
    private var versions: List<MediaVersion> = emptyList()
    private var pickedVersion: MediaVersion? = null
    private var pickedAudioIdx: Long? = null
    private var pickedSubIdx: Long? = null
    private var subOff: Boolean = false

    private var seasons: List<SeasonInfo> = emptyList()
    private var activeSeason: SeasonInfo? = null
    private var episodes: List<Item> = emptyList()
    private var targetEpisode: Item? = null
    private var boxGroups: List<Pair<String, List<Item>>> = emptyList()
    private var castList: List<PersonInfo> = emptyList()
    private var similarList: List<Item> = emptyList()
    private val shelves = ArrayList<ShelfModel>()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_detail, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        detailBackdrop = view.findViewById(R.id.detailBackdrop)
        detailList = view.findViewById(R.id.detailList)
        stateContainer = view.findViewById(R.id.stateContainer)
        stateMessage = view.findViewById(R.id.stateMessage)
        stateAction = view.findViewById(R.id.stateAction)

        pageAdapter = DetailPageAdapter()
        detailList.itemAnimator = null
        detailList.setNumColumns(1)
        detailList.adapter = pageAdapter
        loadDetail()
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        boundHeader?.detailPoster?.clearGlide()
        boundHeader = null
        detailBackdrop.clearGlide()
        super.onDestroyView()
    }

    private fun loadDetail() {
        loadJob?.cancel()
        didInitialFocus = false
        showState("正在加载详情…", showButton = false)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val res = appState.block("emby.itemDetail", buildJsonObject { put("item_id", JsonPrimitive(itemId)) })
            when (res) {
                is Block.Fail -> showState("加载失败：${res.message}", showButton = true) { loadDetail() }
                is Block.Ok -> {
                    val d = res.value.obj() ?: JsonObject(emptyMap())
                    detailJson = d
                    isFavorite = d.bool("is_favorite")
                    isPlayed = d.bool("played")
                    castList = parsePeople(d)
                    hideState()
                    val hasBackdrop = d.bool("has_backdrop") || !d.str("backdrop_url").isNullOrBlank()
                    detailBackdrop.loadBackdrop(
                        appState.detailImageUrl(d, itemId, if (hasBackdrop) "Backdrop" else "Primary", 540),
                        640,
                        360,
                    )
                    rebuildShelves(fullReset = true)
                    when (d.str("type_") ?: initialType) {
                        "Series", "Season" -> loadSeriesExtras(d)
                        "BoxSet" -> loadBoxSetExtras()
                        else -> loadMovieExtras()
                    }
                }
                else -> Unit
            }
        }
    }

    private fun loadMovieExtras() {
        viewLifecycleOwner.lifecycleScope.launch {
            launch {
                val media = appState.block("emby.itemMedia", buildJsonObject { put("item_id", JsonPrimitive(itemId)) }).valueOrNull
                versions = parseVersions(media)
                refreshHeaderUi(updatePickers = true)
            }
            launch {
                similarList = Item.list(
                    appState.block(
                        "emby.similarItems",
                        buildJsonObject { put("item_id", JsonPrimitive(itemId)); put("limit", JsonPrimitive(20)) },
                    ).valueOrNull
                )
                rebuildShelves()
            }
        }
    }

    private fun loadSeriesExtras(d: JsonObject) {
        viewLifecycleOwner.lifecycleScope.launch {
            launch {
                similarList = Item.list(
                    appState.block(
                        "emby.similarItems",
                        buildJsonObject { put("item_id", JsonPrimitive(itemId)); put("limit", JsonPrimitive(20)) },
                    ).valueOrNull
                )
                rebuildShelves()
            }
            val ssRaw = appState.block("emby.seriesSeasons", buildJsonObject { put("series_id", JsonPrimitive(itemId)) }).valueOrNull
            seasons = ssRaw.arr().mapNotNull { el ->
                val o = el.obj() ?: return@mapNotNull null
                val sid = o.str("id") ?: return@mapNotNull null
                SeasonInfo(sid, o.str("name") ?: "第 ${o.long("index_no") ?: 1} 季", o.long("index_no"), o.long("unplayed") ?: 0)
            }
            val resumed = Item.list(
                appState.block("emby.listResume", buildJsonObject { put("limit", JsonPrimitive(50)) }).valueOrNull
            ).firstOrNull { it.seriesId == itemId }

            activeSeason = seasons.firstOrNull { resumed != null && it.index == resumed.seasonNo }
                ?: seasons.firstOrNull { it.unplayed > 0 } ?: seasons.firstOrNull()
            refreshHeaderUi(updateSeasons = true)
            loadSeasonEpisodes(activeSeason?.id ?: itemId, resumed?.id, d)
        }
    }

    private suspend fun loadSeasonEpisodes(parentId: String, resumedId: String?, d: JsonObject?) {
        val raw = appState.block(
            "emby.seasonEpisodes",
            buildJsonObject { put("parent_id", JsonPrimitive(parentId)); put("limit", JsonPrimitive(200)) },
        ).valueOrNull
        episodes = Item.list(raw)
        val uhdTarget = d.str("resume_item_id")?.takeIf { it.isNotBlank() } ?: d.str("next_up_item_id")?.takeIf { it.isNotBlank() }
        targetEpisode = episodes.firstOrNull { it.id == uhdTarget }
            ?: episodes.firstOrNull { it.id == resumedId }
            ?: episodes.firstOrNull { it.resumeSecs > 0 }
            ?: episodes.firstOrNull { !it.played }
            ?: episodes.firstOrNull()
        refreshHeaderUi(updateActions = true)
        rebuildShelves()
    }

    private fun loadBoxSetExtras() {
        viewLifecycleOwner.lifecycleScope.launch {
            val o = appState.block("emby.collectionItems", buildJsonObject { put("item_id", JsonPrimitive(itemId)) }).valueOrNull.obj()
            boxGroups = listOf(
                "影片" to Item.list(o?.get("movies")),
                "剧集" to Item.list(o?.get("series")),
                "其它" to Item.list(o?.get("others")),
            ).filter { it.second.isNotEmpty() }
            rebuildShelves()
        }
    }

    private fun refreshHeaderUi(
        updateActions: Boolean = false,
        updatePickers: Boolean = false,
        updateSeasons: Boolean = false,
    ) {
        val h = boundHeader
        if (h != null) {
            if (updateActions) h.bindActions()
            if (updatePickers) h.bindPickers()
            if (updateSeasons) h.bindSeasons()
        } else if (detailJson != null) {
            pageAdapter.notifyItemChanged(0)
        }
    }

    private fun rebuildShelves(fullReset: Boolean = false) {
        val next = ArrayList<ShelfModel>()

        if (episodes.isNotEmpty()) {
            next.add(
                ShelfModel(
                    id = "episodes",
                    title = "剧集",
                    meta = "共 ${episodes.size} 集",
                    isLandscape = true,
                    landscapes = episodes.map { ep ->
                        LandscapeCardModel(
                            id = ep.id,
                            title = ep.name.ifBlank { "第 ${ep.episodeNo ?: "?"} 集" },
                            subtitle = ep.runtimeSecs.takeIf { it > 0 }?.let { "${(it / 60).toInt()} 分钟" },
                            imageUrl = appState.itemImageUrl(ep, "Primary", 360),
                            topBadge = ep.episodeNo?.let { "E%02d".format(it) },
                            rightBadge = if (ep.played) "已看" else null,
                            progress = if (ep.resumeSecs > 0 && !ep.played) ep.progress else 0f,
                            dimmed = ep.played,
                            payload = ep,
                        )
                    },
                )
            )
        }

        boxGroups.forEach { (label, list) ->
            next.add(
                ShelfModel(
                    id = "box.$label",
                    title = label,
                    meta = "共 ${list.size} 部",
                    isLandscape = false,
                    posters = list.map { it.toPosterCard() },
                )
            )
        }

        if (castList.isNotEmpty()) {
            next.add(
                ShelfModel(
                    id = "cast",
                    title = "演职人员",
                    meta = "共 ${castList.size} 位",
                    isLandscape = false,
                    posters = castList.map { p ->
                        PosterCardModel(p.id, p.name, p.role.takeIf { it.isNotBlank() }, p.avatarUrl, payload = p)
                    },
                )
            )
        }

        if (similarList.isNotEmpty()) {
            next.add(
                ShelfModel(
                    id = "similar",
                    title = "相似推荐",
                    meta = null,
                    isLandscape = false,
                    posters = similarList.map { it.toPosterCard() },
                )
            )
        }

        val oldSize = shelves.size
        shelves.clear()
        shelves.addAll(next)
        if (fullReset) {
            pageAdapter.notifyDataSetChanged()
            return
        }
        val common = minOf(oldSize, shelves.size)
        if (common > 0) pageAdapter.notifyItemRangeChanged(1, common)
        if (shelves.size > oldSize) {
            pageAdapter.notifyItemRangeInserted(1 + oldSize, shelves.size - oldSize)
        } else if (oldSize > shelves.size) {
            pageAdapter.notifyItemRangeRemoved(1 + shelves.size, oldSize - shelves.size)
        }
    }

    private fun launchMoviePlayer(title: String, fromStart: Boolean) {
        // Strict rule: only pass versionId when user explicitly picked one.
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

    private fun shownVersion(): MediaVersion? =
        pickedVersion ?: versions.firstOrNull { it.preferred } ?: versions.firstOrNull()

    private fun toggleFavorite() {
        val want = !isFavorite
        isFavorite = want
        refreshHeaderUi(updateActions = true)
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("emby.setFavorite", buildJsonObject { put("item_id", JsonPrimitive(itemId)); put("fav", JsonPrimitive(want)) })
            }.onFailure { isFavorite = !want; refreshHeaderUi(updateActions = true); appState.report(it) }
        }
    }

    private fun togglePlayed() {
        val want = !isPlayed
        isPlayed = want
        refreshHeaderUi(updateActions = true)
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("emby.setPlayed", buildJsonObject { put("item_id", JsonPrimitive(itemId)); put("played", JsonPrimitive(want)) })
            }.onFailure { isPlayed = !want; refreshHeaderUi(updateActions = true); appState.report(it) }
        }
    }

    private fun parsePeople(d: JsonObject): List<PersonInfo> {
        val seen = LinkedHashSet<String>()
        return d["people"].arr().mapNotNull { el ->
            val p = el.obj() ?: return@mapNotNull null
            val name = p.str("name")?.trim().orEmpty()
            if (name.isEmpty()) return@mapNotNull null
            val rawId = p.str("id")?.trim()?.takeIf { it.isNotBlank() }
            val keyId = rawId ?: name
            if (!seen.add("$keyId|${name.lowercase()}")) return@mapNotNull null
            val role = p.str("role")?.trim()?.takeIf { it.isNotBlank() } ?: when (p.str("type_")?.trim()?.lowercase()) {
                "director" -> "导演"
                "writer" -> "编剧"
                "producer" -> "制片"
                "actor" -> "演员"
                else -> ""
            }
            val direct = p.str("image_url")?.takeIf { it.isNotBlank() } ?: p.str("photo_url")?.takeIf { it.isNotBlank() }
            val avatar = direct?.let { appState.proxiedImage(it, 240) }
                ?: if (p.bool("has_primary") && rawId != null) appState.imageUrl(rawId, "Primary", 240) else null
            PersonInfo(id = keyId, navId = rawId, name = name, role = role, avatarUrl = avatar)
        }
    }

    private fun parseVersions(e: JsonElement?): List<MediaVersion> = e.arr().mapNotNull { el ->
        val o = el.obj() ?: return@mapNotNull null
        val id = o.str("id") ?: return@mapNotNull null
        val streams = o["streams"].arr().mapNotNull { se ->
            val s = se.obj() ?: return@mapNotNull null
            MediaStream(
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
        MediaVersion(id, o.str("name") ?: "版本", o.bool("preferred"), streams)
    }

    private fun streamLabel(s: MediaStream?): String? = s?.let {
        it.display?.takeIf { d -> d.isNotBlank() }
            ?: it.title?.takeIf { t -> t.isNotBlank() }
            ?: listOfNotNull(it.lang?.uppercase(), it.codec.uppercase().takeIf { c -> c.isNotBlank() })
                .joinToString(" ").takeIf { str -> str.isNotBlank() }
    }

    private fun Item.toPosterCard(): PosterCardModel = PosterCardModel(
        id = id,
        title = cardTitle,
        subtitle = year?.toString(),
        imageUrl = appState.itemImageUrl(this, "Primary", 360),
        ratingText = rating?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
        payload = this,
    )

    private fun fmtTime(secs: Double): String {
        val total = secs.toLong().coerceAtLeast(0L)
        val h = total / 3600; val m = (total % 3600) / 60; val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun showState(msg: String, showButton: Boolean, onClick: (() -> Unit)? = null) {
        stateContainer.visibility = View.VISIBLE
        stateMessage.text = msg
        stateAction.visibility = if (showButton) View.VISIBLE else View.GONE
        stateAction.setOnClickListener { onClick?.invoke() }
    }

    private fun hideState() {
        stateContainer.visibility = View.GONE
    }

    // ---------------------------------------------------------------- VerticalGridView Adapter

    private inner class DetailPageAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemCount(): Int = if (detailJson == null) 0 else 1 + shelves.size

        override fun getItemViewType(position: Int): Int =
            if (position == 0) VIEW_TYPE_HEADER else VIEW_TYPE_SHELF

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == VIEW_TYPE_HEADER) {
                HeaderHolder(inflater.inflate(R.layout.item_detail_header, parent, false))
            } else {
                ShelfHolder(inflater.inflate(R.layout.item_section_row, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (holder) {
                is HeaderHolder -> {
                    boundHeader = holder
                    detailJson?.let { holder.bind(it) }
                }
                is ShelfHolder -> holder.bind(shelves[position - 1])
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            super.onViewRecycled(holder)
            if (holder is HeaderHolder) {
                holder.detailPoster.clearGlide()
                if (boundHeader === holder) boundHeader = null
            }
        }
    }

    private inner class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
        val detailPoster: ImageView = view.findViewById(R.id.detailPoster)
        private val detailEyebrow: TextView = view.findViewById(R.id.detailEyebrow)
        private val detailTitle: TextView = view.findViewById(R.id.detailTitle)
        private val detailMeta: TextView = view.findViewById(R.id.detailMeta)
        private val detailOverview: TextView = view.findViewById(R.id.detailOverview)
        private val actionRow: LinearLayout = view.findViewById(R.id.actionRow)
        private val pickerRow: LinearLayout = view.findViewById(R.id.pickerRow)
        private val seasonScroll: View = view.findViewById(R.id.seasonScroll)
        private val seasonRow: LinearLayout = view.findViewById(R.id.seasonRow)

        fun bind(d: JsonObject) {
            val posterUrl = appState.detailImageUrl(d, this@DetailFragment.itemId, "Primary", 360)
            detailPoster.visibility = if (!posterUrl.isNullOrBlank()) View.VISIBLE else View.GONE
            if (!posterUrl.isNullOrBlank()) detailPoster.loadPoster(posterUrl, 240, 360)

            val eyebrow = buildList {
                when (d.str("status")?.trim()?.lowercase()) {
                    "continuing" -> add("连载中")
                    "ended" -> add("已完结")
                }
                d.str("official_rating")?.takeIf { it.isNotBlank() }?.let { add(it) }
                d["studios"].arr().firstOrNull()?.obj()?.str("name")?.takeIf { it.isNotBlank() }?.let { add(it) }
            }.joinToString("  ·  ")
            detailEyebrow.visibility = if (eyebrow.isNotBlank()) View.VISIBLE else View.GONE
            detailEyebrow.text = eyebrow

            detailTitle.text = d.str("name").orEmpty()
            val runtime = d.dbl("runtime_secs") ?: 0.0
            detailMeta.text = buildList {
                d.dbl("rating")?.takeIf { it > 0 }?.let { add("★ %.1f".format(it)) }
                d.long("year")?.let { add(it.toString()) }
                if (runtime > 0) add("${(runtime / 60).toInt()} 分钟")
                d.strList("genres").take(3).takeIf { it.isNotEmpty() }?.let { add(it.joinToString(" / ")) }
            }.joinToString("  ·  ")
            detailOverview.text = d.str("overview").orEmpty()

            bindActions()
            bindPickers()
            bindSeasons()
        }

        private fun focusedChildIndex(row: LinearLayout): Int {
            for (i in 0 until row.childCount) {
                if (row.getChildAt(i).hasFocus()) return i
            }
            return -1
        }

        private fun addRowButton(row: LinearLayout, label: String, onClick: () -> Unit): Button {
            val btn = Button(ContextThemeWrapper(itemView.context, R.style.TvButton), null, 0).apply {
                text = label
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = resources.getDimensionPixelSize(R.dimen.tv_card_gap) }
            row.addView(btn, lp)
            return btn
        }

        fun bindActions() {
            val d = detailJson ?: return
            val keepFocusIdx = focusedChildIndex(actionRow)
            actionRow.removeAllViews()
            val resolvedType = d.str("type_") ?: initialType
            val title = d.str("name").orEmpty()

            if (resolvedType == "Series" || resolvedType == "Season") {
                val tg = targetEpisode
                val epTag = tg?.let { "S${it.seasonNo ?: 1}E${it.episodeNo ?: 1}" }
                val label = when {
                    tg == null -> "加载中…"
                    tg.resumeSecs > 0 -> "继续 $epTag"
                    else -> "播放 $epTag"
                }
                addRowButton(actionRow, label) { tg?.let { host?.openPlayer(TvRoute.Player(it.id, it.cardTitle)) } }
                if (tg != null && tg.resumeSecs > 0) {
                    addRowButton(actionRow, "从头播放") { host?.openPlayer(TvRoute.Player(tg.id, tg.cardTitle, fromStart = true)) }
                }
            } else if (resolvedType != "BoxSet") {
                val resume = d.dbl("resume_secs") ?: 0.0
                addRowButton(actionRow, if (resume > 0) "继续播放 ${fmtTime(resume)}" else "播放") {
                    launchMoviePlayer(title, fromStart = false)
                }
                if (resume > 0) addRowButton(actionRow, "从头播放") { launchMoviePlayer(title, fromStart = true) }
            }

            addRowButton(actionRow, if (isFavorite) "已收藏" else "收藏") { toggleFavorite() }
            if (resolvedType != "BoxSet") addRowButton(actionRow, if (isPlayed) "已看" else "标记已看") { togglePlayed() }

            if (keepFocusIdx in 0 until actionRow.childCount) {
                actionRow.getChildAt(keepFocusIdx).requestFocus()
            } else if (!didInitialFocus && actionRow.childCount > 0) {
                didInitialFocus = true
                actionRow.getChildAt(0).post { actionRow.getChildAt(0)?.requestFocus() }
            }
        }

        fun bindPickers() {
            val ctx = context ?: return
            val resolvedType = detailJson?.str("type_") ?: initialType
            val v = shownVersion()
            if (v == null || resolvedType == "Series" || resolvedType == "Season" || resolvedType == "BoxSet") {
                pickerRow.visibility = View.GONE
                return
            }
            val keepFocusIdx = focusedChildIndex(pickerRow)
            pickerRow.visibility = View.VISIBLE
            pickerRow.removeAllViews()

            val verLabel = pickedVersion?.resLabel() ?: "自动(${v.resLabel()})"
            addRowButton(pickerRow, "版本：$verLabel") {
                val opts = versions.map { "${it.resLabel()} · ${it.name}" }
                TvDialogs.showChoiceDialog(ctx, "选择版本", opts, versions.indexOfFirst { it.id == v.id }) { idx ->
                    pickedVersion = versions.getOrNull(idx) ?: return@showChoiceDialog
                    pickedAudioIdx = null; pickedSubIdx = null; subOff = false
                    refreshHeaderUi(updatePickers = true)
                }
            }

            val audios = v.of("Audio")
            val curAudio = audios.firstOrNull { it.index == pickedAudioIdx } ?: audios.firstOrNull { it.isDefault } ?: audios.firstOrNull()
            addRowButton(pickerRow, "音轨：${streamLabel(curAudio) ?: "默认"}") {
                if (audios.isEmpty()) { host?.showToast("该版本没有可选音轨"); return@addRowButton }
                TvDialogs.showChoiceDialog(ctx, "选择音轨", audios.map { streamLabel(it) ?: "音轨" }, audios.indexOf(curAudio)) { idx ->
                    pickedAudioIdx = audios.getOrNull(idx)?.index
                    refreshHeaderUi(updatePickers = true)
                }
            }

            val subs = v.of("Subtitle")
            val curSub = if (subOff) null else subs.firstOrNull { it.index == pickedSubIdx } ?: subs.firstOrNull { it.isDefault } ?: subs.firstOrNull()
            val subText = if (subOff) "关闭" else streamLabel(curSub) ?: if (subs.isEmpty()) "无" else "默认"
            addRowButton(pickerRow, "字幕：$subText") {
                if (subs.isEmpty()) { host?.showToast("该版本没有内封字幕"); return@addRowButton }
                val opts = subs.map { streamLabel(it) ?: "字幕" } + "关闭字幕"
                TvDialogs.showChoiceDialog(ctx, "选择字幕", opts, if (subOff) subs.size else subs.indexOf(curSub)) { idx ->
                    subOff = idx == subs.size
                    pickedSubIdx = if (subOff) null else subs.getOrNull(idx)?.index
                    refreshHeaderUi(updatePickers = true)
                }
            }

            if (keepFocusIdx in 0 until pickerRow.childCount) {
                pickerRow.getChildAt(keepFocusIdx).requestFocus()
            }
        }

        fun bindSeasons() {
            if (seasons.size <= 1) {
                seasonScroll.visibility = View.GONE
                return
            }
            val keepFocusIdx = focusedChildIndex(seasonRow)
            seasonScroll.visibility = View.VISIBLE
            seasonRow.removeAllViews()
            seasons.forEach { s ->
                val label = if (s.id == activeSeason?.id) "● ${s.name}" else s.name
                addRowButton(seasonRow, label) {
                    if (s.id != activeSeason?.id) {
                        activeSeason = s
                        refreshHeaderUi(updateSeasons = true)
                        viewLifecycleOwner.lifecycleScope.launch { loadSeasonEpisodes(s.id, null, detailJson) }
                    }
                }
            }
            if (keepFocusIdx in 0 until seasonRow.childCount) {
                seasonRow.getChildAt(keepFocusIdx).requestFocus()
            }
        }
    }

    private inner class ShelfHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val titleView: TextView = view.findViewById(R.id.rowTitle)
        private val metaView: TextView = view.findViewById(R.id.rowMeta)
        private val grid: HorizontalGridView = view.findViewById(R.id.rowList)

        private val posterAdapter = PosterCardAdapter(onClick = { c, _ ->
            when (val p = c.payload) {
                is Item -> host?.navigate(TvRoute.Detail(p.id, p.type.ifBlank { "Movie" }))
                is PersonInfo -> {
                    val pid = p.navId ?: p.id
                    host?.navigate(TvRoute.Person(pid, p.name, p.role, p.avatarUrl))
                }
            }
        })

        private val landscapeAdapter = LandscapeCardAdapter(onClick = { c, _ ->
            (c.payload as? Item)?.let { host?.navigate(TvRoute.Episode(it.id)) }
        })

        init {
            grid.itemAnimator = null
            grid.setRecycledViewPool(sharedPool)
            grid.setNumRows(1)
            grid.setHorizontalSpacing(resources.getDimensionPixelSize(R.dimen.tv_card_gap))
        }

        fun bind(shelf: ShelfModel) {
            titleView.text = shelf.title
            titleView.isFocusable = false
            titleView.isClickable = false
            if (shelf.meta.isNullOrBlank()) {
                metaView.visibility = View.GONE
            } else {
                metaView.visibility = View.VISIBLE
                metaView.text = shelf.meta
            }

            // Explicit fixed height prevents HorizontalGridView collapse & row overlap on TV boxes.
            val rowHeight = (
                if (shelf.isLandscape) resources.getDimensionPixelSize(R.dimen.tv_landscape_card_height)
                else resources.getDimensionPixelSize(R.dimen.tv_poster_height)
            ) + dp(74)
            val desiredHeight = rowHeight + grid.paddingTop + grid.paddingBottom
            grid.setRowHeight(rowHeight)
            if (grid.layoutParams.height != desiredHeight) {
                grid.layoutParams = grid.layoutParams.apply { height = desiredHeight }
            }

            if (shelf.isLandscape) {
                if (grid.adapter !== landscapeAdapter) grid.adapter = landscapeAdapter
                landscapeAdapter.submitList(shelf.landscapes)
            } else {
                if (grid.adapter !== posterAdapter) grid.adapter = posterAdapter
                posterAdapter.submitList(shelf.posters)
            }
        }
    }
}
