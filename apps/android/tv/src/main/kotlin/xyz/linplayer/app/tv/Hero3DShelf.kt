package xyz.linplayer.app.tv

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.menuKey
import xyz.linplayer.app.tv.kit.tvType
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

private const val HeroAutoIntervalMs = 8000L
private val HeroCardW = 352.dp
private val HeroCardH = 198.dp

/**
 * 3D 货架单张姿态（源自 `Main8986/bp-motion-kit` 的 `ResumeMotion.pose`）：
 * 中央正面全尺寸，左右沿 Y 轴侧立 ±64°、缩小至 0.76、柔和退隐并按 Z 轴层次自然错落叠放。
 */
private data class ShelfPose(
    val scale: Float,
    val rotationY: Float,
    val alpha: Float,
    val eased: Float,
    val translationX: Float,
    val zIndex: Float,
)

private fun shelfPose(distance: Float, stridePx: Float): ShelfPose {
    val absD = abs(distance)
    val d = distance.coerceIn(-1f, 1f)
    val amount = abs(d)
    val eased = amount * amount * (3f - 2f * amount) // smoothstep
    val outer = (absD - 1f).coerceIn(0f, 1.5f)
    val scale = (1f - 0.24f * eased - 0.10f * outer).coerceAtLeast(0.56f)
    val rotationY = -sign(distance) * 64f * eased
    val alpha = (1f - 0.18f * amount - 0.44f * outer).coerceIn(0f, 1f)
    val xUnit = if (absD <= 1f) distance else sign(distance) * (1f + (absD - 1f) * 0.54f)
    return ShelfPose(
        scale = scale,
        rotationY = rotationY,
        alpha = alpha,
        eased = eased,
        translationX = xUnit * stridePx,
        zIndex = 10f - absD,
    )
}

/**
 * 首页无界全出血 3D 货架 Banner 舞台。
 *
 * - 全屏无边框铺展（顶部承接悬浮无界 `TopNavBar`，底部渐溶至纯黑 `#000000`）。
 * - 中央采用 `bp-motion-kit` 3D 弧形货架：遥控器 `← / →` 丝滑旋转切卡、`Enter` 进详情、`↑` 进顶栏、`↓` 下探片单。
 */
