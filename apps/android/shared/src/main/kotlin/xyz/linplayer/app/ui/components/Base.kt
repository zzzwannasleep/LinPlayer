package xyz.linplayer.app.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeInput
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.blur.HazeBlurStyle
import dev.chrisbanes.haze.blur.hazeBlur
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpType
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.T
import xyz.linplayer.app.ui.theme.lpTween
import xyz.linplayer.app.ui.theme.pressFeedback
import xyz.linplayer.app.ui.theme.sdkAtLeast31
import xyz.linplayer.app.ui.theme.tnum

/*
 * 共用组件词汇(UI_MOBILE.md §4.2)。**页面只能用它拼,不许各页自造一套**
 * —— 散着写必然长出两套间距,这条在 PC 端和 TV 端都栽过。
 */

// ---------------------------------------------------------------- 按下反馈

/**
 * 按下反馈（`scale 0.97f` + 轻微 `alpha 0.90f`，松手走 `LpSpring.snappy()`）。
 * 基于 `graphicsLayer` lambda，仅在 draw 阶段读值，不触发重组，并遵循 `LocalMotionScale`。
 */
@Composable
fun Modifier.pressable(onClick: () -> Unit, enabled: Boolean = true): Modifier {
    val src = remember { MutableInteractionSource() }
    return this
        .pressFeedback(src, pressedScale = 0.97f, pressedAlpha = 0.90f)
        .clickable(interactionSource = src, indication = null, enabled = enabled, onClick = onClick)
}

/**
 * 带长按的 [pressable]。长按触发触觉反馈。
 */
@Composable
fun Modifier.pressable(
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    enabled: Boolean = true,
): Modifier {
    val src = remember { MutableInteractionSource() }
    val haptic = LocalHapticFeedback.current
    return this
        .pressFeedback(src, pressedScale = 0.97f, pressedAlpha = 0.90f)
        .combinedClickable(
            interactionSource = src, indication = null, enabled = enabled,
            onLongClick = onLongClick?.let {
                { haptic.performHapticFeedback(HapticFeedbackType.LongPress); it() }
            },
            onClick = onClick,
        )
}

/**
 * 极简画廊按钮底面：去硬描边与装饰性高光渐变，靠纯净表面明度层级呈现。
 * 仅在透明玻璃态（`base == Color.Transparent`）保留极细发丝线。
 */
@Composable
fun Modifier.buttonSkin(base: Color, corner: androidx.compose.ui.unit.Dp = LpRadius.pill): Modifier {
    val shape = RoundedCornerShape(corner)
    return if (base == Color.Transparent) {
        this.clip(shape).border(Dim.hairline, Lp.colors.line, shape)
    } else {
        this.clip(shape).background(base)
    }
}

// ---------------------------------------------------------------- 实时模糊与双层玻璃

/** 封装 HazeState，避免向 mobile / tv 业务层直接暴露第三方类型。 */
@Stable
class LpHazeState internal constructor(internal val raw: HazeState)

@Composable
fun rememberLpHazeState(): LpHazeState {
    val raw = rememberHazeState()
    return remember(raw) { LpHazeState(raw) }
}

/** 当前页面提供的实时背景模糊采样源。未提供时玻璃自动回退为高通透双层渐变遮罩。 */
val LocalLpHazeState: ProvidableCompositionLocal<LpHazeState?> = compositionLocalOf { null }

/** 将内容容器标记为实时模糊采样源。 */
fun Modifier.lpHazeSource(state: LpHazeState): Modifier = this.hazeSource(state.raw)

/** 将内容容器标记为当前 [LocalLpHazeState] 的实时模糊采样源。 */
@Composable
fun Modifier.lpHazeSource(): Modifier {
    val state = LocalLpHazeState.current ?: return this
    return this.hazeSource(state.raw)
}

@Composable
private fun Modifier.applyLpBlur(blurRadius: Dp, enabled: Boolean): Modifier {
    if (!enabled || !sdkAtLeast31 || blurRadius <= 0.dp) return this
    val haze = LocalLpHazeState.current ?: return this
    val motion = LocalMotionScale.current
    val style = remember(blurRadius, motion) {
        val radius = if (motion <= 0f) blurRadius * 0.7f else blurRadius
        HazeBlurStyle {
            blurRadius(radius)
        }
    }
    return this.hazeBlur(
        input = HazeInput.Sources(haze.raw),
        style = style,
    )
}

/**
 * 媒体覆层玻璃材质（Theme-Aware）：
 * 专门用于直接浮在海报、剧照、视频缩略图上的控件（顶栏胶囊、返回/更多浮钮、播放钮、海报角标）。
 * 深色模式下使用暗色透明模糊遮罩 + 亮白高光描边；浅色模式下使用亮霜透明模糊遮罩 + 淡黑描边，
 * 在 `"frosted"` 风格且存在 [LocalLpHazeState]（API 31+）时启用实时模糊。
 */
