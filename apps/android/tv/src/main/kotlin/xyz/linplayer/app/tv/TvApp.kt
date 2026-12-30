package xyz.linplayer.app.tv

import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.LocalTvType
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TopNavBar
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvToast
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.TypeB
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.tv.mihomo.MihomoManager
import xyz.linplayer.app.ui.pages.args

/** 当前活跃的是不是本机文件夹源。首页和「媒体库」轨项在它下面长得完全不一样(§7.14)。 */
val LocalIsLocalSource = staticCompositionLocalOf { false }

/**
 * TV 根(UI_TV.md §7.0)。和手机根共用同一个 [AppState],自己再 provide 一次。
 *
 * `loggedIn == null` → 首页骨架(带轨);`false` → 首次启动页(不画轨);`true` → 外壳。
 */
@Composable
fun TvRoot(app: AppState) {
    val base = LocalViewConfiguration.current
    // 长按 600ms:Android 默认 500,遥控器确认键行程长、沙发上按得慢,500 会误触(§4.4)
    val tvConfig = remember(base) {
        object : ViewConfiguration by base { override val longPressTimeoutMillis: Long = 600L }
    }
    TvFrame(app, tvConfig) {
        val loggedIn by app.loggedIn.collectAsStateWithLifecycle()
        val nav = remember { TvNav() }
        // 插件的 nav.*(SPEC 7.9)接到 TV 这个自管栈上。轨上的平级页走 rail(),其余入栈
        androidx.compose.runtime.DisposableEffect(nav) {
            xyz.linplayer.app.plugin.PluginNav.host = object : xyz.linplayer.app.plugin.PluginNav.Host {
                override fun push(route: String, params: kotlinx.serialization.json.JsonObject, replace: Boolean): Boolean {
                    val r = tvOfficialRoute(route) { k -> params.str(k) } ?: return false
                    when {
                        replace -> nav.replaceTop(r)
                        r.rail >= 0 && railRoute(r.rail) == r -> nav.rail(r)
                        else -> nav.push(r)
                    }
                    return true
                }
                override fun back() { nav.pop() }
            }
            onDispose { xyz.linplayer.app.plugin.PluginNav.host = null }
        }
        LaunchedEffect(Unit) {
            // 自检:先用开发版加载一个本地插件目录(和手机那条同一个开关)
            xyz.linplayer.app.MainActivity.SelfCheck.devPlugin?.let { dir ->
                xyz.linplayer.app.MainActivity.SelfCheck.devPlugin = null
                runCatching { app.call("plugin.devLoad", xyz.linplayer.app.ui.pages.args("dir" to dir)) }
            }
            /* 自检登录:`-e lp_login "<地址>|<用户>|<密码>"`。
               ☠ 这条原来只有手机闸口页(GatePage)接,而**电视设备永远走 TvRoot** ——
               于是 TV 端根本没有自检登录入口,一跑就停在引导页,看起来像「TV 壳坏了」。
               2026-09-20 想在 TV 上量一千项列表时撞到。 */
            xyz.linplayer.app.MainActivity.SelfCheck.login?.let { sc ->
                xyz.linplayer.app.MainActivity.SelfCheck.login = null
                val p = sc.split("|")
                runCatching {
                    app.call("emby.login", xyz.linplayer.app.ui.pages.args(
                        "server" to xyz.linplayer.app.ui.pages.withScheme(p.getOrElse(0) { "" }),
                        "username" to p.getOrElse(1) { "" },
                        "password" to p.getOrElse(2) { "" },
                        "device_id" to app.deviceId(),
                    ))
                }.onFailure { xyz.linplayer.app.core.Logs.w("自检", "TV 登录失败: " + it.message) }
            }
            app.boot()
        }
        // 手机遥控开机即起(§9.3 默认开)。手机形态从不调这条,所以手机上不监听
        LaunchedEffect(Unit) { runCatching { app.call("companion.start") } }
        // 若用户上次启用了内置 Mihomo 内核代理，TV 启动时自动拉起并同步代理路由
        val appCtx = LocalContext.current
        LaunchedEffect(Unit) {
            xyz.linplayer.app.tv.mihomo.MihomoManager.ensureAutoStarted(appCtx, app)
        }
        CompanionBridge(nav)
        // 自检直达:`-e lp_page 'tv:pluginpage:<插件id>/<页面id>'`
        LaunchedEffect(loggedIn, xyz.linplayer.app.MainActivity.SelfCheck.pageTick.intValue) {
            val p = xyz.linplayer.app.MainActivity.SelfCheck.page ?: return@LaunchedEffect
            if (!p.startsWith("tv:")) return@LaunchedEffect
            xyz.linplayer.app.MainActivity.SelfCheck.page = null
            val want = p.removePrefix("tv:")
            if (want.startsWith("pluginpage:")) {
                val raw = want.removePrefix("pluginpage:")
                val at = raw.lastIndexOf('/')
                if (at > 0) nav.push(TvRoute.PluginPage(raw.substring(0, at), raw.substring(at + 1), "插件页"))
            }
        }
        when (loggedIn) {
            null -> TvShell(nav, booting = true)
            false -> OnboardingPage(embedded = false)
            true -> TvShell(nav)
        }
    }
}

