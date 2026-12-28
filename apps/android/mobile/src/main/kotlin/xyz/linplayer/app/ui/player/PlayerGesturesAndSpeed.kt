package xyz.linplayer.app.ui.player

import android.app.Activity
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale
import xyz.linplayer.app.ui.theme.lpTween
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@Composable
internal fun PlayerGestureLayer(
    haptic: androidx.compose.ui.hapticfeedback.HapticFeedback,
    activity: Activity?,
    latestSpeedMenuOpen: () -> Boolean,
    latestOsd: () -> Boolean,
    latestDuration: () -> Double,
    latestPosition: () -> Double,
    latestPaused: () -> Boolean,
    latestSpeed: () -> Double,
    latestWpConnected: () -> Boolean,
    latestWpIsHost: () -> Boolean,
    getVolume: () -> Float,
    getBrightness: () -> Float,
    getSpeed: () -> Double,
    getSeekPreview: () -> Double?,
    onToggleSpeedMenuOff: () -> Unit,
    onToggleOsd: () -> Unit,
    onSeek: (Double) -> Unit,
    onPause: (Boolean) -> Unit,
    onRingSpeedStart: () -> Unit,
    onRingSpeedChange: (Double) -> Unit,
    onRingSpeedEnd: () -> Unit,
    onSeekStart: (Double) -> Unit,
    onSeekPreview: (Double?) -> Unit,
    onNotifyGuestLockedSeek: () -> Unit,
    onVolumeChange: (Float) -> Unit,
    onBrightnessChange: (Float) -> Unit,
    onShowTimedHud: (GestureHud) -> Unit,
) {
    Box(
        Modifier.fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        if (latestSpeedMenuOpen()) onToggleSpeedMenuOff()
                        else onToggleOsd()
                    },
                    onDoubleTap = { offset ->
                        val w = size.width.toFloat().coerceAtLeast(1f)
                        val dur = latestDuration()
                        when {
                            dur > 0 && offset.x < w * 0.28f -> {
                                val target = (latestPosition() - 10.0).coerceAtLeast(0.0)
                                onSeek(target)
                                if (!(latestWpConnected() && !latestWpIsHost())) {
                                    onShowTimedHud(GestureHud.Seek(target, -10.0))
                                }
                            }
                            dur > 0 && offset.x > w * 0.72f -> {
                                val target = (latestPosition() + 10.0).coerceAtMost(dur)
                                onSeek(target)
                                if (!(latestWpConnected() && !latestWpIsHost())) {
                                    onShowTimedHud(GestureHud.Seek(target, +10.0))
                                }
                            }
                            else -> onPause(!latestPaused())
                        }
                    },
                )
            }
            .pointerInput(Unit) {
                var wheelPos = 0f
                var lastPreset = 1.0
                val stepPx = 42.dp.toPx()
                val maxIdx = (SPEED_PRESETS.size - 1).toFloat()
                detectDragGesturesAfterLongPress(
                    onDragStart = {
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        wheelPos = speedToWheelPos(latestSpeed())
                        lastPreset = latestSpeed()
                        onRingSpeedStart()
                    },
                    onDrag = { change, dragAmount ->
                        change.consume()
                        wheelPos = (wheelPos - dragAmount.y / stepPx).coerceIn(0f, maxIdx)
                        val next = wheelPosToSpeed(wheelPos)
                        val nearPreset = SPEED_PRESETS.firstOrNull { abs(it - next) < 0.005 }
                        if (nearPreset != null && abs(nearPreset - lastPreset) > 0.01) {
                            lastPreset = nearPreset
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        if (abs(next - getSpeed()) > 0.005) {
                            onRingSpeedChange(next)
                        }
                    },
                    onDragEnd = onRingSpeedEnd,
                    onDragCancel = onRingSpeedEnd,
                )
            }
            .pointerInput(Unit) {
                val slop = DRAG_SLOP.toPx()
                var ax = 0f
                var ay = 0f
                var axis: DragAxis? = null
                var startX = 0f
                var vol0 = 0f
                var bri0 = 0f
                var seekStart = 0.0
                fun reset() { ax = 0f; ay = 0f; axis = null }
                detectDragGestures(
                    onDragStart = { p ->
                        reset()
                        startX = p.x
                        vol0 = getVolume()
                        val curBri = getBrightness()
                        bri0 = if (curBri >= 0f) curBri else 0.5f
                        seekStart = latestPosition()
                        onSeekStart(seekStart)
                    },
                    onDragEnd = {
                        getSeekPreview()?.let { t -> onSeek(t) }
                        onSeekPreview(null)
                        reset()
                    },
                    onDragCancel = { onSeekPreview(null); reset() },
                ) { change, drag ->
                    change.consume()
                    ax += drag.x
                    ay += drag.y
                    if (axis == null) {
                        axis = lockAxis(ax, ay, slop) ?: return@detectDragGestures
                    }
                    if (axis == DragAxis.H) {
                        if (latestWpConnected() && !latestWpIsHost()) {
                            onNotifyGuestLockedSeek()
                        } else {
                            val dur = latestDuration()
                            if (dur > 0) {
                                val d = ax - slop * kotlin.math.sign(ax)
                                onSeekPreview((seekStart + d / size.width * dur * 0.6).coerceIn(0.0, dur))
                            }
                        }
                    } else {
                        val d = (ay - slop * kotlin.math.sign(ay)) / (size.height * VERTICAL_TRAVEL)
                        if (startX > size.width / 2) {
                            val v = (vol0 - d).coerceIn(0f, 1f)
                            onVolumeChange(v)
                            onShowTimedHud(GestureHud.Volume(v))
                        } else {
                            val b = (bri0 - d).coerceIn(0.01f, 1f)
                            onBrightnessChange(b)
                            activity?.window?.let { w ->
                                w.attributes = w.attributes.apply { screenBrightness = b }
                            }
                            onShowTimedHud(GestureHud.Brightness(b))
                        }
                    }
                }
            },
    )
}


