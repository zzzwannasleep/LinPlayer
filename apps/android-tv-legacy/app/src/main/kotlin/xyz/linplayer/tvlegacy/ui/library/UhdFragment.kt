package xyz.linplayer.tvlegacy.ui.library

import android.os.Bundle
import android.view.ContextThemeWrapper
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
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Block
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.Page
import xyz.linplayer.tvlegacy.data.PageCache
import xyz.linplayer.tvlegacy.data.View as MediaView
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.block
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.PosterCardAdapter
import xyz.linplayer.tvlegacy.ui.common.PosterCardModel
import xyz.linplayer.tvlegacy.ui.common.TvDialogs

/**
 * UHD 4K Hub:
 * - Category switcher across UHD collections + paginated 4K poster grid
 * - Quick UHD actions: Traffic & Subscription summary, Switch/Sync Lines, Hall Mode (Normal/Anime)
 */
class UhdFragment : BaseTvFragment() {

    companion object {
        private const val PAGE_SIZE = 60
        private const val GIB = 1073741824.0
        fun newInstance(): UhdFragment = UhdFragment()
    }

    private data class UhdLine(val index: Int, val id: String, val name: String, val active: Boolean)

    private lateinit var pageTitle: TextView
    private lateinit var pageSubtitle: TextView
    private lateinit var filterScroll: View
    private lateinit var filterBar: LinearLayout
    private lateinit var infoBanner: TextView
    private lateinit var gridView: VerticalGridView
    private lateinit var stateContainer: View
    private lateinit var stateMessage: TextView
    private lateinit var stateAction: Button

    private lateinit var posterAdapter: PosterCardAdapter

    private var viewsList: List<MediaView> = emptyList()
    private var selectedViewIdx = 0
    private var uhdServerId = ""
    private var lines: List<UhdLine> = emptyList()
    private var libraryMode = "normal"

    private val loadedItems = ArrayList<Item>()
    private var totalCount: Long? = null
    private var isLoadingMore = false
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
        infoBanner = view.findViewById(R.id.infoBanner)
        gridView = view.findViewById(R.id.gridView)
        stateContainer = view.findViewById(R.id.stateContainer)
        stateMessage = view.findViewById(R.id.stateMessage)
        stateAction = view.findViewById(R.id.stateAction)

        pageTitle.text = "UHD 4K 中心"

        posterAdapter = PosterCardAdapter(
            onClick = { card, _ ->
                val item = card.payload as? Item ?: return@PosterCardAdapter
                val route = if (item.isEpisode) TvRoute.Episode(item.id)
                else TvRoute.Detail(item.id, item.type.ifBlank { "Movie" })
                host?.navigate(route)
            },
            onFocus = { _, pos ->
                if (pos >= loadedItems.size - 12) {
                    loadNextPage()
                }
            },
        )
        gridView.itemAnimator = null
        gridView.setNumColumns(6)
        gridView.setHorizontalSpacing(resources.getDimensionPixelSize(R.dimen.tv_card_gap))
        gridView.setVerticalSpacing(resources.getDimensionPixelSize(R.dimen.tv_card_gap))
        gridView.adapter = posterAdapter

        if (!appState.isUhd) {
            filterScroll.visibility = View.GONE
            infoBanner.visibility = View.GONE
            showState("当前未连接到 UHD 服务器，请在服务器页切换 UHD 账号", showButton = true, buttonText = "去服务器页") {
                host?.nav?.rail(TvRoute.Servers)
            }
            return
        }

