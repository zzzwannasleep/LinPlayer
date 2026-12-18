package xyz.linplayer.app.ui.pages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.Logs
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.Report
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim2
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpDialog
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.OptRow
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.components.StepperRow
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.components.rememberScrolled
import xyz.linplayer.app.ui.plugin.PhonePluginSections
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

// ---------------------------------------------------------------- Monochrome Gallery 设置基础件

@Composable
internal fun SettingsGroup(m: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        m.fillMaxWidth()
            .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.78f, border = true)
    ) {
        content()
    }
}

@Composable
internal fun InsetHairline(inset: Dp = Sp.x16) {
    Hairline(Modifier.padding(start = inset))
}

@Composable
internal fun GroupLabel(t: String) {
    Text(
        text = t,
        color = Lp.colors.fg3,
        style = Lp.type.meta.copy(fontWeight = FontWeight.Medium),
        modifier = Modifier.padding(start = Sp.x16 + Sp.x4, top = Sp.x20, bottom = Sp.x8),
    )
}

/**
 * 紧凑 52dp 设置行：主标签（Body / fg）+ 次要说明或右侧摘要（Meta / fg2-fg3）+ 开关/右箭头。
 */
@Composable
internal fun SettingsRow(
    label: String,
    m: Modifier = Modifier,
    icon: ImageVector? = null,
    sub: String? = null,
    value: String? = null,
    numericValue: Boolean = false,
    valueColor: Color? = null,
    switch: Boolean? = null,
    arrow: Boolean = switch == null,
    danger: Boolean = false,
    onSwitch: ((Boolean) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val c = Lp.colors
    val showArrow = if (switch != null) false else arrow
    Row(
        m.fillMaxWidth()
            .heightIn(min = 52.dp)
            .then(if (onClick != null) Modifier.pressable(onClick) else Modifier)
            .padding(horizontal = Sp.x16, vertical = Sp.x8),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(19.dp), tint = if (danger) c.bad else c.fg2)
            Spacer(Modifier.width(Sp.x12))
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                color = if (danger) c.bad else c.fg,
                style = Lp.type.body,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (sub != null) {
                Text(
                    text = sub,
                    color = c.fg3,
                    style = Lp.type.meta,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = Sp.x2),
                )
            }
        }
        if (value != null) {
            Text(
                text = value,
                color = valueColor ?: c.fg2,
                style = if (numericValue) Lp.type.metaNum else Lp.type.meta,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = Sp.x10),
            )
        }
        when {
            switch != null -> Switch(
                checked = switch,
                onCheckedChange = onSwitch,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = c.ok,
                    checkedThumbColor = Color.White,
                    uncheckedTrackColor = c.s3,
                    uncheckedThumbColor = c.fg2,
                    uncheckedBorderColor = Color.Transparent,
                ),
                modifier = Modifier.padding(start = Sp.x8),
            )
            showArrow -> Icon(
                LpIcons.chevR,
                null,
                Modifier.padding(start = Sp.x6).size(16.dp),
                tint = c.fg3,
            )
        }
    }
}

/** 通用多选项底部抽屉（即点即生效）。 */
@Composable
internal fun OptionPickerSheet(
    title: String,
    options: List<String>,
    current: String,
    onDismiss: () -> Unit,
    onPick: (String) -> Unit,
) {
    LpSheet(onDismiss = onDismiss, title = title) {
        SettingsGroup {
            options.forEachIndexed { idx, opt ->
                if (idx > 0) InsetHairline()
                OptRow(
                    label = opt,
                    selected = opt == current,
                    onClick = {
                        if (opt != current) onPick(opt)
                        onDismiss()
                    },
                )
            }
        }
        Spacer(Modifier.height(Sp.x8))
    }
}

// ---------------------------------------------------------------- 设置一级页（4 组 · 7 项精简分类）

