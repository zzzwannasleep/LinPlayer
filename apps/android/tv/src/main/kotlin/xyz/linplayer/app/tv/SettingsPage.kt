package xyz.linplayer.app.tv

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.Account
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
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.pages.ArnetLevelItem
import xyz.linplayer.app.ui.pages.ArnetStateSnapshot
import xyz.linplayer.app.ui.pages.CF_IP_MODES
import xyz.linplayer.app.ui.pages.CfLineItem
import xyz.linplayer.app.ui.pages.CfSpeedResult
import xyz.linplayer.app.ui.pages.applyProgress
import xyz.linplayer.app.ui.pages.arnetStatusLabel
import xyz.linplayer.app.ui.pages.extractCfValidateHost
import xyz.linplayer.app.ui.pages.formatArnetBytes
import xyz.linplayer.app.ui.pages.loadCfLines
import xyz.linplayer.app.ui.pages.normalizeCfLineKey
import xyz.linplayer.app.ui.pages.parseArnetProgress
import xyz.linplayer.app.ui.pages.parseArnetState
import xyz.linplayer.app.ui.pages.parseCfSpeedResults
import xyz.linplayer.app.tv.kit.DangerButton
import xyz.linplayer.app.tv.kit.LocalStepRequireActivate
import xyz.linplayer.app.tv.kit.PanelGroup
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
import xyz.linplayer.app.tv.mihomo.MihomoManager
import xyz.linplayer.app.ui.plugin.SectionBlock
import xyz.linplayer.app.ui.plugin.heading
import xyz.linplayer.app.ui.plugin.jsonOf
import xyz.linplayer.app.ui.plugin.rememberSettingsSections
import xyz.linplayer.app.ui.plugin.valueOf
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.fmtSize
import xyz.linplayer.app.ui.pages.jsonArrayOf
import xyz.linplayer.app.ui.player.DanmakuStyle
import xyz.linplayer.app.ui.player.SubStyle

private val Cats = listOf("通用", "播放", "跳过片头片尾", "字幕与音轨", "弹幕", "网络", "Mihomo", "刮削与 AI", "同步", "WebDAV 云同步", "存储", "关于")
private const val CAT_MIHOMO = 6

/** 语言 17 项【继承旧 TV】。核心层收 Emby 的三字母码;「自动」传 **null**,不许传空串。 */
private val Langs = listOf(
    "自动" to null, "中文" to "chi", "粤语" to "yue", "日语" to "jpn", "英语" to "eng", "韩语" to "kor", "法语" to "fre",
    "德语" to "ger", "西班牙语" to "spa", "葡萄牙语" to "por", "意大利语" to "ita", "俄语" to "rus", "泰语" to "tha",
    "越南语" to "vie", "印尼语" to "ind", "阿拉伯语" to "ara", "印地语" to "hin",
)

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
private fun Group(title: String) {
    TvText(title, tvType.meta, TvC.fg3, Modifier.padding(top = TvSp.x12, bottom = TvSp.x6))
}

@Composable
private fun SkelRows(n: Int = 3) {
    Column { repeat(n) { Skel(Modifier.fillMaxWidth().height(tvType.rowH).padding(vertical = TvSp.x2)) } }
}

/** 开关行:**整行一个焦点**,OK 直接切换;失败回滚 + Toast。 */
private fun toggle(scope: CoroutineScope, app: AppState, get: () -> Boolean, set: (Boolean) -> Unit, send: suspend (Boolean) -> Unit) {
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

// ---------------------------------------------------------------- 播放

@Composable
private fun PlaybackGroup(overlay: Overlay) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var prefs by remember { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(Unit) {
        prefs = runCatching { app.call("player.getPlaybackPrefs") }.getOrNull().obj()
    }
    suspend fun send(key: String, v: Any) {
        prefs = app.call("player.setPlaybackPrefs", args(key to v)).obj()?.let { p ->
            JsonObject((prefs ?: JsonObject(emptyMap())) + (key to (p[key] ?: JsonPrimitive(v.toString()))))
        } ?: prefs
    }
    fun flip(key: String, on: Boolean, value: (Boolean) -> Any = { it }) {
        val old = prefs
        prefs = JsonObject((prefs ?: JsonObject(emptyMap())) + (key to JsonPrimitive(value(!on).toString()).let {
            if (value(!on) is Boolean) JsonPrimitive(!on) else it
        }))
        scope.launch { runCatching { app.call("player.setPlaybackPrefs", args(key to value(!on))) }.onFailure { prefs = old; app.report(it) } }
    }
    val p = prefs
    Column {
        if (p == null) { SkelRows(6); return@Column }
        Group("解码")
        val hw = p.str("hwdec") != "no"
        PanelItem("硬件解码", sub = "关掉后走软解,弱一点的盒子会卡", switch = hw, modifier = Modifier.memo("set.hwdec"),
            onClick = { flip("hwdec", hw) { if (it) "auto-safe" else "no" } })
        val dv = p.bool("dolby_auto_sw")
        PanelItem("杜比视界自动软解", switch = dv, modifier = Modifier.memo("set.dv"), onClick = { flip("dolby_auto_sw", dv) })
        Group("播放")
        val speed = p.dbl("default_speed") ?: 1.0
        PanelItem("默认倍速", value = "${speed}x", chevron = true, modifier = Modifier.memo("set.speed"), onClick = {
            overlay.pick("默认倍速", listOf(0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0).map { "${it}x" to it }, speed) { v ->
                scope.launch { runCatching { send("default_speed", v) }.onFailure { app.report(it) } }
            }
        })
        PanelItem("默认播放内核", value = if (UiPrefs.engine.value == "exo") "ExoPlayer" else "mpv", chevron = true, modifier = Modifier.memo("set.engine"), onClick = {
            overlay.pick("默认播放内核", listOf("mpv" to "mpv", "ExoPlayer" to "exo"), UiPrefs.engine.value) { UiPrefs.setEngine(ctx, it) }
        })
        val steps = listOf(5, 10, 15, 30)
        PanelItem("快进步长", value = "${UiPrefs.tvSeekStep.value} 秒", step = true, modifier = Modifier.memo("set.step"), onStep = { d ->
            val i = (steps.indexOf(UiPrefs.tvSeekStep.value).coerceAtLeast(0) + d).coerceIn(0, steps.lastIndex)
            UiPrefs.setTv(ctx, "tv_seek_step", steps[i])
        })
        PanelItem("长按倍速", value = "${UiPrefs.tvHoldSpeed.value}x", chevron = true, modifier = Modifier.memo("set.hold"), onClick = {
            overlay.pick("长按倍速", listOf(2.0, 3.0, 4.0).map { "${it}x" to it }, UiPrefs.tvHoldSpeed.value) { UiPrefs.setTv(ctx, "tv_hold_speed", it) }
        })
        PanelItem("自动播放下一集", sub = "关掉之后播完只出下一集卡,不倒计时", switch = UiPrefs.tvAutoNext.value, modifier = Modifier.memo("set.autonext"),
            onClick = { UiPrefs.setTv(ctx, "tv_auto_next", !UiPrefs.tvAutoNext.value) })
        ArnetSettingsGroup(overlay)
    }
}

@Composable
private fun ArnetSettingsGroup(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var state by remember { mutableStateOf<ArnetStateSnapshot?>(null) }
    var advancedExpanded by remember { mutableStateOf(false) }

    suspend fun reload() {
        val raw = runCatching { app.call("player.arnetState") }.getOrNull().obj()
        parseArnetState(raw)?.let { state = it }
    }

    LaunchedEffect(Unit) {
        reload()
    }

    LaunchedEffect(Unit) {
        app.core.events.collect { ev ->
            if (ev.name != "player.arnetProgress") return@collect
            val progress = parseArnetProgress(ev.data.obj()) ?: return@collect
            state = state?.applyProgress(progress)
            when (progress.stage) {
                "ready" -> {
                    val label = state?.levels?.firstOrNull { it.id == progress.level }?.name ?: progress.level
                    app.toast("$label 已就绪", ToastKind.Ok)
                    reload()
                }
                "failed" -> {
                    if (progress.message.isNotBlank()) app.toast(progress.message, ToastKind.Error)
                    reload()
                }
            }
        }
    }

    val snap = state ?: return
    if (snap.levels.isEmpty()) return

    fun prepare(levelId: String) {
        scope.launch {
            runCatching { app.call("player.arnetPrepare", args("level" to levelId)) }
                .onSuccess {
                    state = state?.copy(
                        busy = true,
                        levels = state?.levels.orEmpty().map {
                            if (it.id == levelId && !it.isReady) {
                                it.copy(status = "downloading", error = "", progressMessage = "准备下载…")
                            } else it
                        },
                    )
                }
                .onFailure { app.report(it) }
        }
    }

    fun selectLevel(levelId: String) {
        scope.launch {
            runCatching {
                val r = app.call("player.setShaderLevel", args("level" to levelId)).obj()
                if (r.bool("reverted")) app.toast(r.str("note") ?: "这档在这台机器上跑不起来", ToastKind.Error)
                else app.toast(if (levelId == "off") "已关闭默认超分" else "已设为默认超分", ToastKind.Ok)
            }.onFailure { app.report(it) }
            reload()
        }
    }

    fun removeLevel(levelId: String) {
        scope.launch {
            runCatching { app.call("player.arnetRemove", args("level" to levelId)) }
                .onSuccess { app.toast("已删除本地超分模型", ToastKind.Ok) }
                .onFailure { app.report(it) }
            reload()
        }
    }

    fun onLevelClick(item: ArnetLevelItem) {
        when {
            item.isBusy -> {
                if (item.progressMessage.isNotBlank()) app.toast(item.progressMessage)
            }
            item.isReady -> {
                overlay.open {
                    TvSidePanel(item.name, { overlay.close() }) {
                        if (item.selected) {
                            PanelItem(
                                "取消默认（切回关闭）",
                                sub = "保留本地模型，播放页画质面板仍可随时开启",
                                focused = true,
                                onClick = { overlay.close(); selectLevel("off") },
                            )
                        } else {
                            PanelItem(
                                "设为默认",
                                sub = "仅对 mpv 内核有效，起播自动启用",
                                focused = true,
                                onClick = { overlay.close(); selectLevel(item.id) },
                            )
                        }
                        PanelItem(
                            "删除模型",
                            sub = "清理本地着色器与就绪标记",
                            danger = true,
                            onClick = { overlay.close(); removeLevel(item.id) },
                        )
                    }
                }
            }
            !snap.busy -> prepare(item.id)
            else -> app.toast("已有超分模型正在准备中")
        }
    }

    @Composable
    fun LevelRow(item: ArnetLevelItem) {
        val sizeText = formatArnetBytes(item.bytes)
        val sub = when {
            item.isBusy && item.progressMessage.isNotBlank() -> item.progressMessage
            item.isFailed && item.error.isNotBlank() -> "失败：${item.error}"
            else -> listOf(item.subtitle, sizeText).filter { it.isNotBlank() }.joinToString(" · ")
        }
        val value = when {
            item.status == "not_installed" -> "下载并准备"
            item.isFailed -> "失败 · 重试"
            else -> arnetStatusLabel(item)
        }
        PanelItem(
            label = item.name,
            sub = sub.ifBlank { null },
            value = value,
            selected = item.selected,
            check = false,
            chevron = item.isReady,
            enabled = !snap.busy || item.isBusy,
            modifier = Modifier.memo("set.arnet.${item.id}"),
            onClick = { onLevelClick(item) },
        )
    }

    Group("ARNet 轻量超分")
    snap.defaultLevels.forEach { LevelRow(it) }
    if (snap.advancedLevels.isNotEmpty()) {
        PanelItem(
            label = "高级设置 · 老番线条修复",
            sub = "面向 480p/720p 或线条模糊老番（Anime4K 已内置于播放页）",
            value = if (advancedExpanded) "收起" else "展开",
            chevron = true,
            modifier = Modifier.memo("set.arnet.adv"),
            onClick = { advancedExpanded = !advancedExpanded },
        )
        if (advancedExpanded) {
            snap.advancedLevels.forEach { LevelRow(it) }
        }
    }
}

@Composable
private fun SkipGroup() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var prefs by remember { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(Unit) { prefs = runCatching { app.call("player.getPlaybackPrefs") }.getOrNull().obj() }
    val p = prefs
    Column {
        if (p == null) { SkelRows(4); return@Column }
        Group("跳过片头片尾")
        listOf(
            Triple("skip_intro", "跳过片头", null), Triple("skip_outro", "跳过片尾", null),
            Triple("skip_auto", "到点自动跳过", "开着就不出按钮,直接跳"),
            Triple("skip_use_online", "服务端没有章节时联网查询", null),
        ).forEach { (k, label, sub) ->
            val on = p.bool(k)
            PanelItem(label, sub = sub, switch = on, modifier = Modifier.memo("set.$k"), onClick = {
                val old = prefs
                prefs = JsonObject(p + (k to JsonPrimitive(!on)))
                scope.launch { runCatching { app.call("player.setPlaybackPrefs", args(k to !on)) }.onFailure { prefs = old; app.report(it) } }
            })
        }
    }
}

// ---------------------------------------------------------------- 字幕与音轨

@Composable
private fun SubAudioGroup(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var prefs by remember { mutableStateOf<JsonObject?>(null) }
    LaunchedEffect(Unit) {
        prefs = runCatching { app.call("prefs.getPrefs") }.getOrNull().obj()
        if (!SubStyle.loaded.value) SubStyle.load(app)
    }
    val p = prefs
    fun save(key: String, v: JsonElement) {
        val old = prefs
        prefs = JsonObject((prefs ?: JsonObject(emptyMap())) + (key to v))
        scope.launch { runCatching { app.call("prefs.setPrefs", JsonObject(mapOf(key to v))) }.onFailure { prefs = old; app.report(it) } }
    }
    Column {
        if (p == null) { SkelRows(5); return@Column }
        Group("默认")
        val subOn = p.bool("sub_enabled")
        PanelItem("默认开启字幕", switch = subOn, modifier = Modifier.memo("set.subon"), onClick = { save("sub_enabled", JsonPrimitive(!subOn)) })
        listOf("sub_lang" to "字幕语言", "audio_lang" to "音轨语言").forEach { (k, label) ->
            val cur = p.str(k)?.takeIf { it.isNotBlank() }
            PanelItem(label, value = Langs.firstOrNull { it.second == cur }?.first ?: cur ?: "自动", chevron = true, modifier = Modifier.memo("set.$k"), onClick = {
                overlay.pick(label, Langs, cur) { v -> save(k, v?.let { JsonPrimitive(it) } ?: JsonNull) }
            })
        }
        Group("样式")
        PanelItem("字幕字号", value = "%.1fx".format(SubStyle.scale.doubleValue), step = true, modifier = Modifier.memo("set.subscale"), onStep = { d ->
            scope.launch { SubStyle.set(app, "scale", SubStyle.stepScale(SubStyle.scale.doubleValue, d > 0)) }
        })
        PanelItem("字幕位置", value = SubStyle.position.intValue.toString(), step = true, modifier = Modifier.memo("set.subpos"), onStep = { d ->
            scope.launch { SubStyle.set(app, "position", SubStyle.stepPos(SubStyle.position.intValue, d > 0)) }
        })
        PanelItem("字幕描边", value = "%.1f".format(SubStyle.border.doubleValue), step = true, modifier = Modifier.memo("set.subborder"), onStep = { d ->
            scope.launch { SubStyle.set(app, "border_size", SubStyle.stepBorder(SubStyle.border.doubleValue, d > 0)) }
        })
        PanelItem("字幕粗体", switch = SubStyle.bold.value, modifier = Modifier.memo("set.subbold"), onClick = {
            scope.launch { SubStyle.set(app, "bold", !SubStyle.bold.value) }
        })
        PanelItem("字号跟窗口缩放", switch = SubStyle.scaleByWindow.value, modifier = Modifier.memo("set.subwin"), onClick = {
            scope.launch { SubStyle.set(app, "scale_by_window", !SubStyle.scaleByWindow.value) }
        })
    }
}

// ---------------------------------------------------------------- 弹幕

@Composable
private fun DanmakuGroup(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var words by remember { mutableStateOf<Pair<List<String>, List<String>>?>(null) }
    var sources by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var officialOn by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        DanmakuStyle.load(app)
        launch {
            val b = runCatching { app.call("danmaku.getBlockwords") }.getOrNull().obj()
            words = b.strList("words") to b.strList("users")
        }
        launch { sources = runCatching { app.call("danmaku.getDanmakuConfig") }.getOrNull().arr().mapNotNull { it.obj() } }
        launch { officialOn = runCatching { app.call("danmaku.getOfficialDanmaku") }.getOrNull().obj().bool("enabled") }
    }
    Column {
        if (!DanmakuStyle.loaded.value) { SkelRows(5); return@Column }
        Group("弹幕源")
        val totalSrc = sources.size + if (officialOn) 1 else 0
        PanelItem("弹幕源管理", sub = if (officialOn) "含官方弹幕源 · 可添加自定义或 UHD 弹幕 API" else "添加自定义弹幕 API（UHD 账号登录后自动同步）",
            value = if (totalSrc > 0) "$totalSrc 个" else "未配置", chevron = true, modifier = Modifier.memo("set.dmsources"), onClick = {
                overlay.open { DanmakuSourcesPanel(sources, officialOn, { overlay.close() }) { sources = it } }
            })
        Group("显示")
        PanelItem("默认显示弹幕", switch = DanmakuStyle.enabled.value, modifier = Modifier.memo("set.dm"), onClick = {
            toggle(scope, app, { DanmakuStyle.enabled.value }, { DanmakuStyle.enabled.value = it }) {
                app.call("player.setDanmakuEnabled", args("enabled" to it))
            }
        })
        PanelItem("显示区域", value = DanmakuStyle.areaLabel(DanmakuStyle.area.doubleValue), chevron = true, modifier = Modifier.memo("set.dmarea"), onClick = {
            overlay.pick("显示区域", listOf("四分之一屏" to 0.25, "半屏" to 0.5, "全屏" to 1.0), DanmakuStyle.area.doubleValue) { v ->
                scope.launch { DanmakuStyle.set(app, "area", v) }
            }
        })
        PanelItem("字号", value = "%.1fx".format(DanmakuStyle.scale.doubleValue), step = true, modifier = Modifier.memo("set.dmscale"), onStep = { d ->
            scope.launch { DanmakuStyle.set(app, "scale", DanmakuStyle.step(DanmakuStyle.scale.doubleValue, d > 0, 0.1, 0.1, 3.0)) }
        })
        PanelItem("不透明度", value = "%.0f%%".format(DanmakuStyle.opacity.doubleValue * 100), step = true, modifier = Modifier.memo("set.dmop"), onStep = { d ->
            scope.launch { DanmakuStyle.set(app, "opacity", DanmakuStyle.step(DanmakuStyle.opacity.doubleValue, d > 0, 0.1, 0.1, 1.0)) }
        })
        PanelItem("速度", value = "%.1fx".format(DanmakuStyle.speed.doubleValue), step = true, modifier = Modifier.memo("set.dmspeed"), onStep = { d ->
            scope.launch { DanmakuStyle.set(app, "speed", DanmakuStyle.step(DanmakuStyle.speed.doubleValue, d > 0, 0.1, 0.1, 3.0)) }
        })
        PanelItem("置顶行数", value = DanmakuStyle.topLines.intValue.toString(), step = true, modifier = Modifier.memo("set.dmtop"), onStep = { d ->
            scope.launch { DanmakuStyle.set(app, "top_lines", (DanmakuStyle.topLines.intValue + d).coerceIn(0, 20)) }
        })
        PanelItem("置底行数", value = DanmakuStyle.bottomLines.intValue.toString(), step = true, modifier = Modifier.memo("set.dmbot"), onStep = { d ->
            scope.launch { DanmakuStyle.set(app, "bottom_lines", (DanmakuStyle.bottomLines.intValue + d).coerceIn(0, 20)) }
        })
        PanelItem("合并重复弹幕", switch = DanmakuStyle.merge.value, modifier = Modifier.memo("set.dmmerge"), onClick = {
            scope.launch { DanmakuStyle.set(app, "merge", !DanmakuStyle.merge.value) }
        })
        PanelItem("粗体弹幕", switch = DanmakuStyle.bold.value, modifier = Modifier.memo("set.dmbold"), onClick = {
            scope.launch { DanmakuStyle.set(app, "bold", !DanmakuStyle.bold.value) }
        })
        PanelItem("进度条热力图", switch = DanmakuStyle.heatmap.value, modifier = Modifier.memo("set.dmheat"), onClick = {
            scope.launch { DanmakuStyle.set(app, "heatmap", !DanmakuStyle.heatmap.value) }
        })
        Group("屏蔽")
        val w = words
        if (w == null) SkelRows(1) else PanelItem("屏蔽词", value = "${w.first.size} 条", chevron = true, modifier = Modifier.memo("set.blockwords"), onClick = {
            overlay.open { BlockwordsPanel(w, { overlay.close() }) { words = it } }
        })
    }
}

