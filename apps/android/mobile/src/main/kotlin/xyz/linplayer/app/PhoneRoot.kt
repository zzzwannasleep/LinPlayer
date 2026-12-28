package xyz.linplayer.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.ui.Route
import androidx.compose.animation.slideInVertically
import xyz.linplayer.app.ui.components.LocalChromeVisible
import xyz.linplayer.app.ui.components.LocalLpHazeState
import xyz.linplayer.app.ui.components.LocalTabReselect
import xyz.linplayer.app.ui.components.LpRowSkeleton
import xyz.linplayer.app.ui.components.LpTabBar
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.WatchPartySystemNotifier
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.lpHazeSource
import xyz.linplayer.app.ui.components.rememberLpHazeState
import xyz.linplayer.app.ui.pages.AddCloudDrivePage
import xyz.linplayer.app.ui.pages.AggregatePage
import xyz.linplayer.app.ui.pages.CalendarPage
import xyz.linplayer.app.ui.pages.DetailPage
import xyz.linplayer.app.ui.pages.DownloadsPage
import xyz.linplayer.app.ui.pages.FacetPage
import xyz.linplayer.app.ui.pages.FavoritesPage
import xyz.linplayer.app.ui.pages.GatePage
import xyz.linplayer.app.ui.pages.HomePage
import xyz.linplayer.app.ui.pages.LibraryPage
import xyz.linplayer.app.ui.pages.LinesPage
import xyz.linplayer.app.ui.pages.LocalPosterDetailPage
import xyz.linplayer.app.ui.pages.LocalPosterWallPage
import xyz.linplayer.app.ui.pages.BrowsePage
import xyz.linplayer.app.ui.pages.PluginsPage
import xyz.linplayer.app.ui.pages.RankingPage
import xyz.linplayer.app.ui.pages.SearchPage
import xyz.linplayer.app.ui.pages.ServersPage
import xyz.linplayer.app.ui.pages.SettingsPage
import xyz.linplayer.app.ui.pages.SettingsSubPage
import xyz.linplayer.app.ui.pages.UhdPage
import xyz.linplayer.app.ui.player.PlayerPage
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.switchTab
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalAnimatedVisibilityScope
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.LocalSharedTransitionScope
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpDuration

/**
 * 手机形态的根。启动时序(SPEC §8.0)的第 4~6 步在这里。
 *
 * ☠ **第 5 步没判完之前画骨架,不画闸口也不画首页** ——
 * 先画闸口再跳走会闪一下「请登录」,那比多等 80ms 难看得多。
 */
@Composable
fun PhoneRoot(app: AppState) {
    androidx.compose.runtime.CompositionLocalProvider(LocalApp provides app) {
        val loggedIn by app.loggedIn.collectAsStateWithLifecycle()
        LaunchedEffect(Unit) { app.boot() }

        Box(Modifier.fillMaxSize().background(Lp.colors.bg)) {
            // 壁纸垫在最底下(SPEC 11.5):它在内容之前组合,所以永远画在内容下面
            xyz.linplayer.app.ui.plugin.WallpaperLayer()
            // 草稿画廊:`am start ... -e lp_page 'drafts:<n>'`。
            // ★ 放在登录判定**之前** —— 草稿不连网,不该被「还没登录」挡住
            val draft = MainActivity.SelfCheck.page?.takeIf { it.startsWith("drafts") }
            when {
                draft != null -> xyz.linplayer.app.ui.drafts.DraftGallery(
                    draft.substringAfter(":", "0").toIntOrNull() ?: 0)
                else -> when (loggedIn) {
                null -> BootSkeleton()
                false -> GatePage(onDone = { app.refreshSession() })
                true -> MainShell()
            }
            }
            xyz.linplayer.app.ui.plugin.PhonePluginDialog()
            ToastHost()
            xyz.linplayer.app.ui.theme.ThemeFailedToast()
        }
    }
}

