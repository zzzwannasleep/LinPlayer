package xyz.linplayer.app.ui.pages

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.Account
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.View
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.CardAction
import xyz.linplayer.app.ui.components.EmptyState
import xyz.linplayer.app.ui.components.ErrorState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LocalChromeVisible
import xyz.linplayer.app.ui.components.LocalLpHazeState
import xyz.linplayer.app.ui.components.LocalTabClearance
import xyz.linplayer.app.ui.components.LocalTabReselect
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpRow
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpRowSkeleton
import xyz.linplayer.app.ui.components.SectionTitle
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.UhdBrandIcon
import xyz.linplayer.app.ui.components.lpClearGlass
import xyz.linplayer.app.ui.components.lpHazeSource
import xyz.linplayer.app.ui.components.lpMediaGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.components.rememberLpHazeState
import xyz.linplayer.app.ui.components.uhdMarqueeBorder
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.heroHeight
import xyz.linplayer.app.ui.theme.lpPressScale
import xyz.linplayer.app.ui.theme.lpTween

/**
 * 首页(U1.3)。Monochrome Gallery 极简画廊 + 3D 弧形货架 Hero 舞台。
 *
 * ☠ **各块并发拉取、各自渲染,不设屏障**(SPEC §8.0 第 6 步)——
 * 这是**契约不是优化**。
 * ☠ 媒体库最新轨**并发不串行**:八个库串行 = 八次往返。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomePage(nav: NavController) {
    val app = LocalApp.current
    val c = Lp.colors
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()

    // 再次点击底部「首页」Tab 时平滑回顶
    val tabReselect = LocalTabReselect.current
    LaunchedEffect(tabReselect) {
        tabReselect?.collect { idx ->
            if (idx == 0) list.animateScrollToItem(0)
        }
    }

    var hero by keepState<Block<List<Item>>>("home.hero") { Block.Loading }
    var resume by keepState<Block<List<Item>>>("home.resume") { Block.Loading }
    var nextUp by keepState<Block<List<Item>>>("home.nextUp") { Block.Loading }
    var views by keepState<Block<List<View>>>("home.views") { Block.Loading }
    var latest by keepState<Map<String, List<Item>>>("home.latest") { emptyMap() }
    var collections by keepState<Block<List<Item>>>("home.collections") { Block.Loading }
    var accounts by keepState<List<Account>>("home.accounts") { emptyList() }
    var reload by remember { mutableStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }

    var pluginSections by keepState<List<JsonObject>>("home.pluginSections") { emptyList() }
    LaunchedEffect(reload) {
        pluginSections = runCatching { app.call("plugin.homeSections") }.getOrNull()
            .arr().mapNotNull { it.obj() }
            .filter { !it.str("id").isNullOrEmpty() && !it.str("plugin_id").isNullOrEmpty() }
    }

    var pickServer by remember { mutableStateOf(false) }
    val wp by app.watchParty.collectAsStateWithLifecycle()
    val activeAccount = accounts.firstOrNull { it.isActive }
    val isLocalOrCloud = isLocalOrCloudKind(activeAccount?.kind)
    val activeServerId = activeAccount?.id.orEmpty()
    var unmatchedCount by remember(activeServerId) { mutableStateOf(0) }
    var showUnmatched by remember { mutableStateOf(false) }
    var rematchEntry by remember { mutableStateOf<UnmatchedEntry?>(null) }
    var showScrapeConfig by remember { mutableStateOf(false) }

    LaunchedEffect(activeServerId, isLocalOrCloud, reload) {
        if (!isLocalOrCloud || activeServerId.isBlank()) {
            unmatchedCount = 0
            return@LaunchedEffect
        }
        val res = runCatching {
            app.call("localmedia.unmatched", args("server_id" to activeServerId, "start" to 0, "limit" to 1)).obj()
        }.getOrNull()
        unmatchedCount = (res.long("total") ?: 0L).toInt()
    }

    // 每一块自己一个 launch:一块回来就画一块,谁也不等谁。
    LaunchedEffect(reload) {
        if (reload == 0 && views is Block.Ok) {
            refreshing = false
            return@LaunchedEffect
        }
        launch {
            hero = app.block("emby.listRandom", args("limit" to 5)).map {
                Item.list(it).sortedByDescending { item -> !item.backdropUrl.isNullOrBlank() }
            }
        }
        launch { resume = app.block("emby.listResume", args("limit" to 12)).map { Item.list(it) } }
        launch { nextUp = app.block("emby.listNextUp", args("limit" to 20)).map { Item.list(it) } }
        launch { collections = app.block("emby.listCollections").map { Item.list(it) } }
        launch { accounts = Account.list(app.block("account.listAccounts").valueOrNull) }
        launch {
            val v = app.block("emby.views").map { View.list(it) }
            views = v
            refreshing = false
            v.valueOrNull?.forEach { view ->
                launch {
                    val r = app.block("emby.listLatest", args("parent_id" to view.id, "limit" to 16))
                    r.valueOrNull?.let { latest = latest + (view.id to Item.list(it)) }
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        app.invalidate.collect { if (it == "library" || it == "accounts" || it == "all") reload++ }
    }

    val open: (Item) -> Unit = { nav.navigate(Route.Detail(it.id, it.type)) }
    val menu: (Item) -> List<CardAction> = { cardActions(app, scope, it) }
    val resumeMenu: (Item) -> List<CardAction> = { item ->
        cardActions(app, scope, item) + CardAction("取消观看记录") {
            scope.launch {
                runCatching { app.call("emby.hideResume", args("item_id" to item.id, "hide" to true)) }
                    .onSuccess {
                        resume = resume.map { l -> l.filter { it.id != item.id } }
                        nextUp = nextUp.map { l -> l.filter { it.id != item.id } }
                        app.toast("已从继续观看中移除", ToastKind.Ok)
                    }
                    .onFailure { app.report(it) }
            }
        }
    }

    // 合并「继续观看」与「接下来看」：在播记录 resume 在前，待播 nextUp 去重后接在后面
    val continueWatching: Block<List<Item>> = remember(resume, nextUp) {
        when (val r = resume) {
            is Block.Loading -> Block.Loading
            is Block.Fail -> when (val n = nextUp) {
                is Block.Ok -> Block.Ok(n.value)
                is Block.Fail -> r
                is Block.Loading -> Block.Loading
            }
            is Block.Ok -> {
                val nxt = nextUp.valueOrNull.orEmpty()
                val seen = r.value.mapTo(HashSet(r.value.size)) { it.id }
                Block.Ok(r.value + nxt.filter { seen.add(it.id) })
            }
        }
    }

    val switchServer: (Account) -> Unit = { a ->
        if (!a.isActive) scope.launch {
            runCatching { app.call("account.setActiveServer", args("server_id" to a.id)) }
                .onSuccess {
                    hero = Block.Loading; resume = Block.Loading
                    nextUp = Block.Loading; collections = Block.Loading
                    views = Block.Loading; latest = emptyMap()
                    app.refreshSession()
                    reload++
                    app.toast("已切到「${a.name}」", ToastKind.Ok)
                }
                .onFailure { app.report(it) }
        }
    }

    // 滚动越过 Hero 区域后，下滑渐隐顶底栏，上滑/回顶渐显（悬浮按钮始终保持独立玻璃胶囊，无全宽背景遮罩）
    val heroThresholdPx = with(LocalDensity.current) { (heroHeight() * 0.68f).toPx() }
    val pastHero by remember(list, heroThresholdPx) {
        derivedStateOf {
            list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > heroThresholdPx
        }
    }
    val localChrome = LocalChromeVisible.current
    var chromeVisible by remember { mutableStateOf(true) }
    LaunchedEffect(pastHero, pickServer) {
        if (!pastHero || pickServer) chromeVisible = true
    }
    LaunchedEffect(chromeVisible, localChrome) {
        localChrome?.value = chromeVisible
    }
    DisposableEffect(localChrome) {
        onDispose { localChrome?.value = true }
    }
    val chromeNestedScroll = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val dy = available.y
                if (!pastHero || pickServer) {
                    if (!chromeVisible) chromeVisible = true
                } else if (dy < -10f) {
                    if (chromeVisible) chromeVisible = false
                } else if (dy > 8f) {
                    if (!chromeVisible) chromeVisible = true
                }
                return Offset.Zero
            }
        }
    }

    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
        LocalTabClearance.current + Sp.x12
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val pullState = rememberPullToRefreshState()
    val haze = rememberLpHazeState()

    CompositionLocalProvider(LocalLpHazeState provides haze) {
        Box(Modifier.fillMaxSize().background(xyz.linplayer.app.ui.plugin.pageBg(c.bg)).nestedScroll(chromeNestedScroll)) {
            val v = views
            if (v is Block.Fail && !v.isSilent) {
                ErrorState(
                    v.message,
                    { reload++ },
                    Modifier.fillMaxSize().lpHazeSource(haze).padding(top = statusTop + Dim.topBar + Sp.x34),
                )
            } else {
                PullToRefreshBox(
                    isRefreshing = refreshing,
                    onRefresh = {
                        refreshing = true
                        reload++
                    },
                    state = pullState,
                    modifier = Modifier.fillMaxSize().lpHazeSource(haze),
                    indicator = {
                        PullToRefreshDefaults.Indicator(
                            state = pullState,
                            isRefreshing = refreshing,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = statusTop + Dim.topBar + Sp.x8),
                            containerColor = c.s2,
                            color = c.fg,
                        )
                    },
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        state = list,
                        contentPadding = PaddingValues(bottom = bottomInset),
                    ) {
                        item("hero") {
                            when (val h = hero) {
                                is Block.Loading -> Skeleton(Modifier.fillMaxWidth().height(heroHeight()), LpRadius.none)
                                is Block.Fail -> Spacer(Modifier.height(statusTop + Dim.topBar + Sp.x8))
                                is Block.Ok -> if (h.value.isNotEmpty()) {
                                    Hero3DShelfMobile(h.value, list, open)
                                } else {
                                    Spacer(Modifier.height(statusTop + Dim.topBar + Sp.x8))
                                }
                            }
                        }

                        if (isLocalOrCloud && activeServerId.isNotBlank()) {
                            item("scraper-banner") {
                                ScanProgressBanner(
                                    serverId = activeServerId,
                                    onFinished = { reload++ },
                                )
                            }
                            item("scraper-actions") {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = Sp.x16, vertical = Sp.x8),
                                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    LpPill(
                                        text = "扫描刷新",
                                        selected = false,
                                        icon = LpIcons.refresh,
                                        onClick = {
                                            scope.launch {
                                                runCatching {
                                                    app.call("localmedia.scan", args("server_id" to activeServerId))
                                                }.onSuccess {
                                                    app.toast("已开始后台扫描", ToastKind.Info)
                                                }.onFailure { app.report(it) }
                                            }
                                        },
                                    )
                                    LpPill(
                                        text = "文件夹视图",
                                        selected = false,
                                        icon = LpIcons.folder,
                                        onClick = { nav.navigate(Route.Browse) },
                                    )
                                    LpPill(
                                        text = if (unmatchedCount > 0) "未识别 ($unmatchedCount)" else "未识别",
                                        selected = unmatchedCount > 0,
                                        icon = LpIcons.info,
                                        onClick = { showUnmatched = true },
                                    )
                                    LpPill(
                                        text = "刮削配置",
                                        selected = false,
                                        icon = LpIcons.sparkle,
                                        onClick = { showScrapeConfig = true },
                                    )
                                }
                            }
                        }

                        // 继续观看（已合并接下来看，16:9 横版卡 + 进度条）
                        item("resume") {
                            RowBlock("继续观看", continueWatching, thumb = true, app = app, open = open, menu = resumeMenu)
                        }

                        // 媒体库（16:9 横向封面卡 + 下方名称）
                        item("views") {
                            when (v) {
                                is Block.Loading -> ViewsCoverSkeleton()
                                is Block.Ok -> if (v.value.isEmpty()) EmptyState(
                                    "这个账号下没有媒体库", "在服务器上建一个库,或者换一台服务器试试。",
                                ) else ViewsCoverRow(v.value, app, nav)
                                is Block.Fail -> Unit
                            }
                        }

                        // 合集
                        item("collections") {
                            RowBlock("合集", collections, thumb = false, app = app, open = open, menu = menu)
                        }

                        // 每个媒体库一条「最新」2:3 竖版海报轨
                        v.valueOrNull.orEmpty().forEach { view ->
                            item("latest-${view.id}") {
                                val items = latest[view.id]
                                if (items == null) LpRowSkeleton(view.name, thumb = false)
                                else if (items.isNotEmpty()) LpRow(
                                    view.name, items,
                                    { app.itemImageUrl(it, "Primary", 330) }, open, thumb = false, menu = menu,
                                    onMore = { nav.navigate(Route.Library(view.id, view.name)) },
                                )
                            }
                        }

                        // 插件栏目排在官方栏目后面（D156）
                        items(pluginSections, key = { "ps:" + it.str("plugin_id") + ":" + it.str("id") }) { sec ->
                            PluginHomeSection(sec, nav)
                        }
                        item("tail") { Spacer(Modifier.height(Sp.x26)) }
                    }
                }
            }

            // 悬浮顶栏：仅浮动按钮（无全宽遮罩/底线）；下滑渐隐、上滑渐显
            HomeFloatingTopBar(
                visible = chromeVisible || pickServer,
                activeAccount = activeAccount,
                watchParty = wp,
                onToggleServer = { pickServer = !pickServer },
                onSearch = { nav.navigate(Route.Search()) },
                onSettings = { nav.navigate(Route.Settings) },
            )

            // 窗口内服务器切换浮层（位于 LocalLpHazeState 作用域内，可实时模糊背后内容）
            ServerMenu(
                open = pickServer,
                statusTop = statusTop,
                accounts = accounts,
                activeAccount = activeAccount,
                watchParty = wp,
                onClose = { pickServer = false },
                onOpenUhd = { pickServer = false; nav.navigate(Route.Uhd) },
                onPick = { a -> pickServer = false; switchServer(a) },
                onManage = { pickServer = false; nav.navigate(Route.Servers) },
            )

            if (showUnmatched && activeServerId.isNotBlank()) {
                UnmatchedSheet(
                    serverId = activeServerId,
                    onDismiss = { showUnmatched = false },
                    onPickForRematch = { entry ->
                        showUnmatched = false
                        rematchEntry = entry
                    },
                )
            }
            rematchEntry?.let { entry ->
                RematchSheet(
                    serverId = activeServerId,
                    fileIds = listOf(entry.fileId),
                    initialQuery = entry.fileName,
                    onDismiss = { rematchEntry = null },
                    onApplied = { reload++ },
                )
            }
            if (showScrapeConfig && activeServerId.isNotBlank()) {
                SourceScrapeConfigSheet(
                    serverId = activeServerId,
                    serverName = activeAccount?.name ?: "媒体源",
                    onDismiss = { showScrapeConfig = false },
                    onSaved = { reload++ },
                )
            }
        }
    }
}

@Composable
private fun HomeFloatingTopBar(
    visible: Boolean,
    activeAccount: Account?,
    watchParty: JsonObject?,
    onToggleServer: () -> Unit,
    onSearch: () -> Unit,
    onSettings: () -> Unit,
) {
    val barAlpha by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = lpTween(LpDuration.med, LpEasing.standard),
        label = "homeBarVis",
    )

    val slideShiftPx = with(LocalDensity.current) { 18.dp.toPx() }
    Column(
        Modifier
            .fillMaxWidth()
            .graphicsLayer {
                alpha = barAlpha
                translationY = -slideShiftPx * (1f - barAlpha)
            },
    ) {
        Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
        Row(
            Modifier
                .fillMaxWidth()
                .height(Dim.topBar)
                .padding(horizontal = Sp.x12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            Box(Modifier.weight(1f)) {
                ServerChip(
                    account = activeAccount,
                    watchParty = watchParty,
                    onClick = onToggleServer,
                )
            }
            TopBarCapsuleIcon(
                icon = LpIcons.search,
                desc = "搜索",
                onClick = onSearch,
            )
            TopBarCapsuleIcon(
                icon = LpIcons.settings,
                desc = "设置",
                onClick = onSettings,
            )
        }
    }
}

@Composable
private fun TopBarCapsuleIcon(
    icon: ImageVector,
    desc: String,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val shape = RoundedCornerShape(LpRadius.pill)
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(42.dp)
            .lpPressScale(src)
            .lpMediaGlass(shape = shape, border = true, blurRadius = 18.dp)
            .clickable(interactionSource = src, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(20.dp), tint = c.fg)
    }
}

/**
 * 顶栏服务器胶囊。名字那一段 `weight(1f, fill = false)`：能省略，但不占满。
 */
