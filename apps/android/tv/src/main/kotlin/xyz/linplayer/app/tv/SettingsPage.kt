package xyz.linplayer.app.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.ui.plugin.Wallpaper
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.LocalStepRequireActivate
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.contentArea
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.plugin.SectionBlock
import xyz.linplayer.app.ui.plugin.heading
import xyz.linplayer.app.ui.plugin.jsonOf
import xyz.linplayer.app.ui.plugin.rememberSettingsSections
import xyz.linplayer.app.ui.plugin.valueOf
import xyz.linplayer.app.ui.pages.args

private val Cats = listOf("通用", "播放", "跳过片头片尾", "字幕与音轨", "弹幕", "网络", "Mihomo", "刮削与 AI", "同步", "WebDAV 云同步", "存储", "关于")
private const val CAT_MIHOMO = 6

/**
 * 设置(UI_TV.md §7.13)。**左栏分类 + 右栏设置项,一层到底,不做二级页**:遥控器每深一层就多进出两次按键。
 *
 * ★ 左栏 OK 切分类,焦点**留在左栏**;右栏按分类整体重建(否则上一类最后的焦点被记到新一类同序号的行)。
 * ★ **只画核心层真有命令的项**,TV 不支持的项直接不渲染、不做灰显【用户定 2026-09-14】。
 * ★ 每组各自加载,没回来的组画骨架行;改完即生效,失败回滚 + Toast。
 */
@Composable
fun SettingsPage() {
    val t = tvType
    val rail = LocalRailFocus.current
    val overlay = rememberOverlay()
    var cat by keepState("tv.settings.cat") { 0 }
    val catReqs = remember { List(Cats.size) { FocusRequester() } }
    val leftMenuReq = remember { FocusRequester() }
    val rightPaneReq = remember { FocusRequester() }
    val safeCat = cat.coerceIn(0, Cats.lastIndex)
    var rightFocused by remember { mutableStateOf(false) }

    // 在右侧子选项按返回键先回到左侧当前分组，再按返回才退出设置页
    BackHandler(enabled = rightFocused && !overlay.isOpen) {
        runCatching { catReqs[safeCat].requestFocus() }
    }

    Box(Modifier.fillMaxSize()) {
        Row(Modifier.contentArea().focusProperties { if (overlay.isOpen) canFocus = false }) {
            Column(Modifier.width(180.dp).fillMaxHeight()) {
                TvText("设置", t.headline, TvC.fg, weight = TvW.semi)
                Spacer(Modifier.height(TvSp.x8))
                Column(
                    Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .focusRequester(leftMenuReq)
                        .focusProperties {
                            onEnter = { runCatching { catReqs[safeCat].requestFocus() } }
                        }
                        .focusGroup(),
                ) {
                    Cats.forEachIndexed { i, c ->
                        PanelItem(
                            c,
                            selected = i == safeCat,
                            check = false,
                            modifier = Modifier
                                .memo("set.cat.$i", initial = i == safeCat)
                                .focusRequester(catReqs[i])
                                .focusProperties {
                                    if (i == 0 && rail != null) up = rail
                                    left = FocusRequester.Cancel
                                    right = rightPaneReq
                                },
                            onClick = { cat = i },
                        )
                    }
                    Spacer(Modifier.height(TvSp.x12))
                }
            }
            Spacer(Modifier.width(TvSp.x24))
            Box(Modifier.width(1.dp).fillMaxHeight().background(TvC.line))
            Spacer(Modifier.width(TvSp.x16))
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .focusRequester(rightPaneReq)
                    .onFocusChanged { rightFocused = it.hasFocus }
                    .focusGroup()
                    // 右栏按 ←（或遥控器触控板左滑）稳定回到左侧当前一级菜单，避免被长列表或步进项卡住
                    .onKeyEvent { ev ->
                        if (!overlay.isOpen && ev.key == Key.DirectionLeft && ev.type == KeyEventType.KeyDown) {
                            runCatching { catReqs[safeCat].requestFocus() }.getOrDefault(false)
                        } else false
                    },
            ) {
                CompositionLocalProvider(LocalStepRequireActivate provides true) {
                    xyz.linplayer.app.tv.kit.ProvideColumnSpec(above = 36.dp, below = 16.dp) {
                        key(safeCat) {
                            LazyColumn(contentPadding = PaddingValues(bottom = TvSp.x24)) {
                                when (safeCat) {
                                    0 -> item { GeneralGroup(overlay) }
                                    1 -> item { PlaybackGroup(overlay) }
                                    2 -> item { SkipGroup() }
                                    3 -> item { SubAudioGroup(overlay) }
                                    4 -> item { DanmakuGroup(overlay) }
                                    5 -> item {
                                        NetworkGroup(overlay, onOpenMihomo = {
                                            cat = CAT_MIHOMO
                                            runCatching { catReqs[CAT_MIHOMO].requestFocus() }
                                        })
                                    }
                                    6 -> item { MihomoGroup(overlay) }
                                    7 -> item { ScrapeAiGroup(overlay) }
                                    8 -> item { SyncGroup(overlay) }
                                    9 -> item { WebDavCloudSyncGroup(overlay) }
                                    10 -> item { StorageGroup(overlay) }
                                    else -> item { AboutGroup(overlay) }
                                }
                                /* 插件分节(SPEC 6.2 D286)。「网络 / Mihomo / 刮削与 AI / WebDAV 云同步」对应凭据页(D407)—— 故意不给锚点。 */
                                val anchor = when (safeCat) {
                                    0 -> "settings"; 1 -> "settings.playback"; 3 -> "settings.subtitle"
                                    4 -> "settings.danmaku"; 10 -> "settings.storage"; 11 -> "settings.about"
                                    else -> null
                                }
                                if (anchor != null) item { PluginSections(anchor, overlay) }
                            }
                        }
                    }
                }
            }
        }
        OverlayHost(overlay)
    }
}