internal fun speedToWheelPos(speed: Double): Float {
    val s = speed.coerceIn(SPEED_PRESETS.first(), SPEED_PRESETS.last())
    for (i in 0 until SPEED_PRESETS.lastIndex) {
        val a = SPEED_PRESETS[i]
        val b = SPEED_PRESETS[i + 1]
        if (s <= b || i == SPEED_PRESETS.lastIndex - 1) {
            return i + ((s - a) / (b - a)).toFloat()
        }
    }
    return 0f
}

internal fun wheelPosToSpeed(pos: Float): Double {
    val maxIdx = (SPEED_PRESETS.size - 1).toFloat()
    val p = pos.coerceIn(0f, maxIdx)
    val i = p.toInt().coerceIn(0, SPEED_PRESETS.lastIndex - 1)
    val frac = p - i
    val raw = SPEED_PRESETS[i] + (SPEED_PRESETS[i + 1] - SPEED_PRESETS[i]) * frac
    // 贴近常用档位时自动精确吸附，否则保留 0.05x 细粒度调节
    val nearest = SPEED_PRESETS.minByOrNull { abs(it - raw) }
    if (nearest != null && abs(nearest - raw) < 0.022) return nearest
    return ((raw * 20.0).roundToInt() / 20.0).coerceIn(SPEED_PRESETS.first(), SPEED_PRESETS.last())
}

/**
 * 右侧圆环状（弧形刻度尺）倍速调节浮层：
 * 长按屏幕或点击底栏倍速时隐藏其余 HUD，仅在右侧显示半圆弧形刻度尺，上下滑动即可丝滑调节。
 */
