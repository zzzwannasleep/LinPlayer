package xyz.linplayer.app.tv

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.MarqueeAnimationMode
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.exoplayer.ExoPlayer
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.ProgressBar
import xyz.linplayer.app.tv.kit.ProgressLine
import xyz.linplayer.app.tv.kit.ProvideRowKeyline
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.Version
import xyz.linplayer.app.ui.pages.fmtTime
import xyz.linplayer.app.ui.pages.langCn
import xyz.linplayer.app.ui.player.DanmakuStyle
import xyz.linplayer.app.ui.player.exoCurrent
import xyz.linplayer.app.ui.player.exoTracks
import xyz.linplayer.app.ui.theme.LpIcons
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val DeckBarW = 864.dp
private val DeckGlass = Color(0xCC141418)
private val DeckGlassFocused = Color(0xEB222228)

private fun deckViewportHeight(deck: PlayerDeck?): androidx.compose.ui.unit.Dp = when (deck) {
    PlayerDeck.MISC -> 68.dp
    PlayerDeck.SEASONS -> 144.dp
    PlayerDeck.VERSIONS -> 148.dp
    PlayerDeck.EPISODES -> 158.dp
    else -> 68.dp
}

private fun deckSpeedText(s: String) = s.takeIf { it.isNotBlank() && !it.startsWith("0 ") }

@Composable
private fun rememberClockText(): String {
    var text by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        while (true) {
            text = fmt.format(Date())
            delay(15_000)
        }
    }
    return text
}

private fun endTimeLabel(remainingSecs: Double, speed: Double): String? {
    if (remainingSecs <= 10.0) return null
    val realMs = ((remainingSecs / speed.coerceAtLeast(0.25)) * 1000.0).toLong()
    val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    return "预计 ${fmt.format(Date(System.currentTimeMillis() + realMs))} 结束"
}

/**
 * TV 播放页无界分层 OSD：
 * - 遥控器 ↓ 第 1 下：仅滑出极简无界标题 + 进度条（无移动端按钮堆砌）
 * - 遥控器 ↓ 第 2 下：进度条轻盈上移，下方滑出「版本选择栏」
 * - 遥控器 ↓ 第 3 下：滑出「集选择栏」
 * - 遥控器 ↓ 第 4 下：滑出「季度栏」
 * - 遥控器 ↓ 第 5 下：滑出「杂项栏」（字幕 / 音轨 / 倍速 / 弹幕 / 画面比例 / 章节 / 画面增强 / 线路 / 跳过 / 内核 / 信息）
 * - 遥控器 ↑：逐级收拢回上一层直至隐藏
 */
