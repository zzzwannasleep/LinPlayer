package xyz.linplayer.app.ui.pages

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.Account
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.Page
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.Body
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.ErrorState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LocalTabClearance
import xyz.linplayer.app.ui.components.LocalTabReselect
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.NetImage
import xyz.linplayer.app.ui.components.OptRow
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

private enum class PosterWallCategory(val id: String, val label: String) {
    ALL("localmedia:all", "全部"),
    MOVIES("localmedia:movies", "电影"),
    TV("localmedia:tv", "剧集"),
    LATEST("latest", "最近入库"),
    UNMATCHED("unmatched", "未识别"),
}

private val WALL_SORTS = listOf(
    "更新时间" to "DateLastContentAdded",
    "入库时间" to "DateCreated",
    "评分最高" to "CommunityRating",
    "上映年份" to "ProductionYear",
    "名称 A→Z" to "SortName",
)

private const val WALL_PAGE_SIZE = 90

private data class FolderItemEntry(
    val id: String,
    val name: String,
    val isDir: Boolean,
    val size: Long?,
)

private fun sourceKindLabel(kind: String?): String = when (kind?.lowercase()) {
    "local" -> "本地"
    "115" -> "115"
    "quark" -> "夸克"
    "uc" -> "UC"
    "aliyun" -> "阿里云"
    "baidu" -> "百度"
    "123pan" -> "123"
    "cloud189" -> "天翼"
    "cloud139" -> "移动"
    "thunder" -> "迅雷"
    "pikpak" -> "PikPak"
    "onedrive" -> "OneDrive"
    "gdrive" -> "GDrive"
    "openlist" -> "OpenList"
    else -> "网盘"
}

