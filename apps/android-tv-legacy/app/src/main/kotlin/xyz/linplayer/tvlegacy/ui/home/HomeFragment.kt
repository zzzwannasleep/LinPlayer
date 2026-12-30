package xyz.linplayer.tvlegacy.ui.home

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Account
import xyz.linplayer.tvlegacy.data.Block
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.View as MediaView
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.block
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.HorizontalRowAdapter
import xyz.linplayer.tvlegacy.ui.common.LandscapeCardModel
import xyz.linplayer.tvlegacy.ui.common.PosterCardModel
import xyz.linplayer.tvlegacy.ui.common.SectionRowModel
import xyz.linplayer.tvlegacy.ui.common.TvDialogs
import xyz.linplayer.tvlegacy.ui.common.clearGlide
import xyz.linplayer.tvlegacy.ui.common.loadBackdrop

class HomeFragment : BaseTvFragment() {

    companion object {
        fun newInstance(): HomeFragment = HomeFragment()
    }

    private lateinit var heroBackdrop: ImageView
    private lateinit var heroTitle: TextView
    private lateinit var heroMeta: TextView
    private lateinit var heroOverview: TextView
    private lateinit var shelvesGrid: VerticalGridView
    private lateinit var stateContainer: View
    private lateinit var stateMessage: TextView
    private lateinit var stateAction: Button

    private lateinit var rowAdapter: HorizontalRowAdapter

    private var heroDebounceJob: Job? = null
    private var lastBackdropUrl: String? = null
    private var loadJob: Job? = null

    private var resumeItems: List<Item> = emptyList()
    private var viewsList: List<MediaView> = emptyList()
    private val latestByView = LinkedHashMap<String, List<Item>>()
    private var collections: List<Item> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_home, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        heroBackdrop = view.findViewById(R.id.heroBackdrop)
        heroTitle = view.findViewById(R.id.heroTitle)
        heroMeta = view.findViewById(R.id.heroMeta)
        heroOverview = view.findViewById(R.id.heroOverview)
        shelvesGrid = view.findViewById(R.id.homeShelves)
        stateContainer = view.findViewById(R.id.stateContainer)
        stateMessage = view.findViewById(R.id.stateMessage)
        stateAction = view.findViewById(R.id.stateAction)

        rowAdapter = HorizontalRowAdapter(
            onPosterClick = { _, card -> handlePosterClick(card) },
            onPosterLongClick = { _, card -> (card.payload as? Item)?.let { showItemMenu(it) } },
            onPosterFocus = { _, card -> updateHeroFromPayload(card.payload, card.title, card.subtitle, card.imageUrl) },
            onLandscapeClick = { _, card -> handleLandscapeClick(card) },
            onLandscapeLongClick = { _, card -> (card.payload as? Item)?.let { showItemMenu(it) } },
            onLandscapeFocus = { _, card -> updateHeroFromPayload(card.payload, card.title, card.subtitle, card.imageUrl) },
        )

        shelvesGrid.itemAnimator = null
        shelvesGrid.setNumColumns(1)
        shelvesGrid.adapter = rowAdapter

        stateAction.setOnClickListener { loadHome() }

        viewLifecycleOwner.lifecycleScope.launch {
            appState.invalidate.collect { scope ->
                if (scope == "all" || scope == "home" || scope == "accounts" || scope == "resume") {
                    loadHome()
                }
            }
        }

