package xyz.linplayer.app.ui.pages

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.OptRow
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
                        label = "播放与字幕",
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
    "online_subtitles", "subtitles" -> "online_subtitles"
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
        "player" -> "播放与字幕"
        "online_subtitles" -> "在线字幕"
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
                    "player" -> PlayerPrefsPanel(
                        onOpenOnlineSubtitles = { nav.navigate(Route.SettingsSub("online_subtitles")) },
                    )
                    "online_subtitles" -> OnlineSubtitlesSettingsPanel()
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


internal fun formatEpochMs(ms: Long): String {
    if (ms <= 0L) return ""
    return runCatching {
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(ms))
    }.getOrDefault("")
}

internal fun formatEpochSec(sec: Long): String = if (sec > 0L) formatEpochMs(sec * 1000L) else ""


internal fun copyToClipboard(ctx: Context, label: String, text: String) {
    if (text.isEmpty()) return
    runCatching {
        ctx.getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText(label, text))
    }
}

internal fun openBrowserUrl(ctx: Context, url: String): Boolean {
    val target = url.trim()
    if (target.isEmpty()) return false
    return runCatching {
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(target))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }.isSuccess
}

