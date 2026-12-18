package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.Page
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.BlockBox
import xyz.linplayer.app.ui.components.Body
import xyz.linplayer.app.ui.components.EmptyState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LocalTabReselect
import xyz.linplayer.app.ui.components.LpGlassSurface
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.MediaCard
import xyz.linplayer.app.ui.components.SectionTitle
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.StepperRow
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.components.rememberScrolled
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

/**
 * 收藏（底栏 Tab 2）：
 * - 3 列 2:3 海报网格 + 顶部 `LpPill` 排序筛选。
 * - 监听 `LocalTabReselect`（索引 2）平滑回顶。
 */
@Composable
fun FavoritesPage(nav: NavController) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val grid = rememberLazyGridState()
    val reselect = LocalTabReselect.current
    var block by keepState<Block<List<Item>>>("fav") { Block.Loading }
    var sort by keepState("fav.sort") { FAV_SORTS[0] }
    var fetchedSort by keepState<String?>("fav.as") { null }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reselect) {
        reselect?.collect { idx ->
            if (idx == 2) grid.animateScrollToItem(0)
        }
    }

    LaunchedEffect(reload, sort) {
        if (reload == 0 && block is Block.Ok && fetchedSort == sort) return@LaunchedEffect
        fetchedSort = sort
        block = when (val r = app.block("emby.listFavorites", args("sort" to sort))) {
            is Block.Ok -> Block.Ok(Page.from(r.value).items)
            is Block.Fail -> r
            else -> Block.Loading
        }
    }
    LaunchedEffect(Unit) { app.invalidate.collect { if (it == "library" || it == "all") reload++ } }

    LpScaffold(
        title = "收藏",
        scrolled = rememberScrolled(grid),
        actions = {
            LpIconButton(LpIcons.rewind, "观看历史") { nav.navigate(Route.History) }
            LpIconButton(LpIcons.plugin, "数据源收藏") { nav.navigate(Route.SourceFavorites) }
        },
    ) { pad ->
        BlockBox(block, { reload++ }, skeleton = { GridSkel(pad) }) { items ->
            if (items.isEmpty()) {
                EmptyState(
                    "还没有收藏任何内容",
                    "在任意封面上长按 → 收藏，或在详情页轻点右上角红心。收藏会随服务器同步。",
                    LpIcons.heart,
                )
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    state = grid,
                    contentPadding = PaddingValues(
                        start = Sp.x16,
                        top = Sp.x8,
                        end = Sp.x16,
                        bottom = pad.calculateBottomPadding() + Sp.x12,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                    verticalArrangement = Arrangement.spacedBy(Sp.x16),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Row(
                            Modifier.fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(bottom = Sp.x6),
                            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        ) {
                            FAV_SORTS.forEach { s ->
                                LpPill(text = s, selected = s == sort, onClick = { sort = s })
                            }
                        }
                    }
                    items(items, key = { it.id }) {
                        MediaCard(
                            item = it,
                            imageUrl = app.imageUrl(it.id, "Primary", 330),
                            onOpen = { nav.navigate(Route.Detail(it.id, it.type)) },
                            m = Modifier.fillMaxWidth(),
                            menu = cardActions(app, scope, it),
                        )
                    }
                }
            }
        }
    }
}

/** 收藏排序档位。必须和核心层 `emby.FavoriteSorts` 逐字一致。 */
private val FAV_SORTS = listOf("更新时间", "名称", "评分", "年份")

/**
 * 下载管理：
 * - 无边框 `s1` 并发设置容器 + 任务卡片，数字进度与速率采用 `tnum`。
 * - 保留 `download.list` / `download.setThreads` / `download.clearCompleted` / `download.pause` / `download.resume` / `download.remove`。
 */