        filterScroll.visibility = View.VISIBLE
        loadUhdHub()
    }

    override fun onDestroyView() {
        fetchJob?.cancel()
        super.onDestroyView()
    }

    private fun loadUhdHub() {
        fetchJob?.cancel()
        showState("正在加载 UHD 4K 内容…", showButton = false)
        fetchJob = viewLifecycleOwner.lifecycleScope.launch {
            launch { loadUhdOverviewBanner() }
            launch { loadAccountLines() }
            launch { loadHallMode() }

            val res = appState.block("emby.views")
            when (res) {
                is Block.Fail -> showState("加载 UHD 分类失败：${res.message}", showButton = true) { loadUhdHub() }
                is Block.Ok -> {
                    viewsList = MediaView.list(res.value)
                    selectedViewIdx = selectedViewIdx.coerceIn(0, (viewsList.size - 1).coerceAtLeast(0))
                    rebuildBar()
                    if (viewsList.isEmpty()) {
                        showState("暂无 UHD 媒体库", showButton = true) { loadUhdHub() }
                    } else {
                        reloadCategoryGrid()
                    }
                }
                else -> Unit
            }
        }
    }

    private suspend fun loadUhdOverviewBanner() {
        val traffic = runCatching { appState.call("uhd.traffic") }.getOrNull().obj()
        val sub = runCatching { appState.call("uhd.subscription") }.getOrNull().obj()
        val bits = buildList {
            sub?.str("plan_name")?.takeIf { it.isNotBlank() }?.let { add("套餐：$it") }
            sub?.str("expires_at")?.takeIf { it.length >= 10 }?.let { add("到期：${it.substring(0, 10)}") }
            val used = traffic?.long("used_bytes")
            val quota = traffic?.long("quota_bytes") ?: traffic?.long("total_bytes")
            if (used != null && quota != null && quota > 0) {
                add("流量：${fmtBytes(used)} / ${fmtBytes(quota)}")
            }
            val wp = appState.watchParty.value
            if (wp != null && wp.bool("connected")) {
                add("同看房间已连接")
            }
        }
        if (bits.isNotEmpty()) {
            infoBanner.visibility = View.VISIBLE
            infoBanner.text = bits.joinToString("   |   ")
        }
    }

    private suspend fun loadAccountLines() {
        val accs = runCatching { appState.call("account.listAccounts") }
            .getOrNull().arr().mapNotNull { it.obj() }
        val active = accs.firstOrNull { it.bool("active") } ?: return
        uhdServerId = active.str("server").orEmpty()
        val activeIdx = (active.long("active_line") ?: 0L).toInt()
        lines = active["lines"].arr().mapNotNull { it.obj() }.mapIndexed { idx, l ->
            UhdLine(
                index = idx,
                id = l.str("id").orEmpty(),
                name = l.str("name")?.takeIf { it.isNotBlank() } ?: "线路 ${idx + 1}",
                active = idx == activeIdx,
            )
        }
        rebuildBar()
    }

    private suspend fun loadHallMode() {
        val prefs = runCatching { appState.call("uhd.getLibraryPrefs") }
            .getOrNull().obj()?.get("preferences").obj()
        libraryMode = if (prefs.str("mode") == "anime") "anime" else "normal"
        rebuildBar()
    }

    private fun rebuildBar() {
        val ctx = context ?: return
        filterBar.removeAllViews()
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
            filterBar.addView(btn, lp)
        }

        viewsList.forEachIndexed { idx, v ->
            val label = if (idx == selectedViewIdx) "● ${v.name}" else v.name
            addBtn(label) {
                if (idx != selectedViewIdx) {
                    selectedViewIdx = idx
                    rebuildBar()
                    reloadCategoryGrid()
                }
            }
        }

        val activeLine = lines.firstOrNull { it.active }?.name ?: "线路"
        addBtn("切换线路：$activeLine") { showLinePicker() }

        val hallLabel = if (libraryMode == "anime") "动画馆" else "普通馆"
        addBtn("馆模式：$hallLabel") { showHallModePicker() }

        addBtn("同步线路") {
            if (uhdServerId.isBlank()) return@addBtn
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    appState.call("account.syncLines", buildJsonObject { put("server_id", JsonPrimitive(uhdServerId)) })
                }.onSuccess {
                    host?.showToast("已刷新 UHD 线路")
                    loadAccountLines()
                }.onFailure { appState.report(it) }
            }
        }
    }

    private fun showLinePicker() {
        val ctx = context ?: return
        if (lines.isEmpty()) {
            host?.showToast("暂无可用线路")
            return
        }
        val activeIdx = lines.indexOfFirst { it.active }
        TvDialogs.showChoiceDialog(ctx, "选择 UHD 播放线路", lines.map { it.name }, activeIdx) { idx ->
            val target = lines.getOrNull(idx) ?: return@showChoiceDialog
            if (uhdServerId.isBlank()) return@showChoiceDialog
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    appState.call(
                        "account.setActiveLine",
                        buildJsonObject {
                            put("server_id", JsonPrimitive(uhdServerId))
                            put("index", JsonPrimitive(target.index))
                        },
                    )
                }.onSuccess {
                    host?.showToast("已切换线路：${target.name}")
                    loadAccountLines()
                }.onFailure { appState.report(it) }
            }
        }
    }

    private fun showHallModePicker() {
        val ctx = context ?: return
        val cur = if (libraryMode == "anime") 1 else 0
        TvDialogs.showChoiceDialog(ctx, "切换 UHD 馆模式", listOf("普通馆 (UHDNow)", "动画馆 (UHDAnime)"), cur) { idx ->
            val next = if (idx == 1) "anime" else "normal"
            if (next == libraryMode) return@showChoiceDialog
            viewLifecycleOwner.lifecycleScope.launch {
                runCatching {
                    appState.call("uhd.setLibraryPrefs", buildJsonObject { put("mode", JsonPrimitive(next)) })
                }.onSuccess {
                    libraryMode = next
                    PageCache.clear()
                    host?.showToast(if (next == "anime") "已切换至动画馆" else "已切换至普通馆")
                    loadUhdHub()
                }.onFailure { appState.report(it) }
            }
        }
    }

    private fun reloadCategoryGrid() {
        val v = viewsList.getOrNull(selectedViewIdx) ?: return
        loadedItems.clear()
        totalCount = null
        isLoadingMore = false
        posterAdapter.submitList(emptyList())
        showState("正在加载「${v.name}」…", showButton = false)
        viewLifecycleOwner.lifecycleScope.launch {
            fetchCategoryPage(v.id, offset = 0)
        }
    }

    private fun loadNextPage() {
        val v = viewsList.getOrNull(selectedViewIdx) ?: return
        val tot = totalCount ?: return
        if (isLoadingMore || loadedItems.size >= tot) return
        isLoadingMore = true
        viewLifecycleOwner.lifecycleScope.launch {
            fetchCategoryPage(v.id, offset = loadedItems.size)
            isLoadingMore = false
        }
    }

    private suspend fun fetchCategoryPage(parentId: String, offset: Int) {
        val queryObj = buildJsonObject {
            put("start_index", JsonPrimitive(offset))
            put("limit", JsonPrimitive(PAGE_SIZE))
            put("sort_by", JsonPrimitive("DateLastContentAdded"))
            put("sort_order", JsonPrimitive("Descending"))
        }
        val args = buildJsonObject {
            put("parent_id", JsonPrimitive(parentId))
            put("query", queryObj)
        }
        when (val res = appState.block("emby.listItemsPage", args)) {
            is Block.Fail -> {
                if (offset == 0) {
                    showState("加载失败：${res.message}", showButton = true) { reloadCategoryGrid() }
                }
            }
            is Block.Ok -> {
                val page = Page.from(res.value)
                totalCount = page.total
                pageSubtitle.text = totalCount?.let { "共 $it 部 4K 资源" }.orEmpty()
                if (offset == 0 && page.items.isEmpty()) {
                    showState("该分类下暂时没有内容", showButton = false)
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
                        payload = item,
                    )
                }
                if (offset == 0) {
                    loadedItems.clear()
                    loadedItems.addAll(page.items)
                    posterAdapter.submitList(cards)
                } else {
                    loadedItems.addAll(page.items)
                    posterAdapter.appendList(cards)
                }
            }
            else -> Unit
        }
    }

    private fun fmtBytes(bytes: Long): String {
        if (bytes <= 0) return "0 GB"
        val gb = bytes / GIB
        return when {
            gb >= 1024.0 -> "%.2f TB".format(gb / 1024.0)
            gb >= 100.0 -> "%.0f GB".format(gb)
            else -> "%.1f GB".format(gb)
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