/** 主题 + 字阶 + 深色底 + Toast。拆出来是给 JVM 出图 / 焦点测试直接挂真页面用的。 */
@Composable
fun TvFrame(app: AppState, config: ViewConfiguration = LocalViewConfiguration.current, content: @Composable () -> Unit) {
    /* 插件 UI 在 TV 上必须整个 shell 都走可聚焦的那一套。只在插件整页上给的话,
       锚点块(详情页 / 设置页)画出来的是手机控件 —— 它们**没有 FocusTarget**,
       遥控器的方向键把它们当不存在直接跳过,而截图上按钮画得好好的。 */
    var hideBackdrop by remember { mutableStateOf(false) }
    CompositionLocalProvider(
        LocalApp provides app, LocalTvType provides TypeB, LocalViewConfiguration provides config,
        LocalHideTvBackdrop provides { hideBackdrop = it },
        xyz.linplayer.app.ui.plugin.LocalPluginTv provides true,
        xyz.linplayer.app.ui.plugin.LocalTvPluginAdapter provides TvPluginAdapterImpl,
    ) {
        xyz.linplayer.app.ui.plugin.LoadTakeovers()
        MaterialTheme(colorScheme = darkColorScheme(background = TvC.bg, surface = TvC.surface2, onSurface = TvC.fg)) {
            Box(Modifier.fillMaxSize().background(
                if (hideBackdrop) Color.Transparent else xyz.linplayer.app.ui.plugin.pageBg(TvC.bg))) {
                // 壁纸垫在最底下(SPEC 11.5):播放页必须透明不遮挡底层 SurfaceView
                if (!hideBackdrop) xyz.linplayer.app.ui.plugin.WallpaperLayer()
                content()
                // 对话框排在 content 后面:它的 BackHandler 组合得更晚,返回键先给它(§3.4)
                TvPluginDialog()
                TvToastHost()
                xyz.linplayer.app.ui.theme.ThemeFailedToast()
            }
        }
    }
}

private val LocalHideTvBackdrop = staticCompositionLocalOf<(Boolean) -> Unit> { {} }

/**
 * 外壳:导航轨 + 当前页 + 返回键第 3 / 4 级(§3.4)。
 *
 * ☠ **所有返回都从 BackHandler 走**:面板、页内模式的 BackHandler 组合得更晚,优先级更高 ——
 *   页面自己不许再监听 KEYCODE_BACK,否则就是旧实现那种「面板没关、页面先退了」。
 */
@Composable
fun TvShell(nav: TvNav, booting: Boolean = false) {
    val app = LocalApp.current
    val activity = LocalContext.current as? Activity
    val holder = rememberSaveableStateHolder()
    nav.onRemoved = { holder.removeState(it) }
    var exitArmedAt by remember { mutableStateOf(Long.MIN_VALUE / 2) }
    BackHandler {
        if (nav.pop()) return@BackHandler
        val now = SystemClock.uptimeMillis()
        // 第 4 级不用确认对话框【用户定 2026-09-14】:「再按一次」只多一次按键,不打断画面
        if (now - exitArmedAt < 2000) activity?.finish()
        else { exitArmedAt = now; app.toast("再按一次返回退出") }
    }

    val session by app.session.collectAsStateWithLifecycle()
    val activeSource by app.activeSource.collectAsStateWithLifecycle()
    var scrapeState by remember { mutableStateOf<TvSourceScrapeState?>(null) }
    var scrapeTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(session, scrapeTick) {
        val cur = runCatching { app.call("source.currentSource") }.getOrNull().obj()
        val kind = cur.str("source_kind") ?: session?.sourceKind ?: ""
        val sid = cur.str("server_id") ?: session?.server ?: ""
        val sname = cur.str("server_name")?.takeIf { it.isNotBlank() } ?: cloudDriveDisplayName(kind)
        if (isScrapableSourceKind(kind) && sid.isNotBlank()) {
            val cfg = runCatching {
                app.call("localmedia.getSourceConfig", args("server_id" to sid))
            }.getOrNull().obj()
            val enabled = cfg?.bool("enabled") ?: false
            val defaultView = cfg.str("default_view")?.takeIf { it == "library" || it == "folder" }
                ?: "library"
            val roots = cfg?.get("scan_roots")?.let { el ->
                (el as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
                    (it as? kotlinx.serialization.json.JsonPrimitive)?.content
                }
            } ?: emptyList()
            val rootNames = cfg?.get("scan_root_names")?.let { el ->
                (el as? kotlinx.serialization.json.JsonObject)?.mapNotNull { (k, v) ->
                    val name = (v as? kotlinx.serialization.json.JsonPrimitive)?.content
                    if (name.isNullOrBlank()) null else k to name
                }?.toMap()
            } ?: emptyMap()
            scrapeState = TvSourceScrapeState(
                serverId = sid,
                sourceKind = kind,
                sourceName = sname,
                enabled = enabled,
                defaultView = defaultView,
                scanRoots = roots,
                scanRootNames = rootNames,
            )
        } else {
            scrapeState = null
        }
    }
    val effectiveScrape = scrapeState?.takeIf { it.serverId == session?.server || session == null } ?: session?.let { s ->
        if (isScrapableSourceKind(s.sourceKind) && s.server.isNotBlank()) {
            TvSourceScrapeState(
                serverId = s.server,
                sourceKind = s.sourceKind,
                sourceName = cloudDriveDisplayName(s.sourceKind),
                enabled = true,
                defaultView = "library",
            )
        } else null
    }
    val isLocal = effectiveScrape != null && !effectiveScrape.isLibraryMode
    // 切换服务器或插件数据源后清空首页焦点记忆，避免旧 key 失效导致首页失焦
    LaunchedEffect(session?.server, isLocal, activeSource?.id) {
        nav.stack.firstOrNull()?.memory?.let {
            it.key = null
            it.suppressInitial = false
        }
    }

    val top = nav.top
    val isPlayer = top.route is TvRoute.Player
    val setHideBackdrop = LocalHideTvBackdrop.current
    LaunchedEffect(isPlayer) { setHideBackdrop(isPlayer) }
    DisposableEffect(Unit) { onDispose { setHideBackdrop(false) } }

    val rail = top.route.rail
    val navReq = remember { FocusRequester() }
    val contentReq = remember { FocusRequester() }
    var topBarElevated by remember(top.id) { mutableStateOf(false) }
    Box(Modifier.fillMaxSize().background(if (isPlayer) Color.Transparent else xyz.linplayer.app.ui.plugin.pageBg(TvC.bg))) {
        Box(
            Modifier.fillMaxSize()
                .focusRequester(contentReq)
                // 顶栏按 ↓ 回内容区:焦点落回离开时的那个元素
                .focusProperties { onEnter = { top.memory.restore() } }
                .focusGroup(),
        ) {
            holder.SaveableStateProvider(top.id) {
                CompositionLocalProvider(
                    LocalFocusMemory provides top.memory,
                    LocalNav provides nav,
                    LocalIsLocalSource provides isLocal,
                    LocalSourceScrapeState provides effectiveScrape,
                    LocalRefreshSourceScrape provides { scrapeTick++ },
                    LocalRailFocus provides navReq.takeIf { rail >= 0 },
                    LocalSetTopBarElevated provides { topBarElevated = it },
                ) {
                    if (booting) HomeSkeleton() else TvPage(top.route)
                }
            }
        }
        if (rail >= 0) {
            TopNavBar(
                current = rail,
                elevated = topBarElevated,
                showUhd = session?.isUhd == true,
                contentFocus = contentReq,
                modifier = Modifier.align(Alignment.TopCenter).focusRequester(navReq)
                    .onFocusChanged { if (it.hasFocus) top.memory.suppressInitial = true },
                onSelect = { i -> nav.rail(railRoute(i)) },
            )
        }
    }
    if (!booting) UpdateCheck(isPlaying = isPlayer, onClosed = {
        top.memory.restore()
    })
}

