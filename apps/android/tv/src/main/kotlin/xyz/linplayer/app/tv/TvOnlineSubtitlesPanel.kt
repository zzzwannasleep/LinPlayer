package xyz.linplayer.app.tv

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.theme.LpIcons

private sealed interface PendingVerifyAction {
    data class Search(val source: String, val query: String) : PendingVerifyAction
    data class Expand(val hit: SubtitleHitUi) : PendingVerifyAction
    data class Download(val hit: SubtitleHitUi, val secondary: Boolean) : PendingVerifyAction
}

/**
 * TV 播放器「字幕 → 在线字幕」D-Pad 抽屉。
 *
 * - 支持可聚焦搜索框（预填当前片名/别名，支持手机伴侣页输文字）+ 搜索按钮；
 * - 横向来源 Chip（聚合 / 迅雷 / 伪射手 / OpenSubtitles / SubHD / 字幕库 / 仅本地显示的射手哈希）；
 * - 横向语种筛选 Chip（全部 / 双语 / 简中 / 繁中 / 英语 / 日语 / 韩语 / 其他），本地按 `lang_tags` 过滤；
 * - 结果支持展开（影片页 / filelist / 多文件压缩包）或加载为主字幕 / 副字幕；
 * - 遇到人机验证自动弹出 [TvOnlineSubChallengeDialog]，验证后自动续跑。
 */