/** 第 1 步的骨架:**不是转圈,是页面轮廓**(SPEC §8.0)。 */
@Composable
private fun BootSkeleton() {
    Column(Modifier.fillMaxSize().padding(top = 80.dp)) {
        Skeleton(Modifier.fillMaxWidth().height(220.dp).padding(horizontal = Sp.x16), LpRadius.card)
        LpRowSkeleton()
        LpRowSkeleton()
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun MainShell() {
    val app = LocalApp.current
    val nav = rememberNavController()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route.orEmpty()
    val inPlayer = isPlayerRoute(route)

    // 「启动时自动检查更新」。放在登录之后:没进门就先弹更新是打扰。
    // 播放中检出新版本则暂存到 pendingOffer，退出播放页且未忽略后再弹出。
    var newVersion by remember {
        mutableStateOf<kotlinx.serialization.json.JsonObject?>(null)
    }
    var pendingOffer by remember {
        mutableStateOf<kotlinx.serialization.json.JsonObject?>(null)
    }
    val currentInPlayer by androidx.compose.runtime.rememberUpdatedState(inPlayer)
    val cachedUpdate by xyz.linplayer.app.ui.pages.UpdateCheckCache.state.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        val found = xyz.linplayer.app.ui.pages.autoCheckUpdate(app) ?: return@LaunchedEffect
        if (currentInPlayer) {
            pendingOffer = found
        } else {
            newVersion = found
        }
    }
    LaunchedEffect(inPlayer, pendingOffer, cachedUpdate) {
        val pending = pendingOffer ?: return@LaunchedEffect
        if (inPlayer) return@LaunchedEffect
        val tag = pending.str("tag")
        val isIgnoredNow = cachedUpdate.ignored &&
            !tag.isNullOrBlank() &&
            cachedUpdate.update.str("tag") == tag
        pendingOffer = null
        if (!isIgnoredNow) {
            newVersion = pending
        }
    }
    xyz.linplayer.app.ui.pages.UpdateFlow(newVersion) { newVersion = null }

    /* 插件的 nav.* 接到这个栈上(SPEC 7.9)。绑在 MainShell 而不是 PhoneRoot:
       闸口页还没有栈,这时插件跳页无处可去,报「界面还没起来」比静默丢掉清楚。 */
    androidx.compose.runtime.DisposableEffect(nav) {
        xyz.linplayer.app.plugin.PluginNav.host = object : xyz.linplayer.app.plugin.PluginNav.Host {
            override fun push(route: String, params: kotlinx.serialization.json.JsonObject, replace: Boolean): Boolean {
                val r = officialRoute(route) { k -> params.str(k) } ?: return false
                if (replace) nav.popBackStack()
                nav.navigate(r)
                return true
            }
            override fun back() { nav.popBackStack() }
        }
        onDispose { xyz.linplayer.app.plugin.PluginNav.host = null }
    }

    val tab = when {
        route.endsWith("Home") -> 0
        route.endsWith("Aggregate") -> 1
        route.endsWith("Favorites") -> 2
        else -> -1
    }

    /* 真机自检直达:`am start ... -e lp_page <名字>`。
       ★ 不能靠 input tap 走到目标页 —— 坐标随字号 / 数据变,而且中间任何一步
         没点中,后面全错位;截图看起来还像是「那一页做坏了」。 */
    LaunchedEffect(Unit) {
        MainActivity.SelfCheck.devPlugin?.let { dir ->
            MainActivity.SelfCheck.devPlugin = null
            runCatching { app.call("plugin.devLoad", xyz.linplayer.app.ui.pages.args("dir" to dir)) }.onFailure { app.report(it) }
        }
        val p = MainActivity.SelfCheck.page ?: return@LaunchedEffect
        MainActivity.SelfCheck.page = null
        if (p.startsWith("tvbox:")) { xyz.linplayer.app.ui.pages.selfCheckTvbox(app, nav, p.removePrefix("tvbox:")); return@LaunchedEffect }
        val parts = p.split(":")
        when (parts[0]) {
            "favoritesTab" -> nav.switchTab(Route.Favorites)
            "srcfav" -> nav.navigate(Route.SourceFavorites)
            "browse" -> nav.navigate(Route.Browse)
            "addServer" -> nav.navigate(Route.AddServer)
            "extensions" -> nav.navigate(Route.Extensions)
            "settingsSub" -> nav.navigate(Route.SettingsSub(parts.getOrElse(1) { "about" }))
            // pluginpage:<插件id>/<页面id> —— 插件 id 自带一个「/」,页面 id 取最后一段
            "pluginpage" -> {
                val raw = p.removePrefix("pluginpage:")
                val at = raw.lastIndexOf('/')
                if (at > 0) nav.navigate(Route.PluginPage(raw.substring(0, at), raw.substring(at + 1), "插件页"))
            }
            // 其余走插件那张官方路由表:自检的第 2 / 3 段按位置喂进去,省得同一份映射写两遍
            else -> officialRoute(parts[0]) { k ->
                when (k) {
                    "id", "tab" -> parts.getOrNull(1)
                    "title", "type" -> parts.getOrNull(2)
                    else -> null
                }
            }?.let { nav.navigate(it) }
        }
    }

    val tabReselect = remember { MutableSharedFlow<Int>(extraBufferCapacity = 1) }
    val chromeVisible = remember { mutableStateOf(true) }
    val shellHaze = rememberLpHazeState()
    LaunchedEffect(tab) { chromeVisible.value = true }
    val motionScale = LocalMotionScale.current
    val durFast = (LpDuration.fast * motionScale).toInt().coerceAtLeast(0)
    val durMed = (LpDuration.med * motionScale).toInt().coerceAtLeast(0)

    fun isTopTabRoute(r: String?): Boolean {
        val s = r.orEmpty()
        return s.endsWith("Home") || s.endsWith("Aggregate") || s.endsWith("Favorites")
    }

    CompositionLocalProvider(
        xyz.linplayer.app.ui.components.LocalTabClearance provides
            if (tab >= 0) Dim.tabClearance else 0.dp,
        LocalTabReselect provides tabReselect,
        LocalChromeVisible provides chromeVisible,
        LocalLpHazeState provides shellHaze,
    ) {
        xyz.linplayer.app.ui.plugin.LoadTakeovers()
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().lpHazeSource(shellHaze)) {
                NavHost(
                    navController = nav,
                    startDestination = Route.Home,
                    sizeTransform = { null },
                    // Tab 之间纯淡入淡出；二级页统一使用全幅推拉动效，预测性返回 LinearEasing 1:1 跟手
                    enterTransition = {
                                if (isTopTabRoute(initialState.destination.route) &&
                                    isTopTabRoute(targetState.destination.route)
                                ) {
                                    fadeIn(tween(durFast))
                                } else {
                                    slideInHorizontally(tweenI(durMed, LpEasing.standardDecelerate)) { it }
                                }
                            },
                            exitTransition = {
                                if (isTopTabRoute(initialState.destination.route) &&
                                    isTopTabRoute(targetState.destination.route)
                                ) {
                                    fadeOut(tween(durFast))
                                } else {
                                    slideOutHorizontally(tweenI(durMed, LpEasing.standardDecelerate)) { -it }
                                }
                            },
                            popEnterTransition = {
                                if (isTopTabRoute(initialState.destination.route) &&
                                    isTopTabRoute(targetState.destination.route)
                                ) {
                                    fadeIn(tween(durFast))
                                } else {
                                    slideInHorizontally(tweenI(durMed, LinearEasing)) { -it }
                                }
                            },
                            popExitTransition = {
                                if (isTopTabRoute(initialState.destination.route) &&
                                    isTopTabRoute(targetState.destination.route)
                                ) {
                                    fadeOut(tween(durFast))
                                } else {
                                    slideOutHorizontally(tweenI(durMed, LinearEasing)) { it }
                                }
                            },
                            predictivePopEnterTransition = { _ ->
                                slideInHorizontally(tweenI(durMed, LinearEasing)) { -it }
                            },
                            predictivePopExitTransition = { _ ->
                                slideOutHorizontally(tweenI(durMed, LinearEasing)) { it }
                            },
                        ) {
                            // 首页路由：插件数据源 → SourceHomePage；本地/网盘 → 独立 LocalPosterWallPage；Emby/UHD → HomePage
                            lpScreen<Route.Home> {
                                xyz.linplayer.app.ui.plugin.Takeover("home") {
                                    val src by app.activeSource.collectAsStateWithLifecycle()
                                    val sess by app.session.collectAsStateWithLifecycle()
                                    when {
                                        src != null -> xyz.linplayer.app.ui.pages.SourceHomePage(nav, src!!.id, src!!.name)
                                        xyz.linplayer.app.ui.pages.isLocalOrCloudKind(sess?.sourceKind) ->
                                            LocalPosterWallPage(nav)
                                        else -> HomePage(nav)
                                    }
                                }
                            }
                            lpScreen<Route.Aggregate> { xyz.linplayer.app.ui.plugin.Takeover("aggregate") { AggregatePage(nav) } }
                            lpScreen<Route.Servers> { xyz.linplayer.app.ui.plugin.Takeover("servers") { ServersPage(nav) } }
                            lpScreen<Route.Library> { xyz.linplayer.app.ui.plugin.Takeover("library") { LibraryPage(nav, it) } }
                            lpScreen<Route.Detail> { xyz.linplayer.app.ui.plugin.Takeover("detail") { DetailPage(nav, it) } }
                            lpScreen<Route.LocalDetail> { LocalPosterDetailPage(nav, it) }
                            lpScreen<Route.Search> { xyz.linplayer.app.ui.plugin.Takeover("search") { SearchPage(nav, it) } }
                            lpScreen<Route.Favorites> {
                                xyz.linplayer.app.ui.plugin.Takeover("favorites") {
                                    val src by app.activeSource.collectAsStateWithLifecycle()
                                    if (src != null) xyz.linplayer.app.ui.pages.SourceFavoritesPage(nav) else FavoritesPage(nav)
                                }
                            }
                            lpScreen<Route.History> { xyz.linplayer.app.ui.plugin.Takeover("history") { xyz.linplayer.app.ui.pages.HistoryPage(nav) } }
                            lpScreen<Route.Facet> { FacetPage(nav, it) }
                            lpScreen<Route.Lines> { LinesPage(nav, it) }
                            lpScreen<Route.Browse> { xyz.linplayer.app.ui.plugin.Takeover("browse") { BrowsePage(nav) } }
                            lpScreen<Route.Downloads> { xyz.linplayer.app.ui.plugin.Takeover("downloads") { DownloadsPage(nav) } }
                            lpScreen<Route.Plugins> { PluginsPage(nav, it) }
                            lpScreen<Route.PluginDetail> { xyz.linplayer.app.ui.pages.PluginDetailPage(nav, it) }
                            lpScreen<Route.PluginPage> { xyz.linplayer.app.ui.pages.PluginHostPage(nav, it) }
                            lpScreen<Route.Extensions> { xyz.linplayer.app.ui.pages.ExtensionsPage(nav) }
                            lpScreen<Route.SourceCategory> { xyz.linplayer.app.ui.pages.SourceCategoryPage(nav, it) }
                            lpScreen<Route.SourceDetail> { xyz.linplayer.app.ui.pages.SourceDetailPage(nav, it) }
                            lpScreen<Route.SourceFavorites> { xyz.linplayer.app.ui.pages.SourceFavoritesPage(nav) }
                            lpScreen<Route.Ranking> { xyz.linplayer.app.ui.plugin.Takeover("ranking") { RankingPage(nav) } }
                            lpScreen<Route.Calendar> { xyz.linplayer.app.ui.plugin.Takeover("calendar") { CalendarPage(nav) } }
                            lpScreen<Route.Settings> { xyz.linplayer.app.ui.plugin.Takeover("settings") { SettingsPage(nav) } }
                            lpScreen<Route.SettingsSub> { SettingsSubPage(nav, it) }
                            lpScreen<Route.AddServer> {
                                GatePage(
                                    onDone = { app.refreshSession(); nav.popBackStack() },
                                    embedded = true,
                                    onBrowseLocal = { nav.navigate(Route.Browse) },
                                    onAddCloudDrive = { nav.navigate(Route.AddCloudDrive) },
                                )
                            }
                            lpScreen<Route.AddCloudDrive> { AddCloudDrivePage(nav) }
                            lpScreen<Route.AddUhdServer> {
                                GatePage(
                                    onDone = { app.refreshSession(); nav.popBackStack() },
                                    embedded = true,
                                    initialMode = 2,
                                )
                            }
                            lpScreen<Route.Uhd> { UhdPage(nav) }
                            lpScreen<Route.Player> { PlayerPage(nav, it) }
                        }
                    }
                    /* 播放页与二级页平滑渐隐底栏；首页下滑时渐隐、上滑时渐显。 */
                    AnimatedVisibility(
                        visible = tab >= 0 && chromeVisible.value,
                        modifier = Modifier.align(Alignment.BottomCenter),
                        enter = fadeIn(tween(durMed)) + slideInVertically(tweenI(durMed, LpEasing.standardDecelerate)) { it / 2 },
                        exit = fadeOut(tween(durFast)) + slideOutVertically(tweenI(durFast, LpEasing.standardAccelerate)) { it / 2 },
                    ) {
                        LpTabBar(
                            current = tab,
                            onReselect = { tabReselect.tryEmit(it) },
                        ) {
                            nav.switchTab(when (it) { 0 -> Route.Home; 1 -> Route.Aggregate; else -> Route.Favorites })
                        }
                    }
                    WatchPartySystemNotifier(nav = nav)
                }
        }
    }