/**
 * 这一页的官方路由名(SPEC 20.3)。接管位按它认;接管不了的页回空串。
 *
 * 凭据页、插件页、播放页接不了 —— 那道闸在 manifest.schema.json 上(D407),
 * 声明了就装不进来,所以这里不用再判一遍。
 */
private fun officialName(r: TvRoute): String = when (r) {
    TvRoute.Home -> "home"
    TvRoute.Search -> "search"
    is TvRoute.Library -> "library"
    TvRoute.Favorites -> "favorites"
    TvRoute.Discover -> "aggregate"
    TvRoute.Downloads -> "downloads"
    TvRoute.Servers -> "servers"
    TvRoute.Settings -> "settings"
    TvRoute.History -> "history"
    is TvRoute.Detail -> "detail"
    else -> ""
}

@Composable
private fun TvPage(r: TvRoute) {
    // 被插件整页接管的官方页(D15 D29 D586)。没人接管时原样画官方的
    xyz.linplayer.app.ui.plugin.Takeover(officialName(r)) {
    when (r) {
        TvRoute.Home -> {
            // 当前是插件数据源:首页换成数据源首页(D167);本地/网盘源走独立影院海报墙（不复用 Emby 主页）
            val src by LocalApp.current.activeSource.collectAsStateWithLifecycle()
            val scrape = LocalSourceScrapeState.current
            when {
                src != null -> SourceHomeTv(src!!.id, src!!.name)
                scrape != null -> LocalPosterWallTv(scrape)
                else -> HomePage()
            }
        }
        TvRoute.Search -> SearchPage()
        is TvRoute.Library -> {
            val scrape = LocalSourceScrapeState.current
            when {
                r.viewId == null && scrape != null -> LocalPosterWallTv(scrape)
                r.viewId == null -> LibraryPickerPage()
                else -> LibraryGridPage(r)
            }
        }
        TvRoute.Favorites -> FavoritesPage()
        TvRoute.Discover -> DiscoverPage()
        TvRoute.Downloads -> DownloadsPage()
        TvRoute.Servers -> ServersPage()
        TvRoute.Settings -> SettingsPage()
        is TvRoute.Lines -> LinesPage(r)
        TvRoute.AddServer -> OnboardingPage(embedded = true)
        TvRoute.LocalPicker -> LocalPickerPage()
        is TvRoute.LocalDir -> LocalBrowsePage(r)
        is TvRoute.Unmatched -> UnmatchedFilesPage(r)
        is TvRoute.LocalPosterDetail -> LocalPosterDetailTv(r)
        is TvRoute.Detail -> DetailPage(r)
        is TvRoute.Person -> PersonPage(r)
        is TvRoute.Episode -> EpisodePage(r)
        is TvRoute.Player -> TvPlayerPage(r)
        is TvRoute.SourceCategory -> SourceCategoryTv(r)
        is TvRoute.SourceDetail -> SourceDetailTv(r)
        TvRoute.Plugins -> PluginsPageTv()
        TvRoute.Extensions -> ExtensionsPageTv()
        is TvRoute.PluginPage -> PluginHostPageTv(r)
        TvRoute.History -> HistoryPageTv()
        TvRoute.Uhd -> UhdHubPage()
    }
    }
}

