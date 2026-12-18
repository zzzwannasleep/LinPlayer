package xyz.linplayer.app.ui.components

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.Flow
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpTween

/**
 * 底栏占掉的高度。**内容从底栏下面穿过去**,所以每个列表都要按它留白。
 *
 * ★ 挂在 CompositionLocal 上而不是让每页自己判:漏一页的表现是
 *   「最后一张卡被底栏压住一半」—— 那种 bug 只有滚到底才看得见。
 */
val LocalTabClearance = compositionLocalOf { 0.dp }

/** 点击当前激活 Tab 时广播该 Tab 索引（0/1/2），供各首页/聚合/收藏页监听回顶。 */
val LocalTabReselect = compositionLocalOf<Flow<Int>?> { null }

/** 首页等滚动页驱动底栏/悬浮顶栏渐显渐隐的共享可见性状态。 */
val LocalChromeVisible = compositionLocalOf<MutableState<Boolean>?> { null }

/**
 * 每一页的外壳。
 *
 * ★ **topbar 随滚动实体化**:一上来不画线,滚了才出底 —— 一上来就画会把首屏切一刀。
 * ★ 安全区:内容画到底,只给列表的 contentPadding 加导航条 + 底栏高度 ——
 *   整体 `safeDrawing` 会让内容在导航条上方戛然而止。
 */
@Composable
fun LpScaffold(
    title: String? = null,
    m: Modifier = Modifier,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    scrolled: Boolean = false,
    actions: @Composable () -> Unit = {},
    bottomBar: @Composable () -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val c = Lp.colors
    Box(m.fillMaxSize().background(xyz.linplayer.app.ui.plugin.pageBg(c.bg))) {
        Column(Modifier.fillMaxSize()) {
            // ★ 没有标题**不等于没有 topbar**:首页就是「无标题但右上角有入口」。
            LpTopBar(title, subtitle, onBack, scrolled, actions)
            Box(Modifier.weight(1f)) { content(contentInsets()) }
            bottomBar()
        }
    }
}

/**
 * 沉浸外壳(草稿 01/02/03/04):**内容从 y=0 开始**,顶栏浮在图上。
 *
 * ☠ 这是「把状态栏那块黑顶飞」的做法【用户定 2026-09-06】。
 *   用 [LpScaffold] 的话状态栏是一条 `Spacer` 占位 —— 图只能从它下面开始,
 *   于是屏幕顶上永远留着一条纯色带,那就是用户说的「方寸感、边界感」。
 *   这里改成 `Box` 叠层:图铺满,顶栏连同状态栏高度一起浮在上面。
 */
@Composable
fun LpImmersive(
    m: Modifier = Modifier,
    scrolled: Boolean = false,
    bar: @Composable RowScope.() -> Unit = {},
    content: @Composable (PaddingValues) -> Unit,
) {
    val c = Lp.colors
    val glassAlpha by animateFloatAsState(
        if (scrolled) 1f else 0f,
        lpTween(LpDuration.med, LpEasing.standard),
        label = "immBarA",
    )
    Box(m.fillMaxSize().background(xyz.linplayer.app.ui.plugin.pageBg(c.bg))) {
        content(contentInsets())
        Column(Modifier.fillMaxWidth().translucentBarBg(glassAlpha)) {
            Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
            Row(
                Modifier.fillMaxWidth().height(Dim.topBar).padding(horizontal = Sp.x12),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            ) { bar() }
            if (glassAlpha > 0.01f) {
                Box(
                    Modifier.fillMaxWidth()
                        .height(Dim.hairline)
                        .graphicsLayer { alpha = glassAlpha }
                        .background(c.line2),
                )
            }
        }
    }
}

/** 顶栏渐变半透明玻璃底（随 `fraction` 0f..1f 平滑过渡，避免突然出现色块）。 */
@Composable
private fun Modifier.translucentBarBg(fraction: Float): Modifier {
    if (fraction <= 0.01f) return this
    val c = Lp.colors
    val top = if (c.isDark) Color(0xFF1B1B1F).copy(alpha = 0.84f * fraction)
    else Color(0xFFFFFFFF).copy(alpha = 0.90f * fraction)
    val bottom = if (c.isDark) Color(0xFF0B0B0D).copy(alpha = 0.88f * fraction)
    else Color(0xFFF3F3F6).copy(alpha = 0.86f * fraction)
    return this.background(Brush.verticalGradient(listOf(top, bottom)))
}

/** 内容区该留的白:系统导航条 + 底栏。 */
@Composable
private fun contentInsets(): PaddingValues = PaddingValues(
    bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
        LocalTabClearance.current + Sp.x12
)