@Composable
private fun BoxScope.DanmakuSourcesPanel(
    init: List<JsonObject>, officialOn: Boolean, onClose: () -> Unit, onSaved: (List<JsonObject>) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf(init) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("https://") }
    fun save(next: List<JsonObject>) {
        val old = list
        list = next
        scope.launch {
            runCatching { app.call("danmaku.setDanmakuConfig", JsonObject(mapOf("sources" to JsonArray(next)))) }
                .onSuccess {
                    val fresh = runCatching { app.call("danmaku.getDanmakuConfig") }.getOrNull().arr().mapNotNull { it.obj() }
                    list = fresh; onSaved(fresh)
                }
                .onFailure { list = old; app.report(it) }
        }
    }
    TvSidePanel("弹幕源", onClose) {
        if (officialOn) PanelItem("弹弹Play(官方)", sub = "内置官方源", enabled = false)
        if (list.isEmpty() && !officialOn) PanelItem("还没有弹幕源", enabled = false)
        list.forEachIndexed { idx, s ->
            val n = s.str("name")?.takeIf { it.isNotBlank() } ?: "弹幕源 ${idx + 1}"
            val u = s.str("api_url") ?: ""
            PanelItem(n, sub = "$u · 长按删除", focused = idx == 0, onLongClick = { save(list.filterIndexed { i, _ -> i != idx }) })
        }
        PanelGroup("添加")
        Box(Modifier.padding(horizontal = TvSp.x6)) { TvTextField(name, { name = it }, "名称(可选)", 218.dp) }
        Spacer(Modifier.height(TvSp.x6))
        Box(Modifier.padding(horizontal = TvSp.x6)) { TvTextField(url, { url = it }, "https://弹幕API地址", 218.dp) }
        PanelItem("添加", focused = list.isEmpty(), onClick = {
            val u = url.trim()
            if (!u.startsWith("http")) { app.toast("地址需以 http:// 或 https:// 开头", ToastKind.Error); return@PanelItem }
            val entry = JsonObject(mapOf(
                "id" to JsonPrimitive("tv-${System.currentTimeMillis()}"),
                "name" to JsonPrimitive(name.trim().ifBlank { "自定义源" }),
                "api_url" to JsonPrimitive(u),
            ))
            save(list + entry)
            name = ""; url = "https://"
        })
    }
}

/** 屏蔽词:列表 + 新增输入框,单条长按删除。长文本在手机遥控页上更好填(§9.2)。 */
@Composable
private fun BoxScope.BlockwordsPanel(init: Pair<List<String>, List<String>>, onClose: () -> Unit, onSaved: (Pair<List<String>, List<String>>) -> Unit) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf(init.first) }
    var draft by remember { mutableStateOf("") }
    fun save(next: List<String>) {
        val old = list
        list = next
        scope.launch {
            runCatching {
                app.call("danmaku.setBlockwords", JsonObject(mapOf("words" to jsonArrayOf(next), "users" to jsonArrayOf(init.second))))
            }.onSuccess { onSaved(next to init.second) }.onFailure { list = old; app.report(it) }
        }
    }
    TvSidePanel("屏蔽词", onClose) {
        Box(Modifier.padding(horizontal = TvSp.x6)) {
            TvTextField(draft, { draft = it }, "新增一个屏蔽词", 218.dp, onSubmit = { v ->
                if (v.isNotBlank() && v.trim() !in list) { save(list + v.trim()); draft = "" }
            })
        }
        PanelItem("添加", focused = list.isEmpty(), onClick = { if (draft.isNotBlank()) { save((list + draft.trim()).distinct()); draft = "" } })
        if (list.isEmpty()) PanelItem("还没有屏蔽词", enabled = false)
        list.forEachIndexed { idx, word -> PanelItem(word, sub = "长按删除", focused = idx == 0, onLongClick = { save(list - word) }) }
    }
}

// ---------------------------------------------------------------- 网络

private val ProxyTypes = listOf(
    "不使用" to "none",
    "Mihomo 内核" to "mihomo",
    "HTTP" to "http",
    "HTTPS" to "https",
    "SOCKS5" to "socks5",
    "SOCKS4" to "socks4",
)

@Composable
private fun NetworkGroup(overlay: Overlay, onOpenMihomo: () -> Unit) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mihomo by MihomoManager.state.collectAsStateWithLifecycle()
    var proxy by remember { mutableStateOf<JsonObject?>(null) }
    var prefetch by remember { mutableStateOf<JsonObject?>(null) }
    var preload by remember { mutableStateOf<JsonObject?>(null) }
    var accounts by remember { mutableStateOf<List<Account>>(emptyList()) }
    LaunchedEffect(Unit) {
        MihomoManager.init(ctx)
        launch { proxy = runCatching { app.call("prefs.getProxy") }.getOrNull().obj() }
        launch { prefetch = runCatching { app.call("prefs.getPrefetchSettings") }.getOrNull().obj() }
        launch { preload = runCatching { app.call("prefs.getPreloadSettings") }.getOrNull().obj() }
        launch { accounts = Account.list(runCatching { app.call("account.listAccounts") }.getOrNull()).filter { (it.kind ?: "emby") == "emby" } }
    }
    fun saveProxy(next: JsonObject) {
        val old = proxy
        proxy = next
        scope.launch { runCatching { app.call("prefs.setProxy", JsonObject(mapOf("config" to next))) }.onFailure { proxy = old; app.report(it) } }
    }
    Column {
        Group("代理")
        val px = proxy
        if (px == null) SkelRows(2) else {
            val rawType = px.str("type") ?: "none"
            val effectiveType = if (mihomo.config.enabled) "mihomo" else rawType
            PanelItem(
                "代理类型",
                value = ProxyTypes.firstOrNull { it.second == effectiveType }?.first ?: effectiveType,
                chevron = true,
                modifier = Modifier.memo("set.pxtype"),
                onClick = {
                    overlay.pick("代理类型", ProxyTypes, effectiveType) { v ->
                        if (v == "mihomo") {
                            if (mihomo.config.subscriptions.isEmpty()) {
                                app.toast("请先在 Mihomo 设置中添加订阅", ToastKind.Info)
                                onOpenMihomo()
                            } else {
                                scope.launch {
                                    MihomoManager.setEnabled(true, app)
                                        .onSuccess {
                                            proxy = runCatching { app.call("prefs.getProxy") }.getOrNull().obj()
                                            app.toast("已启用 Mihomo 内核代理", ToastKind.Ok)
                                        }
                                        .onFailure { app.toast(it.message ?: "启动 Mihomo 失败", ToastKind.Error) }
                                }
                            }
                        } else {
                            scope.launch {
                                if (mihomo.config.enabled) {
                                    MihomoManager.setEnabled(false, app)
                                }
                                saveProxy(JsonObject(px + ("type" to JsonPrimitive(v))))
                            }
                        }
                    }
                },
            )
            if (effectiveType == "mihomo") {
                val primary = mihomo.primaryGroup
                PanelItem(
                    "Mihomo 内核状态",
                    sub = if (mihomo.running) "127.0.0.1:${mihomo.config.mixedPort} · ${mihomoModeLabel(mihomo.config.mode)}"
                    else (mihomo.lastError ?: "正在准备内核…"),
                    value = primary?.now ?: if (mihomo.running) "运行中" else "未就绪",
                    enabled = false,
                )
                PanelItem(
                    "管理 Mihomo 订阅与节点",
                    sub = "前往独立 Mihomo 设置页添加订阅、测速与切换节点",
                    chevron = true,
                    modifier = Modifier.memo("set.pxmihomo"),
                    onClick = onOpenMihomo,
                )
            } else if (rawType != "none") {
                // 代理类型为「不使用」时本组其余项隐藏
                ProxyField("服务器地址", px.str("host") ?: "", "set.pxhost") { saveProxy(JsonObject(px + ("host" to JsonPrimitive(it.trim())))) }
                ProxyField("端口", px.long("port")?.takeIf { it > 0 }?.toString() ?: "", "set.pxport", number = true) {
                    it.trim().toIntOrNull()?.let { n -> saveProxy(JsonObject(px + ("port" to JsonPrimitive(n)))) }
                }
                ProxyField("用户名", px.str("username") ?: "", "set.pxuser") { saveProxy(JsonObject(px + ("username" to JsonPrimitive(it)))) }
                ProxyField("密码", px.str("password") ?: "", "set.pxpass", password = true) { saveProxy(JsonObject(px + ("password" to JsonPrimitive(it)))) }
                val media = px.bool("proxy_media")
                PanelItem("播放流也走代理", switch = media, modifier = Modifier.memo("set.pxmedia"),
                    onClick = { saveProxy(JsonObject(px + ("proxy_media" to JsonPrimitive(!media)))) })
            }
        }
        CfOptimizeSection(overlay)
        Group("多线程加载")
        val pf = prefetch
        if (pf == null) SkelRows(1) else {
            val on = pf.strList("servers")
            if (accounts.isEmpty()) PanelItem("还没有 Emby 服务器", enabled = false)
            accounts.forEach { a ->
                val enabled = a.id in on
                PanelItem(a.name, sub = "多线程预取这台服务器的播放流", switch = enabled, modifier = Modifier.memo("set.pf.${a.id}"), onClick = {
                    val next = if (enabled) on - a.id else on + a.id
                    val old = prefetch
                    prefetch = JsonObject(pf + ("servers" to jsonArrayOf(next)))
                    scope.launch {
                        runCatching { app.call("prefs.setPrefetchSettings", args("servers" to jsonArrayOf(next))) }
                            .onFailure { prefetch = old; app.report(it) }
                    }
                })
            }
        }
        Group("预加载")
        val pl = preload
        if (pl == null) SkelRows(2) else {
            val on = pl.bool("enabled")
            PanelItem("预加载", sub = "进详情页就先把片头拉下来,起播更快", switch = on, modifier = Modifier.memo("set.preload"), onClick = {
                val old = preload
                preload = JsonObject(pl + ("enabled" to JsonPrimitive(!on)))
                scope.launch { runCatching { app.call("prefs.setPreloadSettings", args("enabled" to !on)) }.onFailure { preload = old; app.report(it) } }
            })
            if (on) {
                val sizes = listOf(8L, 16L, 32L, 64L, 128L)
                val cur = pl.long("head_mb") ?: 16L
                PanelItem("头部大小", value = "$cur MB", step = true, modifier = Modifier.memo("set.preloadmb"), onStep = { d ->
                    val next = sizes[(sizes.indexOfFirst { it >= cur }.coerceAtLeast(0) + d).coerceIn(0, sizes.lastIndex)]
                    val old = preload
                    preload = JsonObject(pl + ("head_mb" to JsonPrimitive(next)))
                    scope.launch { runCatching { app.call("prefs.setPreloadSettings", args("head_mb" to next)) }.onFailure { preload = old; app.report(it) } }
                })
            }
        }
    }
}