@Composable
internal fun BoxScope.PlayerOsd(
    visible: Boolean,
    ui: PlayerUi,
    target: TvRoute.Player,
    engine: String,
    exo: ExoPlayer?,
    pluginPanels: List<xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo>,
    onPickVersion: (Version) -> Unit,
    onPickEpisode: (Item) -> Unit,
    onPickSeason: (Season) -> Unit,
    onPanel: (String) -> Unit,
    onToggleSkipIntro: () -> Unit,
    onToggleSkipOutro: () -> Unit,
    onSwitchEngine: () -> Unit,
    onTogglePause: () -> Unit,
    onSkip: () -> Unit,
) {
    val decks = ui.decks()
    val safeIdx = ui.safeDeckIndex
    val activeDeck = decks.getOrNull(safeIdx)
    val drawerOpen = safeIdx >= 1

    val drawerViewportH by animateDpAsState(
        targetValue = deckViewportHeight(activeDeck),
        animationSpec = spring(dampingRatio = 0.88f, stiffness = Spring.StiffnessMedium),
        label = "osdDrawerViewportH",
    )
    val bottomScrimH by animateDpAsState(
        targetValue = when {
            !drawerOpen -> 196.dp
            activeDeck == PlayerDeck.MISC -> 244.dp
            else -> 336.dp
        },
        animationSpec = spring(dampingRatio = 0.88f, stiffness = Spring.StiffnessMediumLow),
        label = "osdBottomScrimH",
    )
    val progressAlpha by animateFloatAsState(
        targetValue = if (drawerOpen) 0.84f else 1f,
        animationSpec = tween(220),
        label = "osdProgressAlpha",
    )

    AnimatedVisibility(
        visible = visible,
        modifier = Modifier.fillMaxSize(),
        enter = fadeIn(tween(200, easing = FastOutSlowInEasing)),
        exit = fadeOut(tween(180, easing = FastOutSlowInEasing)),
    ) {
        Box(Modifier.fillMaxSize()) {
            // 顶部柔光暗角：无硬边框、无灰盒子，文字直接悬浮在画面上
            Box(
                Modifier.align(Alignment.TopCenter).fillMaxWidth().height(128.dp).background(
                    Brush.verticalGradient(
                        0f to Color(0xC2000000),
                        0.55f to Color(0x52000000),
                        1f to Color.Transparent,
                    )
                )
            )
            // 底部呼吸暗角：展开抽屉时平滑加深、增高，收起时还原通透观影视野
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(bottomScrimH).background(
                    Brush.verticalGradient(
                        0f to Color.Transparent,
                        0.22f to Color(if (drawerOpen) 0x9E000000 else 0x5E000000),
                        0.60f to Color(if (drawerOpen) 0xE0000000 else 0xC4000000),
                        1f to Color(if (drawerOpen) 0xF7000000 else 0xEB000000),
                    )
                )
            )

            // 顶部浮动信息：左标题与规格芯片，右实时时钟 / 跳过片头
            PlayerTopHeader(ui, exo, onSkip)

            // 底部主体：进度条 + 层栈导航条 + 逐级滑动抽屉
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(bottom = if (drawerOpen) 16.dp else TvDim.safeV),
            ) {
                // 进度条区域
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = TvDim.safeH)
                        .alpha(progressAlpha),
                ) {
                    ProgressMetaRow(ui = ui, focused = !drawerOpen && !ui.skipFocused, onTogglePause = onTogglePause)
                    Spacer(Modifier.height(6.dp))
                    DeckSeekBar(ui = ui, focused = !drawerOpen && !ui.skipFocused)
                }

                Spacer(Modifier.height(if (drawerOpen) 8.dp else 12.dp))

                // 层栈指示条：未展开时轻声提示 ↓ 版本 · 选集 · 季度 · 杂项；展开后高亮当前层
                DeckIndicatorStrip(
                    decks = decks,
                    activeIndex = safeIdx,
                    ui = ui,
                    target = target,
                )

                // 逐级抽屉视口：按当前层自适应高度，杂项栏超薄不遮画面
                AnimatedVisibility(
                    visible = drawerOpen,
                    enter = expandVertically(
                        expandFrom = Alignment.Bottom,
                        animationSpec = spring(dampingRatio = 0.88f, stiffness = 360f),
                    ) + fadeIn(tween(200)),
                    exit = shrinkVertically(
                        shrinkTowards = Alignment.Bottom,
                        animationSpec = tween(180, easing = FastOutSlowInEasing),
                    ) + fadeOut(tween(140)),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(drawerViewportH),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        val deckKey = activeDeck?.takeIf { it != PlayerDeck.PROGRESS } ?: PlayerDeck.MISC
                        AnimatedContent(
                            targetState = deckKey,
                            transitionSpec = {
                                val dir = if (ui.lastDeckDir >= 0) 1 else -1
                                (slideInVertically(
                                    animationSpec = spring(dampingRatio = 0.88f, stiffness = 380f),
                                    initialOffsetY = { (it * 0.42f * dir).toInt() },
                                ) + fadeIn(tween(200))) togetherWith (slideOutVertically(
                                    animationSpec = tween(170, easing = FastOutSlowInEasing),
                                    targetOffsetY = { (-it * 0.28f * dir).toInt() },
                                ) + fadeOut(tween(140)))
                            },
                            label = "playerDeckContent",
                        ) { deck ->
                            when (deck) {
                                PlayerDeck.VERSIONS -> VersionDeckShelf(ui, onPickVersion)
                                PlayerDeck.EPISODES -> EpisodeDeckShelf(ui, target, onPickEpisode)
                                PlayerDeck.SEASONS -> SeasonDeckShelf(ui, onPickSeason)
                                PlayerDeck.MISC -> MiscDeckShelf(
                                    ui = ui,
                                    target = target,
                                    engine = engine,
                                    exo = exo,
                                    pluginPanels = pluginPanels,
                                    onPanel = onPanel,
                                    onToggleSkipIntro = onToggleSkipIntro,
                                    onToggleSkipOutro = onToggleSkipOutro,
                                    onSwitchEngine = onSwitchEngine,
                                )
                                PlayerDeck.PROGRESS -> Unit
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoxScope.PlayerTopHeader(ui: PlayerUi, exo: ExoPlayer?, onSkip: () -> Unit) {
    val t = tvType
    val clock = rememberClockText()
    @Suppress("UNUSED_EXPRESSION") ui.exoTrackTick
    val titleShadow = Shadow(color = Color(0xB3000000), offset = Offset(0f, 2f), blurRadius = 8f)
    Row(
        Modifier
            .align(Alignment.TopStart)
            .fillMaxWidth()
            .padding(start = TvDim.safeH, end = TvDim.safeH, top = TvDim.safeV),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f).padding(end = TvSp.x24)) {
            Text(
                text = ui.title,
                style = TextStyle(
                    color = TvC.fg,
                    fontSize = 20.sp,
                    fontWeight = TvW.semi,
                    shadow = titleShadow,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            val sub = activeSubName(ui, exo)
            val dmCount = if (DanmakuStyle.enabled.value) DanmakuStyle.layout.value?.items?.size ?: 0 else 0
            val net = deckSpeedText(ui.netSpeed)
            Row(
                horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ui.spec.takeIf { it.isNotBlank() }?.let { HeaderPill(it, TvC.fg, Color(0x88000000)) }
                sub?.let { HeaderPill("字幕 · $it", Color(0xE6FFFFFF), Color(0x7A000000)) }
                if (dmCount > 0) HeaderPill("弹幕 · $dmCount", TvC.acc, Color(0x88141418))
                if (ui.speed != 1.0) HeaderPill("${ui.speed}x", TvC.acc, Color(0x991C1608))
                net?.let {
                    Text(
                        text = it,
                        style = TextStyle(
                            color = Color(0xE0FFFFFF),
                            fontSize = t.meta,
                            fontFamily = FontFamily.Monospace,
                            shadow = titleShadow,
                        ),
                    )
                }
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ui.skipWhat?.let { what ->
                TvButton(
                    label = if (what == "intro") "跳过片头" else "跳过片尾",
                    icon = LpIcons.skipNext,
                    modifier = Modifier
                        .memo("osd.skip")
                        .onFocusChanged { ui.skipFocused = it.isFocused },
                    onClick = onSkip,
                )
            }
            if (clock.isNotEmpty()) {
                Text(
                    text = clock,
                    style = TextStyle(
                        color = Color(0xD9FFFFFF),
                        fontSize = 16.sp,
                        fontWeight = TvW.medium,
                        fontFamily = FontFamily.Monospace,
                        shadow = titleShadow,
                    ),
                )
            }
        }
    }
}

@Composable
private fun HeaderPill(text: String, fg: Color, bg: Color) {
    Box(
        Modifier
            .clip(TvR.sm)
            .background(bg)
            .border(0.8.dp, Color(0x2BFFFFFF), TvR.sm)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(text, color = fg, fontSize = 11.sp, fontWeight = TvW.medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ProgressMetaRow(ui: PlayerUi, focused: Boolean, onTogglePause: () -> Unit) {
    val t = tvType
    val softShadow = Shadow(color = Color(0xCC000000), offset = Offset(0f, 1.5f), blurRadius = 6f)
    val displayPos = ui.preview ?: ui.position
    val remaining = (ui.duration - displayPos).coerceAtLeast(0.0)
    val endAt = remember(remaining.toInt() / 30, ui.speed) {
        if (ui.duration > 0) endTimeLabel(remaining, ui.speed) else null
    }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
        ) {
            val clickSrc = remember { MutableInteractionSource() }
            Box(
                Modifier
                    .size(26.dp)
                    .clip(TvR.pill)
                    .background(if (ui.paused) TvC.focus else Color(0x52000000))
                    .border(0.8.dp, if (ui.paused) Color.Transparent else Color(0x38FFFFFF), TvR.pill)
                    .clickable(interactionSource = clickSrc, indication = null, onClick = onTogglePause),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = if (ui.paused) LpIcons.play else LpIcons.pause,
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = if (ui.paused) TvC.onFocus else TvC.fg,
                )
            }
            Text(
                text = fmtTime(displayPos),
                style = TextStyle(color = TvC.fg, fontSize = t.body, fontWeight = TvW.semi, fontFamily = FontFamily.Monospace, shadow = softShadow),
                maxLines = 1,
            )
            when {
                ui.preview != null -> Text("松手跳转 · 确认立即跳转", style = TextStyle(color = TvC.acc, fontSize = t.meta, shadow = softShadow), maxLines = 1)
                ui.paused -> Text("已暂停 · 空格/确认继续", style = TextStyle(color = TvC.acc, fontSize = t.meta, fontWeight = TvW.semi, shadow = softShadow), maxLines = 1)
                ui.buffering -> Text("缓冲中…", style = TextStyle(color = TvC.fg2, fontSize = t.meta, shadow = softShadow), maxLines = 1)
                focused -> Text("确认/空格 暂停 · ← → 快进退", style = TextStyle(color = Color(0xB8FFFFFF), fontSize = t.meta, shadow = softShadow), maxLines = 1)
            }
        }
        Spacer(Modifier.weight(1f))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
        ) {
            if (ui.duration > 0) {
                endAt?.let { Text(it, style = TextStyle(color = Color(0xB8FFFFFF), fontSize = t.meta, shadow = softShadow), maxLines = 1) }
                Text("-${fmtTime(remaining)}", style = TextStyle(color = Color(0xE0FFFFFF), fontSize = t.body, fontFamily = FontFamily.Monospace, shadow = softShadow), maxLines = 1)
                Text("/", style = TextStyle(color = Color(0x99FFFFFF), fontSize = t.meta, fontFamily = FontFamily.Monospace, shadow = softShadow), maxLines = 1)
                Text(fmtTime(ui.duration), style = TextStyle(color = Color(0xB8FFFFFF), fontSize = t.meta, fontFamily = FontFamily.Monospace, shadow = softShadow), maxLines = 1)
            }
        }
    }
}

@Composable
private fun DeckSeekBar(ui: PlayerUi, focused: Boolean) {
    val d = ui.duration
    fun frac(v: Double) = if (d > 0) (v / d).toFloat().coerceIn(0f, 1f) else 0f
    Box(
        Modifier
            .memo("osd.bar")
            .focusable(),
    ) {
        val bmp = ui.thumb
        ProgressBar(
            played = frac(ui.position),
            buffered = frac(maxOf(ui.buffered, ui.position)),
            focused = focused,
            width = DeckBarW,
            chapters = ui.chapters.map { frac(it.first) }.filter { it in 0.001f..0.999f },
            intro = ui.intro?.let { frac(it.start)..frac(it.endInclusive) },
            heat = ui.heat,
            preview = ui.preview?.let(::frac),
            previewLabel = ui.preview?.let(::fmtTime) ?: "",
            previewThumb = bmp?.let { b -> { Image(b, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } },
        )
    }
}

@Composable
private fun DeckIndicatorStrip(
    decks: List<PlayerDeck>,
    activeIndex: Int,
    ui: PlayerUi,
    target: TvRoute.Player,
) {
    val drawers = decks.drop(1)
    if (drawers.isEmpty()) return
    val drawerOpen = activeIndex >= 1
    val activeDeck = decks.getOrNull(activeIndex)
    val prevDeck = decks.getOrNull(activeIndex - 1)
    val nextDeck = decks.getOrNull(activeIndex + 1)

    val stripShadow = Shadow(color = Color(0xCC000000), offset = Offset(0f, 1.5f), blurRadius = 6f)
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = TvDim.safeH),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!drawerOpen) {
            Icon(
                imageVector = LpIcons.chevD,
                contentDescription = null,
                modifier = Modifier.size(14.dp),
                tint = TvC.acc,
            )
            Spacer(Modifier.width(6.dp))
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(if (drawerOpen) TvSp.x20 else TvSp.x12),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            drawers.forEachIndexed { i, deck ->
                val isCurrent = activeIndex == i + 1
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = deck.label,
                        style = TextStyle(
                            color = when {
                                isCurrent -> TvC.fg
                                drawerOpen -> Color(0x99FFFFFF)
                                else -> Color(0xC8FFFFFF)
                            },
                            fontSize = if (isCurrent) 14.sp else 12.sp,
                            fontWeight = if (isCurrent) TvW.semi else TvW.medium,
                            shadow = stripShadow,
                        ),
                        maxLines = 1,
                    )
                    Spacer(Modifier.height(4.dp))
                    Box(
                        Modifier
                            .size(width = if (isCurrent) 20.dp else 0.dp, height = 2.5.dp)
                            .clip(TvR.pill)
                            .background(if (isCurrent) TvC.acc else Color.Transparent)
                    )
                }
            }
        }
        Spacer(Modifier.weight(1f))
        val hint = when {
            !drawerOpen -> "按 ↓ 展开 ${drawers.first().label}"
            activeDeck == PlayerDeck.EPISODES -> {
                val sName = ui.seasons.firstOrNull { it.id == ui.browseSeasonId }?.name
                val count = ui.browseEpisodes.size
                listOfNotNull(
                    sName,
                    if (count > 0) "共 $count 集" else null,
                    nextDeck?.let { "↓ ${it.label}" },
                ).joinToString(" · ")
            }
            activeDeck == PlayerDeck.VERSIONS -> {
                listOfNotNull(
                    "共 ${ui.versions.size} 个版本",
                    nextDeck?.let { "↓ ${it.label}" },
                ).joinToString(" · ")
            }
            activeDeck == PlayerDeck.SEASONS -> {
                listOfNotNull(
                    "共 ${ui.seasons.size} 季",
                    nextDeck?.let { "↓ ${it.label}" },
                ).joinToString(" · ")
            }
            else -> {
                val upHint = prevDeck?.let { "↑ ${it.label}" } ?: "↑ 进度条"
                "← → 选择 · $upHint"
            }
        }
        Text(
            text = hint,
            style = TextStyle(color = Color(0xB3FFFFFF), fontSize = tvType.meta, shadow = stripShadow),
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------- 抽屉 1：版本选择栏

@Composable
private fun VersionDeckShelf(ui: PlayerUi, onPick: (Version) -> Unit) {
    val versions = ui.versions
    val listState = rememberLazyListState()
    val curIdx = remember(versions, ui.mediaSourceId) {
        versions.indexOfFirst { it.id == ui.mediaSourceId }.coerceAtLeast(0)
    }
    LaunchedEffect(curIdx, versions.size) {
        if (versions.isNotEmpty()) listState.scrollToItem(curIdx)
    }
    ProvideRowKeyline(TvDim.safeH) {
        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = TvDim.safeH, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            itemsIndexed(versions, key = { _, v -> v.id }) { idx, v ->
                val isCurrent = v.id == ui.mediaSourceId || (ui.mediaSourceId == null && idx == 0)
                val focusKey = if (isCurrent) "deck.ver.cur" else "deck.ver.$idx"
                VersionDeckCard(
                    v = v,
                    current = isCurrent,
                    modifier = Modifier.memo(focusKey),
                    onClick = { onPick(v) },
                )
            }
        }
    }
}

@Composable
private fun VersionDeckCard(
    v: Version,
    current: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val t = tvType
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val res = remember(v) { resLabel(v) }
    val spec = remember(v) { specLabel(v) }
    val tracks = remember(v) { tracksLabel(v) }

    Surface(
        onClick = onClick,
        modifier = modifier.size(252.dp, 134.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.lg),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f, pressedScale = 0.98f),
        border = ClickableSurfaceDefaults.border(
            border = if (current) Border(BorderStroke(1.5.dp, TvC.acc.copy(alpha = 0.85f)), shape = TvR.lg)
            else Border(BorderStroke(1.dp, TvC.line), shape = TvR.lg),
            focusedBorder = Border(BorderStroke(2.dp, TvC.focus), inset = 2.dp, shape = TvR.lg),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = DeckGlass,
            contentColor = TvC.fg,
            focusedContainerColor = DeckGlassFocused,
            focusedContentColor = TvC.fg,
        ),
        interactionSource = src,
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = res,
                    color = TvC.fg,
                    fontSize = 18.sp,
                    fontWeight = TvW.bold,
                    maxLines = 1,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (current) {
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier
                            .clip(TvR.pill)
                            .background(TvC.acc)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("当前版本", color = TvC.onAcc, fontSize = 10.sp, fontWeight = TvW.bold, maxLines = 1)
                    }
                }
            }
            if (focused) {
                Text(
                    text = v.name,
                    modifier = Modifier.basicMarquee(Int.MAX_VALUE, MarqueeAnimationMode.Immediately, repeatDelayMillis = 1200, velocity = 34.dp),
                    color = TvC.fg,
                    fontSize = t.body,
                    fontWeight = TvW.medium,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            } else {
                TvText(v.name, t.body, TvC.fg2, weight = TvW.medium)
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (spec.isNotBlank()) TvText(spec, t.meta, TvC.fg2, mono = true)
                if (tracks.isNotBlank()) TvText(tracks, t.meta, TvC.fg3)
            }
        }
    }
}