@Composable
internal fun Group(title: String) {
    TvText(title, tvType.meta, TvC.fg3, Modifier.padding(top = TvSp.x12, bottom = TvSp.x6))
}

@Composable
internal fun SkelRows(n: Int = 3) {
    Column { repeat(n) { Skel(Modifier.fillMaxWidth().height(tvType.rowH).padding(vertical = TvSp.x2)) } }
}

/** 开关行:**整行一个焦点**,OK 直接切换;失败回滚 + Toast。 */
internal fun toggle(scope: CoroutineScope, app: AppState, get: () -> Boolean, set: (Boolean) -> Unit, send: suspend (Boolean) -> Unit) {
    val want = !get()
    set(want)
    scope.launch { runCatching { send(want) }.onFailure { set(!want); app.report(it) } }
}

/** 取值行的侧面板:**默认焦点在当前值**,选中即关面板。 */
internal fun <T> Overlay.pick(title: String, options: List<Pair<String, T>>, current: T, onPick: (T) -> Unit) {
    open {
        TvSidePanel(title, { close() }) {
            if (options.isEmpty()) {
                PanelItem("暂无可选项（点击关闭）", focused = true, onClick = { close() })
            } else {
                val initIdx = options.indexOfFirst { it.second == current }.coerceAtLeast(0)
                options.forEachIndexed { idx, (label, v) ->
                    PanelItem(label, selected = v == current, focused = idx == initIdx, onClick = { onPick(v); close() })
                }
            }
        }
    }
}

