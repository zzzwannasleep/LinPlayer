package xyz.linplayer.app.ui.theme

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocal
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer

/** M3 duration token(UI_MOBILE.md §2.1)。**只有这十档**,不许现场发明 90ms。 */
object T {
    const val T1 = 50; const val T2 = 100; const val T3 = 150; const val T4 = 200
    const val T5 = 250; const val T6 = 300; const val T7 = 350; const val T8 = 400
    const val T9 = 450; const val T10 = 500
}

/** 统一三档动效时长（与 PC `dur-fast` / `dur-med` / `dur-slow` 对齐）。 */
object LpDuration {
    const val fast = 140
    const val med = 240
    const val slow = 360
}

/** 按系统动效倍率（`LocalMotionScale`）缩放时长。 */
@Composable
fun lpDuration(durationMs: Int): Int {
    val scale = LocalMotionScale.current
    return remember(durationMs, scale) { (durationMs * scale).toInt().coerceAtLeast(0) }
}

object LpEasing {
    val standard = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val standardDecelerate = CubicBezierEasing(0f, 0f, 0f, 1f)
    val standardAccelerate = CubicBezierEasing(0.3f, 0f, 1f, 1f)
    val emphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
    val emphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    /**
     * M3 的 emphasized。
     *
     * ★ **它不是一段 cubic-bezier。** 官方给的是两段贝塞尔路径
     * (`M 0,0 C .05,0 .133,.06 .167,.4 C .208,.82 .25,1 1,1`),Web 侧只能用
     * `linear()` 近似,而 Compose 的 Easing 是个函数接口 —— **可以把两段原样写进去**。
     */
    val emphasized = Easing { t ->
        if (t < 0.166666f) {
            cubic(t / 0.166666f, 0.05f / 0.166666f, 0f, 0.133333f / 0.166666f, 0.06f / 0.4f) * 0.4f
        } else {
            val u = (t - 0.166666f) / 0.833334f
            0.4f + cubic(
                u,
                (0.208333f - 0.166666f) / 0.833334f, (0.82f - 0.4f) / 0.6f,
                (0.25f - 0.166666f) / 0.833334f, (1f - 0.4f) / 0.6f,
            ) * 0.6f
        }
    }

    private fun cubic(x: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        if (x <= 0f) return 0f
        if (x >= 1f) return 1f
        var lo = 0f; var hi = 1f; var t = x
        repeat(16) {
            val cx = bez(t, x1, x2)
            if (cx < x) lo = t else hi = t
            t = (lo + hi) / 2f
        }
        return bez(t, y1, y2)
    }

    private fun bez(t: Float, a: Float, b: Float): Float {
        val mt = 1f - t
        return 3f * mt * mt * t * a + 3f * mt * t * t * b + t * t * t
    }
}

/**
 * 统一三档物理弹簧：
 * - `snappy`：按钮 / 卡片按压、Tab 图标切换、快速微反馈
 * - `smooth`：页面内容展开、筛选切换、滑块回弹
 * - `gentle`：大图过渡、浮层/抽屉柔和收敛
 */
object LpSpring {
    fun <T> snappy(): FiniteAnimationSpec<T> =
        spring(dampingRatio = 0.78f, stiffness = 520f)

    fun <T> smooth(): FiniteAnimationSpec<T> =
        spring(dampingRatio = 0.92f, stiffness = 340f)

    fun <T> gentle(): FiniteAnimationSpec<T> =
        spring(dampingRatio = 1.0f, stiffness = 220f)

    // 兼容旧调用点
    fun <T> snap(): FiniteAnimationSpec<T> = snappy()
    fun <T> main(): FiniteAnimationSpec<T> = smooth()
    fun <T> bouncy(): FiniteAnimationSpec<T> =
        spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMedium)
}

/**
 * 带系统「移除动画」倍率的 tween。**所有 tween 都要走它** ——
 * 散着写 `tween(250)` 的地方就是关不掉动画的地方。
 */
@Composable
fun <T> lpTween(durationMs: Int, easing: Easing = LpEasing.standard): FiniteAnimationSpec<T> {
    val ms = lpDuration(durationMs)
    return remember(ms, easing) {
        tween(durationMillis = ms, easing = easing)
    }
}

/**
 * 基于 `graphicsLayer` 的按压弹簧缩放反馈（仅在 draw 阶段读取状态，零重组/零重排卡顿）。
 * 遵循 `LocalMotionScale`：系统关闭动画时立即切到位。
 */
@Composable
fun Modifier.lpPressScale(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.96f,
    pressedAlpha: Float = 0.90f,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val motionScale = LocalMotionScale.current
    val spec: FiniteAnimationSpec<Float> = when {
        motionScale <= 0f -> tween(0)
        pressed -> tween((LpDuration.fast * 0.45f * motionScale).toInt().coerceAtLeast(0), easing = LpEasing.standard)
        else -> LpSpring.snappy()
    }
    val scale by animateFloatAsState(if (pressed) pressedScale else 1f, spec, label = "pressScale")
    val alpha by animateFloatAsState(if (pressed) pressedAlpha else 1f, spec, label = "pressAlpha")
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
        this.alpha = alpha
    }
}

/** [lpPressScale] 兼容别名。 */
@Composable
fun Modifier.pressFeedback(
    interactionSource: InteractionSource,
    pressedScale: Float = 0.97f,
    pressedAlpha: Float = 0.88f,
): Modifier = lpPressScale(interactionSource, pressedScale, pressedAlpha)

/** 共享元素转场上下文（由 `PhoneRoot` 的 `SharedTransitionLayout` 提供，供 Stage 2/3 详情页共享海报转场使用）。 */
@OptIn(ExperimentalSharedTransitionApi::class)
val LocalSharedTransitionScope: ProvidableCompositionLocal<SharedTransitionScope?> =
    compositionLocalOf { null }

/** 当前路由的 `AnimatedVisibilityScope`（由 `PhoneRoot` 的 `NavHost` 各路由提供）。 */
val LocalAnimatedVisibilityScope: ProvidableCompositionLocal<AnimatedVisibilityScope?> =
    compositionLocalOf { null }