@Composable
fun LpTopBar(
    title: String?,
    subtitle: String? = null,
    onBack: (() -> Unit)? = null,
    scrolled: Boolean = false,
    actions: @Composable () -> Unit = {},
) {
    val c = Lp.colors
    val glassAlpha by animateFloatAsState(
        if (scrolled) 1f else 0f,
        lpTween(LpDuration.med, LpEasing.standard),
        label = "tbBg",
    )
    Column(Modifier.fillMaxWidth().translucentBarBg(glassAlpha)) {
        Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
        Row(
            Modifier.fillMaxWidth().height(Dim.topBar).padding(horizontal = Sp.x4),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onBack != null) {
                LpIconButton(LpIcons.back, "返回", onClick = onBack)
            } else {
                Spacer(Modifier.width(Sp.x12))
            }
            Column(Modifier.weight(1f)) {
                if (title != null) Text(
                    title, color = c.fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) Text(
                    subtitle, color = c.fg3, fontSize = 12.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            actions()
        }
        if (glassAlpha > 0.01f) {
            Box(
                Modifier.fillMaxWidth()
                    .height(Dim.hairline)
                    .graphicsLayer { alpha = glassAlpha }
                    .background(c.line2),
            )
        }
    }
}

/** 滚了没有。**只看「有没有滚出第一项的顶」**,不看具体偏移 —— 每帧读偏移会每帧重组。 */
@Composable
fun rememberScrolled(state: LazyListState): Boolean {
    val v by remember(state) {
        derivedStateOf { state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 4 }
    }
    return v
}

@Composable
fun rememberScrolled(state: androidx.compose.foundation.lazy.grid.LazyGridState): Boolean {
    val v by remember(state) {
        derivedStateOf { state.firstVisibleItemIndex > 0 || state.firstVisibleItemScrollOffset > 4 }
    }
    return v
}

/**
 * 贴底通栏极简底栏（Docked Full-Width Minimalist Bottom Bar）。
 * - 贴底通栏、`bgElevated` 96% 不透明底 + 0.5dp 顶部极细发丝线，内部自管 `navigationBarsPadding()`
 * - 3 枚主导航 Tab（首页 / 聚合视界 / 收藏）：激活态实心图标 + 高对比 `fg` 文字（无彩色胶囊底），
 *   未激活态描边图标 + `fg3` 静默文字
 * - 切换触发分段触感反馈；再次点击当前 Tab 触发 `onReselect`（用于回顶）
 */
@Composable
fun LpTabBar(
    current: Int,
    onReselect: ((Int) -> Unit)? = null,
    onPick: (Int) -> Unit,
) {
    val c = Lp.colors
    val view = LocalView.current
    val motionScale = LocalMotionScale.current
    val indicatorPos by animateFloatAsState(
        targetValue = current.coerceIn(0, 2).toFloat(),
        animationSpec = if (motionScale <= 0f) tween(0) else LpSpring.snappy(),
        label = "tabIndicator",
    )
    fun select(idx: Int) {
        val code = if (Build.VERSION.SDK_INT >= 34) {
            HapticFeedbackConstants.SEGMENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        view.performHapticFeedback(code)
        if (idx == current) onReselect?.invoke(idx) else onPick(idx)
    }
    Column(
        Modifier.fillMaxWidth()
            .lpGlass(shape = RectangleShape, alpha = 0.84f, border = false)
            .navigationBarsPadding()
    ) {
        Box(Modifier.fillMaxWidth().height(Dim.hairline).background(c.line2))
        BoxWithConstraints(Modifier.fillMaxWidth().height(Dim.tabBar)) {
            val density = LocalDensity.current
            val indicatorW = 24.dp
            val tabWidthPx = with(density) { (maxWidth / 3f).toPx() }
            val indicatorWPx = with(density) { indicatorW.toPx() }
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .graphicsLayer {
                        translationX = indicatorPos * tabWidthPx + (tabWidthPx - indicatorWPx) / 2f
                    }
                    .size(width = indicatorW, height = 2.dp)
                    .clip(RoundedCornerShape(LpRadius.pill))
                    .background(c.acc),
            )
            Row(
                Modifier.fillMaxSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Tab(
                    label = "首页",
                    icon = if (current == 0) LpIcons.homeOn else LpIcons.home,
                    on = current == 0,
                    m = Modifier.weight(1f),
                    badge = badge("home"),
                    onClick = { select(0) },
                )
                Tab(
                    label = "聚合视界",
                    icon = LpIcons.globe,
                    on = current == 1,
                    m = Modifier.weight(1f),
                    badge = badge("aggregate"),
                    onClick = { select(1) },
                )
                Tab(
                    label = "收藏",
                    icon = if (current == 2) LpIcons.heartOn else LpIcons.heart,
                    on = current == 2,
                    m = Modifier.weight(1f),
                    badge = badge("favorites"),
                    onClick = { select(2) },
                )
            }
        }
    }
}

@Composable
private fun Tab(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    on: Boolean,
    m: Modifier,
    badge: String? = null,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val motionScale = LocalMotionScale.current
    val iconScale by animateFloatAsState(
        if (on) 1.06f else 1f,
        if (motionScale <= 0f) tween(0) else LpSpring.snappy(),
        label = "tabScale",
    )
    Column(
        m.fillMaxSize().pressable(onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                icon, label,
                Modifier.size(22.dp).graphicsLayer {
                    scaleX = iconScale
                    scaleY = iconScale
                },
                tint = if (on) c.fg else c.fg3,
            )
            if (badge != null) Text(
                badge, color = Color.White, fontSize = 10.sp,
                modifier = Modifier.align(Alignment.TopEnd).offset(x = 12.dp, y = (-6).dp)
                    .clip(RoundedCornerShape(LpRadius.pill)).background(c.bad)
                    .padding(horizontal = 5.dp, vertical = 1.dp),
            )
        }
        Spacer(Modifier.height(3.dp))
        Text(
            label,
            color = if (on) c.fg else c.fg3,
            fontSize = 10.5.sp,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

/** 插件挂在这个入口上的角标(D158);没有就是 null。 */
private fun badge(target: String) = xyz.linplayer.app.plugin.PluginNav.badges[target]

/** 让页面能拿到底栏高度做自己的留白(网格 / 自绘列表)。 */
@Composable
fun tabClearance(): Dp = LocalTabClearance.current