@Composable
internal fun BoxScope.TvModalCard(
    title: String,
    onClose: () -> Unit,
    width: androidx.compose.ui.unit.Dp = 520.dp,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    BackHandler(onBack = onClose)
    val fr = remember(title) { FocusRequester() }
    var inside by remember { mutableStateOf(false) }
    LaunchedEffect(title) {
        repeat(2) { withFrameNanos { } }
        repeat(8) {
            if (inside) return@LaunchedEffect
            runCatching { fr.requestFocus() }
            withFrameNanos { }
        }
    }
    Box(Modifier.fillMaxSize().background(TvC.scrim)) {
        Column(
            Modifier
                .align(Alignment.Center)
                .width(width)
                .heightIn(max = 560.dp)
                .clip(TvR.lg)
                .background(TvC.surface2)
                .border(1.dp, TvC.lineStrong, TvR.lg)
                .padding(TvSp.x20)
                .focusRequester(fr)
                .onFocusChanged { inside = it.hasFocus }
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TvText(title, tvType.title, TvC.fg, weight = TvW.semi, modifier = Modifier.weight(1f))
                TvButton("关闭", onClick = onClose)
            }
            Spacer(Modifier.height(TvSp.x12))
            content()
        }
    }
}

// ---------------------------------------------------------------- 通用

private val WritebackRanges = listOf(
    "全部目标服务器" to "all",
    "仅最早观看服务器" to "first",
    "仅最近观看服务器" to "latest",
)