@Composable
private fun ServerChip(
    account: Account?,
    watchParty: JsonObject?,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val isUhd = account?.isUhd == true
    val wpConnected = isUhd && watchParty?.bool("connected") == true
    val icon = if (isUhd) null else account?.id?.let { rememberServerIcon(it) }
    val shape = RoundedCornerShape(LpRadius.pill)
    val src = remember { MutableInteractionSource() }
    val fgColor = c.fg
    val chevColor = c.fg2
    val motionScale = LocalMotionScale.current
    val pulseAlpha = if (wpConnected && motionScale > 0f) {
        val inf = rememberInfiniteTransition(label = "serverChipWpPulse")
        val a by inf.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(950), RepeatMode.Reverse),
            label = "serverChipWpDot",
        )
        a
    } else {
        1f
    }
    Row(
        Modifier
            .height(42.dp)
            .lpPressScale(src)
            .uhdMarqueeBorder(shape = shape, strokeWidth = 1.35.dp, enabled = isUhd)
            .lpMediaGlass(shape = shape, border = !isUhd, blurRadius = 18.dp)
            .clickable(interactionSource = src, indication = null, onClick = onClick)
            .padding(start = if (isUhd) 5.dp else 6.dp, end = if (isUhd) Sp.x10 else Sp.x12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(if (isUhd) 30.dp else 28.dp), contentAlignment = Alignment.Center) {
            when {
                isUhd -> UhdBrandIcon(size = 28.dp)
                icon != null -> Image(
                    icon, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                )
                else -> Icon(LpIcons.server, null, Modifier.size(19.dp), tint = fgColor)
            }
        }
        Spacer(Modifier.width(Sp.x8))
        Text(
            text = if (isUhd) "UHD 中心" else (account?.name ?: "服务器"),
            modifier = Modifier.weight(1f, fill = false),
            color = fgColor,
            style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (wpConnected) {
            Spacer(Modifier.width(Sp.x6))
            Box(
                Modifier
                    .size(6.dp)
                    .graphicsLayer { alpha = pulseAlpha }
                    .clip(CircleShape)
                    .background(c.ok)
            )
        }
        Icon(
            LpIcons.chevD,
            null,
            Modifier.padding(start = Sp.x4).size(14.dp),
            tint = chevColor,
        )
    }
}

