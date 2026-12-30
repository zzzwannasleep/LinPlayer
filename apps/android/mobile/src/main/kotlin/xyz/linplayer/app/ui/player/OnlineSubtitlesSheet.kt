package xyz.linplayer.app.ui.player

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale

private val SubDrawerFg = Color(0xFFF5F5F7)
private val SubDrawerFg2 = Color(0xFFA1A1A6)
private val SubDrawerFg3 = Color(0xFF6E6E73)
private val SubDrawerSurface = Color(0x14FFFFFF)
private val SubDrawerSurfaceHi = Color(0x26FFFFFF)
private val SubDrawerPillBg = Color(0xFFFFFFFF)
private val SubDrawerPillFg = Color(0xFF000000)

private sealed interface PendingChallengeAction {
    data class Search(val source: String) : PendingChallengeAction
    data class Expand(val hit: OnlineSubtitleHit) : PendingChallengeAction
    data class Download(val hit: OnlineSubtitleHit, val asSecondary: Boolean) : PendingChallengeAction
}

private data class ExpandLevel(
    val title: String,
    val hits: List<OnlineSubtitleHit>,
)

/**
 * 播放器「字幕」抽屉内的「在线搜索」Tab。
 *
 * - 支持按片名/别名（`|` 分隔）搜索 6 大字幕源 + 聚合模式；
 * - 无本地文件路径时自动隐藏 `shooter`（射手哈希）；
 * - 8 档语种筛选在本地过滤已有结果，不重新联网；
 * - mpv 引擎支持主字幕 / 副字幕双挂轨，ExoPlayer 支持单主字幕挂轨；
 * - SubHD / Zimuku 触发验证时弹出统一 [OnlineSubChallengeDialog]。
 */