@Composable
fun DownloadsPage(nav: NavController) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()

    data class Task(
        val id: String,
        val title: String,
        val state: String,
        val progress: Float,
        val speed: String,
    )

    var tasks by remember { mutableStateOf<List<Task>>(emptyList()) }
    var threads by remember { mutableStateOf(2.0) }
    var loaded by remember { mutableStateOf(false) }

    fun parse(e: JsonElement?): List<Task> = e.arr().mapNotNull {
        val o = it.obj() ?: return@mapNotNull null
        val total = o.long("total_bytes") ?: 0
        val done = o.long("bytes") ?: 0
        Task(
            id = o.str("id") ?: return@mapNotNull null,
            title = o.str("title") ?: o.str("name") ?: "下载任务",
            state = o.str("state") ?: "running",
            progress = if (total > 0) (done.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f,
            speed = o.long("speed")?.let { s -> "%.1f MB/s".format(s / 1024.0 / 1024.0) } ?: "",
        )
    }

    LaunchedEffect(Unit) {
        tasks = parse(runCatching { app.call("download.list") }.getOrNull())
        val cur = runCatching { app.call("download.setThreads") }.getOrNull().obj()
        threads = (cur.long("threads") ?: 2L).toDouble()
        loaded = true
        app.core.events.collect { ev ->
            if (ev.name == "download.progress") {
                tasks = parse(runCatching { app.call("download.list") }.getOrNull())
            }
        }
    }

    LpScaffold(
        title = "下载",
        onBack = { nav.popBackStack() },
        scrolled = rememberScrolled(list),
        actions = {
            LpIconButton(LpIcons.trash, "清除已完成") {
                scope.launch {
                    runCatching { app.call("download.clearCompleted") }
                        .onSuccess { app.toast("已清除完成的记录（文件保留）", ToastKind.Ok) }
                        .onFailure { app.report(it) }
                }
            }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize()) {
            LpGlassSurface(
                modifier = Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12),
                shape = RoundedCornerShape(LpRadius.panel),
                alpha = 0.76f,
            ) {
                StepperRow(
                    label = "同时下载",
                    value = threads,
                    min = 1.0,
                    max = 4.0,
                    step = 1.0,
                    onChange = { v ->
                        threads = v
                        scope.launch {
                            runCatching { app.call("download.setThreads", args("threads" to v.toInt())) }
                                .onFailure { app.report(it) }
                        }
                    },
                    sub = "线程数取决于服务端是否支持多连接",
                    fmt = { it.toInt().toString() },
                )
            }
            if (!loaded) {
                Skeleton(
                    Modifier.fillMaxWidth().height(72.dp).padding(horizontal = Sp.x16),
                    corner = LpRadius.card,
                )
            } else if (tasks.isEmpty()) {
                EmptyState(
                    "下载队列是空的",
                    "详情页长按菜单可将影片或剧集加入下载，离线也能观看。",
                    LpIcons.download,
                )
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = list,
                    contentPadding = PaddingValues(
                        start = Sp.x16,
                        top = Sp.x4,
                        end = Sp.x16,
                        bottom = pad.calculateBottomPadding() + Sp.x16,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Sp.x10),
                ) {
                    items(tasks, key = { it.id }) { t ->
                        Column(
                            Modifier.fillMaxWidth()
                                .lpGlass(shape = RoundedCornerShape(LpRadius.card), alpha = 0.74f, border = true)
                                .padding(Sp.x16),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Body(t.title, maxLines = 2)
                                    Text(
                                        text = buildString {
                                            append("${(t.progress * 100).toInt()}%")
                                            if (t.speed.isNotEmpty()) append(" · ${t.speed}")
                                        },
                                        color = Lp.colors.fg3,
                                        style = Lp.type.metaNum,
                                        modifier = Modifier.padding(top = Sp.x2),
                                    )
                                }
                                LpIconButton(
                                    if (t.state == "paused") LpIcons.play else LpIcons.pause,
                                    if (t.state == "paused") "继续" else "暂停",
                                ) {
                                    scope.launch {
                                        runCatching {
                                            app.call(
                                                if (t.state == "paused") "download.resume" else "download.pause",
                                                args("id" to t.id),
                                            )
                                        }.onFailure { app.report(it) }
                                    }
                                }
                                LpIconButton(LpIcons.close, "删除任务与文件") {
                                    scope.launch {
                                        runCatching { app.call("download.remove", args("id" to t.id)) }
                                            .onFailure { app.report(it) }
                                    }
                                }
                            }
                            Spacer(Modifier.height(Sp.x10))
                            Box(
                                Modifier.fillMaxWidth()
                                    .height(3.dp)
                                    .clip(RoundedCornerShape(LpRadius.pill))
                                    .background(Lp.colors.s3)
                            ) {
                                Box(
                                    Modifier.fillMaxWidth(t.progress)
                                        .fillMaxSize()
                                        .clip(RoundedCornerShape(LpRadius.pill))
                                        .background(Lp.colors.acc)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GridSkel(pad: PaddingValues) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Sp.x16,
            top = Sp.x12,
            end = Sp.x16,
            bottom = pad.calculateBottomPadding() + Sp.x12,
        ),
        horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        verticalArrangement = Arrangement.spacedBy(Sp.x16),
    ) {
        items(List(12) { it }) {
            Column {
                Skeleton(Modifier.fillMaxWidth().aspectRatio(2f / 3f), corner = LpRadius.card)
                Spacer(Modifier.height(Sp.x6))
                Skeleton(Modifier.fillMaxWidth(0.78f).height(12.dp), corner = LpRadius.tag)
            }
        }
    }
}

/**
 * 按类型 / 标签 / 工作室浏览条目（3 列 2:3 海报网格 + 触底翻页）。
 */
@Composable
fun FacetPage(nav: NavController, entry: NavBackStackEntry) {
    val route = entry.toRoute<Route.Facet>()
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val grid = rememberLazyGridState()
    var items by remember { mutableStateOf<List<Item>>(emptyList()) }
    var first by remember { mutableStateOf<Block<Unit>>(Block.Loading) }
    var total by remember { mutableStateOf<Long?>(null) }
    var loading by remember { mutableStateOf(false) }

    suspend fun fetch(offset: Int) {
        val q = buildMap<String, Any> {
            put("start_index", offset)
            put("limit", FACET_PAGE)
            put("sort_by", "SortName")
            put("sort_order", "Ascending")
            put(facetParam(route.kind), jsonArrayOf(listOf(route.value)))
        }
        val a = mapOf("parent_id" to "", "query" to args(*q.toList().toTypedArray()))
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
    LaunchedEffect(route.kind, route.value) { fetch(0) }

    val needMore by remember {
        derivedStateOf {
            val last = grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            items.isNotEmpty() && last >= items.size - 8 &&
                (total == null || items.size < (total ?: 0))
        }
    }
    LaunchedEffect(needMore) {
        if (!needMore || loading) return@LaunchedEffect
        loading = true
        fetch(items.size)
        loading = false
    }

    val kindName = when (route.kind) {
        "tag" -> "标签"
        "studio" -> "工作室"
        else -> "类型"
    }
    LpScaffold(
        title = route.label,
        subtitle = kindName,
        onBack = { nav.popBackStack() },
        scrolled = rememberScrolled(grid),
    ) { pad ->
        BlockBox(first, { scope.launch { fetch(0) } }, skeleton = { GridSkel(pad) }) {
            if (items.isEmpty()) {
                EmptyState(
                    "没有找到「${route.label}」下的内容",
                    "这台服务器上可能没有刮削到这一项，或者它位于已屏蔽的媒体库中。",
                    LpIcons.search,
                )
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    modifier = Modifier.fillMaxSize(),
                    state = grid,
                    contentPadding = PaddingValues(
                        start = Sp.x16,
                        top = Sp.x8,
                        end = Sp.x16,
                        bottom = pad.calculateBottomPadding() + Sp.x12,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                    verticalArrangement = Arrangement.spacedBy(Sp.x16),
                ) {
                    items(items, key = { it.id }) {
                        MediaCard(
                            item = it,
                            imageUrl = app.imageUrl(it.id, "Primary", 330),
                            onOpen = { nav.navigate(Route.Detail(it.id, it.type)) },
                            m = Modifier.fillMaxWidth(),
                            menu = cardActions(app, scope, it),
                        )
                    }
                }
            }
        }
    }
}

private const val FACET_PAGE = 120

internal fun facetParam(kind: String): String = when (kind) {
    "tag" -> "tags"
    "studio" -> "studio_ids"
    else -> "genres"
}

// ---------------------------------------------------------------- 全局观看历史

private fun clockOf(secs: Double): String {
    val s = secs.toInt()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}

/**
 * 全局观看历史：
 * - 顶部 `LpPill` 切换当前服务器 / 全部服务器。
 * - 无边框 `s1` 分组列表 + 0.5dp 内缩发丝线 + `tnum` 时间与进度展示。
 */
@Composable
fun HistoryPage(nav: NavController) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var onlyCurrent by remember { mutableStateOf(true) }
    var recs by remember { mutableStateOf<List<JsonObject>?>(null) }

    LaunchedEffect(onlyCurrent) {
        recs = runCatching { app.call("emby.watchHistoryList", args("current_only" to onlyCurrent)) }
            .getOrNull().arr().mapNotNull { it.obj() }
            .sortedByDescending { it.long("last_played_at") ?: 0L }
    }

    LpScaffold(
        title = "观看历史",
        onBack = { nav.popBackStack() },
        scrolled = rememberScrolled(list),
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = list,
            contentPadding = PaddingValues(bottom = pad.calculateBottomPadding() + Sp.x20),
        ) {
            item("scope") {
                Row(
                    Modifier.padding(horizontal = Sp.x16, vertical = Sp.x10),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    LpPill("当前服务器", selected = onlyCurrent, onClick = { onlyCurrent = true })
                    LpPill("全部服务器", selected = !onlyCurrent, onClick = { onlyCurrent = false })
                }
            }
            item("src") { SourceHistoryRow(nav) }
            val rows = recs
            if (rows == null) {
                item("skel") {
                    Column(
                        Modifier.padding(Sp.x16),
                        verticalArrangement = Arrangement.spacedBy(Sp.x10),
                    ) {
                        repeat(4) { Skeleton(Modifier.fillMaxWidth().height(56.dp), corner = LpRadius.card) }
                    }
                }
            } else if (rows.isEmpty()) {
                item("none") {
                    EmptyState(
                        "还没有观看记录",
                        "看过的影片会记录在本机，切换服务器后依然保留。",
                        LpIcons.rewind,
                    )
                }
            } else {
                item("h") { SectionTitle("服务器") }
                item("list") {
                    val visible = rows.take(200)
                    Column(
                        Modifier.fillMaxWidth()
                            .padding(horizontal = Sp.x16)
                            .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.74f, border = true)
                    ) {
                        visible.forEachIndexed { idx, rec ->
                            if (idx > 0) Hairline(Modifier.padding(start = Sp.x16))
                            val series = rec.str("series_title").orEmpty()
                            val title = rec.str("title").orEmpty()
                            val pos = (rec.long("last_position_ticks") ?: 0L) / 1e7
                            val run = (rec.long("run_time_ticks") ?: 0L) / 1e7
                            val right = if (rec.bool("played")) "已看完"
                            else if (run > 0) "${clockOf(pos)} / ${clockOf(run)}"
                            else clockOf(pos)
                            val itemId = rec.str("last_emby_item_id")
                            val sid = (rec.str("scope_key") ?: "").substringBeforeLast(':', "")
                            val whenMs = rec.long("last_played_at") ?: 0L
                            val whenText = if (whenMs > 0) {
                                java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                                    .format(java.util.Date(whenMs))
                            } else ""

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 52.dp)
                                    .pressable({
                                        if (itemId.isNullOrEmpty()) {
                                            app.toast("这条记录没有对应的条目，换服务器后要先在设置里「扫描恢复」")
                                            return@pressable
                                        }
                                        scope.launch {
                                            if (sid.isNotEmpty()) {
                                                runCatching {
                                                    app.call("account.setActiveServer", args("server_id" to sid))
                                                }.onSuccess {
                                                    app.refreshSession()
                                                }.onFailure {
                                                    app.report(it)
                                                    return@launch
                                                }
                                            }
                                            nav.navigate(
                                                Route.Detail(itemId, if (series.isEmpty()) "Movie" else "Episode")
                                            )
                                        }
                                    })
                                    .padding(horizontal = Sp.x16, vertical = Sp.x10),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = if (series.isEmpty()) title else "$series · $title",
                                        color = Lp.colors.fg,
                                        style = Lp.type.body,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (whenText.isNotEmpty()) {
                                        Text(
                                            text = whenText,
                                            color = Lp.colors.fg3,
                                            style = Lp.type.metaNum,
                                            maxLines = 1,
                                            modifier = Modifier.padding(top = Sp.x2),
                                        )
                                    }
                                }
                                Text(
                                    text = right,
                                    color = if (rec.bool("played")) Lp.colors.ok else Lp.colors.fg2,
                                    style = Lp.type.metaNum,
                                    maxLines = 1,
                                    modifier = Modifier.padding(start = Sp.x12),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