/** 冷启动(会话判定没完成):画首页无界 3D 骨架,**不画转圈、不先画登录页再跳走**(§6.3)。 */
@Composable
fun HomeSkeleton() {
    Column(Modifier.fillMaxSize()) {
        Box(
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
        Column(Modifier.padding(horizontal = TvDim.safeH)) {
            Spacer(Modifier.height(TvSp.x12))
            Skel(Modifier.width(96.dp).height(16.dp))
            Spacer(Modifier.height(TvSp.x8))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                repeat(5) { Skel(Modifier.size(TvDim.wideW, TvDim.wideH)) }
            }
        }
    }
}

/** Toast(§5.5):底部居中,3 秒,**不抢焦点**,连续两条排队不叠放。 */
@Composable
private fun TvToastHost() {
    val app = LocalApp.current
    var cur by remember { mutableStateOf<xyz.linplayer.app.data.Toast?>(null) }
    LaunchedEffect(Unit) {
        app.toasts.collect {
            cur = it
            delay(3000)
            cur = null
        }
    }
    val t = cur ?: return
    Box(Modifier.fillMaxSize()) {
        TvToast(t.text, when (t.kind) { ToastKind.Ok -> TvC.ok; ToastKind.Error -> TvC.bad; ToastKind.Info -> TvC.warn })
    }
}

/**
 * 手机遥控的电视这一侧(§9.4)。
 *
 * ★ 按键注入走**和真遥控器同一个入口**:方向 / 确认 / 菜单合成真 KeyEvent 交给 Activity,
 *   返回走 OnBackPressedDispatcher(和遥控器返回键落到的是同一组 BackHandler)。不另写一套。
 */
@Composable
private fun CompanionBridge(nav: TvNav) {
    val app = LocalApp.current
    val activity = LocalContext.current as? ComponentActivity
    LaunchedEffect(Unit) {
        app.core.events.collect { ev ->
            val d = ev.data.obj()
            when (ev.name) {
                "companion.key" -> when (val k = d.str("key")) {
                    "back" -> activity?.onBackPressedDispatcher?.onBackPressed()
                    "home" -> nav.rail(TvRoute.Home)
                    else -> keyCodeOf(k)?.let { code ->
                        val t = SystemClock.uptimeMillis()
                        activity?.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0))
                        activity?.dispatchKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0))
                    }
                }
                // ☠ 手机上加 / 删 / 切服务器:电视要立刻换屏。若在添加服务器页通过伴侣页推入了网盘，直接进海报墙
                "account.status" -> {
                    val wasAddServer = nav.top.route == TvRoute.AddServer
                    app.refreshSession()
                    if (wasAddServer && isScrapableSourceKind(app.session.value?.sourceKind)) {
                        nav.rail(TvRoute.Home)
                    }
                }
                "companion.open" -> openFromPhone(app, nav, d)
                "companion.text" -> TvCompanionTextBus.emit(
                    text = d.str("text") ?: "",
                    submit = d.bool("submit"),
                )
            }
        }
    }
}

private fun keyCodeOf(k: String?): Int? = when (k) {
    "up" -> KeyEvent.KEYCODE_DPAD_UP; "down" -> KeyEvent.KEYCODE_DPAD_DOWN
    "left" -> KeyEvent.KEYCODE_DPAD_LEFT; "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
    "ok" -> KeyEvent.KEYCODE_DPAD_CENTER; "menu" -> KeyEvent.KEYCODE_MENU
    "playpause" -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
    else -> null
}

/** 事件带 `server_id` 且不是当前服务器 → 先切服务器,**成功后**再进详情页。 */
private suspend fun openFromPhone(app: AppState, nav: TvNav, d: JsonObject?) {
    val id = d.str("item_id") ?: return
    val server = d.str("server_id")
    if (!server.isNullOrBlank() && !switchServerIfNeeded(app, server)) return
    nav.push(if (d.str("type") == "Episode") TvRoute.Episode(id) else TvRoute.Detail(id, d.str("type") ?: "Movie"))
}

/** 「启动时自动检查更新」。关着就一次都不查;启用 Mihomo 时等代理就绪;播放中暂存,退出播放后再弹出。 */
@Composable
private fun UpdateCheck(isPlaying: Boolean, onClosed: () -> Boolean = { true }) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    var pendingOffer by remember { mutableStateOf<JsonObject?>(null) }
    var wasShown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        pendingOffer = tvAutoCheckUpdate(app, ctx)
    }
    val shown = pendingOffer != null && !isPlaying
    LaunchedEffect(shown) {
        if (!shown && wasShown) {
            wasShown = shown
            repeat(6) {
                withFrameNanos { }
                if (onClosed()) return@LaunchedEffect
            }
            return@LaunchedEffect
        }
        wasShown = shown
    }
    val offer = pendingOffer
    if (offer != null && !isPlaying) {
        Box(Modifier.fillMaxSize()) {
            UpdateDialog(offer, onClose = { pendingOffer = null })
        }
    }
}