@Composable
private fun GeneralGroup(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var cross by remember { mutableStateOf<Boolean?>(null) }
    var wbPrefs by remember { mutableStateOf<JsonObject?>(null) }
    var wbStatus by remember { mutableStateOf<JsonObject?>(null) }
    var companion by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        launch {
            // 跨服续播默认值统一为 false（SPEC §3.11.7）
            val res = runCatching { app.call("account.getCrossServerResume") }.getOrNull()
            cross = (res as? JsonPrimitive)?.content == "true"
        }
        launch {
            wbPrefs = runCatching { app.call("prefs.getWritebackSettings") }.getOrNull().obj()
                ?: args("enabled" to false, "range" to "all", "include_progress" to true)
        }
        launch {
            wbStatus = runCatching { app.call("emby.writebackStatus") }.getOrNull().obj()
        }
        launch { companion = runCatching { app.call("companion.status") }.getOrNull().obj()?.bool("enabled") }
    }
    fun saveWriteback(patch: JsonObject) {
        val cur = wbPrefs ?: args("enabled" to false, "range" to "all", "include_progress" to true)
        wbPrefs = JsonObject(cur + patch)
        scope.launch {
            runCatching { app.call("prefs.setWritebackSettings", args("settings" to patch)) }
                .onSuccess {
                    wbStatus = runCatching { app.call("emby.writebackStatus") }.getOrNull().obj()
                }
                .onFailure {
                    wbPrefs = cur
                    app.report(it)
                }
        }
    }
    Column {
        Group("播放行为")
        cross?.let { on ->
            PanelItem("跨服务器续播", sub = "默认关闭；同一部片在别的服务器上看过，也从那个位置接着播", switch = on, modifier = Modifier.memo("set.cross"), onClick = {
                toggle(scope, app, { cross == true }, { cross = it }) { app.call("account.setCrossServerResume", args("enabled" to it)) }
            })
        } ?: SkelRows(1)
        Group("跨服务器进度回传")
        val wb = wbPrefs
        if (wb == null) SkelRows(2) else {
            val wbOn = wb.bool("enabled")
            val wbRange = wb.str("range")?.takeIf { it in listOf("all", "first", "latest") } ?: "all"
            val wbProg = if (wb.containsKey("include_progress")) wb.bool("include_progress") else true
            PanelItem(
                "启用跨服务器进度回传",
                sub = "停播或标记已看后，异步队列将强匹配记录写回其他 Emby 服务器",
                switch = wbOn,
                modifier = Modifier.memo("set.wb.on"),
                onClick = { saveWriteback(args("enabled" to !wbOn)) },
            )
            if (wbOn) {
                PanelItem(
                    "回传范围",
                    value = WritebackRanges.firstOrNull { it.second == wbRange }?.first ?: wbRange,
                    chevron = true,
                    modifier = Modifier.memo("set.wb.range"),
                    onClick = {
                        overlay.pick("回传范围", WritebackRanges, wbRange) { next ->
                            saveWriteback(args("range" to next))
                        }
                    },
                )
                PanelItem(
                    "包含播放进度",
                    sub = "默认开启；关闭后仅回传「已看完」状态",
                    switch = wbProg,
                    modifier = Modifier.memo("set.wb.prog"),
                    onClick = { saveWriteback(args("include_progress" to !wbProg)) },
                )
            }
            val st = wbStatus
            val pending = st.long("pending") ?: 0L
            val running = st.long("running") ?: 0L
            val okCount = st.long("succeeded_recent") ?: 0L
            val failCount = st.long("failed_recent") ?: 0L
            val lastErr = st.str("last_error")?.takeIf { it.isNotBlank() }
            PanelItem(
                "回传状态与失败重试",
                sub = lastErr ?: "查看异步回传队列、单条失败原因并支持重试或清理",
                value = if (st == null) "查看" else "待 $pending · 败 $failCount · 成 $okCount" + if (running > 0) " · 行 $running" else "",
                chevron = true,
                modifier = Modifier.memo("set.wb.status"),
                onClick = {
                    overlay.open {
                        WritebackStatusPanel(
                            onClose = {
                                overlay.close()
                                scope.launch { wbStatus = runCatching { app.call("emby.writebackStatus") }.getOrNull().obj() }
                            },
                        )
                    }
                },
            )
        }
        Group("手机遥控")
        companion?.let { on ->
            PanelItem("手机扫码遥控", sub = "电视在局域网里开一个小网页,手机浏览器打开就是遥控器", switch = on, modifier = Modifier.memo("set.companion"), onClick = {
                toggle(scope, app, { companion == true }, { companion = it }) { app.call("companion.setEnabled", args("enabled" to it)) }
            })
            if (on) CompanionBlock(140.dp, horizontal = true)
        } ?: SkelRows(1)
        Group("外观")
        AppearanceRows(overlay)
        Group("插件")
        val nav = LocalNav.current
        PanelItem("插件", sub = "启停、从市场安装;重启应用后生效", chevron = true, modifier = Modifier.memo("set.plugins"), onClick = { nav.push(TvRoute.Plugins) })
        PanelItem("扩展组件", sub = "补帧、jar 运行时这类大件,插件用到时才下", chevron = true, modifier = Modifier.memo("set.ext"), onClick = { nav.push(TvRoute.Extensions) })
        /* 插件声明的侧栏入口(contributes.sidebar)。TV 的导航轨是**按下标写死**的一串,
           往里加动态项要整个重排 —— 先放这儿,两下就能到,而不是留在插件详情页里第四层。 */
        val app2 = LocalApp.current
        var entries by remember { mutableStateOf<List<kotlinx.serialization.json.JsonObject>>(emptyList()) }
        LaunchedEffect(Unit) {
            entries = runCatching { app2.call("plugin.sidebar") }.getOrNull().arr().mapNotNull { it.obj() }
                .filter { !it.str("page").isNullOrEmpty() }
        }
        entries.forEach { e ->
            val eid = e.str("id").orEmpty()
            val pluginId = eid.substringBeforeLast(':', eid)
            val page = e.str("page").orEmpty()
            val title = e.str("title")?.takeIf { t -> t.isNotEmpty() } ?: page
            PanelItem(title, sub = "插件页面", chevron = true, modifier = Modifier.memo("set.pe.$pluginId.$page"),
                onClick = { nav.push(TvRoute.PluginPage(pluginId, page, title)) })
        }
    }
}

/**
 * 主题与壁纸(SPEC 11)。**主题重启生效、壁纸即时生效** —— 两条提示不一样,
 * 写反的表现是用户在那儿等一个永远不会当场发生的变化。
 */