        loadHome()
    }

    override fun onDestroyView() {
        heroDebounceJob?.cancel()
        loadJob?.cancel()
        heroBackdrop.clearGlide()
        super.onDestroyView()
    }

    private fun loadHome() {
        loadJob?.cancel()
        val activeSource = appState.activeSource.value
        if (activeSource != null) {
            loadPluginSourceHome(activeSource)
            return
        }
        loadEmbyHome()
    }

    private fun loadEmbyHome() {
        showState("正在加载首页…", showButton = false)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            var resumeRaw: List<Item> = emptyList()
            var nextUpRaw: List<Item> = emptyList()
            latestByView.clear()

            val j1 = launch {
                val res = appState.block("emby.listResume", buildJsonObject { put("limit", JsonPrimitive(20)) })
                if (res is Block.Ok) resumeRaw = Item.list(res.value)
            }
            val j2 = launch {
                val res = appState.block("emby.listNextUp", buildJsonObject { put("limit", JsonPrimitive(20)) })
                if (res is Block.Ok) nextUpRaw = Item.list(res.value)
            }
            val j3 = launch {
                val res = appState.block("emby.views")
                if (res is Block.Ok) {
                    viewsList = MediaView.list(res.value)
                    appState.updateLibraries(viewsList)
                }
            }
            val j4 = launch {
                val res = appState.block("emby.listCollections")
                if (res is Block.Ok) collections = Item.list(res.value)
            }

            j1.join()
            j2.join()
            resumeItems = mergeResumeAndNextUp(resumeRaw, nextUpRaw)
            appState.updateResumeItems(resumeItems)

            j3.join()
            j4.join()

            renderEmbyShelves()

            // Concurrently load latest items for each library
            viewsList.forEach { v ->
                launch {
                    val args = buildJsonObject {
                        put("parent_id", JsonPrimitive(v.id))
                        put("limit", JsonPrimitive(20))
                    }
                    val res = appState.block("emby.listLatest", args)
                    if (res is Block.Ok) {
                        val list = Item.list(res.value)
                        if (list.isNotEmpty()) {
                            latestByView[v.id] = list
                            renderEmbyShelves()
                        }
                    }
                }
            }
        }
    }

    private fun renderEmbyShelves() {
        val rows = ArrayList<SectionRowModel>()

        if (resumeItems.isNotEmpty()) {
            rows.add(
                SectionRowModel(
                    id = "resume",
                    title = "继续观看",
                    isLandscape = true,
                    landscapes = resumeItems.map { item ->
                        LandscapeCardModel(
                            id = item.id,
                            title = item.cardTitle,
                            subtitle = item.cardSub ?: item.name.takeIf { it != item.cardTitle },
                            imageUrl = appState.itemImageUrl(item, "Backdrop", 360),
                            topBadge = if (item.seasonNo != null && item.episodeNo != null) {
                                "S${item.seasonNo}E${item.episodeNo}"
                            } else {
                                null
                            },
                            progress = if (item.resumeSecs > 0) item.progress else 0f,
                            payload = item,
                        )
                    },
                )
            )
        }

        if (viewsList.isNotEmpty()) {
            rows.add(
                SectionRowModel(
                    id = "libraries",
                    title = "媒体库",
                    isLandscape = true,
                    landscapes = viewsList.map { v ->
                        LandscapeCardModel(
                            id = v.id,
                            title = v.name,
                            subtitle = v.collectionType,
                            imageUrl = appState.viewImageUrl(v, 220),
                            payload = v,
                        )
                    },
                    onTitleClick = { host?.navigate(TvRoute.Library()) },
                )
            )
        }

        viewsList.forEach { v ->
            val items = latestByView[v.id].orEmpty()
            if (items.isNotEmpty()) {
                rows.add(
                    SectionRowModel(
                        id = "latest.${v.id}",
                        title = "最新 · ${v.name}",
                        isLandscape = false,
                        posters = items.map { it.toPosterModel() },
                        onTitleClick = { host?.navigate(TvRoute.Library(v.id, v.name)) },
                    )
                )
            }
        }

        if (collections.isNotEmpty()) {
            rows.add(
                SectionRowModel(
                    id = "collections",
                    title = "合集",
                    isLandscape = false,
                    posters = collections.map { it.toPosterModel() },
                )
            )
        }

        if (rows.isEmpty()) {
            if (appState.session.value == null) {
                showState("尚未连接服务器，请先添加或切换服务器", showButton = true, buttonText = "去服务器页") {
                    host?.nav?.rail(TvRoute.Servers)
                }
            } else {
                showState("这台服务器上暂时没有内容", showButton = true, buttonText = "重试") {
                    loadHome()
                }
            }
            return
        }

        hideState()
        rowAdapter.submitRows(rows)

        if (heroTitle.text.isNullOrBlank()) {
            val firstItem = resumeItems.firstOrNull()
                ?: latestByView.values.firstOrNull()?.firstOrNull()
                ?: collections.firstOrNull()
            if (firstItem != null) {
                updateHeroFromItem(firstItem, immediate = true)
            } else {
                heroTitle.text = appState.activeAccount.value?.name ?: "LinPlayer"
                heroMeta.text = "媒体库共 ${viewsList.size} 个"
                heroOverview.text = ""
            }
        }
    }

    private fun loadPluginSourceHome(account: Account) {
        showState("正在加载「${account.name}」…", showButton = false)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val sid = account.server
            val args = buildJsonObject { put("server_id", JsonPrimitive(sid)) }
            val cont = runCatching { appState.call("source.continueWatching", args) }
                .getOrNull().arr().mapNotNull { it.obj() }
            val caps = runCatching { appState.call("source.caps", args) }.getOrNull().obj()
            val home = if (caps.bool("home")) {
                runCatching { appState.call("source.home", args) }.getOrNull().obj()
            } else {
                null
            }

            val rows = ArrayList<SectionRowModel>()
            if (cont.isNotEmpty()) {
                val cards = cont.take(12).mapNotNull { c ->
                    val ref = c["ref"].obj() ?: return@mapNotNull null
                    val it = ref["item"].obj() ?: return@mapNotNull null
                    val id = it.str("id") ?: return@mapNotNull null
                    val poster = it.str("poster") ?: it.str("poster_url")
                    PosterCardModel(
                        id = id,
                        title = it.str("title") ?: "",
                        subtitle = ref.str("episodeName"),
                        imageUrl = appState.proxiedImage(poster, 330),
                        payload = SourceContinuePayload(
                            serverId = sid,
                            itemId = id,
                            lineId = ref.str("lineId"),
                            episodeId = ref.str("episodeId"),
                            pos = c.dbl("position_secs") ?: 0.0,
                        ),
                    )
                }
                if (cards.isNotEmpty()) {
                    rows.add(SectionRowModel(id = "src.cont", title = "继续观看", posters = cards))
                }
            }

            val cats = home?.get("categories").arr().mapNotNull { it.obj() }
            if (cats.isNotEmpty()) {
                rows.add(
                    SectionRowModel(
                        id = "src.cats",
                        title = "分类",
                        isLandscape = true,
                        landscapes = cats.mapIndexed { idx, c ->
                            LandscapeCardModel(
                                id = c.str("id") ?: "cat_$idx",
                                title = c.str("name") ?: "分类",
                                payload = SourceCategoryPayload(sid, c.toString()),
                            )
                        },
                    )
                )
            }

            val rec = home?.get("recommended").arr().mapNotNull { it.obj() }
            if (rec.isNotEmpty()) {
                rows.add(
                    SectionRowModel(
                        id = "src.rec",
                        title = "推荐",
                        posters = rec.mapNotNull { o ->
                            val id = o.str("id") ?: return@mapNotNull null
                            val poster = o.str("poster") ?: o.str("poster_url")
                            PosterCardModel(
                                id = id,
                                title = o.str("title") ?: "",
                                subtitle = o.str("remarks"),
                                imageUrl = appState.proxiedImage(poster, 330),
                                payload = SourceItemPayload(o.str("source") ?: sid, id),
                            )
                        },
                    )
                )
            }

            heroTitle.text = account.name
            heroMeta.text = "扩展数据源"
            heroOverview.text = if (rows.isEmpty()) "该数据源暂无首页内容，可使用搜索查找影视。" else ""

            if (rows.isEmpty()) {
                showState("这个数据源没有首页，去搜索页查找内容", showButton = true, buttonText = "去搜索") {
                    host?.nav?.rail(TvRoute.Search)
                }
            } else {
                hideState()
                rowAdapter.submitRows(rows)
            }
        }
    }

    private fun handlePosterClick(card: PosterCardModel) {
        when (val p = card.payload) {
            is Item -> openItem(p)
            is SourceContinuePayload -> host?.navigate(
                TvRoute.SourceDetail(p.serverId, p.itemId, p.lineId, p.episodeId, p.pos)
            )
            is SourceItemPayload -> host?.navigate(TvRoute.SourceDetail(p.serverId, p.itemId))
        }
    }

    private fun handleLandscapeClick(card: LandscapeCardModel) {
        when (val p = card.payload) {
            is Item -> openItem(p)
            is MediaView -> host?.navigate(TvRoute.Library(p.id, p.name))
            is SourceCategoryPayload -> host?.navigate(TvRoute.SourceCategory(p.serverId, p.catJson))
        }
    }

    private fun openItem(item: Item) {
        val route = if (item.isEpisode) {
            TvRoute.Episode(item.id)
        } else {
            TvRoute.Detail(item.id, item.type.ifBlank { "Movie" })
        }
        host?.navigate(route)
    }

    private fun updateHeroFromPayload(payload: Any?, fallbackTitle: String, fallbackSub: String?, fallbackImg: String?) {
        if (payload is Item) {
            updateHeroFromItem(payload, immediate = false)
            return
        }
        heroTitle.text = fallbackTitle
        heroMeta.text = fallbackSub.orEmpty()
        heroOverview.text = ""
        scheduleHeroBackdrop(fallbackImg, immediate = false)
    }

    private fun updateHeroFromItem(item: Item, immediate: Boolean) {
        heroTitle.text = item.cardTitle
        val metaBits = buildList {
            item.year?.let { add(it.toString()) }
            item.rating?.takeIf { it > 0 }?.let { add("★ %.1f".format(it)) }
            item.cardSub?.takeIf { it != item.year?.toString() }?.let { add(it) }
            if (item.genres.isNotEmpty()) add(item.genres.take(3).joinToString(" / "))
        }
        heroMeta.text = metaBits.joinToString("  ·  ")
        heroOverview.text = item.overview.orEmpty()
        val url = appState.itemImageUrl(item, "Backdrop", 540)
            ?: appState.itemImageUrl(item, "Primary", 540)
        scheduleHeroBackdrop(url, immediate)
    }

    private fun scheduleHeroBackdrop(url: String?, immediate: Boolean) {
        if (url == lastBackdropUrl) return
        heroDebounceJob?.cancel()
        if (immediate) {
            lastBackdropUrl = url
            heroBackdrop.loadBackdrop(url, 960, 540)
            return
        }
        heroDebounceJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(300L)
            lastBackdropUrl = url
            heroBackdrop.loadBackdrop(url, 960, 540)
        }
    }

    private fun showItemMenu(item: Item) {
        val ctx = context ?: return
        val options = listOf(
            "查看详情",
            if (item.played) "标记未看" else "标记已看",
            "加入/取消收藏",
            "屏蔽此条目",
        )
        TvDialogs.showChoiceDialog(ctx, item.cardTitle, options) { idx ->
            when (idx) {
                0 -> openItem(item)
                1 -> viewLifecycleOwner.lifecycleScope.launch {
                    runCatching {
                        appState.call(
                            "emby.setPlayed",
                            buildJsonObject {
                                put("item_id", JsonPrimitive(item.id))
                                put("played", JsonPrimitive(!item.played))
                            },
                        )
                    }.onSuccess {
                        host?.showToast(if (item.played) "已标记未看" else "已标记已看")
                        loadHome()
                    }.onFailure { appState.report(it) }
                }
                2 -> viewLifecycleOwner.lifecycleScope.launch {
                    runCatching {
                        appState.call(
                            "emby.setFavorite",
                            buildJsonObject {
                                put("item_id", JsonPrimitive(item.id))
                                put("fav", JsonPrimitive(true))
                            },
                        )
                    }.onSuccess { host?.showToast("已更新收藏") }
                        .onFailure { appState.report(it) }
                }
                3 -> TvDialogs.showConfirmDialog(
                    ctx,
                    "屏蔽「${item.cardTitle}」",
                    "屏蔽后将不再出现在首页与媒体库中。",
                    confirmText = "屏蔽",
                ) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        runCatching {
                            appState.call(
                                "emby.setBlocked",
                                buildJsonObject {
                                    put("id", JsonPrimitive(item.seriesId ?: item.id))
                                    put("name", JsonPrimitive(item.cardTitle))
                                    put("blocked", JsonPrimitive(true))
                                },
                            )
                        }.onSuccess {
                            host?.showToast("已屏蔽")
                            loadHome()
                        }.onFailure { appState.report(it) }
                    }
                }
            }
        }
    }

    private fun Item.toPosterModel(): PosterCardModel = PosterCardModel(
        id = id,
        title = cardTitle,
        subtitle = cardSub,
        imageUrl = appState.itemImageUrl(this, "Primary", 360),
        ratingText = rating?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
        statusBadge = when {
            played -> "已看"
            unplayed > 0 -> unplayed.toString()
            else -> null
        },
        payload = this,
    )

    private fun mergeResumeAndNextUp(resume: List<Item>, nextUp: List<Item>): List<Item> {
        val seenIds = HashSet<String>()
        val seenSeries = HashSet<String>()
        val out = ArrayList<Item>()
        resume.forEach { it ->
            if (it.id.isNotEmpty() && seenIds.add(it.id)) {
                it.seriesId?.takeIf { s -> s.isNotBlank() }?.let { seenSeries.add(it) }
                out.add(it)
            }
        }
        nextUp.forEach { it ->
            val sid = it.seriesId?.takeIf { s -> s.isNotBlank() }
            if (it.id.isNotEmpty() && (sid == null || sid !in seenSeries) && seenIds.add(it.id)) {
                if (sid != null) seenSeries.add(sid)
                out.add(it)
            }
        }
        return out
    }

    private fun showState(
        msg: String,
        showButton: Boolean,
        buttonText: String = "重试",
        onClick: (() -> Unit)? = null,
    ) {
        stateContainer.visibility = View.VISIBLE
        stateMessage.text = msg
        stateAction.visibility = if (showButton) View.VISIBLE else View.GONE
        stateAction.text = buttonText
        stateAction.setOnClickListener { onClick?.invoke() ?: loadHome() }
    }

    private fun hideState() {
        stateContainer.visibility = View.GONE
    }

    private data class SourceContinuePayload(
        val serverId: String,
        val itemId: String,
        val lineId: String?,
        val episodeId: String?,
        val pos: Double,
    )

    private data class SourceCategoryPayload(val serverId: String, val catJson: String)
    private data class SourceItemPayload(val serverId: String, val itemId: String)
}