@Composable
fun SettingsPage(nav: NavController) {
    val list = rememberLazyListState()
    val app = LocalApp.current
    val caps by app.caps.collectAsStateWithLifecycle()

    var pluginEntries by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var pluginCount by remember { mutableStateOf<Int?>(null) }
    var danmakuCount by remember { mutableStateOf<Int?>(null) }
    var cacheLabel by remember { mutableStateOf<String?>(null) }
    var syncSummary by remember { mutableStateOf<String?>(null) }
    var updateVer by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        launch {
            pluginEntries = runCatching { app.call("plugin.sidebar") }.getOrNull().arr()
                .mapNotNull { it.obj() }
                .filter { !it.str("page").isNullOrEmpty() }
        }
        launch {
            pluginCount = runCatching { app.call("plugin.list") }.getOrNull().obj()
                ?.get("plugins").arr().size
        }
        launch {
            danmakuCount = runCatching { app.call("danmaku.getDanmakuConfig") }.getOrNull().arr()
                .mapNotNull { it.obj() }.count { !it.bool("official") }
        }
        launch {
            val bytes = runCatching { app.call("system.cacheSize") }.getOrNull().obj().long("bytes")
            cacheLabel = bytes?.let { "%.1f MB".format(it / 1024.0 / 1024.0) }
        }
        launch {
            val tr = runCatching { app.call("sync.traktAccount") }.getOrNull().obj()
            val bg = runCatching { app.call("sync.bangumiAccount") }.getOrNull().obj()
            val connected = buildList {
                if (tr != null && tr.isNotEmpty()) add("Trakt")
                if (bg != null && bg.isNotEmpty()) add("Bangumi")
            }
            syncSummary = if (connected.isEmpty()) "未连接" else connected.joinToString(" · ")
        }
        launch {
            val r = runCatching { app.call("system.checkUpdate") }.getOrNull().obj()
            if (r.bool("has_update")) {
                updateVer = r?.get("update").obj().str("version")
            }
        }
    }

    val engineLabel = if (UiPrefs.engine.value == "exo") "ExoPlayer" else "mpv"
    val themeLabel = when (UiPrefs.theme.value) {
        "dark" -> "深色"
        "light" -> "浅色"
        else -> "跟随系统"
    }
    val shotSummary = buildList {
        if (UiPrefs.shotTime.value) add("时间")
        if (UiPrefs.shotLogo.value) add("艺术字")
    }.joinToString(" · ").ifEmpty { "默认" }
    val danmakuSummary = when (val n = danmakuCount) {
        null -> null
        0 -> "官方源"
        else -> "$n 个自建源"
    }

    LpScaffold("设置", onBack = { nav.popBackStack() }, scrolled = rememberScrolled(list)) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = list,
            contentPadding = PaddingValues(bottom = pad.calculateBottomPadding() + Sp.x26),
        ) {
            item("g-watch") { GroupLabel("观看体验") }
            item("p-watch") {
                SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                    SettingsRow(
                        label = "播放",
                        icon = LpIcons.play,
                        value = engineLabel,
                        arrow = true,
                        onClick = { nav.navigate(Route.SettingsSub("player")) },
                    )
                    InsetHairline(Sp.x48)
                    SettingsRow(
                        label = "弹幕",
                        icon = LpIcons.danmaku,
                        value = danmakuSummary,
                        arrow = true,
                        onClick = { nav.navigate(Route.SettingsSub("danmaku")) },
                    )
                    InsetHairline(Sp.x48)
                    SettingsRow(
                        label = "截屏",
                        icon = LpIcons.camera,
                        value = shotSummary,
                        arrow = true,
                        onClick = { nav.navigate(Route.SettingsSub("shot")) },
                    )
                }
            }

            item("g-personal") { GroupLabel("外观与同步") }
            item("p-personal") {
                SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                    SettingsRow(
                        label = "外观",
                        icon = LpIcons.sun,
                        value = themeLabel,
                        arrow = true,
                        onClick = { nav.navigate(Route.SettingsSub("appearance")) },
                    )
                    InsetHairline(Sp.x48)
                    SettingsRow(
                        label = "同步与内容",
                        icon = LpIcons.sync,
                        value = syncSummary,
                        arrow = true,
                        onClick = { nav.navigate(Route.SettingsSub("sync")) },
                    )
                }
            }

            item("g-ext") { GroupLabel("扩展") }
            item("p-ext") {
                SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                    SettingsRow(
                        label = "插件",
                        icon = LpIcons.plugin,
                        value = pluginCount?.let { "$it 个" },
                        numericValue = true,
                        arrow = true,
                        onClick = { nav.navigate(Route.Plugins()) },
                    )
                    pluginEntries.forEach { e ->
                        InsetHairline(Sp.x48)
                        val eid = e.str("id").orEmpty()
                        val pluginId = eid.substringBeforeLast(':', eid)
                        val page = e.str("page").orEmpty()
                        val title = e.str("title")?.takeIf { t -> t.isNotEmpty() } ?: page
                        SettingsRow(
                            label = title,
                            icon = LpIcons.plugin,
                            arrow = true,
                            onClick = { nav.navigate(Route.PluginPage(pluginId, page, title)) },
                        )
                    }
                }
            }

            item("g-data") { GroupLabel("数据与关于") }
            item("p-data") {
                SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                    SettingsRow(
                        label = "数据与存储",
                        icon = LpIcons.folder,
                        value = cacheLabel,
                        numericValue = true,
                        arrow = true,
                        onClick = { nav.navigate(Route.SettingsSub("storage")) },
                    )
                    InsetHairline(Sp.x48)
                    SettingsRow(
                        label = "关于与更新",
                        icon = LpIcons.info,
                        value = updateVer?.let { "有新版 $it" } ?: caps.version,
                        numericValue = updateVer == null,
                        valueColor = if (updateVer != null) Lp.colors.ok else null,
                        arrow = true,
                        onClick = { nav.navigate(Route.SettingsSub("about")) },
                    )
                }
            }

            item("plugins-sections") { PhonePluginSections("settings") }
        }
    }
}

// ---------------------------------------------------------------- 设置二级页（兼容旧路由分组）

internal fun canonicalSettingsGroup(raw: String): String = when (raw) {
    "player", "mpvconf", "prefetch" -> "player"
    "danmaku" -> "danmaku"
    "shot" -> "shot"
    "appearance" -> "appearance"
    "sync", "blocked" -> "sync"
    "storage", "backup" -> "storage"
    "about", "update" -> "about"
    else -> "about"
}

@Composable
fun SettingsSubPage(nav: NavController, entry: NavBackStackEntry) {
    val route = entry.toRoute<Route.SettingsSub>()
    val group = canonicalSettingsGroup(route.group)
    val list = rememberLazyListState()

    val title = when (group) {
        "player" -> "播放"
        "danmaku" -> "弹幕"
        "shot" -> "截屏"
        "appearance" -> "外观"
        "sync" -> "同步与内容"
        "storage" -> "数据与存储"
        else -> "关于与更新"
    }

    LpScaffold(
        title = title,
        subtitle = "设置",
        onBack = { nav.popBackStack() },
        scrolled = rememberScrolled(list),
    ) { pad ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            state = list,
            contentPadding = PaddingValues(bottom = pad.calculateBottomPadding() + Sp.x26),
        ) {
            item("body") {
                when (group) {
                    "player" -> PlayerPrefsPanel()
                    "danmaku" -> DanmakuSettingsPanel()
                    "shot" -> ShotPanel()
                    "appearance" -> AppearancePanel()
                    "sync" -> SyncAndContentPanel()
                    "storage" -> StorageAndBackupPanel()
                    else -> AboutAndUpdatePanel()
                }
            }
            val anchor = when (group) {
                "appearance" -> "settings.appearance"
                "player" -> "settings.playback"
                "danmaku" -> "settings.danmaku"
                "storage" -> "settings.storage"
                "about" -> "settings.about"
                else -> null
            }
            if (anchor != null) {
                item("plugins-sections") { PhonePluginSections(anchor) }
            }
        }
    }
}

// ---------------------------------------------------------------- 外观

@Composable
private fun AppearancePanel() {
    val ctx = LocalContext.current
    val app = LocalApp.current
    val theme = when (UiPrefs.theme.value) {
        "dark" -> "深色"
        "light" -> "浅色"
        else -> "跟随系统"
    }
    val font = UiPrefs.uiFont.value
    var pickTheme by remember { mutableStateOf(false) }

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = importFont(ctx, uri)
        if (path == null) app.toast("这个文件不是能用的字体", ToastKind.Error)
        else {
            UiPrefs.setFont(ctx, path)
            app.toast("字体已换", ToastKind.Ok)
        }
    }

    Column {
        GroupLabel("主题与壁纸")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "颜色模式",
                sub = "仅影响当前设备，切换即时生效",
                value = theme,
                arrow = true,
                onClick = { pickTheme = true },
            )
            InsetHairline()
            ThemePickerCell()
            InsetHairline()
            WallpaperPickerCell()
        }

        GroupLabel("字体")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "界面字体",
                sub = if (font.isBlank()) "导入 .ttf / .otf 替换全局字体" else font.substringAfterLast('/'),
                value = if (font.isBlank()) "系统默认" else "自定义",
                arrow = true,
                onClick = { pick.launch(arrayOf("*/*")) },
            )
            if (font.isNotBlank()) {
                InsetHairline()
                SettingsRow(
                    label = "恢复默认字体",
                    arrow = false,
                    danger = true,
                    onClick = {
                        UiPrefs.setFont(ctx, "")
                        clearFonts(ctx)
                    },
                )
            }
        }
    }

    if (pickTheme) {
        OptionPickerSheet(
            title = "颜色模式",
            options = listOf("跟随系统", "深色", "浅色"),
            current = theme,
            onDismiss = { pickTheme = false },
            onPick = { v ->
                UiPrefs.setTheme(
                    ctx,
                    when (v) {
                        "深色" -> "dark"
                        "浅色" -> "light"
                        else -> "system"
                    },
                )
            },
        )
    }
}

