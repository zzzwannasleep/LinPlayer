package xyz.linplayer.app.ui.player

import android.content.res.Configuration
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.boolOrNull
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.LpTheme
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale
import xyz.linplayer.app.ui.theme.lpTween
import xyz.linplayer.app.ui.theme.tnum
import java.util.Locale

/* 抽屉固定使用暗色无边框玻璃单色阶，不随系统浅色主题漂移。 */
private val DrawerBg = Color(0xE00B0B0D)
private val DrawerFg = Color(0xFFF5F5F7)
private val DrawerFg2 = Color(0xFFA1A1A6)
private val DrawerFg3 = Color(0xFF6E6E73)
private val DrawerSurface = Color(0x14FFFFFF)
private val DrawerSurfaceHi = Color(0x26FFFFFF)
private val DrawerPillBg = Color(0xFFFFFFFF)
private val DrawerPillFg = Color(0xFF000000)

private data class VersionEntry(
    val id: String,
    val name: String,
    val preferred: Boolean,
)

private data class SourceGroup(
    val serverId: String,
    val serverName: String,
    val itemId: String,
    val isCurrent: Boolean,
    val reason: String,
    val possible: Boolean,
    val versions: List<VersionEntry>,
)

private data class LineEntry(
    val index: Int,
    val url: String,
    val name: String,
    val active: Boolean,
)

/**
 * 播放器右侧无边框深色玻璃抽屉（`Color(0xE00B0B0D)`，横屏占屏宽 ~38%）。
 * 使用 `LpSpring.smooth()` 水平滑入/滑出，打开时主 OSD 自动淡出避免重叠。
 */
@Composable
fun PlayerPanel(
    visible: Boolean,
    kind: String?,
    itemId: String,
    activeTitle: String = "",
    duration: Double = 0.0,
    subtitleSessionId: String = "",
    loadedOnlineSubs: List<LoadedOnlineSubtitle> = emptyList(),
    exo: androidx.media3.exoplayer.ExoPlayer? = null,
    fit: VideoFit = VideoFit.Source,
    position: Double = 0.0,
    pluginPanel: xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo? = null,
    pluginPanels: List<xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo> = emptyList(),
    onOpen: (String) -> Unit = {},
    onFit: (VideoFit) -> Unit = {},
    onSwitchItem: (itemId: String, title: String?, mediaSourceId: String?, serverId: String?, resumeSecs: Double?) -> Unit = { _, _, _, _, _ -> },
    onOnlineSubAttached: (LoadedOnlineSubtitle) -> Unit = {},
    onOnlineSubRemoved: (LoadedOnlineSubtitle) -> Unit = {},
    onSearch: () -> Unit = {},
    onClose: () -> Unit,
) {
    // 退场动画期间保留最后一次内容，避免滑出时闪空
    var lastKind by remember { mutableStateOf(kind) }
    var lastPlugin by remember { mutableStateOf(pluginPanel) }
    if (kind != null) {
        lastKind = kind
        lastPlugin = pluginPanel
    }

    val cfg = LocalConfiguration.current
    val portrait = cfg.orientation == Configuration.ORIENTATION_PORTRAIT
    val drawerWidth = if (portrait) {
        (cfg.screenWidthDp * 0.78f).dp.coerceIn(260.dp, 340.dp)
    } else {
        (cfg.screenWidthDp * 0.38f).dp.coerceIn(280.dp, 380.dp)
    }

    LpTheme(darkOverride = true) {
        val motionScale = LocalMotionScale.current
        val slideSpec = if (motionScale <= 0f) tween(0) else LpSpring.smooth<androidx.compose.ui.unit.IntOffset>()

        Box(Modifier.fillMaxSize()) {
            // 左侧轻幕：轻点关闭抽屉
            AnimatedVisibility(
                visible = visible,
                enter = fadeIn(lpTween(LpDuration.fast)),
                exit = fadeOut(lpTween(LpDuration.fast)),
            ) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = .38f))
                        .pointerInput(Unit) { detectTapGestures { onClose() } },
                )
            }

            // 右侧半透明毛玻璃浮层抽屉（LpRadius.panel + 0.5dp 高光描边 + 阻尼弹簧滑入）
            AnimatedVisibility(
                visible = visible,
                modifier = Modifier.align(Alignment.CenterEnd),
                enter = slideInHorizontally(slideSpec) { it } + fadeIn(lpTween(LpDuration.fast)),
                exit = slideOutHorizontally(slideSpec) { it } + fadeOut(lpTween(LpDuration.fast)),
            ) {
                val activeKind = lastKind ?: return@AnimatedVisibility
                val panelShape = RoundedCornerShape(LpRadius.panel)
                DrawerContent(
                    kind = activeKind,
                    itemId = itemId,
                    activeTitle = activeTitle,
                    duration = duration,
                    subtitleSessionId = subtitleSessionId,
                    loadedOnlineSubs = loadedOnlineSubs,
                    exo = exo,
                    fit = fit,
                    position = position,
                    pluginPanel = lastPlugin,
                    pluginPanels = pluginPanels,
                    modifier = Modifier
                        .safeDrawingPadding()
                        .padding(top = Sp.x8, bottom = Sp.x8, end = Sp.x10)
                        .fillMaxHeight()
                        .width(drawerWidth)
                        .lpGlass(shape = panelShape, alpha = 0.84f, border = true)
                        .pointerInput(Unit) { detectTapGestures { } }
                        .padding(horizontal = Sp.x16, vertical = Sp.x12),
                    onOpen = onOpen,
                    onFit = onFit,
                    onSwitchItem = onSwitchItem,
                    onOnlineSubAttached = onOnlineSubAttached,
                    onOnlineSubRemoved = onOnlineSubRemoved,
                    onSearch = onSearch,
                    onClose = onClose,
                )
            }
        }
    }
}