/** 文本行:右侧一个 200dp 输入框(族 E),提交时机 = 完成键或失焦 —— 每字一次 setProxy 会把半截主机名落盘。 */
@Composable
private fun ProxyField(label: String, value: String, key: String, number: Boolean = false, password: Boolean = false, onSubmit: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    Row(Modifier.fillMaxWidth().height(tvType.rowH).padding(horizontal = TvSp.x16), verticalAlignment = Alignment.CenterVertically) {
        TvText(label, tvType.body, TvC.fg2, Modifier.weight(1f))
        TvTextField(text, { text = it }, "", 200.dp, Modifier.memo(key), number = number, password = password,
            submitOnBlur = true, onSubmit = { if (it != value) onSubmit(it) })
    }
}

/** CF 优选（按全部线路独立优选，对标 PC 端，适配遥控器焦点操作）。 */
@Composable
private fun CfOptimizeSection(overlay: Overlay) {
    val app = LocalApp.current
    val mem = LocalFocusMemory.current
    val scope = rememberCoroutineScope()

    var lines by remember { mutableStateOf<List<CfLineItem>?>(null) }
    var selectedLineUrl by remember { mutableStateOf("") }
    var ipMode by remember { mutableStateOf("auto") }
    var testing by remember { mutableStateOf(false) }
    var enabling by remember { mutableStateOf(false) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var statusText by remember { mutableStateOf("选择目标线路后开始三阶段直连测速，再按确认启用优选 IP") }
    var results by remember { mutableStateOf<List<CfSpeedResult>>(emptyList()) }

    suspend fun refreshLines(updateIdleStatus: Boolean = true) {
        val next = loadCfLines(app)
        lines = next
        val curKey = normalizeCfLineKey(selectedLineUrl)
        if (curKey.isEmpty() || next.none { normalizeCfLineKey(it.lineUrl) == curKey }) {
            selectedLineUrl = next.firstOrNull { it.active }?.lineUrl
                ?: next.firstOrNull()?.lineUrl
                ?: ""
        }
        if (updateIdleStatus && !testing) {
            val activeCnt = next.count { it.enabled }
            statusText = if (activeCnt == 0) {
                "未启用优选反代 · 选择线路后按确认开始测速"
            } else {
                "已为 $activeCnt 条线路启用 CF 优选反代"
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshLines(updateIdleStatus = true)
    }

    DisposableEffect(Unit) {
        onDispose {
            testJob?.cancel()
        }
    }

    val allLines = lines
    val selectedLine = allLines?.firstOrNull {
        normalizeCfLineKey(it.lineUrl) == normalizeCfLineKey(selectedLineUrl)
    }

    fun startSpeedTest() {
        val target = selectedLine?.lineUrl.orEmpty().trim()
        if (target.isEmpty()) {
            app.toast("请先选择要加速的目标线路", ToastKind.Error)
            return
        }
        testJob?.cancel()
        testing = true
        val host = extractCfValidateHost(target)
        statusText = if (host.isEmpty()) {
            "正在三阶段直连测速 Cloudflare 节点（绕过代理）..."
        } else {
            "正在针对 $host 三阶段直连优选测速（绕过代理）..."
        }
        testJob = scope.launch {
            try {
                val reqPairs = buildList<Pair<String, Any>> {
                    if (host.isNotEmpty()) add("validate_host" to host)
                    add("ip_mode" to ipMode)
                }
                val res = app.call("prefs.cfSpeedTest", args(*reqPairs.toTypedArray()))
                val rows = parseCfSpeedResults(res, limit = 8)
                results = rows
                val best = rows.firstOrNull()
                statusText = if (best != null) {
                    "测速完成（${rows.size} 个节点）：最优 ${best.ip}（${best.speedText} · ${best.latencyMs}ms）"
                } else {
                    "未找到可用节点，请检查网络后重试"
                }
            } catch (_: CancellationException) {
                statusText = "已取消测速"
            } catch (e: Throwable) {
                statusText = e.message?.takeIf { it.isNotBlank() } ?: "测速失败"
                app.report(e)
            } finally {
                testing = false
                testJob = null
            }
        }
    }

    fun enableIp(lineUrl: String, ip: String) {
        val target = lineUrl.trim()
        if (target.isEmpty() || enabling) return
        enabling = true
        scope.launch {
            try {
                runCatching {
                    app.call("prefs.cfProxyEnable", args("line_url" to target, "ip" to ip))
                }.onSuccess { res ->
                    val localUrl = res.obj().str("local").orEmpty()
                    app.toast(
                        if (localUrl.isEmpty()) "已为所选线路启用优选 IP $ip"
                        else "已启用优选 IP $ip（本地出口 $localUrl）",
                        ToastKind.Ok,
                    )
                    app.refreshSession()
                    refreshLines(updateIdleStatus = false)
                }.onFailure { app.report(it) }
            } finally {
                enabling = false
            }
        }
    }

    fun disableLine(lineUrl: String) {
        val target = lineUrl.trim()
        if (target.isEmpty()) return
        scope.launch {
            runCatching {
                app.call("prefs.cfProxyDisable", args("line_url" to target))
            }.onSuccess {
                app.toast("已停用该线路的 CF 优选反代", ToastKind.Ok)
                app.refreshSession()
                refreshLines(updateIdleStatus = true)
                // 当前停用项即将从树上移除，主动把焦点交回测速按钮
                mem.restore("set.cf.test")
            }.onFailure { app.report(it) }
        }
    }

    Group("CF 优选")
    when {
        allLines == null -> SkelRows(2)
        allLines.isEmpty() -> PanelItem("暂无可用线路", sub = "请先添加 Emby 服务器", enabled = false)
        else -> {
            val cur = selectedLine ?: allLines.first()
            val lineSub = if (cur.enabled) {
                "已优选 ${cur.pinnedIp} · ${cur.lineUrl}"
            } else {
                cur.lineUrl
            }
            PanelItem(
                "目标线路",
                value = cur.displayName,
                sub = if (testing) "测速中，请先取消测速再切换线路" else lineSub,
                chevron = true,
                modifier = Modifier.memo("set.cf.line"),
                onClick = {
                    if (testing) {
                        app.toast("测速进行中，请先取消测速再切换线路", ToastKind.Info)
                        return@PanelItem
                    }
                    val opts = allLines.map { item ->
                        val suffix = buildString {
                            if (item.active) append(" · 当前")
                            if (item.enabled) append(" · 已优选 ${item.pinnedIp}")
                        }
                        "${item.displayName}$suffix" to item.lineUrl
                    }
                    overlay.pick("选择目标线路", opts, cur.lineUrl) { chosen ->
                        if (normalizeCfLineKey(chosen) != normalizeCfLineKey(selectedLineUrl)) {
                            selectedLineUrl = chosen
                            results = emptyList()
                        }
                    }
                },
            )
            PanelItem(
                "IP 协议",
                value = CF_IP_MODES.firstOrNull { it.second == ipMode }?.first ?: ipMode,
                sub = if (testing) "测速中不可切换" else null,
                chevron = true,
                modifier = Modifier.memo("set.cf.ipmode"),
                onClick = {
                    if (testing) {
                        app.toast("测速进行中，暂不可切换 IP 协议", ToastKind.Info)
                    } else {
                        overlay.pick("IP 协议", CF_IP_MODES, ipMode) { ipMode = it }
                    }
                },
            )
            PanelItem(
                if (testing) "取消测速" else if (results.isEmpty()) "开始优选测速" else "重新测速",
                value = if (testing) "测速中..." else null,
                sub = statusText,
                modifier = Modifier.memo("set.cf.test"),
                onClick = {
                    if (testing) testJob?.cancel() else startSpeedTest()
                },
            )
            if (cur.enabled && !testing) {
                PanelItem(
                    "停用当前线路优选",
                    sub = "${cur.displayName} · 当前优选 IP ${cur.pinnedIp}",
                    danger = true,
                    modifier = Modifier.memo("set.cf.disable.cur"),
                    onClick = { disableLine(cur.lineUrl) },
                )
            }
            results.forEachIndexed { idx, row ->
                val isPinned = cur.pinnedIp == row.ip
                val coloTag = if (row.colo.isNotEmpty()) " · ${row.colo}" else ""
                PanelItem(
                    "#${idx + 1}  ${row.ip}$coloTag",
                    sub = "延迟 ${row.latencyMs}ms · 速度 ${row.speedText}",
                    value = if (isPinned) "使用中" else "启用",
                    selected = isPinned,
                    modifier = Modifier.memo("set.cf.res.$idx"),
                    onClick = { enableIp(cur.lineUrl, row.ip) },
                )
            }
            val otherEnabled = allLines.filter {
                it.enabled && normalizeCfLineKey(it.lineUrl) != normalizeCfLineKey(cur.lineUrl)
            }
            otherEnabled.forEach { item ->
                val stableKey = normalizeCfLineKey(item.lineUrl).ifEmpty { item.displayName }
                PanelItem(
                    "停用 ${item.displayName}",
                    sub = "已优选 IP ${item.pinnedIp}",
                    danger = true,
                    modifier = Modifier.memo("set.cf.disable.other.$stableKey"),
                    onClick = { disableLine(item.lineUrl) },
                )
            }
        }
    }
}

// ---------------------------------------------------------------- 同步

@Composable
private fun SyncGroup(overlay: Overlay) {
    val app = LocalApp.current
    val mem = LocalFocusMemory.current
    val scope = rememberCoroutineScope()
    val t = tvType
    // null = 还没问到;不许画成「未连接」(否则每次进页闪一下)
    var trakt by remember { mutableStateOf<JsonElement?>(null) }
    var ducklog by remember { mutableStateOf<JsonElement?>(null) }
    var bangumi by remember { mutableStateOf<JsonElement?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var device by remember { mutableStateOf<JsonObject?>(null) }
    var duckDevice by remember { mutableStateOf<JsonObject?>(null) }
    var duckMigrating by remember { mutableStateOf(false) }
    var duckMigrateResult by remember { mutableStateOf<String?>(null) }
    var bgmToken by remember { mutableStateOf("") }
    var bgmUrl by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(reload) {
        launch { trakt = runCatching { app.call("sync.traktAccount") }.getOrElse { JsonNull } }
        launch { ducklog = runCatching { app.call("sync.ducklogAccount") }.getOrElse { JsonNull } }
        launch { bangumi = runCatching { app.call("sync.bangumiAccount") }.getOrElse { JsonNull } }
        launch { bgmUrl = runCatching { app.call("sync.bangumiAuthorizeUrl") }.getOrNull().let { (it as? JsonPrimitive)?.content ?: it.obj().str("url") } }
    }
    // Trakt 设备码轮询：间隔听服务端的 interval，补齐 expires_in 上限（最多 600s）、
    // slowDown 退避（上限 30s）、单次网络抖动重试与显式取消退出（SPEC §3.11.4）。
    LaunchedEffect(device) {
        val d = device ?: return@LaunchedEffect
        val code = d.str("device_code").orEmpty()
        if (code.isBlank()) {
            device = null
            app.toast("Trakt 设备码无效", ToastKind.Error)
            return@LaunchedEffect
        }
        var interval = (d.long("interval") ?: 5L).coerceAtLeast(1L) * 1000L
        val maxExpireSec = (d.long("expires_in") ?: 600L).coerceIn(10L, 600L)
        val deadlineMs = System.currentTimeMillis() + maxExpireSec * 1000L
        var networkRetries = 0
        while (true) {
            if (System.currentTimeMillis() >= deadlineMs) {
                device = null
                app.toast("授权已超时，请重新点击连接", ToastKind.Error)
                return@LaunchedEffect
            }
            delay(interval)
            if (System.currentTimeMillis() >= deadlineMs) {
                device = null
                app.toast("授权已超时，请重新点击连接", ToastKind.Error)
                return@LaunchedEffect
            }
            val res = runCatching { app.call("sync.traktPoll", args("device_code" to code)) }
            val r = res.getOrNull().obj()
            if (res.isFailure || r == null) {
                if (networkRetries < 1) {
                    networkRetries++
                    continue
                }
                val errMsg = res.exceptionOrNull()?.message?.takeIf { it.isNotBlank() } ?: "Trakt 连接失败（网络异常）"
                device = null
                app.toast(errMsg, ToastKind.Error)
                return@LaunchedEffect
            }
            networkRetries = 0
            when (r.str("state")) {
                "pending" -> Unit
                "slowDown" -> interval = (interval + 5000L).coerceAtMost(30_000L)
                "authorized" -> { device = null; reload++; app.toast("Trakt 已连接", ToastKind.Ok); return@LaunchedEffect }
                "expired" -> { device = null; app.toast("设备码过期了,再点一次连接", ToastKind.Error); return@LaunchedEffect }
                "denied" -> { device = null; app.toast("在手机上被拒绝了", ToastKind.Error); return@LaunchedEffect }
                else -> {
                    val errMsg = r.str("error")?.takeIf { it.isNotBlank() } ?: "Trakt 连接失败"
                    device = null
                    app.toast(errMsg, ToastKind.Error)
                    return@LaunchedEffect
                }
            }
        }
    }
    LaunchedEffect(duckDevice) {
        val d = duckDevice ?: return@LaunchedEffect
        val code = d.str("device_code").orEmpty()
        if (code.isBlank()) {
            duckDevice = null
            app.toast("Ducklog 设备码无效", ToastKind.Error)
            return@LaunchedEffect
        }
        var interval = (d.long("interval") ?: 5L).coerceAtLeast(1L) * 1000L
        val maxExpireSec = (d.long("expires_in") ?: 600L).coerceIn(10L, 600L)
        val deadlineMs = System.currentTimeMillis() + maxExpireSec * 1000L
        var networkRetries = 0
        while (true) {
            if (System.currentTimeMillis() >= deadlineMs) {
                duckDevice = null
                app.toast("Ducklog 授权已超时，请重新点击连接", ToastKind.Error)
                return@LaunchedEffect
            }
            delay(interval)
            if (System.currentTimeMillis() >= deadlineMs) {
                duckDevice = null
                app.toast("Ducklog 授权已超时，请重新点击连接", ToastKind.Error)
                return@LaunchedEffect
            }
            val res = runCatching { app.call("sync.ducklogPoll", args("device_code" to code)) }
            val r = res.getOrNull().obj()
            if (res.isFailure || r == null) {
                if (networkRetries < 1) {
                    networkRetries++
                    continue
                }
                val errMsg = res.exceptionOrNull()?.message?.takeIf { it.isNotBlank() } ?: "Ducklog 连接失败（网络异常）"
                duckDevice = null
                app.toast(errMsg, ToastKind.Error)
                return@LaunchedEffect
            }
            networkRetries = 0
            when (r.str("state")) {
                "pending" -> Unit
                "slowDown" -> interval = (interval + 5000L).coerceAtMost(30_000L)
                "authorized" -> { duckDevice = null; reload++; app.toast("Ducklog 已连接", ToastKind.Ok); return@LaunchedEffect }
                "expired" -> { duckDevice = null; app.toast("设备码过期了，再点一次连接", ToastKind.Error); return@LaunchedEffect }
                "denied" -> { duckDevice = null; app.toast("在手机上被拒绝了", ToastKind.Error); return@LaunchedEffect }
                else -> {
                    val errMsg = r.str("error")?.takeIf { it.isNotBlank() } ?: "Ducklog 连接失败"
                    duckDevice = null
                    app.toast(errMsg, ToastKind.Error)
                    return@LaunchedEffect
                }
            }
        }
    }
    fun logout(name: String, cmd: String) {
        overlay.open {
            TvConfirm("断开 $name?", "断开后不再同步观看记录。之后可以重新连接。", "断开", onCancel = { overlay.close() }, onConfirm = {
                scope.launch { runCatching { app.call(cmd) }.onSuccess { overlay.close(); reload++ }.onFailure { app.report(it) } }
            })
        }
    }
    Column {
        Group("Trakt")
        val tr = trakt
        val trObj = tr as? JsonObject
        val trConnected = trObj != null && trObj.bool("connected")
        when {
            tr == null -> SkelRows(1)
            trConnected -> {
                val reauth = trObj.bool("needs_reauth")
                PanelItem(
                    "Trakt",
                    value = trObj.str("username") ?: "已连接",
                    sub = if (reauth) "授权已过期，请断开后重新连接" else null,
                    enabled = false,
                )
                PanelItem("断开 Trakt", danger = true, modifier = Modifier.memo("set.trakt.out"), onClick = { logout("Trakt", "sync.traktLogout") })
            }
            else -> {
                PanelItem("连接 Trakt", sub = "电视上出一个码,在手机上输入", chevron = true, modifier = Modifier.memo("set.trakt.in"), onClick = {
                    scope.launch {
                        runCatching { app.call("sync.traktDeviceCode") }.onSuccess { device = it.obj() }.onFailure { app.report(it) }
                    }
                })
                device?.let { d ->
                    Column(Modifier.padding(start = TvSp.x16, top = TvSp.x8, bottom = TvSp.x8), verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                        TvText("在手机上打开 ${d.str("verification_url") ?: ""}", t.body, TvC.fg2, maxLines = 2)
                        TvText((d.str("user_code") ?: "").toCharArray().joinToString(" "), t.numeral, TvC.acc, weight = TvW.bold)
                        TvText("等待授权中…（最长 ${(d.long("expires_in") ?: 600L).coerceIn(10L, 600L)} 秒后自动超时）", t.meta, TvC.fg3)
                        Spacer(Modifier.height(TvSp.x2))
                        TvButton("取消授权", modifier = Modifier.memo("set.trakt.cancel"), onClick = {
                            device = null
                            app.toast("已取消 Trakt 授权轮询", ToastKind.Info)
                            mem.restore("set.trakt.in")
                        })
                    }
                }
            }
        }
        Group("Ducklog")
        val dl = ducklog
        val dlObj = dl as? JsonObject
        val dlConnected = dlObj != null && dlObj.bool("connected")
        when {
            dl == null -> SkelRows(1)
            dlConnected -> {
                val reauth = dlObj.bool("needs_reauth")
                PanelItem(
                    "Ducklog",
                    value = dlObj.str("username") ?: "已连接",
                    sub = if (reauth) "授权已过期，请断开后重新连接" else null,
                    enabled = false,
                )
                PanelItem(
                    "从 Trakt 一键迁移到 Ducklog",
                    sub = if (!trConnected) {
                        "请先在上方连接 Trakt 账号，连接后即可一键迁移"
                    } else {
                        duckMigrateResult ?: "选择要迁移的记录并二次确认"
                    },
                    value = if (duckMigrating) "迁移中…" else if (!trConnected) "需先连 Trakt" else null,
                    chevron = !duckMigrating,
                    enabled = !duckMigrating,
                    modifier = Modifier.memo("set.ducklog.migrate"),
                    onClick = {
                        if (!trConnected) {
                            app.toast("请先在上方连接 Trakt 账号", ToastKind.Info)
                            return@PanelItem
                        }
                        overlay.open {
                                var selHistory by remember { mutableStateOf(true) }
                                var selWatchlist by remember { mutableStateOf(true) }
                                var selFavorites by remember { mutableStateOf(false) }
                                val anySelected = selHistory || selWatchlist || selFavorites
                                TvModalCard("确认从 Trakt 迁移记录到 Ducklog", { overlay.close() }, width = 640.dp) {
                                    Column(
                                        Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.spacedBy(TvSp.x12),
                                    ) {
                                        TvText(
                                            "请勾选需要迁移的项目。重复记录会自动跳过，不会删除或修改 Trakt 原数据。",
                                            20.sp,
                                            TvC.fg,
                                            weight = TvW.bold,
                                            maxLines = 3,
                                        )
                                        PanelItem(
                                            "观看历史（电影 + 剧集单集）",
                                            sub = "保留原始观看时间，按 TMDB / IMDb 精确匹配",
                                            switch = selHistory,
                                            onClick = { selHistory = !selHistory },
                                        )
                                        PanelItem(
                                            "待看列表（Watchlist）",
                                            sub = "同步 Trakt 中的想看电影与追剧清单",
                                            switch = selWatchlist,
                                            onClick = { selWatchlist = !selWatchlist },
                                        )
                                        PanelItem(
                                            "收藏列表（Favorites，可选）",
                                            sub = "Ducklog 收藏上限 100 部，超出部分将自动跳过",
                                            switch = selFavorites,
                                            onClick = { selFavorites = !selFavorites },
                                        )
                                        TvText(
                                            "已选：${listOfNotNull(
                                                if (selHistory) "观看历史" else null,
                                                if (selWatchlist) "待看列表" else null,
                                                if (selFavorites) "收藏列表" else null,
                                            ).joinToString(" + ").ifEmpty { "未选择任何项" }}",
                                            18.sp,
                                            TvC.acc,
                                            weight = TvW.bold,
                                            maxLines = 2,
                                        )
                                        Spacer(Modifier.height(TvSp.x4))
                                        Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                            TvButton("取消", focused = true, onClick = { overlay.close() })
                                            TvButton(
                                                "确认开始迁移",
                                                primary = true,
                                                enabled = anySelected,
                                                onClick = {
                                                    val h = selHistory
                                                    val w = selWatchlist
                                                    val f = selFavorites
                                                    overlay.close()
                                                    duckMigrating = true
                                                    duckMigrateResult = "正在从 Trakt 迁移到 Ducklog，请稍候…"
                                                    scope.launch {
                                                        runCatching {
                                                            app.call(
                                                                "sync.migrateTraktToDucklog",
                                                                args(
                                                                    "include_history" to h,
                                                                    "include_watchlist" to w,
                                                                    "include_favorites" to f,
                                                                ),
                                                            ).obj()
                                                        }.onSuccess { res ->
                                                            val hm = res.long("history_movies_added") ?: 0L
                                                            val he = res.long("history_episodes_added") ?: 0L
                                                            val wm = res.long("watchlist_movies_added") ?: 0L
                                                            val ws = res.long("watchlist_shows_added") ?: 0L
                                                            val fa = res.long("favorites_added") ?: 0L
                                                            val nf = (res.long("history_not_found") ?: 0L) +
                                                                (res.long("watchlist_not_found") ?: 0L) +
                                                                (res.long("favorites_not_found") ?: 0L)
                                                            val parts = buildList {
                                                                if (h) add("电影 $hm / 剧集 $he")
                                                                if (w) add("待看 ${wm + ws}")
                                                                if (f) add("收藏 $fa")
                                                            }
                                                            val summary = "迁移完成：${parts.joinToString(" · ")}" +
                                                                if (nf > 0L) "（未匹配 $nf 条）" else ""
                                                            duckMigrateResult = summary
                                                            duckMigrating = false
                                                            app.toast(summary, ToastKind.Ok)
                                                        }.onFailure { err ->
                                                            duckMigrateResult = "迁移失败：${err.message ?: "请重试"}"
                                                            duckMigrating = false
                                                            app.report(err)
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    )
                PanelItem("断开 Ducklog", danger = true, modifier = Modifier.memo("set.ducklog.out"), onClick = { logout("Ducklog", "sync.ducklogLogout") })
            }
            else -> {
                PanelItem("连接 Ducklog", sub = "兼容 Trakt · 电视上出码在手机上输入", chevron = true, modifier = Modifier.memo("set.ducklog.in"), onClick = {
                    scope.launch {
                        runCatching { app.call("sync.ducklogDeviceCode") }.onSuccess { duckDevice = it.obj() }.onFailure { app.report(it) }
                    }
                })
                duckDevice?.let { d ->
                    Column(Modifier.padding(start = TvSp.x16, top = TvSp.x8, bottom = TvSp.x8), verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                        TvText("在手机上打开 ${d.str("verification_url") ?: ""}", t.body, TvC.fg2, maxLines = 2)
                        TvText((d.str("user_code") ?: "").toCharArray().joinToString(" "), t.numeral, TvC.acc, weight = TvW.bold)
                        TvText("等待授权中…（最长 ${(d.long("expires_in") ?: 600L).coerceIn(10L, 600L)} 秒后自动超时）", t.meta, TvC.fg3)
                        Spacer(Modifier.height(TvSp.x2))
                        TvButton("取消授权", modifier = Modifier.memo("set.ducklog.cancel"), onClick = {
                            duckDevice = null
                            app.toast("已取消 Ducklog 授权轮询", ToastKind.Info)
                            mem.restore("set.ducklog.in")
                        })
                    }
                }
            }
        }
        Group("Bangumi")
        val bg = bangumi
        val bgObj = bg as? JsonObject
        val bgConnected = bgObj != null && bgObj.bool("connected")
        when {
            bg == null -> SkelRows(1)
            bgConnected -> {
                val reauth = bgObj.bool("needs_reauth")
                PanelItem(
                    "Bangumi",
                    value = bgObj.str("username") ?: "已连接",
                    sub = if (reauth) "授权已过期，请断开后重新连接" else null,
                    enabled = false,
                )
                PanelItem("断开 Bangumi", danger = true, modifier = Modifier.memo("set.bgm.out"), onClick = { logout("Bangumi", "sync.bangumiLogout") })
            }
            else -> {
                // 主推 Access Token:授权码 30+ 字符区分大小写,遥控器敲一次好几分钟;令牌也可以用手机遥控页填过来
                fun submitBgmToken(tok: String) {
                    if (tok.isBlank()) {
                        app.toast("请先填写 Bangumi Access Token", ToastKind.Error)
                        return
                    }
                    scope.launch {
                        runCatching { app.call("sync.bangumiLoginToken", args("token" to tok.trim())) }
                            .onSuccess {
                                bgmToken = ""
                                reload++
                                app.toast("Bangumi 已连接", ToastKind.Ok)
                            }
                            .onFailure { app.report(it) }
                    }
                }
                Row(Modifier.fillMaxWidth().height(t.rowH).padding(horizontal = TvSp.x16), verticalAlignment = Alignment.CenterVertically) {
                    TvText("粘贴令牌", t.body, TvC.fg2, Modifier.weight(1f))
                    TvTextField(bgmToken, { bgmToken = it }, "Access Token", 200.dp, Modifier.memo("set.bgm.token"),
                        onSubmit = { submitBgmToken(it) })
                }
                PanelItem("连接 Bangumi", modifier = Modifier.memo("set.bgm.connect"), onClick = { submitBgmToken(bgmToken) })
                // 授权链接**常驻显示在行下**,不用 Toast:几十上百字符,3 秒没了抄不完
                bgmUrl?.takeIf { it.isNotBlank() }?.let {
                    TvText("在手机上打开 $it 生成令牌", t.meta, TvC.fg3, Modifier.padding(start = TvSp.x16), maxLines = 3)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 跨服务器进度回传状态面板

@Composable
private fun BoxScope.WritebackStatusPanel(onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType
    val scroll = rememberScrollState()
    var status by remember { mutableStateOf<JsonObject?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun refresh() {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { app.call("emby.writebackStatus") }
                .onSuccess { status = it.obj() }
                .onFailure { app.report(it) }
            busy = false
        }
    }

    LaunchedEffect(Unit) { refresh() }

    fun stateLabel(st: String): Pair<String, androidx.compose.ui.graphics.Color> = when (st) {
        "pending" -> "待处理" to TvC.warn
        "running" -> "执行中" to TvC.acc
        "succeeded" -> "已成功" to TvC.ok
        "skipped" -> "已跳过" to TvC.fg3
        "failed" -> "失败" to TvC.bad
        "cancelled" -> "已取消" to TvC.fg3
        else -> st to TvC.fg2
    }

    TvModalCard("跨服务器进度回传状态", onClose, width = 560.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            val st = status
            if (st == null) {
                SkelRows(3)
            } else {
                val enabled = st.bool("enabled")
                val pending = st.long("pending") ?: 0L
                val running = st.long("running") ?: 0L
                val okCnt = st.long("succeeded_recent") ?: 0L
                val failCnt = st.long("failed_recent") ?: 0L
                val items = st["items"].arr().mapNotNull { it.obj() }

                Column(
                    Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                    verticalArrangement = Arrangement.spacedBy(TvSp.x4),
                ) {
                    TvText("状态：${if (enabled) "已开启" else "未开启"} · 待处理 $pending · 执行中 $running · 成功 $okCnt · 失败 $failCnt", t.body, TvC.fg, weight = TvW.semi)
                    st.str("last_error")?.takeIf { it.isNotBlank() }?.let { err ->
                        TvText("最近错误：$err", t.meta, TvC.bad, maxLines = 3)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                    TvButton(if (busy) "刷新中…" else "刷新状态", focused = true, onClick = { refresh() })
                    if (failCnt > 0L) {
                        TvButton(
                            "重试全部失败",
                            primary = true,
                            onClick = {
                                if (busy) return@TvButton
                                scope.launch {
                                    runCatching { app.call("emby.writebackRetry") }
                                        .onSuccess { r ->
                                            app.toast("已重置 ${r.obj().long("retried") ?: 0} 条失败任务", ToastKind.Ok)
                                            refresh()
                                        }
                                        .onFailure { app.report(it) }
                                }
                            },
                        )
                    }
                    TvButton(
                        "清理已结束",
                        onClick = {
                            if (busy) return@TvButton
                            scope.launch {
                                runCatching { app.call("emby.writebackClearFinished") }
                                    .onSuccess { r ->
                                        app.toast("已清理 ${r.obj().long("cleared") ?: 0} 条记录", ToastKind.Ok)
                                        refresh()
                                    }
                                    .onFailure { app.report(it) }
                            }
                        },
                    )
                }

                if (items.isEmpty()) {
                    TvText("队列暂无回传记录。", t.meta, TvC.fg3, Modifier.padding(top = TvSp.x4))
                } else {
                    items.take(40).forEach { tk ->
                        val tid = tk.str("task_id").orEmpty()
                        val title = tk.str("title")?.takeIf { it.isNotBlank() } ?: tid
                        val target = tk.str("target_server").orEmpty()
                        val (label, col) = stateLabel(tk.str("state").orEmpty())
                        val err = tk.str("last_error")?.takeIf { it.isNotBlank() }
                        val played = tk.bool("played")
                        val attempts = tk.long("attempts") ?: 0L
                        Column(
                            Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                            verticalArrangement = Arrangement.spacedBy(TvSp.x4),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TvText(title, t.body, TvC.fg, weight = TvW.semi, modifier = Modifier.weight(1f))
                                TvText(label, t.meta, col, weight = TvW.semi)
                            }
                            TvText(
                                "目标：$target · ${if (played) "已看完" else "播放进度"} · 重试 $attempts 次",
                                t.meta,
                                TvC.fg3,
                                maxLines = 2,
                            )
                            err?.let { TvText(it, t.meta, TvC.bad, maxLines = 2) }
                            if (tk.str("state") == "failed" || tk.str("state") == "cancelled") {
                                TvButton("重试此条", onClick = {
                                    scope.launch {
                                        runCatching { app.call("emby.writebackRetry", args("task_id" to tid)) }
                                            .onSuccess {
                                                app.toast("已加入重试队列", ToastKind.Ok)
                                                refresh()
                                            }
                                            .onFailure { app.report(it) }
                                    }
                                })
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- WebDAV 云同步 (SPEC §4.6 / §4.7 / P3-3)

private val WebDavScopeDefs = listOf(
    Triple("accounts", "服务器账号表", "强制 E2EE，默认关（含线路，不含本机 active/device_id）"),
    Triple("prefs", "全局偏好设置", "排除本机绝对路径与窗口尺寸"),
    Triple("credentials", "代理与第三方凭据", "强制 E2EE，默认关（含代理账密、Trakt/Bangumi Token）"),
    Triple("danmaku_sources", "自定义弹幕源", "排除动态 uhd-builtin 源"),
    Triple("history", "观看记录与进度", "按规范化 ScopeKey 与 Tombstone 合并"),
    Triple("sources", "数据源收藏与换源链路", "按集合并集与 Tombstone 合并"),
    Triple("hidden_resume", "隐藏续播屏蔽表", "规范化 ScopeKey 作用域"),
    Triple("tvbox", "TVBox 订阅与源设置", "不同步解析接口列表"),
    Triple("plugins", "插件清单 / KV / data", "不同步 secrets.bin 与缓存"),
)

private fun webdavStateLabel(state: String): Pair<String, androidx.compose.ui.graphics.Color> = when (state.lowercase(Locale.ROOT)) {
    "disabled" -> "未启用" to TvC.fg3
    "needs_initial_choice" -> "等待首次接入选择" to TvC.warn
    "idle" -> "已就绪（空闲）" to TvC.ok
    "checking" -> "检查远端更新中…" to TvC.acc
    "merging" -> "合并数据中…" to TvC.acc
    "uploading" -> "上传加密分片中…" to TvC.acc
    "syncing" -> "同步中…" to TvC.acc
    "error" -> "同步出错" to TvC.bad
    else -> state.ifBlank { "未知" } to TvC.fg2
}

private fun formatEpochMs(ms: Long?): String {
    if (ms == null || ms <= 0L) return "从未同步"
    return runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))
    }.getOrDefault(ms.toString())
}

@Composable
private fun WebDavCloudSyncGroup(overlay: Overlay) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = tvType
    val mihomo by MihomoManager.state.collectAsStateWithLifecycle()

    var loaded by remember { mutableStateOf(false) }
    var loadErr by remember { mutableStateOf<String?>(null) }
    var appProxyType by remember { mutableStateOf("none") }

    var enabled by remember { mutableStateOf(false) }
    var endpoint by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var hasPassword by remember { mutableStateOf(false) }
    var hasPassphrase by remember { mutableStateOf(false) }
    var etagSupported by remember { mutableStateOf<Boolean?>(null) }
    var lastState by remember { mutableStateOf("disabled") }
    var lastSyncAt by remember { mutableStateOf<Long?>(null) }
    var lastError by remember { mutableStateOf<String?>(null) }
    var scopes by remember {
        mutableStateOf(
            mapOf(
                "accounts" to false,
                "prefs" to true,
                "credentials" to false,
                "danmaku_sources" to true,
                "history" to true,
                "sources" to true,
                "hidden_resume" to true,
                "tvbox" to true,
                "plugins" to true,
            ),
        )
    }
    var statusObj by remember { mutableStateOf<JsonObject?>(null) }
    var remoteSummary by remember { mutableStateOf<JsonObject?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun applyConfig(o: JsonObject?) {
        if (o == null) return
        enabled = o.bool("enabled")
        o.str("endpoint")?.let { endpoint = it }
        o.str("username")?.let { username = it }
        hasPassword = o.bool("has_password")
        hasPassphrase = o.bool("has_passphrase")
        if (o.containsKey("etag_supported")) etagSupported = o.bool("etag_supported")
        o.str("last_state")?.takeIf { it.isNotBlank() }?.let { lastState = it }
        o.long("last_sync_at")?.let { lastSyncAt = it }
        lastError = o.str("last_error")?.takeIf { it.isNotBlank() }
        o["scopes"].obj()?.let { sc ->
            val next = scopes.toMutableMap()
            WebDavScopeDefs.forEach { (k, _, _) ->
                if (sc.containsKey(k)) next[k] = sc.bool(k)
            }
            scopes = next
        }
    }

    fun applyStatus(o: JsonObject?) {
        if (o == null) return
        statusObj = o
        o.str("state")?.takeIf { it.isNotBlank() }?.let { lastState = it }
        o.str("last_state")?.takeIf { it.isNotBlank() }?.let { lastState = it }
        o.long("last_sync_at")?.let { lastSyncAt = it }
        if (o.containsKey("last_error")) lastError = o.str("last_error")?.takeIf { it.isNotBlank() }
        if (o.containsKey("etag_supported")) etagSupported = o.bool("etag_supported")
        (o["remote_summary"].obj() ?: o["summary"].obj())?.let { remoteSummary = it }
    }

    fun reload() {
        scope.launch {
            loadErr = null
            val cfgRes = runCatching { app.call("sync.webdavGetConfig") }
            if (cfgRes.isFailure) {
                loadErr = cfgRes.exceptionOrNull()?.message ?: "当前核心暂未提供 WebDAV 云同步服务"
            } else {
                applyConfig(cfgRes.getOrNull().obj())
            }
            runCatching { app.call("sync.webdavStatus") }.getOrNull().obj()?.let { applyStatus(it) }
            appProxyType = runCatching { app.call("prefs.getProxy") }.getOrNull().obj().str("type") ?: "none"
            loaded = true
        }
    }

    LaunchedEffect(Unit) {
        MihomoManager.init(ctx)
        reload()
    }

    fun buildScopesJson(): JsonObject = JsonObject(scopes.mapValues { JsonPrimitive(it.value) })

    fun openInitialChoice(summary: JsonObject?) {
        overlay.open {
            WebDavInitialChoicePanel(
                summary = summary ?: remoteSummary,
                onClose = { overlay.close() },
                onResolved = { res ->
                    overlay.close()
                    applyStatus(res)
                    reload()
                },
            )
        }
    }

    fun saveConfig(targetEnabled: Boolean = enabled, showToast: Boolean = true) {
        if (busy) return
        val cleanUrl = endpoint.trim()
        if (targetEnabled && cleanUrl.isBlank()) {
            app.toast("请先填写 WebDAV 地址", ToastKind.Error)
            return
        }
        if (targetEnabled && cleanUrl.startsWith("http://", ignoreCase = true)) {
            app.toast("提示：建议使用 HTTPS（非局域网 HTTP 存在传输风险）", ToastKind.Info)
        }
        busy = true
        scope.launch {
            val payload = linkedMapOf<String, JsonElement>(
                "enabled" to JsonPrimitive(targetEnabled),
                "endpoint" to JsonPrimitive(cleanUrl),
                "username" to JsonPrimitive(username.trim()),
                "scopes" to buildScopesJson(),
            )
            if (password.isNotBlank()) payload["password"] = JsonPrimitive(password)
            if (passphrase.isNotBlank()) payload["passphrase"] = JsonPrimitive(passphrase)
            runCatching { app.call("sync.webdavSetConfig", JsonObject(payload)) }
                .onSuccess { res ->
                    val o = res.obj()
                    enabled = targetEnabled
                    if (password.isNotBlank()) { hasPassword = true; password = "" }
                    if (passphrase.isNotBlank()) { hasPassphrase = true; passphrase = "" }
                    applyConfig(o)
                    applyStatus(o)
                    if (showToast) app.toast("已保存 WebDAV 云同步配置", ToastKind.Ok)
                    if (lastState == "needs_initial_choice") {
                        openInitialChoice(o?.get("remote_summary").obj() ?: o?.get("summary").obj())
                    }
                    reload()
                }
                .onFailure { app.report(it) }
            busy = false
        }
    }

    val hasAppProxy = mihomo.config.enabled || (appProxyType.isNotBlank() && appProxyType != "none")
    val (stateText, stateColor) = webdavStateLabel(lastState)

    Column {
        Group("同步状态")
        if (!loaded) {
            SkelRows(3)
            return@Column
        }
        loadErr?.let { err ->
            Column(
                Modifier.fillMaxWidth().padding(horizontal = TvSp.x16, vertical = TvSp.x6)
                    .clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                verticalArrangement = Arrangement.spacedBy(TvSp.x4),
            ) {
                TvText("WebDAV 云同步状态", t.body, TvC.fg, weight = TvW.semi)
                TvText(err, t.meta, TvC.warn, maxLines = 3)
                TvText("仍可预先检查下方配置项；待核心同步模块就绪后即可连接。", t.meta, TvC.fg3, maxLines = 2)
            }
        }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = TvSp.x16, vertical = TvSp.x4)
                .clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
            verticalArrangement = Arrangement.spacedBy(TvSp.x4),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TvText("状态：$stateText", t.body, stateColor, weight = TvW.semi, modifier = Modifier.weight(1f))
                TvText("上次：${formatEpochMs(lastSyncAt)}", t.meta, TvC.fg3)
            }
            TvText(
                if (hasAppProxy) "代理状态：已开启软件代理 / Mihomo，WebDAV 同步将自动走代理。"
                else "代理状态：当前直连；在「网络 / Mihomo」开启代理后将自动走代理。",
                t.meta,
                if (hasAppProxy) TvC.ok else TvC.fg3,
                maxLines = 2,
            )
            if (etagSupported == false) {
                TvText("提示：该 WebDAV 服务器不支持 ETag / If-Match，已自动降级为二次校验模式。", t.meta, TvC.warn, maxLines = 2)
            }
            lastError?.let { err ->
                TvText("最近错误：$err", t.meta, TvC.bad, maxLines = 3)
            }
        }

        if (lastState == "needs_initial_choice") {
            PanelItem(
                "处理首次接入冲突（三选一）",
                sub = "检测到云端已有同步库，请选择「合并两端 / 以云端为准 / 以本地为准」",
                chevron = true,
                modifier = Modifier.memo("set.dav.initial"),
                onClick = { openInitialChoice(remoteSummary) },
            )
        }

        Group("WebDAV 与加密配置")
        PanelItem(
            "启用 WebDAV 云端自动同步",
            sub = "零知识端到端加密（Argon2id + AES-256-GCM），服务端仅存密文",
            switch = enabled,
            modifier = Modifier.memo("set.dav.on"),
            onClick = { saveConfig(targetEnabled = !enabled) },
        )
        ProxyField("WebDAV 地址", endpoint, "set.dav.url") { endpoint = it.trim() }
        ProxyField("用户名", username, "set.dav.user") { username = it.trim() }
        ProxyField(
            if (hasPassword) "密码（已保存，留空不变）" else "密码",
            password,
            "set.dav.pass",
            password = true,
        ) { password = it }
        ProxyField(
            if (hasPassphrase) "加密口令（已保存，留空不变）" else "端到端加密口令",
            passphrase,
            "set.dav.phrase",
            password = true,
        ) { passphrase = it }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = TvSp.x16, vertical = TvSp.x8),
            horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
        ) {
            TvButton(
                if (busy) "处理中…" else "保存配置",
                primary = true,
                enabled = !busy,
                modifier = Modifier.memo("set.dav.save"),
                onClick = { saveConfig(targetEnabled = enabled) },
            )
            TvButton(
                "测试连接",
                enabled = !busy,
                modifier = Modifier.memo("set.dav.test"),
                onClick = {
                    val cleanUrl = endpoint.trim()
                    if (cleanUrl.isBlank()) {
                        app.toast("请先填写 WebDAV 地址", ToastKind.Error)
                        return@TvButton
                    }
                    busy = true
                    scope.launch {
                        val payload = linkedMapOf<String, JsonElement>(
                            "endpoint" to JsonPrimitive(cleanUrl),
                            "username" to JsonPrimitive(username.trim()),
                        )
                        if (password.isNotBlank()) payload["password"] = JsonPrimitive(password)
                        runCatching { app.call("sync.webdavTest", JsonObject(payload)) }
                            .onSuccess { res ->
                                val o = res.obj()
                                val exists = o.bool("exists") || o.bool("manifest_exists") || o.str("state") == "needs_initial_choice"
                                val etag = if (o?.containsKey("etag_supported") == true) o.bool("etag_supported") else null
                                etag?.let { etagSupported = it }
                                val sum = o?.get("remote_summary").obj() ?: o?.get("summary").obj()
                                if (sum != null) remoteSummary = sum
                                if (exists) {
                                    app.toast("连接成功，检测到云端已有同步库", ToastKind.Ok)
                                    openInitialChoice(sum)
                                } else {
                                    app.toast("连接成功，云端为空（保存并启用后将初始化）", ToastKind.Ok)
                                }
                            }
                            .onFailure { app.report(it) }
                        busy = false
                    }
                },
            )
            TvButton(
                "立即同步",
                enabled = !busy,
                modifier = Modifier.memo("set.dav.now"),
                onClick = {
                    busy = true
                    scope.launch {
                        runCatching { app.call("sync.webdavSyncNow", args("force_full" to false)) }
                            .onSuccess { res ->
                                val o = res.obj()
                                applyStatus(o)
                                if (lastState == "needs_initial_choice") {
                                    openInitialChoice(o?.get("remote_summary").obj() ?: o?.get("summary").obj())
                                } else {
                                    app.toast("同步完成", ToastKind.Ok)
                                }
                            }
                            .onFailure { app.report(it) }
                        busy = false
                    }
                },
            )
        }

        Group("同步范围")
        WebDavScopeDefs.forEach { (key, label, sub) ->
            val on = scopes[key] ?: false
            PanelItem(
                label,
                sub = sub,
                switch = on,
                modifier = Modifier.memo("set.dav.sc.$key"),
                onClick = {
                    val prev = scopes
                    scopes = scopes + (key to !on)
                    if (enabled && endpoint.isNotBlank()) {
                        scope.launch {
                            runCatching {
                                app.call(
                                    "sync.webdavSetConfig",
                                    args(
                                        "enabled" to enabled,
                                        "endpoint" to endpoint.trim(),
                                        "username" to username.trim(),
                                        "scopes" to buildScopesJson(),
                                    ),
                                )
                            }.onFailure {
                                scopes = prev
                                app.report(it)
                            }
                        }
                    }
                },
            )
        }

        val suggestions = (statusObj?.get("plugin_suggestions") ?: statusObj?.get("pending_plugins"))
            .arr().mapNotNull { it.obj() }
        if (suggestions.isNotEmpty()) {
            Group("待安装插件建议（来自云端清单）")
            suggestions.forEach { pg ->
                val name = pg.str("name") ?: pg.str("id") ?: "未知插件"
                val ver = pg.str("version")?.takeIf { it.isNotBlank() }?.let { "v$it" }.orEmpty()
                PanelItem(name, sub = pg.str("source") ?: "云端已安装，可前往插件市场安装", value = ver, enabled = false)
            }
        }

        Group("安全与断开")
        PanelItem(
            "修改端到端加密口令",
            sub = "校验旧口令并全量重加密云端分片",
            chevron = true,
            modifier = Modifier.memo("set.dav.chpass"),
            onClick = {
                overlay.open {
                    WebDavChangePassphrasePanel(
                        onClose = { overlay.close() },
                        onDone = { overlay.close(); reload() },
                    )
                }
            },
        )
        PanelItem(
            "断开连接并关闭云同步",
            sub = "保留云端和本地现有数据，仅停止自动同步",
            danger = true,
            modifier = Modifier.memo("set.dav.disable"),
            onClick = {
                overlay.open {
                    TvConfirm(
                        "断开 WebDAV 云同步？",
                        "将停止后台自动同步，云端备份与本机数据均会保留。",
                        "断开",
                        onCancel = { overlay.close() },
                        onConfirm = {
                            scope.launch {
                                runCatching { app.call("sync.webdavDisable", args("wipe_local_state" to false)) }
                                    .onSuccess {
                                        overlay.close()
                                        enabled = false
                                        lastState = "disabled"
                                        app.toast("已断开 WebDAV 云同步", ToastKind.Ok)
                                        reload()
                                    }
                                    .onFailure { app.report(it) }
                            }
                        },
                    )
                }
            },
        )
    }
}

@Composable
private fun BoxScope.WebDavInitialChoicePanel(
    summary: JsonObject?,
    onClose: () -> Unit,
    onResolved: (JsonObject?) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType
    var busy by remember { mutableStateOf(false) }
    var confirmPush by remember { mutableStateOf(false) }

    val remoteAccounts = summary?.long("accounts") ?: summary?.long("account_count")
    val remoteHistory = summary?.long("history") ?: summary?.long("history_count")
    val remoteDevices = summary?.long("devices") ?: summary?.long("device_count")
    val remoteUpdated = summary?.long("updated_at_ms") ?: summary?.long("prefs_updated_at")
    val localEmpty = summary?.bool("local_empty") == true

    fun resolve(mode: String) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { app.call("sync.webdavResolveInitial", args("mode" to mode)) }
                .onSuccess { res ->
                    app.toast("已完成首次同步策略设置", ToastKind.Ok)
                    onResolved(res.obj())
                }
                .onFailure { app.report(it) }
            busy = false
        }
    }

    if (confirmPush) {
        TvConfirm(
            "确认以本地为准覆盖云端？",
            "云端原有 manifest 将归档为备份文件，随后使用本机数据全量覆盖云端。此操作影响其他已同步设备。",
            "确认覆盖云端",
            onCancel = { confirmPush = false },
            onConfirm = { resolve("push_overwrite") },
        )
        return
    }

    TvModalCard("首次接入云端同步库", onClose, width = 540.dp) {
        TvText("检测到 WebDAV 目录下已存在同步库。为防止本地空状态误覆写云端，请选择首次同步策略：", t.body, TvC.fg2, maxLines = 3)
        Spacer(Modifier.height(TvSp.x8))
        val sumParts = listOfNotNull(
            remoteAccounts?.let { "账号 $it 个" },
            remoteHistory?.let { "历史 $it 条" },
            remoteDevices?.let { "设备 $it 台" },
            remoteUpdated?.takeIf { it > 0L }?.let { "更新于 ${formatEpochMs(it)}" },
        )
        if (sumParts.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12)) {
                TvText("云端摘要：${sumParts.joinToString(" · ")}", t.meta, TvC.acc, maxLines = 2)
                if (localEmpty) {
                    Spacer(Modifier.height(TvSp.x4))
                    TvText("检测到当前本机数据为空，推荐选择「以云端为准」。", t.meta, TvC.warn, maxLines = 2)
                }
            }
            Spacer(Modifier.height(TvSp.x12))
        }
        Column(verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            TvButton(
                if (busy) "正在执行…" else "以云端为准（新设备推荐）",
                primary = localEmpty,
                focused = localEmpty,
                enabled = !busy,
                onClick = { resolve("pull_overwrite") },
            )
            TvButton(
                if (busy) "正在执行…" else "合并两端（推荐）",
                primary = !localEmpty,
                focused = !localEmpty,
                enabled = !busy,
                onClick = { resolve("merge") },
            )
            DangerButton("以本地为准（覆盖云端）") {
                if (!busy) confirmPush = true
            }
        }
    }
}

@Composable
private fun BoxScope.WebDavChangePassphrasePanel(
    onClose: () -> Unit,
    onDone: () -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType
    var oldPass by remember { mutableStateOf("") }
    var newPass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    TvModalCard("修改 WebDAV 加密口令", onClose, width = 460.dp) {
        TvText("将校验旧口令并逐分片重加密上传至云端，请勿在过程中断网或退出。", t.meta, TvC.fg3, maxLines = 2)
        Spacer(Modifier.height(TvSp.x12))
        TvText("旧口令", t.meta, TvC.fg2)
        Spacer(Modifier.height(TvSp.x4))
        TvTextField(oldPass, { oldPass = it }, "输入当前加密口令", 380.dp, password = true)
        Spacer(Modifier.height(TvSp.x12))
        TvText("新口令", t.meta, TvC.fg2)
        Spacer(Modifier.height(TvSp.x4))
        TvTextField(newPass, { newPass = it }, "输入新加密口令", 380.dp, password = true)
        Spacer(Modifier.height(TvSp.x16))
        Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            TvButton("取消", enabled = !busy, onClick = onClose)
            TvButton(
                if (busy) "重加密中…" else "确认修改",
                primary = true,
                enabled = !busy,
                onClick = {
                    if (oldPass.isBlank() || newPass.isBlank()) {
                        app.toast("旧口令与新口令均不能为空", ToastKind.Error)
                        return@TvButton
                    }
                    busy = true
                    scope.launch {
                        runCatching {
                            app.call(
                                "sync.webdavChangePassphrase",
                                args("old_passphrase" to oldPass, "new_passphrase" to newPass),
                            )
                        }.onSuccess {
                            app.toast("加密口令已更新并重加密完成", ToastKind.Ok)
                            onDone()
                        }.onFailure { app.report(it) }
                        busy = false
                    }
                },
            )
        }
    }
}

// ---------------------------------------------------------------- 存储 / 备份与搬迁 / 关于

private val SecretLabels = mapOf(
    "trakt_token" to "Trakt 令牌",
    "ducklog_token" to "Ducklog 令牌",
    "bangumi_token" to "Bangumi 令牌",
    "proxy_credentials" to "代理账密",
    "ai_api_key" to "AI API Key",
    "calendar_unlock_order" to "爱发电订单号",
    "uhd_danmaku_token" to "UHD 弹幕源 Token",
)

private fun defaultBackupDir(ctx: Context): File {
    val ext = runCatching { ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) }.getOrNull()
        ?: runCatching { ctx.getExternalFilesDir(null) }.getOrNull()
        ?: ctx.filesDir
    return File(ext, "backups").apply { mkdirs() }
}

@Composable
private fun BoxScope.TvModalCard(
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

@Composable
private fun StorageGroup(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var size by remember { mutableStateOf<Long?>(null) }
    var root by remember { mutableStateOf<String?>(null) }
    var lastExportPath by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        launch { size = runCatching { app.call("system.cacheSize") }.getOrNull().obj().long("bytes") }
        launch { root = runCatching { app.call("system.dataPaths") }.getOrNull().obj().str("root") }
    }
    Column {
        Group("备份与搬迁")
        PanelItem(
            "导出备份 (.lpbak)",
            sub = "双开关（含账号凭据 / 仅设置），自动剥离敏感凭据并显示完整路径",
            chevron = true,
            modifier = Modifier.memo("set.bak.export"),
            onClick = {
                overlay.open {
                    BackupExportPanel(
                        onClose = { overlay.close() },
                        onExported = { path -> if (path.isNotBlank()) lastExportPath = path },
                    )
                }
            },
        )
        PanelItem(
            "导入备份 (.lpbak)",
            sub = "支持路径输入或系统选择器，强制先预览确认并细粒度勾选",
            chevron = true,
            modifier = Modifier.memo("set.bak.import"),
            onClick = {
                overlay.open {
                    BackupImportPanel(
                        initialPath = lastExportPath,
                        onClose = { overlay.close() },
                    )
                }
            },
        )
        PanelItem(
            "搬迁口令 (LPSYNC1:)",
            sub = "导出二维码/口令或粘贴 LPSYNC1: 文本，导入前同样走预览确认",
            chevron = true,
            modifier = Modifier.memo("set.bak.transfer"),
            onClick = {
                overlay.open {
                    TransferCodePanel(onClose = { overlay.close() })
                }
            },
        )
        Group("缓存")
        val s = size
        if (s == null) SkelRows(1) else PanelItem("缓存", value = fmtSize(s) ?: "0 MB", chevron = true, modifier = Modifier.memo("set.cache"), onClick = {
            overlay.open {
                TvConfirm("清空缓存?", "图片和预取缓存会被删除,之后浏览时会重新下载。", "清空", onCancel = { overlay.close() }, onConfirm = {
                    scope.launch {
                        runCatching { app.call("system.clearCache") }.onSuccess { r ->
                            overlay.close()
                            size = r.obj().long("bytes") ?: 0
                            app.toast("已清空 ${fmtSize(r.obj().long("freed_bytes")) ?: ""}".trim(), ToastKind.Ok)
                        }.onFailure { app.report(it) }
                    }
                })
            }
        })
        Group("数据")
        root?.let { PanelItem("数据目录", sub = it, enabled = false) } ?: SkelRows(1)
        // TV 上拿不出日志文件,一键发给开发者是唯一顺手的路
        val ctx = LocalContext.current
        PanelItem("发送日志给开发者", sub = "遇到 bug 点一下就行。服务器地址、账号和令牌会先抹掉",
            modifier = Modifier.memo("set.report"), onClick = {
                scope.launch { xyz.linplayer.app.data.Report.feedback(ctx, app) }
            })
    }
}

@Composable
private fun BoxScope.BackupExportPanel(
    onClose: () -> Unit,
    onExported: (String) -> Unit,
) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = tvType
    var withAccounts by remember { mutableStateOf(false) }
    var withSettings by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var resultPath by remember { mutableStateOf<String?>(null) }
    var resultWarning by remember { mutableStateOf<String?>(null) }
    var resultStripped by remember { mutableStateOf<List<String>>(emptyList()) }
    var resultMeta by remember { mutableStateOf<String?>(null) }

    val safLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            runCatching {
                val r = app.call("prefs.backupExport", args("accounts" to withAccounts, "settings" to withSettings)).obj()
                    ?: error("导出返回为空")
                val content = r.str("content") ?: error("备份内容为空")
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
                        ?: error("无法写入所选位置")
                }
                resultPath = uri.toString()
                resultWarning = r.str("warning")
                resultStripped = r.strList("stripped_secrets")
                resultMeta = "${r.long("bytes") ?: content.length} 字节" +
                    (r.long("accounts")?.let { " · $it 个账号" } ?: "")
                app.toast("备份已导出", ToastKind.Ok)
            }.onFailure { app.report(it) }
            busy = false
        }
    }

    fun exportToLocalDir() {
        if (!withAccounts && !withSettings) {
            app.toast("请至少勾选一项导出内容", ToastKind.Error)
            return
        }
        busy = true
        scope.launch {
            runCatching {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
                val dir = defaultBackupDir(ctx)
                val outFile = File(dir, "LinPlayer-备份-$stamp.lpbak")
                val r = app.call(
                    "prefs.backupExport",
                    args(
                        "accounts" to withAccounts,
                        "settings" to withSettings,
                        "path" to outFile.absolutePath,
                    ),
                ).obj() ?: error("导出返回为空")
                val savedPath = r.str("path")?.takeIf { it.isNotBlank() } ?: outFile.absolutePath
                resultPath = savedPath
                resultWarning = r.str("warning")
                resultStripped = r.strList("stripped_secrets")
                resultMeta = "${r.long("bytes") ?: 0} 字节" +
                    (r.long("accounts")?.let { " · $it 个账号" } ?: "")
                onExported(savedPath)
                app.toast("备份已导出至应用目录", ToastKind.Ok)
            }.onFailure { app.report(it) }
            busy = false
        }
    }

    TvModalCard("导出备份 (.lpbak)", onClose, width = 540.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
            PanelItem(
                "包含账号凭据",
                sub = "关闭即「仅导出设置」，自动剥离 6 类敏感凭据，可安全分享",
                switch = withAccounts,
                focused = true,
                onClick = { withAccounts = !withAccounts },
            )
            PanelItem(
                "包含软件设置",
                sub = "偏好、自定义弹幕源、主题等（不含 device_id 与 active）",
                switch = withSettings,
                onClick = { withSettings = !withSettings },
            )
            Spacer(Modifier.height(TvSp.x4))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvButton(
                    if (busy) "导出中…" else "导出到应用备份目录",
                    primary = true,
                    enabled = !busy,
                    onClick = { exportToLocalDir() },
                )
                TvButton(
                    "系统选择器导出 (SAF)",
                    enabled = !busy,
                    onClick = {
                        if (!withAccounts && !withSettings) {
                            app.toast("请至少勾选一项导出内容", ToastKind.Error)
                            return@TvButton
                        }
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
                        runCatching { safLauncher.launch("LinPlayer-备份-$stamp.lpbak") }
                            .onFailure { app.toast("此电视未提供系统文件选择器，请使用左侧「导出到应用备份目录」", ToastKind.Info) }
                    },
                )
            }
            if (resultPath != null || resultWarning != null) {
                Column(
                    Modifier.fillMaxWidth().padding(top = TvSp.x8).clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                    verticalArrangement = Arrangement.spacedBy(TvSp.x4),
                ) {
                    resultMeta?.let { TvText("导出完成：$it", t.body, TvC.ok, weight = TvW.semi) }
                    resultPath?.let { TvText("文件路径：$it", t.meta, TvC.fg, maxLines = 4) }
                    resultWarning?.takeIf { it.isNotBlank() }?.let {
                        TvText(it, t.meta, if (withAccounts) TvC.warn else TvC.fg2, maxLines = 3)
                    }
                    if (resultStripped.isNotEmpty()) {
                        val labels = resultStripped.joinToString("、") { SecretLabels[it] ?: it }
                        TvText("已自动剥离：$labels", t.meta, TvC.ok, maxLines = 3)
                    }
                }
            }
        }
    }
}

@Composable
private fun BoxScope.BackupImportPanel(
    initialPath: String,
    onClose: () -> Unit,
) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = tvType

    var pathInput by remember(initialPath) { mutableStateOf(initialPath) }
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<JsonObject?>(null) }
    var sourceContent by remember { mutableStateOf<String?>(null) }
    var sourcePath by remember { mutableStateOf<String?>(null) }
    var importResult by remember { mutableStateOf<String?>(null) }

    fun runPreview(content: String? = null, path: String? = null) {
        if (busy) return
        busy = true
        importResult = null
        scope.launch {
            val req = if (!content.isNullOrBlank()) args("content" to content) else args("path" to path.orEmpty())
            runCatching { app.call("prefs.backupPreview", req).obj() ?: error("预览结果为空") }
                .onSuccess { pv ->
                    sourceContent = content
                    sourcePath = path
                    preview = pv
                }
                .onFailure { app.report(it) }
            busy = false
        }
    }

    val openDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            runCatching {
                val text = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use { stream ->
                        val bytes = stream.readBytes()
                        if (bytes.size > 16 * 1024 * 1024) error("备份文件超过 16MB 安全上限")
                        String(bytes)
                    } ?: error("无法读取所选文件")
                }
                val pv = app.call("prefs.backupPreview", args("content" to text)).obj() ?: error("预览结果为空")
                sourceContent = text
                sourcePath = null
                preview = pv
            }.onFailure { app.report(it) }
            busy = false
        }
    }

    val pv = preview
    if (pv != null) {
        BackupPreviewConfirmCard(
            preview = pv,
            sourceContent = sourceContent,
            sourcePath = sourcePath,
            onCancel = { preview = null },
            onImported = { msg ->
                preview = null
                importResult = msg
            },
        )
        return
    }

    TvModalCard("导入备份 (.lpbak)", onClose, width = 540.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            TvText("支持输入电视本地路径或从系统选择器读取；导入前强制展示预览与细粒度勾选项。", t.meta, TvC.fg3, maxLines = 2)
            TvText("备份文件路径", t.meta, TvC.fg2)
            TvTextField(
                value = pathInput,
                onValueChange = { pathInput = it },
                placeholder = "/storage/.../LinPlayer-备份.lpbak",
                width = 460.dp,
                onSubmit = { if (it.isNotBlank()) runPreview(path = it.trim()) },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvButton(
                    if (busy) "读取预览中…" else "读取并预览",
                    primary = true,
                    focused = true,
                    enabled = !busy,
                    onClick = {
                        val p = pathInput.trim()
                        if (p.isBlank()) {
                            app.toast("请先输入备份文件路径", ToastKind.Error)
                            return@TvButton
                        }
                        runPreview(path = p)
                    },
                )
                TvButton(
                    "系统选择器选取 (SAF)",
                    enabled = !busy,
                    onClick = {
                        runCatching { openDoc.launch(arrayOf("*/*")) }
                            .onFailure { app.toast("此电视未提供系统文件选择器，请直接在上方输入路径", ToastKind.Info) }
                    },
                )
            }
            importResult?.let { msg ->
                Column(Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12)) {
                    TvText(msg, t.body, TvC.ok, maxLines = 3)
                }
            }
        }
    }
}