private fun importFont(ctx: android.content.Context, uri: android.net.Uri): String? = runCatching {
    clearFonts(ctx)
    val dst = java.io.File(ctx.filesDir, "ui-font-" + System.currentTimeMillis() + ".ttf")
    ctx.contentResolver.openInputStream(uri)!!.use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
    if (android.graphics.Typeface.createFromFile(dst) == null) {
        dst.delete()
        return null
    }
    dst.absolutePath
}.getOrNull()

private fun clearFonts(ctx: android.content.Context) {
    ctx.filesDir.listFiles { f -> f.name.startsWith("ui-font-") }?.forEach { it.delete() }
}

// ---------------------------------------------------------------- 播放（内核解码 + 跳过片头尾 + 网络加载 + mpv 配置）

@Composable
private fun PlayerPrefsPanel() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val session by app.session.collectAsStateWithLifecycle()

    // 播放偏好
    var prefs by remember { mutableStateOf<JsonObject?>(null) }
    var pickEngine by remember { mutableStateOf(false) }
    var pickHwdec by remember { mutableStateOf(false) }

    // 网络加载（多线程预取）
    var prefetchLoaded by remember { mutableStateOf(false) }
    var prefetchServers by remember { mutableStateOf<List<String>>(emptyList()) }
    var prefetchLines by remember { mutableStateOf<List<String>>(emptyList()) }
    var activeLineUrl by remember { mutableStateOf<String?>(null) }
    var activeLineEnabled by remember { mutableStateOf(false) }
    var prefetchThreads by remember { mutableStateOf(2.0) }
    var prefetchCacheBytes by remember { mutableStateOf(256L shl 20) }

    // mpv.conf
    var mpvConf by remember { mutableStateOf<JsonObject?>(null) }

    LaunchedEffect(Unit) {
        launch { prefs = runCatching { app.call("player.getPlaybackPrefs") }.getOrNull().obj() }
        launch {
            val o = runCatching { app.call("prefs.getPrefetchSettings") }.getOrNull().obj()
            prefetchServers = o.strList("servers")
            prefetchLines = o.strList("lines")
            val activeLine = o?.get("all_lines").arr()
                .mapNotNull { it.obj() }
                .firstOrNull { it.bool("active") }
            activeLineUrl = activeLine?.str("line_url")?.takeIf { it.isNotBlank() }
            activeLineEnabled = activeLine?.bool("enabled") ?: false
            prefetchThreads = (o.long("threads") ?: 2L).toDouble()
            val cb = o.long("cache_bytes") ?: 0L
            if (cb > 0L) prefetchCacheBytes = cb
            prefetchLoaded = true
        }
        launch { mpvConf = runCatching { app.call("player.getMpvConf") }.getOrNull().obj() }
    }

    fun flip(key: String, v: Boolean) {
        val before = prefs
        prefs = patch(before, key, JsonPrimitive(v))
        scope.launch {
            runCatching { app.call("player.setPlaybackPrefs", args(key to v)) }
                .onSuccess { r -> r.obj()?.let { prefs = it } }
                .onFailure { prefs = before; app.report(it) }
        }
    }

    fun pick(key: String, v: String) {
        val before = prefs
        prefs = patch(before, key, JsonPrimitive(v))
        scope.launch {
            runCatching { app.call("player.setPlaybackPrefs", args(key to v)) }
                .onSuccess { r -> r.obj()?.let { prefs = it } }
                .onFailure { prefs = before; app.report(it) }
        }
    }

    suspend fun pushPrefetch(
        newServers: List<String>,
        newLines: List<String>,
        newThreads: Int,
        sendLines: Boolean,
    ) {
        val body = buildMap<String, kotlinx.serialization.json.JsonElement> {
            put("servers", JsonArray(newServers.map { JsonPrimitive(it) }))
            if (sendLines) {
                put("lines", JsonArray(newLines.map { JsonPrimitive(it) }))
            }
            put("threads", JsonPrimitive(newThreads))
            put("cache_bytes", JsonPrimitive(prefetchCacheBytes.coerceAtLeast(64L shl 20)))
        }
        app.call("prefs.setPrefetchSettings", JsonObject(mapOf("settings" to JsonObject(body))))
    }

    suspend fun pushMpvConf(body: String) {
        runCatching { app.call("player.setMpvConf", args("text" to body)) }
            .onSuccess { r -> mpvConf = r.obj() }
            .onFailure { app.report(it) }
    }

    val pickMpvFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val body = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
                }.getOrNull()
            }
            if (body == null || body.size > (256 shl 10)) {
                app.toast("这个文件读不了，或者根本不是配置文件", ToastKind.Error)
                return@launch
            }
            pushMpvConf(String(body, Charsets.UTF_8))
            app.toast("已导入，重启应用后生效", ToastKind.Ok)
        }
    }

    val shortEngine = if (UiPrefs.engine.value == "exo") "ExoPlayer" else "mpv"
    val longEngine = if (shortEngine == "mpv") "ExoPlayer" else "mpv"
    val hwdecLabel = if (prefs.str("hwdec") == "no") "关闭" else "自动"
    val curServer = session?.server
    val prefetchOn = if (activeLineUrl != null) activeLineEnabled else (curServer != null && curServer in prefetchServers)
    val mpvText = mpvConf.str("text").orEmpty()
    val mpvActive = mpvConf.bool("active")

    Column {
        GroupLabel("内核与解码")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "播放键短按内核",
                sub = "长按播放键自动使用 $longEngine",
                value = shortEngine,
                arrow = true,
                onClick = { pickEngine = true },
            )
            InsetHairline()
            SettingsRow(
                label = "硬件解码",
                sub = "少数机型花屏或绿屏时可关闭",
                value = hwdecLabel,
                arrow = true,
                onClick = { pickHwdec = true },
            )
            InsetHairline()
            SettingsRow(
                label = "杜比视界自动软解",
                sub = "DoVi 片源走硬解偏色时自动切软解",
                switch = prefs.bool("dolby_auto_sw"),
                onSwitch = { flip("dolby_auto_sw", it) },
            )
        }

        GroupLabel("跳过片头片尾")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "跳过片头",
                switch = prefs.bool("skip_intro"),
                onSwitch = { flip("skip_intro", it) },
            )
            InsetHairline()
            SettingsRow(
                label = "跳过片尾",
                switch = prefs.bool("skip_outro"),
                onSwitch = { flip("skip_outro", it) },
            )
            InsetHairline()
            SettingsRow(
                label = "到了就自动跳",
                sub = "关闭时仅弹出「跳过」按钮由你确认",
                switch = prefs.bool("skip_auto"),
                onSwitch = { flip("skip_auto", it) },
            )
        }

        GroupLabel("网络加载")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "对当前服务器开启多线程加载",
                sub = "收益取决于服务端是否允许并发连接",
                switch = prefetchOn,
                onSwitch = { v ->
                    if (!prefetchLoaded) return@SettingsRow
                    val srv = curServer
                    val line = activeLineUrl
                    if (srv == null && line == null) return@SettingsRow
                    val oldServers = prefetchServers
                    val oldLines = prefetchLines
                    val oldEnabled = activeLineEnabled
                    val nextServers = if (srv != null) {
                        if (v) (prefetchServers + srv).distinct() else prefetchServers - srv
                    } else prefetchServers
                    val touchLines = line != null && (prefetchLines.isNotEmpty() || !v)
                    val nextLines = if (touchLines) {
                        if (v) (prefetchLines + line).distinct() else prefetchLines - line
                    } else prefetchLines
                    prefetchServers = nextServers
                    prefetchLines = nextLines
                    activeLineEnabled = v
                    scope.launch {
                        runCatching {
                            pushPrefetch(nextServers, nextLines, prefetchThreads.toInt(), sendLines = touchLines)
                        }.onFailure {
                            prefetchServers = oldServers
                            prefetchLines = oldLines
                            activeLineEnabled = oldEnabled
                            app.report(it)
                        }
                    }
                },
            )
            InsetHairline()
            StepperRow(
                "并发连接数",
                prefetchThreads,
                2.0,
                4.0,
                1.0,
                { v ->
                    if (!prefetchLoaded) return@StepperRow
                    val before = prefetchThreads
                    prefetchThreads = v
                    scope.launch {
                        runCatching {
                            pushPrefetch(prefetchServers, prefetchLines, v.toInt(), sendLines = prefetchLines.isNotEmpty())
                        }.onFailure { prefetchThreads = before; app.report(it) }
                    }
                },
                sub = "支持 2~4，越界核心层会拒绝并回滚",
                fmt = { it.toInt().toString() },
            )
        }

        GroupLabel("高级 · mpv 配置")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "当前配置",
                value = if (mpvActive) "${mpvText.lineSequence().count()} 行" else "未导入",
                numericValue = mpvActive,
                arrow = false,
            )
            InsetHairline()
            SettingsRow(
                label = "导入 mpv.conf",
                sub = "仅对 mpv 内核有效，重启应用后生效",
                arrow = true,
                onClick = { pickMpvFile.launch(arrayOf("*/*")) },
            )
            if (mpvActive) {
                InsetHairline()
                SettingsRow(
                    label = "清除配置",
                    sub = "恢复出厂默认参数，重启应用后生效",
                    arrow = false,
                    danger = true,
                    onClick = { scope.launch { pushMpvConf("") } },
                )
            }
        }
        if (mpvActive && mpvText.isNotBlank()) {
            Spacer(Modifier.height(Sp.x10))
            SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                Text(
                    mpvText.lineSequence().take(20).joinToString("\n"),
                    Modifier.padding(Sp.x12),
                    color = Lp.colors.fg2,
                    fontSize = 12.sp,
                )
            }
        }
    }

    if (pickEngine) {
        OptionPickerSheet(
            title = "播放键短按内核",
            options = listOf("mpv", "ExoPlayer"),
            current = shortEngine,
            onDismiss = { pickEngine = false },
            onPick = { v -> UiPrefs.setEngine(ctx, if (v == "ExoPlayer") "exo" else "mpv") },
        )
    }
    if (pickHwdec) {
        OptionPickerSheet(
            title = "硬件解码",
            options = listOf("自动", "关闭"),
            current = hwdecLabel,
            onDismiss = { pickHwdec = false },
            onPick = { v -> pick("hwdec", if (v == "关闭") "no" else "auto-safe") },
        )
    }
}