/**
 * 本地 / 网盘专属独立海报墙页面（不复用 Emby HomePage / LibraryPage）。
 *
 * 视觉参考 Infuse / VidHub 深色影院风格：
 * - 顶部精简吸顶栏（源切换 + 海报墙/文件夹胶囊切换 + 搜索 + 目录设置 + 立即扫描）
 * - 实时流式刮削进度条（1.5s 节流边扫边出图）
 * - 沉浸式 Hero 轮播卡片（高清 Backdrop + 渐变 + 评分/年份/类型 + 播放/详情）
 * - 水平分类筛选 Pills（全部 / 电影 / 剧集 / 最近入库 / 未识别）+ 排序切换
 * - 高颜值 3 列 2:3 圆角微光海报网格 + 下拉刷新
 * - 内置文件夹浏览模式（一键切换海报墙 ↔ 文件夹）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LocalPosterWallPage(nav: NavController) {
    val app = LocalApp.current
    val c = Lp.colors
    val scope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    val session by app.session.collectAsStateWithLifecycle()

    val serverId = session?.server.orEmpty()
    val sourceKind = session?.sourceKind.orEmpty()
    val isCloud = isCloudDriveKind(sourceKind)

    var accounts by remember { mutableStateOf<List<Account>>(emptyList()) }
    val activeAccount = accounts.firstOrNull { it.isActive }
    val sourceName = activeAccount?.name?.takeIf { it.isNotBlank() }
        ?: folderName(serverId).ifBlank { sourceKindLabel(sourceKind) }

    // 视图模式：library（海报墙） / folder（文件夹）
    var viewMode by rememberSaveable(serverId) { mutableStateOf("library") }
    var category by rememberSaveable(serverId) { mutableStateOf(PosterWallCategory.ALL) }
    var sortIndex by rememberSaveable(serverId) { mutableIntStateOf(0) }
    val activeSort = WALL_SORTS.getOrElse(sortIndex) { WALL_SORTS[0] }

    var reload by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }

    // 刮削配置与目录状态
    var scrapeConfigured by remember(serverId) { mutableStateOf(false) }
    var scanRootsCount by remember(serverId) { mutableIntStateOf(0) }
    var configLoaded by remember(serverId) { mutableStateOf(false) }

    // 海报墙数据
    var heroItems by remember(serverId) { mutableStateOf<List<Item>>(emptyList()) }
    var wallItems by remember(serverId, category, sortIndex) { mutableStateOf<List<Item>>(emptyList()) }
    var wallTotal by remember(serverId, category, sortIndex) { mutableStateOf<Long?>(null) }
    var wallState by remember(serverId, category, sortIndex) { mutableStateOf<Block<Unit>>(Block.Loading) }
    var loadingMore by remember { mutableStateOf(false) }

    // 未识别数据
    var unmatchedCount by remember(serverId) { mutableIntStateOf(0) }
    var unmatchedItems by remember(serverId) { mutableStateOf<List<UnmatchedEntry>>(emptyList()) }
    var unmatchedLoading by remember(serverId) { mutableStateOf(false) }

    // 实时扫描状态
    var scanSnap by remember(serverId) { mutableStateOf(ScanStatusSnap(serverId = serverId)) }

    // 抽屉状态
    var showSourcePicker by remember { mutableStateOf(false) }
    var showScrapeConfig by remember { mutableStateOf(false) }
    var showSortSheet by remember { mutableStateOf(false) }
    var rematchEntry by remember { mutableStateOf<UnmatchedEntry?>(null) }

    // 再次点击底部「首页」Tab 时平滑回顶
    val tabReselect = LocalTabReselect.current
    LaunchedEffect(tabReselect) {
        tabReselect?.collect { idx ->
            if (idx == 0) gridState.animateScrollToItem(0)
        }
    }

    // 监听全局缓存失效
    LaunchedEffect(Unit) {
        app.invalidate.collect {
            if (it == "library" || it == "accounts" || it == "all") reload++
        }
    }

    // 加载账号列表、当前源刮削配置、初始扫描状态
    LaunchedEffect(serverId, reload) {
        if (serverId.isBlank()) return@LaunchedEffect
        launch {
            accounts = Account.list(app.block("account.listAccounts").valueOrNull)
        }
        launch {
            val cfg = runCatching {
                app.call("localmedia.getSourceConfig", args("server_id" to serverId)).obj()
            }.getOrNull()
            if (cfg != null) {
                val roots = cfg.strList("scan_roots")
                scanRootsCount = roots.size
                scrapeConfigured = cfg.bool("enabled") || roots.isNotEmpty()
                if (!configLoaded) {
                    val defView = cfg.str("default_view")
                    if (defView == "folder" || defView == "library") {
                        viewMode = defView
                    }
                }
            }
            configLoaded = true
        }
        launch {
            val st = runCatching {
                app.call("localmedia.scanStatus", args("server_id" to serverId)).obj()
            }.getOrNull()
            scanSnap = ScanStatusSnap.from(st)
        }
    }

    // 订阅实时流式刮削进度（1.5s 节流边扫边出图）
    LaunchedEffect(serverId) {
        if (serverId.isBlank()) return@LaunchedEffect
        var lastLiveRefreshMs = 0L
        app.core.events.collect { ev ->
            if (ev.name != "localmedia.scanProgress" && ev.name != "localmedia.scanFinished") return@collect
            val o = ev.data as? JsonObject ?: return@collect
            val sid = o.str("server_id").orEmpty()
            if (sid.isNotBlank() && sid != serverId) return@collect
            val next = ScanStatusSnap.from(o)
            scanSnap = next
            if (ev.name == "localmedia.scanProgress" && o.bool("index_updated")) {
                val now = System.currentTimeMillis()
                if (now - lastLiveRefreshMs >= 1500L) {
                    lastLiveRefreshMs = now
                    reload++
                }
            }
            if (ev.name == "localmedia.scanFinished") {
                reload++
                when (next.state) {
                    "done" -> app.toast(
                        "刮削完成：匹配 ${next.matched}，未识别 ${next.unmatched}",
                        ToastKind.Ok,
                    )
                    "paused" -> app.toast(
                        next.error.ifBlank { "触发风控已暂停，已保存当前进度" },
                        ToastKind.Error,
                    )
                    "error" -> app.toast(
                        next.error.ifBlank { "扫描出现错误" },
                        ToastKind.Error,
                    )
                }
            }
        }
    }

    // 拉取 Hero 精选 & 未识别计数
    LaunchedEffect(serverId, reload) {
        if (serverId.isBlank()) return@LaunchedEffect
        launch {
            val latest = runCatching {
                Item.list(app.call("emby.listLatest", args("parent_id" to "localmedia:all", "limit" to 12)))
            }.getOrDefault(emptyList())
            val preferred = latest
                .sortedByDescending { (!it.backdropUrl.isNullOrBlank()).compareTo(false) }
                .take(6)
            heroItems = preferred
        }
        launch {
            val res = runCatching {
                app.call("localmedia.unmatched", args("server_id" to serverId, "start" to 0, "limit" to 200)).obj()
            }.getOrNull()
            unmatchedCount = (res.long("total") ?: 0L).toInt()
            unmatchedItems = res?.get("items").arr().mapNotNull { el ->
                val o = el.obj() ?: return@mapNotNull null
                val fid = o.str("file_id") ?: return@mapNotNull null
                UnmatchedEntry(
                    fileId = fid,
                    fileName = o.str("file_name")?.takeIf { it.isNotBlank() } ?: fid,
                    relPath = o.str("rel_path").orEmpty(),
                    sizeBytes = o.long("size_bytes") ?: 0L,
                )
            }
            unmatchedLoading = false
        }
    }

    suspend fun fetchWallPage(offset: Int) {
        if (serverId.isBlank()) return
        if (category == PosterWallCategory.UNMATCHED) {
            unmatchedLoading = offset == 0
            val res = runCatching {
                app.call("localmedia.unmatched", args("server_id" to serverId, "start" to 0, "limit" to 200)).obj()
            }.getOrNull()
            unmatchedCount = (res.long("total") ?: 0L).toInt()
            unmatchedItems = res?.get("items").arr().mapNotNull { el ->
                val o = el.obj() ?: return@mapNotNull null
                val fid = o.str("file_id") ?: return@mapNotNull null
                UnmatchedEntry(
                    fileId = fid,
                    fileName = o.str("file_name")?.takeIf { it.isNotBlank() } ?: fid,
                    relPath = o.str("rel_path").orEmpty(),
                    sizeBytes = o.long("size_bytes") ?: 0L,
                )
            }
            unmatchedLoading = false
            wallState = Block.Ok(Unit)
            refreshing = false
            return
        }

        if (category == PosterWallCategory.LATEST) {
            val r = app.block("emby.listLatest", args("parent_id" to "localmedia:all", "limit" to 60))
            when (r) {
                is Block.Ok -> {
                    val list = Item.list(r.value)
                    wallItems = list
                    wallTotal = list.size.toLong()
                    wallState = Block.Ok(Unit)
                }
                is Block.Fail -> wallState = r
                else -> Unit
            }
            refreshing = false
            return
        }

        val q = buildMap<String, Any> {
            put("start_index", offset)
            put("limit", WALL_PAGE_SIZE)
            put("sort_by", activeSort.second)
            put("sort_order", if (activeSort.second == "SortName") "Ascending" else "Descending")
        }
        val a = args("parent_id" to category.id, "query" to args(*q.toList().toTypedArray()))
        when (val r = app.block("emby.listItemsPage", a)) {
            is Block.Ok -> {
                val p = Page.from(r.value)
                wallItems = if (offset == 0) p.items else (wallItems + p.items).distinctBy { it.id }
                wallTotal = p.total
                wallState = Block.Ok(Unit)
            }
            is Block.Fail -> if (offset == 0) wallState = r
            else -> Unit
        }
        refreshing = false
    }

    LaunchedEffect(serverId, category, sortIndex, reload) {
        if (wallItems.isEmpty()) wallState = Block.Loading
        fetchWallPage(0)
    }

    // 滚动触底翻页
    val shouldLoadMore by remember(gridState, wallItems, wallTotal, category) {
        derivedStateOf {
            if (category == PosterWallCategory.LATEST || category == PosterWallCategory.UNMATCHED) return@derivedStateOf false
            val total = wallTotal ?: return@derivedStateOf false
            if (wallItems.size >= total) return@derivedStateOf false
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            lastVisible >= (gridState.layoutInfo.totalItemsCount - 9).coerceAtLeast(0)
        }
    }
    LaunchedEffect(shouldLoadMore) {
        snapshotFlow { shouldLoadMore }.collect { more ->
            if (more && !loadingMore && wallState is Block.Ok) {
                loadingMore = true
                fetchWallPage(wallItems.size)
                loadingMore = false
            }
        }
    }

    val startScanNow: () -> Unit = {
        if (serverId.isNotBlank()) {
            scope.launch {
                runCatching {
                    app.call("localmedia.scan", args("server_id" to serverId))
                }.onSuccess {
                    app.toast("已开始后台刮削扫描", ToastKind.Ok)
                }.onFailure { app.report(it) }
            }
        }
    }

    val openDetail: (Item) -> Unit = { item ->
        nav.navigate(Route.LocalDetail(item.id, item.type, serverId))
    }

    val playItem: (Item) -> Unit = { item ->
        if (item.isSeries) {
            nav.navigate(Route.LocalDetail(item.id, item.type, serverId))
        } else {
            nav.navigate(Route.Player(item.id, item.name))
        }
    }

    val tabClearance = LocalTabClearance.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg),
    ) {
        // ─── 顶部精简吸顶栏 ───
        PosterWallStickyHeader(
            sourceName = sourceName,
            sourceKind = sourceKind,
            isCloud = isCloud,
            viewMode = viewMode,
            isScanning = scanSnap.isScanning,
            onSwitchSource = { showSourcePicker = true },
            onToggleMode = { target ->
                viewMode = target
                if (serverId.isNotBlank()) {
                    scope.launch {
                        runCatching {
                            app.call(
                                "localmedia.setSourceConfig",
                                args("server_id" to serverId, "default_view" to target),
                            )
                        }
                    }
                }
            },
            onSearch = { nav.navigate(Route.Search()) },
            onConfig = { showScrapeConfig = true },
            onScan = {
                if (scanSnap.isScanning) {
                    app.toast("正在刮削中，请稍候…")
                } else {
                    startScanNow()
                }
            },
        )

        // ─── 实时流式刮削进度条 ───
        AnimatedVisibility(
            visible = scanSnap.isScanning || scanSnap.state == "paused" || scanSnap.state == "error",
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            LiveScrapeProgressBar(
                snap = scanSnap,
                onCancel = {
                    scope.launch {
                        runCatching {
                            app.call("localmedia.cancelScan", args("server_id" to serverId))
                        }.onFailure { app.report(it) }
                    }
                },
                onDismissError = {
                    scanSnap = scanSnap.copy(state = "idle", error = "")
                },
            )
        }

        // ─── 主体：海报墙 vs 文件夹视图 ───
        if (viewMode == "folder") {
            InlineFolderBrowser(
                serverId = serverId,
                sourceName = sourceName,
                bottomClearance = tabClearance,
                onPlayFile = { id, name -> nav.navigate(Route.Player(id, name)) },
                onOpenScrapeConfig = { showScrapeConfig = true },
            )
        } else {
            val refreshState = rememberPullToRefreshState()
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    refreshing = true
                    reload++
                },
                state = refreshState,
                modifier = Modifier.fillMaxSize(),
                indicator = {
                    PullToRefreshDefaults.Indicator(
                        state = refreshState,
                        isRefreshing = refreshing,
                        modifier = Modifier.align(Alignment.TopCenter),
                        containerColor = c.s2,
                        color = c.fg,
                    )
                },
            ) {
                val showEmptyOnboarding = configLoaded &&
                    wallState is Block.Ok &&
                    wallItems.isEmpty() &&
                    heroItems.isEmpty() &&
                    unmatchedCount == 0 &&
                    category == PosterWallCategory.ALL

                if (showEmptyOnboarding) {
                    PosterWallEmptyGuide(
                        configured = scrapeConfigured,
                        scanRootsCount = scanRootsCount,
                        isScanning = scanSnap.isScanning,
                        sourceName = sourceName,
                        onPickDirs = { showScrapeConfig = true },
                        onStartScan = startScanNow,
                        onSwitchFolder = { viewMode = "folder" },
                    )
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        state = gridState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = Sp.x16,
                            top = Sp.x10,
                            end = Sp.x16,
                            bottom = tabClearance + Sp.x26,
                        ),
                        horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        // 1. 沉浸式 Hero 轮播卡片
                        if (heroItems.isNotEmpty() && category != PosterWallCategory.UNMATCHED) {
                            item(key = "hero-carousel", span = { GridItemSpan(3) }) {
                                CinemaHeroCarousel(
                                    items = heroItems,
                                    onPlay = playItem,
                                    onDetail = openDetail,
                                )
                            }
                        }

                        // 2. 分类筛选 Pill Chips + 排序切换
                        item(key = "filter-bar", span = { GridItemSpan(3) }) {
                            Column(verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    PosterWallCategory.entries.forEach { cat ->
                                        val label = if (cat == PosterWallCategory.UNMATCHED && unmatchedCount > 0) {
                                            "${cat.label} $unmatchedCount"
                                        } else {
                                            cat.label
                                        }
                                        LpPill(
                                            text = label,
                                            selected = category == cat,
                                            onClick = { category = cat },
                                        )
                                    }
                                }

                                if (category != PosterWallCategory.UNMATCHED && category != PosterWallCategory.LATEST) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        val countLabel = wallTotal?.let { "共 $it 部" }
                                            ?: if (wallItems.isNotEmpty()) "${wallItems.size} 部" else ""
                                        Text(
                                            text = countLabel,
                                            color = c.fg3,
                                            style = Lp.type.meta,
                                        )
                                        Row(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(LpRadius.pill))
                                                .background(c.s2)
                                                .border(Dim.hairline, c.line, RoundedCornerShape(LpRadius.pill))
                                                .clickable { showSortSheet = true }
                                                .padding(horizontal = Sp.x10, vertical = Sp.x6),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(Sp.x4),
                                        ) {
                                            Icon(LpIcons.sort, null, Modifier.size(13.dp), tint = c.fg2)
                                            Text(
                                                text = activeSort.first,
                                                color = c.fg2,
                                                style = Lp.type.meta.copy(fontWeight = FontWeight.Medium),
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 3. 内容区：未识别列表 or 3 列海报网格
                        if (category == PosterWallCategory.UNMATCHED) {
                            when {
                                unmatchedLoading -> {
                                    items(6, span = { GridItemSpan(3) }) {
                                        Skeleton(Modifier.fillMaxWidth().height(64.dp), LpRadius.card)
                                    }
                                }
                                unmatchedItems.isEmpty() -> {
                                    item(key = "unmatched-empty", span = { GridItemSpan(3) }) {
                                        Box(
                                            Modifier.fillMaxWidth().padding(vertical = 32.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Dim3("所有视频文件均已成功识别")
                                        }
                                    }
                                }
                                else -> {
                                    items(
                                        items = unmatchedItems,
                                        key = { "um:${it.fileId}" },
                                        span = { GridItemSpan(3) },
                                    ) { entry ->
                                        UnmatchedFileCard(
                                            entry = entry,
                                            onPlay = {
                                                nav.navigate(
                                                    Route.Player("unmatched:${entry.fileId}", entry.fileName),
                                                )
                                            },
                                            onRematch = { rematchEntry = entry },
                                        )
                                    }
                                }
                            }
                        } else {
                            when (val st = wallState) {
                                is Block.Loading -> {
                                    items(9) {
                                        Column(verticalArrangement = Arrangement.spacedBy(Sp.x6)) {
                                            Skeleton(
                                                Modifier.fillMaxWidth().aspectRatio(2f / 3f),
                                                14.dp,
                                            )
                                            Skeleton(Modifier.fillMaxWidth(0.75f).height(12.dp), 4.dp)
                                        }
                                    }
                                }
                                is Block.Fail -> {
                                    item(key = "wall-error", span = { GridItemSpan(3) }) {
                                        ErrorState(st.message, onRetry = { reload++ })
                                    }
                                }
                                is Block.Ok -> {
                                    if (wallItems.isEmpty()) {
                                        item(key = "wall-cat-empty", span = { GridItemSpan(3) }) {
                                            Column(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(vertical = 32.dp),
                                                horizontalAlignment = Alignment.CenterHorizontally,
                                                verticalArrangement = Arrangement.spacedBy(Sp.x10),
                                            ) {
                                                Dim3("「${category.label}」分类下暂无影片")
                                                LpButton(
                                                    text = "立即扫描",
                                                    onClick = startScanNow,
                                                    kind = BtnKind.Secondary,
                                                )
                                            }
                                        }
                                    } else {
                                        items(wallItems, key = { it.id }) { item ->
                                            CinemaPosterCard(
                                                item = item,
                                                onClick = { openDetail(item) },
                                            )
                                        }
                                        if (loadingMore) {
                                            item(key = "wall-more", span = { GridItemSpan(3) }) {
                                                Box(
                                                    Modifier.fillMaxWidth().padding(vertical = Sp.x12),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Dim3("加载更多…")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ─── 抽屉：源切换 ───
    if (showSourcePicker) {
        LpSheet(onDismiss = { showSourcePicker = false }, title = "切换媒体源") {
            val shape = RoundedCornerShape(LpRadius.card)
            if (accounts.isNotEmpty()) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(shape)
                        .background(c.s2)
                        .border(Dim.hairline, c.line, shape),
                ) {
                    accounts.forEachIndexed { idx, acc ->
                        if (idx > 0) Hairline(Modifier.padding(start = Sp.x16))
                        val tag = if (isLocalOrCloudKind(acc.kind)) sourceKindLabel(acc.kind) else (acc.kind ?: "Emby")
                        OptRow(
                            label = acc.name,
                            sub = tag,
                            selected = acc.isActive,
                            onClick = {
                                showSourcePicker = false
                                if (!acc.isActive) {
                                    scope.launch {
                                        runCatching {
                                            app.call("account.setActiveServer", args("server_id" to acc.id))
                                        }.onSuccess {
                                            app.refreshSession()
                                            app.toast("已切换到「${acc.name}」", ToastKind.Ok)
                                        }.onFailure { app.report(it) }
                                    }
                                }
                            },
                        )
                    }
                }
                Spacer(Modifier.height(Sp.x12))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton(
                    text = "添加网盘",
                    onClick = {
                        showSourcePicker = false
                        nav.navigate(Route.AddCloudDrive)
                    },
                    m = Modifier.weight(1f),
                    kind = BtnKind.Secondary,
                )
                LpButton(
                    text = "管理全部源",
                    onClick = {
                        showSourcePicker = false
                        nav.navigate(Route.Servers)
                    },
                    m = Modifier.weight(1f),
                    kind = BtnKind.Secondary,
                )
            }
            Spacer(Modifier.height(Sp.x8))
        }
    }

    // ─── 抽屉：排序方式 ───
    if (showSortSheet) {
        LpSheet(onDismiss = { showSortSheet = false }, title = "排序方式") {
            val shape = RoundedCornerShape(LpRadius.card)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .background(c.s2)
                    .border(Dim.hairline, c.line, shape),
            ) {
                WALL_SORTS.forEachIndexed { idx, (label, _) ->
                    if (idx > 0) Hairline(Modifier.padding(start = Sp.x16))
                    OptRow(
                        label = label,
                        selected = idx == sortIndex,
                        onClick = {
                            sortIndex = idx
                            showSortSheet = false
                        },
                    )
                }
            }
            Spacer(Modifier.height(Sp.x8))
        }
    }

    // ─── 抽屉：刮削目录配置 ───
    if (showScrapeConfig && serverId.isNotBlank()) {
        SourceScrapeConfigSheet(
            serverId = serverId,
            serverName = sourceName,
            onDismiss = { showScrapeConfig = false },
            onSaved = { reload++ },
        )
    }

    // ─── 抽屉：未识别手动纠偏 ───
    rematchEntry?.let { entry ->
        RematchSheet(
            serverId = serverId,
            fileIds = listOf(entry.fileId),
            initialQuery = entry.fileName,
            onDismiss = { rematchEntry = null },
            onApplied = {
                rematchEntry = null
                reload++
            },
        )
    }
}

/* ───────────────────────────── 顶部吸顶栏 ───────────────────────────── */

