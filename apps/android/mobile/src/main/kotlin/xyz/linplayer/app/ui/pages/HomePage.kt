package xyz.linplayer.app.ui.pages

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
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
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.CardAction
import xyz.linplayer.app.ui.components.EmptyState
import xyz.linplayer.app.ui.components.ErrorState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LocalTabClearance
import xyz.linplayer.app.ui.components.LocalTabReselect
import xyz.linplayer.app.ui.components.LongShotTarget
import xyz.linplayer.app.ui.components.LpMenu
import xyz.linplayer.app.ui.components.LpMenuItem
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpRow
import xyz.linplayer.app.ui.components.LpRowSkeleton
import xyz.linplayer.app.ui.components.SectionTitle
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.heroHeight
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
    LongShotTarget(list)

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

    // 每一块自己一个 launch:一块回来就画一块,谁也不等谁。
    LaunchedEffect(reload) {
        if (reload == 0 && views is Block.Ok) {
            refreshing = false
            return@LaunchedEffect
        }
        launch { hero = app.block("emby.listRandom", args("limit" to 5)).map { Item.list(it) } }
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
                        app.toast("已从继续观看中移除", ToastKind.Ok)
                    }
                    .onFailure { app.report(it) }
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

    // 滚动越过 Hero 区域后，悬浮顶栏平滑过渡到实底 bgElevated + 0.5dp 发丝底线
    val heroThresholdPx = with(LocalDensity.current) { (heroHeight() * 0.68f).toPx() }
    val pastHero by remember(list, heroThresholdPx) {
        derivedStateOf {
            list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > heroThresholdPx
        }
    }

    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
        LocalTabClearance.current + Sp.x12
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val pullState = rememberPullToRefreshState()

    Box(Modifier.fillMaxSize().background(xyz.linplayer.app.ui.plugin.pageBg(c.bg))) {
        val v = views
        if (v is Block.Fail && !v.isSilent) {
            ErrorState(v.message, { reload++ }, Modifier.fillMaxSize().padding(top = statusTop + Dim.topBar + Sp.x34))
        } else {
            PullToRefreshBox(
                isRefreshing = refreshing,
                onRefresh = {
                    refreshing = true
                    reload++
                },
                state = pullState,
                modifier = Modifier.fillMaxSize(),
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
                            is Block.Loading -> Skeleton(Modifier.fillMaxWidth().height(heroHeight()), R.none)
                            is Block.Fail -> Spacer(Modifier.height(statusTop + Dim.topBar + Sp.x8))
                            is Block.Ok -> if (h.value.isNotEmpty()) {
                                Hero3DShelfMobile(h.value, list, open)
                            } else {
                                Spacer(Modifier.height(statusTop + Dim.topBar + Sp.x8))
                            }
                        }
                    }

                    // 继续观看（16:9 WideCard + 底部细白进度条）
                    item("resume") {
                        RowBlock("继续观看", resume, thumb = true, app = app, open = open, menu = resumeMenu)
                    }

                    // 紧凑媒体库药丸条（无边框 s1 胶囊）
                    item("views") {
                        when (v) {
                            is Block.Loading -> ViewsPillSkeleton()
                            is Block.Ok -> if (v.value.isEmpty()) EmptyState(
                                "这个账号下没有媒体库", "在服务器上建一个库,或者换一台服务器试试。",
                            ) else ViewsPillRow(v.value, nav)
                            is Block.Fail -> Unit
                        }
                    }

                    // 接下来看
                    item("nextup") {
                        RowBlock("接下来看", nextUp, thumb = false, app = app, open = open, menu = menu)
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
                                { app.imageUrl(it.id, "Primary", 330) }, open, thumb = false, menu = menu,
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

        // 悬浮顶栏：Hero 上方为玻璃胶囊（glass），越过 Hero 后平滑过渡为 bgElevated + 0.5dp 发丝底线
        HomeFloatingTopBar(
            pastHero = pastHero,
            accounts = accounts,
            pickServer = pickServer,
            onToggleServer = { pickServer = !pickServer },
            onCloseServer = { pickServer = false },
            onPickServer = { a -> pickServer = false; switchServer(a) },
            onManageServers = { pickServer = false; nav.navigate(Route.Servers) },
            onAddServer = { pickServer = false; nav.navigate(Route.AddServer) },
            onSearch = { nav.navigate(Route.Search()) },
            onSettings = { nav.navigate(Route.Settings) },
        )
    }
}

