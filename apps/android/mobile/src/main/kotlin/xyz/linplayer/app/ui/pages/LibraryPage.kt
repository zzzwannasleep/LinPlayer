package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.Page
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim2
import xyz.linplayer.app.ui.components.EmptyState
import xyz.linplayer.app.ui.components.ErrorState
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.MediaCard
import xyz.linplayer.app.ui.components.OptRow
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.PluginTheme
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale

/**
 * 排序档位。「更新时间」≠「加入时间」—— 前者是这部剧**最近一集**入库的时间,追更要的是它。
 * 第一条就是默认档（`DateLastContentAdded` 降序）。
 */
private val SORTS = listOf(
    "更新时间" to "DateLastContentAdded",
    "加入时间" to "DateCreated",
    "上映日期" to "PremiereDate",
    "名称 A→Z" to "SortName",
    "年份" to "ProductionYear",
    "评分" to "CommunityRating",
)

/** 评分下限固定五档。 */
private val RATINGS = listOf("不限" to 0, "9 分以上" to 9, "8 分以上" to 8, "7 分以上" to 7, "6 分以上" to 6)

private const val PAGE = 120

/**
 * 该不该重拉第一页。
 *
 * ☠ 这道闸原来只判「手里有没有结果」,于是**换了筛选也当成「已经有了」直接跳过**。
 * 判据必须带上「手里这份是按哪套筛选拉的」。
 */
internal fun needRefetch(hasItems: Boolean, ok: Boolean, fetchedAs: String?, key: String): Boolean =
    !(hasItems && ok && fetchedAs == key)