@Composable
private fun PosterWallStickyHeader(
    sourceName: String,
    sourceKind: String,
    isCloud: Boolean,
    viewMode: String,
    isScanning: Boolean,
    onSwitchSource: () -> Unit,
    onToggleMode: (String) -> Unit,
    onSearch: () -> Unit,
    onConfig: () -> Unit,
    onScan: () -> Unit,
) {
    val c = Lp.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.bg.copy(alpha = 0.94f))
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Sp.x16, vertical = Sp.x10),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            // 左侧：源名称 + 图标 + 下拉箭头
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(LpRadius.pill))
                    .clickable(onClick = onSwitchSource)
                    .padding(vertical = Sp.x4, horizontal = Sp.x2),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .background(c.s2)
                        .border(Dim.hairline, c.line2, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (isCloud) LpIcons.cloud else LpIcons.folder,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = c.fg,
                    )
                }
                Column(Modifier.weight(1f, fill = false)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Sp.x4),
                    ) {
                        Text(
                            text = sourceName,
                            color = c.fg,
                            style = Lp.type.body.copy(fontWeight = FontWeight.Bold, fontSize = 16.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Icon(LpIcons.chevD, null, Modifier.size(14.dp), tint = c.fg3)
                    }
                    Text(
                        text = "${sourceKindLabel(sourceKind)}媒体库",
                        color = c.fg3,
                        style = Lp.type.meta.copy(fontSize = 11.sp),
                        maxLines = 1,
                    )
                }
            }

            // 右侧：海报墙 ↔ 文件夹 胶囊切换
            val toggleShape = RoundedCornerShape(LpRadius.pill)
            Row(
                modifier = Modifier
                    .clip(toggleShape)
                    .background(c.s2)
                    .border(Dim.hairline, c.line, toggleShape)
                    .padding(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ModeSegmentChip(
                    label = "海报墙",
                    selected = viewMode == "library",
                    onClick = { onToggleMode("library") },
                )
                ModeSegmentChip(
                    label = "文件夹",
                    selected = viewMode == "folder",
                    onClick = { onToggleMode("folder") },
                )
            }
        }

        // 第二行精简工具条：搜索 / 目录设置 / 立即扫描
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Sp.x16, end = Sp.x16, bottom = Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            HeaderQuickAction(
                icon = LpIcons.search,
                label = "搜索影片",
                modifier = Modifier.weight(1f),
                onClick = onSearch,
            )
            HeaderQuickAction(
                icon = LpIcons.folder,
                label = "目录设置",
                onClick = onConfig,
            )
            HeaderQuickAction(
                icon = if (isScanning) LpIcons.refresh else LpIcons.sparkle,
                label = if (isScanning) "扫描中" else "立即扫描",
                accent = isScanning,
                onClick = onScan,
            )
        }
        Hairline()
    }
}