/**
 * TV 冷启动自动检查：
 * 1. 先等冷启动渲染稳定（6s）；
 * 2. 若启用了内置 Mihomo 代理，等待代理启动就绪并同步到核心层后再发请求，避免竞态超时；
 * 3. 严格遵守 `auto_check` 与 `ignored_version`。
 */
private suspend fun tvAutoCheckUpdate(app: AppState, ctx: Context): JsonObject? {
    delay(6000)
    MihomoManager.init(ctx)
    if (MihomoManager.state.value.config.enabled) {
        withTimeoutOrNull(15_000L) {
            MihomoManager.state.first { s ->
                !s.config.enabled || s.running || (!s.starting && s.lastError != null)
            }
        }
        // 等 MihomoManager.startKernelInternal 末尾 applyAppProxy 完成 prefs.setProxy 同步
        if (MihomoManager.state.value.running) delay(600)
    }
    val settings = runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj() ?: return null
    if (!settings.bool("auto_check")) return null
    val ignoredVer = settings.str("ignored_version")?.trim().orEmpty()
    val res = runCatching {
        app.call("system.checkUpdate", args("force" to false, "variant" to "tv"))
    }.getOrNull().obj() ?: return null
    if (!res.bool("has_update") || res.bool("ignored")) return null
    val update = res["update"].obj() ?: return null
    val tag = update.str("tag")?.trim().orEmpty()
    if (ignoredVer.isNotEmpty() && tag == ignoredVer) return null
    return update
}

private sealed interface TvInstallOutcome {
    data object Launched : TvInstallOutcome
    data class NeedPermission(val filePath: String, val openedSettings: Boolean, val message: String) : TvInstallOutcome
    data class Failed(val filePath: String, val message: String) : TvInstallOutcome
}

private fun openTvInstaller(ctx: Context, path: String): TvInstallOutcome {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
        val opened = runCatching {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + ctx.packageName),
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        }.isSuccess
        return if (opened) {
            TvInstallOutcome.NeedPermission(
                filePath = path,
                openedSettings = true,
                message = "请在系统设置中允许 LinPlayer「安装未知应用」，授权后返回应用将自动继续安装。",
            )
        } else {
            TvInstallOutcome.NeedPermission(
                filePath = path,
                openedSettings = false,
                message = "此设备系统未提供应用内授权页，请前往系统设置 → 安全 / 应用安装中允许 LinPlayer 安装未知应用，或使用下方安装包路径通过 U 盘 / ADB 安装。",
            )
        }
    }
    val uri = runCatching {
        FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", File(path))
    }.getOrElse { e ->
        return TvInstallOutcome.Failed(
            filePath = path,
            message = "生成安装包访问地址失败：${e.message ?: "未知错误"}",
        )
    }
    return runCatching {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        TvInstallOutcome.Launched
    }.getOrElse { e ->
        TvInstallOutcome.Failed(
            filePath = path,
            message = "无法拉起系统安装器：${e.message ?: "此设备可能不支持直接安装 APK，请手动安装"}",
        )
    }
}

private fun openTvExternalUrl(ctx: Context, url: String): Result<Unit> = runCatching {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    ctx.startActivity(intent)
}

private suspend fun runTvUpdate(
    app: AppState,
    ctx: Context,
    tag: String,
    isActive: () -> Boolean,
    onProgress: (JsonObject?) -> Unit,
    onError: (String) -> Unit,
    onInstallOutcome: (TvInstallOutcome) -> Unit,
) {
    val dlArgs = if (tag.isNotBlank()) args("tag" to tag, "variant" to "tv") else args("variant" to "tv")
    val startRes = runCatching { app.call("system.downloadUpdate", dlArgs) }
    if (startRes.isFailure) {
        if (!isActive()) return
        val e = startRes.exceptionOrNull()
        val msg = (e as? CoreException)?.advice?.takeIf { it.isNotBlank() } ?: e?.message ?: "启动下载失败"
        onProgress(null)
        onError(msg)
        app.toast(msg, ToastKind.Error)
        return
    }
    startRes.getOrNull().obj()?.let { if (isActive()) onProgress(it) }
    while (isActive()) {
        delay(400)
        if (!isActive()) return
        val p = runCatching { app.call("system.updateProgress") }.getOrNull().obj() ?: continue
        if (!isActive()) return
        onProgress(p)
        when (p.str("phase")) {
            "downloading", "verifying", "staging", "restarting" -> continue
            "failed" -> {
                val msg = p.str("error")?.takeIf { it.isNotBlank() } ?: "下载或校验失败"
                onProgress(null)
                onError(msg)
                app.toast(msg, ToastKind.Error)
                return
            }
            "ready" -> break
            "idle" -> {
                onProgress(null)
                return
            }
            else -> {
                onProgress(null)
                return
            }
        }
    }
    if (!isActive()) return
    val installRes = runCatching { app.call("system.installUpdate") }
    if (!isActive()) return
    val file = installRes.getOrNull().obj().str("file")
    onProgress(null)
    if (file.isNullOrBlank()) {
        val e = installRes.exceptionOrNull()
        val msg = (e as? CoreException)?.advice?.takeIf { it.isNotBlank() } ?: e?.message ?: "安装包尚未准备好"
        onError(msg)
        app.toast(msg, ToastKind.Error)
        return
    }
    onInstallOutcome(openTvInstaller(ctx, file))
}