@Composable
internal fun BoxScope.TvOnlineSubtitlesPanel(
    app: AppState,
    ui: PlayerUi,
    exo: ExoPlayer?,
    media: OnlineSubMediaContext,
    onBack: () -> Unit,
    onCloseAll: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val t = tvType

    val availableSources = remember(media.isLocal) {
        TvOnlineSubSources.filter { !it.localOnly || media.isLocal }
    }

    var query by remember(media.sessionId) { mutableStateOf(media.query) }
    var selectedSource by remember(media.sessionId) { mutableStateOf("all") }
    var selectedLang by remember(media.sessionId) { mutableStateOf("all") }

    var hits by remember(media.sessionId) { mutableStateOf<List<SubtitleHitUi>>(emptyList()) }
    var expandedTitle by remember(media.sessionId) { mutableStateOf<String?>(null) }
    var expandedHits by remember(media.sessionId) { mutableStateOf<List<SubtitleHitUi>>(emptyList()) }

    var loading by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    var pickHit by remember { mutableStateOf<SubtitleHitUi?>(null) }
    var activeChallenge by remember { mutableStateOf<SubtitleChallengeUi?>(null) }
    var pendingAction by remember { mutableStateOf<PendingVerifyAction?>(null) }

    DisposableEffect(Unit) {
        onDispose { activeJob?.cancel() }
    }

    val panelFocus = remember { FocusRequester() }
    var panelHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        repeat(2) { withFrameNanos { } }
        repeat(8) {
            if (panelHasFocus) return@LaunchedEffect
            runCatching { panelFocus.requestFocus() }
            withFrameNanos { }
        }
    }

    fun runSearch(source: String = selectedSource, q: String = query) {
        val trimmed = q.trim()
        if (trimmed.isEmpty() && source != "shooter") {
            statusText = "请输入片名或关键词后再搜索"
            return
        }
        activeJob?.cancel()
        loading = true
        expandedTitle = null
        expandedHits = emptyList()
        statusText = "正在搜索 ${sourceDisplayName(source)}…"
        activeJob = scope.launch {
            runCatching { callSubtitlesSearch(app, source, trimmed, media) }
                .onSuccess { res ->
                    loading = false
                    if (res.challenge != null) {
                        pendingAction = PendingVerifyAction.Search(source, trimmed)
                        activeChallenge = res.challenge
                        statusText = res.message.ifBlank { "需要完成人机验证后继续搜索" }
                    } else {
                        hits = res.hits
                        statusText = when {
                            res.hits.isEmpty() -> res.message.ifBlank { "未找到匹配字幕，可换个片名或切换来源重试" }
                            else -> res.message
                        }
                    }
                }
                .onFailure { err ->
                    loading = false
                    statusText = (err as? CoreException)?.advice ?: err.message ?: "搜索在线字幕失败"
                }
        }
    }

    fun runExpand(hit: SubtitleHitUi) {
        activeJob?.cancel()
        loading = true
        statusText = "正在展开「${hit.displayTitle}」…"
        activeJob = scope.launch {
            runCatching { callSubtitlesExpand(app, hit.source, hit.id, media.sessionId) }
                .onSuccess { res ->
                    loading = false
                    if (res.challenge != null) {
                        pendingAction = PendingVerifyAction.Expand(hit)
                        activeChallenge = res.challenge
                        statusText = res.message.ifBlank { "需要完成人机验证后继续展开" }
                    } else if (res.hits.isNotEmpty()) {
                        expandedTitle = hit.displayTitle
                        expandedHits = res.hits
                        statusText = res.message
                    } else {
                        statusText = res.message.ifBlank { "该条目下暂无可加载的字幕文件" }
                    }
                }
                .onFailure { err ->
                    loading = false
                    statusText = (err as? CoreException)?.advice ?: err.message ?: "展开失败"
                }
        }
    }

    fun finishMount(localPath: String, title: String, ext: String, secondary: Boolean, duplicate: Boolean) {
        scope.launch {
            val mounted = runCatching {
                mountOnlineSubtitle(app, ui, exo, localPath, title, ext, secondary)
            }.onFailure { app.report(it) }.getOrNull()
            if (mounted != null) {
                val role = if (secondary && exo == null) "副字幕" else "主字幕"
                val prefix = if (duplicate) "该字幕已存在，已切换为" else "已加载为"
                app.toast("$prefix$role：${mounted.title}", ToastKind.Ok)
                onCloseAll()
            }
        }
    }

    fun runDownload(hit: SubtitleHitUi, secondary: Boolean) {
        pickHit = null
        activeJob?.cancel()
        loading = true
        statusText = "正在下载「${hit.displayTitle}」…"
        activeJob = scope.launch {
            runCatching { callSubtitlesDownload(app, hit.source, hit.id, media.sessionId) }
                .onSuccess { res ->
                    loading = false
                    when {
                        res.challenge != null -> {
                            pendingAction = PendingVerifyAction.Download(hit, secondary)
                            activeChallenge = res.challenge
                            statusText = res.message.ifBlank { "需要完成人机验证后下载" }
                        }
                        res.localPath.isNotBlank() -> {
                            finishMount(
                                localPath = res.localPath,
                                title = res.title.ifBlank { hit.displayTitle },
                                ext = res.ext.ifBlank { hit.ext },
                                secondary = secondary,
                                duplicate = res.status == "duplicate",
                            )
                        }
                        res.archiveFiles.isNotEmpty() -> {
                            expandedTitle = "${hit.displayTitle} · 压缩包文件"
                            expandedHits = res.archiveFiles
                            statusText = res.message.ifBlank { "压缩包内含多个字幕，请选择要加载的文件" }
                        }
                        else -> {
                            statusText = res.message.ifBlank { "下载失败，未返回有效字幕文件" }
                        }
                    }
                }
                .onFailure { err ->
                    loading = false
                    statusText = (err as? CoreException)?.advice ?: err.message ?: "下载在线字幕失败"
                }
        }
    }

    LaunchedEffect(media.sessionId) {
        if (query.isNotBlank()) {
            runSearch(selectedSource, query)
        }
    }

    BackHandler(enabled = activeChallenge == null && pickHit == null) {
        if (expandedTitle != null) {
            expandedTitle = null
            expandedHits = emptyList()
        } else {
            onBack()
        }
    }

    val showingExpanded = expandedTitle != null
    val rawList = if (showingExpanded) expandedHits else hits
    val visibleHits = remember(rawList, selectedLang) { filterHitsByLang(rawList, selectedLang) }

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .fillMaxSize()
                .padding(end = TvDim.safeH, top = TvDim.safeV, bottom = TvDim.safeV),
            contentAlignment = Alignment.CenterEnd,
        ) {
            Column(
                Modifier
                    .width(470.dp)
                    .heightIn(max = TvDim.panelMaxH)
                    .shadow(16.dp, TvR.lg)
                    .clip(TvR.lg)
                    .background(TvC.surface1)
                    .border(1.dp, TvC.line, TvR.lg)
                    .padding(vertical = TvSp.x12)
                    .focusRequester(panelFocus)
                    .onFocusChanged { panelHasFocus = it.hasFocus }
                    .focusProperties {
                        if (activeChallenge != null || pickHit != null) canFocus = false
                        onExit = { cancelFocusChange() }
                    }
                    .focusGroup(),
            ) {
                // 标题行
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TvSp.x16)
                        .padding(bottom = TvSp.x8),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(LpIcons.back, null, Modifier.size(16.dp), tint = TvC.fg3)
                    Spacer(Modifier.width(TvSp.x6))
                    TvText(
                        expandedTitle ?: "在线字幕",
                        t.title,
                        TvC.fg,
                        Modifier.weight(1f),
                        weight = TvW.semi,
                    )
                    if (showingExpanded) {
                        TvText("按返回回到列表", t.meta, TvC.fg3)
                    } else {
                        TvText("${visibleHits.size} 条", t.meta, TvC.fg3)
                    }
                }

                // 搜索框 + 搜索按钮
                if (!showingExpanded) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = TvSp.x12),
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TvTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = "片名 / 别名（支持 | 分隔）",
                            width = 342.dp,
                            modifier = Modifier.memo("onlinesub.query"),
                            onSubmit = { runSearch(selectedSource, it) },
                        )
                        TvButton(
                            label = if (loading) "…" else "搜索",
                            primary = true,
                            enabled = !loading,
                            modifier = Modifier.memo("onlinesub.go", initial = true),
                            onClick = { runSearch(selectedSource, query) },
                        )
                    }

                    Spacer(Modifier.height(TvSp.x8))

                    // 横向来源 Chip
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = TvSp.x12),
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x6),
                    ) {
                        items(availableSources, key = { it.id }) { opt ->
                            OnlineSubChip(
                                label = opt.label,
                                selected = opt.id == selectedSource,
                                onClick = {
                                    selectedSource = opt.id
                                    runSearch(opt.id, query)
                                },
                            )
                        }
                    }

                    Spacer(Modifier.height(TvSp.x6))
                }

                // 横向语种筛选 Chip（纯本地过滤，不重新联网）
                LazyRow(
                    contentPadding = PaddingValues(horizontal = TvSp.x12),
                    horizontalArrangement = Arrangement.spacedBy(TvSp.x6),
                ) {
                    items(TvOnlineSubLangFilters, key = { it.first }) { (tag, label) ->
                        OnlineSubChip(
                            label = label,
                            selected = tag == selectedLang,
                            compact = true,
                            onClick = { selectedLang = tag },
                        )
                    }
                }

                if (statusText.isNotBlank()) {
                    Spacer(Modifier.height(TvSp.x6))
                    TvText(
                        statusText,
                        t.meta,
                        if (loading) TvC.acc else TvC.fg2,
                        Modifier.padding(horizontal = TvSp.x16),
                        maxLines = 2,
                    )
                }

                Spacer(Modifier.height(TvSp.x6))

                // 结果列表
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(bottom = TvSp.x8),
                ) {
                    if (visibleHits.isEmpty() && !loading) {
                        item(key = "empty") {
                            PanelItem(
                                label = if (rawList.isNotEmpty()) "当前语种筛选下无结果" else "暂无结果",
                                sub = if (rawList.isNotEmpty()) "切换上方语种 Chip 可查看全部 ${rawList.size} 条结果" else null,
                                enabled = false,
                            )
                        }
                    } else {
                        items(visibleHits, key = { "${it.source}:${it.id}" }) { hit ->
                            val isExpand = hit.action == "expand"
                            val subLine = listOfNotNull(
                                sourceDisplayName(hit.source).takeIf { selectedSource == "all" },
                                hit.summary.takeIf { it.isNotBlank() },
                            ).joinToString(" · ")
                            PanelItem(
                                label = hit.displayTitle,
                                sub = subLine.ifBlank { null },
                                value = if (isExpand) "展开" else hit.ext.uppercase().ifBlank { null },
                                chevron = isExpand,
                                onClick = {
                                    if (isExpand) {
                                        runExpand(hit)
                                    } else if (exo != null) {
                                        runDownload(hit, secondary = false)
                                    } else {
                                        pickHit = hit
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        // 加载为主字幕 / 副字幕选择弹层（仅 mpv 展示双字幕选项）
        pickHit?.let { hit ->
            OnlineSubLoadActionDialog(
                hit = hit,
                onPrimary = { runDownload(hit, secondary = false) },
                onSecondary = { runDownload(hit, secondary = true) },
                onCancel = { pickHit = null },
            )
        }

        // 统一大屏人机验证弹窗
        activeChallenge?.let { ch ->
            TvOnlineSubChallengeDialog(
                initialChallenge = ch,
                onDismiss = {
                    activeChallenge = null
                    pendingAction = null
                },
                onVerified = { res ->
                    val act = pendingAction
                    activeChallenge = null
                    pendingAction = null
                    if (res.localPath.isNotBlank()) {
                        val dl = act as? PendingVerifyAction.Download
                        finishMount(
                            localPath = res.localPath,
                            title = res.title.ifBlank { dl?.hit?.displayTitle ?: "在线字幕" },
                            ext = res.ext.ifBlank { dl?.hit?.ext.orEmpty() },
                            secondary = dl?.secondary == true,
                            duplicate = false,
                        )
                    } else if (res.retryReady && act != null) {
                        when (act) {
                            is PendingVerifyAction.Search -> runSearch(act.source, act.query)
                            is PendingVerifyAction.Expand -> runExpand(act.hit)
                            is PendingVerifyAction.Download -> runDownload(act.hit, act.secondary)
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun OnlineSubChip(
    label: String,
    selected: Boolean,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val t = tvType
    Surface(
        onClick = onClick,
        modifier = Modifier.height(if (compact) 30.dp else 34.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.pill),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f, pressedScale = 0.96f),
        border = ClickableSurfaceDefaults.border(
            border = if (selected) Border(BorderStroke(1.dp, TvC.acc), shape = TvR.pill)
            else Border(BorderStroke(1.dp, TvC.line), shape = TvR.pill),
            focusedBorder = Border(BorderStroke(2.dp, TvC.focus), shape = TvR.pill),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) TvC.accDim else TvC.surface2,
            contentColor = if (selected) TvC.acc else TvC.fg2,
            focusedContainerColor = TvC.focus,
            focusedContentColor = TvC.onFocus,
        ),
    ) {
        Box(
            Modifier
                .fillMaxHeight()
                .padding(horizontal = if (compact) TvSp.x8 else TvSp.x12),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                fontSize = if (compact) t.meta else t.body,
                fontWeight = if (selected) TvW.semi else TvW.medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun BoxScope.OnlineSubLoadActionDialog(
    hit: SubtitleHitUi,
    onPrimary: () -> Unit,
    onSecondary: () -> Unit,
    onCancel: () -> Unit,
) {
    BackHandler(onBack = onCancel)
    val t = tvType
    val fr = remember(hit.id) { FocusRequester() }
    var inside by remember { mutableStateOf(false) }
    LaunchedEffect(hit.id) {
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
                .width(420.dp)
                .clip(TvR.lg)
                .background(TvC.surface2)
                .border(1.dp, TvC.lineStrong, TvR.lg)
                .padding(TvSp.x20)
                .focusRequester(fr)
                .onFocusChanged { inside = it.hasFocus }
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup(),
        ) {
            TvText("选择挂载方式", t.title, TvC.fg, weight = TvW.semi)
            Spacer(Modifier.height(TvSp.x6))
            TvText(hit.displayTitle, t.body, TvC.fg2, maxLines = 2)
            if (hit.summary.isNotBlank()) {
                Spacer(Modifier.height(TvSp.x2))
                TvText(hit.summary, t.meta, TvC.fg3, maxLines = 1)
            }
            Spacer(Modifier.height(TvSp.x16))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvButton("加载为主字幕", primary = true, focused = true, onClick = onPrimary)
                TvButton("加载为副字幕", onClick = onSecondary)
                TvButton("取消", onClick = onCancel)
            }
        }
    }
}
