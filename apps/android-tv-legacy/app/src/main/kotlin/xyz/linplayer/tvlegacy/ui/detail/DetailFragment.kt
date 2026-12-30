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
    private data class PersonInfo(val id: String, val name: String, val role: String, val avatarUrl: String?)

    private val itemId: String get() = arguments?.getString(ARG_ITEM_ID).orEmpty()
    private val initialType: String get() = arguments?.getString(ARG_TYPE) ?: "Movie"

    private lateinit var detailBackdrop: ImageView
    private lateinit var detailSideImage: ImageView
    private lateinit var detailEyebrow: TextView
    private lateinit var detailTitle: TextView
    private lateinit var detailMeta: TextView
    private lateinit var detailOverview: TextView
    private lateinit var actionRow: LinearLayout
    private lateinit var pickerRow: LinearLayout
    private lateinit var seasonScroll: View
    private lateinit var seasonRow: LinearLayout
    private lateinit var shelvesContainer: LinearLayout
    private lateinit var stateContainer: View
    private lateinit var stateMessage: TextView
    private lateinit var stateAction: Button

    private val sharedPool = RecyclerView.RecycledViewPool()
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

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_detail, container, false)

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
        seasonScroll = view.findViewById(R.id.seasonScroll)
        seasonRow = view.findViewById(R.id.seasonRow)
        shelvesContainer = view.findViewById(R.id.shelvesContainer)
        stateContainer = view.findViewById(R.id.stateContainer)
        stateMessage = view.findViewById(R.id.stateMessage)
        stateAction = view.findViewById(R.id.stateAction)
        loadDetail()
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        detailBackdrop.clearGlide()
        detailSideImage.clearGlide()
        super.onDestroyView()
    }

    private fun loadDetail() {
        loadJob?.cancel()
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
                    bindHeader(d)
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

    private fun bindHeader(d: JsonObject) {
        val hasBackdrop = d.bool("has_backdrop") || !d.str("backdrop_url").isNullOrBlank()
        detailBackdrop.loadBackdrop(
            appState.detailImageUrl(d, itemId, if (hasBackdrop) "Backdrop" else "Primary", 540),
            640,
            360,
        )
        val fallbackPoster = if (!hasBackdrop) appState.detailImageUrl(d, itemId, "Primary", 360) else null
        detailSideImage.visibility = if (!fallbackPoster.isNullOrBlank()) View.VISIBLE else View.GONE
        if (!fallbackPoster.isNullOrBlank()) detailSideImage.loadPoster(fallbackPoster, 240, 360)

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
        rebuildActionButtons()
    }

    private fun loadMovieExtras() {
        viewLifecycleOwner.lifecycleScope.launch {
            launch {
                val media = appState.block("emby.itemMedia", buildJsonObject { put("item_id", JsonPrimitive(itemId)) }).valueOrNull
                versions = parseVersions(media)
                rebuildPickers()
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
        rebuildShelves()
    }

    private fun loadSeriesExtras(d: JsonObject) {
        pickerRow.visibility = View.GONE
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
            rebuildSeasonBar()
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
        rebuildActionButtons()
        rebuildShelves()
    }

    private fun loadBoxSetExtras() {
        pickerRow.visibility = View.GONE
        seasonScroll.visibility = View.GONE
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

    private fun addRowButton(row: LinearLayout, label: String, requestFocus: Boolean = false, onClick: () -> Unit) {
        val ctx = context ?: return
        val btn = Button(ContextThemeWrapper(ctx, R.style.TvButton), null, 0).apply {
            text = label
            setOnClickListener { onClick() }
        }
        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = resources.getDimensionPixelSize(R.dimen.tv_card_gap) }
        row.addView(btn, lp)
        if (requestFocus) btn.post { btn.requestFocus() }
    }

    private fun rebuildActionButtons() {
        val d = detailJson ?: return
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
            addRowButton(actionRow, label, requestFocus = true) {
                tg?.let { host?.openPlayer(TvRoute.Player(it.id, it.cardTitle)) }
            }
            if (tg != null && tg.resumeSecs > 0) {
                addRowButton(actionRow, "从头播放") { host?.openPlayer(TvRoute.Player(tg.id, tg.cardTitle, fromStart = true)) }
            }
        } else if (resolvedType != "BoxSet") {
            val resume = d.dbl("resume_secs") ?: 0.0
            addRowButton(actionRow, if (resume > 0) "继续播放 ${fmtTime(resume)}" else "播放", requestFocus = true) {
                launchMoviePlayer(title, fromStart = false)
            }
            if (resume > 0) addRowButton(actionRow, "从头播放") { launchMoviePlayer(title, fromStart = true) }
        }

        addRowButton(actionRow, if (isFavorite) "已收藏" else "收藏", requestFocus = resolvedType == "BoxSet") { toggleFavorite() }
        if (resolvedType != "BoxSet") addRowButton(actionRow, if (isPlayed) "已看" else "标记已看") { togglePlayed() }
    }

    private fun launchMoviePlayer(title: String, fromStart: Boolean) {
        // Only pass versionId when user explicitly picked one!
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

    private fun rebuildPickers() {
        val ctx = context ?: return
        val v = shownVersion()
        if (v == null) {
            pickerRow.visibility = View.GONE
            return
        }
        pickerRow.visibility = View.VISIBLE
        pickerRow.removeAllViews()

        val verLabel = pickedVersion?.resLabel() ?: "自动(${v.resLabel()})"
        addRowButton(pickerRow, "版本：$verLabel") {
            val opts = versions.map { "${it.resLabel()} · ${it.name}" }
            TvDialogs.showChoiceDialog(ctx, "选择版本", opts, versions.indexOfFirst { it.id == v.id }) { idx ->
                pickedVersion = versions.getOrNull(idx) ?: return@showChoiceDialog
                pickedAudioIdx = null; pickedSubIdx = null; subOff = false
                rebuildPickers()
            }
        }

        val audios = v.of("Audio")
        val curAudio = audios.firstOrNull { it.index == pickedAudioIdx } ?: audios.firstOrNull { it.isDefault } ?: audios.firstOrNull()
        addRowButton(pickerRow, "音轨：${streamLabel(curAudio) ?: "默认"}") {
            if (audios.isEmpty()) { host?.showToast("该版本没有可选音轨"); return@addRowButton }
            TvDialogs.showChoiceDialog(ctx, "选择音轨", audios.map { streamLabel(it) ?: "音轨" }, audios.indexOf(curAudio)) { idx ->
                pickedAudioIdx = audios.getOrNull(idx)?.index
                rebuildPickers()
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
                rebuildPickers()
            }
        }
    }

    private fun rebuildSeasonBar() {
        if (seasons.size <= 1) {
            seasonScroll.visibility = View.GONE
            return
        }
        seasonScroll.visibility = View.VISIBLE
        seasonRow.removeAllViews()
        seasons.forEach { s ->
            val label = if (s.id == activeSeason?.id) "● ${s.name}" else s.name
            addRowButton(seasonRow, label) {
                if (s.id != activeSeason?.id) {
                    activeSeason = s
                    rebuildSeasonBar()
                    viewLifecycleOwner.lifecycleScope.launch { loadSeasonEpisodes(s.id, null, detailJson) }
                }
            }
        }
    }

    private fun rebuildShelves() {
        val inflater = LayoutInflater.from(context ?: return)
        shelvesContainer.removeAllViews()

        if (episodes.isNotEmpty()) {
            val adapter = LandscapeCardAdapter(onClick = { c, _ ->
                (c.payload as? Item)?.let { host?.navigate(TvRoute.Episode(it.id)) }
            }).apply {
                submitList(episodes.map { ep ->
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
                })
            }
            addShelfRow(inflater, "剧集", "共 ${episodes.size} 集", adapter)
        }

        boxGroups.forEach { (label, list) ->
            val adapter = PosterCardAdapter(onClick = { c, _ ->
                (c.payload as? Item)?.let { host?.navigate(TvRoute.Detail(it.id, it.type.ifBlank { "Movie" })) }
            }).apply { submitList(list.map { it.toPosterCard() }) }
            addShelfRow(inflater, label, "共 ${list.size} 部", adapter)
        }

        if (castList.isNotEmpty()) {
            val adapter = PosterCardAdapter(onClick = { c, _ ->
                (c.payload as? PersonInfo)?.let { host?.navigate(TvRoute.Person(it.id, it.name, it.role, it.avatarUrl)) }
            }).apply {
                submitList(castList.map { p ->
                    PosterCardModel(p.id, p.name, p.role.takeIf { it.isNotBlank() }, p.avatarUrl, payload = p)
                })
            }
            addShelfRow(inflater, "演职人员", "共 ${castList.size} 位", adapter)
        }

        if (similarList.isNotEmpty()) {
            val adapter = PosterCardAdapter(onClick = { c, _ ->
                (c.payload as? Item)?.let { host?.navigate(TvRoute.Detail(it.id, it.type.ifBlank { "Movie" })) }
            }).apply { submitList(similarList.map { it.toPosterCard() }) }
            addShelfRow(inflater, "相似推荐", null, adapter)
        }
    }

    private fun addShelfRow(inflater: LayoutInflater, title: String, meta: String?, adapter: RecyclerView.Adapter<*>) {
        val rowView = inflater.inflate(R.layout.item_section_row, shelvesContainer, false)
        rowView.findViewById<TextView>(R.id.rowTitle).text = title
        val metaView = rowView.findViewById<TextView>(R.id.rowMeta)
        metaView.visibility = if (!meta.isNullOrBlank()) View.VISIBLE else View.GONE
        metaView.text = meta.orEmpty()
        val grid = rowView.findViewById<HorizontalGridView>(R.id.rowList)
        grid.itemAnimator = null
        grid.setRecycledViewPool(sharedPool)
        grid.setNumRows(1)
        grid.setHorizontalSpacing(resources.getDimensionPixelSize(R.dimen.tv_card_gap))
        grid.adapter = adapter
        shelvesContainer.addView(rowView)
    }

    private fun toggleFavorite() {
        val want = !isFavorite
        isFavorite = want
        rebuildActionButtons()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("emby.setFavorite", buildJsonObject { put("item_id", JsonPrimitive(itemId)); put("fav", JsonPrimitive(want)) })
            }.onFailure { isFavorite = !want; rebuildActionButtons(); appState.report(it) }
        }
    }

    private fun togglePlayed() {
        val want = !isPlayed
        isPlayed = want
        rebuildActionButtons()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("emby.setPlayed", buildJsonObject { put("item_id", JsonPrimitive(itemId)); put("played", JsonPrimitive(want)) })
            }.onFailure { isPlayed = !want; rebuildActionButtons(); appState.report(it) }
        }
    }

    private fun parsePeople(d: JsonObject): List<PersonInfo> {
        val seen = LinkedHashSet<String>()
        return d["people"].arr().mapNotNull { el ->
            val p = el.obj() ?: return@mapNotNull null
            val pid = p.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = p.str("name")?.trim().orEmpty()
            if (name.isEmpty() || !seen.add("$pid|${name.lowercase()}")) return@mapNotNull null
            val role = p.str("role")?.trim()?.takeIf { it.isNotBlank() } ?: when (p.str("type_")?.lowercase()) {
                "director" -> "导演"; "writer" -> "编剧"; "actor" -> "演员"; else -> ""
            }
            val direct = p.str("image_url")?.takeIf { it.isNotBlank() } ?: p.str("photo_url")?.takeIf { it.isNotBlank() }
            val avatar = direct?.let { appState.proxiedImage(it, 240) }
                ?: if (p.bool("has_primary")) appState.imageUrl(pid, "Primary", 240) else null
            PersonInfo(pid, name, role, avatar)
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