@Composable
private fun HomeFloatingTopBar(
    pastHero: Boolean,
    accounts: List<Account>,
    pickServer: Boolean,
    onToggleServer: () -> Unit,
    onCloseServer: () -> Unit,
    onPickServer: (Account) -> Unit,
    onManageServers: () -> Unit,
    onAddServer: () -> Unit,
    onSearch: () -> Unit,
    onSettings: () -> Unit,
) {
    val c = Lp.colors
    val barBg by animateColorAsState(
        targetValue = if (pastHero) c.bgElevated.copy(alpha = 0.96f) else Color.Transparent,
        animationSpec = lpTween(LpDuration.med, LpEasing.standard),
        label = "homeBarBg",
    )
    val lineAlpha by animateFloatAsState(
        targetValue = if (pastHero) 1f else 0f,
        animationSpec = lpTween(LpDuration.fast, LpEasing.standard),
        label = "homeBarLine",
    )

    Column(Modifier.fillMaxWidth().background(barBg)) {
        Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
        Row(
            Modifier
                .fillMaxWidth()
                .height(Dim.topBar)
                .padding(horizontal = Sp.x12),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            var anchorH by remember { mutableStateOf(0) }
            Box(Modifier.weight(1f).onSizeChanged { anchorH = it.height }) {
                ServerChip(
                    account = accounts.firstOrNull { it.isActive },
                    solidBar = pastHero,
                    onClick = onToggleServer,
                )
                ServerMenu(
                    open = pickServer,
                    anchorH = anchorH,
                    accounts = accounts,
                    onClose = onCloseServer,
                    onPick = onPickServer,
                    onManage = onManageServers,
                    onAdd = onAddServer,
                )
            }
            TopBarCapsuleIcon(
                icon = LpIcons.search,
                desc = "搜索",
                solidBar = pastHero,
                onClick = onSearch,
            )
            TopBarCapsuleIcon(
                icon = LpIcons.settings,
                desc = "设置",
                solidBar = pastHero,
                onClick = onSettings,
            )
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(Dim.hairline)
                .graphicsLayer { alpha = lineAlpha }
                .background(c.line)
        )
    }
}

@Composable
private fun TopBarCapsuleIcon(
    icon: ImageVector,
    desc: String,
    solidBar: Boolean,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val shape = RoundedCornerShape(R.pill)
    val bg by animateColorAsState(
        targetValue = if (solidBar) Color.Transparent else c.glass,
        animationSpec = lpTween(LpDuration.fast, LpEasing.standard),
        label = "capsuleIconBg",
    )
    Box(
        Modifier
            .size(42.dp)
            .clip(shape)
            .background(bg)
            .then(if (solidBar) Modifier else Modifier.border(Dim.hairline, c.line, shape))
            .pressable(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(20.dp), tint = c.fg)
    }
}

/**
 * 顶栏服务器胶囊。名字那一段 `weight(1f, fill = false)`：能省略，但不占满。
 */
@Composable
private fun ServerChip(account: Account?, solidBar: Boolean, onClick: () -> Unit) {
    val c = Lp.colors
    val icon = account?.id?.let { rememberServerIcon(it) }
    val shape = RoundedCornerShape(R.pill)
    val chipBg by animateColorAsState(
        targetValue = if (solidBar) c.s1 else c.glass,
        animationSpec = lpTween(LpDuration.fast, LpEasing.standard),
        label = "serverChipBg",
    )
    Row(
        Modifier
            .height(42.dp)
            .clip(shape)
            .background(chipBg)
            .then(if (solidBar) Modifier else Modifier.border(Dim.hairline, c.line, shape))
            .pressable(onClick)
            .padding(start = 6.dp, end = Sp.x12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            if (icon != null) Image(
                icon, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
            ) else Icon(LpIcons.server, null, Modifier.size(19.dp), tint = c.fg)
        }
        Spacer(Modifier.width(Sp.x8))
        Text(
            text = account?.name ?: "服务器",
            modifier = Modifier.weight(1f, fill = false),
            color = c.fg,
            style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(
            LpIcons.chevD,
            null,
            Modifier.padding(start = Sp.x4).size(14.dp),
            tint = c.fg2,
        )
    }
}

@Composable
private fun ServerMenu(
    open: Boolean,
    anchorH: Int,
    accounts: List<Account>,
    onClose: () -> Unit,
    onPick: (Account) -> Unit,
    onManage: () -> Unit,
    onAdd: () -> Unit,
) {
    LpMenu(open, onClose, Alignment.TopStart, IntOffset(0, anchorH + 8)) {
        accounts.forEach { a ->
            LpMenuItem(
                a.name, { onPick(a) },
                sub = a.remark?.takeIf { it.isNotBlank() } ?: a.userName,
                selected = a.isActive,
            )
        }
        if (accounts.isNotEmpty()) Hairline(Modifier.padding(vertical = Sp.x6))
        LpMenuItem("管理服务器…", onManage)
        LpMenuItem("添加服务器…", onAdd)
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
            { app.imageUrl(it.id, "Primary", if (thumb) 220 else 330) },
            open, thumb = thumb, menu = menu,
        )
        is Block.Fail -> Unit
    }
}

/**
 * 紧凑媒体库入口药丸条：无边框 `s1` 横向药丸，直接进入对应媒体库详情页。
 */
@Composable
private fun ViewsPillRow(views: List<View>, nav: NavController) {
    Column(Modifier.fillMaxWidth()) {
        SectionTitle("媒体库")
        LazyRow(
            Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            items(views, key = { it.id }) { v ->
                LpPill(
                    text = v.name,
                    selected = false,
                    onClick = { nav.navigate(Route.Library(v.id, v.name)) },
                    icon = iconFor(v.collectionType),
                )
            }
        }
    }
}

@Composable
private fun ViewsPillSkeleton() {
    Column(Modifier.fillMaxWidth()) {
        SectionTitle("媒体库")
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            listOf(78.dp, 92.dp, 72.dp, 86.dp).forEach { w ->
                Skeleton(Modifier.size(w, 34.dp), corner = R.pill)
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