@Composable
fun Modifier.lpMediaGlass(
    shape: Shape = RoundedCornerShape(LpRadius.pill),
    alpha: Float? = null,
    border: Boolean = true,
    blurRadius: Dp = 18.dp,
): Modifier {
    val c = Lp.colors
    val isFrosted = UiPrefs.glassStyle.value != "tinted"
    val baseColor: Color
    val topAlpha: Float
    val bottomAlpha: Float
    val borderWidth: Dp
    val borderBrush: Brush
    if (c.isDark) {
        baseColor = Color(0xFF101014)
        borderWidth = if (isFrosted) 0.75.dp else 0.5.dp
        borderBrush = Brush.verticalGradient(
            listOf(Color.White.copy(alpha = 0.28f), Color.White.copy(alpha = 0.08f))
        )
        if (isFrosted) {
            topAlpha = if (alpha == null) 0.24f else (alpha + 0.02f).coerceIn(0f, 1f)
            bottomAlpha = if (alpha == null) 0.16f else (alpha - 0.10f).coerceIn(0f, 1f)
        } else {
            topAlpha = if (alpha == null) 0.56f else (alpha + 0.04f).coerceIn(0f, 1f)
            bottomAlpha = if (alpha == null) 0.46f else (alpha - 0.06f).coerceIn(0f, 1f)
        }
    } else {
        baseColor = Color(0xFFFFFFFF)
        borderWidth = if (isFrosted) 0.75.dp else 0.5.dp
        borderBrush = Brush.verticalGradient(
            listOf(Color.Black.copy(alpha = 0.14f), Color.Black.copy(alpha = 0.06f))
        )
        if (isFrosted) {
            topAlpha = if (alpha == null) 0.36f else (alpha + 0.04f).coerceIn(0f, 1f)
            bottomAlpha = if (alpha == null) 0.26f else (alpha - 0.10f).coerceIn(0f, 1f)
        } else {
            topAlpha = if (alpha == null) 0.78f else (alpha + 0.06f).coerceIn(0f, 1f)
            bottomAlpha = if (alpha == null) 0.68f else (alpha - 0.04f).coerceIn(0f, 1f)
        }
    }
    return this
        .clip(shape)
        .applyLpBlur(blurRadius = blurRadius, enabled = isFrosted)
        .background(
            Brush.verticalGradient(
                listOf(
                    baseColor.copy(alpha = topAlpha),
                    baseColor.copy(alpha = bottomAlpha),
                )
            )
        )
        .then(if (border) Modifier.border(borderWidth, borderBrush, shape) else Modifier)
}

/**
 * 极简透明毛玻璃材质（Neutral Clear Glass）：
 * 不按深浅主题铺黑/白重色遮罩，仅启用实时模糊并叠加极轻的中性半透明薄纱与发丝描边，
 * 保留底层背景或海报的通透质感。
 */
@Composable
fun Modifier.lpClearGlass(
    shape: Shape = RoundedCornerShape(LpRadius.panel),
    border: Boolean = true,
    blurRadius: Dp = 24.dp,
): Modifier {
    val isDark = Lp.colors.isDark
    val isFrosted = UiPrefs.glassStyle.value != "tinted"
    val veil = Color(0xFF808080).copy(alpha = if (isFrosted) 0.14f else 0.24f)
    val borderBrush = if (isDark) {
        Brush.verticalGradient(
            listOf(Color.White.copy(alpha = 0.28f), Color.White.copy(alpha = 0.10f))
        )
    } else {
        Brush.verticalGradient(
            listOf(Color.Black.copy(alpha = 0.14f), Color.Black.copy(alpha = 0.06f))
        )
    }
    return this
        .clip(shape)
        .applyLpBlur(blurRadius = blurRadius, enabled = isFrosted)
        .background(veil)
        .then(if (border) Modifier.border(0.75.dp, borderBrush, shape) else Modifier)
}

/**
 * 全站统一页面表面玻璃材质（Theme-Aware）：
 * 读取 `LpColors.glassTop / glassBottom / glassBorderTop / glassBorderBottom`，
 * 在 `"frosted"` 风格且存在 [LocalLpHazeState]（API 31+）时启用实时模糊并适度降低底色不透明度。
 */
