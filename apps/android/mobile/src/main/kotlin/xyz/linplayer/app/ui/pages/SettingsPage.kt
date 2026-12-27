package xyz.linplayer.app.ui.pages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import coil3.compose.rememberAsyncImagePainter
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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
import xyz.linplayer.app.ui.components.SegRow
import xyz.linplayer.app.ui.components.StepperRow
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.lpMediaGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.components.rememberScrolled
import xyz.linplayer.app.ui.plugin.PhonePluginSections
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.accentColorFor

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
    val c = Lp.colors
    LpSheet(onDismiss = onDismiss, title = title) {
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(LpRadius.card))
                .background(c.s2)
        ) {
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
    var cfActiveCount by remember { mutableStateOf<Int?>(null) }
    var cacheLabel by remember { mutableStateOf<String?>(null) }
    var syncSummary by remember { mutableStateOf<String?>(null) }
    var scraperSummary by remember { mutableStateOf<String?>(null) }
    val updateCache by UpdateCheckCache.state.collectAsStateWithLifecycle()
    val updateVer = updateCache.visibleUpdate.str("version")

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
            cfActiveCount = runCatching { app.call("prefs.cfProxyStatus") }.getOrNull().arr().size
        }
        launch {
            val bytes = runCatching { app.call("system.cacheSize") }.getOrNull().obj().long("bytes")
            cacheLabel = bytes?.let { "%.1f MB".format(it / 1024.0 / 1024.0) }
        }
        launch {
            val tr = runCatching { app.call("sync.traktAccount") }.getOrNull().obj()
            val dl = runCatching { app.call("sync.ducklogAccount") }.getOrNull().obj()
            val bg = runCatching { app.call("sync.bangumiAccount") }.getOrNull().obj()
            val connected = buildList {
                if (tr != null && tr.bool("connected")) add("Trakt")
                if (dl != null && dl.bool("connected")) add("Ducklog")
                if (bg != null && bg.bool("connected")) add("Bangumi")
            }
            syncSummary = if (connected.isEmpty()) "未连接" else connected.joinToString(" · ")
        }
        launch {
            val sc = runCatching { app.call("localmedia.getSettings") }.getOrNull().obj()
            if (sc != null) {
                val th = (sc.long("threads") ?: 2L).toInt().coerceIn(2, 12)
                val ai = when (sc.str("ai_mode")) {
                    "always" -> "AI 始终"
                    "off" -> "仅规则"
                    else -> "AI 兜底"
                }
                scraperSummary = "$th 线程 · $ai"
            }
        }
    }

    val engineLabel = if (UiPrefs.engine.value == "exo") "ExoPlayer" else "mpv"
    val themeLabel = when (UiPrefs.theme.value) {
        "dark" -> "深色"
        "light" -> "浅色"
        else -> "跟随系统"
    }
    val accentLabel = ACCENT_PRESETS
        .firstOrNull { it.key == UiPrefs.accent.value && it.key != "default" }
        ?.label
    val appearanceSummary = if (accentLabel != null) "$themeLabel · $accentLabel" else themeLabel
    val shotSummary = buildList {
        if (UiPrefs.shotTime.value) add("时间")
        if (UiPrefs.shotLogo.value) add("艺术字")
    }.joinToString(" · ").ifEmpty { "默认" }
    val danmakuSummary = when (val n = danmakuCount) {
        null -> null
        0 -> "官方源"
        else -> "$n 个自建源"
    }
    val cfSummary = when (val n = cfActiveCount) {
        null -> null
        0 -> "未启用"
        else -> "已启用 $n 条"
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
                    InsetHairline(Sp.x48)
                    SettingsRow(
                        label = "CF 优选",
                        icon = LpIcons.line,
                        value = cfSummary,
                        valueColor = if ((cfActiveCount ?: 0) > 0) Lp.colors.ok else null,
                        arrow = true,
                        onClick = { nav.navigate(Route.SettingsSub("cf")) },
                    )
                }
            }

            item("g-personal") { GroupLabel("外观与同步") }
            item("p-personal") {
                SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                    SettingsRow(
                        label = "外观",
                        icon = LpIcons.sun,
                        value = appearanceSummary,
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
                    InsetHairline(Sp.x48)
                    SettingsRow(
                        label = "刮削与 AI",
                        icon = LpIcons.sparkle,
                        value = scraperSummary,
                        arrow = true,
                        onClick = { nav.navigate(Route.SettingsSub("scraper")) },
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
    "cf" -> "cf"
    "danmaku" -> "danmaku"
    "shot" -> "shot"
    "appearance" -> "appearance"
    "sync", "blocked", "cloudsync", "webdav" -> "sync"
    "scraper", "localmedia" -> "scraper"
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
        "cf" -> "CF 优选"
        "danmaku" -> "弹幕"
        "shot" -> "截屏"
        "appearance" -> "外观"
        "sync" -> "同步与内容"
        "scraper" -> "刮削与 AI"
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
                    "cf" -> CfOptimizePanel()
                    "danmaku" -> DanmakuSettingsPanel()
                    "shot" -> ShotPanel()
                    "appearance" -> AppearancePanel()
                    "sync" -> SyncAndContentPanel()
                    "scraper" -> ScraperSettingsPanel()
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

// ---------------------------------------------------------------- 外观（实时预览 + 色彩 + 材质 + 壁纸 + 字体）

private data class AccentPreset(val key: String, val label: String)

private val ACCENT_PRESETS = listOf(
    AccentPreset("default", "原色"),
    AccentPreset("gold", "香槟金"),
    AccentPreset("cyan", "极光青"),
    AccentPreset("blue", "深海蓝"),
    AccentPreset("purple", "霓虹紫"),
    AccentPreset("rose", "绯红"),
)

private val FONT_MIME_TYPES = arrayOf(
    "font/ttf",
    "font/otf",
    "application/x-font-ttf",
    "application/octet-stream",
    "*/*",
)

@Composable
private fun AppearancePanel() {
    val ctx = LocalContext.current
    val app = LocalApp.current
    val c = Lp.colors

    val themeMode = UiPrefs.theme.value
    val accentKey = UiPrefs.accent.value
    val glassStyle = UiPrefs.glassStyle.value
    val radiusStyle = UiPrefs.radiusStyle.value
    val showRatingBadge = UiPrefs.showRatingBadge.value
    val cardTitleLines = UiPrefs.cardTitleLines.value
    val fontScale = UiPrefs.fontScale.value
    val font = UiPrefs.uiFont.value

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val path = importFont(ctx, uri)
        if (path == null) app.toast("这个文件不是能用的字体", ToastKind.Error)
        else {
            UiPrefs.setFont(ctx, path)
            app.toast("字体已更换", ToastKind.Ok)
        }
    }

    val currentGlassLabel = if (glassStyle == "tinted") "深邃雾面" else "透明模糊"
    val currentRadiusLabel = when (radiusStyle) {
        "sharp" -> "硬朗"
        "round" -> "圆润"
        else -> "标准"
    }
    val currentTitleLinesLabel = if (cardTitleLines >= 2) "双行" else "单行"
    val currentFontScaleLabel = when {
        fontScale <= 0.95f -> "紧凑"
        fontScale >= 1.05f -> "大号"
        else -> "标准"
    }
    val currentAccentLabel = ACCENT_PRESETS.firstOrNull { it.key == accentKey }?.label ?: "原色"

    Column {
        // 顶部实时外观预览卡
        AppearanceLivePreview(
            showRatingBadge = showRatingBadge,
            cardTitleLines = cardTitleLines,
            glassStyle = glassStyle,
            modifier = Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12),
        )

        // 区块 1：色彩与主题
        GroupLabel("色彩与主题")
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            ThemeModeCard(
                mode = "system",
                label = "跟随系统",
                selected = themeMode != "dark" && themeMode != "light",
                onClick = { UiPrefs.setTheme(ctx, "system") },
                modifier = Modifier.weight(1f),
            )
            ThemeModeCard(
                mode = "dark",
                label = "深色",
                selected = themeMode == "dark",
                onClick = { UiPrefs.setTheme(ctx, "dark") },
                modifier = Modifier.weight(1f),
            )
            ThemeModeCard(
                mode = "light",
                label = "浅色",
                selected = themeMode == "light",
                onClick = { UiPrefs.setTheme(ctx, "light") },
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(Modifier.height(Sp.x12))
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x12)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("强调色", color = c.fg, style = Lp.type.body, modifier = Modifier.weight(1f))
                    Text(currentAccentLabel, color = c.fg2, style = Lp.type.meta)
                }
                Spacer(Modifier.height(Sp.x12))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ACCENT_PRESETS.forEach { preset ->
                        AccentSwatchDot(
                            preset = preset,
                            selected = accentKey == preset.key,
                            isDark = c.isDark,
                            onClick = { UiPrefs.setAccent(ctx, preset.key) },
                        )
                    }
                }
            }
        }

        // 区块 2：界面材质与版式
        GroupLabel("界面材质与版式")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SegRow(
                label = "顶栏与浮层材质",
                options = listOf("透明模糊", "深邃雾面"),
                current = currentGlassLabel,
                onPick = { picked ->
                    UiPrefs.setGlassStyle(ctx, if (picked == "深邃雾面") "tinted" else "frosted")
                },
            )
            InsetHairline()
            SegRow(
                label = "界面圆角",
                options = listOf("硬朗", "标准", "圆润"),
                current = currentRadiusLabel,
                onPick = { picked ->
                    UiPrefs.setRadiusStyle(
                        ctx,
                        when (picked) {
                            "硬朗" -> "sharp"
                            "圆润" -> "round"
                            else -> "standard"
                        },
                    )
                },
            )
            InsetHairline()
            SettingsRow(
                label = "海报显示评分角标",
                sub = "控制海报卡片右上角的评分角标",
                switch = showRatingBadge,
                onSwitch = { UiPrefs.setShowRatingBadge(ctx, it) },
            )
            InsetHairline()
            SegRow(
                label = "海报标题行数",
                options = listOf("单行", "双行"),
                current = currentTitleLinesLabel,
                onPick = { picked ->
                    UiPrefs.setCardTitleLines(ctx, if (picked == "双行") 2 else 1)
                },
            )
        }

        // 区块 3：背景壁纸
        GroupLabel("背景壁纸")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            WallpaperPickerCell()
        }

        // 区块 4：字体与字号
        GroupLabel("字体与字号")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SegRow(
                label = "界面字号",
                options = listOf("紧凑", "标准", "大号"),
                current = currentFontScaleLabel,
                onPick = { picked ->
                    UiPrefs.setFontScale(
                        ctx,
                        when (picked) {
                            "紧凑" -> 0.92f
                            "大号" -> 1.10f
                            else -> 1.0f
                        },
                    )
                },
            )
            InsetHairline()
            SettingsRow(
                label = "界面字体",
                sub = if (font.isBlank()) "导入 .ttf / .otf 替换全局字体" else font.substringAfterLast('/'),
                value = if (font.isBlank()) "系统默认" else "自定义",
                arrow = true,
                onClick = { pick.launch(FONT_MIME_TYPES) },
            )
            InsetHairline()
            Column(Modifier.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x10)) {
                Text("字体预览", color = c.fg3, style = Lp.type.meta)
                Spacer(Modifier.height(Sp.x4))
                Text(
                    text = "LinPlayer 影音画廊 · 2026",
                    color = c.fg,
                    style = Lp.type.section,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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

        // 区块 5：主题插件（仅安装第三方主题插件时显示）
        ThemePickerCell()
    }
}