private fun patch(o: JsonObject?, key: String, v: JsonPrimitive): JsonObject =
    JsonObject((o ?: JsonObject(emptyMap())).toMutableMap().apply { put(key, v) })

// ---------------------------------------------------------------- 弹幕

@Composable
private fun DanmakuSettingsPanel() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var official by remember { mutableStateOf<JsonObject?>(null) }
    var sources by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var words by remember { mutableStateOf("") }
    var userCount by remember { mutableStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    var editWords by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        launch { official = runCatching { app.call("danmaku.getOfficialDanmaku") }.getOrNull().obj() }
        launch {
            sources = runCatching { app.call("danmaku.getDanmakuConfig") }.getOrNull().arr()
                .mapNotNull { it.obj() }.filter { !it.bool("official") }
        }
        launch {
            val bw = runCatching { app.call("danmaku.getBlockwords") }.getOrNull().obj()
            words = bw?.strList("words").orEmpty().joinToString("\n")
            userCount = bw?.strList("users").orEmpty().size
        }
    }

    suspend fun saveSources(list: List<JsonObject>) {
        runCatching {
            app.call("danmaku.setDanmakuConfig", JsonObject(mapOf("sources" to JsonArray(list))))
        }.onFailure { app.report(it) }
        reload++
    }

    val importXml = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val xml = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use {
                        val b = it.readBytes()
                        if (b.size > 8 * 1024 * 1024) error("这个文件太大，不像屏蔽表") else String(b)
                    }
                } ?: error("读不出这个文件")
                val r = app.call("danmaku.importBlocklist", args("xml" to xml)).obj()
                app.toast(
                    "导入 ${r.long("total_words") ?: 0} 个词、${r.long("total_users") ?: 0} 个用户",
                    ToastKind.Ok,
                )
                reload++
            }.onFailure { app.report(it) }
        }
    }

    Column {
        GroupLabel("官方源")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "弹弹Play 官方源",
                value = if (official.bool("enabled")) "可用" else "不可用",
                sub = if (official.bool("enabled")) null else official.str("reason"),
                arrow = false,
            )
        }
        GroupLabel("自建源")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            if (sources.isEmpty()) {
                SettingsRow("还没有自建源", arrow = false)
            }
            sources.forEachIndexed { i, src ->
                if (i > 0) InsetHairline()
                SourceRow(
                    name = src.str("name") ?: "(没名字)",
                    url = src.str("api_url") ?: "",
                    canUp = i > 0,
                    canDown = i < sources.lastIndex,
                    onMove = { d -> scope.launch { saveSources(sources.moved(i, i + d)) } },
                    onDelete = {
                        scope.launch { saveSources(sources.filterIndexed { j, _ -> j != i }) }
                    },
                )
            }
        }
        Box(Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12)) {
            LpButton("添加自建源", onClick = { adding = true }, m = Modifier.fillMaxWidth(), kind = BtnKind.Secondary)
        }
        GroupLabel("屏蔽")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "屏蔽词",
                value = "${words.split("\n").count { it.isNotBlank() }} 个",
                numericValue = true,
                arrow = true,
                onClick = { editWords = true },
            )
            InsetHairline()
            SettingsRow(
                label = "屏蔽用户",
                value = "$userCount 个",
                numericValue = true,
                sub = "从弹弹Play 屏蔽表导入",
                arrow = true,
                onClick = { importXml.launch(arrayOf("*/*")) },
            )
        }
    }

    if (adding) {
        AddSourceDialog({ adding = false }) { name, url ->
            scope.launch {
                saveSources(
                    sources + JsonObject(
                        mapOf(
                            "id" to JsonPrimitive("u" + System.currentTimeMillis()),
                            "name" to JsonPrimitive(name.ifBlank { "自建源" }),
                            "api_url" to JsonPrimitive(url.trim()),
                        )
                    )
                )
            }
            adding = false
        }
    }

    if (editWords) {
        BlockwordsDialog(words, { editWords = false }) { ws ->
            scope.launch {
                runCatching {
                    app.call(
                        "danmaku.setBlockwords",
                        JsonObject(mapOf("words" to JsonArray(ws.map { JsonPrimitive(it) }))),
                    )
                }.onSuccess { words = ws.joinToString("\n"); editWords = false }
                    .onFailure { app.report(it) }
            }
        }
    }
}

