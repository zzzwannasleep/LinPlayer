package xyz.linplayer.app.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.View
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.FullState
import xyz.linplayer.app.tv.kit.InlineError
import xyz.linplayer.app.tv.kit.ProvideColumnKeyline
import xyz.linplayer.app.tv.kit.ProvideRowKeyline
import xyz.linplayer.app.tv.kit.RowTitle
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.contentArea
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.map
import xyz.linplayer.app.ui.theme.LpIcons

/**
 * 首页(UI_TV.md §7.2)。
 *
 * ☠ 五块**各自并发、各自骨架、各自出错**,不设屏障 —— 等齐再画 = 机顶盒上整屏黑到像死机。
 * ★ 数据留在 PageCache 里:返回首页不许整屏重新骨架化;Hero 的随机推荐尤其不能重拉。
 */
@Composable
fun HomePage() {
    val app = LocalApp.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val overlay = rememberOverlay()
    val setTopBarElevated = LocalSetTopBarElevated.current

    val scrape = LocalSourceScrapeState.current
    val refreshScrape = LocalRefreshSourceScrape.current
    if (LocalIsLocalSource.current) {
        LaunchedEffect(Unit) { setTopBarElevated(false) }
        val srcLabel = cloudDriveDisplayName(scrape?.sourceKind).ifBlank { "本机文件夹" }
        Box(Modifier.contentArea()) {
            FullState(
                if (scrape?.isCloudDrive == true) LpIcons.cloud else LpIcons.folder,
                "「$srcLabel」当前处于文件夹浏览模式",
                sub = "开启本地刮削海报墙后，这里将展示最近入库与继续观看",
                buttons = listOf("打开文件夹", "切换为海报墙"),
                onButton = { idx ->
                    if (idx == 0) {
                        nav.rail(TvRoute.Library())
                    } else if (scrape != null) {
                        scope.launch {
                            runCatching {
                                app.call(
                                    "localmedia.setSourceConfig",
                                    args("server_id" to scrape.serverId, "enabled" to true, "default_view" to "library"),
                                )
                            }.onSuccess {
                                runCatching { app.call("localmedia.scan", args("server_id" to scrape.serverId)) }
                                refreshScrape()
                            }.onFailure { app.report(it) }
                        }
                    }
                },
            )
        }
        return
    }

    val session by app.session.collectAsStateWithLifecycle()
    val server = session?.server
    val ck = "tv.home.$server"
    var hero by keepState<Block<List<Item>>>("$ck.hero") { Block.Loading }
    var resume by keepState<Block<List<Item>>>("$ck.resume") { Block.Loading }
    var nextUp by keepState<Block<List<Item>>>("$ck.next") { Block.Loading }
    var views by keepState<Block<List<View>>>("$ck.views") { Block.Loading }
    var latest by keepState<Map<String, Block<List<Item>>>>("$ck.latest") { emptyMap() }
    var collections by keepState<Block<List<Item>>>("$ck.coll") { Block.Loading }
    var reload by remember { mutableIntStateOf(0) }
    var resumeReload by remember { mutableIntStateOf(0) }
    /* 插件声明的首页栏目(SPEC 6.1,D303)。桌面和手机 2026-09-21 接通,TV 这一端当时没做
       —— 官方那几行是按 Emby 的 Item 写的,插件给的是数据源形状的 JSON,得另走一条。 */
    var pluginSections by keepState<List<JsonObject>>("tv.home.plugins") { emptyList() }
    LaunchedEffect(reload) {
        pluginSections = runCatching { app.call("plugin.homeSections") }.getOrNull().arr().mapNotNull { it.obj() }
            .filter { !it.str("id").isNullOrEmpty() && !it.str("plugin_id").isNullOrEmpty() }
    }

    /* 回来时后台静默刷新:结果回来才替换,**一次拉取失败不把手里已有的冲掉**。 */
    fun <T> keep(old: Block<T>, new: Block<T>) = if (new is Block.Fail && old is Block.Ok) old else new
    LaunchedEffect(server, reload, resumeReload) {
        launch { resume = keep(resume, app.block("emby.listResume", args("limit" to 20)).map { Item.list(it) }) }
        launch { nextUp = keep(nextUp, app.block("emby.listNextUp", args("limit" to 20)).map { Item.list(it) }) }
    }
    LaunchedEffect(server, reload) {
        if (hero !is Block.Ok || reload > 0) launch { hero = keep(hero, app.block("emby.listRandom", args("limit" to 7)).map { Item.list(it) }) }
        launch { collections = keep(collections, app.block("emby.listCollections").map { Item.list(it) }) }
        launch {
            val v = app.block("emby.views").map { View.list(it) }
            views = keep(views, v)
            v.valueOrNull?.forEach { view ->
                launch {
                    val r = app.block("emby.listLatest", args("parent_id" to view.id, "limit" to 20)).map { Item.list(it) }
                    latest = latest + (view.id to keep(latest[view.id] ?: Block.Loading, r))
                }
            }
        }
    }

    val mem = LocalFocusMemory.current
    val rail = LocalRailFocus.current
    val mergedResume = remember(resume, nextUp) { mergeResumeAndNextUp(resume, nextUp) }
    val menu: (Item) -> Unit = { item -> overlay.openCardMenu(app, nav, scope, item) { if (it == "blocked") reload++ } }
    val resumeMenu: (Item) -> Unit = { item ->
        overlay.openCardMenu(app, nav, scope, item, inResume = true) { tag ->
            when (tag) {
                "blocked" -> reload++
                "hidden" -> {
                    val dropSeries = item.seriesId?.takeIf { it.isNotBlank() }
                    val curList = mergedResume.valueOrNull.orEmpty()
                    val idx = curList.indexOfFirst { it.id == item.id }
                    val remaining = curList.filterNot { it.id == item.id || (dropSeries != null && it.seriesId == dropSeries) }
                    mem.key = when {
                        remaining.isNotEmpty() -> "home.resume.${remaining[idx.coerceAtMost(remaining.lastIndex)].id}"
                        else -> "home.hero"
                    }
                    fun Block<List<Item>>.prune(): Block<List<Item>> = if (this is Block.Ok) {
                        Block.Ok(value.filterNot { it.id == item.id || (dropSeries != null && it.seriesId == dropSeries) })
                    } else this
                    resume = resume.prune()
                    nextUp = nextUp.prune()
                    resumeReload++
                }
            }
        }
    }
    val allEmpty = listOf(hero, mergedResume, collections).all { it is Block.Ok && it.value.isEmpty() } &&
        views.let { it is Block.Ok && it.value.isEmpty() } &&
        // 官方内容全空但插件有栏目时**不能**换成空状态页:那一屏正是插件栏目最该出现的时候
        pluginSections.isEmpty()

    Box(Modifier.fillMaxSize()) {
        if (allEmpty) {
            LaunchedEffect(Unit) { setTopBarElevated(false) }
            Box(Modifier.contentArea()) {
                FullState(LpIcons.server, "这台服务器上还没有内容", buttons = listOf("去服务器页"),
                    onButton = { nav.rail(TvRoute.Servers) })
            }
        } else {
            val list = rememberLazyListState()
            val scrolledPastHero by remember {
                derivedStateOf { list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > 28 }
            }
            LaunchedEffect(scrolledPastHero) { setTopBarElevated(scrolledPastHero) }
            // 首页深处按 BACK 先滚回顶部/Hero，已在顶部才透传给 TvShell 触发双击退出
            BackHandler(enabled = !overlay.isOpen && scrolledPastHero) {
                scope.launch {
                    list.animateScrollToItem(0)
                    mem.key = "home.hero"
                    if (!mem.restore("home.hero")) {
                        runCatching { rail?.requestFocus() }
                    }
                }
            }
            // Hero 为空/失败时，确保页面至少有一个元素拿到初始焦点
            val heroMissing = (hero is Block.Ok && (hero as Block.Ok).value.isEmpty()) || hero is Block.Fail
            LaunchedEffect(heroMissing, mergedResume, views, collections) {
                if (heroMissing && mem.key == null && !mem.suppressInitial) {
                    mem.restore()
                }
            }

            // 焦点卡钉在顶栏下方 42dp（行标题 29 + 间距 13）：任何片单行滚动时标题完整露出、不被顶栏遮挡
            ProvideColumnKeyline(above = TvDim.topBarH + 42.dp) {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    state = list,
                    contentPadding = PaddingValues(top = 0.dp, bottom = 64.dp),
                ) {
                    item("hero") {
                        Hero(
                            block = hero,
                            paused = overlay.isOpen,
                            onDetail = { openItem(nav, it) },
                            onMenu = menu,
                            onFocusTop = { scope.launch { list.animateScrollToItem(0) } },
                        )
                    }
                    itemRow("resume", "继续观看", mergedResume) { it ->
                        items(it, key = { i -> i.id }) { i ->
                            ItemWide(i, "home.resume.${i.id}", resumeMenu, showProgress = i.resumeSecs > 0)
                        }
                    }
                    views.valueOrNull.orEmpty().forEach { v ->
                        itemRow("view.${v.id}", v.name, latest[v.id] ?: Block.Loading, link = {
                            nav.push(TvRoute.Library(v.id, v.name))
                        }) { it ->
                            items(it, key = { i -> i.id }) { i -> ItemPoster(i, "home.v.${v.id}.${i.id}", menu) }
                        }
                    }
                    itemRow("coll", "合集", collections) { it ->
                        items(it, key = { i -> i.id }) { i -> ItemPoster(i, "home.coll.${i.id}", menu) }
                    }
                    // 插件栏目排在官方栏目**后面**(D156:新装的追加到末尾)
                    pluginSections.forEach { pluginRow(it) }
                }
            }
        }
        OverlayHost(overlay)
    }
}

