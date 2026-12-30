package xyz.linplayer.tvlegacy.ui.library

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Block
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.Page
import xyz.linplayer.tvlegacy.data.View as MediaView
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.block
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.data.strList
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.LandscapeCardAdapter
import xyz.linplayer.tvlegacy.ui.common.LandscapeCardModel
import xyz.linplayer.tvlegacy.ui.common.PosterCardAdapter
import xyz.linplayer.tvlegacy.ui.common.PosterCardModel
import xyz.linplayer.tvlegacy.ui.common.TvDialogs

class LibraryFragment : BaseTvFragment() {

    companion object {
        private const val ARG_VIEW_ID = "view_id"
        private const val ARG_TITLE = "title"
        private const val PAGE_SIZE = 60

        private val SORTS = listOf(
            Triple("更新时间", "DateLastContentAdded", "Descending"),
            Triple("加入日期", "DateCreated", "Descending"),
            Triple("名称 A→Z", "SortName", "Ascending"),
            Triple("名称 Z→A", "SortName", "Descending"),
            Triple("评分", "CommunityRating", "Descending"),
            Triple("上映日期", "PremiereDate", "Descending"),
            Triple("年份", "ProductionYear", "Descending"),
        )

        private val PLAYED_STATES = listOf(
            "全部" to null,
            "未看" to false,
            "已看" to true,
        )

        fun newInstance(viewId: String?, title: String): LibraryFragment = LibraryFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_VIEW_ID, viewId)
                putString(ARG_TITLE, title)
            }
        }
    }

    private val viewId: String? get() = arguments?.getString(ARG_VIEW_ID)?.takeIf { it.isNotBlank() }
    private val pageTitleArg: String get() = arguments?.getString(ARG_TITLE).orEmpty()

    private lateinit var pageTitle: TextView
    private lateinit var pageSubtitle: TextView
    private lateinit var filterScroll: View
    private lateinit var filterBar: LinearLayout
    private lateinit var gridView: VerticalGridView
    private lateinit var stateContainer: View
    private lateinit var stateMessage: TextView
    private lateinit var stateAction: Button

    private var pickerAdapter: LandscapeCardAdapter? = null
    private var posterAdapter: PosterCardAdapter? = null

    private var sortIdx = 0
    private var selectedGenre: String? = null
    private var selectedYear: Long? = null
    private var playedIdx = 0

    private var availableGenres: List<String> = emptyList()
    private var availableYears: List<Long> = emptyList()

    private val loadedItems = ArrayList<Item>()
    private var totalCount: Long? = null
    private var isLoadingMore = false
    private var initialFocusRequested = false
    private var fetchJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_grid_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pageTitle = view.findViewById(R.id.pageTitle)
        pageSubtitle = view.findViewById(R.id.pageSubtitle)
        filterScroll = view.findViewById(R.id.filterScroll)
        filterBar = view.findViewById(R.id.filterBar)
        gridView = view.findViewById(R.id.gridView)
        stateContainer = view.findViewById(R.id.stateContainer)
        stateMessage = view.findViewById(R.id.stateMessage)
        stateAction = view.findViewById(R.id.stateAction)

        gridView.itemAnimator = null
        val gap = resources.getDimensionPixelSize(R.dimen.tv_card_gap)
        gridView.setHorizontalSpacing(gap)
        gridView.setVerticalSpacing(gap)

        if (viewId == null) {
            setupPickerMode()
        } else {
            setupWallMode(viewId!!)
        }
    }

    override fun onDestroyView() {
        fetchJob?.cancel()
        super.onDestroyView()
    }

    // ---------------------------------------------------------------- Picker Mode (viewId == null)

    private fun setupPickerMode() {
        pageTitle.text = "媒体库"
        pageSubtitle.text = "选择一个库（长按可屏蔽）"
        filterScroll.visibility = View.GONE

        pickerAdapter = LandscapeCardAdapter(
            onClick = { card, _ ->
                val v = card.payload as? MediaView ?: return@LandscapeCardAdapter
                host?.navigate(TvRoute.Library(v.id, v.name))
            },
            onLongClick = { card, _ ->
                val v = card.payload as? MediaView ?: return@LandscapeCardAdapter
                val isBlocked = card.rightBadge == "已屏蔽"
                confirmToggleBlockLibrary(v, isBlocked)
            },
            cardWidthDp = 212,
            cardHeightDp = 119,
        )
        updateGridColumns(
            cardWidthPx = (212 * resources.displayMetrics.density).toInt(),
            minCols = 3,
            maxCols = 4,
            fallbackCols = 4,
        )
        gridView.adapter = pickerAdapter
        loadLibraries()
    }

    private fun loadLibraries() {
        fetchJob?.cancel()
        showState("正在加载媒体库…", showButton = false)
        fetchJob = viewLifecycleOwner.lifecycleScope.launch {
            val viewsRes = appState.block(
                "emby.views",
                buildJsonObject { put("include_blocked", JsonPrimitive(true)) },
            )
            val blockedIds = runCatching { appState.call("emby.blockedList") }
                .getOrNull().arr().mapNotNull { it.obj().str("id") }.toSet()

            when (viewsRes) {
                is Block.Fail -> showState("加载失败：${viewsRes.message}", showButton = true) { loadLibraries() }
                is Block.Ok -> {
                    val list = MediaView.list(viewsRes.value)
                    if (list.isEmpty()) {
                        showState("当前账号下没有媒体库", showButton = true, buttonText = "去服务器页") {
                            host?.nav?.rail(TvRoute.Servers)
                        }
                    } else {
                        hideState()
                        pickerAdapter?.submitList(
                            list.map { lib ->
                                val isBlocked = lib.id in blockedIds
                                LandscapeCardModel(
                                    id = lib.id,
                                    title = lib.name,
                                    subtitle = lib.collectionType,
                                    imageUrl = appState.viewImageUrl(lib, 220),
                                    rightBadge = if (isBlocked) "已屏蔽" else null,
                                    dimmed = isBlocked,
                                    payload = lib,
                                )
                            }
                        )
                        requestInitialGridFocus()
                    }
                }
                else -> Unit
            }
        }
    }

    private fun confirmToggleBlockLibrary(lib: MediaView, currentlyBlocked: Boolean) {
        val ctx = context ?: return
        val title = if (currentlyBlocked) "解除屏蔽「${lib.name}」" else "屏蔽「${lib.name}」"
        val msg = if (currentlyBlocked) {
            "解除屏蔽后该库将重新显示在首页。"
        } else {
            "屏蔽后首页不再显示该库，仍可在此处解除。"
        }
        TvDialogs.showConfirmDialog(ctx, title, msg) {
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    appState.call(
                        "emby.setBlocked",
                        buildJsonObject {
                            put("id", JsonPrimitive(lib.id))
                            put("name", JsonPrimitive(lib.name))
                            put("blocked", JsonPrimitive(!currentlyBlocked))
                        },
                    )
                }.onSuccess {
                    host?.showToast(if (currentlyBlocked) "已解除屏蔽" else "已屏蔽「${lib.name}」")
                    loadLibraries()
                }.onFailure { appState.report(it) }
            }
        }
    }

    // ---------------------------------------------------------------- Poster Wall Mode (viewId != null)

    private fun setupWallMode(parentId: String) {
        pageTitle.text = pageTitleArg.ifBlank { "媒体库" }
        filterScroll.visibility = View.VISIBLE

        posterAdapter = PosterCardAdapter(
            onClick = { card, _ ->
                val item = card.payload as? Item ?: return@PosterCardAdapter
                val route = if (item.isEpisode) TvRoute.Episode(item.id)
                else TvRoute.Detail(item.id, item.type.ifBlank { "Movie" })
                host?.navigate(route)
            },
            onFocus = { _, pos ->
                if (pos >= loadedItems.size - 12) {
                    loadNextPage(parentId)
                }
            },
        )
        updateGridColumns(
            cardWidthPx = resources.getDimensionPixelSize(R.dimen.tv_poster_width),
            minCols = 5,
            maxCols = 7,
            fallbackCols = 6,
        )
        gridView.adapter = posterAdapter

        rebuildFilterBar(parentId)
        loadFacets(parentId)
        reloadWall(parentId)
    }

    private fun loadFacets(parentId: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val res = appState.block(
                "emby.getFilters",
                buildJsonObject { put("parent_id", JsonPrimitive(parentId)) },
            )
            if (res is Block.Ok) {
                val o = res.value.obj()
                availableGenres = o.strList("genres")
                availableYears = o?.get("years").arr().mapNotNull {
                    (it as? JsonPrimitive)?.content?.toLongOrNull()
                }
            }
        }
    }

    private fun rebuildFilterBar(parentId: String) {
        val ctx = context ?: return
        filterBar.removeAllViews()
        val gap = resources.getDimensionPixelSize(R.dimen.tv_card_gap)

        fun addFilterBtn(text: String, onClick: () -> Unit) {
            val btn = Button(ctx, null, 0, R.style.TvButton).apply {
                this.text = text
                isFocusable = true
                isClickable = true
                FocusEffects.bind(this)
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = gap }
            filterBar.addView(btn, lp)
        }

        addFilterBtn("排序：${SORTS[sortIdx].first}") {
            TvDialogs.showChoiceDialog(ctx, "排序方式", SORTS.map { it.first }, sortIdx) { idx ->
                if (idx != sortIdx) {
                    sortIdx = idx
                    rebuildFilterBar(parentId)
                    reloadWall(parentId)
                }
            }
        }

        addFilterBtn("类型：${selectedGenre ?: "全部"}") {
            val opts = listOf("全部类型") + availableGenres
            val cur = selectedGenre?.let { availableGenres.indexOf(it) + 1 } ?: 0
            TvDialogs.showChoiceDialog(ctx, "选择类型", opts, cur) { idx ->
                val next = if (idx == 0) null else availableGenres.getOrNull(idx - 1)
                if (next != selectedGenre) {
                    selectedGenre = next
                    rebuildFilterBar(parentId)
                    reloadWall(parentId)
                }
            }
        }

        addFilterBtn("年份：${selectedYear?.toString() ?: "全部"}") {
            val opts = listOf("全部年份") + availableYears.map { it.toString() }
            val cur = selectedYear?.let { availableYears.indexOf(it) + 1 } ?: 0
            TvDialogs.showChoiceDialog(ctx, "选择年份", opts, cur) { idx ->
                val next = if (idx == 0) null else availableYears.getOrNull(idx - 1)
                if (next != selectedYear) {
                    selectedYear = next
                    rebuildFilterBar(parentId)
                    reloadWall(parentId)
                }
            }
        }

        addFilterBtn("状态：${PLAYED_STATES[playedIdx].first}") {
            TvDialogs.showChoiceDialog(ctx, "观看状态", PLAYED_STATES.map { it.first }, playedIdx) { idx ->
                if (idx != playedIdx) {
                    playedIdx = idx
                    rebuildFilterBar(parentId)
                    reloadWall(parentId)
                }
            }
        }

        if (selectedGenre != null || selectedYear != null || playedIdx != 0) {
            addFilterBtn("清除筛选") {
                selectedGenre = null
                selectedYear = null
                playedIdx = 0
                rebuildFilterBar(parentId)
                reloadWall(parentId)
            }
        }
    }

    private fun reloadWall(parentId: String) {
        fetchJob?.cancel()
        loadedItems.clear()
        totalCount = null
        isLoadingMore = false
        posterAdapter?.submitList(emptyList())
        showState("正在加载…", showButton = false)
        fetchJob = viewLifecycleOwner.lifecycleScope.launch {
            fetchPage(parentId, offset = 0)
        }
    }

    private fun loadNextPage(parentId: String) {
        val tot = totalCount ?: return
        if (isLoadingMore || loadedItems.size >= tot) return
        isLoadingMore = true
        viewLifecycleOwner.lifecycleScope.launch {
            fetchPage(parentId, offset = loadedItems.size)
            isLoadingMore = false
        }
    }

    private suspend fun fetchPage(parentId: String, offset: Int) {
        val (_, by, order) = SORTS[sortIdx]
        val queryObj = buildJsonObject {
            put("start_index", JsonPrimitive(offset))
            put("limit", JsonPrimitive(PAGE_SIZE))
            put("sort_by", JsonPrimitive(by))
            put("sort_order", JsonPrimitive(order))
            selectedGenre?.let { put("genres", JsonArray(listOf(JsonPrimitive(it)))) }
            selectedYear?.let { put("years", JsonArray(listOf(JsonPrimitive(it)))) }
            PLAYED_STATES[playedIdx].second?.let { put("played", JsonPrimitive(it)) }
        }
        val args = buildJsonObject {
            put("parent_id", JsonPrimitive(parentId))
            put("query", queryObj)
        }

        when (val res = appState.block("emby.listItemsPage", args)) {
            is Block.Fail -> {
                if (offset == 0) {
                    showState("加载失败：${res.message}", showButton = true) { reloadWall(parentId) }
                } else {
                    host?.showToast("加载更多失败")
                }
            }
            is Block.Ok -> {
                val page = Page.from(res.value)
                totalCount = page.total
                pageSubtitle.text = totalCount?.let { "共 $it 项" }.orEmpty()
                if (offset == 0 && page.items.isEmpty()) {
                    showState("当前筛选条件下没有内容", showButton = true, buttonText = "刷新") {
                        reloadWall(parentId)
                    }
                    return
                }
                hideState()
                val cards = page.items.map { item ->
                    PosterCardModel(
                        id = item.id,
                        title = item.cardTitle,
                        subtitle = item.year?.toString(),
                        imageUrl = appState.itemImageUrl(item, "Primary", 360),
                        ratingText = item.rating?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
                        statusBadge = when {
                            item.played -> "已看"
                            item.unplayed > 0 -> item.unplayed.toString()
                            else -> null
                        },
                        payload = item,
                    )
                }
                if (offset == 0) {
                    loadedItems.clear()
                    loadedItems.addAll(page.items)
                    posterAdapter?.submitList(cards)
                    requestInitialGridFocus()
                } else {
                    loadedItems.addAll(page.items)
                    posterAdapter?.appendList(cards)
                }
            }
            else -> Unit
        }
    }

    private fun updateGridColumns(
        cardWidthPx: Int,
        minCols: Int,
        maxCols: Int,
        fallbackCols: Int,
    ) {
        gridView.setNumColumns(fallbackCols)
        gridView.post {
            if (!isAdded) return@post
            val availWidth = gridView.width - gridView.paddingLeft - gridView.paddingRight
            if (availWidth <= 0) return@post
            val gapPx = resources.getDimensionPixelSize(R.dimen.tv_card_gap)
            if (cardWidthPx <= 0) return@post
            val cols = ((availWidth + gapPx) / (cardWidthPx + gapPx)).coerceIn(minCols, maxCols)
            gridView.setNumColumns(cols)
        }
    }

    private fun requestInitialGridFocus() {
        if (initialFocusRequested) return
        initialFocusRequested = true
        gridView.post {
            if (!isAdded || gridView.hasFocus()) return@post
            val firstCard = gridView.getChildAt(0)
            if (firstCard != null) {
                firstCard.requestFocus()
            } else {
                gridView.requestFocus()
            }
        }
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
        stateAction.setOnClickListener { onClick?.invoke() }
    }

    private fun hideState() {
        stateContainer.visibility = View.GONE
    }
}