@Composable
private fun DrawerContent(
    kind: String,
    itemId: String,
    activeTitle: String,
    duration: Double,
    subtitleSessionId: String,
    loadedOnlineSubs: List<LoadedOnlineSubtitle>,
    exo: androidx.media3.exoplayer.ExoPlayer?,
    fit: VideoFit,
    position: Double,
    pluginPanel: xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo?,
    pluginPanels: List<xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo>,
    modifier: Modifier,
    onOpen: (String) -> Unit,
    onFit: (VideoFit) -> Unit,
    onSwitchItem: (String, String?, String?, String?, Double?) -> Unit,
    onOnlineSubAttached: (LoadedOnlineSubtitle) -> Unit,
    onOnlineSubRemoved: (LoadedOnlineSubtitle) -> Unit,
    onSearch: () -> Unit,
    onClose: () -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val displayHz = LocalView.current.display?.refreshRate ?: 0f

    val title = when {
        pluginPanel != null -> pluginPanel.title.ifBlank { pluginPanel.target }
        else -> when (kind) {
            "audio" -> "音频"
            "subtitle", "substyle" -> "字幕"
            "danmaku" -> "弹幕"
            "source" -> "源与线路"
            "line" -> "线路"
            "episodes" -> "选集"
            "quality" -> "画面增强"
            "ratio" -> "画面比例"
            "watchparty" -> "同看房间"
            else -> "更多"
        }
    }

    val backTarget: String? = when {
        pluginPanel != null -> null
        kind == "quality" -> "more"
        else -> null
    }

    Column(modifier) {
        // 抽屉顶栏
        Row(
            Modifier.fillMaxWidth().padding(bottom = Sp.x10),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (backTarget != null) {
                val backInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .lpPressScale(backInteraction)
                        .clickable(interactionSource = backInteraction, indication = null) { onOpen(backTarget) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(LpIcons.back, "返回", Modifier.size(18.dp), tint = DrawerFg)
                }
                Spacer(Modifier.width(Sp.x6))
            }
            Text(
                title,
                Modifier.weight(1f),
                color = DrawerFg,
                style = Lp.type.section,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val closeInteraction = remember { MutableInteractionSource() }
            Box(
                Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .lpPressScale(closeInteraction)
                    .clickable(interactionSource = closeInteraction, indication = null, onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                Icon(LpIcons.close, "关闭", Modifier.size(18.dp), tint = DrawerFg2)
            }
        }

        // 内容区
        when {
            pluginPanel != null -> xyz.linplayer.app.ui.plugin.PluginSurface(
                pluginPanel.pluginId,
                pluginPanel.target,
                "panel",
                modifier = Modifier.fillMaxWidth().weight(1f),
                claimInitialFocus = false,
                focusNs = "${pluginPanel.pluginId}/${pluginPanel.target}.",
            )
            kind == "audio" -> TrackPanel(
                kind = "audio",
                itemId = itemId,
                exo = exo,
                app = app,
                scope = scope,
                onClose = onClose,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            kind == "subtitle" || kind == "substyle" -> SubtitleDrawer(
                initialTab = if (kind == "substyle") 2 else 0,
                itemId = itemId,
                activeTitle = activeTitle,
                duration = duration,
                subtitleSessionId = subtitleSessionId,
                loadedOnlineSubs = loadedOnlineSubs,
                exo = exo,
                app = app,
                scope = scope,
                onOnlineSubAttached = onOnlineSubAttached,
                onOnlineSubRemoved = onOnlineSubRemoved,
                onClose = onClose,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            kind == "danmaku" -> DanmakuPanel(
                app = app,
                scope = scope,
                itemId = itemId,
                fallbackTitle = activeTitle,
                onSearch = { onClose(); onSearch() },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            kind == "source" || kind == "line" -> SourceDrawer(
                initialTab = if (kind == "line") 1 else 0,
                itemId = itemId,
                position = position,
                app = app,
                scope = scope,
                onSwitchItem = { id, msid, sid, resume ->
                    onSwitchItem(id, null, msid, sid, resume)
                    onClose()
                },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            kind == "episodes" -> EpisodesDrawer(
                itemId = itemId,
                app = app,
                onSelect = { ep ->
                    onSwitchItem(ep.id, ep.name, null, null, null)
                    onClose()
                },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            kind == "ratio" -> RatioDrawer(
                fit = fit,
                onSelect = { onFit(it); onClose() },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            kind == "quality" -> QualityDrawer(
                app = app,
                scope = scope,
                displayHz = displayHz,
                onClose = onClose,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            kind == "watchparty" -> WatchPartySheet(
                app = app,
                scope = scope,
                onClose = onClose,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            else -> MoreDrawer(
                exo = exo,
                fit = fit,
                app = app,
                displayHz = displayHz,
                pluginPanels = pluginPanels,
                onFit = { onFit(it) },
                onOpen = onOpen,
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}

/* ── 音轨 / 字幕轨列表 ──────────────────────────────────────────────────────── */

@Composable
private fun TrackPanel(
    kind: String,
    itemId: String,
    exo: androidx.media3.exoplayer.ExoPlayer?,
    app: xyz.linplayer.app.data.AppState,
    scope: kotlinx.coroutines.CoroutineScope,
    onClose: () -> Unit,
    refreshKey: Int = 0,
    modifier: Modifier = Modifier,
) {
    var options by remember(kind, itemId) { mutableStateOf<List<Triple<String, String?, String>>>(emptyList()) }
    var current by remember(kind, itemId) { mutableStateOf<String?>(null) }
    var loading by remember(kind, itemId) { mutableStateOf(true) }
    val list = rememberLazyListState()

    LaunchedEffect(kind, itemId, exo, refreshKey) {
        loading = true
        if (exo != null) {
            options = exoTracks(exo, kind)
            current = exoCurrent(exo, kind)
        } else {
            val t = runCatching { app.call("player.tracks") }.getOrNull()
            val want = if (kind == "audio") "audio" else "sub"
            val off = if (want == "sub") listOf(Triple("", null, "关闭字幕")) else emptyList()
            options = off + t.arr().mapNotNull {
                val o = it.obj() ?: return@mapNotNull null
                if (o.str("kind") != want) return@mapNotNull null
                Triple(
                    o.str("id") ?: return@mapNotNull null,
                    o.str("lang"),
                    o.str("title") ?: o.str("lang") ?: "轨道",
                )
            }
            current = t.arr().firstOrNull { it.obj().str("kind") == want && it.obj().bool("selected") }
                .obj().str("id") ?: if (want == "sub") "" else null
        }
        loading = false
    }

    LaunchedEffect(options, current) {
        val i = options.indexOfFirst { it.first == current }
        if (i >= 0) list.scrollToItem(i)
    }

    when {
        loading -> DrawerMuted("正在读取轨道…", modifier)
        options.isEmpty() -> DrawerMuted("没有可选轨道", modifier)
        else -> LazyColumn(
            modifier = modifier,
            state = list,
            verticalArrangement = Arrangement.spacedBy(Sp.x4),
        ) {
            items(options, key = { it.first }) { (id, lang, label) ->
                DrawerRow(
                    label = label,
                    badge = lang,
                    selected = id == current,
                    onClick = {
                        current = id
                        if (exo != null) {
                            runCatching { exoPick(exo, kind, id) }.onFailure { app.report(it) }
                        } else {
                            scope.launch {
                                val k = if (kind == "audio") "audio" else "sub"
                                runCatching { app.call("player.setTrack", args("kind" to k, "id" to id)) }
                                    .onFailure { app.report(it) }
                            }
                        }
                        onClose()
                    },
                )
            }
        }
    }
}

/* ── 字幕（轨道 + 在线搜索 + 样式与偏移） ─────────────────────────────────── */

@Composable
private fun SubtitleDrawer(
    initialTab: Int,
    itemId: String,
    activeTitle: String,
    duration: Double,
    subtitleSessionId: String,
    loadedOnlineSubs: List<LoadedOnlineSubtitle>,
    exo: androidx.media3.exoplayer.ExoPlayer?,
    app: xyz.linplayer.app.data.AppState,
    scope: kotlinx.coroutines.CoroutineScope,
    onOnlineSubAttached: (LoadedOnlineSubtitle) -> Unit,
    onOnlineSubRemoved: (LoadedOnlineSubtitle) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    var tab by remember(initialTab) { mutableIntStateOf(initialTab) }
    var subDelay by remember(itemId) { mutableDoubleStateOf(0.0) }
    var trackRefreshTick by remember(itemId) { mutableIntStateOf(0) }

    LaunchedEffect(tab) {
        if (tab == 2 && !SubStyle.loaded.value) SubStyle.load(app)
    }

    val pickLocalSub = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val copied = copyLocalSubtitleToCache(ctx, uri, subtitleSessionId.ifBlank { itemId })
            if (copied == null) {
                app.toast("无法读取字幕文件（或文件超过 5 MB）", ToastKind.Error)
                return@launch
            }
            val (localPath, title) = copied
            attachSubtitleToPlayer(
                app = app,
                exo = exo,
                localPath = localPath,
                title = title,
                lang = "",
                source = "local",
                asSecondary = false,
            ).onSuccess { loaded ->
                onOnlineSubAttached(loaded)
                trackRefreshTick++
                app.toast("已导入本地字幕：${loaded.title}", ToastKind.Ok)
            }.onFailure { err ->
                app.toast(err.message ?: "导入本地字幕失败", ToastKind.Error)
            }
        }
    }

    Column(modifier) {
        DrawerSegmentBar(
            tabs = listOf("字幕轨", "在线搜索", "样式与偏移"),
            selected = tab,
            onSelect = { tab = it },
        )
        Spacer(Modifier.height(Sp.x10))
        when (tab) {
            0 -> {
                Column(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
                    DrawerRow(
                        label = "导入本地字幕…",
                        selected = false,
                        trailingChevron = true,
                        onClick = { pickLocalSub.launch(arrayOf("*/*")) },
                    )
                    if (loadedOnlineSubs.isNotEmpty()) {
                        DrawerSectionTitle("已加载在线/外挂字幕")
                        Column(verticalArrangement = Arrangement.spacedBy(Sp.x4)) {
                            loadedOnlineSubs.forEach { entry ->
                                val badge = buildList {
                                    add(if (entry.source == "local") "本地" else "在线")
                                    add(if (entry.isSecondary) "副字幕" else "主字幕")
                                }.joinToString(" · ")
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(LpRadius.card))
                                        .background(DrawerSurface)
                                        .padding(horizontal = Sp.x10, vertical = Sp.x8),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            entry.title,
                                            color = DrawerFg,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            badge,
                                            color = DrawerFg2,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                        )
                                    }
                                    WpActionPill(
                                        label = "移除",
                                        danger = true,
                                        onClick = {
                                            scope.launch {
                                                removeLoadedSubtitle(app, exo, entry)
                                                onOnlineSubRemoved(entry)
                                                trackRefreshTick++
                                                app.toast("已移除字幕：${entry.title}")
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    TrackPanel(
                        kind = "subtitle",
                        itemId = itemId,
                        exo = exo,
                        app = app,
                        scope = scope,
                        onClose = onClose,
                        refreshKey = trackRefreshTick + loadedOnlineSubs.size,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                }
            }
            1 -> {
                OnlineSubtitlesTab(
                    itemId = itemId,
                    activeTitle = activeTitle,
                    durationSecs = duration,
                    sessionId = subtitleSessionId,
                    exo = exo,
                    app = app,
                    onSubtitleAttached = { loaded ->
                        onOnlineSubAttached(loaded)
                        trackRefreshTick++
                    },
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
            }
            else -> {
                LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Sp.x4),
                ) {
                    if (exo == null) {
                        item("delay") {
                            val sign = if (subDelay >= 0) "+" else ""
                            DrawerStepRow(
                                label = "字幕偏移",
                                readout = "$sign${"%.1f".format(Locale.US, subDelay)}s",
                                onStep = { up ->
                                    val next = kotlin.math.round((subDelay + if (up) 0.1 else -0.1) * 10) / 10.0
                                    subDelay = next
                                    scope.launch {
                                        runCatching { app.call("player.setSubDelay", args("secs" to next)) }
                                            .onFailure { app.report(it) }
                                    }
                                },
                            )
                        }
                        if (kotlin.math.abs(subDelay) >= 0.05) {
                            item("delay_reset") {
                                DrawerRow(
                                    label = "重置偏移为 0.0s",
                                    selected = false,
                                    onClick = {
                                        subDelay = 0.0
                                        scope.launch {
                                            runCatching { app.call("player.setSubDelay", args("secs" to 0.0)) }
                                        }
                                    },
                                )
                            }
                        }
                    }
                    item("scale") {
                        DrawerStepRow("字幕大小", "%.2f×".format(Locale.US, SubStyle.scale.doubleValue)) { up ->
                            scope.launch {
                                SubStyle.set(app, "scale", SubStyle.stepScale(SubStyle.scale.doubleValue, up))
                            }
                        }
                    }
                    item("pos") {
                        DrawerStepRow("字幕位置", SubStyle.position.intValue.toString()) { up ->
                            scope.launch {
                                SubStyle.set(app, "position", SubStyle.stepPos(SubStyle.position.intValue, up))
                            }
                        }
                    }
                    item("border") {
                        DrawerStepRow("字幕描边", "%.1f".format(Locale.US, SubStyle.border.doubleValue)) { up ->
                            scope.launch {
                                SubStyle.set(app, "border_size", SubStyle.stepBorder(SubStyle.border.doubleValue, up))
                            }
                        }
                    }
                    item("bold") {
                        DrawerRow(
                            label = "粗体",
                            selected = SubStyle.bold.value,
                            onClick = { scope.launch { SubStyle.set(app, "bold", !SubStyle.bold.value) } },
                        )
                    }
                    item("bywin") {
                        DrawerRow(
                            label = "字号跟窗口缩放",
                            selected = SubStyle.scaleByWindow.value,
                            onClick = {
                                scope.launch { SubStyle.set(app, "scale_by_window", !SubStyle.scaleByWindow.value) }
                            },
                        )
                    }
                    item("note") {
                        Text(
                            "100 = 画面下沿。描边和粗体对 ASS 特效字幕不生效 —— 那种字幕自带样式。",
                            Modifier.padding(top = Sp.x6),
                            color = DrawerFg3,
                            style = Lp.type.meta,
                        )
                    }
                }
            }
        }
    }
}

/* ── 弹幕 ───────────────────────────────────────────────────────────────────── */

@Composable
private fun DanmakuPanel(
    app: xyz.linplayer.app.data.AppState,
    scope: kotlinx.coroutines.CoroutineScope,
    itemId: String,
    fallbackTitle: String,
    onSearch: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(Unit) { DanmakuStyle.load(app) }

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Sp.x4),
    ) {
        item("on") {
            DrawerRow(
                label = "显示弹幕",
                selected = DanmakuStyle.enabled.value,
                onClick = {
                    scope.launch { toggleDanmaku(app, itemId, !DanmakuStyle.enabled.value, fallbackTitle = fallbackTitle) }
                },
            )
        }
        item("search") {
            DrawerRow("搜索弹幕…", selected = false, trailingChevron = true, onClick = onSearch)
        }
        item("again") {
            DrawerRow("重新匹配这一集", selected = false, onClick = {
                scope.launch { loadDanmakuFor(app, itemId, loud = true, fallbackTitle = fallbackTitle) }
            })
        }
        item("area") {
            DrawerRow(
                label = "滚动范围 · ${DanmakuStyle.areaLabel(DanmakuStyle.area.doubleValue)}",
                selected = false,
                onClick = {
                    scope.launch {
                        DanmakuStyle.set(app, "area", DanmakuStyle.nextArea(DanmakuStyle.area.doubleValue))
                    }
                },
            )
        }
        item("scale") {
            DrawerStepRow("弹幕缩放", "%.1f×".format(Locale.US, DanmakuStyle.scale.doubleValue)) { up ->
                scope.launch {
                    DanmakuStyle.set(app, "scale", DanmakuStyle.step(DanmakuStyle.scale.doubleValue, up, 0.1, 0.1, 3.0))
                }
            }
        }
        item("opacity") {
            DrawerStepRow("透明度", "%.0f%%".format(Locale.US, DanmakuStyle.opacity.doubleValue * 100)) { up ->
                scope.launch {
                    DanmakuStyle.set(app, "opacity", DanmakuStyle.step(DanmakuStyle.opacity.doubleValue, up, 0.1, 0.1, 1.0))
                }
            }
        }
        item("speed") {
            DrawerStepRow("滚动速度", "%.1f×".format(Locale.US, DanmakuStyle.speed.doubleValue)) { up ->
                scope.launch {
                    DanmakuStyle.set(app, "speed", DanmakuStyle.step(DanmakuStyle.speed.doubleValue, up, 0.1, 0.1, 3.0))
                }
            }
        }
        item("top") {
            DrawerStepRow("置顶行数", DanmakuStyle.topLines.intValue.toString()) { up ->
                scope.launch {
                    DanmakuStyle.set(
                        app,
                        "top_lines",
                        (DanmakuStyle.topLines.intValue + if (up) 1 else -1).coerceIn(0, 20),
                    )
                }
            }
        }
        item("bottom") {
            DrawerStepRow("置底行数", DanmakuStyle.bottomLines.intValue.toString()) { up ->
                scope.launch {
                    DanmakuStyle.set(
                        app,
                        "bottom_lines",
                        (DanmakuStyle.bottomLines.intValue + if (up) 1 else -1).coerceIn(0, 20),
                    )
                }
            }
        }
        item("merge") {
            DrawerRow(
                label = "合并重复弹幕",
                selected = DanmakuStyle.merge.value,
                onClick = { scope.launch { DanmakuStyle.set(app, "merge", !DanmakuStyle.merge.value) } },
            )
        }
        item("bold") {
            DrawerRow(
                label = "粗体弹幕",
                selected = DanmakuStyle.bold.value,
                onClick = { scope.launch { DanmakuStyle.set(app, "bold", !DanmakuStyle.bold.value) } },
            )
        }
        item("heat") {
            DrawerRow(
                label = "进度条热力图",
                selected = DanmakuStyle.heatmap.value,
                onClick = { scope.launch { DanmakuStyle.set(app, "heatmap", !DanmakuStyle.heatmap.value) } },
            )
        }
        item("note") {
            Text(
                "行数设成 0 就是这一类不显示。屏蔽词在设置里加。",
                Modifier.padding(top = Sp.x6),
                color = DrawerFg3,
                style = Lp.type.meta,
            )
        }
    }
}

/* ── 源（版本 + 跨服聚合源 + 线路三态延迟） ─────────────────────────────────── */

@Composable
private fun SourceDrawer(
    initialTab: Int = 0,
    itemId: String,
    position: Double,
    app: xyz.linplayer.app.data.AppState,
    scope: kotlinx.coroutines.CoroutineScope,
    onSwitchItem: (itemId: String, mediaSourceId: String?, serverId: String?, resumeSecs: Double?) -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by remember(initialTab) { mutableIntStateOf(initialTab) }

    // 版本 & 跨服聚合源
    var groups by remember(itemId) { mutableStateOf<List<SourceGroup>>(emptyList()) }
    var loadingVersions by remember(itemId) { mutableStateOf(true) }
    var loadingAggregate by remember(itemId) { mutableStateOf(false) }

    // 线路 & 延迟（null = 测速中或未通，用 probed 集合区分）
    var serverId by remember { mutableStateOf<String?>(null) }
    var lines by remember { mutableStateOf<List<LineEntry>>(emptyList()) }
    var loadingLines by remember { mutableStateOf(true) }
    var latency by remember { mutableStateOf<Map<String, Long?>>(emptyMap()) }
    var probed by remember { mutableStateOf<Set<String>>(emptySet()) }
    var probeSeq by remember { mutableIntStateOf(0) }

    LaunchedEffect(itemId) {
        loadingVersions = true
        val accsDeferred = async { runCatching { app.call("account.listAccounts") }.getOrNull().arr() }
        val mediaDeferred = async { runCatching { app.call("emby.itemMedia", args("item_id" to itemId)) }.getOrNull().arr() }

        val accs = accsDeferred.await()
        val activeAcc = accs.firstOrNull {
            val o = it.obj()
            o.bool("active") || o.bool("is_active")
        }.obj() ?: accs.firstOrNull().obj()
        val activeServerId = activeAcc.str("server")
        val activeServerName = activeAcc.str("remark")?.takeIf { it.isNotBlank() }
            ?: activeAcc.str("display_name")?.takeIf { it.isNotBlank() }
            ?: activeAcc.str("name")?.takeIf { it.isNotBlank() }
            ?: "当前服务器"
        serverId = activeServerId

        // 先加载本服线路
        val activeIdx = activeAcc.long("active_line")?.toInt() ?: 0
        val rawLines = activeAcc?.get("lines").arr().mapIndexedNotNull { i, e ->
            val o = e.obj() ?: return@mapIndexedNotNull null
            val url = o.str("url") ?: return@mapIndexedNotNull null
            LineEntry(
                index = i,
                url = url,
                name = o.str("name")?.takeIf { it.isNotBlank() } ?: "线路 ${i + 1}",
                active = i == activeIdx,
            )
        }
        lines = if (rawLines.isEmpty() && activeServerId != null) {
            listOf(LineEntry(0, activeServerId, "主线路", true))
        } else rawLines
        loadingLines = false

        // 先展示本服版本，立刻可点
        val localVersions = mediaDeferred.await().mapNotNull {
            val o = it.obj() ?: return@mapNotNull null
            VersionEntry(
                id = o.str("id") ?: return@mapNotNull null,
                name = o.str("name") ?: "版本",
                preferred = o.bool("preferred"),
            )
        }
        if (localVersions.isNotEmpty()) {
            groups = listOf(
                SourceGroup(
                    serverId = activeServerId ?: "",
                    serverName = activeServerName,
                    itemId = itemId,
                    isCurrent = true,
                    reason = "",
                    possible = false,
                    versions = localVersions,
                ),
            )
        }
        loadingVersions = false

        // 并发拉跨服聚合源（不阻塞本服版本列表）
        if (activeServerId != null) {
            loadingAggregate = true
            val agg = runCatching {
                app.call("emby.aggregateVersions", args("item_id" to itemId, "server_id" to activeServerId))
            }.getOrNull().arr()
            val parsed = agg.mapNotNull { el ->
                val o = el.obj() ?: return@mapNotNull null
                val vers = o["versions"].arr().mapNotNull { ve ->
                    val vo = ve.obj() ?: return@mapNotNull null
                    VersionEntry(
                        id = vo.str("id") ?: return@mapNotNull null,
                        name = vo.str("name") ?: "版本",
                        preferred = vo.bool("preferred"),
                    )
                }
                if (vers.isEmpty()) return@mapNotNull null
                SourceGroup(
                    serverId = o.str("server_id") ?: return@mapNotNull null,
                    serverName = o.str("server_name") ?: "服务器",
                    itemId = o.str("item_id") ?: return@mapNotNull null,
                    isCurrent = o.bool("current"),
                    reason = o.str("reason") ?: "",
                    possible = o.str("confidence") == "possible",
                    versions = vers,
                )
            }
            if (parsed.isNotEmpty()) groups = parsed
            loadingAggregate = false
        }
    }

    // 切到「线路」标签或点击测速时探测每条线路延迟
    LaunchedEffect(tab, probeSeq, serverId, lines) {
        if (tab != 1) return@LaunchedEffect
        val sid = serverId ?: return@LaunchedEffect
        if (lines.isEmpty()) return@LaunchedEffect
        probed = emptySet()
        latency = emptyMap()
        lines.forEach { l ->
            launch {
                val r = runCatching {
                    app.call("account.probeLine", args("server_id" to sid, "index" to l.index))
                }.getOrNull()
                val ms = r.obj().dbl("ms")?.toLong()
                latency = latency + (l.url to ms)
                probed = probed + l.url
            }
        }
    }

    Column(modifier) {
        DrawerSegmentBar(
            tabs = listOf("版本与源", "线路"),
            selected = tab,
            onSelect = { tab = it },
        )
        Spacer(Modifier.height(Sp.x10))

        if (tab == 0) {
            when {
                loadingVersions -> DrawerMuted("正在读取片源版本…", Modifier.fillMaxWidth().weight(1f))
                groups.isEmpty() -> DrawerMuted("当前没有可切换的版本", Modifier.fillMaxWidth().weight(1f))
                else -> LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Sp.x6),
                ) {
                    groups.forEach { g ->
                        item("hdr:${g.serverId}:${g.itemId}") {
                            Row(
                                Modifier.fillMaxWidth().padding(top = Sp.x6, bottom = Sp.x2),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                            ) {
                                Text(
                                    if (g.isCurrent) "${g.serverName} · 当前" else g.serverName,
                                    color = DrawerFg2,
                                    style = Lp.type.meta,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (g.possible) {
                                    Text(
                                        "可能匹配",
                                        Modifier
                                            .clip(RoundedCornerShape(LpRadius.tag))
                                            .background(Lp.colors.goldDim)
                                            .padding(horizontal = Sp.x6, vertical = 1.dp),
                                        color = Lp.colors.gold,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Medium,
                                    )
                                }
                            }
                            if (g.reason.isNotBlank()) {
                                Text(
                                    g.reason,
                                    color = DrawerFg3,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        items(g.versions, key = { "${g.serverId}:${g.itemId}:${it.id}" }) { v ->
                            DrawerRow(
                                label = v.name,
                                badge = if (v.preferred) "推荐" else null,
                                selected = false,
                                onClick = {
                                    onSwitchItem(
                                        g.itemId,
                                        v.id,
                                        if (g.isCurrent) null else g.serverId,
                                        position,
                                    )
                                },
                            )
                        }
                    }
                    if (loadingAggregate) {
                        item("agg_loading") {
                            Text(
                                "正在查找其它服务器的同片源…",
                                Modifier.padding(top = Sp.x6),
                                color = DrawerFg3,
                                style = Lp.type.meta,
                            )
                        }
                    }
                }
            }
        } else {
            // 线路列表 + 三态延迟指示（ok / gold / bad + tnum ms）
            Row(
                Modifier.fillMaxWidth().padding(bottom = Sp.x6),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("服务器线路", Modifier.weight(1f), color = DrawerFg2, style = Lp.type.meta)
                val probeInteraction = remember { MutableInteractionSource() }
                Text(
                    "重新测速",
                    Modifier
                        .lpPressScale(probeInteraction)
                        .clip(RoundedCornerShape(LpRadius.pill))
                        .background(DrawerSurface)
                        .border(Dim.hairline, Color.White.copy(alpha = 0.12f), RoundedCornerShape(LpRadius.pill))
                        .clickable(interactionSource = probeInteraction, indication = null) { probeSeq++ }
                        .padding(horizontal = Sp.x10, vertical = Sp.x4),
                    color = DrawerFg,
                    style = Lp.type.meta,
                )
            }
            when {
                loadingLines -> DrawerMuted("正在读取线路…", Modifier.fillMaxWidth().weight(1f))
                lines.isEmpty() -> DrawerMuted("没有可用线路", Modifier.fillMaxWidth().weight(1f))
                else -> LazyColumn(
                    Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Sp.x4),
                ) {
                    items(lines, key = { "${it.index}:${it.url}" }) { l ->
                        val isProbed = l.url in probed
                        val ms = latency[l.url]
                        LineDrawerRow(
                            line = l,
                            probed = isProbed,
                            ms = ms,
                            onClick = {
                                val sid = serverId ?: return@LineDrawerRow
                                scope.launch {
                                    runCatching {
                                        app.call("account.setActiveLine", args("server_id" to sid, "index" to l.index))
                                    }.onSuccess {
                                        app.refreshSession()
                                        onSwitchItem(itemId, null, null, position)
                                    }.onFailure { app.report(it) }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LineDrawerRow(
    line: LineEntry,
    probed: Boolean,
    ms: Long?,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val latencyColor = when {
        !probed -> DrawerFg3
        ms == null -> c.bad
        ms < 150L -> c.ok
        ms <= 350L -> c.gold
        else -> c.bad
    }
    val latencyText = when {
        !probed -> "测速中…"
        ms == null -> "—"
        else -> "$ms ms"
    }

    val interaction = remember { MutableInteractionSource() }
    val cardShape = RoundedCornerShape(LpRadius.card)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = Dim.tap)
            .lpPressScale(interaction)
            .clip(cardShape)
            .background(if (line.active) DrawerSurfaceHi else DrawerSurface)
            .border(
                Dim.hairline,
                if (line.active) Color.White.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.08f),
                cardShape,
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = Sp.x12, vertical = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                line.name,
                color = if (line.active) DrawerFg else DrawerFg2,
                style = Lp.type.body,
                fontWeight = if (line.active) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(Sp.x8))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x4),
        ) {
            if (probed) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(latencyColor))
            }
            Text(
                latencyText,
                color = latencyColor,
                style = Lp.type.metaNum,
                maxLines = 1,
            )
        }
        if (line.active) {
            Icon(LpIcons.check, null, Modifier.padding(start = Sp.x8).size(16.dp), tint = DrawerFg)
        }
    }
}

/* ── 选集 ───────────────────────────────────────────────────────────────────── */

@Composable
private fun EpisodesDrawer(
    itemId: String,
    app: xyz.linplayer.app.data.AppState,
    onSelect: (Item) -> Unit,
    modifier: Modifier = Modifier,
) {
    var episodes by remember(itemId) { mutableStateOf<List<Item>>(emptyList()) }
    var loading by remember(itemId) { mutableStateOf(true) }
    val list = rememberLazyListState()

    LaunchedEffect(itemId) {
        loading = true
        val d = runCatching { app.call("emby.itemDetail", args("item_id" to itemId)) }
            .getOrNull().obj()
        val season = d.str("season_id")
        episodes = if (season != null) {
            Item.list(runCatching {
                app.call("emby.seasonEpisodes", args("parent_id" to season, "limit" to 40))
            }.getOrNull())
        } else emptyList()
        loading = false
    }

    LaunchedEffect(episodes, itemId) {
        val idx = episodes.indexOfFirst { it.id == itemId }
        if (idx >= 0) list.scrollToItem(idx)
    }

    when {
        loading -> DrawerMuted("正在加载选集…", modifier)
        episodes.isEmpty() -> DrawerMuted("没有其它集数", modifier)
        else -> LazyColumn(
            modifier = modifier,
            state = list,
            verticalArrangement = Arrangement.spacedBy(Sp.x4),
        ) {
            items(episodes, key = { it.id }) { ep ->
                val selected = ep.id == itemId
                val code = "S${ep.seasonNo ?: 1}E${"%02d".format(Locale.US, ep.episodeNo ?: 1)}"
                val mins = (ep.runtimeSecs / 60).toInt()
                val epInteraction = remember { MutableInteractionSource() }
                val cardShape = RoundedCornerShape(LpRadius.card)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = Dim.tap)
                        .lpPressScale(epInteraction)
                        .clip(cardShape)
                        .background(if (selected) DrawerSurfaceHi else DrawerSurface)
                        .border(
                            Dim.hairline,
                            if (selected) Color.White.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.08f),
                            cardShape,
                        )
                        .clickable(interactionSource = epInteraction, indication = null) { onSelect(ep) }
                        .padding(horizontal = Sp.x12, vertical = Sp.x10),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        code,
                        color = if (selected) DrawerFg else DrawerFg3,
                        style = Lp.type.metaNum,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.widthIn(min = 46.dp),
                    )
                    Spacer(Modifier.width(Sp.x8))
                    Text(
                        ep.name,
                        Modifier.weight(1f),
                        color = if (selected) DrawerFg else DrawerFg2,
                        style = Lp.type.body,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (mins > 0) {
                        Spacer(Modifier.width(Sp.x8))
                        Text("${mins}m", color = DrawerFg3, style = Lp.type.metaNum)
                    }
                }
            }
        }
    }
}

/* ── 画面比例 ───────────────────────────────────────────────────────────────── */

@Composable
private fun RatioDrawer(
    fit: VideoFit,
    onSelect: (VideoFit) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Sp.x4),
    ) {
        items(VideoFit.entries, key = { it.name }) { mode ->
            DrawerRow(
                label = mode.label,
                selected = mode == fit,
                onClick = { onSelect(mode) },
            )
        }
    }
}

/* ── 画面增强（Anime4K + 补帧，仅 mpv） ────────────────────────────────────── */

@Composable
private fun QualityDrawer(
    app: xyz.linplayer.app.data.AppState,
    scope: kotlinx.coroutines.CoroutineScope,
    displayHz: Float,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var shaderOpts by remember { mutableStateOf<List<Triple<String, String?, String>>>(emptyList()) }
    var interpOpts by remember { mutableStateOf<List<Triple<String, String?, String>>>(emptyList()) }
    var currentShader by remember { mutableStateOf<String?>(null) }
    var currentInterp by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        loading = true
        val lv = runCatching { app.call("player.shaderLevels") }.getOrNull().arr()
        shaderOpts = lv.mapNotNull {
            val o = it.obj() ?: return@mapNotNull null
            val id = o.str("id") ?: return@mapNotNull null
            if (id != "off" && o.boolOrNull("will_run") == false) return@mapNotNull null
            Triple(id, o.str("group"), o.str("name") ?: "档位")
        }
        currentShader = lv.firstOrNull { it.obj().bool("selected") }.obj().str("id")

        val st = runCatching {
            app.call("player.interpLevels", args("display_hz" to displayHz.toDouble()))
        }.getOrNull().obj()
        if (st != null && !st.bool("supported")) {
            interpOpts = listOf(Triple("interp:na", "不可用", st.str("reason") ?: "这台手机用不了补帧"))
        } else if (st != null) {
            val il = st["levels"].arr()
            interpOpts = il.mapNotNull {
                val o = it.obj() ?: return@mapNotNull null
                val id = o.str("id") ?: return@mapNotNull null
                if (id != "off" && o.boolOrNull("will_run") == false) return@mapNotNull null
                val g = o.str("group")
                val fps = o.str("fps")
                Triple(
                    "interp:$id",
                    g?.takeIf { s -> s.isNotEmpty() },
                    (o.str("name") ?: "档位") + if (fps.isNullOrEmpty()) "" else " · $fps",
                )
            }
            currentInterp = il.firstOrNull { it.obj().bool("selected") }.obj().str("id")?.let { "interp:$it" }
        }
        loading = false
    }

    if (loading) {
        DrawerMuted("正在读取画面增强档位…", modifier)
        return
    }

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Sp.x4),
    ) {
        if (shaderOpts.isNotEmpty()) {
            item("hdr_shader") { DrawerSectionTitle("超分与着色器") }
            items(shaderOpts, key = { "sh:${it.first}" }) { (id, badge, label) ->
                DrawerRow(
                    label = label,
                    badge = badge,
                    selected = id == currentShader,
                    onClick = {
                        currentShader = id
                        scope.launch {
                            runCatching {
                                val r = app.call("player.setShaderLevel", args("level" to id)).obj()
                                if (r.bool("reverted")) {
                                    app.toast(r.str("note") ?: "这档在你这台机器上跑不起来", ToastKind.Error)
                                }
                            }.onFailure { app.report(it) }
                        }
                        onClose()
                    },
                )
            }
        }
        if (interpOpts.isNotEmpty()) {
            item("hdr_interp") { DrawerSectionTitle("运动补帧") }
            items(interpOpts, key = { "in:${it.first}" }) { (id, badge, label) ->
                DrawerRow(
                    label = label,
                    badge = badge,
                    selected = id == currentInterp,
                    onClick = {
                        if (id == "interp:na") {
                            app.toast(label, ToastKind.Error)
                        } else {
                            currentInterp = id
                            val level = id.removePrefix("interp:")
                            scope.launch {
                                runCatching {
                                    val r = app.call(
                                        "player.setInterpLevel",
                                        args("level" to level, "display_hz" to displayHz.toDouble()),
                                    ).obj()
                                    if (r.bool("reverted")) {
                                        app.toast(r.str("note") ?: "补帧开不了", ToastKind.Error)
                                    } else if (level != "off") {
                                        app.toast("补帧已开启，光流起来要一两秒")
                                    }
                                }.onFailure { app.report(it) }
                            }
                            onClose()
                        }
                    },
                )
            }
        }
    }
}

/* ── 更多 / 画面 ────────────────────────────────────────────────────────────── */

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MoreDrawer(
    exo: androidx.media3.exoplayer.ExoPlayer?,
    fit: VideoFit,
    app: xyz.linplayer.app.data.AppState,
    displayHz: Float,
    pluginPanels: List<xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo>,
    onFit: (VideoFit) -> Unit,
    onOpen: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var engineMeta by remember(exo) { mutableStateOf("") }
    var enhanceSummary by remember(exo) { mutableStateOf<String?>(null) }

    LaunchedEffect(exo) {
        if (exo != null) {
            engineMeta = "ExoPlayer · MediaCodec"
            enhanceSummary = null
        } else {
            val d = runCatching { app.call("player.opts") }.getOrNull().obj()
            val parts = listOfNotNull(
                "libmpv",
                d.str("current-vo")?.takeIf { it.isNotBlank() }?.let { "vo=$it" },
                d.str("hwdec-current")?.takeIf { it.isNotBlank() }?.let { "hw=$it" },
                d.str("video-codec")?.takeIf { it.isNotBlank() },
            )
            engineMeta = parts.joinToString(" · ")

            val sh = runCatching { app.call("player.shaderLevels") }.getOrNull().arr()
                .firstOrNull { it.obj().bool("selected") }.obj().str("name")
            val ip = runCatching {
                app.call("player.interpLevels", args("display_hz" to displayHz.toDouble()))
            }.getOrNull().obj()?.get("levels").arr()
                .firstOrNull { it.obj().bool("selected") }.obj().str("name")
            enhanceSummary = listOfNotNull(sh, ip).joinToString(" / ").ifBlank { null }
        }
    }

    LazyColumn(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(Sp.x6),
    ) {
        item("hdr_ratio") { DrawerSectionTitle("画面比例") }
        item("ratio_pills") {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                verticalArrangement = Arrangement.spacedBy(Sp.x6),
            ) {
                VideoFit.entries.forEach { mode ->
                    val selected = mode == fit
                    val pillInteraction = remember { MutableInteractionSource() }
                    val pillShape = RoundedCornerShape(LpRadius.pill)
                    Box(
                        Modifier
                            .lpPressScale(pillInteraction)
                            .clip(pillShape)
                            .background(if (selected) DrawerPillBg else DrawerSurface)
                            .then(
                                if (!selected) Modifier.border(Dim.hairline, Color.White.copy(alpha = 0.10f), pillShape)
                                else Modifier
                            )
                            .clickable(interactionSource = pillInteraction, indication = null) { onFit(mode) }
                            .padding(horizontal = Sp.x12, vertical = Sp.x6),
                    ) {
                        Text(
                            mode.label,
                            color = if (selected) DrawerPillFg else DrawerFg2,
                            style = Lp.type.meta,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        if (exo == null) {
            item("hdr_enhance") { DrawerSectionTitle("画面增强与补帧") }
            item("enhance_entry") {
                DrawerRow(
                    label = "超分与运动补帧",
                    sub = enhanceSummary,
                    selected = false,
                    trailingChevron = true,
                    onClick = { onOpen("quality") },
                )
            }
        }

        item("hdr_quick") { DrawerSectionTitle("播放控制") }
        item("q_audio") { DrawerRow("音频", selected = false, trailingChevron = true) { onOpen("audio") } }
        item("q_sub") { DrawerRow("字幕与样式", selected = false, trailingChevron = true) { onOpen("subtitle") } }
        item("q_dm") { DrawerRow("弹幕设置", selected = false, trailingChevron = true) { onOpen("danmaku") } }
        item("q_src") { DrawerRow("源与线路", selected = false, trailingChevron = true) { onOpen("source") } }

        if (pluginPanels.isNotEmpty()) {
            item("hdr_plugin") { DrawerSectionTitle("插件面板") }
            items(pluginPanels, key = { "${it.pluginId}/${it.target}" }) { p ->
                DrawerRow(
                    label = p.title.ifBlank { p.target },
                    selected = false,
                    trailingChevron = true,
                    onClick = { onOpen(xyz.linplayer.app.ui.plugin.pluginPanelKind(p)) },
                )
            }
        }

        item("hdr_engine") { DrawerSectionTitle("播放内核") }
        item("engine_card") {
            val cardShape = RoundedCornerShape(LpRadius.card)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(DrawerSurface)
                    .border(Dim.hairline, Color.White.copy(alpha = 0.10f), cardShape)
                    .padding(horizontal = Sp.x12, vertical = Sp.x10),
            ) {
                Text(
                    if (exo != null) "ExoPlayer 内核" else "libmpv 内核",
                    color = DrawerFg,
                    style = Lp.type.body,
                    fontWeight = FontWeight.Medium,
                )
                if (engineMeta.isNotBlank()) {
                    Spacer(Modifier.height(Sp.x2))
                    Text(engineMeta, color = DrawerFg3, style = Lp.type.meta)
                }
            }
        }
    }
}

/* ── 抽屉共用单色原子组件 ───────────────────────────────────────────────────── */

@Composable
private fun DrawerSegmentBar(
    tabs: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    val segShape = RoundedCornerShape(LpRadius.pill)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(segShape)
            .background(DrawerSurface)
            .border(Dim.hairline, Color.White.copy(alpha = 0.10f), segShape)
            .padding(Sp.x2),
        horizontalArrangement = Arrangement.spacedBy(Sp.x2),
    ) {
        tabs.forEachIndexed { i, label ->
            val on = i == selected
            val tabInteraction = remember { MutableInteractionSource() }
            Box(
                Modifier
                    .weight(1f)
                    .lpPressScale(tabInteraction)
                    .clip(segShape)
                    .background(if (on) DrawerPillBg else Color.Transparent)
                    .clickable(interactionSource = tabInteraction, indication = null) { onSelect(i) }
                    .padding(vertical = Sp.x6),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    color = if (on) DrawerPillFg else DrawerFg2,
                    style = Lp.type.meta,
                    fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun DrawerSectionTitle(text: String) {
    Text(
        text,
        Modifier.padding(top = Sp.x6, bottom = Sp.x2),
        color = DrawerFg3,
        style = Lp.type.meta,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun DrawerMuted(text: String, modifier: Modifier = Modifier) {
    Box(modifier.padding(vertical = Sp.x16), contentAlignment = Alignment.TopStart) {
        Text(text, color = DrawerFg3, style = Lp.type.meta)
    }
}

@Composable
private fun DrawerRow(
    label: String,
    selected: Boolean,
    sub: String? = null,
    badge: String? = null,
    trailingChevron: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val cardShape = RoundedCornerShape(LpRadius.card)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = Dim.tap)
            .lpPressScale(interaction)
            .clip(cardShape)
            .background(if (selected) DrawerSurfaceHi else DrawerSurface)
            .border(
                Dim.hairline,
                if (selected) Color.White.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.08f),
                cardShape,
            )
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = Sp.x12, vertical = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label,
                color = if (selected) DrawerFg else DrawerFg2,
                style = Lp.type.body,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!sub.isNullOrBlank()) {
                Text(
                    sub,
                    Modifier.padding(top = Sp.x2),
                    color = DrawerFg3,
                    style = Lp.type.meta,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (!badge.isNullOrBlank()) {
            Spacer(Modifier.width(Sp.x8))
            Text(
                badge,
                Modifier
                    .clip(RoundedCornerShape(LpRadius.tag))
                    .background(DrawerSurfaceHi)
                    .padding(horizontal = Sp.x6, vertical = 2.dp),
                color = DrawerFg2,
                fontSize = 11.sp,
                maxLines = 1,
            )
        }
        if (selected) {
            Icon(LpIcons.check, null, Modifier.padding(start = Sp.x8).size(16.dp), tint = DrawerFg)
        } else if (trailingChevron) {
            Icon(LpIcons.chevR, null, Modifier.padding(start = Sp.x8).size(16.dp), tint = DrawerFg3)
        }
    }
}

@Composable
private fun DrawerStepRow(label: String, readout: String, onStep: (Boolean) -> Unit) {
    val cardShape = RoundedCornerShape(LpRadius.card)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(DrawerSurface)
            .border(Dim.hairline, Color.White.copy(alpha = 0.08f), cardShape)
            .padding(horizontal = Sp.x12, vertical = Sp.x4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), color = DrawerFg2, style = Lp.type.body)
        StepKey("−") { onStep(false) }
        Text(
            readout,
            Modifier.width(60.dp),
            color = DrawerFg,
            style = Lp.type.bodyNum,
            textAlign = TextAlign.Center,
            maxLines = 1,
        )
        StepKey("+") { onStep(true) }
    }
}

@Composable
private fun StepKey(glyph: String, onClick: () -> Unit) = Box(
    Modifier
        .size(36.dp)
        .clip(CircleShape)
        .pressable(onClick),
    contentAlignment = Alignment.Center,
) {
    Text(glyph, color = DrawerFg, fontSize = 16.sp, fontWeight = FontWeight.Medium)
}

/* ── 同看房间（Watch Party） ────────────────────────────────────────────────── */

internal val WpAmber = Color(0xFFF59E0B)
internal val WpEmerald = Color(0xFF22C55E)

internal fun wpPhaseLabel(phase: String): String = when (phase) {
    "preparing" -> "等待房主起播"
    "loading" -> "正在加载"
    "aligning" -> "对齐进度中"
    "waiting" -> "等待房主恢复"
    "playing" -> "同步播放中"
    "paused" -> "已暂停"
    "buffering" -> "缓冲中"
    "ended" -> "已播完"
    else -> "待同步"
}

internal fun wpMemberStatusLabel(st: String): String = when (st) {
    "ready" -> "已就绪"
    "loading" -> "加载中"
    "buffering" -> "缓冲中"
    "error" -> "异常"
    "gesture" -> "待确认"
    else -> "在线"
}

internal fun wpIsBusyPhase(phase: String): Boolean =
    phase == "buffering" || phase == "aligning" || phase == "loading"

internal fun isWatchPartyHost(wp: JsonObject?): Boolean {
    if (wp == null) return false
    if (wp.bool("is_host")) return true
    val hostId = wp.str("host_id")
    val selfId = wp.str("self_user_id")
    return !hostId.isNullOrEmpty() && hostId == selfId
}

@Composable
internal fun WpBreathingDot(color: Color, sizeDp: Int = 7) {
    val motionScale = LocalMotionScale.current
    val dotAlpha = if (motionScale > 0f) {
        val transition = rememberInfiniteTransition(label = "wpDot")
        val a by transition.animateFloat(
            initialValue = 1f,
            targetValue = 0.35f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 900, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "wpDotAlpha",
        )
        a
    } else {
        1f
    }
    Box(
        Modifier
            .size(sizeDp.dp)
            .alpha(dotAlpha)
            .clip(CircleShape)
            .background(color),
    )
}

@Composable
private fun WatchPartySheet(
    app: xyz.linplayer.app.data.AppState,
    scope: kotlinx.coroutines.CoroutineScope,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val wp by app.watchParty.collectAsStateWithLifecycle()
    val clipboard = LocalClipboardManager.current
    var busy by remember { mutableStateOf(false) }

    val snap = wp
    if (snap == null || !snap.bool("connected")) {
        DrawerMuted("当前未连接到同看房间", modifier)
        return
    }

    val roomId = snap.str("id").orEmpty()
    val invite = snap.str("invite").orEmpty()
    val hostId = snap.str("host_id").orEmpty()
    val selfUserId = snap.str("self_user_id").orEmpty()
    val isHost = isWatchPartyHost(snap)
    val locked = snap.bool("locked")
    val phase = snap.str("phase").orEmpty()
    val mediaTitle = snap.str("media_title").orEmpty()
    val maxMembers = snap.long("max_members")?.toInt() ?: 0
    val members = snap["members"].arr().mapNotNull { it.obj() }
    val phaseColor = if (wpIsBusyPhase(phase)) WpAmber else WpEmerald
    val cardShape = RoundedCornerShape(LpRadius.card)
    val pillShape = RoundedCornerShape(LpRadius.pill)

    Column(modifier) {
        // 阶段徽章与影片标题
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
        ) {
            Row(
                Modifier
                    .clip(pillShape)
                    .background(phaseColor.copy(alpha = 0.16f))
                    .border(Dim.hairline, phaseColor.copy(alpha = 0.42f), pillShape)
                    .padding(horizontal = Sp.x10, vertical = Sp.x4),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x6),
            ) {
                WpBreathingDot(phaseColor, sizeDp = 6)
                Text(
                    wpPhaseLabel(phase),
                    color = phaseColor,
                    style = Lp.type.meta,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
            if (locked) {
                Text(
                    "已锁定",
                    Modifier
                        .clip(RoundedCornerShape(LpRadius.tag))
                        .background(DrawerSurfaceHi)
                        .padding(horizontal = Sp.x6, vertical = 2.dp),
                    color = Lp.colors.gold,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
            }
        }
        if (mediaTitle.isNotBlank()) {
            Text(
                mediaTitle,
                Modifier.padding(bottom = Sp.x8),
                color = DrawerFg2,
                style = Lp.type.meta,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // 邀请码行（等宽数字 + 复制按钮）
        if (invite.isNotBlank()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(DrawerSurface)
                    .border(Dim.hairline, Color.White.copy(alpha = 0.10f), cardShape)
                    .padding(horizontal = Sp.x12, vertical = Sp.x10),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("邀请码", color = DrawerFg3, fontSize = 11.sp)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        invite,
                        color = DrawerFg,
                        style = Lp.type.section.tnum().copy(
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 1.6.sp,
                        ),
                        maxLines = 1,
                    )
                }
                val copyInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .lpPressScale(copyInteraction)
                        .clip(pillShape)
                        .background(DrawerPillBg)
                        .clickable(interactionSource = copyInteraction, indication = null) {
                            clipboard.setText(AnnotatedString(invite))
                            app.toast("已复制邀请码", ToastKind.Ok)
                        }
                        .padding(horizontal = Sp.x12, vertical = Sp.x6),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "复制邀请码",
                        color = DrawerPillFg,
                        style = Lp.type.meta,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(Sp.x8))
        }

        // 成员列表
        val countLabel = if (maxMembers > 0) "${members.size}/$maxMembers" else "${members.size}"
        DrawerSectionTitle("房间成员 ($countLabel)")

        LazyColumn(
            Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(Sp.x6),
        ) {
            if (members.isEmpty()) {
                item("wp_empty_members") {
                    DrawerMuted("等待其他成员加入…")
                }
            } else {
                items(
                    members,
                    key = { it.str("user_id") ?: it.str("name") ?: it.hashCode().toString() },
                ) { member ->
                    val uid = member.str("user_id").orEmpty()
                    val name = member.str("name")?.takeIf { it.isNotBlank() } ?: "成员"
                    val online = member.boolOrNull("online") ?: true
                    val rawStatus = member.str("status").orEmpty()
                    val isMemberHost = hostId.isNotEmpty() && uid == hostId
                    val isSelf = selfUserId.isNotEmpty() && uid == selfUserId
                    val dotColor = when {
                        !online -> DrawerFg3
                        rawStatus == "buffering" || rawStatus == "loading" -> WpAmber
                        rawStatus == "ready" -> WpEmerald
                        rawStatus == "error" -> Lp.colors.bad
                        else -> DrawerFg2
                    }
                    val statusText = if (!online) "离线" else wpMemberStatusLabel(rawStatus)

                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(cardShape)
                            .background(DrawerSurface)
                            .border(
                                Dim.hairline,
                                if (isMemberHost) Lp.colors.gold.copy(alpha = 0.28f) else Color.White.copy(alpha = 0.08f),
                                cardShape,
                            )
                            .padding(horizontal = Sp.x12, vertical = Sp.x8),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(if (isMemberHost) Lp.colors.goldDim else DrawerSurfaceHi)
                                    .border(
                                        Dim.hairline,
                                        if (isMemberHost) Lp.colors.gold.copy(alpha = 0.50f) else Color.White.copy(alpha = 0.14f),
                                        CircleShape,
                                    ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    name.take(1).uppercase(Locale.ROOT),
                                    color = if (isMemberHost) Lp.colors.gold else DrawerFg,
                                    style = Lp.type.meta,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                            Spacer(Modifier.width(Sp.x10))
                            Column(Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                                ) {
                                    Text(
                                        name,
                                        color = DrawerFg,
                                        style = Lp.type.body,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f, fill = false),
                                    )
                                    if (isMemberHost) {
                                        Text(
                                            "房主",
                                            Modifier
                                                .clip(RoundedCornerShape(LpRadius.tag))
                                                .background(Lp.colors.goldDim)
                                                .padding(horizontal = Sp.x6, vertical = 1.dp),
                                            color = Lp.colors.gold,
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                        )
                                    } else if (isSelf) {
                                        Text(
                                            "我",
                                            Modifier
                                                .clip(RoundedCornerShape(LpRadius.tag))
                                                .background(DrawerSurfaceHi)
                                                .padding(horizontal = Sp.x6, vertical = 1.dp),
                                            color = DrawerFg2,
                                            fontSize = 10.sp,
                                            maxLines = 1,
                                        )
                                    }
                                }
                                Spacer(Modifier.height(2.dp))
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Sp.x4),
                                ) {
                                    Box(Modifier.size(5.dp).clip(CircleShape).background(dotColor))
                                    Text(statusText, color = dotColor, fontSize = 11.sp, maxLines = 1)
                                }
                            }
                        }

                        if (isHost && !isMemberHost && uid.isNotEmpty()) {
                            Spacer(Modifier.height(Sp.x6))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(Sp.x6, Alignment.End),
                            ) {
                                WpActionPill(
                                    label = "移交房主",
                                    enabled = !busy,
                                    onClick = {
                                        busy = true
                                        scope.launch {
                                            runCatching {
                                                val p = buildList<Pair<String, Any>> {
                                                    if (roomId.isNotEmpty()) add("room_id" to roomId)
                                                    add("user_id" to uid)
                                                }
                                                app.call("uhd.watchPartyTransferHost", args(*p.toTypedArray()))
                                            }.onSuccess {
                                                app.toast("已移交房主权限", ToastKind.Ok)
                                            }.onFailure { app.report(it) }
                                            busy = false
                                        }
                                    },
                                )
                                WpActionPill(
                                    label = "踢出",
                                    danger = true,
                                    enabled = !busy,
                                    onClick = {
                                        busy = true
                                        scope.launch {
                                            runCatching {
                                                val p = buildList<Pair<String, Any>> {
                                                    if (roomId.isNotEmpty()) add("room_id" to roomId)
                                                    add("user_id" to uid)
                                                }
                                                app.call("uhd.watchPartyKick", args(*p.toTypedArray()))
                                            }.onSuccess {
                                                app.toast("已移出该成员", ToastKind.Ok)
                                            }.onFailure { app.report(it) }
                                            busy = false
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // 底部房主与离开操作区
        Spacer(Modifier.height(Sp.x8))
        Box(Modifier.fillMaxWidth().height(Dim.hairline).background(Color.White.copy(alpha = 0.12f)))
        Spacer(Modifier.height(Sp.x10))

        if (isHost) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                WpFooterButton(
                    label = if (locked) "解锁房间" else "锁定房间",
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        busy = true
                        scope.launch {
                            val nextLocked = !locked
                            runCatching {
                                val p = buildList<Pair<String, Any>> {
                                    if (roomId.isNotEmpty()) add("room_id" to roomId)
                                    add("locked" to nextLocked)
                                }
                                app.call("uhd.watchPartySetLocked", args(*p.toTypedArray()))
                            }.onSuccess {
                                app.toast(if (nextLocked) "房间已锁定" else "房间已解锁", ToastKind.Ok)
                            }.onFailure { app.report(it) }
                            busy = false
                        }
                    },
                )
                WpFooterButton(
                    label = "解散房间",
                    danger = true,
                    enabled = !busy,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        busy = true
                        scope.launch {
                            runCatching {
                                val p = if (roomId.isNotEmpty()) args("room_id" to roomId) else null
                                app.call("uhd.watchPartyClose", p)
                            }.onSuccess {
                                app.toast("同看房间已解散", ToastKind.Ok)
                                onClose()
                            }.onFailure { app.report(it) }
                            busy = false
                        }
                    },
                )
            }
            Spacer(Modifier.height(Sp.x8))
        }

        WpFooterButton(
            label = "退出房间",
            danger = !isHost,
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                busy = true
                scope.launch {
                    runCatching {
                        val p = if (roomId.isNotEmpty()) args("room_id" to roomId) else null
                        app.call("uhd.watchPartyLeave", p)
                    }.onSuccess {
                        app.toast("已退出同看房间")
                        onClose()
                    }.onFailure { app.report(it) }
                    busy = false
                }
            },
        )
    }
}

@Composable
private fun WpActionPill(
    label: String,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(LpRadius.pill)
    val fg = if (danger) Lp.colors.bad else DrawerFg2
    val bg = if (danger) Lp.colors.badDim else DrawerSurfaceHi
    val border = if (danger) Lp.colors.bad.copy(alpha = 0.30f) else Color.White.copy(alpha = 0.14f)
    Box(
        Modifier
            .alpha(if (enabled) 1f else 0.45f)
            .lpPressScale(interaction)
            .clip(shape)
            .background(bg)
            .border(Dim.hairline, border, shape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = Sp.x10, vertical = Sp.x4),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = fg, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun WpFooterButton(
    label: String,
    danger: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(LpRadius.card)
    val fg = if (danger) Lp.colors.bad else DrawerFg
    val bg = if (danger) Lp.colors.badDim else DrawerSurfaceHi
    val border = if (danger) Lp.colors.bad.copy(alpha = 0.32f) else Color.White.copy(alpha = 0.14f)
    Box(
        modifier
            .heightIn(min = 40.dp)
            .alpha(if (enabled) 1f else 0.45f)
            .lpPressScale(interaction)
            .clip(shape)
            .background(bg)
            .border(Dim.hairline, border, shape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = Sp.x12, vertical = Sp.x8),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = fg, style = Lp.type.meta, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}