@Composable
fun Modifier.lpGlass(
    shape: Shape = RoundedCornerShape(LpRadius.panel),
    alpha: Float = 0.84f,
    border: Boolean = true,
    blurRadius: Dp = 20.dp,
): Modifier {
    val c = Lp.colors
    val isFrosted = UiPrefs.glassStyle.value != "tinted"
    val hasHaze = isFrosted && sdkAtLeast31 && LocalLpHazeState.current != null
    val effectiveAlpha = when {
        hasHaze -> (alpha * 0.78f).coerceIn(0.28f, 0.90f)
        isFrosted -> alpha.coerceIn(0.28f, 0.96f)
        else -> (alpha + 0.06f).coerceIn(0.45f, 0.96f)
    }
    val topColor = c.glassTop.copy(
        alpha = if (c.isDark) effectiveAlpha else (effectiveAlpha + 0.04f).coerceAtMost(0.96f)
    )
    val bottomColor = c.glassBottom.copy(
        alpha = if (c.isDark) (effectiveAlpha + 0.04f).coerceAtMost(0.96f) else effectiveAlpha
    )
    val borderBrush = Brush.verticalGradient(listOf(c.glassBorderTop, c.glassBorderBottom))
    val borderWidth = if (isFrosted) 0.75.dp else Dim.hairline
    return this
        .clip(shape)
        .applyLpBlur(blurRadius = blurRadius, enabled = isFrosted)
        .background(Brush.verticalGradient(listOf(topColor, bottomColor)))
        .then(if (border) Modifier.border(borderWidth, borderBrush, shape) else Modifier)
}

/** 半透明玻璃容器快捷封装。 */
@Composable
fun LpGlassSurface(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(LpRadius.panel),
    alpha: Float = 0.84f,
    border: Boolean = true,
    blurRadius: Dp = 20.dp,
    content: @Composable BoxScope.() -> Unit,
) {
    Box(
        modifier = modifier.lpGlass(shape = shape, alpha = alpha, border = border, blurRadius = blurRadius),
        content = content,
    )
}

// ---------------------------------------------------------------- 文字

@Composable fun H1(t: String, m: Modifier = Modifier) =
    Text(t, m, color = Lp.colors.fg, style = LpType.title)

@Composable fun H2(t: String, m: Modifier = Modifier) =
    Text(t, m, color = Lp.colors.fg, style = LpType.section)

@Composable fun Body(t: String, m: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    Text(t, m, color = Lp.colors.fg, style = LpType.body,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)

@Composable fun Dim2(t: String, m: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    Text(t, m, color = Lp.colors.fg2, fontSize = 13.sp, lineHeight = 18.sp,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)

@Composable fun Dim3(t: String, m: Modifier = Modifier, maxLines: Int = 1) =
    Text(t, m, color = Lp.colors.fg3, style = LpType.meta,
        maxLines = maxLines, overflow = TextOverflow.Ellipsis)

// ---------------------------------------------------------------- 图标按钮

/** 图标按钮。**命中区恒 ≥48dp**,视觉大小由 `size` 定(UI_MOBILE.md §1.5)。 */
@Composable
fun LpIconButton(
    icon: ImageVector,
    desc: String?,
    m: Modifier = Modifier,
    size: Int = 22,
    tint: Color? = null,
    /** 辉光。主动作(播放键)才给 —— 满屏都在发光等于没有重点。 */
    glow: Boolean = false,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    Box(
        m.sizeIn(minWidth = Dim.tap, minHeight = Dim.tap)
            .clip(RoundedCornerShape(R.pill))
            .pressable(onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (glow) Halo(c.acc, Modifier.matchParentSize())
        Icon(icon, desc, Modifier.size(size.dp), tint = tint ?: c.fg)
    }
}

/** 呼吸辉光。三秒一轮,靠透明度而不是尺寸 —— 尺寸变化会带着周围的布局一起抖。 */
@Composable
fun Halo(color: Color, m: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "halo")
    val a by t.animateFloat(
        0.30f, 0.72f,
        infiniteRepeatable(tween(1500, easing = LpEasing.standard), RepeatMode.Reverse),
        label = "haloA",
    )
    Box(m.graphicsLayer { alpha = a }.background(
        Brush.radialGradient(listOf(color.copy(alpha = .55f), Color.Transparent)),
        RoundedCornerShape(R.pill),
    ))
}

// ---------------------------------------------------------------- 按钮

enum class BtnKind { Primary, Secondary, Danger, Ghost }

@Composable
fun LpButton(
    text: String,
    onClick: () -> Unit,
    m: Modifier = Modifier,
    kind: BtnKind = BtnKind.Primary,
    enabled: Boolean = true,
    /** 加载中:**保持原尺寸**(尺寸跳变比转圈更烦人)。 */
    loading: Boolean = false,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    onLongClick: (() -> Unit)? = null,
) {
    val c = Lp.colors
    val bg = when (kind) {
        BtnKind.Primary -> c.primaryBg
        BtnKind.Secondary -> c.s2
        BtnKind.Danger -> c.bad
        BtnKind.Ghost -> Color.Transparent
    }
    val fg = when (kind) {
        BtnKind.Primary -> c.primaryFg
        BtnKind.Danger -> Color.White
        BtnKind.Secondary -> c.fg
        BtnKind.Ghost -> c.fg2
    }
    val on = enabled && !loading
    val shape = RoundedCornerShape(LpRadius.pill)
    Box(
        m.heightIn(min = Dim.tap)
            .graphicsLayer { alpha = if (on) 1f else 0.42f }
            .clip(shape)
            .background(bg)
            .pressable(onClick, onLongClick, on)
            .padding(horizontal = Sp.x20, vertical = Sp.x12),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) Icon(icon, null, Modifier.size(18.dp), tint = fg)
            if (text.isNotEmpty() || loading) Text(
                if (loading) "…" else text,
                color = fg,
                fontSize = 14.sp,
                fontWeight = if (kind == BtnKind.Primary || kind == BtnKind.Danger) FontWeight.SemiBold else FontWeight.Medium,
            )
        }
    }
}