@Composable
private fun AppearanceLivePreview(
    showRatingBadge: Boolean,
    cardTitleLines: Int,
    glassStyle: String,
    modifier: Modifier = Modifier,
) {
    val c = Lp.colors
    val panelShape = RoundedCornerShape(LpRadius.panel)
    val cardShape = RoundedCornerShape(LpRadius.card)
    val pillShape = RoundedCornerShape(LpRadius.pill)
    val localPath = UiPrefs.localWallpaper.value
    val localFile = remember(localPath) {
        localPath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
    }
    val hasDimWall = localFile != null

    Box(
        modifier
            .fillMaxWidth()
            .height(136.dp)
            .clip(panelShape)
            .background(c.bg)
            .border(Dim.hairline, c.line, panelShape)
    ) {
        // 背景层：有本机壁纸时同步微弱预览，否则呈现当前画布与轻微强调色光晕
        if (localFile != null) {
            Image(
                painter = rememberAsyncImagePainter(localFile),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().alpha(0.32f),
            )
            Box(
                Modifier.fillMaxSize()
                    .background(c.bg.copy(alpha = if (c.isDark) 0.56f else 0.42f))
            )
        } else {
            Box(
                Modifier.fillMaxSize()
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                c.s1,
                                c.bg,
                                c.acc.copy(alpha = if (c.isDark) 0.08f else 0.06f),
                            )
                        )
                    )
            )
        }

        Column(
            Modifier.fillMaxSize().padding(horizontal = Sp.x12, vertical = Sp.x10),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // 模拟悬浮顶栏：左侧透明模糊胶囊 + 右侧搜索圆钮
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .then(
                            if (glassStyle == "frosted") {
                                Modifier.lpMediaGlass(shape = pillShape, border = true)
                            } else {
                                Modifier.lpGlass(shape = pillShape, alpha = 0.86f, border = true)
                            }
                        )
                        .padding(horizontal = Sp.x10, vertical = Sp.x4),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(6.dp).clip(CircleShape).background(c.acc)
                    )
                    Spacer(Modifier.width(Sp.x6))
                    Text(
                        text = if (glassStyle == "frosted") "透明模糊" else "深邃雾面",
                        color = c.fg,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }

                Box(
                    Modifier.size(26.dp)
                        .lpGlass(shape = CircleShape, alpha = if (hasDimWall) 0.68f else 0.82f, border = true),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LpIcons.search, null, Modifier.size(13.dp), tint = c.fg)
                }
            }

            // 下方内容预览：左侧 2:3 迷你海报 + 右侧标题/元信息/进度条/主操作胶囊
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(Sp.x12),
            ) {
                // 迷你 2:3 海报示意卡
                Box(
                    Modifier.size(width = 52.dp, height = 78.dp)
                        .clip(cardShape)
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    Color(0xFF232B3E),
                                    Color(0xFF392B47),
                                    Color(0xFF13151C),
                                )
                            )
                        )
                        .border(Dim.hairline, c.line, cardShape)
                ) {
                    if (showRatingBadge) {
                        Box(
                            Modifier.align(Alignment.TopEnd)
                                .padding(4.dp)
                                .lpMediaGlass(shape = RoundedCornerShape(LpRadius.tag), border = true)
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = "8.9",
                                color = Color(0xFFD9AE5F),
                                fontSize = 8.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    // 底部单/双行标题示意条
                    Column(
                        Modifier.align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.72f))
                                )
                            )
                            .padding(horizontal = 5.dp, vertical = 5.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Box(
                            Modifier.fillMaxWidth(0.84f)
                                .height(3.dp)
                                .clip(pillShape)
                                .background(Color.White.copy(alpha = 0.90f))
                        )
                        if (cardTitleLines >= 2) {
                            Box(
                                Modifier.fillMaxWidth(0.56f)
                                    .height(3.dp)
                                    .clip(pillShape)
                                    .background(Color.White.copy(alpha = 0.58f))
                            )
                        }
                    }
                }

                // 右侧文字与按钮预览
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Sp.x6),
                ) {
                    Text(
                        text = "星际穿越",
                        color = c.fg,
                        style = Lp.type.body.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "2014 · 科幻 · 4K HDR",
                        color = c.fg2,
                        style = Lp.type.meta,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // 强调色进度条
                    Box(
                        Modifier.fillMaxWidth()
                            .height(3.dp)
                            .clip(pillShape)
                            .background(c.s3)
                    ) {
                        Box(
                            Modifier.fillMaxWidth(0.62f)
                                .height(3.dp)
                                .clip(pillShape)
                                .background(c.acc)
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.clip(pillShape)
                                .background(c.primaryBg)
                                .padding(horizontal = Sp.x10, vertical = 3.dp)
                        ) {
                            Text(
                                text = "立即播放",
                                color = c.primaryFg,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                        Box(
                            Modifier.clip(pillShape)
                                .background(c.s2)
                                .padding(horizontal = Sp.x8, vertical = 3.dp)
                        ) {
                            Text(
                                text = "收藏",
                                color = c.fg2,
                                fontSize = 10.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ThemeModeCard(
    mode: String,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Lp.colors
    val cardShape = RoundedCornerShape(LpRadius.card)
    Column(
        modifier = modifier.pressable(onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.fillMaxWidth()
                .height(68.dp)
                .clip(cardShape)
                .border(
                    width = if (selected) 2.dp else Dim.hairline,
                    color = if (selected) c.acc else c.line2,
                    shape = cardShape,
                )
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                when (mode) {
                    "system" -> {
                        // 左深右浅双拼迷你画布
                        drawRect(color = Color(0xFF0A0A0D), topLeft = Offset.Zero, size = Size(w / 2f, h))
                        drawRect(color = Color(0xFFF3F4F6), topLeft = Offset(w / 2f, 0f), size = Size(w / 2f, h))
                        // 左侧暗灰卡片示意
                        drawRect(
                            color = Color(0xFF1F1F24),
                            topLeft = Offset(w * 0.10f, h * 0.24f),
                            size = Size(w * 0.34f, h * 0.56f),
                        )
                        // 右侧纯白卡片示意
                        drawRect(
                            color = Color.White,
                            topLeft = Offset(w * 0.56f, h * 0.24f),
                            size = Size(w * 0.34f, h * 0.56f),
                        )
                        // 中线
                        drawRect(
                            color = Color(0x33808080),
                            topLeft = Offset(w / 2f - 0.5f, 0f),
                            size = Size(1f, h),
                        )
                    }
                    "dark" -> {
                        drawRect(color = Color(0xFF050507), topLeft = Offset.Zero, size = size)
                        drawRect(
                            color = Color(0xFF19191E),
                            topLeft = Offset(w * 0.12f, h * 0.24f),
                            size = Size(w * 0.76f, h * 0.56f),
                        )
                        drawRect(
                            color = Color(0xFF3A3A44),
                            topLeft = Offset(w * 0.20f, h * 0.38f),
                            size = Size(w * 0.44f, h * 0.08f),
                        )
                        drawRect(
                            color = Color(0xFF2B2B33),
                            topLeft = Offset(w * 0.20f, h * 0.54f),
                            size = Size(w * 0.58f, h * 0.06f),
                        )
                    }
                    else -> {
                        drawRect(color = Color(0xFFF3F4F6), topLeft = Offset.Zero, size = size)
                        drawRect(
                            color = Color.White,
                            topLeft = Offset(w * 0.12f, h * 0.24f),
                            size = Size(w * 0.76f, h * 0.56f),
                        )
                        drawRect(
                            color = Color(0xFFCBD1DB),
                            topLeft = Offset(w * 0.20f, h * 0.38f),
                            size = Size(w * 0.44f, h * 0.08f),
                        )
                        drawRect(
                            color = Color(0xFFDDE2E8),
                            topLeft = Offset(w * 0.20f, h * 0.54f),
                            size = Size(w * 0.58f, h * 0.06f),
                        )
                    }
                }
            }
            if (selected) {
                Box(
                    Modifier.align(Alignment.TopEnd)
                        .padding(6.dp)
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(c.acc),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LpIcons.check, null, Modifier.size(10.dp), tint = c.accFg)
                }
            }
        }
        Spacer(Modifier.height(Sp.x6))
        Text(
            text = label,
            color = if (selected) c.fg else c.fg2,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
    }
}

@Composable
private fun AccentSwatchDot(
    preset: AccentPreset,
    selected: Boolean,
    isDark: Boolean,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val swatchColor = accentColorFor(preset.key, isDark)
    val ringColor = if (selected) (swatchColor ?: c.fg) else Color.Transparent

    Box(
        Modifier.size(38.dp)
            .clip(CircleShape)
            .then(if (selected) Modifier.border(width = 2.dp, color = ringColor, shape = CircleShape) else Modifier)
            .pressable(onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (swatchColor == null) {
            // 原色：左右黑/白半圆示意
            Canvas(
                Modifier.size(30.dp)
                    .clip(CircleShape)
                    .border(Dim.hairline, c.line2, CircleShape)
            ) {
                drawArc(
                    color = Color(0xFF141518),
                    startAngle = 90f,
                    sweepAngle = 180f,
                    useCenter = true,
                )
                drawArc(
                    color = Color.White,
                    startAngle = -90f,
                    sweepAngle = 180f,
                    useCenter = true,
                )
            }
            if (selected) {
                Box(
                    Modifier.size(16.dp).clip(CircleShape).background(c.fg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LpIcons.check, null, Modifier.size(11.dp), tint = c.bg)
                }
            }
        } else {
            Box(
                Modifier.size(30.dp)
                    .clip(CircleShape)
                    .background(swatchColor)
                    .border(Dim.hairline, Color.Black.copy(alpha = 0.08f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    val luma = 0.2126f * swatchColor.red + 0.7152f * swatchColor.green + 0.0722f * swatchColor.blue
                    Icon(
                        LpIcons.check,
                        null,
                        Modifier.size(14.dp),
                        tint = if (luma > 0.58f) Color.Black else Color.White,
                    )
                }
            }
        }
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

        ArnetSettingsSection()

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

@Composable
private fun ArnetSettingsSection() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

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
                    if (progress.message.isNotBlank()) {
                        app.toast(progress.message, ToastKind.Error)
                    }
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
                if (r.bool("reverted")) {
                    app.toast(r.str("note") ?: "这档在这台机器上跑不起来", ToastKind.Error)
                } else {
                    app.toast(if (levelId == "off") "已关闭默认超分" else "已设为默认超分", ToastKind.Ok)
                }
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

    GroupLabel("ARNet 轻量超分")
    SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
        Text(
            text = "仅对 mpv 内核有效 · 下载就绪后在播放页画质面板随时切换（Anime4K 已内置）",
            color = c.fg3,
            style = Lp.type.meta,
            modifier = Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12),
        )
        snap.defaultLevels.forEachIndexed { idx, item ->
            InsetHairline()
            ArnetLevelMobileRow(
                item = item,
                globalBusy = snap.busy,
                onPrepare = { prepare(item.id) },
                onSelect = { selectLevel(if (item.selected) "off" else item.id) },
                onRemove = { removeLevel(item.id) },
            )
        }
        if (snap.advancedLevels.isNotEmpty()) {
            InsetHairline()
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
                    .pressable(onClick = { advancedExpanded = !advancedExpanded })
                    .padding(horizontal = Sp.x16, vertical = Sp.x8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("高级设置 · 老番线条修复", color = c.fg, style = Lp.type.body)
                    Text(
                        "面向 480p/720p 或线条模糊的老番片源",
                        color = c.fg3,
                        style = Lp.type.meta,
                        modifier = Modifier.padding(top = Sp.x2),
                    )
                }
                Text(
                    if (advancedExpanded) "收起" else "展开",
                    color = c.fg2,
                    style = Lp.type.meta,
                    modifier = Modifier.padding(end = Sp.x6),
                )
                Icon(
                    if (advancedExpanded) LpIcons.chevD else LpIcons.chevR,
                    null,
                    Modifier.size(16.dp),
                    tint = c.fg3,
                )
            }
            if (advancedExpanded) {
                snap.advancedLevels.forEach { item ->
                    InsetHairline()
                    ArnetLevelMobileRow(
                        item = item,
                        globalBusy = snap.busy,
                        onPrepare = { prepare(item.id) },
                        onSelect = { selectLevel(if (item.selected) "off" else item.id) },
                        onRemove = { removeLevel(item.id) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ArnetLevelMobileRow(
    item: ArnetLevelItem,
    globalBusy: Boolean,
    onPrepare: () -> Unit,
    onSelect: () -> Unit,
    onRemove: () -> Unit,
) {
    val c = Lp.colors
    val sizeText = formatArnetBytes(item.bytes)
    val subLine = listOf(item.subtitle, sizeText).filter { it.isNotBlank() }.joinToString(" · ")
    val statusText = arnetStatusLabel(item)
    val statusColor = when {
        item.isReady && item.selected -> c.ok
        item.isReady -> c.fg
        item.isFailed -> c.bad
        item.isBusy -> c.fg2
        else -> c.fg3
    }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.x16, vertical = Sp.x12),
        verticalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            Text(
                text = item.name,
                color = c.fg,
                style = Lp.type.body,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = statusText,
                color = statusColor,
                style = Lp.type.meta,
                fontWeight = if (item.selected || item.isBusy) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
        }
        if (subLine.isNotBlank()) {
            Text(
                text = subLine,
                color = c.fg3,
                style = Lp.type.meta,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (item.isBusy) {
            val frac = item.progressFraction
            if (frac != null) {
                LinearProgressIndicator(
                    progress = { frac },
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(LpRadius.pill)),
                    color = c.primaryBg,
                    trackColor = c.s3,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(LpRadius.pill)),
                    color = c.primaryBg,
                    trackColor = c.s3,
                )
            }
            if (item.progressMessage.isNotBlank()) {
                Text(
                    text = item.progressMessage,
                    color = c.fg2,
                    style = Lp.type.meta,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (item.isFailed && item.error.isNotBlank()) {
            Text(
                text = item.error,
                color = c.bad,
                style = Lp.type.meta,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                item.isBusy -> {
                    LpButton(
                        text = if (item.status == "compiling") "编译中…" else "下载中…",
                        onClick = {},
                        kind = BtnKind.Secondary,
                        enabled = false,
                        loading = true,
                    )
                }
                item.isReady -> {
                    LpButton(
                        text = if (item.selected) "已设为默认" else "设为默认",
                        onClick = onSelect,
                        kind = if (item.selected) BtnKind.Secondary else BtnKind.Primary,
                        enabled = !globalBusy,
                        icon = if (item.selected) LpIcons.check else LpIcons.sparkle,
                    )
                    LpButton(
                        text = "删除",
                        onClick = onRemove,
                        kind = BtnKind.Danger,
                        enabled = !globalBusy,
                        icon = LpIcons.trash,
                    )
                }
                else -> {
                    LpButton(
                        text = if (item.isFailed) "重试下载" else "下载并准备",
                        onClick = onPrepare,
                        kind = BtnKind.Primary,
                        enabled = !globalBusy,
                        icon = if (item.isFailed) LpIcons.refresh else LpIcons.download,
                    )
                }
            }
        }
    }
}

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

// ---------------------------------------------------------------- 同步与内容（Trakt / Bangumi + 跨服同步 + WebDAV 云同步 + 已屏蔽）

private val WRITEBACK_RANGE_LABELS = listOf("全部服务器", "最早观看", "最近观看")

private fun writebackRangeLabel(code: String): String = when (code) {
    "first" -> "最早观看"
    "latest" -> "最近观看"
    else -> "全部服务器"
}

private fun writebackRangeCode(label: String): String = when (label) {
    "最早观看" -> "first"
    "最近观看" -> "latest"
    else -> "all"
}

private fun formatEpochMs(ms: Long): String {
    if (ms <= 0L) return ""
    return runCatching {
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(ms))
    }.getOrDefault("")
}

private fun formatEpochSec(sec: Long): String = if (sec > 0L) formatEpochMs(sec * 1000L) else ""

private fun isLanHttpEndpoint(raw: String): Boolean {
    val s = raw.trim().lowercase()
    if (!s.startsWith("http://")) return false
    val host = s.removePrefix("http://").substringBefore('/').substringBefore(':').trim('[', ']')
    if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".local")) return true
    val parts = host.split('.')
    if (parts.size == 4) {
        val a = parts[0].toIntOrNull()
        val b = parts[1].toIntOrNull()
        if (a == 10) return true
        if (a == 192 && b == 168) return true
        if (a == 172 && b != null && b in 16..31) return true
    }
    return false
}

private fun webdavStateLabel(state: String): String = when (state.lowercase()) {
    "idle" -> "已就绪"
    "checking" -> "检查中…"
    "merging" -> "合并中…"
    "uploading" -> "上传中…"
    "syncing" -> "同步中…"
    "needs_initial_choice" -> "需选择首次策略"
    "error" -> "同步出错"
    "disabled", "" -> "未启用"
    else -> state
}

private fun writebackStateLabel(state: String): String = when (state.lowercase()) {
    "pending" -> "等待中"
    "running" -> "回传中"
    "succeeded" -> "已成功"
    "skipped" -> "已跳过"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    else -> state
}

private data class WebDavScopeItem(val key: String, val label: String, val defaultOn: Boolean)

private val WEBDAV_SCOPES = listOf(
    WebDavScopeItem("accounts", "服务器账号与线路（强制端到端加密）", false),
    WebDavScopeItem("prefs", "偏好设置与搜索历史", true),
    WebDavScopeItem("credentials", "代理账密与第三方同步令牌（强制加密）", false),
    WebDavScopeItem("danmaku_sources", "自定义弹幕源", true),
    WebDavScopeItem("history", "观看历史与进度", true),
    WebDavScopeItem("sources", "数据源收藏与换源链路", true),
    WebDavScopeItem("hidden_resume", "隐藏续播屏蔽表", true),
    WebDavScopeItem("tvbox", "TVBox 订阅与源列表设置", true),
    WebDavScopeItem("plugins", "插件清单与私有 KV/数据", true),
)

@Composable
private fun SyncAndContentPanel() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var trakt by remember { mutableStateOf<JsonObject?>(null) }
    var ducklog by remember { mutableStateOf<JsonObject?>(null) }
    var bangumi by remember { mutableStateOf<JsonObject?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var device by remember { mutableStateOf<JsonObject?>(null) }
    var duckDevice by remember { mutableStateOf<JsonObject?>(null) }
    var showDuckMigrateDialog by remember { mutableStateOf(false) }
    var duckMigrating by remember { mutableStateOf(false) }
    var duckMigrateResult by remember { mutableStateOf<String?>(null) }
    var bgmUrl by remember { mutableStateOf("") }
    var bgmToken by remember { mutableStateOf("") }

    // 跨服续播与跨服进度回传
    var crossResume by remember { mutableStateOf(false) }
    var crossResumeLoaded by remember { mutableStateOf(false) }
    var wbEnabled by remember { mutableStateOf(false) }
    var wbRange by remember { mutableStateOf("all") }
    var wbProgress by remember { mutableStateOf(true) }
    var wbPrefsLoaded by remember { mutableStateOf(false) }
    var wbStatus by remember { mutableStateOf<JsonObject?>(null) }
    var pickWbRange by remember { mutableStateOf(false) }
    var showWbQueue by remember { mutableStateOf(false) }

    var blockedItems by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var blockedLoaded by remember { mutableStateOf(false) }
    var blockedReload by remember { mutableStateOf(0) }

    suspend fun refreshWritebackStatus() {
        wbStatus = runCatching { app.call("emby.writebackStatus") }.getOrNull().obj()
    }

    LaunchedEffect(reload) {
        loaded = false
        coroutineScope {
            val tDef = async { runCatching { app.call("sync.traktAccount") }.getOrNull().obj() }
            val dDef = async { runCatching { app.call("sync.ducklogAccount") }.getOrNull().obj() }
            val bDef = async { runCatching { app.call("sync.bangumiAccount") }.getOrNull().obj() }
            val uDef = async {
                runCatching { app.call("sync.bangumiAuthorizeUrl") }.getOrNull().let {
                    (it as? JsonPrimitive)?.content ?: it.obj().str("url")
                } ?: ""
            }
            trakt = tDef.await()
            ducklog = dDef.await()
            bangumi = bDef.await()
            bgmUrl = uDef.await()
        }
        loaded = true
    }

    LaunchedEffect(Unit) {
        launch {
            val raw = runCatching { app.call("account.getCrossServerResume") }.getOrNull()
            crossResume = (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
            crossResumeLoaded = true
        }
        launch {
            val o = runCatching { app.call("prefs.getWritebackSettings") }.getOrNull().obj()
            wbEnabled = o?.bool("enabled") ?: false
            wbRange = o.str("range")?.takeIf { it in listOf("all", "first", "latest") } ?: "all"
            wbProgress = if (o != null && o.containsKey("include_progress")) o.bool("include_progress") else true
            wbPrefsLoaded = true
        }
        launch { refreshWritebackStatus() }
    }

    LaunchedEffect(blockedReload) {
        blockedItems = runCatching { app.call("emby.blockedList") }.getOrNull().arr().mapNotNull {
            val o = it.obj() ?: return@mapNotNull null
            (o.str("id") ?: return@mapNotNull null) to (o.str("name") ?: "(没有名字)")
        }
        blockedLoaded = true
    }

    fun pushWritebackPrefs(newEnabled: Boolean, newRange: String, newProgress: Boolean) {
        if (!wbPrefsLoaded) return
        val old = Triple(wbEnabled, wbRange, wbProgress)
        wbEnabled = newEnabled
        wbRange = newRange
        wbProgress = newProgress
        scope.launch {
            val body = JsonObject(
                mapOf(
                    "enabled" to JsonPrimitive(newEnabled),
                    "range" to JsonPrimitive(newRange),
                    "include_progress" to JsonPrimitive(newProgress),
                )
            )
            runCatching {
                app.call("prefs.setWritebackSettings", JsonObject(mapOf("settings" to body)))
            }.onSuccess {
                refreshWritebackStatus()
            }.onFailure {
                wbEnabled = old.first
                wbRange = old.second
                wbProgress = old.third
                app.report(it)
            }
        }
    }

    LaunchedEffect(device) {
        val d = device ?: return@LaunchedEffect
        var interval = ((d.long("interval") ?: 5L).coerceIn(2L, 30L)) * 1000L
        val expiresSec = (d.long("expires_in") ?: 600L).coerceIn(60L, 600L)
        val deadlineMs = System.currentTimeMillis() + expiresSec * 1000L
        var consecutiveErrors = 0
        while (true) {
            if (System.currentTimeMillis() >= deadlineMs) {
                device = null
                app.toast("设备码已过期，请重新点击连接 Trakt", ToastKind.Error)
                return@LaunchedEffect
            }
            delay(interval)
            val res = runCatching {
                app.call("sync.traktPoll", args("device_code" to (d.str("device_code") ?: "")))
            }
            val r = res.getOrNull().obj()
            if (res.isFailure || r == null) {
                consecutiveErrors++
                if (consecutiveErrors >= 3) {
                    device = null
                    app.toast("网络不稳定，Trakt 授权轮询已中断，请重试", ToastKind.Error)
                    return@LaunchedEffect
                }
                continue
            }
            consecutiveErrors = 0
            when (r.str("state")) {
                "pending" -> Unit
                "slowDown" -> interval = (interval + 5_000L).coerceAtMost(30_000L)
                "authorized" -> {
                    device = null
                    reload++
                    app.toast("Trakt 已连接", ToastKind.Ok)
                    return@LaunchedEffect
                }
                "expired" -> {
                    device = null
                    app.toast("设备码已过期，请重新点击连接", ToastKind.Error)
                    return@LaunchedEffect
                }
                "denied" -> {
                    device = null
                    app.toast("授权请求已被拒绝", ToastKind.Error)
                    return@LaunchedEffect
                }
                else -> {
                    val detail = r.str("error").orEmpty()
                    device = null
                    app.toast(
                        if (detail.isNotEmpty()) "Trakt 连接失败：$detail" else "Trakt 连接失败",
                        ToastKind.Error,
                    )
                    return@LaunchedEffect
                }
            }
        }
    }

    LaunchedEffect(duckDevice) {
        val d = duckDevice ?: return@LaunchedEffect
        var interval = ((d.long("interval") ?: 5L).coerceIn(2L, 30L)) * 1000L
        val expiresSec = (d.long("expires_in") ?: 600L).coerceIn(60L, 600L)
        val deadlineMs = System.currentTimeMillis() + expiresSec * 1000L
        var consecutiveErrors = 0
        while (true) {
            if (System.currentTimeMillis() >= deadlineMs) {
                duckDevice = null
                app.toast("设备码已过期，请重新点击连接 Ducklog", ToastKind.Error)
                return@LaunchedEffect
            }
            delay(interval)
            val res = runCatching {
                app.call("sync.ducklogPoll", args("device_code" to (d.str("device_code") ?: "")))
            }
            val r = res.getOrNull().obj()
            if (res.isFailure || r == null) {
                consecutiveErrors++
                if (consecutiveErrors >= 3) {
                    duckDevice = null
                    app.toast("网络不稳定，Ducklog 授权轮询已中断，请重试", ToastKind.Error)
                    return@LaunchedEffect
                }
                continue
            }
            consecutiveErrors = 0
            when (r.str("state")) {
                "pending" -> Unit
                "slowDown" -> interval = (interval + 5_000L).coerceAtMost(30_000L)
                "authorized" -> {
                    duckDevice = null
                    reload++
                    app.toast("Ducklog 已连接", ToastKind.Ok)
                    return@LaunchedEffect
                }
                "expired" -> {
                    duckDevice = null
                    app.toast("设备码已过期，请重新点击连接 Ducklog", ToastKind.Error)
                    return@LaunchedEffect
                }
                "denied" -> {
                    duckDevice = null
                    app.toast("Ducklog 授权请求已被拒绝", ToastKind.Error)
                    return@LaunchedEffect
                }
                else -> {
                    val detail = r.str("error").orEmpty()
                    duckDevice = null
                    app.toast(
                        if (detail.isNotEmpty()) "Ducklog 连接失败：$detail" else "Ducklog 连接失败",
                        ToastKind.Error,
                    )
                    return@LaunchedEffect
                }
            }
        }
    }

    Column {
        GroupLabel("追剧账号同步")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            val tr = trakt
            val trConnected = tr != null && tr.bool("connected")
            if (!loaded) {
                SettingsRow("Trakt", value = "查询中…", arrow = false)
            } else if (trConnected) {
                val trNeedsReauth = tr.bool("needs_reauth")
                SettingsRow(
                    label = "Trakt",
                    value = tr.str("username") ?: "已连接",
                    sub = if (trNeedsReauth) "授权已过期，建议断开后重新连接" else null,
                    valueColor = if (trNeedsReauth) Lp.colors.warn else null,
                    arrow = false,
                )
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
                        Spacer(Modifier.height(Sp.x8))
                        LpButton(
                            text = "取消授权",
                            onClick = { device = null },
                            m = Modifier.fillMaxWidth(),
                            kind = BtnKind.Secondary,
                        )
                    }
                }
            }
            InsetHairline()
            val dl = ducklog
            val dlConnected = dl != null && dl.bool("connected")
            if (!loaded) {
                SettingsRow("Ducklog", value = "查询中…", arrow = false)
            } else if (dlConnected) {
                val dlNeedsReauth = dl.bool("needs_reauth")
                SettingsRow(
                    label = "Ducklog",
                    value = dl.str("username") ?: "已连接",
                    sub = if (dlNeedsReauth) "授权已过期，建议断开后重新连接" else null,
                    valueColor = if (dlNeedsReauth) Lp.colors.warn else null,
                    arrow = false,
                )
                InsetHairline()
                SettingsRow("断开 Ducklog", arrow = false, danger = true) {
                    scope.launch {
                        runCatching { app.call("sync.ducklogLogout") }
                            .onSuccess { reload++ }.onFailure { app.report(it) }
                    }
                }
            } else {
                SettingsRow("连接 Ducklog", sub = "兼容 Trakt · 设备码直连授权", arrow = true) {
                    scope.launch {
                        runCatching { app.call("sync.ducklogDeviceCode") }
                            .onSuccess { duckDevice = it.obj() }.onFailure { app.report(it) }
                    }
                }
                duckDevice?.let { d ->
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
                                    copyToClipboard(ctx, "Ducklog 设备码", code)
                                    app.toast("设备码已复制", ToastKind.Ok)
                                },
                                m = Modifier.weight(1f),
                                kind = BtnKind.Secondary,
                            )
                            PrimaryButton(
                                text = "打开授权页",
                                onClick = {
                                    copyToClipboard(ctx, "Ducklog 设备码", code)
                                    if (openBrowserUrl(ctx, verifyUrl)) {
                                        app.toast("设备码已复制，请在浏览器粘贴授权", ToastKind.Ok)
                                    } else {
                                        app.toast("未找到浏览器，已复制设备码", ToastKind.Info)
                                    }
                                },
                                m = Modifier.weight(1f),
                            )
                        }
                        Spacer(Modifier.height(Sp.x8))
                        LpButton(
                            text = "取消授权",
                            onClick = { duckDevice = null },
                            m = Modifier.fillMaxWidth(),
                            kind = BtnKind.Secondary,
                        )
                    }
                }
            }
            if (loaded && dlConnected) {
                InsetHairline()
                SettingsRow(
                    label = "从 Trakt 一键迁移到 Ducklog",
                    sub = if (!trConnected) {
                        "请先在上方连接 Trakt 账号，连接后可一键迁移观看历史、待看与收藏"
                    } else {
                        duckMigrateResult ?: "将 Trakt 观看历史、待看列表与收藏迁移至 Ducklog"
                    },
                    value = if (duckMigrating) "迁移中…" else if (!trConnected) "需先连 Trakt" else null,
                    arrow = !duckMigrating,
                ) {
                    if (!trConnected) {
                        app.toast("请先在上方连接 Trakt 账号", ToastKind.Info)
                    } else if (!duckMigrating) {
                        showDuckMigrateDialog = true
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x10))
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            val bg = bangumi
            val bgConnected = bg != null && bg.bool("connected")
            if (!loaded) {
                SettingsRow("Bangumi", value = "查询中…", arrow = false)
            } else if (bgConnected) {
                val bgNeedsReauth = bg.bool("needs_reauth")
                SettingsRow(
                    label = "Bangumi",
                    value = bg.str("username") ?: "已连接",
                    sub = if (bgNeedsReauth) "授权已过期，建议断开后重新连接" else null,
                    valueColor = if (bgNeedsReauth) Lp.colors.warn else null,
                    arrow = false,
                )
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

        GroupLabel("跨服务器同步")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "跨服务器续播",
                sub = "换服播放同一部影片时参考其他服务器的本机进度（默认关闭）",
                switch = crossResume,
                onSwitch = { v ->
                    if (!crossResumeLoaded) return@SettingsRow
                    val prev = crossResume
                    crossResume = v
                    scope.launch {
                        runCatching {
                            app.call("account.setCrossServerResume", args("enabled" to v))
                        }.onFailure {
                            crossResume = prev
                            app.report(it)
                        }
                    }
                },
            )
            InsetHairline()
            SettingsRow(
                label = "跨服务器进度回传",
                sub = "停播或标记已看后，异步回传强匹配条目到其他服务器",
                switch = wbEnabled,
                onSwitch = { v -> pushWritebackPrefs(v, wbRange, wbProgress) },
            )
            if (wbEnabled) {
                InsetHairline()
                SettingsRow(
                    label = "回传范围",
                    value = writebackRangeLabel(wbRange),
                    arrow = true,
                    onClick = { pickWbRange = true },
                )
                InsetHairline()
                SettingsRow(
                    label = "同步播放进度",
                    sub = "关闭时仅回传「已看完」状态",
                    switch = wbProgress,
                    onSwitch = { v -> pushWritebackPrefs(wbEnabled, wbRange, v) },
                )
            }
            InsetHairline()
            val pending = wbStatus?.long("pending") ?: 0L
            val running = wbStatus?.long("running") ?: 0L
            val failed = wbStatus?.long("failed_recent") ?: 0L
            val succeeded = wbStatus?.long("succeeded_recent") ?: 0L
            val lastWbErr = wbStatus.str("last_error").orEmpty()
            val wbSummary = buildString {
                if (pending + running > 0L) append("待处理 ${pending + running}")
                else if (failed > 0L) append("失败 $failed")
                else if (succeeded > 0L) append("已成功 $succeeded")
                else append("空闲")
            }
            SettingsRow(
                label = "回传队列状态",
                value = wbSummary,
                valueColor = if (failed > 0L) Lp.colors.bad else null,
                sub = lastWbErr.ifEmpty { "查看任务明细、重试失败项或清理已完成记录" },
                arrow = true,
                onClick = {
                    scope.launch { refreshWritebackStatus() }
                    showWbQueue = true
                },
            )
        }

        // WebDAV 云端自动配置同步（SPEC §4 / P3-3）
        WebDavCloudSyncSection()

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

    if (showDuckMigrateDialog) {
        var selHistory by remember { mutableStateOf(true) }
        var selWatchlist by remember { mutableStateOf(true) }
        var selFavorites by remember { mutableStateOf(false) }
        val anySelected = selHistory || selWatchlist || selFavorites
        val c = Lp.colors
        LpDialog(onDismiss = { showDuckMigrateDialog = false }, title = "确认从 Trakt 迁移到 Ducklog") {
            Column(
                Modifier.fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Sp.x12),
            ) {
                Text(
                    text = "请勾选需要迁移的项目。重复记录会自动跳过，不会删除或修改 Trakt 原数据。",
                    color = c.fg2,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 22.sp,
                )
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(c.s2)
                        .padding(Sp.x10),
                    verticalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    Row(
                        Modifier.fillMaxWidth()
                            .pressable({ selHistory = !selHistory })
                            .padding(vertical = Sp.x6),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = selHistory,
                            onCheckedChange = { selHistory = it },
                            colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                        )
                        Column(Modifier.weight(1f).padding(start = Sp.x6)) {
                            Text("观看历史（电影 + 剧集单集）", color = c.fg, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("保留原始观看时间，按 TMDB / IMDb 精确匹配", color = c.fg2, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .pressable({ selWatchlist = !selWatchlist })
                            .padding(vertical = Sp.x6),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = selWatchlist,
                            onCheckedChange = { selWatchlist = it },
                            colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                        )
                        Column(Modifier.weight(1f).padding(start = Sp.x6)) {
                            Text("待看列表（Watchlist）", color = c.fg, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("同步 Trakt 中的想看电影与追剧清单", color = c.fg2, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .pressable({ selFavorites = !selFavorites })
                            .padding(vertical = Sp.x6),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = selFavorites,
                            onCheckedChange = { selFavorites = it },
                            colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                        )
                        Column(Modifier.weight(1f).padding(start = Sp.x6)) {
                            Text("收藏列表（Favorites，可选）", color = c.fg, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("Ducklog 收藏上限 100 部，超出部分自动跳过", color = c.fg2, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    LpButton("取消", { showDuckMigrateDialog = false }, Modifier.weight(1f), BtnKind.Secondary)
                    PrimaryButton(
                        text = "确认开始迁移",
                        enabled = anySelected,
                        onClick = {
                            showDuckMigrateDialog = false
                            duckMigrating = true
                            duckMigrateResult = "正在从 Trakt 迁移到 Ducklog，请稍候…"
                            val h = selHistory
                            val w = selWatchlist
                            val f = selFavorites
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
                        m = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    if (pickWbRange) {
        OptionPickerSheet(
            title = "跨服回传范围",
            options = WRITEBACK_RANGE_LABELS,
            current = writebackRangeLabel(wbRange),
            onDismiss = { pickWbRange = false },
            onPick = { picked -> pushWritebackPrefs(wbEnabled, writebackRangeCode(picked), wbProgress) },
        )
    }

    if (showWbQueue) {
        WritebackQueueDialog(
            status = wbStatus,
            onDismiss = { showWbQueue = false },
            onRefresh = { scope.launch { refreshWritebackStatus() } },
            onRetry = { taskId ->
                scope.launch {
                    runCatching {
                        val a = if (taskId.isNullOrBlank()) null else args("task_id" to taskId)
                        if (a == null) app.call("emby.writebackRetry")
                        else app.call("emby.writebackRetry", a)
                    }.onSuccess { res ->
                        val n = res.obj().long("retried") ?: 0L
                        app.toast(if (n > 0) "已将 $n 条任务重新加入队列" else "没有可重试的失败任务", ToastKind.Ok)
                        refreshWritebackStatus()
                    }.onFailure { app.report(it) }
                }
            },
            onClearFinished = {
                scope.launch {
                    runCatching { app.call("emby.writebackClearFinished") }
                        .onSuccess { res ->
                            val n = res.obj().long("cleared") ?: 0L
                            app.toast("已清理 $n 条已结束记录", ToastKind.Ok)
                            refreshWritebackStatus()
                        }
                        .onFailure { app.report(it) }
                }
            },
        )
    }
}

@Composable
private fun WritebackQueueDialog(
    status: JsonObject?,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onRetry: (String?) -> Unit,
    onClearFinished: () -> Unit,
) {
    val c = Lp.colors
    val items = status?.get("items").arr().mapNotNull { it.obj() }
    val pending = status?.long("pending") ?: 0L
    val running = status?.long("running") ?: 0L
    val succeeded = status?.long("succeeded_recent") ?: 0L
    val failed = status?.long("failed_recent") ?: 0L

    LpDialog(onDismiss = onDismiss, title = "跨服回传队列") {
        Column(
            Modifier.fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            Text(
                "等待 $pending · 运行 $running · 成功 $succeeded · 失败 $failed",
                color = c.fg2,
                style = Lp.type.metaNum,
            )
            if (items.isEmpty()) {
                Dim3("当前没有回传任务记录。")
            } else {
                items.take(40).forEach { tk ->
                    val taskId = tk.str("task_id").orEmpty()
                    val state = tk.str("state").orEmpty()
                    val title = tk.str("title").orEmpty().ifBlank { tk.str("record_id").orEmpty() }
                    val target = tk.str("target_server").orEmpty()
                    val err = tk.str("last_error").orEmpty()
                    val played = tk.bool("played")
                    val posSec = (tk.long("position_ticks") ?: 0L) / 10_000_000L
                    val progLabel = if (played) "已看完" else "${posSec / 60}:${"%02d".format(posSec % 60)}"
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(LpRadius.card))
                            .background(c.s2)
                            .padding(Sp.x12),
                        verticalArrangement = Arrangement.spacedBy(Sp.x4),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                title,
                                color = c.fg,
                                style = Lp.type.body,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                writebackStateLabel(state),
                                color = when (state) {
                                    "succeeded" -> c.ok
                                    "failed" -> c.bad
                                    "pending", "running" -> c.acc
                                    else -> c.fg3
                                },
                                style = Lp.type.meta,
                                modifier = Modifier.padding(start = Sp.x8),
                            )
                        }
                        Text(
                            "$progLabel → $target",
                            color = c.fg3,
                            style = Lp.type.metaNum,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (err.isNotEmpty()) {
                            Text(err, color = c.bad, style = Lp.type.meta, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (state == "failed" && taskId.isNotEmpty()) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                LpButton(
                                    text = "重试",
                                    onClick = { onRetry(taskId) },
                                    kind = BtnKind.Secondary,
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x12))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x8)) {
            LpButton("刷新", onRefresh, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("清理已结束", onClearFinished, Modifier.weight(1f), BtnKind.Secondary)
        }
        Spacer(Modifier.height(Sp.x8))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x8)) {
            LpButton("关闭", onDismiss, Modifier.weight(1f), BtnKind.Secondary)
            PrimaryButton("重试全部失败", { onRetry(null) }, Modifier.weight(1f), enabled = failed > 0L)
        }
    }
}

// ---------------------------------------------------------------- WebDAV 云端自动同步（SPEC §4 / P3-3）

@Composable
private fun WebDavCloudSyncSection() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()

    var cfg by remember { mutableStateOf<JsonObject?>(null) }
    var status by remember { mutableStateOf<JsonObject?>(null) }
    var coreUnavailable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var showConfigDialog by remember { mutableStateOf(false) }
    var showChangePassDialog by remember { mutableStateOf(false) }
    var showDisableDialog by remember { mutableStateOf(false) }
    var initialChoiceSummary by remember { mutableStateOf<JsonObject?>(null) }
    var showInitialChoice by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }

    suspend fun refreshAll() {
        val cfgRes = runCatching { app.call("sync.webdavGetConfig").obj() }
        val stRes = runCatching { app.call("sync.webdavStatus").obj() }
        if (cfgRes.isFailure && stRes.isFailure) {
            coreUnavailable = true
            return
        }
        coreUnavailable = false
        cfgRes.getOrNull()?.let { cfg = it }
        stRes.getOrNull()?.let { st ->
            status = st
            val state = st.str("state").orEmpty()
            if (state == "needs_initial_choice") {
                initialChoiceSummary = st["remote_summary"].obj() ?: st
                showInitialChoice = true
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshAll()
        app.core.events.collect { ev ->
            if (ev.name == "cloudsync.status") {
                refreshAll()
            }
        }
    }

    val enabled = cfg?.bool("enabled") ?: false
    val endpoint = cfg.str("endpoint").orEmpty()
    val username = cfg.str("username").orEmpty()
    val hasPassword = cfg?.bool("has_password") ?: false
    val hasPassphrase = cfg?.bool("has_passphrase") ?: false
    val wifiOnly = if (cfg != null && cfg!!.containsKey("wifi_only")) cfg.bool("wifi_only") else true
    val etagSupported = if (cfg != null && cfg!!.containsKey("etag_supported")) cfg.bool("etag_supported") else true
    val curState = status.str("state")?.takeIf { it.isNotBlank() }
        ?: cfg.str("last_state")?.takeIf { it.isNotBlank() }
        ?: if (enabled) "idle" else "disabled"
    val lastError = status.str("last_error")?.takeIf { it.isNotBlank() }
        ?: cfg.str("last_error").orEmpty()
    val lastSyncMs = status?.long("last_sync_at") ?: cfg?.long("last_sync_at") ?: 0L
    val pendingPlugins = status?.get("pending_plugins").arr().mapNotNull { it.obj() }

    val statusColor = when (curState.lowercase()) {
        "error" -> Lp.colors.bad
        "needs_initial_choice" -> Lp.colors.warn
        "idle" -> if (enabled) Lp.colors.ok else Lp.colors.fg2
        "checking", "merging", "uploading", "syncing" -> Lp.colors.acc
        else -> Lp.colors.fg2
    }

    GroupLabel("WebDAV 云同步")
    SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
        SettingsRow(
            label = "同步状态",
            value = if (coreUnavailable) "核心未就绪" else webdavStateLabel(curState),
            valueColor = if (coreUnavailable) Lp.colors.fg3 else statusColor,
            sub = when {
                coreUnavailable -> "当前核心构建尚未启用 sync.webdav* 命令"
                lastError.isNotEmpty() -> lastError
                lastSyncMs > 0L -> "上次同步：${formatEpochMs(lastSyncMs)}"
                endpoint.isNotEmpty() -> endpoint
                else -> "端到端加密自动同步配置、历史、收藏与插件数据"
            },
            arrow = false,
        )
        if (!etagSupported && enabled) {
            InsetHairline()
            SettingsRow(
                label = "并发锁提示",
                sub = "当前 WebDAV 服务器不支持 ETag/If-Match，已降级为写前校验模式",
                valueColor = Lp.colors.warn,
                arrow = false,
            )
        }
        InsetHairline()
        SettingsRow(
            label = if (endpoint.isEmpty()) "配置 WebDAV" else "编辑 WebDAV 配置",
            sub = if (hasPassphrase) "已设置端到端加密口令" else "需设置独立加密口令以保护敏感数据",
            arrow = true,
            onClick = { showConfigDialog = true },
        )
        InsetHairline()
        SettingsRow(
            label = "仅 Wi-Fi 自动同步",
            sub = "移动端使用蜂窝流量时不自动触发后台同步",
            switch = wifiOnly,
            onSwitch = { v ->
                if (coreUnavailable || endpoint.isEmpty()) {
                    app.toast("请先配置 WebDAV 服务器", ToastKind.Info)
                    return@SettingsRow
                }
                scope.launch {
                    val body = JsonObject(
                        mapOf(
                            "enabled" to JsonPrimitive(enabled),
                            "endpoint" to JsonPrimitive(endpoint),
                            "username" to JsonPrimitive(username),
                            "wifi_only" to JsonPrimitive(v),
                        )
                    )
                    runCatching { app.call("sync.webdavSetConfig", body) }
                        .onSuccess { refreshAll() }
                        .onFailure { app.report(it) }
                }
            },
        )
        if (endpoint.isNotEmpty()) {
            InsetHairline()
            SettingsRow(
                label = "测试连接",
                sub = testMessage ?: "检测 WebDAV 连通性、ETag 与云端现有同步库",
                arrow = true,
                onClick = {
                    if (busy) return@SettingsRow
                    busy = true
                    scope.launch {
                        runCatching {
                            app.call(
                                "sync.webdavTest",
                                args("endpoint" to endpoint, "username" to username),
                            ).obj()
                        }.onSuccess { r ->
                            val hasManifest = r?.bool("has_manifest") == true || r?.bool("exists") == true
                            val etag = r?.bool("etag_supported") == true
                            val msg = buildString {
                                append(if (hasManifest) "连接成功，检测到已有云端同步库" else "连接成功，云端为空可新建")
                                append(if (etag) "（支持 ETag）" else "（不支持 ETag）")
                            }
                            testMessage = msg
                            app.toast(msg, ToastKind.Ok)
                            if (hasManifest || r.str("state") == "needs_initial_choice") {
                                initialChoiceSummary = r?.get("remote_summary").obj() ?: r
                                showInitialChoice = true
                            }
                        }.onFailure { err ->
                            testMessage = err.message ?: "连接失败"
                            app.report(err)
                        }
                        busy = false
                    }
                },
            )
            InsetHairline()
            SettingsRow(
                label = if (busy) "同步中…" else "立即同步",
                sub = "忽略节流立即执行一次双向同步",
                arrow = true,
                onClick = {
                    if (busy) return@SettingsRow
                    busy = true
                    scope.launch {
                        runCatching {
                            app.call("sync.webdavSyncNow", args("force_full" to false)).obj()
                        }.onSuccess { r ->
                            status = r
                            if (r.str("state") == "needs_initial_choice") {
                                initialChoiceSummary = r?.get("remote_summary").obj() ?: r
                                showInitialChoice = true
                            } else {
                                app.toast("云同步已完成", ToastKind.Ok)
                            }
                            refreshAll()
                        }.onFailure { err ->
                            app.report(err)
                        }
                        busy = false
                    }
                },
            )
            if (curState == "needs_initial_choice") {
                InsetHairline()
                SettingsRow(
                    label = "处理首次接入冲突",
                    sub = "检测到云端已有同步库，请选择合并或覆盖策略",
                    value = "去选择",
                    valueColor = Lp.colors.warn,
                    arrow = true,
                    onClick = { showInitialChoice = true },
                )
            }
            if (hasPassphrase) {
                InsetHairline()
                SettingsRow(
                    label = "更改加密口令",
                    sub = "验证旧口令并全量重加密云端分片",
                    arrow = true,
                    onClick = { showChangePassDialog = true },
                )
            }
            InsetHairline()
            SettingsRow(
                label = "断开 WebDAV",
                sub = "停止自动同步，保留云端与本地数据",
                arrow = false,
                danger = true,
                onClick = { showDisableDialog = true },
            )
        }
    }
    if (pendingPlugins.isNotEmpty()) {
        Spacer(Modifier.height(Sp.x8))
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "云端插件同步提示",
                sub = "检测到云端有 ${pendingPlugins.size} 个插件记录，可在「插件」页按需安装",
                arrow = false,
            )
        }
    }
    Dim3(
        "敏感域（账号、偏好、历史、收藏、插件 KV/数据）均采用本地口令派生 AES-256-GCM 端到端加密上传；密钥区（secrets.bin）永不上云。",
        Modifier.padding(horizontal = Sp.x20, vertical = Sp.x8),
        maxLines = 3,
    )

    if (showConfigDialog) {
        val savedScopes = cfg?.get("scopes").obj()
        WebDavConfigDialog(
            initEnabled = enabled,
            initEndpoint = endpoint,
            initUsername = username,
            hasSavedPassword = hasPassword,
            hasSavedPassphrase = hasPassphrase,
            initWifiOnly = wifiOnly,
            initScopes = WEBDAV_SCOPES.associate { item ->
                item.key to (
                    if (savedScopes != null && savedScopes.containsKey(item.key)) savedScopes.bool(item.key)
                    else item.defaultOn
                )
            },
            onDismiss = { showConfigDialog = false },
            onSave = { en, ep, user, pass, passphrase, wifi, scopesMap ->
                scope.launch {
                    val body = buildMap<String, JsonElement> {
                        put("enabled", JsonPrimitive(en))
                        put("endpoint", JsonPrimitive(ep))
                        put("username", JsonPrimitive(user))
                        if (pass.isNotEmpty()) put("password", JsonPrimitive(pass))
                        if (passphrase.isNotEmpty()) put("passphrase", JsonPrimitive(passphrase))
                        put("wifi_only", JsonPrimitive(wifi))
                        put("scopes", JsonObject(scopesMap.mapValues { JsonPrimitive(it.value) }))
                    }
                    runCatching { app.call("sync.webdavSetConfig", JsonObject(body)).obj() }
                        .onSuccess { res ->
                            showConfigDialog = false
                            app.toast("WebDAV 配置已保存", ToastKind.Ok)
                            refreshAll()
                            if (res.str("state") == "needs_initial_choice") {
                                initialChoiceSummary = res?.get("remote_summary").obj() ?: res
                                showInitialChoice = true
                            }
                        }
                        .onFailure { app.report(it) }
                }
            },
        )
    }

    if (showInitialChoice) {
        WebDavInitialChoiceDialog(
            summary = initialChoiceSummary,
            onDismiss = { showInitialChoice = false },
            onSelect = { mode ->
                showInitialChoice = false
                busy = true
                scope.launch {
                    runCatching {
                        app.call("sync.webdavResolveInitial", args("mode" to mode)).obj()
                    }.onSuccess {
                        app.toast("首次云同步已完成", ToastKind.Ok)
                        refreshAll()
                    }.onFailure { app.report(it) }
                    busy = false
                }
            },
        )
    }

    if (showChangePassDialog) {
        WebDavChangePassphraseDialog(
            onDismiss = { showChangePassDialog = false },
            onSubmit = { oldPass, newPass ->
                scope.launch {
                    runCatching {
                        app.call(
                            "sync.webdavChangePassphrase",
                            args("old_passphrase" to oldPass, "new_passphrase" to newPass),
                        )
                    }.onSuccess {
                        showChangePassDialog = false
                        app.toast("云同步加密口令已更新并重加密", ToastKind.Ok)
                        refreshAll()
                    }.onFailure { app.report(it) }
                }
            },
        )
    }

    if (showDisableDialog) {
        LpDialog(onDismiss = { showDisableDialog = false }, title = "断开 WebDAV 云同步") {
            Dim2("断开后将停止自动同步，云端备份与本机数据都会保留。")
            Spacer(Modifier.height(Sp.x16))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("取消", { showDisableDialog = false }, Modifier.weight(1f), BtnKind.Secondary)
                LpButton(
                    text = "确认断开",
                    kind = BtnKind.Danger,
                    onClick = {
                        scope.launch {
                            runCatching { app.call("sync.webdavDisable", args("wipe_local_state" to false)) }
                                .onSuccess {
                                    showDisableDialog = false
                                    app.toast("已断开 WebDAV 云同步", ToastKind.Ok)
                                    refreshAll()
                                }
                                .onFailure { app.report(it) }
                        }
                    },
                    m = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun WebDavConfigDialog(
    initEnabled: Boolean,
    initEndpoint: String,
    initUsername: String,
    hasSavedPassword: Boolean,
    hasSavedPassphrase: Boolean,
    initWifiOnly: Boolean,
    initScopes: Map<String, Boolean>,
    onDismiss: () -> Unit,
    onSave: (Boolean, String, String, String, String, Boolean, Map<String, Boolean>) -> Unit,
) {
    val c = Lp.colors
    var enabled by remember { mutableStateOf(initEnabled) }
    var endpoint by remember { mutableStateOf(initEndpoint) }
    var username by remember { mutableStateOf(initUsername) }
    var password by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var wifiOnly by remember { mutableStateOf(initWifiOnly) }
    var scopes by remember { mutableStateOf(initScopes) }
    val showHttpWarn = endpoint.trim().lowercase().startsWith("http://") && !isLanHttpEndpoint(endpoint)

    LpDialog(onDismiss = onDismiss, title = "配置 WebDAV 云同步") {
        Column(
            Modifier.fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("启用自动云同步", color = c.fg, style = Lp.type.body, modifier = Modifier.weight(1f))
                Switch(
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = c.ok,
                        checkedThumbColor = Color.White,
                        uncheckedTrackColor = c.s3,
                        uncheckedThumbColor = c.fg2,
                        uncheckedBorderColor = Color.Transparent,
                    ),
                )
            }
            LpField(endpoint, { endpoint = it }, "https://dav.example.com/dav", label = "WebDAV 地址")
            if (showHttpWarn) {
                Text(
                    "检测到非局域网 HTTP 地址，建议改用 HTTPS 以防传输风险。",
                    color = c.warn,
                    style = Lp.type.meta,
                )
            }
            LpField(username, { username = it }, "用户名", label = "账号")
            LpField(
                value = password,
                onChange = { password = it },
                placeholder = if (hasSavedPassword) "留空表示保持已保存密码" else "WebDAV 密码 / 应用密码",
                label = "密码",
                password = true,
            )
            LpField(
                value = passphrase,
                onChange = { passphrase = it },
                placeholder = if (hasSavedPassphrase) "留空表示保持当前加密口令" else "用于端到端加密的独立口令",
                label = "端到端加密口令",
                password = true,
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("仅 Wi-Fi 自动同步", color = c.fg, style = Lp.type.body, modifier = Modifier.weight(1f))
                Switch(
                    checked = wifiOnly,
                    onCheckedChange = { wifiOnly = it },
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = c.ok,
                        checkedThumbColor = Color.White,
                        uncheckedTrackColor = c.s3,
                        uncheckedThumbColor = c.fg2,
                        uncheckedBorderColor = Color.Transparent,
                    ),
                )
            }
            Text("同步范围", color = c.fg2, style = Lp.type.meta)
            WEBDAV_SCOPES.forEach { item ->
                val checked = scopes[item.key] ?: item.defaultOn
                Row(
                    Modifier.fillMaxWidth()
                        .pressable({ scopes = scopes + (item.key to !checked) })
                        .padding(vertical = Sp.x2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { scopes = scopes + (item.key to it) },
                        colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                    )
                    Text(item.label, color = c.fg, style = Lp.type.meta, modifier = Modifier.weight(1f))
                }
            }
        }
        Spacer(Modifier.height(Sp.x12))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onDismiss, Modifier.weight(1f), BtnKind.Secondary)
            PrimaryButton(
                text = "保存",
                onClick = {
                    val ep = endpoint.trim()
                    if (ep.isEmpty()) return@PrimaryButton
                    onSave(enabled, ep, username.trim(), password, passphrase, wifiOnly, scopes)
                },
                enabled = endpoint.isNotBlank() && (!enabled || hasSavedPassphrase || passphrase.isNotBlank()),
                m = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun WebDavInitialChoiceDialog(
    summary: JsonObject?,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val c = Lp.colors
    var confirmOverwriteCloud by remember { mutableStateOf(false) }
    val remoteAccounts = summary?.long("accounts") ?: summary?.long("account_count")
    val remoteHistory = summary?.long("history") ?: summary?.long("history_count")
    val remoteDevices = summary?.long("devices") ?: summary?.long("device_count")
    val updatedMs = summary?.long("updated_at_ms") ?: summary?.long("updated_at") ?: 0L

    LpDialog(onDismiss = onDismiss, title = "检测到云端已有同步库") {
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            Dim2("为避免空状态意外覆盖云端数据，请选择首次接入策略：")
            val summaryText = buildList {
                if (remoteAccounts != null) add("账号 $remoteAccounts 个")
                if (remoteHistory != null) add("历史 $remoteHistory 条")
                if (remoteDevices != null) add("设备 $remoteDevices 台")
                if (updatedMs > 0L) add("更新于 ${formatEpochMs(updatedMs)}")
            }.joinToString(" · ")
            if (summaryText.isNotEmpty()) {
                Text(summaryText, color = c.fg2, style = Lp.type.metaNum)
            }
            PrimaryButton("合并两端（推荐）", { onSelect("merge") }, Modifier.fillMaxWidth())
            LpButton(
                text = "以云端为准（先备份本地）",
                onClick = { onSelect("pull_overwrite") },
                m = Modifier.fillMaxWidth(),
                kind = BtnKind.Secondary,
            )
            if (!confirmOverwriteCloud) {
                LpButton(
                    text = "以本地为准（覆盖云端）",
                    onClick = { confirmOverwriteCloud = true },
                    m = Modifier.fillMaxWidth(),
                    kind = BtnKind.Danger,
                )
            } else {
                Text(
                    "将归档旧云端 manifest 后用本机数据覆盖云端，确定继续吗？",
                    color = c.bad,
                    style = Lp.type.meta,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    LpButton("取消覆盖", { confirmOverwriteCloud = false }, Modifier.weight(1f), BtnKind.Secondary)
                    LpButton("确认覆盖云端", { onSelect("push_overwrite") }, Modifier.weight(1f), BtnKind.Danger)
                }
            }
            LpButton("稍后再说", onDismiss, Modifier.fillMaxWidth(), BtnKind.Secondary)
        }
    }
}

@Composable
private fun WebDavChangePassphraseDialog(
    onDismiss: () -> Unit,
    onSubmit: (String, String) -> Unit,
) {
    var oldPass by remember { mutableStateOf("") }
    var newPass by remember { mutableStateOf("") }
    var confirmPass by remember { mutableStateOf("") }
    val mismatch = confirmPass.isNotEmpty() && newPass != confirmPass

    LpDialog(onDismiss = onDismiss, title = "更改同步加密口令") {
        Column(verticalArrangement = Arrangement.spacedBy(Sp.x10)) {
            Dim3("修改后会验证旧口令，并把全部云端分片用新口令重新加密上传。")
            LpField(oldPass, { oldPass = it }, "输入当前加密口令", label = "旧口令", password = true)
            LpField(newPass, { newPass = it }, "输入新加密口令", label = "新口令", password = true)
            LpField(
                value = confirmPass,
                onChange = { confirmPass = it },
                placeholder = "再次输入新口令",
                label = "确认新口令",
                password = true,
                error = if (mismatch) "两次输入的新口令不一致" else null,
            )
            Spacer(Modifier.height(Sp.x4))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("取消", onDismiss, Modifier.weight(1f), BtnKind.Secondary)
                PrimaryButton(
                    text = "确认修改",
                    enabled = oldPass.isNotBlank() && newPass.isNotBlank() && newPass == confirmPass,
                    onClick = { onSubmit(oldPass, newPass) },
                    m = Modifier.weight(1f),
                )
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

// ---------------------------------------------------------------- 数据与存储（缓存 + 备份与还原 + 口令搬迁 + 日志与目录）

private const val MAX_BACKUP_BYTES = 16 * 1024 * 1024

private fun strippedSecretLabel(key: String): String = when (key) {
    "trakt_token" -> "Trakt 令牌"
    "ducklog_token" -> "Ducklog 令牌"
    "bangumi_token" -> "Bangumi 令牌"
    "proxy_credentials" -> "代理账密"
    "ai_api_key" -> "AI API Key"
    "calendar_unlock_order" -> "爱发电订单号"
    "uhd_danmaku_token" -> "UHD 弹幕源 Token"
    else -> key
}

private fun readTextWithLimit(ctx: Context, uri: Uri, maxBytes: Int): String {
    val input = ctx.contentResolver.openInputStream(uri) ?: error("无法打开目标文件")
    input.use { stream ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                error("文件超过安全上限（${maxBytes / (1024 * 1024)}MB）")
            }
            out.write(buf, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}

private fun readClipboardText(ctx: Context): String = runCatching {
    val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return@runCatching ""
    val item = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return@runCatching ""
    item.coerceToText(ctx)?.toString().orEmpty()
}.getOrDefault("")

private data class PendingBackupImport(
    val content: String,
    val preview: JsonObject,
    val sourceLabel: String,
)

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
    var pendingImport by remember { mutableStateOf<PendingBackupImport?>(null) }

    // 口令搬迁（LPSYNC1:）
    var exportedTransfer by remember { mutableStateOf<JsonObject?>(null) }
    var showImportTransfer by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch { paths = runCatching { app.call("system.dataPaths") }.getOrNull().obj().str("root") }
        launch {
            size = runCatching { app.call("system.cacheSize") }.getOrNull().obj()
                .long("bytes")?.let { "%.1f MB".format(it / 1024.0 / 1024.0) }
        }
    }

    suspend fun previewAndConfirm(content: String, sourceLabel: String) {
        val pv = app.call("prefs.backupPreview", args("content" to content)).obj()
            ?: error("备份预览失败，无法解析内容")
        pendingImport = PendingBackupImport(content = content, preview = pv, sourceLabel = sourceLabel)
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
                ).obj() ?: error("核心层没有返回导出结果")
                val text = r.str("content") ?: error("核心层没有给出内容")
                withContext(Dispatchers.IO) {
                    val out = ctx.contentResolver.openOutputStream(uri)
                        ?: error("无法打开目标文件进行写入")
                    out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }
                val stripped = r.strList("stripped_secrets")
                val warn = r.str("warning").orEmpty()
                backupNote = buildString {
                    append("已导出 ${r.long("bytes") ?: 0} 字节。")
                    if (warn.isNotEmpty()) append("\n$warn")
                    if (stripped.isNotEmpty()) {
                        append("\n已自动剥离敏感项：")
                        append(stripped.joinToString("、") { strippedSecretLabel(it) })
                    }
                }
            }.onSuccess {
                app.toast("备份已导出", ToastKind.Ok)
            }.onFailure {
                app.report(it)
            }
        }
    }

    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val text = withContext(Dispatchers.IO) {
                    readTextWithLimit(ctx, uri, MAX_BACKUP_BYTES)
                }
                previewAndConfirm(text, "备份文件")
            }.onFailure { app.report(it) }
        }
    }

    val saveLog = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val diag = runCatching { app.call("system.exportDiagnostics") }.getOrNull()
                val text = "== 诊断 ==\n" + (diag?.toString() ?: "取不到") + "\n\n" + Logs.dump()
                withContext(Dispatchers.IO) {
                    val out = ctx.contentResolver.openOutputStream(uri)
                        ?: error("无法打开日志文件进行写入")
                    out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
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
                sub = "PC 与 TV 端可直接读取同一份 .lpbak 备份文件",
                arrow = true,
                onClick = {
                    if (!withAccounts && !withSettings) {
                        app.toast("请至少勾选一项要导出的内容", ToastKind.Info)
                        return@SettingsRow
                    }
                    saveBackup.launch("LinPlayer-备份-" + System.currentTimeMillis() + ".lpbak")
                },
            )
            InsetHairline()
            SettingsRow(
                label = "从文件还原",
                sub = "先预览并勾选要还原的分区，再安全合并导入",
                arrow = true,
                onClick = { openBackup.launch(arrayOf("*/*")) },
            )
        }
        Dim3(
            "包含账号的备份文件带有服务器登录凭据（仅做混淆），请勿公开分享；仅导出设置会自动剥离 6 类敏感凭据。",
            Modifier.padding(horizontal = Sp.x20, vertical = Sp.x8),
            maxLines = 3,
        )
        backupNote?.let {
            Dim2(it, Modifier.padding(horizontal = Sp.x20, vertical = Sp.x4), maxLines = 6)
        }

        GroupLabel("口令搬迁（LPSYNC1）")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "导出搬迁口令",
                sub = "生成包含服务器账号的文本口令，方便粘贴至其他设备",
                arrow = true,
                onClick = {
                    scope.launch {
                        runCatching { app.call("prefs.configExportQr").obj() ?: error("未返回口令") }
                            .onSuccess { exportedTransfer = it }
                            .onFailure { app.report(it) }
                    }
                },
            )
            InsetHairline()
            SettingsRow(
                label = "导入搬迁口令",
                sub = "粘贴 LPSYNC1: 口令，先预览账号后再确认合并",
                arrow = true,
                onClick = { showImportTransfer = true },
            )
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

    pendingImport?.let { pending ->
        BackupPreviewDialog(
            preview = pending.preview,
            sourceLabel = pending.sourceLabel,
            onDismiss = { pendingImport = null },
            onConfirm = { sections ->
                pendingImport = null
                scope.launch {
                    runCatching {
                        val anyAccounts = sections["accounts"] == true
                        val anySettings = sections.entries.any { it.key != "accounts" && it.value }
                        val sectionsJson = JsonObject(sections.mapValues { JsonPrimitive(it.value) })
                        val req = JsonObject(
                            mapOf(
                                "content" to JsonPrimitive(pending.content),
                                "accounts" to JsonPrimitive(anyAccounts),
                                "settings" to JsonPrimitive(anySettings),
                                "sections" to sectionsJson,
                            )
                        )
                        app.call("prefs.backupImport", req).obj() ?: error("导入未返回结果")
                    }.onSuccess { r ->
                        val pv = pending.preview
                        val skipped = r.long("skipped") ?: 0L
                        backupNote = buildString {
                            append("来源：${pv.str("from") ?: pending.sourceLabel}；")
                            append("合并 ${r.long("imported") ?: 0} 台")
                            if (skipped > 0L) append("（跳过损坏 $skipped 台）")
                            append("，当前共 ${r.long("total") ?: 0} 台。")
                            if (r.bool("settings_restored")) append("所选设置已还原，重启后全部生效。")
                            else append("未还原设置项。")
                        }
                        app.toast("已安全合并导入", ToastKind.Ok)
                    }.onFailure { app.report(it) }
                }
            },
        )
    }

    exportedTransfer?.let { exp ->
        val payload = exp.str("payload").orEmpty()
        val count = exp.long("count") ?: 0L
        val warning = exp.str("warning").orEmpty().ifBlank {
            "这段口令包含你所有服务器的登录凭据，请勿公开分享。"
        }
        LpDialog(onDismiss = { exportedTransfer = null }, title = "搬迁口令（$count 台服务器）") {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.x10)) {
                Text(warning, color = Lp.colors.warn, style = Lp.type.meta)
                Column(
                    Modifier.fillMaxWidth()
                        .heightIn(max = 160.dp)
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(Lp.colors.s2)
                        .verticalScroll(rememberScrollState())
                        .padding(Sp.x10),
                ) {
                    Text(
                        text = if (payload.length > 600) payload.take(600) + "…" else payload,
                        color = Lp.colors.fg2,
                        style = Lp.type.meta,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    LpButton("关闭", { exportedTransfer = null }, Modifier.weight(1f), BtnKind.Secondary)
                    PrimaryButton(
                        text = "复制口令",
                        onClick = {
                            copyToClipboard(ctx, "LinPlayer 搬迁口令", payload)
                            app.toast("搬迁口令已复制", ToastKind.Ok)
                        },
                        m = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    if (showImportTransfer) {
        var draft by remember { mutableStateOf("") }
        var previewing by remember { mutableStateOf(false) }
        LpDialog(onDismiss = { if (!previewing) showImportTransfer = false }, title = "导入搬迁口令") {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.x10)) {
                Dim3("粘贴以 LPSYNC1: 开头的搬迁口令，预览确认后才会合并账号。")
                LpField(draft, { draft = it }, "LPSYNC1:...", lines = 4)
                LpButton(
                    text = "从剪贴板粘贴",
                    onClick = {
                        val pasted = readClipboardText(ctx).trim()
                        if (pasted.isEmpty()) app.toast("剪贴板是空的", ToastKind.Info)
                        else draft = pasted
                    },
                    m = Modifier.fillMaxWidth(),
                    kind = BtnKind.Secondary,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    LpButton("取消", { showImportTransfer = false }, Modifier.weight(1f), BtnKind.Secondary, enabled = !previewing)
                    PrimaryButton(
                        text = "预览导入",
                        loading = previewing,
                        enabled = !previewing && draft.isNotBlank(),
                        onClick = {
                            val text = draft.trim()
                            previewing = true
                            scope.launch {
                                runCatching {
                                    previewAndConfirm(text, "搬迁口令")
                                }.onSuccess {
                                    showImportTransfer = false
                                }.onFailure {
                                    app.report(it)
                                }
                                previewing = false
                            }
                        },
                        m = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun BackupPreviewDialog(
    preview: JsonObject,
    sourceLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (Map<String, Boolean>) -> Unit,
) {
    val c = Lp.colors
    val from = preview.str("from")?.takeIf { it.isNotBlank() } ?: sourceLabel
    val exportTime = preview.long("export_time") ?: 0L
    val accountCount = preview.long("accounts") ?: 0L
    val accountNames = preview.strList("account_names")
    val skippedAccounts = preview.long("skipped_accounts") ?: 0L
    val warnings = preview.strList("warnings")

    val hasAccounts = preview.bool("has_accounts") || accountCount > 0L
    val hasPrefs = preview.bool("has_prefs")
    val hasDanmaku = preview.bool("has_danmaku")
    val hasProxy = preview.bool("has_proxy")
    val hasSyncAccounts = preview.bool("has_sync_accounts")
    val hasCompanion = preview.bool("has_companion")
    val hasTheme = preview.bool("has_theme")

    var selAccounts by remember { mutableStateOf(hasAccounts) }
    var selPrefs by remember { mutableStateOf(hasPrefs) }
    var selDanmaku by remember { mutableStateOf(hasDanmaku) }
    var selProxy by remember { mutableStateOf(hasProxy) }
    var selSyncAccounts by remember { mutableStateOf(hasSyncAccounts) }
    var selCompanion by remember { mutableStateOf(hasCompanion) }
    var selTheme by remember { mutableStateOf(hasTheme) }

    val availableSections = buildList {
        if (hasAccounts) add("accounts" to "服务器账号（$accountCount 台）")
        if (hasPrefs) add("prefs" to "偏好设置")
        if (hasDanmaku) add("danmaku_sources" to "自定义弹幕源")
        if (hasProxy) add("proxy" to "网络代理配置")
        if (hasSyncAccounts) add("sync_accounts" to "第三方同步账号（Trakt / Bangumi）")
        if (hasCompanion) add("companion" to "电视扫码遥控开关")
        if (hasTheme) add("theme" to "主题设置")
    }

    val selectedMap = mapOf(
        "accounts" to (hasAccounts && selAccounts),
        "prefs" to (hasPrefs && selPrefs),
        "danmaku_sources" to (hasDanmaku && selDanmaku),
        "proxy" to (hasProxy && selProxy),
        "sync_accounts" to (hasSyncAccounts && selSyncAccounts),
        "companion" to (hasCompanion && selCompanion),
        "theme" to (hasTheme && selTheme),
    )
    val anySelected = selectedMap.values.any { it }

    LpDialog(onDismiss = onDismiss, title = "确认导入预览") {
        Column(
            Modifier.fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(LpRadius.card))
                    .background(c.s2)
                    .padding(Sp.x12),
                verticalArrangement = Arrangement.spacedBy(Sp.x4),
            ) {
                Text("来源：$from", color = c.fg, style = Lp.type.body)
                if (exportTime > 0L) {
                    Text("导出时间：${formatEpochSec(exportTime)}", color = c.fg2, style = Lp.type.metaNum)
                }
                if (skippedAccounts > 0L) {
                    Text("检测到 $skippedAccounts 条损坏账号将被跳过", color = c.warn, style = Lp.type.meta)
                }
                if (accountNames.isNotEmpty()) {
                    val more = if (accountCount > accountNames.size) " 等共 $accountCount 台" else ""
                    Text(
                        "包含服务器：${accountNames.joinToString("、")}$more",
                        color = c.fg2,
                        style = Lp.type.meta,
                    )
                }
            }

            if (warnings.isNotEmpty()) {
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(c.s2)
                        .padding(Sp.x12),
                    verticalArrangement = Arrangement.spacedBy(Sp.x4),
                ) {
                    warnings.forEach { w ->
                        Text("⚠ $w", color = c.warn, style = Lp.type.meta)
                    }
                }
            }

            if (availableSections.isEmpty()) {
                Dim3("这份内容不包含可导入的账号或设置项。")
            } else {
                Text("选择要合并导入的项目（本机已有服务器和活跃项不会被覆盖）：", color = c.fg2, style = Lp.type.meta)
                availableSections.forEach { (key, label) ->
                    val checked = when (key) {
                        "accounts" -> selAccounts
                        "prefs" -> selPrefs
                        "danmaku_sources" -> selDanmaku
                        "proxy" -> selProxy
                        "sync_accounts" -> selSyncAccounts
                        "companion" -> selCompanion
                        "theme" -> selTheme
                        else -> false
                    }
                    fun toggle(v: Boolean) {
                        when (key) {
                            "accounts" -> selAccounts = v
                            "prefs" -> selPrefs = v
                            "danmaku_sources" -> selDanmaku = v
                            "proxy" -> selProxy = v
                            "sync_accounts" -> selSyncAccounts = v
                            "companion" -> selCompanion = v
                            "theme" -> selTheme = v
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .pressable({ toggle(!checked) })
                            .padding(vertical = Sp.x2),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { toggle(it) },
                            colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                        )
                        Text(label, color = c.fg, style = Lp.type.meta, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x12))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onDismiss, Modifier.weight(1f), BtnKind.Secondary)
            PrimaryButton(
                text = "确认合并导入",
                enabled = anySelected,
                onClick = { onConfirm(selectedMap) },
                m = Modifier.weight(1f),
            )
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
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val caps by app.caps.collectAsStateWithLifecycle()
    val updateCache by UpdateCheckCache.state.collectAsStateWithLifecycle()
    val pendingApk by PendingInstallState.path.collectAsStateWithLifecycle()

    var checking by remember { mutableStateOf(false) }
    var offer by remember { mutableStateOf<JsonObject?>(null) }

    var channel by remember { mutableStateOf("stable") }
    var auto by remember { mutableStateOf(false) }
    var proxy by remember { mutableStateOf("") }
    var proxies by remember { mutableStateOf<List<String>>(emptyList()) }
    var version by remember { mutableStateOf("") }
    var ignoredVersion by remember { mutableStateOf("") }
    var pickChannel by remember { mutableStateOf(false) }
    var editingProxy by remember { mutableStateOf(false) }

    val displayVersion = version.ifEmpty { caps.version }
    val newest = updateCache.update
    val checkError = updateCache.error
    val checked = updateCache.checked
    val isIgnored = updateCache.ignored ||
        (ignoredVersion.isNotBlank() && newest.str("tag") == ignoredVersion)

    fun runManualCheck() {
        if (checking) return
        checking = true
        scope.launch {
            val res = checkUpdateNow(app, force = true)
            checking = false
            res.onSuccess { r ->
                val hasUpd = r.bool("has_update")
                val u = r["update"].obj()
                if (hasUpd && u != null) {
                    offer = u
                } else {
                    app.toast("已经是最新版本（$displayVersion）")
                }
            }.onFailure { err ->
                val msg = formatUpdateError(err, "检查更新失败")
                app.toast("检查失败：$msg", ToastKind.Error)
            }
        }
    }

    LaunchedEffect(Unit) {
        val o = runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj()
        channel = o.str("channel") ?: "stable"
        auto = o.bool("auto_check")
        proxy = o.str("proxy") ?: ""
        proxies = o.strList("proxies")
        version = o.str("current_version") ?: ""
        ignoredVersion = o.str("ignored_version") ?: ""
    }

    fun pushUpdatePrefs(ch: String, on: Boolean, px: String) {
        val undo = Triple(channel, auto, proxy)
        val invalidate = ch != channel || px.trimEnd('/') != proxy.trimEnd('/')
        channel = ch; auto = on; proxy = px
        scope.launch {
            runCatching {
                app.call(
                    "prefs.setUpdateSettings",
                    args("channel" to ch, "auto_check" to on, "proxy" to px),
                )
            }.onSuccess {
                if (invalidate) UpdateCheckCache.reset()
            }.onFailure {
                channel = undo.first; auto = undo.second; proxy = undo.third
                app.report(it)
            }
        }
    }

    val checkStatusText = when {
        checking -> "检查中…"
        checkError != null -> "检查失败"
        newest != null && !isIgnored -> "有新版 ${newest.str("version").orEmpty()}"
        newest != null && isIgnored -> "已忽略 ${newest.str("version").orEmpty()}"
        checked -> "已是最新"
        else -> "轻点检查"
    }
    val checkStatusColor = when {
        checking -> null
        checkError != null -> Lp.colors.bad
        newest != null && !isIgnored -> Lp.colors.ok
        newest != null && isIgnored -> Lp.colors.fg3
        else -> null
    }
    val checkSubText = when {
        checking -> "正在连接发布服务器…"
        checkError != null -> "$checkError（轻点重试）"
        newest != null && !isIgnored -> "轻点重新检查"
        newest != null && isIgnored -> "当前版本已被忽略，轻点可重新检查"
        checked -> "轻点重新检查更新"
        else -> "仅在你点击时联网检查"
    }

    Column {
        GroupLabel("版本")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow("当前版本", value = displayVersion, numericValue = true, arrow = false)
            InsetHairline()
            SettingsRow(
                label = "检查更新",
                value = checkStatusText,
                valueColor = checkStatusColor,
                sub = checkSubText,
                arrow = true,
                onClick = { runManualCheck() },
            )
            if (newest != null) {
                InsetHairline()
                SettingsRow(
                    label = "查看新版本 ${newest.str("version").orEmpty()}",
                    sub = if (isIgnored) "已忽略此版本，仍可查看说明或安装" else "轻点查看更新说明并下载安装",
                    value = if (newest.str("asset_url").isNullOrBlank()) "前往发布页" else "可更新",
                    valueColor = if (isIgnored) Lp.colors.fg3 else Lp.colors.ok,
                    arrow = true,
                    onClick = { offer = newest },
                )
            }
            if (pendingApk != null) {
                InsetHairline()
                SettingsRow(
                    label = "待安装更新",
                    sub = "安装包已就绪，允许安装未知应用后点此继续",
                    value = "重新安装",
                    valueColor = Lp.colors.ok,
                    arrow = true,
                    onClick = {
                        pendingApk?.let { p ->
                            installApkOrRequestPermission(
                                ctx = ctx,
                                path = p,
                                say = { app.toast(it, ToastKind.Info) },
                                onError = { app.toast(it, ToastKind.Error) },
                            )
                        }
                    },
                )
            }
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
            if (ignoredVersion.isNotBlank()) {
                InsetHairline()
                SettingsRow(
                    label = "已忽略版本",
                    value = ignoredVersion.removePrefix("v").removePrefix("V"),
                    sub = "轻点恢复此版本的更新提醒",
                    arrow = true,
                    onClick = {
                        scope.launch {
                            ignoreUpdateVersion(app, "")
                                .onSuccess {
                                    ignoredVersion = ""
                                    app.toast("已恢复更新提醒", ToastKind.Ok)
                                }
                                .onFailure { app.report(it) }
                        }
                    },
                )
            }
        }
    }

    UpdateFlow(
        u = offer,
        onClose = { offer = null },
        onIgnored = { tag -> ignoredVersion = tag },
    )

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
internal fun UpdateFlow(
    u: JsonObject?,
    onIgnored: (String) -> Unit = {},
    onClose: () -> Unit,
) {
    if (u == null) return
    val app = LocalApp.current
    val ctx = LocalContext.current
    var prog by remember(u) { mutableStateOf<JsonObject?>(null) }
    var downloading by remember(u) { mutableStateOf(false) }
    var waitingPermission by remember(u) { mutableStateOf(false) }
    val pendingApk by PendingInstallState.path.collectAsStateWithLifecycle()

    LaunchedEffect(waitingPermission, pendingApk) {
        if (waitingPermission && pendingApk == null) {
            waitingPermission = false
            onClose()
        }
    }

    val awaitingPerm = waitingPermission && pendingApk != null
    if (awaitingPerm) {
        val stillAwaiting = PendingInstallState.isAwaitingPermission()
        LpDialog({
            PendingInstallState.clear()
            waitingPermission = false
            onClose()
        }, "等待安装权限") {
            Dim2(
                if (stillAwaiting) "请先在系统设置中允许 LinPlayer 安装未知应用，授权返回后将自动继续安装。"
                else "尚未获得「安装未知应用」权限，请前往系统设置开启后再点击「重新安装」。"
            )
            Spacer(Modifier.height(Sp.x16))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("关闭", {
                    PendingInstallState.clear()
                    waitingPermission = false
                    onClose()
                }, Modifier.weight(1f), BtnKind.Secondary)
                PrimaryButton("重新安装", {
                    val p = pendingApk ?: return@PrimaryButton
                    val ok = installApkOrRequestPermission(
                        ctx = ctx,
                        path = p,
                        say = { app.toast(it, ToastKind.Info) },
                        onError = { app.toast(it, ToastKind.Error) },
                    )
                    if (ok && PendingInstallState.peek() == null) {
                        waitingPermission = false
                        onClose()
                    }
                }, Modifier.weight(1f))
            }
        }
        return
    }

    if (!downloading) {
        val mb = (u.long("asset_size") ?: 0L) / 1048576.0
        val tag = u.str("tag")?.trim().orEmpty()
        val assetUrl = u.str("asset_url")?.trim().orEmpty()
        val htmlUrl = u.str("html_url")?.trim().orEmpty()
        val hasAsset = assetUrl.isNotEmpty()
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
                when {
                    !hasAsset -> "当前版本暂无适合本机的安装包，可前往发布页手动下载。"
                    mb > 0 -> "安装包 %.1f MB，下完会跳到系统安装界面。".format(mb)
                    else -> "下完会跳到系统安装界面。"
                }
            )
            Spacer(Modifier.height(Sp.x16))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
                if (hasAsset) {
                    PrimaryButton("下载并安装", {
                        downloading = true
                        app.bg.launch {
                            runUpdateWithTag(app, ctx, tag = tag.ifEmpty { null }) { prog = it }
                            downloading = false
                            if (PendingInstallState.peek() != null) {
                                waitingPermission = true
                            } else {
                                onClose()
                            }
                        }
                    }, Modifier.weight(1f))
                } else {
                    PrimaryButton("前往发布页下载", {
                        val opened = openReleasePage(ctx, htmlUrl) { app.toast(it, ToastKind.Error) }
                        if (opened) onClose()
                    }, Modifier.weight(1f))
                }
            }
            if (tag.isNotEmpty()) {
                Spacer(Modifier.height(Sp.x8))
                LpButton(
                    text = "忽略此版本",
                    onClick = {
                        app.bg.launch {
                            ignoreUpdateVersion(app, tag)
                                .onSuccess {
                                    onIgnored(tag)
                                    app.toast("已忽略此版本，可在「关于与更新」中恢复", ToastKind.Info)
                                    onClose()
                                }
                                .onFailure { app.report(it) }
                        }
                    },
                    m = Modifier.fillMaxWidth(),
                    kind = BtnKind.Secondary,
                )
            }
        }
        return
    }

    val display = parseUpdateProgress(prog)
    val c = Lp.colors
    LpDialog({}, display.label) {
        if (display.phase == "downloading" && display.percent in 0..100) {
            LinearProgressIndicator(
                progress = { display.percent / 100f },
                modifier = Modifier.fillMaxWidth(),
                color = c.acc,
                trackColor = c.s3,
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = c.acc,
                trackColor = c.s3,
            )
        }
        if (display.detail.isNotEmpty()) {
            Spacer(Modifier.height(Sp.x12))
            Text(
                text = display.detail,
                color = Lp.colors.fg2,
                style = Lp.type.metaNum,
            )
        }
        Spacer(Modifier.height(Sp.x16))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            LpButton(
                "取消",
                { app.bg.launch { cancelUpdate(app) } },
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

// ---------------------------------------------------------------- CF 优选（按全部线路粒度，对标 PC 端）

@Composable
private fun CfOptimizePanel() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    var lines by remember { mutableStateOf<List<CfLineItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var selectedLineUrl by remember { mutableStateOf("") }
    var ipMode by remember { mutableStateOf("auto") }
    var testing by remember { mutableStateOf(false) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var statusText by remember { mutableStateOf("未启用优选反代 · 请先在下方选择目标线路后测速并一键启用") }
    var results by remember { mutableStateOf<List<CfSpeedResult>>(emptyList()) }

    suspend fun refreshLines(updateIdleStatus: Boolean = true) {
        val next = loadCfLines(app)
        lines = next
        loaded = true
        val curKey = normalizeCfLineKey(selectedLineUrl)
        if (curKey.isEmpty() || next.none { normalizeCfLineKey(it.lineUrl) == curKey }) {
            selectedLineUrl = next.firstOrNull { it.active }?.lineUrl
                ?: next.firstOrNull()?.lineUrl
                ?: ""
        }
        if (updateIdleStatus && !testing) {
            val activeCnt = next.count { it.enabled }
            statusText = if (activeCnt == 0) {
                "未启用优选反代 · 请选择目标线路后测速并一键启用"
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

    val selectedLine = lines.firstOrNull {
        normalizeCfLineKey(it.lineUrl) == normalizeCfLineKey(selectedLineUrl)
    }
    val validateHost = extractCfValidateHost(selectedLine?.lineUrl.orEmpty())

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
                val rows = parseCfSpeedResults(res, limit = 12)
                results = rows
                val best = rows.firstOrNull()
                statusText = if (best != null) {
                    "测速完成（${rows.size} 个节点）：最优 ${best.ip}（${best.speedText} · ${best.latencyMs}ms）"
                } else {
                    "未找到可用节点，请检查网络或切换网络后重试"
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
        if (target.isEmpty()) {
            app.toast("请先选择目标线路", ToastKind.Error)
            return
        }
        scope.launch {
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
            }.onFailure { app.report(it) }
        }
    }

    Column {
        GroupLabel("全部线路（按线路独立优选）")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            when {
                !loaded -> SettingsRow(label = "正在加载线路列表...", arrow = false)
                lines.isEmpty() -> SettingsRow(
                    label = "暂无可用线路",
                    sub = "请先在服务器页添加 Emby 服务器",
                    arrow = false,
                )
                else -> {
                    lines.forEachIndexed { idx, item ->
                        if (idx > 0) InsetHairline()
                        val isSelected = normalizeCfLineKey(item.lineUrl) == normalizeCfLineKey(selectedLineUrl)
                        val titlePrefix = if (isSelected) "● " else ""
                        val activeSuffix = if (item.active) " · 当前" else ""
                        val subText = if (item.enabled) {
                            "已优选 ${item.pinnedIp} · ${item.lineUrl}"
                        } else {
                            item.lineUrl
                        }
                        SettingsRow(
                            label = "$titlePrefix${item.displayName}$activeSuffix",
                            sub = subText,
                            value = if (item.enabled) "已启用" else if (isSelected) "已选中" else null,
                            valueColor = if (item.enabled) c.ok else c.fg2,
                            arrow = false,
                            onClick = { selectedLineUrl = item.lineUrl },
                        )
                    }
                }
            }
        }

        GroupLabel("优选测速")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            Column(Modifier.padding(Sp.x16), verticalArrangement = Arrangement.spacedBy(Sp.x12)) {
                Text(
                    text = if (selectedLine != null) {
                        "目标线路：${selectedLine.displayName}" +
                            if (validateHost.isNotEmpty()) "（校验域名 $validateHost）" else ""
                    } else {
                        "请先在上方选择目标线路"
                    },
                    color = c.fg,
                    style = Lp.type.body,
                )
                Text(
                    text = statusText,
                    color = if (testing) c.ok else c.fg2,
                    style = Lp.type.meta,
                )
                if (testing) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = c.ok,
                        trackColor = c.s3,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    CF_IP_MODES.forEach { (label, mode) ->
                        LpPill(
                            text = label,
                            selected = ipMode == mode,
                            onClick = { if (!testing) ipMode = mode },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    if (testing) {
                        LpButton(
                            "取消测速",
                            { testJob?.cancel() },
                            Modifier.weight(1f),
                            BtnKind.Secondary,
                        )
                    } else {
                        PrimaryButton(
                            if (results.isEmpty()) "开始测速" else "重新测速",
                            { startSpeedTest() },
                            Modifier.weight(1f),
                            enabled = selectedLine != null,
                        )
                    }
                    if (selectedLine?.enabled == true && !testing) {
                        LpButton(
                            "停用优选",
                            { disableLine(selectedLine.lineUrl) },
                            Modifier.weight(1f),
                            BtnKind.Danger,
                        )
                    }
                }
            }
        }

        if (results.isNotEmpty()) {
            GroupLabel("测速结果（点击节点为所选线路启用）")
            SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                results.forEachIndexed { idx, row ->
                    if (idx > 0) InsetHairline()
                    val isPinned = selectedLine?.pinnedIp == row.ip
                    val coloTag = if (row.colo.isNotEmpty()) " · ${row.colo}" else ""
                    SettingsRow(
                        label = "#${idx + 1}  ${row.ip}$coloTag",
                        sub = "延迟 ${row.latencyMs}ms · 速度 ${row.speedText}",
                        value = if (isPinned) "使用中" else "启用",
                        valueColor = if (isPinned) c.ok else c.fg2,
                        numericValue = false,
                        arrow = false,
                        onClick = {
                            val target = selectedLine?.lineUrl.orEmpty()
                            if (target.isNotEmpty()) enableIp(target, row.ip)
                        },
                    )
                }
            }
        }

        val enabledLines = lines.filter { it.enabled }
        if (enabledLines.isNotEmpty()) {
            GroupLabel("已启用优选的线路（点击停用）")
            SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                enabledLines.forEachIndexed { idx, item ->
                    if (idx > 0) InsetHairline()
                    SettingsRow(
                        label = item.displayName,
                        sub = "优选 IP ${item.pinnedIp}",
                        value = "停用",
                        valueColor = c.bad,
                        arrow = false,
                        onClick = { disableLine(item.lineUrl) },
                    )
                }
            }
        }
    }
}