@Composable
private fun BoxScope.TransferCodePanel(onClose: () -> Unit) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = tvType

    var exportedPayload by remember { mutableStateOf<String?>(null) }
    var exportedWarning by remember { mutableStateOf<String?>(null) }
    var exportedCount by remember { mutableStateOf<Long?>(null) }
    var draftCode by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<JsonObject?>(null) }
    var importResult by remember { mutableStateOf<String?>(null) }

    val pv = preview
    if (pv != null) {
        BackupPreviewConfirmCard(
            preview = pv,
            sourceContent = draftCode.trim(),
            sourcePath = null,
            onCancel = { preview = null },
            onImported = { msg ->
                preview = null
                draftCode = ""
                importResult = msg
            },
        )
        return
    }

    TvModalCard("搬迁口令 (LPSYNC1:)", onClose, width = 560.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            TvText("导出账号搬迁口令（可通过手机遥控页或剪贴板传递）", t.meta, TvC.fg3)
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvButton(
                    if (busy) "生成中…" else "生成搬迁口令",
                    primary = exportedPayload == null,
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            runCatching { app.call("prefs.configExportQr").obj() ?: error("返回为空") }
                                .onSuccess { r ->
                                    exportedPayload = r.str("payload")
                                    exportedWarning = r.str("warning")
                                    exportedCount = r.long("count")
                                }
                                .onFailure { app.report(it) }
                            busy = false
                        }
                    },
                )
                if (!exportedPayload.isNullOrBlank()) {
                    TvButton("复制口令", onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("LinPlayer Transfer", exportedPayload))
                        app.toast("已复制到剪贴板", ToastKind.Ok)
                    })
                }
            }
            exportedPayload?.let { payload ->
                Column(
                    Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                    verticalArrangement = Arrangement.spacedBy(TvSp.x6),
                ) {
                    exportedWarning?.takeIf { it.isNotBlank() }?.let {
                        TvText(it, t.meta, TvC.warn, maxLines = 2)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12), verticalAlignment = Alignment.CenterVertically) {
                        if (payload.length <= 2000) QrImage(payload, 128.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TvSp.x4)) {
                            TvText("包含 ${exportedCount ?: 0} 个服务器账号", t.body, TvC.fg, weight = TvW.semi)
                            TvText(payload.take(180) + if (payload.length > 180) "…" else "", t.meta, TvC.fg3, maxLines = 4, mono = true)
                        }
                    }
                }
            }

            Spacer(Modifier.height(TvSp.x4))
            TvText("导入搬迁口令（粘贴 LPSYNC1: 文本，预览确认后再合并）", t.meta, TvC.fg3)
            TvTextField(
                value = draftCode,
                onValueChange = { draftCode = it },
                placeholder = "LPSYNC1:...",
                width = 480.dp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvButton("从剪贴板粘贴", onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val txt = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                    if (txt.isBlank()) app.toast("剪贴板为空", ToastKind.Info)
                    else { draftCode = txt; app.toast("已粘贴口令文本", ToastKind.Ok) }
                })
                TvButton(
                    if (busy) "解析预览中…" else "解析并预览",
                    primary = true,
                    enabled = !busy,
                    onClick = {
                        val trimmed = draftCode.trim()
                        if (trimmed.isBlank()) {
                            app.toast("请先输入或粘贴 LPSYNC1: 口令", ToastKind.Error)
                            return@TvButton
                        }
                        busy = true
                        scope.launch {
                            runCatching { app.call("prefs.backupPreview", args("content" to trimmed)).obj() ?: error("预览结果为空") }
                                .onSuccess { preview = it }
                                .onFailure { app.report(it) }
                            busy = false
                        }
                    },
                )
            }
            importResult?.let { msg ->
                Column(Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12)) {
                    TvText(msg, t.body, TvC.ok, maxLines = 3)
                }
            }
        }
    }
}

