package xyz.linplayer.app.tv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.tv.kit.PanelGroup
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.ProvideColumnKeyline
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.map

private const val VIEW_LOCAL_ALL = "localmedia:all"
private const val VIEW_LOCAL_MOVIES = "localmedia:movies"
private const val VIEW_LOCAL_TV = "localmedia:tv"
private const val VIEW_LOCAL_UNMATCHED = "localmedia:unmatched"

internal data class PosterScanState(
    val state: String = "idle",
    val phase: String = "idle",
    val scannedFiles: Long = 0,
    val matched: Long = 0,
    val unmatched: Long = 0,
    val totalDiscovered: Long = 0,
    val currentName: String = "",
    val error: String = "",
    val offlineRoots: List<String> = emptyList(),
) {
    val isScanning: Boolean get() = state == "scanning"
    val isOffline: Boolean
        get() = offlineRoots.isNotEmpty() ||
            (state == "error" && (error.contains("离线") || error.contains("不可访问") || error.contains("拔出")))
}

private fun parsePosterScan(o: JsonObject?): PosterScanState {
    if (o == null) return PosterScanState()
    return PosterScanState(
        state = o.str("state") ?: "idle",
        phase = o.str("phase") ?: "idle",
        scannedFiles = o.long("scanned_files") ?: 0L,
        matched = o.long("matched") ?: 0L,
        unmatched = o.long("unmatched") ?: 0L,
        totalDiscovered = o.long("total_discovered") ?: 0L,
        currentName = o.str("current_name") ?: "",
        error = o.str("error") ?: "",
        offlineRoots = o.strList("offline_roots"),
    )
}

internal data class HeroDetailCache(
    val overview: String = "",
    val tagline: String = "",
    val backdropUrl: String? = null,
    val runtimeSecs: Double = 0.0,
    val genres: List<String> = emptyList(),
    val rating: Double? = null,
    val year: Long? = null,
)

/**
 * 本地 / 网盘专属大屏影院级海报墙（完全独立，不复用 Emby TV 主页或媒体库页）。
 *
 * - 顶部 ~42% 视口为全幅暗色渐变 Backdrop Hero，随遥控器焦点在下方海报卡片间移动平滑切换；
 * - 精简操作栏（D-Pad 上键可达）：源名称徽章、海报墙/文件夹切换、立即扫描/停止、刮削目录、未识别纠偏、实时进度胶囊；
 * - 多行横向海报泳道（继续观看 / 最近入库 / 电影 / 剧集 / 未识别），2:3 圆角卡片带 1.06x 焦点放大、描边、评分与年份徽章；
 * - 未选目录或空库时居中展示影院级空状态引导，默认聚焦「选择刮削目录」。
 */