/**
 * 合并「继续观看」与「接下来看」为同一行（与 PC 端保持一致）。
 * ★ 先排有进度的 Resume，再补 NextUp，并按 item.id 与 seriesId 双重去重，避免同部剧出现两张卡。
 */
private fun mergeResumeAndNextUp(resume: Block<List<Item>>, nextUp: Block<List<Item>>): Block<List<Item>> {
    if (resume is Block.Loading && nextUp is Block.Loading) return Block.Loading
    val resList = resume.valueOrNull
    val nextList = nextUp.valueOrNull
    if (resList == null && nextList == null) {
        return if (resume is Block.Fail) resume else nextUp
    }
    val seenIds = HashSet<String>()
    val seenSeries = HashSet<String>()
    val merged = ArrayList<Item>()
    resList.orEmpty().forEach { it ->
        if (it.id.isNotEmpty() && seenIds.add(it.id)) {
            it.seriesId?.takeIf { sid -> sid.isNotBlank() }?.let { seenSeries.add(it) }
            merged.add(it)
        }
    }
    nextList.orEmpty().forEach { it ->
        val sid = it.seriesId?.takeIf { s -> s.isNotBlank() }
        if (it.id.isNotEmpty() && (sid == null || sid !in seenSeries) && seenIds.add(it.id)) {
            if (sid != null) seenSeries.add(sid)
            merged.add(it)
        }
    }
    if (merged.isEmpty() && (resume is Block.Loading || nextUp is Block.Loading)) return Block.Loading
    return Block.Ok(merged)
}