private fun isPlayerRoute(route: String): Boolean {
    val head = route.substringBefore("?").substringBefore("/")
    return head.endsWith("Player") || route.endsWith("Player")
}

private inline fun <reified T : Any> NavGraphBuilder.lpScreen(
    noinline content: @Composable (NavBackStackEntry) -> Unit,
) {
    composable<T> { entry ->
        CompositionLocalProvider(LocalAnimatedVisibilityScope provides this) {
            content(entry)
        }
    }
}

private fun tween(d: Int, easing: androidx.compose.animation.core.Easing = LpEasing.standard) =
    androidx.compose.animation.core.tween<Float>(d, easing = easing)

private fun tweenI(d: Int, easing: androidx.compose.animation.core.Easing = LpEasing.standard) =
    androidx.compose.animation.core.tween<androidx.compose.ui.unit.IntOffset>(d, easing = easing)

/**
 * Toast。**位置:全站中部偏下**【用户定,三端统一】。
 *
 * ★ 不用系统 `android.widget.Toast`:位置不可控、Android 12+ 强制加图标和应用名、
 *   播放页全屏下会被系统栏顶位置(UI_MOBILE.md §6.1)。
 */
@Composable
private fun ToastHost() {
    val app = LocalApp.current
    val c = Lp.colors
    var cur by remember { mutableStateOf<xyz.linplayer.app.data.Toast?>(null) }

    LaunchedEffect(Unit) {
        app.toasts.collect {
            cur = it
            delay(if (it.kind == ToastKind.Error) 5000 else 3000)
            cur = null
        }
    }

    val durMed = lpDuration(LpDuration.med)
    val durFast = lpDuration(LpDuration.fast)
    Box(Modifier.fillMaxSize().padding(bottom = 112.dp), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            visible = cur != null,
            enter = slideInVertically(tweenI(durMed, LpEasing.emphasizedDecelerate)) { it / 3 } + fadeIn(tween(durMed)),
            exit = fadeOut(tween(durFast)),
        ) {
            val t = cur
            val isErr = t?.kind == ToastKind.Error
            val shape = RoundedCornerShape(LpRadius.pill)
            Text(
                t?.text.orEmpty(),
                Modifier.padding(horizontal = Sp.x26)
                    .then(
                        if (isErr) Modifier.clip(shape).background(c.bad)
                        else Modifier.lpGlass(shape = shape, alpha = 0.86f, border = true)
                    )
                    .padding(horizontal = Sp.x20, vertical = Sp.x10),
                color = if (isErr) Color.White else c.fg,
                fontSize = 13.sp,
            )
        }
    }
}