@Composable
internal fun OnlineSubtitlesTab(
    itemId: String,
    activeTitle: String,
    durationSecs: Double,
    sessionId: String,
    exo: ExoPlayer?,
    app: AppState,
    onSubtitleAttached: (LoadedOnlineSubtitle) -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val supportsDualSub = exo == null

    var subCtx by remember(itemId) {
        mutableStateOf(
            OnlineSubtitleContext(
                query = activeTitle,
                aliases = emptyList(),
                fileName = "",
                localPath = "",
                tmdbId = "",
                imdbId = "",
                isMovie = true,
                season = 0,
                episode = 0,
                durationMs = (durationSecs.coerceAtLeast(0.0) * 1000.0).toLong(),
            ),
        )
    }
    var queryInput by remember(itemId) { mutableStateOf(activeTitle) }
    var selectedSource by remember(itemId) { mutableStateOf("all") }
    var selectedLang by remember(itemId) { mutableStateOf("all") }

    var rootHits by remember(itemId) { mutableStateOf<List<OnlineSubtitleHit>>(emptyList()) }
    var expandStack by remember(itemId) { mutableStateOf<List<ExpandLevel>>(emptyList()) }
    var searching by remember(itemId) { mutableStateOf(false) }
    var busyHitId by remember(itemId) { mutableStateOf<String?>(null) }
    var statusText by remember(itemId) { mutableStateOf("点击「搜索」查找在线字幕") }
    var searchJob by remember(itemId) { mutableStateOf<Job?>(null) }

    var activeChallenge by remember(itemId) { mutableStateOf<OnlineSubtitleChallenge?>(null) }
    var pendingAction by remember(itemId) { mutableStateOf<PendingChallengeAction?>(null) }

    // 预加载当前条目的元信息（剧名/原名/季集/TMDB/IMDB/本地路径）
    LaunchedEffect(itemId) {
        val detail = runCatching { app.call("emby.itemDetail", args("item_id" to itemId)) }
            .getOrNull().obj()
        val built = buildOnlineSubtitleContext(detail, activeTitle, durationSecs)
        subCtx = built
        val initial = built.initialQueryText()
        if (initial.isNotBlank()) queryInput = initial
    }

    val visibleSources = remember(subCtx.hasLocalFile) {
        ONLINE_SUB_SOURCES.filter { !it.localOnly || subCtx.hasLocalFile }
    }
    LaunchedEffect(visibleSources) {
        if (visibleSources.none { it.id == selectedSource }) {
            selectedSource = "all"
        }
    }

    fun performSearch(source: String = selectedSource) {
        val (q, aliases) = splitSubtitleQueryAndAliases(queryInput, subCtx.aliases)
        if (q.isBlank() && source != "shooter") {
            statusText = "请输入片名关键词（支持 | 分隔别名）"
            return
        }
        searchJob?.cancel()
        searching = true
        expandStack = emptyList()
        statusText = "正在搜索字幕…"
        searchJob = scope.launch {
            val req = buildSubtitlesSearchArgs(
                source = source,
                query = q,
                aliases = aliases,
                ctx = subCtx.copy(durationMs = (durationSecs.coerceAtLeast(0.0) * 1000.0).toLong()),
                sessionId = sessionId,
            )
            val res = runCatching { app.call("subtitles.search", req).obj() }
            searching = false
            res.onFailure { err ->
                statusText = err.message ?: "搜索失败，请稍后重试"
            }.onSuccess { obj ->
                val ch = parseSubtitleChallenge(obj?.get("challenge").obj())
                val hits = obj?.get("hits").arr().mapNotNull { parseSubtitleHit(it.obj()) }
                rootHits = hits
                val msg = obj.str("message").orEmpty()
                if (ch != null) {
                    activeChallenge = ch
                    pendingAction = PendingChallengeAction.Search(source)
                    statusText = msg.ifBlank { "需要完成人机验证后继续搜索" }
                } else {
                    statusText = when {
                        hits.isEmpty() -> msg.ifBlank { "未找到匹配字幕，试试换个片名或来源" }
                        msg.isNotBlank() -> msg
                        else -> "找到 ${hits.size} 条结果"
                    }
                }
            }
        }
    }

    fun performExpand(hit: OnlineSubtitleHit) {
        if (busyHitId != null) return
        busyHitId = hit.id
        scope.launch {
            val res = runCatching {
                app.call(
                    "subtitles.expand",
                    args("source" to hit.source, "hit_id" to hit.id, "session_id" to sessionId),
                ).obj()
            }
            busyHitId = null
            res.onFailure { err ->
                app.toast(err.message ?: "展开字幕列表失败", ToastKind.Error)
            }.onSuccess { obj ->
                val ch = parseSubtitleChallenge(obj?.get("challenge").obj())
                val children = obj?.get("hits").arr().mapNotNull { parseSubtitleHit(it.obj()) }
                if (ch != null) {
                    activeChallenge = ch
                    pendingAction = PendingChallengeAction.Expand(hit)
                } else if (children.isNotEmpty()) {
                    expandStack = expandStack + ExpandLevel(hit.displayHeading, children)
                } else {
                    app.toast(obj.str("message")?.takeIf { it.isNotBlank() } ?: "该条目下没有可下载字幕")
                }
            }
        }
    }

    suspend fun mountDownloadedFile(
        localPath: String,
        title: String,
        lang: String,
        source: String,
        asSecondary: Boolean,
    ) {
        attachSubtitleToPlayer(
            app = app,
            exo = exo,
            localPath = localPath,
            title = title,
            lang = lang,
            source = source,
            asSecondary = asSecondary && supportsDualSub,
        ).onSuccess { loaded ->
            onSubtitleAttached(loaded)
            val role = if (loaded.isSecondary) "副字幕" else "主字幕"
            app.toast("已挂载为$role：${loaded.title}", ToastKind.Ok)
        }.onFailure { err ->
            app.toast(err.message ?: "挂载字幕失败", ToastKind.Error)
        }
    }

    fun performDownload(hit: OnlineSubtitleHit, asSecondary: Boolean) {
        if (busyHitId != null) return
        busyHitId = hit.id
        scope.launch {
            val res = runCatching {
                app.call(
                    "subtitles.download",
                    args("source" to hit.source, "hit_id" to hit.id, "session_id" to sessionId),
                ).obj()
            }
            busyHitId = null
            res.onFailure { err ->
                app.toast(err.message ?: "下载字幕失败", ToastKind.Error)
            }.onSuccess { obj ->
                val dl = parseDownloadResult(obj)
                when {
                    dl.status == "challenge" && dl.challenge != null -> {
                        activeChallenge = dl.challenge
                        pendingAction = PendingChallengeAction.Download(hit, asSecondary)
                    }
                    dl.localPath.isNotBlank() -> {
                        if (dl.status == "duplicate") {
                            app.toast("该字幕已下载过，正在切换挂载")
                        }
                        mountDownloadedFile(
                            localPath = dl.localPath,
                            title = dl.title.ifBlank { hit.displayHeading },
                            lang = dl.lang.ifBlank { hit.langLabel.ifBlank { hit.lang } },
                            source = hit.source,
                            asSecondary = asSecondary,
                        )
                    }
                    dl.archiveFiles.isNotEmpty() -> {
                        expandStack = expandStack + ExpandLevel(hit.displayHeading, dl.archiveFiles)
                    }
                    else -> {
                        app.toast(dl.message.ifBlank { "未能获取字幕文件" }, ToastKind.Error)
                    }
                }
            }
        }
    }

    val currentRawHits = expandStack.lastOrNull()?.hits ?: rootHits
    val filteredHits = remember(currentRawHits, selectedLang) {
        filterOnlineSubtitleHits(currentRawHits, selectedLang)
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
        // 搜索框 + 搜索按钮
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val inputShape = RoundedCornerShape(LpRadius.card)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 38.dp)
                    .clip(inputShape)
                    .background(SubDrawerSurface)
                    .border(Dim.hairline, Color.White.copy(alpha = 0.14f), inputShape)
                    .padding(horizontal = Sp.x10, vertical = Sp.x8),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (queryInput.isEmpty()) {
                    Text(
                        text = "片名 / 别名（可用 | 分隔）",
                        color = SubDrawerFg3,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = queryInput,
                    onValueChange = { queryInput = it },
                    singleLine = true,
                    textStyle = TextStyle(color = SubDrawerFg, fontSize = 13.sp),
                    cursorBrush = SolidColor(SubDrawerFg),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { performSearch() }),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            SubActionPill(
                label = if (searching) "搜中…" else "搜索",
                primary = true,
                enabled = !searching,
                onClick = { performSearch() },
            )
        }

        // 来源 Chip 行（横向滚动）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
        ) {
            visibleSources.forEach { src ->
                SubFilterChip(
                    label = src.label,
                    selected = selectedSource == src.id,
                    onClick = {
                        if (selectedSource != src.id) {
                            selectedSource = src.id
                            if (rootHits.isNotEmpty() || src.id == "shooter") {
                                performSearch(src.id)
                            }
                        }
                    },
                )
            }
        }

        // 8 档语种本地筛选 Chip 行（不重新联网）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
        ) {
            ONLINE_SUB_LANG_FILTERS.forEach { lf ->
                SubFilterChip(
                    label = lf.label,
                    selected = selectedLang == lf.tag,
                    compact = true,
                    onClick = { selectedLang = lf.tag },
                )
            }
        }

        // 展开层级返回栏
        if (expandStack.isNotEmpty()) {
            val top = expandStack.last()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(LpRadius.card))
                    .background(SubDrawerSurface)
                    .clickable { expandStack = expandStack.dropLast(1) }
                    .padding(horizontal = Sp.x10, vertical = Sp.x6),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x6),
            ) {
                Icon(LpIcons.back, "返回上一级", Modifier.size(14.dp), tint = SubDrawerFg)
                Text(
                    text = "返回上一级 · ${top.title}",
                    color = SubDrawerFg,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // 状态提示与结果列表
        when {
            searching -> {
                Text(statusText, color = SubDrawerFg2, style = Lp.type.meta)
            }
            filteredHits.isEmpty() -> {
                val emptyMsg = if (currentRawHits.isNotEmpty() && selectedLang != "all") {
                    "当前语种筛选下无结果（共有 ${currentRawHits.size} 条，可切回「全部」）"
                } else {
                    statusText
                }
                Text(emptyMsg, color = SubDrawerFg3, style = Lp.type.meta)
            }
            else -> {
                if (statusText.isNotBlank() && expandStack.isEmpty()) {
                    Text(
                        text = if (selectedLang == "all") statusText else "筛选后 ${filteredHits.size} / ${currentRawHits.size} 条",
                        color = SubDrawerFg3,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Sp.x6),
                ) {
                    items(filteredHits, key = { "${it.source}:${it.id}:${it.title}" }) { hit ->
                        OnlineSubtitleHitCard(
                            hit = hit,
                            busy = busyHitId == hit.id,
                            anyBusy = busyHitId != null,
                            supportsDualSub = supportsDualSub,
                            onPrimary = { performDownload(hit, asSecondary = false) },
                            onSecondary = { performDownload(hit, asSecondary = true) },
                            onExpand = { performExpand(hit) },
                            onOpenWeb = {
                                if (hit.webUrl.isNotBlank()) {
                                    runCatching {
                                        ctx.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(hit.webUrl))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }.onFailure { app.toast("无法打开网页", ToastKind.Error) }
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    // 统一验证弹窗（SubHD 公众号扫码 / Zimuku 图形验证码）
    activeChallenge?.let { ch ->
        OnlineSubChallengeDialog(
            initialChallenge = ch,
            onDismiss = {
                activeChallenge = null
                pendingAction = null
            },
            onVerified = { vr ->
                val action = pendingAction
                activeChallenge = null
                pendingAction = null
                scope.launch {
                    if (vr.localPath.isNotBlank() && action is PendingChallengeAction.Download) {
                        mountDownloadedFile(
                            localPath = vr.localPath,
                            title = vr.title.ifBlank { action.hit.displayHeading },
                            lang = vr.lang.ifBlank { action.hit.langLabel.ifBlank { action.hit.lang } },
                            source = action.hit.source,
                            asSecondary = action.asSecondary,
                        )
                    } else if (vr.retryReady) {
                        when (action) {
                            is PendingChallengeAction.Search -> performSearch(action.source)
                            is PendingChallengeAction.Expand -> performExpand(action.hit)
                            is PendingChallengeAction.Download -> performDownload(action.hit, action.asSecondary)
                            null -> app.toast("验证已通过", ToastKind.Ok)
                        }
                    } else {
                        app.toast(vr.message.ifBlank { "验证已通过" }, ToastKind.Ok)
                    }
                }
            },
        )
    }
}

@Composable
private fun OnlineSubtitleHitCard(
    hit: OnlineSubtitleHit,
    busy: Boolean,
    anyBusy: Boolean,
    supportsDualSub: Boolean,
    onPrimary: () -> Unit,
    onSecondary: () -> Unit,
    onExpand: () -> Unit,
    onOpenWeb: () -> Unit,
) {
    val cardShape = RoundedCornerShape(LpRadius.card)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(SubDrawerSurface)
            .border(Dim.hairline, Color.White.copy(alpha = 0.08f), cardShape)
            .padding(horizontal = Sp.x10, vertical = Sp.x8),
        verticalArrangement = Arrangement.spacedBy(Sp.x6),
    ) {
        Text(
            text = hit.displayHeading,
            color = SubDrawerFg,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (hit.summary.isNotBlank()) {
            Text(
                text = hit.summary,
                color = SubDrawerFg2,
                fontSize = 11.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Sp.x6, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hit.exactMatch) {
                Text(
                    text = "同版",
                    color = Lp.colors.ok,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(LpRadius.tag))
                        .background(Lp.colors.okDim)
                        .padding(horizontal = Sp.x6, vertical = 2.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            when (hit.action) {
                "expand" -> {
                    SubActionPill(
                        label = if (busy) "展开中…" else "展开",
                        primary = false,
                        enabled = !anyBusy,
                        onClick = onExpand,
                    )
                }
                "web" -> {
                    SubActionPill(
                        label = "网页",
                        primary = false,
                        enabled = hit.webUrl.isNotBlank(),
                        onClick = onOpenWeb,
                    )
                }
                else -> {
                    if (supportsDualSub) {
                        SubActionPill(
                            label = if (busy) "加载中…" else "副字幕",
                            primary = false,
                            enabled = !anyBusy,
                            onClick = onSecondary,
                        )
                        SubActionPill(
                            label = if (busy) "加载中…" else "主字幕",
                            primary = true,
                            enabled = !anyBusy,
                            onClick = onPrimary,
                        )
                    } else {
                        SubActionPill(
                            label = if (busy) "加载中…" else "加载",
                            primary = true,
                            enabled = !anyBusy,
                            onClick = onPrimary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SubFilterChip(
    label: String,
    selected: Boolean,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(LpRadius.pill)
    Box(
        modifier = Modifier
            .lpPressScale(interaction)
            .clip(shape)
            .background(if (selected) SubDrawerPillBg else SubDrawerSurface)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(
                horizontal = if (compact) Sp.x8 else Sp.x10,
                vertical = if (compact) 4.dp else 5.dp,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (selected) SubDrawerPillFg else SubDrawerFg2,
            fontSize = if (compact) 11.sp else 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
private fun SubActionPill(
    label: String,
    primary: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(LpRadius.pill)
    val bg = if (primary) SubDrawerPillBg else SubDrawerSurfaceHi
    val fg = if (primary) SubDrawerPillFg else SubDrawerFg
    Box(
        modifier = Modifier
            .alpha(if (enabled) 1f else 0.45f)
            .lpPressScale(interaction)
            .clip(shape)
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = Sp.x10, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = fg,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/**
 * 无中文字幕自动提示浮条：非阻塞轻量提示，用户点击「加载」或「关闭」。
 */
@Composable
internal fun OnlineSubSuggestBanner(
    hit: OnlineSubtitleHit,
    loading: Boolean,
    onLoad: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(LpRadius.pill)
    Row(
        modifier = modifier
            .lpGlass(shape = shape, alpha = 0.88f, border = true)
            .padding(start = Sp.x12, end = Sp.x8, top = Sp.x6, bottom = Sp.x6),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        Icon(LpIcons.sub, null, Modifier.size(16.dp), tint = SubDrawerFg)
        Column(Modifier.weight(1f, fill = false)) {
            Text(
                text = "找到匹配中文字幕",
                color = SubDrawerFg2,
                fontSize = 10.sp,
                maxLines = 1,
            )
            Text(
                text = hit.displayHeading,
                color = SubDrawerFg,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        SubActionPill(
            label = if (loading) "加载中…" else "加载",
            primary = true,
            enabled = !loading,
            onClick = onLoad,
        )
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(LpRadius.pill))
                .clickable(enabled = !loading, onClick = onDismiss),
            contentAlignment = Alignment.Center,
        ) {
            Icon(LpIcons.close, "关闭", Modifier.size(14.dp), tint = SubDrawerFg2)
        }
    }
}