@Composable
private fun ModeSegmentChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(LpRadius.pill))
            .background(if (selected) c.fg else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) c.bg else c.fg2,
            style = Lp.type.meta.copy(
                fontSize = 11.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun HeaderQuickAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val shape = RoundedCornerShape(LpRadius.pill)
    Row(
        modifier = modifier
            .clip(shape)
            .background(if (accent) c.goldDim else c.s1)
            .border(Dim.hairline, if (accent) c.gold.copy(alpha = 0.45f) else c.line, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = Sp.x12, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x6),
    ) {
        Icon(icon, null, Modifier.size(14.dp), tint = if (accent) c.gold else c.fg2)
        Text(
            text = label,
            color = if (accent) c.gold else c.fg2,
            style = Lp.type.meta.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/* ───────────────────────────── 实时流式刮削进度条 ───────────────────────────── */

@Composable
private fun LiveScrapeProgressBar(
    snap: ScanStatusSnap,
    onCancel: () -> Unit,
    onDismissError: () -> Unit,
) {
    val c = Lp.colors
    val shape = RoundedCornerShape(LpRadius.card)
    val isErr = snap.state == "error" || snap.state == "paused"
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.x16, vertical = Sp.x8)
            .lpGlass(shape = shape, alpha = 0.88f, border = true)
            .padding(horizontal = Sp.x12, vertical = Sp.x10),
        verticalArrangement = Arrangement.spacedBy(Sp.x6),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            Icon(
                if (snap.isScanning) LpIcons.sparkle else LpIcons.info,
                null,
                Modifier.size(16.dp),
                tint = if (isErr) c.bad else c.gold,
            )
            Column(Modifier.weight(1f)) {
                val headline = if (snap.isScanning) {
                    val countPart = if (snap.totalDiscovered > 0) {
                        "${snap.scannedFiles}/${snap.totalDiscovered}"
                    } else {
                        "${snap.scannedFiles} 个文件"
                    }
                    "正在刮削 · $countPart · 已匹配 ${snap.matched}"
                } else if (snap.state == "paused") {
                    "刮削已熔断暂停"
                } else {
                    "刮削出现错误"
                }
                Text(
                    text = headline,
                    color = c.fg,
                    style = Lp.type.meta.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val sub = when {
                    snap.isScanning && snap.currentName.isNotBlank() -> snap.currentName
                    snap.isScanning -> "未识别 ${snap.unmatched} · 边扫边出图中"
                    snap.error.isNotBlank() -> snap.error
                    else -> ""
                }
                if (sub.isNotBlank()) {
                    Text(
                        text = sub,
                        color = c.fg3,
                        style = Lp.type.meta.copy(fontSize = 11.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            LpButton(
                text = if (snap.isScanning) "取消" else "关闭",
                onClick = if (snap.isScanning) onCancel else onDismissError,
                kind = BtnKind.Secondary,
            )
        }
        if (snap.isScanning) {
            val p = snap.progress
            if (p != null) {
                LinearProgressIndicator(
                    progress = { p },
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                    color = c.gold,
                    trackColor = c.s3,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                    color = c.gold,
                    trackColor = c.s3,
                )
            }
        }
    }
}

/* ───────────────────────────── 沉浸式 Hero 轮播卡片 ───────────────────────────── */

@Composable
private fun CinemaHeroCarousel(
    items: List<Item>,
    onPlay: (Item) -> Unit,
    onDetail: (Item) -> Unit,
) {
    val c = Lp.colors
    val app = LocalApp.current
    val pagerState = rememberPagerState(pageCount = { items.size })

    // 温和自动轮播
    LaunchedEffect(items.size, pagerState.isScrollInProgress) {
        if (items.size <= 1 || pagerState.isScrollInProgress) return@LaunchedEffect
        delay(6000)
        val next = (pagerState.currentPage + 1) % items.size
        pagerState.animateScrollToPage(next)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxWidth(),
            pageSpacing = Sp.x12,
        ) { page ->
            val item = items[page]
            val cardShape = RoundedCornerShape(22.dp)
            val backdrop = app.itemImageUrl(item, "Backdrop", 720)
                ?: app.itemImageUrl(item, "Primary", 720)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(232.dp)
                    .clip(cardShape)
                    .background(c.s1)
                    .border(
                        width = 1.dp,
                        brush = Brush.verticalGradient(
                            listOf(Color.White.copy(alpha = 0.24f), Color.White.copy(alpha = 0.05f)),
                        ),
                        shape = cardShape,
                    )
                    .pressable({ onDetail(item) }),
            ) {
                NetImage(
                    url = backdrop,
                    desc = item.name,
                    m = Modifier.fillMaxSize(),
                    scale = ContentScale.Crop,
                )

                // 多段暗色电影感渐变遮罩
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0.0f to Color.Black.copy(alpha = 0.16f),
                                0.42f to Color.Black.copy(alpha = 0.28f),
                                0.72f to Color.Black.copy(alpha = 0.78f),
                                1.0f to Color.Black.copy(alpha = 0.94f),
                            ),
                        ),
                )

                // 左上角类型徽章
                Box(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(Sp.x12)
                        .clip(RoundedCornerShape(LpRadius.pill))
                        .background(Color.Black.copy(alpha = 0.56f))
                        .border(Dim.hairline, Color.White.copy(alpha = 0.18f), RoundedCornerShape(LpRadius.pill))
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (item.isSeries) "精选剧集" else "精选电影",
                        color = Color.White.copy(alpha = 0.92f),
                        style = Lp.type.meta.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                    )
                }

                // 底部文字 + 操作按钮
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(Sp.x16),
                    verticalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    Text(
                        text = item.name,
                        color = Color.White,
                        style = Lp.type.title.copy(fontSize = 20.sp, fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                    ) {
                        val rating = item.rating
                        if (rating != null && rating > 0.0) {
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(LpRadius.pill))
                                    .background(c.gold.copy(alpha = 0.22f))
                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "★ %.1f".format(rating),
                                    color = c.gold,
                                    style = Lp.type.meta.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                                )
                            }
                        }
                        item.year?.let { y ->
                            HeroMetaPill(y.toString())
                        }
                        item.genres.take(2).forEach { g ->
                            HeroMetaPill(g)
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 一键播放
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(LpRadius.pill))
                                .background(Color.White)
                                .clickable { onPlay(item) }
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                        ) {
                            Icon(LpIcons.play, null, Modifier.size(14.dp), tint = Color.Black)
                            Text(
                                text = "播放",
                                color = Color.Black,
                                style = Lp.type.meta.copy(fontWeight = FontWeight.Bold, fontSize = 13.sp),
                            )
                        }
                        // 详情
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(LpRadius.pill))
                                .background(Color.White.copy(alpha = 0.16f))
                                .border(Dim.hairline, Color.White.copy(alpha = 0.26f), RoundedCornerShape(LpRadius.pill))
                                .clickable { onDetail(item) }
                                .padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Sp.x4),
                        ) {
                            Icon(LpIcons.info, null, Modifier.size(14.dp), tint = Color.White)
                            Text(
                                text = "详情",
                                color = Color.White,
                                style = Lp.type.meta.copy(fontWeight = FontWeight.SemiBold, fontSize = 13.sp),
                            )
                        }
                    }
                }
            }
        }

        // 轮播指示点
        if (items.size > 1) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items.indices.forEach { idx ->
                    val active = idx == pagerState.currentPage
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 3.dp)
                            .height(5.dp)
                            .width(if (active) 16.dp else 5.dp)
                            .clip(CircleShape)
                            .background(if (active) c.fg else c.fg3.copy(alpha = 0.45f)),
                    )
                }
            }
        }
    }
}