// ---------------------------------------------------------------- 抽屉 2：集选择栏

@Composable
private fun EpisodeDeckShelf(ui: PlayerUi, target: TvRoute.Player, onPick: (Item) -> Unit) {
    val eps = ui.browseEpisodes
    val listState = rememberLazyListState()
    val curIdx = remember(eps, target.itemId) {
        eps.indexOfFirst { it.id == target.itemId }.coerceAtLeast(0)
    }
    LaunchedEffect(ui.browseSeasonId, curIdx, eps.size) {
        if (eps.isNotEmpty()) listState.scrollToItem(curIdx)
    }
    if (eps.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(horizontal = TvDim.safeH), contentAlignment = Alignment.CenterStart) {
            TvText("正在加载剧集列表…", tvType.body, TvC.fg3)
        }
        return
    }
    ProvideRowKeyline(TvDim.safeH) {
        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = TvDim.safeH, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            itemsIndexed(eps, key = { _, ep -> ep.id }) { idx, ep ->
                val isCurrent = ep.id == target.itemId
                val focusKey = if (isCurrent) "deck.ep.cur" else "deck.ep.$idx"
                EpisodeDeckCard(
                    ep = ep,
                    current = isCurrent,
                    modifier = Modifier.memo(focusKey),
                    onClick = { onPick(ep) },
                )
            }
        }
    }
}