@Composable
private fun ServerMenu(
    open: Boolean,
    statusTop: Dp,
    accounts: List<Account>,
    activeAccount: Account?,
    watchParty: JsonObject?,
    onClose: () -> Unit,
    onOpenUhd: () -> Unit,
    onPick: (Account) -> Unit,
    onManage: () -> Unit,
) {
    val c = Lp.colors
    val isUhd = activeAccount?.isUhd == true
    val wpConnected = isUhd && watchParty?.bool("connected") == true
    val switchAccounts = remember(accounts, activeAccount, isUhd) {
        if (isUhd && activeAccount != null) {
            accounts.filterNot { it.isUhd && it.id == activeAccount.id }
        } else {
            accounts
        }
    }
    val uhdCount = remember(accounts) { accounts.count { it.isUhd } }
    val motionScale = LocalMotionScale.current
    val pulseAlpha = if (wpConnected && motionScale > 0f) {
        val inf = rememberInfiniteTransition(label = "serverMenuWpPulse")
        val a by inf.animateFloat(
            initialValue = 0.45f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(950), RepeatMode.Reverse),
            label = "serverMenuWpDot",
        )
        a
    } else {
        1f
    }

    BackHandler(enabled = open, onBack = onClose)

    Box(Modifier.fillMaxSize()) {
        if (open) {
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onClose,
                    ),
            )
        }

        AnimatedVisibility(
            visible = open,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(top = statusTop + Dim.topBar + 2.dp, start = Sp.x12),
            enter = fadeIn(
                animationSpec = if (motionScale <= 0f) tween(0) else lpTween(LpDuration.fast, LpEasing.standardDecelerate),
            ) + scaleIn(
                initialScale = 0.92f,
                transformOrigin = TransformOrigin(0f, 0f),
                animationSpec = if (motionScale <= 0f) tween(0) else lpTween(LpDuration.fast, LpEasing.standardDecelerate),
            ),
            exit = fadeOut(
                animationSpec = if (motionScale <= 0f) tween(0) else lpTween(LpDuration.fast, LpEasing.standard),
            ) + scaleOut(
                targetScale = 0.94f,
                transformOrigin = TransformOrigin(0f, 0f),
                animationSpec = if (motionScale <= 0f) tween(0) else lpTween(LpDuration.fast, LpEasing.standard),
            ),
        ) {
            val panelShape = RoundedCornerShape(LpRadius.panel)
            val panelTapSource = remember { MutableInteractionSource() }
            Column(
                Modifier
                    .widthIn(min = 148.dp, max = 186.dp)
                    .heightIn(max = 280.dp)
                    .lpClearGlass(
                        shape = panelShape,
                        border = true,
                        blurRadius = 24.dp,
                    )
                    .clickable(interactionSource = panelTapSource, indication = null) {}
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = Sp.x4),
            ) {
                if (isUhd) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 40.dp)
                            .pressable(onOpenUhd)
                            .padding(horizontal = Sp.x10, vertical = Sp.x4),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        UhdBrandIcon(size = 26.dp)
                        Spacer(Modifier.width(Sp.x8))
                        Text(
                            text = "UHD 中心",
                            modifier = Modifier.weight(1f),
                            color = c.fg,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (wpConnected) {
                            Box(
                                Modifier
                                    .padding(start = Sp.x6)
                                    .size(6.dp)
                                    .graphicsLayer { alpha = pulseAlpha }
                                    .clip(CircleShape)
                                    .background(c.ok)
                            )
                        }
                    }
                    if (switchAccounts.isNotEmpty()) {
                        Hairline(Modifier.padding(vertical = Sp.x2))
                    }
                }
                switchAccounts.forEach { a ->
                    androidx.compose.runtime.key(a.id) {
                        if (a.isUhd) {
                            val sub = if (uhdCount > 1) {
                                a.remark?.takeIf { it.isNotBlank() } ?: a.name
                            } else {
                                null
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 36.dp)
                                    .pressable({ onPick(a) })
                                    .padding(horizontal = Sp.x10, vertical = Sp.x2),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                                    UhdBrandIcon(size = 22.dp)
                                }
                                Spacer(Modifier.width(Sp.x8))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = "UHD",
                                        color = if (a.isActive) c.acc else c.fg,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (!sub.isNullOrBlank()) {
                                        Text(
                                            text = sub,
                                            color = c.fg3,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (a.isActive) {
                                    Icon(
                                        LpIcons.check,
                                        contentDescription = null,
                                        modifier = Modifier.padding(start = Sp.x6).size(15.dp),
                                        tint = c.acc,
                                    )
                                }
                            }
                        } else {
                            val icon = rememberServerIcon(a.id)
                            val sub = a.remark?.takeIf { it.isNotBlank() } ?: a.userName
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 36.dp)
                                    .pressable({ onPick(a) })
                                    .padding(horizontal = Sp.x10, vertical = Sp.x2),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(22.dp), contentAlignment = Alignment.Center) {
                                    if (icon != null) {
                                        Image(
                                            icon,
                                            contentDescription = null,
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .clip(RoundedCornerShape(5.dp)),
                                            contentScale = ContentScale.Fit,
                                        )
                                    } else {
                                        Icon(
                                            LpIcons.server,
                                            contentDescription = null,
                                            modifier = Modifier.size(17.dp),
                                            tint = if (a.isActive) c.acc else c.fg2,
                                        )
                                    }
                                }
                                Spacer(Modifier.width(Sp.x8))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = a.name,
                                        color = if (a.isActive) c.acc else c.fg,
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (!sub.isNullOrBlank()) {
                                        Text(
                                            text = sub,
                                            color = c.fg3,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                if (a.isActive) {
                                    Icon(
                                        LpIcons.check,
                                        contentDescription = null,
                                        modifier = Modifier.padding(start = Sp.x6).size(15.dp),
                                        tint = c.acc,
                                    )
                                }
                            }
                        }
                    }
                }
                if (isUhd || switchAccounts.isNotEmpty()) {
                    Hairline(Modifier.padding(vertical = Sp.x2))
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 34.dp)
                        .pressable(onManage)
                        .padding(horizontal = Sp.x10, vertical = Sp.x2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "管理服务器",
                        color = c.fg,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun RowBlock(
    title: String,
    block: Block<List<Item>>,
    thumb: Boolean,
    app: AppState,
    open: (Item) -> Unit,
    menu: (Item) -> List<CardAction>,
) {
    when (block) {
        is Block.Loading -> LpRowSkeleton(title, thumb)
        is Block.Ok -> if (block.value.isNotEmpty()) LpRow(
            title, block.value,
            {
                if (thumb && !it.backdropUrl.isNullOrEmpty()) app.itemImageUrl(it, "Backdrop", 330)
                else app.itemImageUrl(it, "Primary", if (thumb) 220 else 330)
            },
            open, thumb = thumb, menu = menu,
        )
        is Block.Fail -> Unit
    }
}

/**
 * 媒体库入口行：16:9 横向封面卡（`LpRadius.card` + `lpPressScale`），名称置于封面正下方。
 * 无封面图时使用深色表面 + 居中图标兜底。
 */
@Composable
private fun ViewsCoverRow(views: List<View>, app: AppState, nav: NavController) {
    val c = Lp.colors
    val cardShape = RoundedCornerShape(LpRadius.card)
    Column(Modifier.fillMaxWidth()) {
        SectionTitle("媒体库")
        LazyRow(
            Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            items(views, key = { it.id }) { v ->
                val src = remember { MutableInteractionSource() }
                Column(
                    Modifier
                        .width(168.dp)
                        .lpPressScale(src)
                        .clickable(
                            interactionSource = src,
                            indication = null,
                            onClick = { nav.navigate(Route.Library(v.id, v.name)) },
                        ),
                ) {
                    val imgUrl = app.viewImageUrl(v, 360)
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .aspectRatio(16f / 9f)
                            .clip(cardShape)
                            .background(c.s1),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (imgUrl.isNullOrEmpty()) {
                            Icon(iconFor(v.collectionType), v.name, Modifier.size(28.dp), tint = c.fg2)
                        } else {
                            val painter = rememberAsyncImagePainter(imgUrl)
                            val st by painter.state.collectAsState()
                            val ready = st is AsyncImagePainter.State.Success
                            val imgAlpha by animateFloatAsState(
                                targetValue = if (ready) 1f else 0f,
                                animationSpec = lpTween(LpDuration.med, LpEasing.standardDecelerate),
                                label = "libCoverIn",
                            )
                            when (st) {
                                is AsyncImagePainter.State.Error -> {
                                    Box(
                                        Modifier
                                            .fillMaxSize()
                                            .background(Brush.verticalGradient(listOf(c.s2, c.s1))),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(iconFor(v.collectionType), v.name, Modifier.size(28.dp), tint = c.fg2)
                                    }
                                }
                                else -> {
                                    if (!ready) Skeleton(Modifier.fillMaxSize(), LpRadius.card)
                                    Image(
                                        painter = painter,
                                        contentDescription = v.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .graphicsLayer { alpha = imgAlpha },
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(Sp.x6))
                    Text(
                        text = v.name,
                        color = c.fg,
                        style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ViewsCoverSkeleton() {
    Column(Modifier.fillMaxWidth()) {
        SectionTitle("媒体库")
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            repeat(3) {
                Column(Modifier.width(168.dp)) {
                    Skeleton(Modifier.fillMaxWidth().aspectRatio(16f / 9f), corner = LpRadius.card)
                    Spacer(Modifier.height(Sp.x6))
                    Skeleton(Modifier.width(84.dp).height(12.dp), corner = LpRadius.tag)
                }
            }
        }
    }
}

/**
 * 艺术字实际要占的宽高(dp)—— 就是 `Fit` 之后**画出来**的那块。
 * 保留为 internal 纯函数以兼容 JVM 单元测试。
 */
internal fun artLogoSize(imgW: Float, imgH: Float, maxW: Float, maxH: Float): Pair<Float, Float> {
    val ar = if (imgW > 0f && imgH > 0f && imgW.isFinite() && imgH.isFinite()) imgW / imgH else 3f
    val h = minOf(maxH, maxW / ar)
    return Pair(h * ar, h)
}

/**
 * 插件的一条首页栏目(D303)。
 */
@Composable
private fun PluginHomeSection(sec: JsonObject, nav: NavController) {
    val app = LocalApp.current
    val pid = sec.str("plugin_id") ?: return
    val sid = sec.str("id") ?: return
    val title = sec.str("title")?.takeIf { it.isNotEmpty() } ?: sid
    if (sec.str("kind") == "custom") {
        Column(Modifier.fillMaxWidth().padding(top = Sp.x20)) {
            SectionTitle(title)
            xyz.linplayer.app.ui.plugin.PluginSurface(
                pid, sec.str("block")?.takeIf { it.isNotEmpty() } ?: sid,
                modifier = Modifier.padding(horizontal = Sp.x16),
            )
        }
        return
    }
    var items by remember(pid, sid) { mutableStateOf<List<JsonObject>?>(null) }
    LaunchedEffect(pid, sid) {
        items = runCatching { app.call("plugin.homeItems", args("plugin_id" to pid, "id" to sid)) }
            .getOrNull().arr().mapNotNull { it.obj() }
    }
    val got = items ?: return
    if (got.isEmpty()) return
    val shape = sec.str("shape") ?: "portrait"
    Column(Modifier.fillMaxWidth().padding(top = Sp.x20)) {
        SectionTitle(title)
        LazyRow(
            contentPadding = PaddingValues(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            items(got, key = { it.str("id") ?: "" }) { x ->
                SourceCard(
                    x,
                    { nav.navigate(Route.SourceDetail(x.str("source") ?: "", x.str("id") ?: "")) },
                    Modifier.width(if (shape == "landscape") 200.dp else 120.dp),
                    shape = shape,
                )
            }
        }
    }
}

private fun iconFor(type: String?) = when (type) {
    "movies" -> LpIcons.file
    "tvshows" -> LpIcons.version
    "boxsets" -> LpIcons.folder
    "music" -> LpIcons.audio
    else -> LpIcons.grid
}

/**
 * 卡片长按菜单。**这份定义是全站唯一的**(UI_MOBILE.md §4.3)。
 */
internal fun cardActions(
    app: AppState,
    scope: kotlinx.coroutines.CoroutineScope,
    item: Item,
): List<CardAction> = listOf(
    CardAction(if (item.played) "标为未看" else "标为已看") {
        scope.launch {
            runCatching {
                app.call("emby.setPlayed", args("item_id" to item.id, "played" to !item.played))
            }.onFailure { app.report(it) }
        }
    },
    CardAction("收藏") {
        scope.launch {
            runCatching {
                app.call("emby.setFavorite", args("item_id" to item.id, "fav" to true))
            }.onSuccess { app.toast("已加入收藏", ToastKind.Ok) }
                .onFailure { app.report(it) }
        }
    },
    CardAction("下载") {
        scope.launch {
            runCatching { app.call("download.enqueue", args("item_id" to item.id)) }
                .onSuccess { app.toast("已加入下载队列", ToastKind.Ok) }
                .onFailure { app.report(it) }
        }
    },
    CardAction("屏蔽这个条目", danger = true) {
        scope.launch {
            runCatching {
                app.call(
                    "emby.setBlocked",
                    args("id" to item.id, "name" to item.name, "blocked" to true),
                )
            }.onFailure { app.report(it) }
        }
    },
)