/** 主操作按钮便捷封装（Monochrome Gallery 高对比胶囊）。 */
@Composable
fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    m: Modifier = Modifier,
    enabled: Boolean = true,
    loading: Boolean = false,
    icon: ImageVector? = null,
    onLongClick: (() -> Unit)? = null,
) = LpButton(
    text = text,
    onClick = onClick,
    m = m,
    kind = BtnKind.Primary,
    enabled = enabled,
    loading = loading,
    icon = icon,
    onLongClick = onLongClick,
)

/** 无边框药丸筛选 / 切换标签：选中为高对比实底，未选中为半透明玻璃或 `s1` 轻表面。 */
@Composable
fun LpPill(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    m: Modifier = Modifier,
    icon: ImageVector? = null,
    translucent: Boolean = true,
) {
    val c = Lp.colors
    val shape = RoundedCornerShape(LpRadius.pill)
    val fg = if (selected) c.primaryFg else c.fg2
    val bgMod = when {
        selected -> Modifier.clip(shape).background(c.primaryBg)
        translucent -> Modifier.lpGlass(shape = shape, alpha = 0.72f, border = true)
        else -> Modifier.clip(shape).background(c.s1)
    }
    Row(
        m.then(bgMod)
            .pressable(onClick)
            .padding(horizontal = Sp.x16, vertical = Sp.x8),
        horizontalArrangement = Arrangement.spacedBy(Sp.x6),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(15.dp), tint = fg)
        Text(
            text = text,
            color = fg,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------- 输入框

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LpField(
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    m: Modifier = Modifier,
    password: Boolean = false,
    error: String? = null,
    label: String? = null,
    /** >1 = 多行(屏蔽词那种一行一条的列表)。给参数不另造一个组件:
     *  另造一个的下场是两份配色、两份错误位置,而改的人只会记得改一份。 */
    lines: Int = 1,
    enabled: Boolean = true,
) {
    val c = Lp.colors
    Column(m) {
        if (label != null) Dim3(label, Modifier.padding(bottom = Sp.x6))
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            enabled = enabled,
            placeholder = { Dim3(placeholder) },
            singleLine = lines <= 1,
            minLines = lines,
            isError = error != null,
            shape = RoundedCornerShape(LpRadius.card),
            visualTransformation = if (password)
                androidx.compose.ui.text.input.PasswordVisualTransformation() else
                androidx.compose.ui.text.input.VisualTransformation.None,
            colors = TextFieldDefaults.colors(
                focusedContainerColor = c.s2,
                unfocusedContainerColor = c.s2,
                disabledContainerColor = c.s2,
                errorContainerColor = c.s2,
                focusedTextColor = c.fg,
                unfocusedTextColor = c.fg,
                focusedIndicatorColor = c.acc,
                unfocusedIndicatorColor = c.line,
                disabledIndicatorColor = Color.Transparent,
                errorIndicatorColor = c.bad,
                cursorColor = c.fg,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
        // ★ 错误挂在字段下面,不弹 toast:行内错误才指得出是哪一项(§6.3 的 E_INVALID)
        if (error != null) Text(error, color = c.bad, fontSize = 11.sp, modifier = Modifier.padding(top = Sp.x4))
    }
}

// ---------------------------------------------------------------- 单元格

/**
 * 设置 / 列表里的一行。
 *
 * ☠☠ **`onClick` 必须是最后一个参数,别再挪。**
 *   它原来排在 `onSwitch` 前面,于是所有这样写的调用点:
 *
 *       LpCell("外观", icon = LpIcons.image) { nav.navigate(...) }
 *
 *   尾随 lambda 按 Kotlin 的规矩绑到**最后一个参数**,也就是 `onSwitch` ——
 *   而一个不声明参数的 lambda 完全可以当成 `(Boolean) -> Unit`(隐式 `it`),
 *   **所以它编译得过**。结果是 `onClick` 恒 null → 这一行根本没挂 `pressable`,
 *   而 `switch` 是 null 又不画开关,`onSwitch` 永远没人调 ——
 *   整张设置列表**一条都点不进去,一个警告都没有**。用户 2026-09-06 报的就是它。
 */
@Composable
fun LpCell(
    label: String,
    m: Modifier = Modifier,
    icon: ImageVector? = null,
    sub: String? = null,
    value: String? = null,
    switch: Boolean? = null,
    arrow: Boolean = switch == null,
    onSwitch: ((Boolean) -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val c = Lp.colors
    Row(
        m.fillMaxWidth()
            .heightIn(min = Dim.tap + Sp.x8)
            .then(if (onClick != null) Modifier.pressable(onClick) else Modifier)
            .padding(horizontal = Sp.x16, vertical = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(21.dp), tint = c.fg2)
            Spacer(Modifier.width(Sp.x12))
        }
        Column(Modifier.weight(1f)) {
            Body(label, maxLines = 2)
            if (sub != null) Dim3(sub, Modifier.padding(top = Sp.x2), maxLines = 2)
        }
        if (value != null) Dim3(value, Modifier.padding(start = Sp.x8))
        when {
            switch != null -> Switch(
                checked = switch, onCheckedChange = onSwitch,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = c.ok,
                    checkedThumbColor = Color.White,
                    uncheckedTrackColor = c.s3,
                    uncheckedThumbColor = c.fg2,
                    uncheckedBorderColor = Color.Transparent,
                ),
                modifier = Modifier.padding(start = Sp.x8),
            )
            arrow -> Icon(LpIcons.chevR, null, Modifier.padding(start = Sp.x6).size(18.dp), tint = c.fg3)
        }
    }
}

// ---------------------------------------------------------------- 就地调节三件套

/** 分段控件:2~4 个互斥选项,**就地生效不开弹窗**。 */
@Composable
fun SegRow(
    label: String,
    options: List<String>,
    current: String,
    onPick: (String) -> Unit,
    m: Modifier = Modifier,
    sub: String? = null,
    icon: ImageVector? = null,
) {
    val c = Lp.colors
    Column(m.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x10)) {
        RowHead(label, sub, icon)
        Spacer(Modifier.height(Sp.x8))
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(LpRadius.card)).background(c.s1).padding(Sp.x2),
            horizontalArrangement = Arrangement.spacedBy(Sp.x2),
        ) {
            options.forEach { o ->
                val on = o == current
                Box(
                    Modifier.weight(1f).heightIn(min = 36.dp)
                        .clip(RoundedCornerShape((LpRadius.card - 2.dp).coerceAtLeast(LpRadius.tag)))
                        .background(if (on) c.primaryBg else Color.Transparent)
                        .pressable({ if (!on) onPick(o) })
                        .padding(vertical = Sp.x8),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        o,
                        color = if (on) c.primaryFg else c.fg2,
                        fontSize = 13.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/** 步进器:有明确步长的数值。**到头把按钮禁掉** —— 不禁的话用户会一直点还以为没反应。 */
@Composable
fun StepperRow(
    label: String,
    value: Double,
    min: Double,
    max: Double,
    step: Double,
    onChange: (Double) -> Unit,
    m: Modifier = Modifier,
    sub: String? = null,
    fmt: (Double) -> String = { it.toString() },
) {
    val c = Lp.colors
    Row(
        m.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) { RowHead(label, sub, null) }
        Row(
            Modifier.clip(RoundedCornerShape(R.pill)).background(c.s2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LpIconButton(LpIcons.minus, "减少", size = 18,
                tint = if (value <= min) c.fg3 else c.fg, onClick = {
                    // 浮点步长(0.25)直接加会攒出 1.7500000000000002,固定小数位收掉
                    onChange(kotlin.math.round((value - step).coerceIn(min, max) * 10000) / 10000)
                })
            Text(fmt(value), color = c.fg, style = LpType.bodyNum, modifier = Modifier.width(56.dp),
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            LpIconButton(LpIcons.plus, "增加", size = 18,
                tint = if (value >= max) c.fg3 else c.fg, onClick = {
                    onChange(kotlin.math.round((value + step).coerceIn(min, max) * 10000) / 10000)
                })
        }
    }
}

/** 滑块:连续值。跟手期间只更新本地 float,松手才发命令(§2.3 第 3 条)。 */
@Composable
fun SliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onCommit: (Float) -> Unit,
    m: Modifier = Modifier,
    sub: String? = null,
    fmt: (Float) -> String = { it.toInt().toString() },
) {
    val c = Lp.colors
    var live by remember(value) { mutableFloatStateOf(value) }
    Column(m.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x10)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { RowHead(label, sub, null) }
            Text(fmt(live), color = c.fg3, style = LpType.metaNum)
        }
        Slider(
            value = live, onValueChange = { live = it }, onValueChangeFinished = { onCommit(live) },
            valueRange = range,
            colors = SliderDefaults.colors(thumbColor = c.acc, activeTrackColor = c.acc, inactiveTrackColor = c.s3),
        )
    }
}

@Composable
private fun RowHead(label: String, sub: String?, icon: ImageVector?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) {
            Icon(icon, null, Modifier.size(21.dp), tint = Lp.colors.fg2)
            Spacer(Modifier.width(Sp.x12))
        }
        Column {
            Body(label)
            if (sub != null) Dim3(sub, Modifier.padding(top = Sp.x2), maxLines = 3)
        }
    }
}