@Composable
private fun AppearanceRows(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var themes by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var theme by remember { mutableStateOf("") }
    var walls by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var wall by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        themes = runCatching { app.call("plugin.themes", args("platform" to "android_tv")) }
            .getOrNull().let { it as? JsonArray }?.mapNotNull { e -> e.obj() }.orEmpty()
        theme = runCatching { app.call("plugin.activeTheme", args("platform" to "android_tv")) }
            .getOrNull().obj().str("plugin_id").orEmpty()
        walls = runCatching { app.call("plugin.wallpapers") }
            .getOrNull().let { it as? JsonArray }?.mapNotNull { e -> e.obj() }.orEmpty()
        wall = runCatching { app.call("plugin.activeWallpaper") }.getOrNull().obj().str("id").orEmpty()
    }
    val themeName = themes.firstOrNull { it.str("plugin_id") == theme }.str("name") ?: "官方主题"
    PanelItem("界面主题", value = themeName, sub = "插件主题;换了重启应用后生效", chevron = true,
        modifier = Modifier.memo("set.theme"), onClick = {
            overlay.pick("界面主题", listOf("官方主题" to "") +
                themes.map { (it.str("name") ?: it.str("plugin_id").orEmpty()) to it.str("plugin_id").orEmpty() }, theme) { v ->
                scope.launch {
                    runCatching { app.call("plugin.setActiveTheme", args("id" to v)) }
                        .onSuccess { theme = v; app.toast("重启后生效", ToastKind.Ok) }.onFailure { app.report(it) }
                }
            }
        })
    val wallName = walls.firstOrNull { it.str("plugin_id") == wall }.let { it.str("title") ?: it.str("name") } ?: "无"
    PanelItem("壁纸", value = wallName, sub = "切换立刻生效", chevron = true,
        modifier = Modifier.memo("set.wall"), onClick = {
            overlay.pick("壁纸", listOf("无" to "") +
                walls.map { (it.str("title") ?: it.str("name") ?: "") to it.str("plugin_id").orEmpty() }, wall) { v ->
                scope.launch {
                    runCatching {
                        app.call("plugin.setActiveWallpaper", args("id" to v))
                        if (v.isEmpty()) Wallpaper.set(null)
                        else Wallpaper.set(app.call("plugin.initialWallpaper").obj())
                    }.onSuccess { wall = v }.onFailure { app.report(it) }
                }
            }
        })
    // 模糊 / 压暗只在真有壁纸时才画:没壁纸时它们调了什么都不会变
    if (Wallpaper.content != null) WallpaperLookRows()
}

@Composable
private fun WallpaperLookRows() {
    val ctx = LocalContext.current
    val rows = if (xyz.linplayer.app.ui.plugin.canBlurWallpaper) listOf("壁纸模糊" to true, "壁纸压暗" to false)
    else listOf("壁纸压暗" to false)
    rows.forEach { (label, isBlur) ->
        val v = if (isBlur) UiPrefs.wallBlur.value else UiPrefs.wallDim.value
        PanelItem(label, value = "${(v * 100).toInt()}%", step = true,
            modifier = Modifier.memo("set.wall.$isBlur"), onStep = { d ->
                val next = (v + d * 0.1f).coerceIn(0f, 1f)
                if (isBlur) UiPrefs.setWall(ctx, next, UiPrefs.wallDim.value)
                else UiPrefs.setWall(ctx, UiPrefs.wallBlur.value, next)
            })
    }
}

// ---------------------------------------------------------------- 插件分节

/**
 * 官方设置页里的插件分节(SPEC 6.2)。
 *
 * 这里**不能复用手机那份 SettingRow**:它画的是 LpCell / LpField,在 TV 上
 * 既没有焦点态也拿不到遥控器焦点 —— 看得见按不到的控件比没有更糟。
 * 所以声明式设置项在这里用 TV 自己的 [PanelItem] / [TvTextField] 重画一遍。
 */
@Composable
private fun PluginSections(page: String, overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val data = rememberSettingsSections(page)
    data.sections.forEach { s ->
        Group(s.heading())
        if (s.block.isNotEmpty()) SectionBlock(s, Modifier.fillMaxWidth())
        s.settings.forEach { item ->
            PluginSettingRow(app, scope, overlay, s.pluginId, item, data.valueOf(s, item))
        }
    }
}