@Composable
private fun EpisodeDeckCard(
    ep: Item,
    current: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val app = LocalApp.current
    val t = tvType
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val epTag = ep.episodeNo?.let { "E%02d".format(it) } ?: "集"
    val mins = if (ep.runtimeSecs > 0) "${(ep.runtimeSecs / 60).toInt()}分" else null

    Column(Modifier.width(196.dp)) {
        Surface(
            onClick = onClick,
            modifier = modifier.size(196.dp, 110.dp),
            shape = ClickableSurfaceDefaults.shape(TvR.md),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.06f, pressedScale = 0.98f),
            border = ClickableSurfaceDefaults.border(
                border = if (current) Border(BorderStroke(1.5.dp, TvC.acc), shape = TvR.md)
                else Border(BorderStroke(1.dp, TvC.line), shape = TvR.md),
                focusedBorder = Border(BorderStroke(2.dp, TvC.focus), inset = 2.dp, shape = TvR.md),
            ),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = TvC.surface1,
                focusedContainerColor = TvC.surface1,
            ),
            interactionSource = src,
        ) {
            Box(Modifier.fillMaxSize()) {
                TvImage(app.itemImageUrl(ep, "Primary", 320))
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(48.dp)
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xD6000000))))
                )
                if (current) {
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .clip(TvR.pill)
                            .background(TvC.acc)
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("播放中", color = TvC.onAcc, fontSize = 10.sp, fontWeight = TvW.bold, maxLines = 1)
                    }
                } else if (ep.played) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .size(20.dp)
                            .clip(TvR.pill)
                            .background(Color(0xB3000000)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(LpIcons.check, null, Modifier.size(12.dp), tint = TvC.ok)
                    }
                }
                Row(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(epTag, color = TvC.fg, fontSize = 12.sp, fontWeight = TvW.bold, maxLines = 1)
                    Spacer(Modifier.weight(1f))
                    mins?.let { Text(it, color = TvC.fg2, fontSize = 11.sp, maxLines = 1) }
                }
                if (ep.progress > 0f && !ep.played) {
                    ProgressLine(ep.progress, Modifier.align(Alignment.BottomCenter))
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        val label = ep.name.ifBlank { epTag }
        if (focused) {
            Text(
                text = label,
                modifier = Modifier.basicMarquee(Int.MAX_VALUE, MarqueeAnimationMode.Immediately, repeatDelayMillis = 1200, velocity = 34.dp),
                color = TvC.fg,
                fontSize = t.body,
                fontWeight = TvW.semi,
                maxLines = 1,
                overflow = TextOverflow.Clip,
            )
        } else {
            TvText(label, t.body, if (current) TvC.acc else TvC.fg2, weight = if (current) TvW.semi else TvW.medium)
        }
    }
}