/** 选项行(弹窗 / 播放器面板共用)。 */
@Composable
fun OptRow(
    label: String,
    onClick: () -> Unit,
    m: Modifier = Modifier,
    sub: String? = null,
    selected: Boolean = false,
    badge: String? = null,
) {
    val c = Lp.colors
    Row(
        m.fillMaxWidth().heightIn(min = Dim.tap)
            .clip(RoundedCornerShape(LpRadius.card))
            .background(if (selected) c.s2 else Color.Transparent)
            .pressable(onClick)
            .padding(horizontal = Sp.x12, vertical = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label,
                color = if (selected) c.fg else c.fg2,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (sub != null) Dim3(sub, Modifier.padding(top = Sp.x2))
        }
        if (badge != null) LpTag(badge)
        if (selected) Icon(LpIcons.check, null, Modifier.padding(start = Sp.x8).size(18.dp), tint = c.fg)
    }
}

@Composable
fun LpTag(
    text: String,
    m: Modifier = Modifier,
    danger: Boolean = false,
    gold: Boolean = false,
    ok: Boolean = false,
) {
    val c = Lp.colors
    val bg = when {
        danger -> c.badDim
        gold -> c.goldDim
        ok -> c.okDim
        else -> c.s2
    }
    val fg = when {
        danger -> c.bad
        gold -> c.gold
        ok -> c.ok
        else -> c.fg2
    }
    Text(
        text,
        m.clip(RoundedCornerShape(LpRadius.tag)).background(bg)
            .padding(horizontal = Sp.x8, vertical = Sp.x2),
        color = fg,
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
    )
}