@Composable
internal fun RingSpeedOverlay(
    speed: Double,
    interactive: Boolean,
    onSpeedChange: (Double) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val motionScale = LocalMotionScale.current
    val textMeasurer = rememberTextMeasurer()

    val maxIdx = (SPEED_PRESETS.size - 1).toFloat()
    val animPos = remember { Animatable(speedToWheelPos(speed)) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(speed, dragging) {
        if (!dragging) {
            val target = speedToWheelPos(speed)
            if (motionScale <= 0f) animPos.snapTo(target)
            else animPos.animateTo(target, LpSpring.snappy())
        }
    }

    val stepPx = with(density) { 42.dp.toPx() }
    val latestOnSelect by rememberUpdatedState(onSpeedChange)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        val readoutSrc = remember { MutableInteractionSource() }
        Box(
            Modifier
                .lpPressScale(readoutSrc)
                .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.80f, border = true)
                .then(
                    if (interactive) {
                        Modifier.clickable(interactionSource = readoutSrc, indication = null, onClick = onDismiss)
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = Sp.x12, vertical = Sp.x6),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = formatSpeed(speed),
                color = Lp.colors.gold,
                style = Lp.type.metaNum,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
            )
        }

        Box(
            Modifier
                .width(104.dp)
                .height(236.dp)
                .then(
                    if (interactive) {
                        Modifier.pointerInput(Unit) {
                            var lastPreset = speed
                            detectVerticalDragGestures(
                                onDragStart = {
                                    dragging = true
                                    lastPreset = speed
                                },
                                onDragEnd = {
                                    dragging = false
                                    val snapped = wheelPosToSpeed(animPos.value)
                                    latestOnSelect(snapped)
                                    scope.launch {
                                        animPos.animateTo(speedToWheelPos(snapped), LpSpring.snappy())
                                    }
                                },
                                onDragCancel = { dragging = false },
                            ) { change, dragAmount ->
                                change.consume()
                                val nextPos = (animPos.value - dragAmount / stepPx).coerceIn(0f, maxIdx)
                                scope.launch { animPos.snapTo(nextPos) }
                                val nextSpeed = wheelPosToSpeed(nextPos)
                                val nearPreset = SPEED_PRESETS.firstOrNull { abs(it - nextSpeed) < 0.005 }
                                if (nearPreset != null && abs(nearPreset - lastPreset) > 0.01) {
                                    lastPreset = nearPreset
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                latestOnSelect(nextSpeed)
                            }
                        }
                    } else {
                        Modifier
                    },
                ),
        ) {
            val gold = Lp.colors.gold
            Canvas(Modifier.fillMaxSize()) {
                // 圆心放在右侧偏外，使左半弧线自然贴合右侧边缘
                val radius = size.height * 0.56f
                val cx = size.width + radius * 0.58f
                val cy = size.height / 2f

                // 半透明弧形外环底轨
                drawCircle(
                    color = Color.Black.copy(alpha = 0.52f),
                    radius = radius + 18.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 48.dp.toPx()),
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.14f),
                    radius = radius + 42.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 0.8.dp.toPx()),
                )

                val currentPos = animPos.value
                val degPerPreset = 13.5f
                val totalSubTicks = SPEED_PRESETS.lastIndex * 4

                for (sub in 0..totalSubTicks) {
                    val tickPos = sub / 4f
                    val isMajor = sub % 4 == 0
                    val deltaDeg = (tickPos - currentPos) * degPerPreset
                    if (abs(deltaDeg) > 48f) continue

                    // 180° 为正左方水平中线；向上为顺时针增量（角度减小/增大视方向而定）
                    val rad = (180.0 - deltaDeg) * PI / 180.0
                    val distRatio = (abs(deltaDeg) / 48f).coerceIn(0f, 1f)
                    val alpha = (1f - distRatio * 0.78f).coerceIn(0.15f, 1f)

                    val rOuter = radius + 24.dp.toPx()
                    val tickLen = if (isMajor) 14.dp.toPx() else 7.dp.toPx()
                    val rInner = rOuter - tickLen

                    val x1 = cx + (rOuter * cos(rad)).toFloat()
                    val y1 = cy + (rOuter * sin(rad)).toFloat()
                    val x2 = cx + (rInner * cos(rad)).toFloat()
                    val y2 = cy + (rInner * sin(rad)).toFloat()

                    val isCenter = abs(tickPos - currentPos) < 0.16f
                    drawLine(
                        color = when {
                            isCenter -> gold
                            isMajor -> Color.White.copy(alpha = alpha * 0.92f)
                            else -> Color.White.copy(alpha = alpha * 0.42f)
                        },
                        start = Offset(x1, y1),
                        end = Offset(x2, y2),
                        strokeWidth = if (isCenter) 2.4.dp.toPx() else if (isMajor) 1.6.dp.toPx() else 1.dp.toPx(),
                        cap = StrokeCap.Round,
                    )

                    if (isMajor) {
                        val presetIdx = sub / 4
                        val label = formatSpeed(SPEED_PRESETS[presetIdx])
                        val measured = textMeasurer.measure(
                            text = label,
                            style = TextStyle(
                                fontSize = if (isCenter) 11.sp else 9.sp,
                                fontWeight = if (isCenter) FontWeight.Bold else FontWeight.Medium,
                            ),
                        )
                        val rText = rInner - 18.dp.toPx()
                        val tx = cx + (rText * cos(rad)).toFloat() - measured.size.width / 2f
                        val ty = cy + (rText * sin(rad)).toFloat() - measured.size.height / 2f
                        if (ty in 4f..(size.height - measured.size.height - 4f)) {
                            drawText(
                                textLayoutResult = measured,
                                color = if (isCenter) gold else Color.White.copy(alpha = alpha * 0.78f),
                                topLeft = Offset(tx, ty),
                            )
                        }
                    }
                }

                // 固定中央红色/金色指针三角线
                val needleOuter = radius + 30.dp.toPx()
                val needleInner = radius + 2.dp.toPx()
                drawLine(
                    color = gold,
                    start = Offset(cx - needleOuter, cy),
                    end = Offset(cx - needleInner, cy),
                    strokeWidth = 2.6.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }
    }
}