// ---------------------------------------------------------------- 抽屉 3：季度栏

@Composable
private fun SeasonDeckShelf(ui: PlayerUi, onPick: (Season) -> Unit) {
    val seasons = ui.seasons
    val listState = rememberLazyListState()
    val curIdx = remember(seasons, ui.browseSeasonId, ui.seasonId) {
        val targetId = ui.browseSeasonId ?: ui.seasonId
        seasons.indexOfFirst { it.id == targetId }.coerceAtLeast(0)
    }
    LaunchedEffect(curIdx, seasons.size) {
        if (seasons.isNotEmpty()) listState.scrollToItem(curIdx)
    }
    ProvideRowKeyline(TvDim.safeH) {
        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = TvDim.safeH, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            itemsIndexed(seasons, key = { _, s -> s.id }) { idx, s ->
                val isPlaying = s.id == ui.seasonId
                val isBrowsing = s.id == (ui.browseSeasonId ?: ui.seasonId)
                val focusKey = if (isBrowsing) "deck.season.cur" else "deck.season.$idx"
                SeasonDeckCard(
                    season = s,
                    playing = isPlaying,
                    browsing = isBrowsing,
                    modifier = Modifier.memo(focusKey),
                    onClick = { onPick(s) },
                )
            }
        }
    }
}