/**
 * 官方路由名(插件 SPEC 20.3)→ 手机路由对象。**这是那张表在手机端唯一的一份**,
 * 插件的 `nav.push` 和真机自检直达都从这里出。认不出来回 null,调用方负责报错。
 *
 * 凭据页(`server.add` `login`)**能跳但不能接管**(D407):跳的是添加服务器那一版。
 */
internal fun officialRoute(route: String, p: (String) -> String?): Any? = when (route) {
    "home" -> Route.Home
    "aggregate" -> Route.Aggregate
    "library" -> Route.Library(p("id") ?: p("viewId") ?: "", p("title") ?: "媒体库")
    "detail" -> Route.Detail(p("id") ?: p("itemId") ?: "", p("type") ?: "Series")
    "search" -> Route.Search(p("viewId"), p("q"))
    "history" -> Route.History
    "favorites" -> Route.Favorites
    "downloads" -> Route.Downloads
    "ranking" -> Route.Ranking
    "calendar" -> Route.Calendar
    "servers" -> Route.Servers
    "uhd" -> Route.Uhd
    "player" -> Route.Player(p("id") ?: p("itemId") ?: "", p("title") ?: "播放")
    "plugins" -> Route.Plugins(p("tab")?.toIntOrNull() ?: 0)
    "settings" -> Route.Settings
    "settings.extensions" -> Route.Extensions
    "server.add", "login" -> Route.AddServer
    // 手机上「账号」就是服务器列表(一台服务器一个账号),没有独立的账号页
    "settings.account" -> Route.Servers
    // 设置二级页在手机上按功能分组,组名和锚点名一一对应(见 SettingsSubPage 的 anchor)
    "settings.appearance" -> Route.SettingsSub("appearance")
    "settings.playback" -> Route.SettingsSub("player")
    "settings.danmaku" -> Route.SettingsSub("danmaku")
    "settings.storage" -> Route.SettingsSub("storage")
    "settings.about" -> Route.SettingsSub("about")
    else -> null
}