@Composable
private fun HeroMetaPill(text: String) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(LpRadius.pill))
            .background(Color.White.copy(alpha = 0.14f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            color = Color.White.copy(alpha = 0.88f),
            style = Lp.type.meta.copy(fontSize = 11.sp),
            maxLines = 1,
        )
    }
}

/* ───────────────────────────── 高颜值 2:3 精装海报卡片 ───────────────────────────── */

@Composable
private fun CinemaPosterCard(
    item: Item,
    onClick: () -> Unit,
) {
    val app = LocalApp.current
    val c = Lp.colors
    val cardShape = RoundedCornerShape(14.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .pressable(onClick),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(cardShape)
                .background(c.s1)
                .border(
                    width = 0.8.dp,
                    brush = Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.22f), Color.White.copy(alpha = 0.04f)),
                    ),
                    shape = cardShape,
                ),
        ) {
            val posterUrl = app.itemImageUrl(item, "Primary", 330)
            if (!posterUrl.isNullOrBlank()) {
                NetImage(
                    url = posterUrl,
                    desc = item.name,
                    m = Modifier.fillMaxSize(),
                    scale = ContentScale.Crop,
                )
            } else {
                // 优雅无图占位
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(listOf(c.s2, c.s1)),
                        )
                        .padding(Sp.x10),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = item.name,
                        color = c.fg3,
                        style = Lp.type.meta.copy(fontWeight = FontWeight.Medium),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // 底部微暗角保证角标清晰可读
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(48.dp)
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f)),
                        ),
                    ),
            )

            // 右上角半透明评分徽章
            val rating = item.rating
            if (rating != null && rating > 0.0) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.64f))
                        .border(0.5.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(8.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = "★ %.1f".format(rating),
                        color = c.gold,
                        style = Lp.type.meta.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                    )
                }
            }

            // 左下角年份 / 剧集集数角标
            val badgeText = when {
                item.isSeries && item.unplayed > 0 -> "${item.unplayed} 集"
                item.isSeries -> "剧集"
                item.year != null -> item.year.toString()
                else -> null
            }
            if (badgeText != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(6.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color.Black.copy(alpha = 0.64f))
                        .padding(horizontal = 5.dp, vertical = 2.dp),
                ) {
                    Text(
                        text = badgeText,
                        color = Color.White.copy(alpha = 0.92f),
                        style = Lp.type.meta.copy(fontSize = 9.5.sp, fontWeight = FontWeight.Medium),
                    )
                }
            }

            // 续播进度条
            if (item.progress > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.White.copy(alpha = 0.2f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(item.progress)
                            .background(c.gold),
                    )
                }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = item.cardTitle,
                color = c.fg,
                style = Lp.type.meta.copy(fontSize = 12.5.sp, fontWeight = FontWeight.Medium),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = buildList {
                item.year?.let { add(it.toString()) }
                item.genres.firstOrNull()?.let { add(it) }
            }.joinToString(" · ")
            if (sub.isNotBlank()) {
                Text(
                    text = sub,
                    color = c.fg3,
                    style = Lp.type.meta.copy(fontSize = 10.5.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/* ───────────────────────────── 未识别文件卡片 ───────────────────────────── */

@Composable
private fun UnmatchedFileCard(
    entry: UnmatchedEntry,
    onPlay: () -> Unit,
    onRematch: () -> Unit,
) {
    val c = Lp.colors
    val shape = RoundedCornerShape(LpRadius.card)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(c.s1)
            .border(Dim.hairline, c.line, shape)
            .pressable(onPlay)
            .padding(horizontal = Sp.x12, vertical = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x10),
    ) {
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(c.s2),
            contentAlignment = Alignment.Center,
        ) {
            Icon(LpIcons.file, null, Modifier.size(18.dp), tint = c.fg2)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = entry.fileName,
                color = c.fg,
                style = Lp.type.body.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Medium),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = buildList {
                if (entry.relPath.isNotBlank()) add(entry.relPath)
                fmtSize(entry.sizeBytes)?.let { add(it) }
            }.joinToString(" · ")
            if (sub.isNotBlank()) {
                Text(
                    text = sub,
                    color = c.fg3,
                    style = Lp.type.meta.copy(fontSize = 11.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        LpButton(
            text = "匹配",
            onClick = onRematch,
            kind = BtnKind.Secondary,
        )
    }
}

/* ───────────────────────────── 空状态友好引导 ───────────────────────────── */

@Composable
private fun PosterWallEmptyGuide(
    configured: Boolean,
    scanRootsCount: Int,
    isScanning: Boolean,
    sourceName: String,
    onPickDirs: () -> Unit,
    onStartScan: () -> Unit,
    onSwitchFolder: () -> Unit,
) {
    val c = Lp.colors
    val shape = RoundedCornerShape(22.dp)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = Sp.x20),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .lpGlass(shape = shape, alpha = 0.82f, border = true)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Sp.x12),
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(c.goldDim)
                    .border(Dim.hairline, c.gold.copy(alpha = 0.4f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (configured) LpIcons.sparkle else LpIcons.folder,
                    null,
                    Modifier.size(26.dp),
                    tint = c.gold,
                )
            }

            Text(
                text = if (configured) "准备就绪，开始刮削海报墙" else "打造「$sourceName」专属海报墙",
                color = c.fg,
                style = Lp.type.title.copy(fontSize = 18.sp, fontWeight = FontWeight.Bold),
            )

            Text(
                text = if (configured) {
                    val dirNote = if (scanRootsCount > 0) "已选 $scanRootsCount 个目录" else "将扫描默认根目录"
                    "$dirNote。纯应用内只读索引，自动匹配 TMDB 高清海报、评分与剧集分季，边扫边出图。"
                } else {
                    "先选择存放电影或剧集的文件夹，LinPlayer 将以只读方式自动刮削海报墙，绝不修改任何源文件。"
                },
                color = c.fg3,
                style = Lp.type.meta.copy(lineHeight = 19.sp),
            )

            Spacer(Modifier.height(Sp.x4))

            if (configured) {
                PrimaryButton(
                    text = if (isScanning) "正在刮削中…" else "立即开始刮削",
                    onClick = onStartScan,
                    m = Modifier.fillMaxWidth(),
                    loading = isScanning,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                ) {
                    LpButton(
                        text = "调整刮削目录",
                        onClick = onPickDirs,
                        m = Modifier.weight(1f),
                        kind = BtnKind.Secondary,
                    )
                    LpButton(
                        text = "浏览文件夹",
                        onClick = onSwitchFolder,
                        m = Modifier.weight(1f),
                        kind = BtnKind.Secondary,
                    )
                }
            } else {
                PrimaryButton(
                    text = "选择刮削目录",
                    onClick = onPickDirs,
                    m = Modifier.fillMaxWidth(),
                )
                LpButton(
                    text = "先按文件夹浏览",
                    onClick = onSwitchFolder,
                    m = Modifier.fillMaxWidth(),
                    kind = BtnKind.Secondary,
                )
            }
        }
    }
}