/** 把第 [from] 项挪到第 [to] 位。越界原样返回。 */
internal fun <T> List<T>.moved(from: Int, to: Int): List<T> {
    if (from !in indices || to !in indices || from == to) return this
    val out = toMutableList()
    out.add(to, out.removeAt(from))
    return out
}

@Composable
private fun SourceRow(
    name: String,
    url: String,
    canUp: Boolean,
    canDown: Boolean,
    onMove: (Int) -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(start = Sp.x16, end = Sp.x6, top = Sp.x6, bottom = Sp.x6),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                name,
                color = Lp.colors.fg,
                style = Lp.type.body,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Dim3(url)
        }
        if (canUp) Box(Modifier.graphicsLayer { rotationZ = 180f }) {
            LpIconButton(LpIcons.chevD, "上移", size = 18) { onMove(-1) }
        }
        if (canDown) LpIconButton(LpIcons.chevD, "下移", size = 18) { onMove(1) }
        LpIconButton(LpIcons.trash, "删除", size = 18) { onDelete() }
    }
}

@Composable
private fun AddSourceDialog(onClose: () -> Unit, onAdd: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    LpDialog(onClose, "添加弹幕源") {
        LpField(name, { name = it }, "弹幕源名字")
        Spacer(Modifier.height(Sp.x10))
        LpField(url, { url = it }, "弹幕源链接")
        Spacer(Modifier.height(Sp.x16))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("添加", { if (url.isNotBlank()) onAdd(name, url) }, Modifier.weight(1f))
        }
    }
}

@Composable
private fun BlockwordsDialog(init: String, onClose: () -> Unit, onSave: (List<String>) -> Unit) {
    var draft by remember { mutableStateOf(init) }
    LpDialog(onClose, "屏蔽词") {
        LpField(draft, { draft = it }, "一行一个", lines = 8)
        Spacer(Modifier.height(Sp.x16))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("保存", {
                onSave(draft.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.distinct())
            }, Modifier.weight(1f))
        }
    }
}

// ---------------------------------------------------------------- 截屏

@Composable
private fun ShotPanel() {
    val ctx = LocalContext.current
    val p = UiPrefs
    var pickTimeCorner by remember { mutableStateOf(false) }
    var pickLogoCorner by remember { mutableStateOf(false) }

    Column {
        GroupLabel("水印叠加")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "叠加系统时间",
                switch = p.shotTime.value,
                onSwitch = { v -> p.setShotFlag(ctx, UiPrefs.K_SHOT_TIME, v) },
            )
            if (p.shotTime.value) {
                InsetHairline()
                SettingsRow(
                    label = "时间位置",
                    value = cornerLabel(p.shotTimePos.value),
                    arrow = true,
                    onClick = { pickTimeCorner = true },
                )
            }
            InsetHairline()
            SettingsRow(
                label = "叠加条目艺术字",
                sub = "片名 Logo 图，无 Logo 时不叠加",
                switch = p.shotLogo.value,
                onSwitch = { v -> p.setShotFlag(ctx, UiPrefs.K_SHOT_LOGO, v) },
            )
            if (p.shotLogo.value) {
                InsetHairline()
                SettingsRow(
                    label = "艺术字位置",
                    value = cornerLabel(p.shotLogoPos.value),
                    arrow = true,
                    onClick = { pickLogoCorner = true },
                )
            }
        }

        GroupLabel("保存")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "保存位置",
                sub = "Pictures/LinPlayer（Android 9 及以下落到应用目录）",
                arrow = false,
            )
        }
    }

    if (pickTimeCorner) {
        OptionPickerSheet(
            title = "时间位置",
            options = CORNER_LABELS,
            current = cornerLabel(p.shotTimePos.value),
            onDismiss = { pickTimeCorner = false },
            onPick = { v -> p.setShotPos(ctx, UiPrefs.K_SHOT_TIME_POS, cornerCode(v)) },
        )
    }
    if (pickLogoCorner) {
        OptionPickerSheet(
            title = "艺术字位置",
            options = CORNER_LABELS,
            current = cornerLabel(p.shotLogoPos.value),
            onDismiss = { pickLogoCorner = false },
            onPick = { v -> p.setShotPos(ctx, UiPrefs.K_SHOT_LOGO_POS, cornerCode(v)) },
        )
    }
}

internal val CORNER_LABELS = listOf("左上", "右上", "左下", "右下")

internal fun cornerLabel(code: String) = when (code) {
    "tr" -> "右上"
    "bl" -> "左下"
    "br" -> "右下"
    else -> "左上"
}

internal fun cornerCode(label: String) = when (label) {
    "右上" -> "tr"
    "左下" -> "bl"
    "右下" -> "br"
    else -> "tl"
}