/**
 * 媒体库详情页(U1.4)。Monochrome Gallery 极简折叠大标题 + 单行药丸筛选 + 底部抽屉(`LpSheet`)。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryPage(nav: NavController, entry: NavBackStackEntry) {
    val route = entry.toRoute<Route.Library>()
    val app = LocalApp.current
    val c = Lp.colors
    val scope = rememberCoroutineScope()
    val grid = rememberLazyGridState()

    // ★ 键必须带 viewId —— 库 A 和库 B 是两页,共用一个键会串数据
    val ck = "lib.${route.viewId}"
    var items by keepState<List<Item>>("$ck.items") { emptyList() }
    var total by keepState<Long?>("$ck.total") { null }
    var first by keepState<Block<Unit>>("$ck.first") { Block.Loading }
    var loadingMore by remember { mutableStateOf(false) }

    var sort by keepState("$ck.sort") { SORTS[0] }
    var minRating by keepState("$ck.rating") { RATINGS[0] }
    var genre by keepState<String?>("$ck.genre") { null }
    // null = 全部, false = 未看, true = 已看（对应 core/emby/lists.go ItemQuery.Played）
    var playedFilter by keepState<Boolean?>("$ck.played") { null }
    var fetchedAs by keepState<String?>("$ck.as") { null }

    var showSort by remember { mutableStateOf(false) }
    var showFilter by remember { mutableStateOf(false) }
    var filters by remember { mutableStateOf<Block<List<String>>>(Block.Loading) }

    val session by app.session.collectAsStateWithLifecycle()
    val isLocalOrCloud = isLocalOrCloudKind(session?.sourceKind)
    val serverId = session?.server.orEmpty()
    var unmatchedCount by remember(serverId) { mutableStateOf(0) }
    var showUnmatched by remember { mutableStateOf(false) }
    var rematchEntry by remember { mutableStateOf<UnmatchedEntry?>(null) }
    var scanReload by remember { mutableStateOf(0) }

    LaunchedEffect(serverId, isLocalOrCloud, scanReload) {
        if (!isLocalOrCloud || serverId.isBlank()) {
            unmatchedCount = 0
            return@LaunchedEffect
        }
        val res = runCatching {
            app.call("localmedia.unmatched", args("server_id" to serverId, "start" to 0, "limit" to 1)).obj()
        }.getOrNull()
        unmatchedCount = (res.long("total") ?: 0L).toInt()
    }

    val advancedFilterCount = (if (genre != null) 1 else 0) + (if (minRating.second > 0) 1 else 0)
    val hasAdvancedFilter = advancedFilterCount > 0
    val hasAnyFilter = hasAdvancedFilter || playedFilter != null
    val filterKey = "${sort.second}|${minRating.second}|${genre.orEmpty()}|${playedFilter?.toString().orEmpty()}"

    /* ☠ **这条命令收的是 `parent_id` + 一个嵌套的 `query` 对象**,不是平铺参数。 */
    suspend fun fetch(offset: Int) {
        val q = buildMap<String, Any> {
            put("start_index", offset); put("limit", PAGE)
            put("sort_by", sort.second)
            put("sort_order", if (sort.second == "SortName") "Ascending" else "Descending")
            if (minRating.second > 0) put("rating_min", minRating.second)
            genre?.let { put("genres", jsonArrayOf(listOf(it))) }
            playedFilter?.let { put("played", it) }
        }
        val a = buildMap<String, Any> {
            put("parent_id", route.viewId)
            put("query", args(*q.toList().toTypedArray()))
        }
        when (val r = app.block("emby.listItemsPage", args(*a.toList().toTypedArray()))) {
            is Block.Ok -> {
                val p = Page.from(r.value)
                items = if (offset == 0) p.items else items + p.items
                total = p.total
                first = Block.Ok(Unit)
            }
            is Block.Fail -> if (offset == 0) first = r
            else -> Unit
        }
    }

    // 进库时并发拉分面与第一页条目
    LaunchedEffect(route.viewId, filterKey) {
        if (!needRefetch(items.isNotEmpty(), first is Block.Ok, fetchedAs, filterKey)) return@LaunchedEffect
        first = Block.Loading; items = emptyList(); total = null
        fetchedAs = filterKey
        coroutineScope {
            launch { fetch(0) }
            if (filters !is Block.Ok) launch {
                filters = when (val r = app.block("emby.getFilters", args("parent_id" to route.viewId))) {
                    is Block.Ok -> Block.Ok(r.value.obj().strList("genres"))
                    is Block.Fail -> r
                    else -> Block.Loading
                }
            }
        }
    }

    // 分页触发：看 layoutInfo + 防重入闩
    val needMore by remember {
        derivedStateOf {
            val last = grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            items.isNotEmpty() && last >= items.size - 4
        }
    }
    LaunchedEffect(Unit) {
        snapshotFlow { needMore }.collect { want ->
            if (!want || loadingMore) return@collect
            if (total != null && items.size >= (total ?: 0)) return@collect
            loadingMore = true
            fetch(items.size)
            loadingMore = false
        }
    }

    // 折叠大标题状态：滚出大标题后在顶栏浮现紧凑 Title + 总数
    val collapsed by remember(grid) {
        derivedStateOf { grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 72 }
    }

    val cols = posterColumns()

    LpScaffold(
        title = if (collapsed) route.title else null,
        subtitle = if (collapsed && total != null) "$total 部" else null,
        onBack = { nav.popBackStack() },
        scrolled = collapsed,
        actions = {
            if (isLocalOrCloud && serverId.isNotBlank()) {
                LpIconButton(LpIcons.refresh, "扫描刷新") {
                    scope.launch {
                        runCatching { app.call("localmedia.scan", args("server_id" to serverId)) }
                            .onSuccess { app.toast("已开始后台扫描", ToastKind.Info) }
                            .onFailure { app.report(it) }
                    }
                }
                LpIconButton(LpIcons.folder, "文件夹视图") { nav.navigate(Route.Browse) }
            }
            LpIconButton(LpIcons.search, "在这个库里搜") { nav.navigate(Route.Search(route.viewId)) }
        },
    ) { pad ->
        LazyVerticalGrid(
            columns = GridCells.Fixed(cols),
            modifier = Modifier.fillMaxSize(),
            state = grid,
            contentPadding = PaddingValues(
                start = Sp.x16,
                end = Sp.x16,
                bottom = pad.calculateBottomPadding(),
            ),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
            verticalArrangement = Arrangement.spacedBy(Sp.x12),
        ) {
            if (isLocalOrCloud && serverId.isNotBlank()) {
                item("scan-banner", span = { GridItemSpan(maxLineSpan) }) {
                    ScanProgressBanner(
                        serverId = serverId,
                        onFinished = {
                            scanReload++
                            scope.launch { fetch(0) }
                        },
                    )
                }
            }
            // 1. 极简折叠大标题（Display + 等宽数字计数）
            item("head", span = { GridItemSpan(maxLineSpan) }) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = Sp.x4, bottom = Sp.x4)
                        .graphicsLayer {
                            val off = if (grid.firstVisibleItemIndex == 0)
                                grid.firstVisibleItemScrollOffset.toFloat() else 120f
                            alpha = (1f - off / 120f).coerceIn(0f, 1f)
                        },
                ) {
                    Text(
                        text = route.title,
                        color = c.fg,
                        style = Lp.type.display,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (total != null) {
                        Spacer(Modifier.height(Sp.x4))
                        Text(
                            text = "$total 部",
                            color = c.fg3,
                            style = Lp.type.metaNum,
                        )
                    }
                }
            }

            // 2. 半透明玻璃分段状态筛选 + 紧凑排序 / 筛选入口
            item("filters", span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(top = Sp.x4, bottom = Sp.x8),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val segShape = RoundedCornerShape(LpRadius.pill)
                    Row(
                        Modifier
                            .lpGlass(shape = segShape, alpha = 0.72f, border = true)
                            .padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf("全部" to null, "未看" to false, "已看" to true).forEach { (label, value) ->
                            val selected = playedFilter == value
                            val src = remember { MutableInteractionSource() }
                            Box(
                                Modifier
                                    .lpPressScale(src)
                                    .clip(segShape)
                                    .then(if (selected) Modifier.background(c.primaryBg) else Modifier)
                                    .clickable(
                                        interactionSource = src,
                                        indication = null,
                                        onClick = { playedFilter = value },
                                    )
                                    .padding(horizontal = Sp.x12, vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    color = if (selected) c.primaryFg else c.fg2,
                                    fontSize = 13.sp,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    LpPill(
                        text = sort.first,
                        selected = sort != SORTS[0],
                        onClick = { showSort = true },
                        icon = LpIcons.sort,
                    )
                    LpPill(
                        text = if (hasAdvancedFilter) "筛选 · $advancedFilterCount" else "筛选",
                        selected = hasAdvancedFilter,
                        onClick = { showFilter = true },
                        icon = LpIcons.filter,
                    )
                    if (isLocalOrCloud && serverId.isNotBlank()) {
                        LpPill(
                            text = if (unmatchedCount > 0) "未识别 ($unmatchedCount)" else "未识别",
                            selected = unmatchedCount > 0,
                            onClick = { showUnmatched = true },
                            icon = LpIcons.info,
                        )
                    }
                }
            }

            // 3. 内容区：Loading 骨架 / Fail / Empty / 3 列 2:3 海报网格
            when (val st = first) {
                is Block.Loading -> {
                    items(12, key = { "skel-$it" }) {
                        Column {
                            Skeleton(Modifier.fillMaxWidth().aspectRatio(2f / 3f), corner = LpRadius.card)
                            Spacer(Modifier.height(Sp.x6))
                            Skeleton(Modifier.fillMaxWidth(0.76f).height(12.dp), corner = LpRadius.tag)
                        }
                    }
                }

                is Block.Fail -> if (!st.isSilent) {
                    item("err", span = { GridItemSpan(maxLineSpan) }) {
                        ErrorState(st.message, { scope.launch { fetch(0) } }, Modifier.padding(top = Sp.x26))
                    }
                }

                is Block.Ok -> {
                    if (items.isEmpty()) {
                        item("empty", span = { GridItemSpan(maxLineSpan) }) {
                            EmptyState(
                                title = if (hasAnyFilter) "当前筛选没有结果" else "这个库还没有内容",
                                desc = if (hasAnyFilter) "把条件放宽一点,或者清除筛选。" else "服务器上这个库是空的。",
                                actionLabel = if (hasAnyFilter) "清除筛选" else null,
                                onAction = if (hasAnyFilter) ({
                                    genre = null
                                    minRating = RATINGS[0]
                                    playedFilter = null
                                }) else null,
                                m = Modifier.padding(top = Sp.x20),
                            )
                        }
                    } else {
                        items(items, key = { it.id }, contentType = { "poster" }) { it2 ->
                            MediaCard(
                                item = it2,
                                imageUrl = app.imageUrl(it2.id, "Primary", 330),
                                onOpen = { nav.navigate(Route.Detail(it2.id, it2.type)) },
                                m = Modifier.fillMaxWidth(),
                                menu = cardActions(app, scope, it2),
                            )
                        }
                    }
                }
            }
        }
    }

    // 排序底部抽屉（半透明玻璃面板 LpSheet）
    if (showSort) {
        LpSheet(onDismiss = { showSort = false }, title = "排序方式") {
            val sortCardShape = RoundedCornerShape(LpRadius.card)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(sortCardShape)
                    .background(c.s2)
                    .border(Dim.hairline, c.line, sortCardShape),
            ) {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    SORTS.forEach { s ->
                        OptRow(
                            label = s.first,
                            onClick = { sort = s; showSort = false },
                            selected = s == sort,
                        )
                    }
                }
            }
        }
    }

    // 筛选底部抽屉（无描边 LpSheet）
    if (showFilter) {
        LpSheet(onDismiss = { showFilter = false }, title = "筛选") {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text("评分下限", color = c.fg3, style = Lp.type.meta, modifier = Modifier.padding(bottom = Sp.x8))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                    verticalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    RATINGS.forEach { r ->
                        LpPill(
                            text = r.first,
                            selected = r == minRating,
                            onClick = { minRating = r },
                        )
                    }
                }

                Spacer(Modifier.height(Sp.x20))
                Text("类型", color = c.fg3, style = Lp.type.meta, modifier = Modifier.padding(bottom = Sp.x8))
                when (val f = filters) {
                    is Block.Loading -> Dim2("正在取分面…", Modifier.padding(vertical = Sp.x8))
                    // 分面拉不到要在筛选面板里明说,不能静默变成「此库没有分面」
                    is Block.Fail -> if (!f.isSilent) Dim2("分面取不到:${f.message}", Modifier.padding(vertical = Sp.x8))
                    is Block.Ok -> if (f.value.isEmpty()) {
                        Dim2("这个库没有类型分面", Modifier.padding(vertical = Sp.x8))
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                            verticalArrangement = Arrangement.spacedBy(Sp.x8),
                        ) {
                            f.value.forEach { g ->
                                LpPill(
                                    text = g,
                                    selected = genre == g,
                                    onClick = { genre = if (genre == g) null else g },
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(Sp.x20))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                ) {
                    if (hasAdvancedFilter) {
                        LpButton(
                            text = "重置",
                            onClick = { genre = null; minRating = RATINGS[0] },
                            m = Modifier.weight(1f),
                            kind = BtnKind.Secondary,
                        )
                    }
                    PrimaryButton(
                        text = "完成",
                        onClick = { showFilter = false },
                        m = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(Sp.x8))
            }
        }
    }

    if (showUnmatched && serverId.isNotBlank()) {
        UnmatchedSheet(
            serverId = serverId,
            onDismiss = { showUnmatched = false },
            onPickForRematch = { entry ->
                showUnmatched = false
                rematchEntry = entry
            },
        )
    }
    rematchEntry?.let { entry ->
        RematchSheet(
            serverId = serverId,
            fileIds = listOf(entry.fileId),
            initialQuery = entry.fileName,
            onDismiss = { rematchEntry = null },
            onApplied = {
                scanReload++
                scope.launch { fetch(0) }
            },
        )
    }
}

/** 海报列数。插件主题的 `layout.posterColumns` 覆盖官方的 3(SPEC 11.4)。 */
@Composable
private fun posterColumns(): Int = PluginTheme.posterColumns(LocalConfiguration.current.screenWidthDp, 3)