/* ───────────────────────────── 内置文件夹浏览模式 ───────────────────────────── */

@Composable
private fun InlineFolderBrowser(
    serverId: String,
    sourceName: String,
    bottomClearance: androidx.compose.ui.unit.Dp,
    onPlayFile: (id: String, name: String) -> Unit,
    onOpenScrapeConfig: () -> Unit,
) {
    val app = LocalApp.current
    val c = Lp.colors

    var stack by remember(serverId) { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var entries by remember(serverId) { mutableStateOf<List<FolderItemEntry>>(emptyList()) }
    var state by remember(serverId) { mutableStateOf<Block<Unit>>(Block.Loading) }
    var retryTick by remember { mutableIntStateOf(0) }

    val curDirId = stack.lastOrNull()?.first.orEmpty()

    LaunchedEffect(serverId, curDirId, retryTick) {
        if (serverId.isBlank()) return@LaunchedEffect
        state = Block.Loading
        val r = runCatching {
            val a = buildMap<String, Any> {
                put("server_id", serverId)
                if (curDirId.isNotBlank()) put("dir_id", curDirId)
            }
            app.call("source.listDir", args(*a.toList().toTypedArray()))
        }
        state = r.fold(
            onSuccess = { v ->
                val rawArr = v.arr().ifEmpty {
                    v.obj()?.get("entries").arr().ifEmpty { v.obj()?.get("items").arr() }
                }
                entries = rawArr.mapNotNull { el ->
                    val o = el.obj() ?: return@mapNotNull null
                    val id = o.str("id") ?: return@mapNotNull null
                    FolderItemEntry(
                        id = id,
                        name = o.str("name") ?: id,
                        isDir = o.bool("is_dir"),
                        size = o.long("size"),
                    )
                }.sortedWith(compareByDescending<FolderItemEntry> { it.isDir }.thenBy { it.name.lowercase() })
                Block.Ok(Unit)
            },
            onFailure = { e ->
                val ce = e as? CoreException
                Block.Fail(ce?.code ?: "E_INTERNAL", ce?.advice ?: e.message ?: "无法读取目录")
            },
        )
    }

    Column(Modifier.fillMaxSize()) {
        // 可点击层级面包屑
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Sp.x16, vertical = Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
        ) {
            LpPill(
                text = sourceName,
                selected = stack.isEmpty(),
                onClick = { stack = emptyList() },
            )
            stack.forEachIndexed { idx, (_, name) ->
                Text("›", color = c.fg3, style = Lp.type.meta)
                LpPill(
                    text = name,
                    selected = idx == stack.lastIndex,
                    onClick = { stack = stack.take(idx + 1) },
                )
            }
        }

        when (val st = state) {
            is Block.Loading -> Column(
                Modifier.padding(horizontal = Sp.x16, vertical = Sp.x8),
                verticalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                repeat(7) { Skeleton(Modifier.fillMaxWidth().height(52.dp), LpRadius.card) }
            }
            is Block.Fail -> ErrorState(st.message, onRetry = { retryTick++ })
            is Block.Ok -> {
                if (entries.isEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Dim3("当前文件夹是空的")
                        Spacer(Modifier.height(Sp.x12))
                        LpButton("配置刮削目录", onOpenScrapeConfig, kind = BtnKind.Secondary)
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = Sp.x16,
                            top = Sp.x4,
                            end = Sp.x16,
                            bottom = bottomClearance + Sp.x20,
                        ),
                        verticalArrangement = Arrangement.spacedBy(Sp.x8),
                    ) {
                        items(entries, key = { it.id }) { e ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .lpGlass(shape = RoundedCornerShape(LpRadius.card), alpha = 0.74f, border = true)
                                    .pressable({
                                        if (e.isDir) stack = stack + (e.id to e.name)
                                        else onPlayFile(e.id, e.name)
                                    })
                                    .padding(horizontal = 14.dp, vertical = Sp.x12),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Sp.x12),
                            ) {
                                Icon(
                                    if (e.isDir) LpIcons.folder else LpIcons.file,
                                    null,
                                    Modifier.size(20.dp),
                                    tint = if (e.isDir) c.gold else c.fg2,
                                )
                                Column(Modifier.weight(1f)) {
                                    Body(e.name, maxLines = 2)
                                    e.size?.takeIf { it > 0 }?.let { sz ->
                                        fmtSize(sz)?.let {
                                            Dim3(it, m = Modifier.padding(top = 2.dp))
                                        }
                                    }
                                }
                                if (e.isDir) {
                                    Icon(LpIcons.chevR, null, Modifier.size(16.dp), tint = c.fg3)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