@Composable
fun LocalPosterWallTv(scrape: TvSourceScrapeState) {
    val app = LocalApp.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val overlay = rememberOverlay()
    val setTopBarElevated = LocalSetTopBarElevated.current
    val refreshScrape = LocalRefreshSourceScrape.current
    val mem = LocalFocusMemory.current
    val rail = LocalRailFocus.current

    var viewMode by remember(scrape.serverId, scrape.defaultView) {
        mutableStateOf(if (scrape.defaultView == "folder") "folder" else "library")
    }
    var dataReload by remember(scrape.serverId) { mutableIntStateOf(0) }
    var scanStatus by remember(scrape.serverId) { mutableStateOf(PosterScanState()) }
    var unmatchedTotal by remember(scrape.serverId) { mutableStateOf(0L) }
    var rootsPickerOpen by remember(scrape.serverId) { mutableStateOf(false) }
    var rematchTarget by remember(scrape.serverId) { mutableStateOf<Item?>(null) }

    val ck = "tv.localwall.${scrape.serverId}"
    var resume by keepState<Block<List<Item>>>("$ck.resume") { Block.Loading }
    var latestAll by keepState<Block<List<Item>>>("$ck.latest") { Block.Loading }
    var movies by keepState<Block<List<Item>>>("$ck.movies") { Block.Loading }
    var series by keepState<Block<List<Item>>>("$ck.series") { Block.Loading }
    var unmatched by keepState<Block<List<Item>>>("$ck.unmatched") { Block.Loading }

    var focusedItem by remember(scrape.serverId) { mutableStateOf<Item?>(null) }
    val heroDetails = remember(scrape.serverId) { mutableStateMapOf<String, HeroDetailCache>() }

    fun <T> keep(old: Block<T>, new: Block<T>): Block<T> = if (new is Block.Fail && old is Block.Ok) old else new

    suspend fun loadUnmatchedTotal() {
        val r = runCatching {
            app.call("localmedia.unmatched", args("server_id" to scrape.serverId, "start" to 0, "limit" to 1))
        }.getOrNull().obj()
        unmatchedTotal = r.long("total") ?: 0L
    }

    // 监听实时流式刮削进度（收到 index_updated=true 时节流 1.5s 自动刷新海报行）
    LaunchedEffect(scrape.serverId) {
        launch {
            val st = runCatching {
                app.call("localmedia.scanStatus", args("server_id" to scrape.serverId))
            }.getOrNull().obj()
            scanStatus = parsePosterScan(st)
        }
        launch { loadUnmatchedTotal() }
        var lastLiveRefreshMs = 0L
        app.core.events.collect { ev ->
            if (ev.name != "localmedia.scanProgress" && ev.name != "localmedia.scanFinished") return@collect
            val o = ev.data.obj() ?: return@collect
            val sid = o.str("server_id")
            if (!sid.isNullOrBlank() && sid != scrape.serverId) return@collect
            scanStatus = parsePosterScan(o)
            if (ev.name == "localmedia.scanProgress" && o.bool("index_updated")) {
                val now = System.currentTimeMillis()
                if (now - lastLiveRefreshMs >= 1500L) {
                    lastLiveRefreshMs = now
                    dataReload++
                }
            }
            if (ev.name == "localmedia.scanFinished") {
                launch { loadUnmatchedTotal() }
                dataReload++
            }
        }
    }

    // 并发加载全部海报泳道
    LaunchedEffect(scrape.serverId, dataReload) {
        launch {
            resume = keep(resume, app.block("emby.listResume", args("limit" to 20)).map { Item.list(it) })
        }
        launch {
            latestAll = keep(
                latestAll,
                app.block("emby.listLatest", args("parent_id" to VIEW_LOCAL_ALL, "limit" to 24)).map { Item.list(it) },
            )
        }
        launch {
            movies = keep(
                movies,
                app.block("emby.listLatest", args("parent_id" to VIEW_LOCAL_MOVIES, "limit" to 30)).map { Item.list(it) },
            )
        }
        launch {
            series = keep(
                series,
                app.block("emby.listLatest", args("parent_id" to VIEW_LOCAL_TV, "limit" to 30)).map { Item.list(it) },
            )
        }
        launch {
            unmatched = keep(
                unmatched,
                app.block("emby.listLatest", args("parent_id" to VIEW_LOCAL_UNMATCHED, "limit" to 30)).map { Item.list(it) },
            )
        }
    }

    val heroItem = focusedItem
        ?: latestAll.valueOrNull?.firstOrNull()
        ?: movies.valueOrNull?.firstOrNull()
        ?: series.valueOrNull?.firstOrNull()
        ?: resume.valueOrNull?.firstOrNull()
        ?: unmatched.valueOrNull?.firstOrNull()

    // 焦点在海报卡片间移动时，防抖懒加载该影视的完整简介与背景图
    LaunchedEffect(heroItem?.id) {
        val item = heroItem ?: return@LaunchedEffect
        if (heroDetails.containsKey(item.id)) return@LaunchedEffect
        delay(160)
        val detail = runCatching {
            app.call("emby.itemDetail", args("item_id" to item.id))
        }.getOrNull().obj() ?: return@LaunchedEffect
        heroDetails[item.id] = HeroDetailCache(
            overview = detail.str("overview")?.trim().orEmpty(),
            tagline = detail.str("tagline")?.trim().orEmpty(),
            backdropUrl = detail.str("backdrop_url")?.takeIf { it.isNotBlank() },
            runtimeSecs = detail.dbl("runtime_secs") ?: item.runtimeSecs,
            genres = detail.strList("genres").ifEmpty { item.genres },
            rating = detail.dbl("rating")?.takeIf { it > 0 } ?: item.rating,
            year = detail.long("year") ?: item.year,
        )
    }

    fun toggleViewMode(nextMode: String) {
        if (viewMode == nextMode) return
        viewMode = nextMode
        scope.launch {
            runCatching {
                app.call(
                    "localmedia.setSourceConfig",
                    args(
                        "server_id" to scrape.serverId,
                        "enabled" to true,
                        "default_view" to nextMode,
                    ),
                )
            }.onSuccess {
                refreshScrape()
            }.onFailure { app.report(it) }
        }
    }

    fun triggerScan() {
        scope.launch {
            if (!scrape.enabled) {
                runCatching {
                    app.call(
                        "localmedia.setSourceConfig",
                        args("server_id" to scrape.serverId, "enabled" to true, "default_view" to viewMode),
                    )
                }
                refreshScrape()
            }
            runCatching { app.call("localmedia.scan", args("server_id" to scrape.serverId)) }
                .onSuccess { res ->
                    val started = res.obj().bool("started")
                    app.toast(if (started) "已开始扫描媒体库" else "当前正在扫描中", ToastKind.Info)
                }
                .onFailure { app.report(it) }
        }
    }

    fun cancelScan() {
        scope.launch {
            runCatching { app.call("localmedia.cancelScan", args("server_id" to scrape.serverId)) }
                .onSuccess { app.toast("已停止扫描", ToastKind.Info) }
                .onFailure { app.report(it) }
        }
    }

    fun openPosterItem(item: Item, isUnmatchedLane: Boolean = false) {
        when {
            isUnmatchedLane -> rematchTarget = item
            item.isEpisode -> nav.push(TvRoute.Player(item.id, cardTitleOf(item)))
            else -> nav.push(TvRoute.LocalPosterDetail(item.id, item.type.ifBlank { "Movie" }))
        }
    }

    fun openPosterMenu(item: Item, isUnmatchedLane: Boolean = false) {
        overlay.open {
            TvSidePanel(cardTitleOf(item), onClose = { overlay.close() }) {
                if (!isUnmatchedLane) {
                    PanelItem("查看详情", focused = true, onClick = {
                        overlay.close()
                        nav.push(TvRoute.LocalPosterDetail(item.id, item.type.ifBlank { "Movie" }))
                    })
                }
                if (item.type == "Movie" || item.isEpisode || isUnmatchedLane) {
                    PanelItem(
                        if (item.resumeSecs > 0) "继续播放" else "立即播放",
                        focused = isUnmatchedLane,
                        onClick = {
                            overlay.close()
                            nav.push(TvRoute.Player(item.id, cardTitleOf(item)))
                        },
                    )
                }
                PanelItem("重新匹配元数据", onClick = {
                    overlay.close()
                    rematchTarget = item
                })
                if (!isUnmatchedLane) {
                    PanelGroup("标记")
                    PanelItem(if (item.played) "标记为未看" else "标记为已看", onClick = {
                        scope.launch {
                            runCatching {
                                app.call("emby.setPlayed", args("item_id" to item.id, "played" to !item.played))
                            }.onSuccess {
                                overlay.close()
                                dataReload++
                                app.toast(if (item.played) "已标记未看" else "已标记已看", ToastKind.Ok)
                            }.onFailure { app.report(it) }
                        }
                    })
                }
            }
        }
    }

    val allLoaded = listOf(resume, latestAll, movies, series, unmatched).none { it is Block.Loading }
    val allEmpty = allLoaded &&
        resume.valueOrNull.isNullOrEmpty() &&
        latestAll.valueOrNull.isNullOrEmpty() &&
        movies.valueOrNull.isNullOrEmpty() &&
        series.valueOrNull.isNullOrEmpty() &&
        unmatched.valueOrNull.isNullOrEmpty()

    Box(Modifier.fillMaxSize().background(TvC.bg)) {
        if (viewMode == "folder") {
            LaunchedEffect(Unit) { setTopBarElevated(true) }
            LocalPosterFolderView(
                scrape = scrape,
                scanStatus = scanStatus,
                unmatchedTotal = unmatchedTotal,
                overlay = overlay,
                onSwitchToPoster = { toggleViewMode("library") },
                onScan = { triggerScan() },
                onCancelScan = { cancelScan() },
                onOpenRootsPicker = { rootsPickerOpen = true },
                onOpenUnmatched = { nav.push(TvRoute.Unmatched(scrape.serverId)) },
                onOpenSpacePicker = {
                    overlay.open {
                        CloudSpacePickerPanel(
                            serverId = scrape.serverId,
                            onClose = { overlay.close() },
                            onSwitched = {
                                refreshScrape()
                                dataReload++
                            },
                        )
                    }
                },
            )
        } else {
            val listState = rememberLazyListState()
            val scrolled by remember {
                derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 24 }
            }
            LaunchedEffect(scrolled) { setTopBarElevated(scrolled) }

            BackHandler(enabled = !overlay.isOpen && !rootsPickerOpen && rematchTarget == null && scrolled) {
                scope.launch {
                    listState.animateScrollToItem(0)
                    if (!mem.restore()) runCatching { rail?.requestFocus() }
                }
            }

            // 顶部 ~42% 动态全幅 Backdrop（随下方聚焦海报平滑切换）
            val detailMeta = heroItem?.let { heroDetails[it.id] }
            val backdropUrl = heroItem?.let { item ->
                val raw = detailMeta?.backdropUrl ?: item.backdropUrl ?: item.posterUrl
                raw?.let { app.proxiedImage(it, 1080) }
                    ?: app.itemImageUrl(item, "Backdrop", 1080)
                    ?: app.itemImageUrl(item, "Primary", 1080)
            }

            Box(Modifier.fillMaxWidth().height(320.dp)) {
                Crossfade(
                    targetState = backdropUrl,
                    animationSpec = tween(360),
                    label = "posterWallBackdrop",
                ) { url ->
                    if (!url.isNullOrBlank()) {
                        TvImage(url, Modifier.fillMaxSize())
                    } else {
                        Box(
                            Modifier.fillMaxSize().background(
                                Brush.radialGradient(
                                    colors = listOf(Color(0xFF1A1822), TvC.bg),
                                )
                            )
                        )
                    }
                }
                // 左暗右透渐变，保证标题与简介超高对比度
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.horizontalGradient(
                            0f to TvC.bg.copy(alpha = 0.96f),
                            0.38f to TvC.bg.copy(alpha = 0.80f),
                            0.65f to TvC.bg.copy(alpha = 0.34f),
                            1f to TvC.bg.copy(alpha = 0.12f),
                        )
                    )
                )
                // 上下渐变，顶部托住导航栏、底部无缝融入纯黑背景
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(
                            0f to TvC.bg.copy(alpha = 0.55f),
                            0.28f to TvC.bg.copy(alpha = 0.16f),
                            0.72f to TvC.bg.copy(alpha = 0.84f),
                            1f to TvC.bg,
                        )
                    )
                )
            }

            if (allEmpty) {
                // 空状态：保留顶部操作栏 + 居中影院引导卡片（默认聚焦「选择刮削目录」）
                Column(Modifier.fillMaxSize().padding(top = TvDim.topBarH + TvSp.x8)) {
                    PosterWallActionBar(
                        scrape = scrape,
                        inFolderView = false,
                        scanStatus = scanStatus,
                        unmatchedTotal = unmatchedTotal,
                        onToggleView = { toggleViewMode("folder") },
                        onScan = { triggerScan() },
                        onCancelScan = { cancelScan() },
                        onOpenRoots = { rootsPickerOpen = true },
                        onOpenUnmatched = { nav.push(TvRoute.Unmatched(scrape.serverId)) },
                        onOpenSpace = {
                            overlay.open {
                                CloudSpacePickerPanel(
                                    serverId = scrape.serverId,
                                    onClose = { overlay.close() },
                                    onSwitched = {
                                        refreshScrape()
                                        dataReload++
                                    },
                                )
                            }
                        },
                    )
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        PosterWallEmptyCard(
                            scrape = scrape,
                            isScanning = scanStatus.isScanning,
                            onPickRoots = { rootsPickerOpen = true },
                            onScanNow = { triggerScan() },
                            onSwitchFolder = { toggleViewMode("folder") },
                        )
                    }
                }
            } else {
                val firstLaneKey = when {
                    !resume.valueOrNull.isNullOrEmpty() -> "resume"
                    !latestAll.valueOrNull.isNullOrEmpty() -> "latest"
                    !movies.valueOrNull.isNullOrEmpty() -> "movies"
                    !series.valueOrNull.isNullOrEmpty() -> "series"
                    else -> "unmatched"
                }
                ProvideColumnKeyline(above = TvDim.topBarH + 54.dp) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        state = listState,
                        contentPadding = PaddingValues(top = TvDim.topBarH + TvSp.x6, bottom = 64.dp),
                    ) {
                        // 顶部精简操作栏（D-Pad 上键可达）
                        item("actionbar") {
                            PosterWallActionBar(
                                scrape = scrape,
                                inFolderView = false,
                                scanStatus = scanStatus,
                                unmatchedTotal = unmatchedTotal,
                                onToggleView = { toggleViewMode("folder") },
                                onScan = { triggerScan() },
                                onCancelScan = { cancelScan() },
                                onOpenRoots = { rootsPickerOpen = true },
                                onOpenUnmatched = { nav.push(TvRoute.Unmatched(scrape.serverId)) },
                                onOpenSpace = {
                                    overlay.open {
                                        CloudSpacePickerPanel(
                                            serverId = scrape.serverId,
                                            onClose = { overlay.close() },
                                            onSwitched = {
                                                refreshScrape()
                                                dataReload++
                                            },
                                        )
                                    }
                                },
                            )
                        }

                        // 动态 Hero 影视信息舞台（~42% 视口高度内的文字展示区）
                        item("hero_info") {
                            PosterWallHeroInfo(
                                item = heroItem,
                                meta = detailMeta,
                                sourceName = scrape.sourceName,
                            )
                        }

                        // 泳道 1：继续观看
                        posterLane(
                            key = "resume",
                            title = "继续观看",
                            block = resume,
                            focusFirst = firstLaneKey == "resume",
                            onFocus = { focusedItem = it },
                            onOpen = { openPosterItem(it) },
                            onMenu = { openPosterMenu(it) },
                        )

                        // 泳道 2：最近入库
                        posterLane(
                            key = "latest",
                            title = "最近入库",
                            block = latestAll,
                            focusFirst = firstLaneKey == "latest",
                            onFocus = { focusedItem = it },
                            onOpen = { openPosterItem(it) },
                            onMenu = { openPosterMenu(it) },
                        )

                        // 泳道 3：电影
                        posterLane(
                            key = "movies",
                            title = "电影",
                            block = movies,
                            focusFirst = firstLaneKey == "movies",
                            onFocus = { focusedItem = it },
                            onOpen = { openPosterItem(it) },
                            onMenu = { openPosterMenu(it) },
                        )

                        // 泳道 4：剧集
                        posterLane(
                            key = "series",
                            title = "剧集",
                            block = series,
                            focusFirst = firstLaneKey == "series",
                            onFocus = { focusedItem = it },
                            onOpen = { openPosterItem(it) },
                            onMenu = { openPosterMenu(it) },
                        )

                        // 泳道 5：未识别
                        posterLane(
                            key = "unmatched",
                            title = "未识别",
                            block = unmatched,
                            focusFirst = firstLaneKey == "unmatched",
                            isUnmatched = true,
                            onFocus = { focusedItem = it },
                            onOpen = { openPosterItem(it, isUnmatchedLane = true) },
                            onMenu = { openPosterMenu(it, isUnmatchedLane = true) },
                        )
                    }
                }
            }
        }

        OverlayHost(overlay)

        if (rootsPickerOpen) {
            ScanRootsPickerOverlay(
                scrape = scrape,
                onDismiss = { rootsPickerOpen = false },
                onSaved = { triggerAfter ->
                    rootsPickerOpen = false
                    refreshScrape()
                    if (triggerAfter) triggerScan() else dataReload++
                },
            )
        }

        rematchTarget?.let { item ->
            TvRematchDialog(
                serverId = scrape.serverId,
                targetId = item.id,
                initialTitle = item.name,
                initialMediaType = if (item.isSeries) "tv" else "all",
                onDismiss = { rematchTarget = null },
                onMatched = {
                    rematchTarget = null
                    dataReload++
                },
            )
        }
    }
}