/** 插件的一条首页栏目(D303)。空的 / 拿不到的**整行不画**,不在首页上留一行空标题。 */
private fun LazyListScope.pluginRow(sec: JsonObject) {
    val pid = sec.str("plugin_id") ?: return
    val sid = sec.str("id") ?: return
    val title = sec.str("title")?.takeIf { it.isNotEmpty() } ?: sid
    item("ps:$pid:$sid") {
        Column(Modifier.padding(top = TvSp.x20)) {
            Box(Modifier.padding(start = TvDim.safeH - TvSp.x8)) { RowTitle(title) }
            Spacer(Modifier.height(TvSp.x8))
            if (sec.str("kind") == "custom") PluginBlock(pid, sec.str("block")?.takeIf { it.isNotEmpty() } ?: sid)
            else PluginItems(pid, sid, sec.str("shape") ?: "portrait")
        }
    }
}

/** 插件自画的那一块。可聚焦那套控件由 `TvFrame` 整个壳统一给(`LocalPluginTv`),这里不用再套。 */
@Composable
private fun PluginBlock(pid: String, block: String) {
    Box(Modifier.padding(horizontal = TvDim.safeH)) {
        xyz.linplayer.app.ui.plugin.PluginSurface(pid, block, "block", modifier = Modifier.fillMaxWidth())
    }
}