// ---------------------------------------------------------------- 同步与内容（Trakt / Bangumi + 已屏蔽）

@Composable
private fun SyncAndContentPanel() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var trakt by remember { mutableStateOf<JsonObject?>(null) }
    var bangumi by remember { mutableStateOf<JsonObject?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var device by remember { mutableStateOf<JsonObject?>(null) }
    var bgmUrl by remember { mutableStateOf("") }
    var bgmToken by remember { mutableStateOf("") }

    var blockedItems by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var blockedLoaded by remember { mutableStateOf(false) }
    var blockedReload by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        loaded = false
        launch { trakt = runCatching { app.call("sync.traktAccount") }.getOrNull().obj() }
        launch { bangumi = runCatching { app.call("sync.bangumiAccount") }.getOrNull().obj() }
        launch {
            bgmUrl = runCatching { app.call("sync.bangumiAuthorizeUrl") }.getOrNull().let {
                (it as? JsonPrimitive)?.content ?: it.obj().str("url")
            } ?: ""
        }
        loaded = true
    }

    LaunchedEffect(blockedReload) {
        blockedItems = runCatching { app.call("emby.blockedList") }.getOrNull().arr().mapNotNull {
            val o = it.obj() ?: return@mapNotNull null
            (o.str("id") ?: return@mapNotNull null) to (o.str("name") ?: "(没有名字)")
        }
        blockedLoaded = true
    }

    LaunchedEffect(device) {
        val d = device ?: return@LaunchedEffect
        var interval = (d.long("interval") ?: 5L) * 1000
        while (true) {
            delay(interval)
            val r = runCatching {
                app.call("sync.traktPoll", args("device_code" to (d.str("device_code") ?: "")))
            }.getOrNull().obj()
            when (r.str("state")) {
                "pending" -> Unit
                "slowDown" -> interval += 5000
                "authorized" -> {
                    device = null
                    reload++
                    app.toast("Trakt 已连接", ToastKind.Ok)
                    return@LaunchedEffect
                }
                "expired" -> {
                    device = null
                    app.toast("设备码过期了，再点一次连接", ToastKind.Error)
                    return@LaunchedEffect
                }
                "denied" -> {
                    device = null
                    app.toast("在手机上被拒绝了", ToastKind.Error)
                    return@LaunchedEffect
                }
                else -> {
                    device = null
                    app.toast("Trakt 连接失败", ToastKind.Error)
                    return@LaunchedEffect
                }
            }
        }
    }

    Column {
        GroupLabel("追剧账号同步")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            val tr = trakt
            if (!loaded) {
                SettingsRow("Trakt", value = "查询中…", arrow = false)
            } else if (tr != null && tr.isNotEmpty()) {
                SettingsRow("Trakt", value = tr.str("username") ?: "已连接", arrow = false)
                InsetHairline()
                SettingsRow("断开 Trakt", arrow = false, danger = true) {
                    scope.launch {
                        runCatching { app.call("sync.traktLogout") }
                            .onSuccess { reload++ }.onFailure { app.report(it) }
                    }
                }
            } else {
                SettingsRow("连接 Trakt", sub = "获取设备码并在浏览器授权", arrow = true) {
                    scope.launch {
                        runCatching { app.call("sync.traktDeviceCode") }
                            .onSuccess { device = it.obj() }.onFailure { app.report(it) }
                    }
                }
                device?.let { d ->
                    val verifyUrl = d.str("verification_url").orEmpty()
                    val code = d.str("user_code").orEmpty()
                    InsetHairline()
                    Column(Modifier.padding(Sp.x16)) {
                        Dim2("在浏览器中打开 $verifyUrl 并输入设备码：")
                        Spacer(Modifier.height(Sp.x6))
                        Text(
                            text = code,
                            color = Lp.colors.fg,
                            style = Lp.type.titleNum,
                        )
                        Spacer(Modifier.height(Sp.x12))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                        ) {
                            LpButton(
                                text = "复制设备码",
                                onClick = {
                                    copyToClipboard(ctx, "Trakt 设备码", code)
                                    app.toast("设备码已复制", ToastKind.Ok)
                                },
                                m = Modifier.weight(1f),
                                kind = BtnKind.Secondary,
                            )
                            PrimaryButton(
                                text = "打开授权页",
                                onClick = {
                                    copyToClipboard(ctx, "Trakt 设备码", code)
                                    if (openBrowserUrl(ctx, verifyUrl)) {
                                        app.toast("设备码已复制，请在浏览器粘贴授权", ToastKind.Ok)
                                    } else {
                                        app.toast("未找到浏览器，已复制设备码", ToastKind.Info)
                                    }
                                },
                                m = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x10))
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            val bg = bangumi
            if (!loaded) {
                SettingsRow("Bangumi", value = "查询中…", arrow = false)
            } else if (bg != null && bg.isNotEmpty()) {
                SettingsRow("Bangumi", value = bg.str("username") ?: "已连接", arrow = false)
                InsetHairline()
                SettingsRow("断开 Bangumi", arrow = false, danger = true) {
                    scope.launch {
                        runCatching { app.call("sync.bangumiLogout") }
                            .onSuccess { reload++ }.onFailure { app.report(it) }
                    }
                }
            } else {
                Column(Modifier.padding(Sp.x16)) {
                    if (bgmUrl.isNotBlank()) {
                        Dim3("打开 Bangumi 授权页登录，把拿到的 Access Token 粘贴到下方。", maxLines = 3)
                        Spacer(Modifier.height(Sp.x10))
                        LpButton(
                            text = "打开 Bangumi 授权页",
                            onClick = {
                                if (!openBrowserUrl(ctx, bgmUrl)) {
                                    copyToClipboard(ctx, "Bangumi 授权链接", bgmUrl)
                                    app.toast("未找到浏览器，授权链接已复制", ToastKind.Info)
                                }
                            },
                            m = Modifier.fillMaxWidth(),
                            kind = BtnKind.Secondary,
                        )
                        Spacer(Modifier.height(Sp.x12))
                    }
                    LpField(bgmToken, { bgmToken = it }, "Access Token")
                    Spacer(Modifier.height(Sp.x12))
                    PrimaryButton("连接 Bangumi", {
                        val tok = bgmToken.trim()
                        if (tok.isBlank()) return@PrimaryButton
                        scope.launch {
                            runCatching { app.call("sync.bangumiLoginToken", args("token" to tok)) }
                                .onSuccess {
                                    bgmToken = ""
                                    reload++
                                    app.toast("Bangumi 已连接", ToastKind.Ok)
                                }
                                .onFailure { app.report(it) }
                        }
                    }, Modifier.fillMaxWidth())
                }
            }
        }
        Dim3(
            "连接后，配合「Trakt / Bangumi 同步」插件可自动记录进度；追剧日历也共用此账号。",
            Modifier.padding(horizontal = Sp.x20, vertical = Sp.x8),
            maxLines = 3,
        )

        GroupLabel("已屏蔽的内容")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            if (!blockedLoaded) {
                SettingsRow("读取中…", arrow = false)
            } else if (blockedItems.isEmpty()) {
                SettingsRow(
                    label = "暂未屏蔽任何内容",
                    sub = "在封面上长按可屏蔽单个条目或整个媒体库",
                    arrow = false,
                )
            } else {
                blockedItems.forEachIndexed { i, (id, name) ->
                    if (i > 0) InsetHairline()
                    SettingsRow(
                        label = name,
                        value = "解除",
                        arrow = false,
                        onClick = {
                            scope.launch {
                                runCatching {
                                    app.call(
                                        "emby.setBlocked",
                                        args("id" to id, "name" to name, "blocked" to false),
                                    )
                                }.onSuccess { blockedReload++ }.onFailure { app.report(it) }
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun copyToClipboard(ctx: Context, label: String, text: String) {
    if (text.isEmpty()) return
    runCatching {
        ctx.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}

private fun openBrowserUrl(ctx: Context, url: String): Boolean {
    val target = url.trim()
    if (target.isEmpty()) return false
    return runCatching {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(target))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess
}

// ---------------------------------------------------------------- 数据与存储（缓存 + 备份与还原 + 日志与目录）

@Composable
private fun StorageAndBackupPanel() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var paths by remember { mutableStateOf<String?>(null) }
    var size by remember { mutableStateOf<String?>(null) }

    var withAccounts by remember { mutableStateOf(true) }
    var withSettings by remember { mutableStateOf(true) }
    var backupNote by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        launch { paths = runCatching { app.call("system.dataPaths") }.getOrNull().obj().str("root") }
        launch {
            size = runCatching { app.call("system.cacheSize") }.getOrNull().obj()
                .long("bytes")?.let { "%.1f MB".format(it / 1024.0 / 1024.0) }
        }
    }

    val saveBackup = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val r = app.call(
                    "prefs.backupExport",
                    args("accounts" to withAccounts, "settings" to withSettings),
                ).obj()
                val text = r.str("content") ?: error("核心层没有给出内容")
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                }
                backupNote = "已导出 ${r.long("bytes") ?: 0} 字节。" + (r.str("warning") ?: "")
            }.onSuccess { app.toast("备份已导出", ToastKind.Ok) }.onFailure { app.report(it) }
        }
    }

    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val text = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use {
                        String(
                            it.readBytes().let { b ->
                                if (b.size > 4 * 1024 * 1024) error("这个文件太大，不像备份文件") else b
                            }
                        )
                    }
                } ?: error("读不出这个文件")
                val pv = app.call("prefs.backupPreview", args("content" to text)).obj()
                val r = app.call(
                    "prefs.backupImport",
                    args("content" to text, "accounts" to withAccounts, "settings" to withSettings),
                ).obj()
                backupNote = "这份备份来自 ${pv.str("from") ?: "?"}；还原 ${r.long("imported") ?: 0} 台，" +
                    "现在共 ${r.long("total") ?: 0} 台。" +
                    if (r.bool("settings_restored")) "软件设置已还原，重启后全部生效。"
                    else "这份备份里没有软件设置。"
            }.onSuccess { app.toast("已还原", ToastKind.Ok) }.onFailure { app.report(it) }
        }
    }

    val saveLog = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val diag = runCatching { app.call("system.exportDiagnostics") }.getOrNull()
                val text = "== 诊断 ==\n" + (diag?.toString() ?: "取不到") + "\n\n" + Logs.dump()
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                }
            }.onSuccess { app.toast("日志已导出", ToastKind.Ok) }.onFailure { app.report(it) }
        }
    }

    Column {
        GroupLabel("缓存")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow("缓存占用", value = size ?: "…", numericValue = true, arrow = false)
            InsetHairline()
            SettingsRow("清理缓存", arrow = true) {
                scope.launch {
                    runCatching { app.call("system.clearCache") }
                        .onSuccess { app.toast("缓存已清理", ToastKind.Ok); size = "0.0 MB" }
                        .onFailure { app.report(it) }
                }
            }
        }

        GroupLabel("备份与还原")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "包含服务器地址与账号密码",
                switch = withAccounts,
                onSwitch = { withAccounts = it },
            )
            InsetHairline()
            SettingsRow(
                label = "包含软件设置",
                switch = withSettings,
                onSwitch = { withSettings = it },
            )
            InsetHairline()
            SettingsRow(
                label = "导出到文件",
                sub = "PC 端可直接读取同一份备份文件",
                arrow = true,
                onClick = { saveBackup.launch("LinPlayer-备份-" + System.currentTimeMillis() + ".lpbak") },
            )
            InsetHairline()
            SettingsRow(
                label = "从文件还原",
                sub = "合并导入，原有服务器保留",
                arrow = true,
                onClick = { openBackup.launch(arrayOf("*/*")) },
            )
        }
        Dim3(
            "包含账号的备份文件带有服务器登录凭据（仅做混淆），请勿公开分享。",
            Modifier.padding(horizontal = Sp.x20, vertical = Sp.x8),
            maxLines = 3,
        )
        backupNote?.let {
            Dim2(it, Modifier.padding(horizontal = Sp.x20, vertical = Sp.x4))
        }

        GroupLabel("诊断与目录")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow("导出日志", sub = "包含诊断信息与 logcat", arrow = true) {
                saveLog.launch("linplayer-" + System.currentTimeMillis() + ".log")
            }
            InsetHairline()
            SettingsRow("发送日志给开发者", sub = "自动抹除服务器地址、账号与令牌", arrow = true) {
                scope.launch { Report.feedback(ctx, app) }
            }
            InsetHairline()
            SettingsRow("数据目录", sub = paths ?: "读取中…", arrow = false)
            InsetHairline()
            SettingsRow("日志目录", sub = Logs.dirPath.ifEmpty { "未初始化" }, arrow = false)
        }
    }
}