// ---------------------------------------------------------------- 骨架

/**
 * 骨架。**形状必须和真实内容一致**(海报骨架就是 2:3 的块)。
 * 25 行自己写,不引 shimmer 库(UI_MOBILE.md §12)。
 */
@Composable
fun Skeleton(m: Modifier = Modifier, corner: androidx.compose.ui.unit.Dp = LpRadius.card) {
    val c = Lp.colors
    val t = rememberInfiniteTransition(label = "skel")
    val x by t.animateFloat(
        0f, 1f,
        infiniteRepeatable(tween(1200, easing = LpEasing.standard), RepeatMode.Restart),
        label = "skelX",
    )
    Box(
        m.clip(RoundedCornerShape(corner)).background(
            Brush.linearGradient(
                0f to c.s3, (x * 0.6f + 0.2f).coerceIn(0f, 1f) to c.s2, 1f to c.s3,
            )
        )
    )
}

@Composable
fun SkeletonLine(width: androidx.compose.ui.unit.Dp, m: Modifier = Modifier) =
    Skeleton(m.width(width).height(12.dp), LpRadius.tag)

// ---------------------------------------------------------------- 空态

/**
 * 空态。**说明必须说清是「没有」还是「没配置」还是「被筛掉了」**(UI_MOBILE.md §6.4)。
 *
 * ☠「排行榜整屏白板一个字都没有」的根因是代码落进了 `if (busy) "加载中…" else ""` 分支
 * —— 那不是空态,那是白板。
 */
@Composable
fun EmptyState(
    title: String,
    desc: String? = null,
    icon: ImageVector = LpIcons.inbox,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    m: Modifier = Modifier,
) {
    val c = Lp.colors
    Column(
        m.fillMaxWidth().padding(Sp.x34),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(64.dp).clip(RoundedCornerShape(R.pill)).background(c.s2),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, Modifier.size(28.dp), tint = c.fg3) }
        Spacer(Modifier.height(Sp.x16))
        Text(title, color = c.fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        if (desc != null) {
            Spacer(Modifier.height(Sp.x8))
            Text(desc, color = c.fg2, fontSize = 13.sp, lineHeight = 20.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.height(Sp.x16))
            LpButton(actionLabel, onAction, kind = BtnKind.Secondary)
        }
    }
}