@Composable
private fun SeasonDeckCard(
    season: Season,
    playing: Boolean,
    browsing: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val app = LocalApp.current
    val t = tvType
    Surface(
        onClick = onClick,
        modifier = modifier.size(218.dp, 126.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.lg),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f, pressedScale = 0.98f),
        border = ClickableSurfaceDefaults.border(
            border = when {
                playing -> Border(BorderStroke(1.5.dp, TvC.acc.copy(alpha = 0.9f)), shape = TvR.lg)
                browsing -> Border(BorderStroke(1.5.dp, TvC.fg2.copy(alpha = 0.7f)), shape = TvR.lg)
                else -> Border(BorderStroke(1.dp, TvC.line), shape = TvR.lg)
            },
            focusedBorder = Border(BorderStroke(2.dp, TvC.focus), inset = 2.dp, shape = TvR.lg),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = DeckGlass,
            contentColor = TvC.fg,
            focusedContainerColor = DeckGlassFocused,
            focusedContentColor = TvC.fg,
        ),
    ) {
        Row(
            Modifier.fillMaxSize().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(68.dp, 102.dp).clip(TvR.sm)) {
                TvImage(season.posterUrl?.let { app.proxiedImage(it, 180) } ?: app.imageUrl(season.id, "Primary", 180))
            }
            Spacer(Modifier.width(12.dp))
            Column(
                Modifier.fillMaxHeight().weight(1f),
                verticalArrangement = Arrangement.Center,
            ) {
                when {
                    playing -> Box(
                        Modifier.clip(TvR.pill).background(TvC.acc).padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("播放中", color = TvC.onAcc, fontSize = 10.sp, fontWeight = TvW.bold, maxLines = 1)
                    }
                    browsing -> Box(
                        Modifier.clip(TvR.pill).background(Color(0x33FFFFFF)).padding(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text("查看中", color = TvC.fg, fontSize = 10.sp, fontWeight = TvW.semi, maxLines = 1)
                    }
                }
                if (playing || browsing) Spacer(Modifier.height(6.dp))
                TvText(
                    text = season.name.ifBlank { "第 ${season.index ?: 1} 季" },
                    size = 15.sp,
                    color = TvC.fg,
                    weight = TvW.semi,
                    maxLines = 2,
                )
                Spacer(Modifier.height(4.dp))
                val meta = buildString {
                    if (season.childCount > 0) append("共 ${season.childCount} 集")
                    if (season.unplayed > 0) {
                        if (isNotEmpty()) append(" · ")
                        append("剩 ${season.unplayed} 集")
                    } else if (season.childCount > 0) {
                        append(" · 已看完")
                    }
                }
                if (meta.isNotEmpty()) TvText(meta, t.meta, TvC.fg2)
            }
        }
    }
}