/** 有新版之后:完整可滚动说明、进度条与阶段文案、取消下载、忽略此版本、空资产与盒子装包兜底。 */
@Composable
fun UpdateDialog(u: JsonObject, onClose: () -> Unit, onIgnored: (String) -> Unit = {}) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val t = tvType
    val uiScope = rememberCoroutineScope()
    val tag = u.str("tag")?.trim().orEmpty()
    val version = u.str("version")?.takeIf { it.isNotBlank() } ?: tag
    val notes = u.str("notes")?.takeIf { it.isNotBlank() } ?: "这一版没有更新说明。"
    val assetUrl = u.str("asset_url")?.trim().orEmpty()
    val htmlUrl = u.str("html_url")?.trim().orEmpty()

    var prog by remember(u) { mutableStateOf<JsonObject?>(null) }
    var busy by remember(u) { mutableStateOf(false) }
    var ignoring by remember(u) { mutableStateOf(false) }
    var errorMsg by remember(u) { mutableStateOf<String?>(null) }
    var browserErr by remember(u) { mutableStateOf<String?>(null) }
    var installIssue by remember(u) { mutableStateOf<TvInstallOutcome?>(null) }
    var pendingApkPath by remember(u) { mutableStateOf<String?>(null) }
    var awaitingPermission by remember(u) { mutableStateOf(false) }
    var activeRunId by remember(u) { mutableIntStateOf(0) }
    var dlJob by remember(u) { mutableStateOf<Job?>(null) }

    val scrollState = rememberScrollState()
    var notesFocused by remember { mutableStateOf(false) }
    val cancelBtnFocus = remember { FocusRequester() }
    val retryBtnFocus = remember { FocusRequester() }

    // 从系统「安装未知应用」授权页返回后自动续装
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, awaitingPermission, pendingApkPath) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && awaitingPermission) {
                val apk = pendingApkPath
                if (apk != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ctx.packageManager.canRequestPackageInstalls())) {
                    awaitingPermission = false
                    when (val outcome = openTvInstaller(ctx, apk)) {
                        TvInstallOutcome.Launched -> onClose()
                        else -> installIssue = outcome
                    }
                } else if (apk != null) {
                    awaitingPermission = false
                    installIssue = TvInstallOutcome.NeedPermission(
                        filePath = apk,
                        openedSettings = true,
                        message = "尚未授予「安装未知应用」权限，请先允许 LinPlayer 安装应用后再点「重试安装」。",
                    )
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(busy) {
        if (busy) repeat(10) {
            withFrameNanos { }
            if (runCatching { cancelBtnFocus.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }
    LaunchedEffect(installIssue) {
        if (installIssue != null) repeat(10) {
            withFrameNanos { }
            if (runCatching { retryBtnFocus.requestFocus() }.getOrDefault(false)) return@LaunchedEffect
        }
    }

    fun cancelDownload() {
        activeRunId++
        dlJob?.cancel()
        dlJob = null
        busy = false
        prog = null
        errorMsg = null
        app.bg.launch {
            runCatching { app.call("system.cancelUpdate") }
                .onSuccess { app.toast("已取消下载（已保留断点）", ToastKind.Info) }
        }
    }

    BackHandler {
        if (busy) {
            app.toast("正在更新中，请按「取消下载」停止", ToastKind.Info)
        } else {
            onClose()
        }
    }

    Box(
        Modifier.fillMaxSize().background(TvC.bg.copy(alpha = 0.65f))
            .clickable(indication = null, interactionSource = remember { MutableInteractionSource() }) {},
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.width(500.dp).clip(TvR.lg).background(TvC.surface2)
                .border(1.dp, TvC.lineStrong, TvR.lg)
                .padding(TvSp.x20)
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup(),
        ) {
            TvText("新版本 $version", t.title, TvC.fg, weight = TvW.semi, maxLines = 2)
            Spacer(Modifier.height(TvSp.x8))

            // 更新说明区：不截断长日志，支持遥控器上下方向键平滑滚动
            val scrollable = scrollState.maxValue > 0
            Box(
                Modifier.fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .clip(TvR.md)
                    .background(TvC.surface1)
                    .border(if (notesFocused) 2.dp else 1.dp, if (notesFocused) TvC.focus else TvC.line, TvR.md)
                    .then(
                        if (scrollable) {
                            Modifier
                                .focusable()
                                .onFocusChanged { notesFocused = it.isFocused }
                                .onKeyEvent { ev ->
                                    if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                                    when (ev.key) {
                                        Key.DirectionDown, Key.PageDown -> {
                                            if (scrollState.canScrollForward) {
                                                val delta = if (ev.key == Key.PageDown) 280 else 140
                                                uiScope.launch {
                                                    scrollState.scrollTo(
                                                        (scrollState.value + delta).coerceAtMost(scrollState.maxValue),
                                                    )
                                                }
                                                true
                                            } else false
                                        }
                                        Key.DirectionUp, Key.PageUp -> {
                                            if (scrollState.canScrollBackward) {
                                                val delta = if (ev.key == Key.PageUp) 280 else 140
                                                uiScope.launch {
                                                    scrollState.scrollTo(
                                                        (scrollState.value - delta).coerceAtLeast(0),
                                                    )
                                                }
                                                true
                                            } else false
                                        }
                                        else -> false
                                    }
                                }
                        } else Modifier,
                    )
                    .padding(TvSp.x12),
            ) {
                Column(Modifier.fillMaxWidth().verticalScroll(scrollState)) {
                    Text(
                        text = notes,
                        color = TvC.fg2,
                        fontSize = t.body,
                    )
                }
            }
            if (scrollable && scrollState.canScrollForward) {
                Spacer(Modifier.height(TvSp.x4))
                TvText("↑↓ 遥控器可滚动查看完整更新说明", t.meta, TvC.fg3)
            }

            // 下载 / 校验进度区
            if (busy) {
                Spacer(Modifier.height(TvSp.x12))
                val phase = prog.str("phase") ?: "downloading"
                val got = prog.long("downloaded") ?: 0L
                val total = prog.long("total") ?: 0L
                val rawPct = prog.long("percent")?.toInt()
                val pct = when {
                    rawPct != null && rawPct in 0..100 -> rawPct
                    total > 0 -> ((got * 100L) / total).toInt().coerceIn(0, 100)
                    else -> null
                }
                val proxyUsed = prog.str("proxy_used")?.trim().orEmpty()
                if (phase == "downloading" && pct != null) {
                    LinearProgressIndicator(
                        progress = { pct / 100f },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(TvR.pill),
                        color = TvC.acc,
                        trackColor = TvC.surface3,
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(TvR.pill),
                        color = TvC.acc,
                        trackColor = TvC.surface3,
                    )
                }
                Spacer(Modifier.height(TvSp.x6))
                val statusText = when (phase) {
                    "verifying" -> "正在校验安装包完整性…"
                    "staging", "restarting" -> "正在准备安装…"
                    "downloading" -> when {
                        pct != null && total > 0 -> "正在下载 %d%%（%.1f MB / %.1f MB）".format(pct, got / 1048576.0, total / 1048576.0)
                        got > 0 -> "正在下载 %.1f MB…".format(got / 1048576.0)
                        else -> "正在连接下载…"
                    }
                    else -> "正在处理…"
                }
                TvText(statusText, t.meta, TvC.fg, maxLines = 2)
                if (proxyUsed.isNotEmpty()) {
                    Spacer(Modifier.height(TvSp.x2))
                    TvText("下载通道：$proxyUsed", t.meta, TvC.fg3, maxLines = 1)
                }
            }

            // 空资产兜底提示
            if (!busy && assetUrl.isEmpty() && installIssue == null) {
                Spacer(Modifier.height(TvSp.x12))
                Column(
                    Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1)
                        .border(1.dp, TvC.warn.copy(alpha = 0.55f), TvR.md)
                        .padding(TvSp.x12),
                ) {
                    TvText("当前版本未提供适配本机的 TV 安装包，请前往发布页手动下载。", t.meta, TvC.warn, maxLines = 3)
                    if (htmlUrl.isNotEmpty()) {
                        Spacer(Modifier.height(TvSp.x4))
                        Text(text = htmlUrl, color = TvC.fg2, fontSize = t.meta)
                    }
                    browserErr?.let { err ->
                        Spacer(Modifier.height(TvSp.x4))
                        Text(text = err, color = TvC.bad, fontSize = t.meta)
                    }
                }
            }

            // TV 盒子未知来源权限 / 安装器启动失败兜底提示
            val issue = installIssue
            if (!busy && issue != null) {
                val (msg, path) = when (issue) {
                    is TvInstallOutcome.NeedPermission -> issue.message to issue.filePath
                    is TvInstallOutcome.Failed -> issue.message to issue.filePath
                    TvInstallOutcome.Launched -> "" to ""
                }
                Spacer(Modifier.height(TvSp.x12))
                Column(
                    Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1)
                        .border(1.dp, TvC.bad.copy(alpha = 0.6f), TvR.md)
                        .padding(TvSp.x12),
                ) {
                    TvText(
                        if (issue is TvInstallOutcome.NeedPermission) "需要允许安装未知应用" else "无法自动启动安装器",
                        t.meta, TvC.bad, weight = TvW.semi,
                    )
                    Spacer(Modifier.height(TvSp.x4))
                    Text(text = msg, color = TvC.fg2, fontSize = t.meta)
                    if (path.isNotEmpty()) {
                        Spacer(Modifier.height(TvSp.x4))
                        Text(text = "安装包路径：$path", color = TvC.fg3, fontSize = t.meta)
                    }
                    if (htmlUrl.isNotEmpty()) {
                        Spacer(Modifier.height(TvSp.x4))
                        Text(text = "发布页：$htmlUrl", color = TvC.fg3, fontSize = t.meta)
                    }
                    browserErr?.let { err ->
                        Spacer(Modifier.height(TvSp.x4))
                        Text(text = err, color = TvC.bad, fontSize = t.meta)
                    }
                }
            }

            // 错误提示（下载/校验失败）
            errorMsg?.takeIf { !busy && installIssue == null }?.let { err ->
                Spacer(Modifier.height(TvSp.x12))
                Column(
                    Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1)
                        .border(1.dp, TvC.bad.copy(alpha = 0.6f), TvR.md)
                        .padding(TvSp.x12),
                ) {
                    Text(text = err, color = TvC.bad, fontSize = t.meta)
                }
            }

            Spacer(Modifier.height(TvSp.x16))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                if (busy) {
                    TvButton(
                        "取消下载",
                        modifier = Modifier.focusRequester(cancelBtnFocus),
                        onClick = { cancelDownload() },
                    )
                } else if (issue != null) {
                    TvButton("关闭", onClick = onClose)
                    val retryPath = pendingApkPath
                    if (!retryPath.isNullOrBlank()) {
                        TvButton(
                            "重试安装",
                            primary = true,
                            modifier = Modifier.focusRequester(retryBtnFocus),
                            onClick = {
                                when (val next = openTvInstaller(ctx, retryPath)) {
                                    TvInstallOutcome.Launched -> onClose()
                                    is TvInstallOutcome.NeedPermission -> {
                                        awaitingPermission = next.openedSettings
                                        installIssue = next
                                    }
                                    is TvInstallOutcome.Failed -> {
                                        awaitingPermission = false
                                        installIssue = next
                                    }
                                }
                            },
                        )
                    }
                    if (htmlUrl.isNotEmpty()) {
                        TvButton("发布页", onClick = {
                            openTvExternalUrl(ctx, htmlUrl).onFailure {
                                browserErr = "当前设备未安装可用浏览器，请使用手机或电脑访问上方发布页地址。"
                            }
                        })
                    }
                } else {
                    TvButton("取消", focused = true, onClick = onClose)
                    if (tag.isNotBlank()) {
                        TvButton(
                            if (ignoring) "忽略中…" else "忽略此版本",
                            enabled = !ignoring,
                            onClick = {
                                ignoring = true
                                uiScope.launch {
                                    runCatching { app.call("prefs.setUpdateSettings", args("ignored_version" to tag)) }
                                        .onSuccess {
                                            app.toast("已忽略版本 $version，可在设置 → 关于中恢复", ToastKind.Ok)
                                            onIgnored(tag)
                                            onClose()
                                        }
                                        .onFailure {
                                            ignoring = false
                                            app.report(it)
                                        }
                                }
                            },
                        )
                    }
                    if (assetUrl.isNotEmpty()) {
                        TvButton("下载并安装", primary = true, onClick = {
                            errorMsg = null
                            installIssue = null
                            browserErr = null
                            busy = true
                            val runId = ++activeRunId
                            dlJob = app.bg.launch {
                                runTvUpdate(
                                    app = app,
                                    ctx = ctx,
                                    tag = tag,
                                    isActive = { activeRunId == runId },
                                    onProgress = { p -> if (activeRunId == runId) prog = p },
                                    onError = { msg ->
                                        if (activeRunId == runId) {
                                            busy = false
                                            errorMsg = msg
                                        }
                                    },
                                    onInstallOutcome = { outcome ->
                                        if (activeRunId != runId) return@runTvUpdate
                                        busy = false
                                        when (outcome) {
                                            TvInstallOutcome.Launched -> onClose()
                                            is TvInstallOutcome.NeedPermission -> {
                                                pendingApkPath = outcome.filePath
                                                awaitingPermission = outcome.openedSettings
                                                installIssue = outcome
                                            }
                                            is TvInstallOutcome.Failed -> {
                                                pendingApkPath = outcome.filePath
                                                awaitingPermission = false
                                                installIssue = outcome
                                            }
                                        }
                                    },
                                )
                                if (activeRunId == runId) {
                                    busy = false
                                    dlJob = null
                                }
                            }
                        })
                    } else if (htmlUrl.isNotEmpty()) {
                        TvButton("前往发布页下载", primary = true, onClick = {
                            openTvExternalUrl(ctx, htmlUrl).onFailure {
                                browserErr = "当前设备未安装可用浏览器，请使用手机或电脑访问上方发布页地址。"
                            }
                        })
                    }
                }
            }
        }
    }
}

/**
 * 需要时切到另一台服务器。**成功后**才返回 true —— 不先切服就进详情页 =
 * 拿当前服的 token 去问不存在的 id =「点进去是空白页」(§7.7)。
 */
suspend fun switchServerIfNeeded(app: AppState, serverId: String): Boolean {
    val accounts = xyz.linplayer.app.data.Account.list(runCatching { app.call("account.listAccounts") }.getOrNull())
    val target = accounts.firstOrNull { it.id == serverId } ?: return false
    if (target.isActive) return true
    return runCatching { app.call("account.setActiveServer", args("server_id" to serverId)) }
        .onSuccess { app.refreshSession(); app.toast("已切换到 ${target.name}", ToastKind.Ok) }
        .onFailure { app.report(it) }.isSuccess
}