// ---------------------------------------------------------------- 关于与更新（合并原更新设置与关于）

private val UpdateNotesMaxHeight = 320.dp

internal val CHANNEL_LABELS = listOf("正式版", "预览版")

internal fun channelLabel(code: String) = if (code == "prerelease") "预览版" else "正式版"

internal fun channelCode(label: String) = if (label == "预览版") "prerelease" else "stable"

internal fun proxyLabel(url: String) =
    url.substringAfter("://").trimEnd('/').ifEmpty { "直连" }

@Composable
private fun AboutAndUpdatePanel() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val caps by app.caps.collectAsStateWithLifecycle()

    var newest by remember { mutableStateOf<JsonObject?>(null) }
    var checked by remember { mutableStateOf(false) }
    var offer by remember { mutableStateOf<JsonObject?>(null) }

    var channel by remember { mutableStateOf("stable") }
    var auto by remember { mutableStateOf(false) }
    var proxy by remember { mutableStateOf("") }
    var proxies by remember { mutableStateOf<List<String>>(emptyList()) }
    var version by remember { mutableStateOf("") }
    var pickChannel by remember { mutableStateOf(false) }
    var editingProxy by remember { mutableStateOf(false) }

    suspend fun check(): JsonObject? {
        val r = runCatching { app.call("system.checkUpdate") }.getOrNull().obj()
        checked = true
        newest = if (r.bool("has_update")) r?.get("update").obj() else null
        return newest
    }

    LaunchedEffect(Unit) {
        launch { check() }
        launch {
            val o = runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj()
            channel = o.str("channel") ?: "stable"
            auto = o.bool("auto_check")
            proxy = o.str("proxy") ?: ""
            proxies = o.strList("proxies")
            version = o.str("current_version") ?: ""
        }
    }

    fun pushUpdatePrefs(ch: String, on: Boolean, px: String) {
        val undo = Triple(channel, auto, proxy)
        channel = ch; auto = on; proxy = px
        scope.launch {
            runCatching {
                app.call(
                    "prefs.setUpdateSettings",
                    args("channel" to ch, "auto_check" to on, "proxy" to px),
                )
            }.onFailure {
                channel = undo.first; auto = undo.second; proxy = undo.third
                app.report(it)
            }
        }
    }

    val displayVersion = version.ifEmpty { caps.version }

    Column {
        GroupLabel("版本")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow("当前版本", value = displayVersion, numericValue = true, arrow = false)
            InsetHairline()
            SettingsRow(
                label = "检查更新",
                value = newest.str("version")?.let { "有新版 $it" } ?: if (checked) "已是最新" else "检查中…",
                valueColor = if (newest != null) Lp.colors.ok else null,
                sub = newest?.let { "轻点查看更新说明并下载安装" },
                arrow = true,
                onClick = {
                    scope.launch {
                        val u = check()
                        if (u == null) app.toast("已经是最新版本（$displayVersion）") else offer = u
                    }
                },
            )
        }

        GroupLabel("更新设置")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "更新渠道",
                sub = "预览版更新频率较高",
                value = channelLabel(channel),
                arrow = true,
                onClick = { pickChannel = true },
            )
            InsetHairline()
            SettingsRow(
                label = "启动时自动检查更新",
                sub = "默认关闭",
                switch = auto,
                onSwitch = { v -> pushUpdatePrefs(channel, v, proxy) },
            )
            InsetHairline()
            SettingsRow(
                label = "GitHub 代理",
                value = proxyLabel(proxy),
                sub = "查版本与下载安装包时使用",
                arrow = true,
                onClick = { editingProxy = true },
            )
        }
    }

    UpdateFlow(offer) { offer = null }

    if (pickChannel) {
        OptionPickerSheet(
            title = "更新渠道",
            options = CHANNEL_LABELS,
            current = channelLabel(channel),
            onDismiss = { pickChannel = false },
            onPick = { v -> pushUpdatePrefs(channelCode(v), auto, proxy) },
        )
    }

    if (editingProxy) {
        ProxySheet(proxy, proxies, { editingProxy = false }) { px ->
            editingProxy = false
            pushUpdatePrefs(channel, auto, px)
        }
    }
}