// ---------------------------------------------------------------- 抽屉 4：杂项栏

private data class MiscTile(
    val id: String,
    val label: String,
    val value: String,
    val icon: ImageVector,
    val active: Boolean = false,
    val onClick: () -> Unit,
)

private fun activeSubName(ui: PlayerUi, exo: ExoPlayer?): String? {
    if (exo != null) {
        val cur = exoCurrent(exo, "subtitle")
        return exoTracks(exo, "subtitle").firstOrNull { it.first == cur }?.third?.takeIf { it != "关闭" }
    }
    return ui.tracks.firstOrNull { it.str("kind") == "sub" && it.bool("selected") }
        ?.let { it.str("title")?.takeIf { s -> s.isNotBlank() } ?: langCn(it.str("lang")) }
}

private fun activeAudioName(ui: PlayerUi, exo: ExoPlayer?): String? {
    if (exo != null) {
        val cur = exoCurrent(exo, "audio")
        return exoTracks(exo, "audio").firstOrNull { it.first == cur }?.third
    }
    return ui.tracks.firstOrNull { it.str("kind") == "audio" && it.bool("selected") }
        ?.let { it.str("title")?.takeIf { s -> s.isNotBlank() } ?: langCn(it.str("lang")) }
}

@Composable
private fun MiscDeckShelf(
    ui: PlayerUi,
    target: TvRoute.Player,
    engine: String,
    exo: ExoPlayer?,
    pluginPanels: List<xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo>,
    onPanel: (String) -> Unit,
    onToggleSkipIntro: () -> Unit,
    onToggleSkipOutro: () -> Unit,
    onSwitchEngine: () -> Unit,
) {
    val local = target.localEntry || target.download
    @Suppress("UNUSED_EXPRESSION") ui.exoTrackTick
    val subName = activeSubName(ui, exo)
    val audioName = activeAudioName(ui, exo)
    val dmOn = DanmakuStyle.enabled.value
    val dmCount = DanmakuStyle.layout.value?.items?.size ?: 0
    val dmValue = when {
        !dmOn -> "已关闭"
        dmCount > 0 -> "$dmCount 条"
        else -> "已开启"
    }

    val tiles = buildList {
        add(MiscTile("sub", "字幕", subName ?: "关闭", LpIcons.sub, active = subName != null) { onPanel("sub") })
        add(MiscTile("audio", "音轨", audioName ?: "默认", LpIcons.audio) { onPanel("audio") })
        add(MiscTile("speed", "倍速", "${ui.speed}x", LpIcons.forward, active = ui.speed != 1.0) { onPanel("speed") })
        if (!local) {
            add(MiscTile("danmaku", "弹幕", dmValue, LpIcons.danmaku, active = dmOn) { onPanel("danmaku") })
        }
        add(MiscTile("ratio", "画面比例", ui.fit.label, LpIcons.aspect, active = ui.fit != xyz.linplayer.app.ui.player.VideoFit.Source) { onPanel("ratio") })
        if (ui.chapters.isNotEmpty()) {
            add(MiscTile("chapter", "章节", "共 ${ui.chapters.size} 节", LpIcons.chapter) { onPanel("chapter") })
        }
        if (exo == null) {
            val s = ui.shaderName?.takeIf { it.isNotBlank() && it != "关闭" }
            add(MiscTile("shader", "画面增强", s ?: "关闭", LpIcons.sparkle, active = s != null) { onPanel("shader") })
        }
        if (!local) {
            add(MiscTile("line", "线路", ui.lineName ?: "默认线路", LpIcons.line) { onPanel("line") })
        }
        ui.skipIntroPref?.let { on ->
            add(MiscTile("skipIntro", "跳过片头", if (on) "自动跳过" else "关闭", LpIcons.skipNext, active = on, onClick = onToggleSkipIntro))
        }
        ui.skipOutroPref?.let { on ->
            add(MiscTile("skipOutro", "跳过片尾", if (on) "自动跳过" else "关闭", LpIcons.skipNext, active = on, onClick = onToggleSkipOutro))
        }
        if (!local) {
            add(MiscTile("engine", "播放内核", if (engine == "exo") "ExoPlayer" else "mpv", LpIcons.refresh, onClick = onSwitchEngine))
        }
        add(MiscTile("info", "播放信息", "参数 / 编码", LpIcons.info) { onPanel("info") })
        pluginPanels.forEach { p ->
            val kind = xyz.linplayer.app.ui.plugin.pluginPanelKind(p)
            add(
                MiscTile(
                    id = "plugin.${p.pluginId}/${p.target}",
                    label = p.title.ifBlank { p.target },
                    value = "插件",
                    icon = xyz.linplayer.app.ui.plugin.iconByName(p.icon) ?: LpIcons.plugin,
                ) { onPanel(kind) }
            )
        }
    }

    ProvideRowKeyline(TvDim.safeH) {
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = TvDim.safeH, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            itemsIndexed(tiles, key = { _, tile -> tile.id }) { idx, tile ->
                val focusKey = if (idx == 0) "deck.misc.0" else "deck.misc.${tile.id}"
                MiscDeckCard(
                    tile = tile,
                    modifier = Modifier.memo(focusKey),
                )
            }
        }
    }
}