/** 插件只给条目时,用数据源那套海报卡画 —— 主题、焦点轨道自动跟随官方行。 */
@Composable
private fun PluginItems(pid: String, sid: String, shape: String) {
    val app = LocalApp.current
    val nav = LocalNav.current
    var got by keepState<List<JsonObject>?>("tv.home.ps.$pid.$sid") { null }
    LaunchedEffect(pid, sid) {
        val fetched = runCatching { app.call("plugin.homeItems", args("plugin_id" to pid, "id" to sid)) }
            .getOrNull().arr().mapNotNull { it.obj() }
        if (fetched.isNotEmpty() || got == null) got = fetched
    }
    val list = got
    if (list == null) {
        Row(Modifier.padding(start = TvDim.safeH), horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
            repeat(5) { Skel(Modifier.size(TvDim.posterW, TvDim.posterH)) }
        }
        return
    }
    if (list.isEmpty()) return
    ProvideRowKeyline(TvDim.safeH) {
        LazyRow(
            contentPadding = PaddingValues(start = TvDim.safeH, end = TvDim.safeH, top = 10.dp, bottom = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
        ) {
            itemsIndexed(list, key = { idx, it -> "${it.str("id").orEmpty()}_$idx" }) { idx, x ->
                val itemKey = x.str("id")?.takeIf { it.isNotBlank() } ?: "idx_$idx"
                SourcePoster(x, "home.ps.$pid.$sid.$itemKey") {
                    // 条目带来源(D282),按它回到对应数据源的详情页
                    nav.push(TvRoute.SourceDetail(x.str("source") ?: "", x.str("id") ?: ""))
                }
            }
        }
    }
}

/**
 * 一行内容。**空就整段不画,连标题一起**(§6.2);失败只在这一行画 InlineError,其它行照常。
 * ★ 媒体库行的标题**可聚焦**并常驻 ›;「继续观看 / 接下来看」没有库可进,标题不可聚焦。
 */
private fun LazyListScope.itemRow(
    key: String, title: String, block: Block<List<Item>>, link: (() -> Unit)? = null,
    cards: LazyListScope.(List<Item>) -> Unit,
) {
    if (block is Block.Ok && block.value.isEmpty()) return
    if (block is Block.Fail && block.isSilent) return
    item(key) {
        Column(Modifier.padding(top = TvSp.x20)) {
            Box(Modifier.padding(start = TvDim.safeH - TvSp.x8)) {
                RowTitle(
                    title,
                    link = link != null,
                    modifier = if (link != null) Modifier.memo("home.title.$key") else Modifier,
                    onClick = { link?.invoke() },
                )
            }
            Spacer(Modifier.height(TvSp.x8))
            when (block) {
                is Block.Loading -> Row(Modifier.padding(start = TvDim.safeH), horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                    repeat(5) { Skel(Modifier.size(TvDim.wideW, TvDim.wideH)) }
                }
                is Block.Fail -> InlineError(block.message, Modifier.padding(start = TvDim.safeH))
                is Block.Ok -> ProvideRowKeyline(TvDim.safeH) {
                    LazyRow(
                        contentPadding = PaddingValues(start = TvDim.safeH, end = TvDim.safeH, top = 10.dp, bottom = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
                    ) { cards(block.value) }
                }
            }
        }
    }
}

@Composable
private fun Hero(
    block: Block<List<Item>>,
    paused: Boolean = false,
    onDetail: (Item) -> Unit,
    onMenu: (Item) -> Unit,
    onFocusTop: () -> Unit,
) {
    when (block) {
        is Block.Loading -> Box(
            Modifier.fillMaxWidth().height(TvDim.heroStageH).padding(top = TvDim.topBarH + TvSp.x12),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(TvSp.x16),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Skel(Modifier.size(160.dp, 138.dp), TvR.lg, TvC.surface1.copy(alpha = 0.6f))
                    Skel(Modifier.size(352.dp, 198.dp), TvR.lg, TvC.surface1)
                    Skel(Modifier.size(160.dp, 138.dp), TvR.lg, TvC.surface1.copy(alpha = 0.6f))
                }
                Spacer(Modifier.height(TvSp.x16))
                Skel(Modifier.width(200.dp).height(20.dp), TvR.sm)
                Spacer(Modifier.height(TvSp.x8))
                Skel(Modifier.width(140.dp).height(12.dp), TvR.sm)
            }
        }
        // Hero 拿不到:全出血暗底 + InlineError,下面的行照常(§7.2)
        is Block.Fail -> if (!block.isSilent) Box(
            Modifier.fillMaxWidth().height(TvDim.topBarH + 100.dp).background(TvC.bg)
                .padding(start = TvDim.safeH, end = TvDim.safeH, top = TvDim.topBarH + TvSp.x16),
        ) { InlineError(block.message, Modifier.align(Alignment.CenterStart)) }
        else Spacer(Modifier.height(TvDim.topBarH))
        is Block.Ok -> if (block.value.isNotEmpty()) {
            Hero3DStage(block.value, paused = paused, onDetail = onDetail, onMenu = onMenu, onFocusTop = onFocusTop)
        } else {
            Spacer(Modifier.height(TvDim.topBarH))
        }
    }
}