/**
 * 右边缘 iPhone 相机变焦滚轮式倍速刻度尺（`Canvas` 刻度 + 纵向拖拽 + 弹簧吸附）。
 * 折叠态显示半透明玻璃胶囊；展开态呈现可跟手滑动的刻度尺与常用档位平滑吸附。
 */
@Composable
internal fun RightEdgeSpeedBar(
    speed: Double,
    expanded: Boolean,
    onToggle: () -> Unit,
    onSelect: (Double) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val motionScale = LocalMotionScale.current
    val textMeasurer = rememberTextMeasurer()

    val maxIdx = (SPEED_PRESETS.size - 1).toFloat()
    val animPos = remember { Animatable(speedToWheelPos(speed)) }
    var dragging by remember { mutableStateOf(false) }

    LaunchedEffect(speed, dragging) {
        if (!dragging) {
            val target = speedToWheelPos(speed)
            if (motionScale <= 0f) animPos.snapTo(target)
            else animPos.animateTo(target, LpSpring.smooth())
        }
    }

    val stepPx = with(density) { 36.dp.toPx() }
    val latestOnSelect by rememberUpdatedState(onSelect)

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        // 展开态左侧悬浮当前倍速读数胶囊（点击收起）
        AnimatedVisibility(
            visible = expanded,
            enter = fadeIn(lpTween(LpDuration.fast)),
            exit = fadeOut(lpTween(LpDuration.fast)),
        ) {
            val readoutInteraction = remember { MutableInteractionSource() }
            val liveSpeed = wheelPosToSpeed(animPos.value)
            Box(
                Modifier
                    .lpPressScale(readoutInteraction)
                    .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.78f, border = true)
                    .clickable(interactionSource = readoutInteraction, indication = null, onClick = onToggle)
                    .padding(horizontal = Sp.x12, vertical = Sp.x6),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    formatSpeed(liveSpeed),
                    color = Lp.colors.gold,
                    style = Lp.type.metaNum,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }

        Column(
            modifier = Modifier.lpGlass(
                shape = RoundedCornerShape(if (expanded) LpRadius.panel else LpRadius.pill),
                alpha = 0.72f,
                border = true,
            ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedVisibility(
                visible = !expanded,
                enter = fadeIn(lpTween(LpDuration.fast)) + expandVertically(LpSpring.snappy()),
                exit = fadeOut(lpTween(LpDuration.fast)) + shrinkVertically(LpSpring.snappy()),
            ) {
                val pillInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .widthIn(min = 52.dp)
                        .heightIn(min = 52.dp)
                        .lpPressScale(pillInteraction)
                        .clickable(interactionSource = pillInteraction, indication = null, onClick = onToggle)
                        .padding(horizontal = Sp.x10, vertical = Sp.x12),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        formatSpeed(speed),
                        color = if (abs(speed - 1.0) > 0.01) Lp.colors.gold else Color.White.copy(alpha = 0.90f),
                        style = Lp.type.metaNum,
                        fontWeight = if (abs(speed - 1.0) > 0.01) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn(lpTween(LpDuration.fast)) + expandVertically(LpSpring.snappy()),
                exit = fadeOut(lpTween(LpDuration.fast)) + shrinkVertically(LpSpring.snappy()),
            ) {
                val gold = Lp.colors.gold
                val labelStyle = remember {
                    TextStyle(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        fontFeatureSettings = "tnum",
                    )
                }
                Box(
                    Modifier
                        .width(64.dp)
                        .height(228.dp)
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                val dy = offset.y - size.height / 2f
                                val targetPos = (animPos.value + dy / stepPx).coerceIn(0f, maxIdx)
                                val nearestIdx = targetPos.roundToInt().coerceIn(0, SPEED_PRESETS.lastIndex)
                                val snappedPos = if (abs(targetPos - nearestIdx) < 0.35f) nearestIdx.toFloat() else targetPos
                                val nextSpeed = wheelPosToSpeed(snappedPos)
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                latestOnSelect(nextSpeed)
                                scope.launch {
                                    if (motionScale <= 0f) animPos.snapTo(speedToWheelPos(nextSpeed))
                                    else animPos.animateTo(speedToWheelPos(nextSpeed), LpSpring.snappy())
                                }
                            }
                        }
                        .pointerInput(Unit) {
                            val tracker = VelocityTracker()
                            var lastCrossedPreset = -1
                            detectVerticalDragGestures(
                                onDragStart = {
                                    dragging = true
                                    tracker.resetTracking()
                                    lastCrossedPreset = animPos.value.roundToInt()
                                },
                                onDragEnd = {
                                    val vy = tracker.calculateVelocity().y
                                    val projected = (animPos.value + (-vy / stepPx) * 0.10f).coerceIn(0f, maxIdx)
                                    val nearestIdx = projected.roundToInt().coerceIn(0, SPEED_PRESETS.lastIndex)
                                    val finalPos = if (abs(projected - nearestIdx) < 0.24f) {
                                        nearestIdx.toFloat()
                                    } else {
                                        speedToWheelPos(wheelPosToSpeed(projected))
                                    }
                                    val finalSpeed = wheelPosToSpeed(finalPos)
                                    latestOnSelect(finalSpeed)
                                    scope.launch {
                                        if (motionScale <= 0f) animPos.snapTo(finalPos)
                                        else animPos.animateTo(finalPos, LpSpring.snappy())
                                        dragging = false
                                    }
                                },
                                onDragCancel = { dragging = false },
                            ) { change, dragAmount ->
                                change.consume()
                                tracker.addPosition(change.uptimeMillis, change.position)
                                val nextPos = (animPos.value - dragAmount / stepPx).coerceIn(0f, maxIdx)
                                val nearestIdx = nextPos.roundToInt()
                                if (abs(nextPos - nearestIdx) < 0.12f && nearestIdx != lastCrossedPreset) {
                                    lastCrossedPreset = nearestIdx
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                scope.launch { animPos.snapTo(nextPos) }
                                latestOnSelect(wheelPosToSpeed(nextPos))
                            }
                        },
                ) {
                    Canvas(Modifier.fillMaxSize()) {
                        val cy = size.height / 2f
                        val halfH = cy.coerceAtLeast(1f)
                        val curPos = animPos.value
                        val subDivs = 5
                        val totalTicks = (SPEED_PRESETS.size - 1) * subDivs
                        val rightMargin = 8.dp.toPx()

                        for (t in 0..totalTicks) {
                            val tickPos = t.toFloat() / subDivs
                            val y = cy + (tickPos - curPos) * stepPx
                            if (y < -16f || y > size.height + 16f) continue

                            val edgeAlpha = (1f - (abs(y - cy) / halfH).let { it * it }).coerceIn(0.08f, 1f)
                            val isMajor = t % subDivs == 0
                            val tickW = if (isMajor) 14.dp.toPx() else 7.dp.toPx()
                            val strokeW = if (isMajor) 1.5.dp.toPx() else 1.dp.toPx()
                            val isNearCenter = abs(y - cy) < stepPx * 0.22f
                            val tickColor = when {
                                isMajor && isNearCenter -> gold.copy(alpha = edgeAlpha)
                                isMajor -> Color.White.copy(alpha = 0.90f * edgeAlpha)
                                else -> Color.White.copy(alpha = 0.34f * edgeAlpha)
                            }

                            drawLine(
                                color = tickColor,
                                start = Offset(size.width - rightMargin - tickW, y),
                                end = Offset(size.width - rightMargin, y),
                                strokeWidth = strokeW,
                                cap = StrokeCap.Round,
                            )

                            if (isMajor) {
                                val presetIdx = t / subDivs
                                val label = formatSpeed(SPEED_PRESETS[presetIdx])
                                val measured = textMeasurer.measure(
                                    label,
                                    labelStyle.copy(
                                        color = if (isNearCenter) gold.copy(alpha = edgeAlpha)
                                        else Color.White.copy(alpha = 0.72f * edgeAlpha),
                                    ),
                                )
                                drawText(
                                    textLayoutResult = measured,
                                    topLeft = Offset(
                                        x = size.width - rightMargin - tickW - 6.dp.toPx() - measured.size.width,
                                        y = y - measured.size.height / 2f,
                                    ),
                                )
                            }
                        }

                        // 中心固定指示标线（iPhone 相机变焦准星）
                        drawLine(
                            color = gold,
                            start = Offset(size.width - rightMargin - 20.dp.toPx(), cy),
                            end = Offset(size.width - 3.dp.toPx(), cy),
                            strokeWidth = 2.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 顶部居中深色玻璃手势 HUD 胶囊。
 * 统一承载亮度、音量、拖拽/双击进度差值与长按 2.0x 快进反馈，全部数字启用 `tnum`。
 */