@Composable
private fun BoxScope.BackupPreviewConfirmCard(
    preview: JsonObject,
    sourceContent: String?,
    sourcePath: String?,
    onCancel: () -> Unit,
    onImported: (String) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType

    val hasAccounts = preview.bool("has_accounts") || (preview.long("accounts") ?: 0L) > 0L
    val hasPrefs = preview.bool("has_prefs")
    val hasDanmaku = preview.bool("has_danmaku")
    val hasProxy = preview.bool("has_proxy")
    val hasSync = preview.bool("has_sync_accounts")
    val hasCompanion = preview.bool("has_companion")
    val hasTheme = preview.bool("has_theme")

    var selAccounts by remember(preview) { mutableStateOf(hasAccounts) }
    var selPrefs by remember(preview) { mutableStateOf(hasPrefs) }
    var selDanmaku by remember(preview) { mutableStateOf(hasDanmaku) }
    var selProxy by remember(preview) { mutableStateOf(hasProxy) }
    var selSync by remember(preview) { mutableStateOf(hasSync) }
    var selCompanion by remember(preview) { mutableStateOf(hasCompanion) }
    var selTheme by remember(preview) { mutableStateOf(hasTheme) }
    var busy by remember { mutableStateOf(false) }

    val from = preview.str("from")?.takeIf { it.isNotBlank() } ?: "未知来源"
    val expTime = preview.long("export_time") ?: 0L
    val expLabel = if (expTime > 0L) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(expTime * 1000L))
    } else "未记录"
    val accCount = preview.long("accounts") ?: 0L
    val accNames = preview.strList("account_names")
    val warnings = preview.strList("warnings")

    TvModalCard("确认合并导入", onCancel, width = 560.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
            Column(
                Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                verticalArrangement = Arrangement.spacedBy(TvSp.x4),
            ) {
                TvText("来源端：$from · 导出时间：$expLabel", t.body, TvC.fg, weight = TvW.semi)
                TvText("合并策略：原位合并，保留本机已有元数据、备用线与当前活跃服务器。", t.meta, TvC.fg2, maxLines = 2)
                if (accNames.isNotEmpty()) {
                    TvText("账号预览（共 $accCount 个）：${accNames.joinToString("、")}", t.meta, TvC.acc, maxLines = 3)
                }
                warnings.forEach { w ->
                    TvText("⚠ $w", t.meta, TvC.warn, maxLines = 3)
                }
            }

            TvText("请选择要恢复的内容（细粒度勾选）", t.meta, TvC.fg3, Modifier.padding(top = TvSp.x4))
            if (hasAccounts) PanelItem("服务器账号（$accCount 个）", switch = selAccounts, onClick = { selAccounts = !selAccounts })
            if (hasPrefs) PanelItem("全局偏好设置", switch = selPrefs, onClick = { selPrefs = !selPrefs })
            if (hasDanmaku) PanelItem("弹幕源", switch = selDanmaku, onClick = { selDanmaku = !selDanmaku })
            if (hasProxy) PanelItem("网络代理配置", switch = selProxy, onClick = { selProxy = !selProxy })
            if (hasSync) PanelItem("第三方同步账号（Trakt / Bangumi）", switch = selSync, onClick = { selSync = !selSync })
            if (hasCompanion) PanelItem("手机扫码遥控开关", switch = selCompanion, onClick = { selCompanion = !selCompanion })
            if (hasTheme) PanelItem("界面主题", switch = selTheme, onClick = { selTheme = !selTheme })

            Spacer(Modifier.height(TvSp.x8))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                TvButton("取消", focused = true, enabled = !busy, onClick = onCancel)
                TvButton(
                    if (busy) "正在合并导入…" else "确认合并导入",
                    primary = true,
                    enabled = !busy,
                    onClick = {
                        val anySettings = selPrefs || selDanmaku || selProxy || selSync || selCompanion || selTheme
                        if (!selAccounts && !anySettings) {
                            app.toast("请至少勾选一项要导入的内容", ToastKind.Error)
                            return@TvButton
                        }
                        busy = true
                        scope.launch {
                            val sections = args(
                                "accounts" to selAccounts,
                                "prefs" to selPrefs,
                                "danmaku_sources" to selDanmaku,
                                "proxy" to selProxy,
                                "sync_accounts" to selSync,
                                "companion" to selCompanion,
                                "theme" to selTheme,
                            )
                            val payload = linkedMapOf<String, JsonElement>(
                                "accounts" to JsonPrimitive(selAccounts),
                                "settings" to JsonPrimitive(anySettings),
                                "sections" to sections,
                            )
                            if (!sourceContent.isNullOrBlank()) payload["content"] = JsonPrimitive(sourceContent)
                            else if (!sourcePath.isNullOrBlank()) payload["path"] = JsonPrimitive(sourcePath)
                            runCatching { app.call("prefs.backupImport", JsonObject(payload)).obj() ?: error("导入返回为空") }
                                .onSuccess { r ->
                                    val imp = r.long("imported") ?: 0L
                                    val sk = r.long("skipped") ?: 0L
                                    val tot = r.long("total") ?: 0L
                                    val sr = r.bool("settings_restored")
                                    val msg = buildString {
                                        append("已合并导入：账号 $imp 个")
                                        if (sk > 0L) append("（跳过损坏 $sk 条）")
                                        append("，现有共 $tot 个。")
                                        if (sr) append("软件设置已还原，重启后全部生效。")
                                    }
                                    app.toast("导入成功", ToastKind.Ok)
                                    onImported(msg)
                                }
                                .onFailure { app.report(it) }
                            busy = false
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun AboutGroup(overlay: Overlay) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mihomo by MihomoManager.state.collectAsStateWithLifecycle()
    var s by remember { mutableStateOf<JsonObject?>(null) }
    var appProxyType by remember { mutableStateOf("none") }
    var checking by remember { mutableStateOf(false) }
    var checkHint by remember { mutableStateOf<String?>(null) }
    var checkFailed by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        MihomoManager.init(ctx)
        launch { s = runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj() }
        launch { appProxyType = runCatching { app.call("prefs.getProxy") }.getOrNull().obj().str("type") ?: "none" }
    }

    fun updateSettings(patch: JsonObject, onOk: (() -> Unit)? = null) {
        val old = s
        s = JsonObject((s ?: JsonObject(emptyMap())) + patch)
        scope.launch {
            runCatching { app.call("prefs.setUpdateSettings", patch) }
                .onSuccess {
                    runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj()?.let { s = it }
                    onOk?.invoke()
                }
                .onFailure {
                    s = old
                    app.report(it)
                }
        }
    }

    val cur = s
    val currentVersion = cur.str("current_version")?.takeIf { it.isNotBlank() } ?: xyz.linplayer.shared.BuildConfig.VERSION_NAME
    Column {
        Group("版本")
        PanelItem("当前版本", value = currentVersion, enabled = false)
        if (cur == null) { SkelRows(3); return@Column }
        val channel = cur.str("channel") ?: "stable"
        val auto = cur.bool("auto_check")
        val proxy = cur.str("proxy")?.trim().orEmpty()
        val presets = cur.strList("proxies")
        val ignoredVer = cur.str("ignored_version")?.trim().orEmpty()
        val hasAppProxy = mihomo.config.enabled || (appProxyType.isNotBlank() && appProxyType != "none")
        val proxyHint = if (hasAppProxy) {
            "已开启软件网络 / Mihomo 代理，更新优先走软件代理直连；未开启或仍超时可配 GitHub 加速镜像"
        } else {
            "未开启软件代理时，可配置 GitHub 加速镜像提升检查与下载成功率"
        }
        val proxyLabel = when {
            proxy.isEmpty() -> "直连"
            else -> runCatching { java.net.URI(proxy).host }.getOrNull()?.takeIf { !it.isNullOrBlank() } ?: proxy
        }

        Group("更新")
        PanelItem(
            "更新渠道",
            value = if (channel == "prerelease") "预览版" else "正式版",
            chevron = true,
            modifier = Modifier.memo("set.channel"),
            onClick = {
                overlay.pick("更新渠道", listOf("正式版" to "stable", "预览版" to "prerelease"), channel) { next ->
                    updateSettings(args("channel" to next))
                }
            },
        )
        PanelItem(
            "自动检查更新",
            sub = "默认关着 —— 这是个会自己联网的行为",
            switch = auto,
            modifier = Modifier.memo("set.autocheck"),
            onClick = { updateSettings(args("auto_check" to !auto)) },
        )
        PanelItem(
            "GitHub 更新代理",
            sub = if (proxy.isEmpty()) proxyHint else "$proxy · $proxyHint",
            value = proxyLabel,
            chevron = true,
            modifier = Modifier.memo("set.updproxy"),
            onClick = {
                overlay.open {
                    UpdateProxyPanel(
                        current = proxy,
                        presets = presets,
                        hasAppProxy = hasAppProxy,
                        onClose = { overlay.close() },
                        onSaved = { saved ->
                            s = JsonObject((s ?: JsonObject(emptyMap())) + ("proxy" to JsonPrimitive(saved)))
                            overlay.close()
                        },
                    )
                }
            },
        )
        if (ignoredVer.isNotEmpty()) {
            PanelItem(
                "恢复此版本提醒",
                sub = "已忽略版本 $ignoredVer，点击后下次自动检查将重新提醒",
                value = ignoredVer,
                modifier = Modifier.memo("set.unignore"),
                onClick = {
                    updateSettings(args("ignored_version" to "")) {
                        app.toast("已恢复版本 $ignoredVer 的更新提醒", ToastKind.Ok)
                    }
                },
            )
        }
        // 三种结果分开说【继承 PC A-5】：检查失败与已是最新严格区分
        PanelItem(
            if (checking) "正在检查…" else "立即检查更新",
            sub = checkHint,
            modifier = Modifier.memo("set.check"),
            onClick = {
                if (checking) return@PanelItem
                checking = true
                checkHint = "正在联系更新服务器…"
                checkFailed = false
                scope.launch {
                    runCatching { app.call("system.checkUpdate", args("force" to true, "variant" to "tv")) }
                        .onSuccess { r ->
                            val o = r.obj()
                            val curVer = o.str("current")?.takeIf { it.isNotBlank() } ?: currentVersion
                            if (o.bool("has_update")) {
                                val u = o?.get("update").obj()
                                val ver = u.str("version")?.takeIf { it.isNotBlank() } ?: u.str("tag").orEmpty()
                                checkFailed = false
                                checkHint = "发现新版本 $ver"
                                if (u != null) {
                                    overlay.open {
                                        UpdateDialog(
                                            u = u,
                                            onClose = { overlay.close() },
                                            onIgnored = { tag ->
                                                s = JsonObject((s ?: JsonObject(emptyMap())) + ("ignored_version" to JsonPrimitive(tag)))
                                                checkHint = "已忽略版本 $tag"
                                            },
                                        )
                                    }
                                } else {
                                    app.toast("发现新版本，但更新信息为空，请稍后重试", ToastKind.Error)
                                }
                            } else {
                                checkFailed = false
                                checkHint = "已是最新版本（$curVer）"
                                app.toast("已经是最新版本（$curVer）", ToastKind.Ok)
                            }
                        }
                        .onFailure { e ->
                            val reason = (e as? xyz.linplayer.app.core.CoreException)?.advice?.takeIf { it.isNotBlank() }
                                ?: e.message?.takeIf { it.isNotBlank() }
                                ?: "网络错误或服务不可达"
                            checkFailed = true
                            checkHint = "检查失败：$reason"
                            app.toast("检查失败：$reason", ToastKind.Error)
                        }
                    checking = false
                }
            },
        )
        if (checkFailed && !checkHint.isNullOrBlank()) {
            TvText(
                checkHint.orEmpty(),
                tvType.meta,
                androidx.compose.ui.graphics.Color(0xFFF28B82),
                Modifier.padding(start = TvSp.x16, end = TvSp.x16, top = TvSp.x2),
                maxLines = 4,
            )
        }
    }
}

@Composable
private fun BoxScope.UpdateProxyPanel(
    current: String,
    presets: List<String>,
    hasAppProxy: Boolean,
    onClose: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var custom by remember(current) { mutableStateOf(current) }
    var saving by remember { mutableStateOf(false) }
    var errMsg by remember { mutableStateOf<String?>(null) }

    fun saveProxy(raw: String) {
        if (saving) return
        val clean = raw.trim()
        saving = true
        errMsg = null
        scope.launch {
            runCatching { app.call("prefs.setUpdateSettings", args("proxy" to clean)) }
                .onSuccess {
                    saving = false
                    app.toast(if (clean.isEmpty()) "已切换为直连" else "已保存 GitHub 更新代理", ToastKind.Ok)
                    onSaved(clean)
                }
                .onFailure { e ->
                    saving = false
                    val msg = (e as? xyz.linplayer.app.core.CoreException)?.advice?.takeIf { it.isNotBlank() }
                        ?: e.message?.takeIf { it.isNotBlank() }
                        ?: "代理地址校验失败"
                    errMsg = msg
                    app.toast(msg, ToastKind.Error)
                }
        }
    }

    TvSidePanel("GitHub 更新代理", onClose) {
        PanelItem(
            "代理说明",
            sub = if (hasAppProxy) {
                "当前已开启软件网络代理或内置 Mihomo 代理，更新将优先走软件代理直连官方 GitHub；如遇超时再选加速镜像。"
            } else {
                "未开启软件代理时，可选择或输入 https:// GitHub 加速镜像，仅用于更新检查与下载（仍强制 SHA-256 校验）。"
            },
            enabled = false,
        )
        PanelGroup("内置预设")
        val isCustomCurrent = current.isNotEmpty() && current !in presets
        PanelItem(
            "直连（不使用镜像）",
            selected = current.isEmpty(),
            check = true,
            focused = current.isEmpty() || isCustomCurrent,
            onClick = { if (!saving) saveProxy("") },
        )
        presets.forEach { preset ->
            PanelItem(
                preset,
                selected = current == preset,
                check = true,
                focused = current == preset,
                onClick = { if (!saving) saveProxy(preset) },
            )
        }
        PanelGroup("自定义地址（仅支持 https://）")
        Box(Modifier.padding(horizontal = TvSp.x6)) {
            TvTextField(
                value = custom,
                onValueChange = { custom = it; errMsg = null },
                placeholder = "https://gh-proxy.com",
                width = 218.dp,
                onSubmit = { if (!saving) saveProxy(it) },
            )
        }
        Spacer(Modifier.height(TvSp.x8))
        Box(Modifier.padding(horizontal = TvSp.x6)) {
            TvButton(
                if (saving) "正在校验保存…" else "应用自定义地址",
                primary = true,
                onClick = { if (!saving) saveProxy(custom) },
            )
        }
        errMsg?.let { msg ->
            Spacer(Modifier.height(TvSp.x8))
            TvText(
                msg,
                tvType.meta,
                androidx.compose.ui.graphics.Color(0xFFF28B82),
                Modifier.padding(horizontal = TvSp.x6),
                maxLines = 4,
            )
        }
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

// ---------------------------------------------------------------- 刮削与 AI

private val ScrapeAiModes = listOf(
    "关闭（仅本地规则 + TMDB）" to "off",
    "兜底（规则未识别时调用 AI）" to "fallback",
    "始终（优先使用 AI 辅助识别）" to "always",
)

@Composable
private fun ScrapeAiGroup(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var cfg by remember { mutableStateOf<JsonObject?>(null) }
    var refreshingRules by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        cfg = runCatching { app.call("localmedia.getSettings") }.getOrNull().obj()
            ?: args("threads" to 2, "ai_mode" to "fallback", "ai_model_override" to "", "rules_url" to "", "rules_version" to "")
    }

    fun updateSettings(vararg pairs: Pair<String, Any>) {
        val prev = cfg
        val patch = args(*pairs)
        if (prev != null) cfg = JsonObject(prev + patch)
        scope.launch {
            runCatching { app.call("localmedia.setSettings", patch) }
                .onSuccess { res -> res.obj()?.let { cfg = it } }
                .onFailure { e ->
                    cfg = prev
                    app.report(e)
                }
        }
    }

    Column {
        Group("本地与网盘刮削")
        val c = cfg
        if (c == null) {
            SkelRows(4)
        } else {
            val threads = (c.long("threads") ?: 2L).toInt().coerceIn(2, 12)
            val aiMode = c.str("ai_mode")?.takeIf { it in listOf("off", "fallback", "always") } ?: "fallback"
            val modelOverride = c.str("ai_model_override").orEmpty()
            val rulesUrl = c.str("rules_url").orEmpty()
            val rulesVer = c.str("rules_version")?.takeIf { it.isNotBlank() } ?: "内置默认"
            val rulesUpdated = c.long("rules_updated_at")?.takeIf { it > 0 }?.let { ts ->
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ts * 1000L))
            }

            PanelItem(
                "扫描并发线程",
                value = "$threads 线程",
                sub = "可调范围 2~12；网盘源建议保持 2~4 以降低风控限流风险",
                step = true,
                modifier = Modifier.memo("set.scrape.threads"),
                onStep = { d ->
                    val next = (threads + d).coerceIn(2, 12)
                    if (next != threads) updateSettings("threads" to next)
                },
                onClick = {
                    val opts = (2..12).map { "$it 线程" to it }
                    overlay.pick("扫描并发线程", opts, threads) { picked ->
                        if (picked != threads) updateSettings("threads" to picked)
                    }
                },
            )

            Group("AI 智能识别")
            PanelItem(
                "AI 刮削模式",
                value = ScrapeAiModes.firstOrNull { it.second == aiMode }?.first ?: aiMode,
                sub = "复用 AI 翻译模型配置；用于非规范命名文件夹的批量片名识别",
                chevron = true,
                modifier = Modifier.memo("set.scrape.aimode"),
                onClick = {
                    overlay.pick("AI 刮削模式", ScrapeAiModes, aiMode) { picked ->
                        if (picked != aiMode) updateSettings("ai_mode" to picked)
                    }
                },
            )
            PanelItem(
                "AI 模型覆盖",
                value = modelOverride.ifBlank { "跟随全局默认" },
                sub = "留空则使用全局 AI 配置中的默认模型（支持手机伴侣输文字）",
                chevron = true,
                modifier = Modifier.memo("set.scrape.aimodel"),
                onClick = {
                    overlay.open {
                        var draft by remember { mutableStateOf(modelOverride) }
                        TvSidePanel("AI 模型覆盖", { overlay.close() }) {
                            Box(Modifier.padding(horizontal = TvSp.x6)) {
                                TvTextField(
                                    draft,
                                    { draft = it },
                                    "如 gpt-4o-mini / deepseek-chat",
                                    218.dp,
                                    Modifier.memo("set.scrape.aimodel.in", initial = true),
                                )
                            }
                            PanelItem("保存", onClick = {
                                overlay.close()
                                updateSettings("ai_model_override" to draft.trim())
                                app.toast("已保存 AI 模型配置", ToastKind.Ok)
                            })
                            if (modelOverride.isNotBlank()) {
                                PanelItem("清空并恢复默认", onClick = {
                                    overlay.close()
                                    updateSettings("ai_model_override" to "")
                                    app.toast("已恢复全局默认模型", ToastKind.Ok)
                                })
                            }
                        }
                    }
                },
            )

            Group("云端规则包")
            PanelItem(
                "当前规则包版本",
                value = rulesVer,
                sub = rulesUpdated?.let { "上次更新：$it" } ?: "用于解析片名、剧集季集号、分辨率与动态范围标签",
                enabled = false,
            )
            PanelItem(
                if (refreshingRules) "正在更新规则包…" else "更新规则包",
                sub = "在线拉取最新命名解析规则，无需升级客户端",
                enabled = !refreshingRules,
                modifier = Modifier.memo("set.scrape.refresh"),
                onClick = {
                    refreshingRules = true
                    scope.launch {
                        runCatching { app.call("localmedia.refreshRules") }
                            .onSuccess { res ->
                                val o = res.obj()
                                val ver = o.str("version").orEmpty()
                                val updated = o.bool("updated")
                                cfg = runCatching { app.call("localmedia.getSettings") }.getOrNull().obj() ?: cfg
                                app.toast(
                                    if (updated) "规则包已更新至 $ver" else "当前已是最新规则包（$ver）",
                                    ToastKind.Ok,
                                )
                            }
                            .onFailure { app.report(it) }
                        refreshingRules = false
                    }
                },
            )
            PanelItem(
                "自定义规则包地址",
                value = rulesUrl.ifBlank { "默认官方源" },
                sub = "留空使用内置默认地址（支持手机伴侣输文字）",
                chevron = true,
                modifier = Modifier.memo("set.scrape.rulesurl"),
                onClick = {
                    overlay.open {
                        var draft by remember { mutableStateOf(rulesUrl) }
                        TvSidePanel("自定义规则包地址", { overlay.close() }) {
                            Box(Modifier.padding(horizontal = TvSp.x6)) {
                                TvTextField(
                                    draft,
                                    { draft = it },
                                    "https://…/rules.json",
                                    218.dp,
                                    Modifier.memo("set.scrape.rulesurl.in", initial = true),
                                )
                            }
                            PanelItem("保存", onClick = {
                                overlay.close()
                                updateSettings("rules_url" to draft.trim())
                                app.toast("已保存规则包地址", ToastKind.Ok)
                            })
                            if (rulesUrl.isNotBlank()) {
                                PanelItem("恢复默认地址", onClick = {
                                    overlay.close()
                                    updateSettings("rules_url" to "")
                                    app.toast("已恢复默认规则包地址", ToastKind.Ok)
                                })
                            }
                        }
                    }
                },
            )
        }
    }
}