/**
 * 行内错误态 + 重试。
 * ★ `E_NETWORK` **不弹 toast**(网络抖动时会刷屏),画在这里(UI_MOBILE.md §6.3)。
 */
@Composable
fun ErrorState(message: String, onRetry: (() -> Unit)? = null, m: Modifier = Modifier) {
    val c = Lp.colors
    Column(m.fillMaxWidth().padding(Sp.x20), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(LpIcons.info, null, Modifier.size(24.dp), tint = c.bad)
        Spacer(Modifier.height(Sp.x8))
        Text(message, color = c.fg2, fontSize = 13.sp, lineHeight = 20.sp,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        if (onRetry != null) {
            Spacer(Modifier.height(Sp.x12))
            LpButton("重试", onRetry, kind = BtnKind.Secondary)
        }
    }
}

// ---------------------------------------------------------------- 弹窗

/**
 * 居中弹窗。**全站没有 bottom sheet**(既有决定,UI_MOBILE.md §4.2)。
 *
 * ☠ **遮罩自己画,并且铺满整块屏(含状态栏 / 导航条)**【用户定 2026-09-06】。
 *   靠 `BasicAlertDialog` 自带的那层平台 dim 不行:它只盖 dialog 窗口那块,
 *   而我们整个应用是 edge-to-edge 的 —— 于是弹窗开着的时候,后面那一页的选项
 *   还在从上下两头露出来,用户会去点它们。
 *   做法是 `usePlatformDefaultWidth=false` + `decorFitsSystemWindows=false`
 *   把 dialog 窗撑满,再自己铺一块 scrim。
 * ★ 点遮罩关闭 —— 但**面板本身要拦住点击**,不然点面板空白处也会关掉。
 */
/**
 * 弹窗宽度:**跟着屏幕按比例走**【用户 2026-09-10】。
 *
 * 原来是「最宽 420dp,否则铺满」—— 手机上等于满幅(几个选项占一整屏),
 * 平板上 420dp 只占半屏多一点,小得像个错位的提示框。同一个数字在两种屏上
 * 给出两种毛病,因为它根本不是按比例来的。
 *
 * 上下限不是审美是可用性:窄于 280dp 输入框放不下一行地址,宽于 600dp
 * 一行文字要横扫整个平板,眼睛得来回找行首。
 */
fun dialogWidth(screenWidthDp: Int): Int =
    (screenWidthDp * 0.82f).toInt().coerceIn(280, 600).coerceAtMost(screenWidthDp)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LpDialog(onDismiss: () -> Unit, title: String? = null, content: @Composable () -> Unit) {
    val c = Lp.colors
    BasicAlertDialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = if (c.isDark) 0.76f else 0.42f))
                .clickable(interactionSource = remember { MutableInteractionSource() },
                    indication = null, onClick = onDismiss)
                .padding(Sp.x20),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier.width(dialogWidth(
                    androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp).dp)
                    // ★ 吞掉点击:不吞的话点面板里的空白也会走到上面那层的 onDismiss
                    .clickable(interactionSource = remember { MutableInteractionSource() },
                        indication = null, onClick = {})
                    .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.90f, border = true)
                    .padding(Sp.x20),
            ) {
                if (title != null) {
                    H2(title)
                    Spacer(Modifier.height(Sp.x12))
                }
                content()
            }
        }
    }
}

/**
 * 极简画廊底部抽屉容器：`bgElevated` 顶圆角 `R.lg` + 轻拖拽条，无外描边，内置导航栏安全区。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LpSheet(
    onDismiss: () -> Unit,
    title: String? = null,
    content: @Composable () -> Unit,
) {
    val c = Lp.colors
    val sheetShape = RoundedCornerShape(topStart = LpRadius.panel, topEnd = LpRadius.panel)
    BasicAlertDialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = if (c.isDark) 0.76f else 0.42f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .lpGlass(shape = sheetShape, alpha = 0.88f, border = true)
                    .navigationBarsPadding()
                    .padding(horizontal = Sp.x20, vertical = Sp.x12),
            ) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally)
                        .padding(bottom = Sp.x12)
                        .size(width = 36.dp, height = 4.dp)
                        .clip(RoundedCornerShape(LpRadius.pill))
                        .background(c.line2),
                )
                if (title != null) {
                    H2(title)
                    Spacer(Modifier.height(Sp.x12))
                }
                content()
            }
        }
    }
}

// ---------------------------------------------------------------- 浮出菜单

/**
 * 长按 / 下拉浮出来的那张小面板。
 *
 * ☠ **不用 M3 的 `DropdownMenu`**:它是 Material 自己的方盘 + 一条平淡的 fade,
 *   夹在这一套玻璃面里像贴上去的另一款应用(用户 2026-09-07 原话:
 *   「太丑了,没有做适配软件的 UI 和动效」)。
 * ★ 从**锚点那一角**长出来 —— 菜单的来处就是手指刚碰过的地方。
 */
