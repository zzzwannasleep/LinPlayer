package xyz.linplayer.app.ui.player

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.pages.fmtTime
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale
import kotlin.math.abs

/* ── OSD ──────────────────────────────────────────────────────────────────── */

private val TopVeil = Brush.verticalGradient(
    listOf(Color.Black.copy(alpha = .66f), Color.Transparent),
)
private val BottomVeil = Brush.verticalGradient(
    listOf(Color.Transparent, Color.Black.copy(alpha = .78f)),
)

@Composable
internal fun Osd(
    portrait: Boolean,
    netSpeed: String,
    clockTime: String,
    title: String,
    position: Double,
    bufferedPosition: Double,
    duration: Double,
    paused: Boolean,
    speed: Double,
    speedMenuOpen: Boolean,
    hasEpisodes: Boolean,
    hasPrevEpisode: Boolean,
    hasNextEpisode: Boolean,
    supportsEnhance: Boolean,
    danmakuEnabled: Boolean,
    heat: List<Float>,
    introRange: SkipRange?,
    outroRange: SkipRange?,
    chapterMarkers: List<Double>,
    pluginPanels: List<xyz.linplayer.app.ui.plugin.PlayerSurfaceInfo>,
    wpConnected: Boolean,
    wpMemberCount: Int,
    wpBusy: Boolean,
    onBack: () -> Unit,
    onToggle: () -> Unit,
    onPrevEpisode: () -> Unit,
    onNextEpisode: () -> Unit,
    onScrubPreview: (Double?) -> Unit,
    onSeek: (Double) -> Unit,
    onToggleSpeedMenu: () -> Unit,
    onSpeed: (Double) -> Unit,
    onLock: () -> Unit,
    onShot: () -> Unit,
    onPanel: (String) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        // 顶栏：异形屏横向避让，时间严格贴顶且以整个屏幕正中居中；左返回+标题；右1行快捷按钮+2行网速
        Box(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .background(TopVeil)
                .windowInsetsPadding(WindowInsets.displayCutout.union(WindowInsets.statusBars).only(WindowInsetsSides.Horizontal))
                .padding(start = Sp.x6, end = Sp.x8, top = 4.dp, bottom = Sp.x10),
        ) {
            Row(
                Modifier
                    .align(Alignment.TopStart)
                    .fillMaxWidth(0.36f)
                    .padding(top = Sp.x4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LpIconButton(LpIcons.back, "返回", size = 18, tint = Color.White, onClick = onBack)
                Marquee(title, Modifier.weight(1f).padding(end = Sp.x4))
            }

            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Sp.x4),
            ) {
                Text(
                    clockTime,
                    color = Color.White.copy(alpha = 0.92f),
                    style = Lp.type.metaNum,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                )
                if (wpConnected) {
                    WatchPartyTopPill(
                        memberCount = wpMemberCount,
                        busy = wpBusy,
                        onClick = { onPanel("watchparty") },
                    )
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = Sp.x4),
                horizontalAlignment = Alignment.End,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x4),
                ) {
                    TopQuickButton(LpIcons.line, "线路切换") { onPanel("line") }
                    TopQuickButton(LpIcons.version, "源切换") { onPanel("source") }
                    if (supportsEnhance) {
                        TopQuickButton(LpIcons.sparkle, "超分/超帧") { onPanel("quality") }
                    }
                    TopQuickButton(LpIcons.more, "更多") { onPanel("more") }
                }
                if (netSpeed.isNotEmpty()) {
                    Text(
                        netSpeed,
                        Modifier.padding(end = Sp.x4, top = Sp.x2),
                        color = Color.White.copy(alpha = 0.72f),
                        style = Lp.type.metaNum,
                        maxLines = 1,
                    )
                }
            }
        }

        // 左边缘：异形屏安全区 + 紧凑半透明深色玻璃胶囊（锁屏 + 截图）
        Column(
            Modifier
                .align(Alignment.CenterStart)
                .displayCutoutPadding()
                .navigationBarsPadding()
                .padding(start = Sp.x12)
                .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.72f, border = true),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            EdgeIconButton(LpIcons.unlock, "锁屏", onClick = onLock)
            Box(Modifier.width(20.dp).height(Dim.hairline).background(Color.White.copy(alpha = 0.16f)))
            EdgeIconButton(LpIcons.camera, "截图", onClick = onShot)
        }

        // 底栏：含缓冲进度轨的动态进度条 + 左下上一集/播放/下一集 + 右下精简控制项（含倍速入口）
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(BottomVeil)
                .displayCutoutPadding()
                .navigationBarsPadding()
                .padding(top = Sp.x10, bottom = Sp.x4),
        ) {
            DynamicProgressBar(
                position = position,
                bufferedPosition = bufferedPosition,
                duration = duration,
                heat = heat,
                introRange = introRange,
                outroRange = outroRange,
                chapterMarkers = chapterMarkers,
                onScrubPreview = onScrubPreview,
                onSeek = onSeek,
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Sp.x6),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hasPrevEpisode) {
                    LpIconButton(
                        LpIcons.skipPrev,
                        "上一集",
                        size = 18,
                        tint = Color.White,
                        onClick = onPrevEpisode,
                    )
                }
                LpIconButton(
                    if (paused) LpIcons.play else LpIcons.pause,
                    if (paused) "播放" else "暂停",
                    size = 22,
                    tint = Color.White,
                    onClick = onToggle,
                )
                if (hasNextEpisode) {
                    LpIconButton(
                        LpIcons.skipNext,
                        "下一集",
                        size = 18,
                        tint = Color.White,
                        onClick = onNextEpisode,
                    )
                }
                Spacer(Modifier.weight(1f))
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x2),
                ) {
                    OsdAction(
                        label = formatSpeed(speed),
                        activeDot = abs(speed - 1.0) > 0.01,
                        onClick = onToggleSpeedMenu,
                    )
                    if (hasEpisodes) OsdAction("选集") { onPanel("episodes") }
                    OsdAction("音频") { onPanel("audio") }
                    OsdAction("字幕") { onPanel("subtitle") }
                    OsdAction("弹幕", activeDot = danmakuEnabled) { onPanel("danmaku") }
                    OsdAction("源") { onPanel("source") }
                    pluginPanels.forEach { p ->
                        OsdAction(
                            label = p.title.ifBlank { p.target },
                            icon = xyz.linplayer.app.ui.plugin.iconByName(p.icon),
                        ) {
                            onPanel(xyz.linplayer.app.ui.plugin.pluginPanelKind(p))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WatchPartyTopPill(
    memberCount: Int,
    busy: Boolean,
    onClick: () -> Unit,
) {
    val dotColor = if (busy) WpAmber else WpEmerald
    val interaction = remember { MutableInteractionSource() }
    val pillShape = RoundedCornerShape(LpRadius.pill)
    Row(
        Modifier
            .lpPressScale(interaction)
            .lpGlass(shape = pillShape, alpha = 0.68f, border = true)
            .border(Dim.hairline, dotColor.copy(alpha = 0.35f), pillShape)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = Sp.x10, vertical = Sp.x4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x6),
    ) {
        WpBreathingDot(color = dotColor, sizeDp = 6)
        Text(
            "同看 · ${memberCount}人",
            color = Color.White.copy(alpha = 0.95f),
            style = Lp.type.metaNum,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun TopQuickButton(icon: ImageVector, desc: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(32.dp)
            .lpPressScale(interaction)
            .lpGlass(shape = CircleShape, alpha = 0.56f, border = true)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(15.dp), tint = Color.White)
    }
}

@Composable
private fun EdgeIconButton(icon: ImageVector, desc: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        Modifier
            .size(42.dp)
            .lpPressScale(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(18.dp), tint = Color.White)
    }
}

@Composable
private fun OsdAction(
    label: String,
    icon: ImageVector? = null,
    activeDot: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .heightIn(min = Dim.tap)
            .clip(RoundedCornerShape(R.pill))
            .pressable(onClick)
            .padding(horizontal = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(15.dp), tint = Color.White)
            Spacer(Modifier.width(Sp.x4))
        }
        Text(
            label,
            color = Color.White.copy(alpha = .92f),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
        if (activeDot) {
            Spacer(Modifier.width(Sp.x4))
            Box(Modifier.size(4.dp).clip(CircleShape).background(Color.White))
        }
    }
}

/**
 * 动态细→粗进度条：
 * - 空闲态 `3.dp` 纤细轨道 → 拖动时 `LpSpring.snappy()` 弹性展开至 `8.dp`；
 * - 保留片头/片尾高亮段 + 章节刻度点，拖动经过章节/片头片尾边界时触发触觉反馈；
 * - 左右时间读数采用等宽数字 (`Lp.type.metaNum`)。
 */
@Composable
private fun DynamicProgressBar(
    position: Double,
    bufferedPosition: Double,
    duration: Double,
    heat: List<Float>,
    introRange: SkipRange?,
    outroRange: SkipRange?,
    chapterMarkers: List<Double>,
    onScrubPreview: (Double?) -> Unit,
    onSeek: (Double) -> Unit,
) {
    val enabled = duration > 0
    val haptic = LocalHapticFeedback.current
    val gold = Lp.colors.gold

    var scrubbing by remember { mutableStateOf(false) }
    var scrubPos by remember { mutableDoubleStateOf(position) }
    var trackWidthPx by remember { mutableFloatStateOf(1f) }

    val displayPos = if (scrubbing) scrubPos else position
    val fraction = if (enabled) (displayPos / duration).toFloat().coerceIn(0f, 1f) else 0f
    val bufferedFraction = if (enabled) {
        (maxOf(bufferedPosition, displayPos) / duration).toFloat().coerceIn(0f, 1f)
    } else {
        0f
    }

    val trackHeight by animateDpAsState(
        targetValue = if (scrubbing) 8.dp else 3.dp,
        animationSpec = LpSpring.snappy(),
        label = "trackH",
    )
    val thumbRadius by animateDpAsState(
        targetValue = if (scrubbing) 7.dp else 5.dp,
        animationSpec = LpSpring.snappy(),
        label = "thumbR",
    )

    val latestDuration by rememberUpdatedState(duration)
    val latestMarkers by rememberUpdatedState(chapterMarkers)
    val latestOnSeek by rememberUpdatedState(onSeek)
    val latestOnScrubPreview by rememberUpdatedState(onScrubPreview)

    fun crossedMarker(a: Double, b: Double): Boolean {
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        return latestMarkers.any { it > lo && it <= hi }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.x16),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            fmtTime(displayPos),
            color = Color.White.copy(alpha = .92f),
            style = Lp.type.metaNum,
            maxLines = 1,
        )
        Box(
            Modifier
                .weight(1f)
                .padding(horizontal = Sp.x12)
                .height(if (heat.isNotEmpty()) 40.dp else 32.dp)
                .onSizeChanged { trackWidthPx = it.width.toFloat().coerceAtLeast(1f) }
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures { offset ->
                        val frac = (offset.x / trackWidthPx).coerceIn(0f, 1f)
                        val target = frac * latestDuration
                        latestOnSeek(target)
                    }
                }
                .pointerInput(enabled) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            scrubbing = true
                            val frac = (offset.x / trackWidthPx).coerceIn(0f, 1f)
                            scrubPos = frac * latestDuration
                            latestOnScrubPreview(scrubPos)
                        },
                        onDragEnd = {
                            val target = scrubPos
                            scrubbing = false
                            latestOnScrubPreview(null)
                            latestOnSeek(target)
                        },
                        onDragCancel = {
                            scrubbing = false
                            latestOnScrubPreview(null)
                        },
                    ) { change, _ ->
                        change.consume()
                        val frac = (change.position.x / trackWidthPx).coerceIn(0f, 1f)
                        val next = frac * latestDuration
                        if (crossedMarker(scrubPos, next)) {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        scrubPos = next
                        latestOnScrubPreview(next)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (heat.isNotEmpty()) {
                Canvas(
                    Modifier
                        .fillMaxWidth()
                        .height(10.dp)
                        .align(Alignment.TopCenter),
                ) {
                    val cw = size.width / heat.size
                    heat.forEachIndexed { i, v ->
                        val h = v.coerceIn(0f, 1f) * size.height
                        if (h > 0.5f) drawRect(
                            gold.copy(alpha = .45f),
                            topLeft = Offset(i * cw, size.height - h),
                            size = Size(cw + .5f, h),
                        )
                    }
                }
            }

            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(24.dp)
                    .align(if (heat.isNotEmpty()) Alignment.BottomCenter else Alignment.Center),
            ) {
                val th = trackHeight.toPx()
                val cy = size.height / 2f
                val corner = CornerRadius(th / 2f, th / 2f)

                // 底轨
                drawRoundRect(
                    color = Color.White.copy(alpha = .18f),
                    topLeft = Offset(0f, cy - th / 2f),
                    size = Size(size.width, th),
                    cornerRadius = corner,
                )

                // 缓冲 / 缓存进度轨（Buffer Track）
                val bufferW = size.width * bufferedFraction
                if (bufferW > 0f) {
                    drawRoundRect(
                        color = Color.White.copy(alpha = .50f),
                        topLeft = Offset(0f, cy - th / 2f),
                        size = Size(bufferW, th),
                        cornerRadius = corner,
                    )
                }

                // 片头 / 片尾高亮区间
                if (enabled) {
                    listOfNotNull(introRange, outroRange).forEach { seg ->
                        val sx = ((seg.start / duration).toFloat().coerceIn(0f, 1f)) * size.width
                        val ex = ((seg.end / duration).toFloat().coerceIn(0f, 1f)) * size.width
                        if (ex > sx) {
                            drawRoundRect(
                                color = gold.copy(alpha = .78f),
                                topLeft = Offset(sx, cy - th / 2f),
                                size = Size(ex - sx, th),
                                cornerRadius = corner,
                            )
                        }
                    }
                }

                // 已播放进度
                val activeW = size.width * fraction
                if (activeW > 0f) {
                    drawRoundRect(
                        color = Color.White,
                        topLeft = Offset(0f, cy - th / 2f),
                        size = Size(activeW, th),
                        cornerRadius = corner,
                    )
                }

                // 章节刻度点
                if (enabled && chapterMarkers.isNotEmpty()) {
                    chapterMarkers.forEach { sec ->
                        val mx = ((sec / duration).toFloat().coerceIn(0f, 1f)) * size.width
                        drawLine(
                            color = Color.Black.copy(alpha = .45f),
                            start = Offset(mx, cy - th / 2f),
                            end = Offset(mx, cy + th / 2f),
                            strokeWidth = 1.5.dp.toPx(),
                            cap = StrokeCap.Butt,
                        )
                    }
                }

                // 拖动手柄圆点
                if (enabled) {
                    drawCircle(
                        color = Color.White,
                        radius = thumbRadius.toPx(),
                        center = Offset(activeW.coerceIn(0f, size.width), cy),
                    )
                }
            }
        }
        Text(
            if (enabled) fmtTime(duration) else "--:--",
            color = Color.White.copy(alpha = .72f),
            style = Lp.type.metaNum,
            maxLines = 1,
        )
    }
}

/**
 * 标题跑马灯。放得下就不滚，速度 30 dp/s，两头留停顿。
 */
@Composable
private fun Marquee(text: String, m: Modifier = Modifier) {
    Text(
        text,
        m.basicMarqueeCompat(),
        color = Color.White,
        style = Lp.type.body,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        overflow = TextOverflow.Clip,
    )
}

private fun Modifier.basicMarqueeCompat(): Modifier =
    this.basicMarquee(iterations = Int.MAX_VALUE, repeatDelayMillis = 2000, velocity = 30.dp)