@Composable
fun Hero3DStage(
    items: List<Item>,
    paused: Boolean = false,
    onDetail: (Item) -> Unit,
    onMenu: (Item) -> Unit,
    onFocusTop: () -> Unit = {},
) {
    if (items.isEmpty()) return
    val app = LocalApp.current
    val rail = LocalRailFocus.current
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val n = items.size

    var targetStep by rememberSaveable(n) { mutableIntStateOf(0) }
    val activeIdx = ((targetStep % n) + n) % n
    val cur = items[activeIdx]

    val interactionSource = remember { MutableInteractionSource() }
    val isFocused by interactionSource.collectIsFocusedAsState()
    val whole = remember { BringIntoViewRequester() }

    // 失焦后 8 秒自动优雅翻页，聚焦或弹层打开时暂停以免抢遥控器手感
    LaunchedEffect(isFocused, paused, n) {
        if (isFocused || paused || n < 2) return@LaunchedEffect
        while (true) {
            delay(HeroAutoIntervalMs)
            targetStep = if (n >= 3) targetStep + 1 else (targetStep + 1) % n
        }
    }

    fun step(delta: Int) {
        if (n < 2) return
        targetStep = if (n >= 3) targetStep + delta else (targetStep + delta + n) % n
    }

    val animatedPos by animateFloatAsState(
        targetValue = targetStep.toFloat(),
        animationSpec = spring(dampingRatio = 0.84f, stiffness = 230f),
        label = "hero3dPos",
    )
    val focusLift by animateFloatAsState(
        targetValue = if (isFocused) 1.035f else 1f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 320f),
        label = "hero3dLift",
    )
    val focusCueAlpha by animateFloatAsState(
        targetValue = if (isFocused) 1f else 0f,
        animationSpec = tween(220),
        label = "hero3dCue",
    )

    val stridePx = with(density) { (HeroCardW * 0.65f).toPx() }
    val centerSlot = animatedPos.roundToInt()
    val visibleSlots = when {
        n == 1 -> 0..0
        n == 2 -> 0..1
        else -> (centerSlot - 2)..(centerSlot + 2)
    }

    Box(
        Modifier
            .testTag("home.heroBox")
            .fillMaxWidth()
            .height(TvDim.heroStageH)
            .bringIntoViewRequester(whole)
            .background(TvC.bg),
    ) {
        // 1. 全出血环境氛围剧照 + 四向无界影院融底遮罩（clipToBounds 防止微缩放溢出底边出现硬线）
        Box(Modifier.fillMaxSize().clipToBounds()) {
            items.forEachIndexed { i, it ->
                val active = i == activeIdx
                val bgAlpha by animateFloatAsState(
                    targetValue = if (active) 1f else 0f,
                    animationSpec = tween(560),
                    label = "heroBgAlpha$i",
                )
                val bgScale by animateFloatAsState(
                    targetValue = if (active) 1.02f else 1.07f,
                    animationSpec = tween(720),
                    label = "heroBgScale$i",
                )
                if (bgAlpha > 0.005f || active) {
                    TvImage(
                        url = app.itemImageUrl(it, "Backdrop", 960),
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = bgAlpha
                                scaleX = bgScale
                                scaleY = bgScale
                            },
                    )
                }
            }

            // 影院氛围压暗 + 四向渐溶至 TvC.bg，与下方页面底色零接缝融合
            Box(Modifier.fillMaxSize().background(TvC.bg.copy(alpha = 0.44f)))
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to TvC.bg.copy(alpha = 0.76f),
                        0.24f to Color.Transparent,
                        0.52f to TvC.bg.copy(alpha = 0.36f),
                        0.78f to TvC.bg.copy(alpha = 0.88f),
                        0.93f to TvC.bg,
                        1f to TvC.bg,
                    )
                )
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.horizontalGradient(
                        0f to TvC.bg.copy(alpha = 0.92f),
                        0.18f to Color.Transparent,
                        0.82f to Color.Transparent,
                        1f to TvC.bg.copy(alpha = 0.92f),
                    )
                )
            )
        }

        // 3. 中央 3D 弧形货架（承载主焦点与遥控器 ←/→/OK/长按/↑/↓ 交互）
        Surface(
            onClick = { onDetail(cur) },
            onLongClick = { onMenu(cur) },
            interactionSource = interactionSource,
            shape = ClickableSurfaceDefaults.shape(TvR.lg),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1f, pressedScale = 1f),
            colors = ClickableSurfaceDefaults.colors(
                containerColor = Color.Transparent,
                focusedContainerColor = Color.Transparent,
                pressedContainerColor = Color.Transparent,
            ),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = TvDim.topBarH + TvSp.x8)
                .fillMaxWidth()
                .height(228.dp)
                .memo("home.hero", initial = true)
                .menuKey { onMenu(cur) }
                .onFocusChanged { f ->
                    if (f.hasFocus) {
                        onFocusTop()
                        scope.launch { whole.bringIntoView() }
                    }
                }
                .focusProperties {
                    rail?.let { up = it }
                }
                .onPreviewKeyEvent { ev ->
                    when (ev.key) {
                        Key.DirectionLeft -> {
                            if (n > 1) {
                                if (ev.type == KeyEventType.KeyDown) step(-1)
                                true
                            } else false
                        }
                        Key.DirectionRight -> {
                            if (n > 1) {
                                if (ev.type == KeyEventType.KeyDown) step(1)
                                true
                            } else false
                        }
                        else -> false
                    }
                },
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                for (slot in visibleSlots) {
                    key(slot) {
                        val itemIndex = ((slot % n) + n) % n
                        val item = items[itemIndex]
                        val distance = slot - animatedPos
                        val pose = shelfPose(distance, stridePx)
                        val centerWeight = (1f - abs(distance)).coerceIn(0f, 1f)
                        val cardScale = pose.scale * (1f + (focusLift - 1f) * centerWeight)
                        val isCenterCard = abs(distance) < 0.35f

                        Box(
                            Modifier
                                .zIndex(pose.zIndex)
                                .graphicsLayer {
                                    // Compose cameraDistance 11.5f ≈ 1840 * density px，与 bp-motion-kit 景深一致
                                    cameraDistance = 11.5f
                                    translationX = pose.translationX
                                    rotationY = pose.rotationY
                                    scaleX = cardScale
                                    scaleY = cardScale
                                    alpha = pose.alpha
                                }
                                .size(HeroCardW, HeroCardH)
                                .shadow(
                                    elevation = (6f + 18f * centerWeight).dp,
                                    shape = TvR.lg,
                                    ambientColor = Color.Black,
                                    spotColor = Color.Black,
                                )
                                .clip(TvR.lg)
                                .background(TvC.surface1)
                                .border(
                                    width = if (isCenterCard && isFocused) 2.dp else 1.dp,
                                    color = when {
                                        isCenterCard && isFocused -> TvC.focus
                                        isCenterCard -> Color(0x4DFFFFFF)
                                        else -> Color(0x26FFFFFF)
                                    },
                                    shape = TvR.lg,
                                ),
                        ) {
                            TvImage(app.itemImageUrl(item, "Backdrop", 960), Modifier.fillMaxSize())
                            // 侧立邻居卡随角度渐入环境暗影，突出中央主剧照的舞台聚光感
                            if (pose.eased > 0.02f) {
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.34f * pose.eased))
                                )
                            }
                            // 底部极细微高光过渡，增强剧照立体厚度
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            0f to Color(0x16FFFFFF),
                                            0.08f to Color.Transparent,
                                            0.78f to Color.Transparent,
                                            1f to Color(0x4A000000),
                                        )
                                    )
                            )
                        }
                    }
                }
            }
        }

        // 4. 中央悬浮片名、评分元数据与精巧指示条（无框无冗余按钮）
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = TvDim.safeH)
                .padding(bottom = TvSp.x16),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedContent(
                targetState = cur,
                transitionSpec = {
                    (fadeIn(tween(240)) + slideInVertically(tween(240)) { it / 5 })
                        .togetherWith(fadeOut(tween(140)))
                },
                label = "heroMeta",
            ) { film ->
                Column(
                    Modifier.widthIn(max = 640.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = film.name,
                        color = TvC.fg,
                        fontSize = 22.sp,
                        fontWeight = TvW.bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(TvSp.x4))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        film.rating?.takeIf { it > 0 }?.let {
                            TvText("★ %.1f".format(it), tvType.meta, TvC.acc, weight = TvW.semi)
                            Spacer(Modifier.width(TvSp.x8))
                        }
                        val metaLine = listOfNotNull(
                            film.year?.toString(),
                            film.genres.take(3).joinToString(" · ").takeIf { it.isNotEmpty() },
                            film.runtimeSecs.takeIf { !film.isSeries && it > 0 }?.let { "${(it / 60).toInt()} 分钟" },
                        ).joinToString(" · ")
                        if (metaLine.isNotEmpty()) {
                            TvText(metaLine, tvType.meta, TvC.fg2)
                        }
                    }
                }
            }

            Spacer(Modifier.height(TvSp.x12))

            // 指示条始终严格居中不跳动；聚焦提示柔隐于右侧安全区内
            Box(Modifier.fillMaxWidth().height(16.dp), contentAlignment = Alignment.Center) {
                if (n > 1) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x6),
                    ) {
                        repeat(n) { i ->
                            val active = i == activeIdx
                            val dotW by animateDpAsState(
                                targetValue = if (active) 20.dp else 5.dp,
                                animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
                                label = "heroDot$i",
                            )
                            Box(
                                Modifier
                                    .size(dotW, 4.dp)
                                    .clip(TvR.pill)
                                    .background(if (active) TvC.focus else TvC.fg.copy(alpha = 0.28f))
                            )
                        }
                    }
                }
                if (focusCueAlpha > 0.02f) {
                    TvText(
                        text = if (n > 1) "← → 切换 · 确认查看详情" else "确认查看详情",
                        size = 11.sp,
                        color = TvC.fg3.copy(alpha = 0.80f * focusCueAlpha),
                        modifier = Modifier.align(Alignment.CenterEnd),
                    )
                }
            }
        }
    }
}