/** 一条插件设置项。改完即发,失败回滚 + Toast —— 和这一页所有官方行同一个口径。 */
@Composable
private fun PluginSettingRow(
    app: AppState, scope: CoroutineScope, overlay: Overlay,
    id: String, s: JsonObject, cur: JsonElement?,
) {
    val key = s.str("key") ?: return
    val title = s.str("title")?.takeIf { it.isNotEmpty() } ?: key
    val desc = s.str("description")
    var v by remember(id, key, cur) { mutableStateOf(cur) }
    val fk = "set.plug.$id.$key"
    fun send(nv: Any?, back: JsonElement?) = scope.launch {
        runCatching {
            app.call("plugin.setSetting", JsonObject(mapOf(
                "id" to JsonPrimitive(id), "key" to JsonPrimitive(key), "value" to jsonOf(nv))))
        }.onFailure { v = back; app.report(it) }
    }
    when (s.str("type")) {
        "group" -> Group(title)
        "toggle" -> {
            val on = (v as? JsonPrimitive)?.content == "true"
            PanelItem(title, sub = desc, switch = on, modifier = Modifier.memo(fk), onClick = {
                val back = v
                v = JsonPrimitive(!on)
                send(!on, back)
            })
        }
        "select" -> {
            val opts = s["options"].arr().mapNotNull { it.obj() }
                .map { (it.str("label") ?: it.str("value") ?: "") to (it.str("value") ?: "") }
            val now = (v as? JsonPrimitive)?.content ?: ""
            PanelItem(title, value = opts.firstOrNull { it.second == now }?.first ?: now, sub = desc,
                chevron = true, modifier = Modifier.memo(fk), onClick = {
                    overlay.pick(title, opts, now) { picked ->
                        val back = v
                        v = JsonPrimitive(picked)
                        send(picked, back)
                    }
                })
        }
        "button" -> PanelItem(title, sub = desc, modifier = Modifier.memo(fk), onClick = {
            scope.launch {
                runCatching { app.call("source.runCommand", args("plugin_id" to id, "command" to (s.str("action") ?: ""))) }
                    .onSuccess { app.toast("完成", ToastKind.Ok) }.onFailure { app.report(it) }
            }
        })
        "slider" -> {
            val min = s.dbl("min") ?: 0.0
            val max = s.dbl("max") ?: 100.0
            val step = (s.dbl("step") ?: 1.0).takeIf { it > 0 } ?: 1.0
            val now = (v as? JsonPrimitive)?.content?.toDoubleOrNull() ?: min
            PanelItem(title, value = "%.10g".format(now).trimEnd('0').trimEnd('.'), sub = desc,
                step = true, modifier = Modifier.memo(fk), onStep = { d ->
                    val back = v
                    val nv = (now + d * step).coerceIn(min, max)
                    v = JsonPrimitive(nv)
                    send(nv, back)
                })
        }
        "text", "password", "number" -> {
            var text by remember(v) { mutableStateOf((v as? JsonPrimitive)?.content ?: "") }
            Row(Modifier.padding(horizontal = TvSp.x16, vertical = TvSp.x6), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.width(240.dp)) {
                    TvText(title, tvType.body, TvC.fg2)
                    if (desc != null) TvText(desc, tvType.meta, TvC.fg3, maxLines = 2)
                }
                Spacer(Modifier.width(TvSp.x12))
                TvTextField(text, { text = it }, desc ?: "", width = 200.dp, modifier = Modifier.weight(1f).memo(fk),
                    password = s.str("type") == "password", number = s.str("type") == "number", submitOnBlur = true,
                    onSubmit = { t ->
                        val prev = (v as? JsonPrimitive)?.content ?: ""
                        if (t != prev) send(if (s.str("type") == "number") t.toDoubleOrNull() ?: 0.0 else t, v)
                    })
            }
        }
        // multiselect 这类复杂项不画:画出来点了不生效比没有更糟(和手机端同一条)
        else -> Unit
    }
}