@Composable
internal fun UpdateFlow(u: JsonObject?, onClose: () -> Unit) {
    if (u == null) return
    val app = LocalApp.current
    val ctx = LocalContext.current
    var prog by remember(u) { mutableStateOf<JsonObject?>(null) }
    var downloading by remember(u) { mutableStateOf(false) }

    if (!downloading) {
        val mb = (u.long("asset_size") ?: 0L) / 1048576.0
        LpDialog(onClose, "新版本 " + (u.str("version") ?: "")) {
            Column(
                Modifier
                    .heightIn(max = UpdateNotesMaxHeight)
                    .verticalScroll(rememberScrollState()),
            ) {
                Dim2(u.str("notes")?.takeIf { it.isNotBlank() } ?: "这一版没有更新说明。")
            }
            Spacer(Modifier.height(Sp.x12))
            Dim2(
                if (mb > 0) "安装包 %.1f MB，下完会跳到系统安装界面。".format(mb)
                else "下完会跳到系统安装界面。"
            )
            Spacer(Modifier.height(Sp.x16))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
                PrimaryButton("下载并安装", {
                    downloading = true
                    app.bg.launch { runUpdate(app, ctx) { prog = it }; onClose() }
                }, Modifier.weight(1f))
            }
        }
        return
    }

    val got = prog.long("downloaded") ?: 0L
    val total = prog.long("total") ?: 0L
    LpDialog({}, "正在更新") {
        if (total > 0) LinearProgressIndicator(
            progress = { (got.toFloat() / total).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
        ) else LinearProgressIndicator(Modifier.fillMaxWidth())
        Spacer(Modifier.height(Sp.x12))
        Text(
            text = if (total > 0) "%.1f MB / %.1f MB".format(got / 1048576.0, total / 1048576.0)
            else "%.1f MB".format(got / 1048576.0),
            color = Lp.colors.fg2,
            style = Lp.type.metaNum,
        )
        Spacer(Modifier.height(Sp.x16))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            LpButton(
                "取消",
                { app.bg.launch { runCatching { app.call("system.cancelUpdate") } } },
                kind = BtnKind.Secondary,
            )
        }
    }
}

@Composable
private fun ProxySheet(
    init: String,
    picks: List<String>,
    onClose: () -> Unit,
    onSave: (String) -> Unit,
) {
    var draft by remember { mutableStateOf(init) }
    LpSheet(onDismiss = onClose, title = "GitHub 代理") {
        LpField(draft, { draft = it }, "留空 = 直连 GitHub")
        Spacer(Modifier.height(Sp.x12))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            LpPill("直连", selected = draft.isBlank(), onClick = { draft = "" })
            picks.forEach { u ->
                LpPill(
                    text = proxyLabel(u),
                    selected = draft.trimEnd('/') == u.trimEnd('/'),
                    onClick = { draft = u },
                )
            }
        }
        Spacer(Modifier.height(Sp.x20))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
            PrimaryButton("保存", { onSave(draft.trim()) }, Modifier.weight(1f))
        }
        Spacer(Modifier.height(Sp.x8))
    }
}