@Composable
fun LpMenu(
    open: Boolean,
    onDismiss: () -> Unit,
    alignment: Alignment = Alignment.TopStart,
    offset: androidx.compose.ui.unit.IntOffset = androidx.compose.ui.unit.IntOffset.Zero,
    minWidth: Dp = 148.dp,
    maxWidth: Dp = 260.dp,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    if (!open) return
    androidx.compose.ui.window.Popup(
        alignment, offset, onDismiss,
        androidx.compose.ui.window.PopupProperties(focusable = true),
    ) {
        var shown by remember { mutableStateOf(false) }
        androidx.compose.runtime.LaunchedEffect(Unit) { shown = true }
        val sc by androidx.compose.animation.core.animateFloatAsState(
            if (shown) 1f else .88f, lpTween(T.T5, LpEasing.emphasizedDecelerate), label = "menuZ")
        val op by androidx.compose.animation.core.animateFloatAsState(
            if (shown) 1f else 0f, lpTween(T.T4), label = "menuA")
        val origin = androidx.compose.ui.graphics.TransformOrigin(
            if (alignment == Alignment.TopEnd || alignment == Alignment.BottomEnd) 1f else 0f,
            if (alignment == Alignment.BottomStart || alignment == Alignment.BottomEnd) 1f else 0f,
        )
        Column(
            Modifier
                .graphicsLayer { scaleX = sc; scaleY = sc; alpha = op; transformOrigin = origin }
                .widthIn(min = minWidth, max = maxWidth)
                .heightIn(max = 420.dp)
                .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.72f, border = true, blurRadius = 24.dp)
                .verticalScroll(androidx.compose.foundation.rememberScrollState())
                .padding(vertical = Sp.x6),
            content = content,
        )
    }
}

/** 菜单里的一行。两行:上面是名字,下面那行小字是「它到底是哪一个」。 */
@Composable
fun LpMenuItem(
    label: String,
    onClick: () -> Unit,
    sub: String? = null,
    selected: Boolean = false,
    danger: Boolean = false,
) {
    val c = Lp.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp)
            .pressable(onClick)
            .padding(horizontal = Sp.x12, vertical = Sp.x2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                label, color = when { danger -> c.bad; selected -> c.acc; else -> c.fg },
                fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (sub != null) Dim3(sub, Modifier.padding(top = 1.dp))
        }
        if (selected) Icon(LpIcons.check, null,
            Modifier.padding(start = Sp.x8).size(17.dp), tint = c.acc)
    }
}

// ---------------------------------------------------------------- 分隔与容器

@Composable
fun Hairline(m: Modifier = Modifier) =
    Box(m.fillMaxWidth().height(Dim.hairline).background(Lp.colors.line))

/**
 * 卡片面板。设置组、服务器卡都用它。
 *
 * ★ 2026-09-06 从「s1 平铺 + 发丝边」换成 [glass]:扁平面在这套深底上读起来发闷,
 *   而玻璃只是**换了一层膜**,版式一个像素没动。
 * ★ [solid] 透给调用方:服务器卡要更实一点【用户定】。
 */
@Composable
fun Panel(m: Modifier = Modifier, solid: Float = 1f, content: @Composable () -> Unit) {
    val c = Lp.colors
    val bg = if (solid > 1.2f) c.s2 else c.s1
    Column(m.fillMaxWidth().clip(RoundedCornerShape(LpRadius.panel)).background(bg)) { content() }
}

/** 三态渲染的收口:一个区块自己管自己的 Loading / Ok / Fail。 */
@Composable
fun <T> BlockBox(
    block: xyz.linplayer.app.data.Block<T>,
    onRetry: (() -> Unit)? = null,
    skeleton: @Composable () -> Unit = { Skeleton(Modifier.fillMaxWidth().height(120.dp)) },
    ok: @Composable (T) -> Unit,
) {
    when (block) {
        is xyz.linplayer.app.data.Block.Loading -> skeleton()
        is xyz.linplayer.app.data.Block.Ok -> ok(block.value)
        is xyz.linplayer.app.data.Block.Fail ->
            // E_UNSUPPORTED 静默降级:整块不画,一个字都不显示(UI_MOBILE.md §6.3)
            if (!block.isSilent) ErrorState(block.message, onRetry)
    }
}

@Composable
fun FullScreenBox(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalContentColor provides Lp.colors.fg) {
        Box(Modifier.fillMaxSize().background(Lp.colors.bg)) { content() }
    }
}

internal val ListPad = PaddingValues(horizontal = Sp.x16, vertical = Sp.x12)
internal const val SkelDur = T.T6