@Composable
private fun MiscDeckCard(tile: MiscTile, modifier: Modifier = Modifier) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    Surface(
        onClick = tile.onClick,
        modifier = modifier.height(48.dp).widthIn(min = 136.dp, max = 216.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.pill),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f, pressedScale = 0.97f),
        border = ClickableSurfaceDefaults.border(
            border = if (tile.active) Border(BorderStroke(1.dp, TvC.acc.copy(alpha = 0.65f)), shape = TvR.pill)
            else Border(BorderStroke(1.dp, TvC.line), shape = TvR.pill),
            focusedBorder = Border(BorderStroke(1.5.dp, TvC.focus), shape = TvR.pill),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = DeckGlass,
            contentColor = TvC.fg,
            focusedContainerColor = TvC.focus,
            focusedContentColor = TvC.onFocus,
        ),
        interactionSource = src,
    ) {
        Row(
            Modifier.fillMaxHeight().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = tile.icon,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = if (focused) TvC.onFocus else if (tile.active) TvC.acc else TvC.fg,
            )
            Column(verticalArrangement = Arrangement.Center) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = tile.label,
                        color = if (focused) TvC.onFocus else TvC.fg,
                        fontSize = 13.sp,
                        fontWeight = TvW.semi,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (tile.active) {
                        Box(
                            Modifier
                                .size(5.dp)
                                .clip(TvR.pill)
                                .background(if (focused) TvC.onFocus else TvC.acc)
                        )
                    }
                }
                Text(
                    text = tile.value,
                    color = when {
                        focused -> Color(0xFF48484A)
                        tile.active -> TvC.acc
                        else -> TvC.fg2
                    },
                    fontSize = 10.5.sp,
                    fontWeight = TvW.medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
