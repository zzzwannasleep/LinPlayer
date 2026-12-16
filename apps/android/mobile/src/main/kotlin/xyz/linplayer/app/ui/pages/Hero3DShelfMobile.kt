package xyz.linplayer.app.ui.pages

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.ui.components.NetImage
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.heroHeight
import xyz.linplayer.app.ui.theme.lpDuration
import xyz.linplayer.app.ui.theme.lpTween
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sign

private const val HERO_AUTO_INTERVAL_MS = 8000L
private const val HERO_FLICK_VELOCITY_PX = 420f
private const val ART_MAX_W = 280f
private const val ART_MAX_H = 74f

/**
 * 3D 弧形货架单张姿态（移植自 TV 端 `Hero3DShelf.kt`）：
 * 中央正面全尺寸，左右沿 Y 轴侧立 ±64°、缩小至 0.76、柔和退隐并按 Z 轴层次自然错落叠放。
 */
private data class MobileShelfPose(
    val scale: Float,
    val rotationY: Float,
    val alpha: Float,
    val eased: Float,
    val translationX: Float,
    val zIndex: Float,
)

private fun mobileShelfPose(distance: Float, stridePx: Float): MobileShelfPose {
    val absD = abs(distance)
    val d = distance.coerceIn(-1f, 1f)
    val amount = abs(d)
    val eased = amount * amount * (3f - 2f * amount) // smoothstep
    val outer = (absD - 1f).coerceIn(0f, 1.5f)
    val scale = (1f - 0.24f * eased - 0.10f * outer).coerceAtLeast(0.56f)
    val rotationY = -sign(distance) * 64f * eased
    val alpha = (1f - 0.18f * amount - 0.44f * outer).coerceIn(0f, 1f)
    val xUnit = if (absD <= 1f) distance else sign(distance) * (1f + (absD - 1f) * 0.54f)
    return MobileShelfPose(
        scale = scale,
        rotationY = rotationY,
        alpha = alpha,
        eased = eased,
        translationX = xUnit * stridePx,
        zIndex = 10f - absD,
    )
}

/**
 * 移动端无界全出血 3D 弧形货架 Hero 舞台：
 * - 全出血环境氛围剧照 + 柔和渐溶至页面底色 `Lp.colors.bg`（零硬边）
 * - 触摸水平拖拽 + 速度/位移物理弹簧吸附（`LpSpring.smooth()`）
 * - 8 秒自动轮播（拖拽时暂停，手动交互后重新计时）
 * - 底部 `AnimatedContent` 平滑切换艺术字片名 / 元信息 + 极简指示条
 */
@Composable
internal fun Hero3DShelfMobile(
    items: List<Item>,
    list: LazyListState,
    onDetail: (Item) -> Unit,
) {
    if (items.isEmpty()) return
    val app = LocalApp.current
    val c = Lp.colors
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val motionScale = LocalMotionScale.current
    val n = items.size
    val stageH = heroHeight()

    val positionAnim = remember(n) { Animatable(0f) }
    var isDragging by remember { mutableStateOf(false) }
    var autoResetTick by remember { mutableIntStateOf(0) }

    val currentPos = positionAnim.value
    val centerSlot = currentPos.roundToInt()
    val activeIdx = ((centerSlot % n) + n) % n
    val cur = items[activeIdx]

    fun animateToSlot(targetSlot: Int) {
        val clamped = if (n >= 3) targetSlot else targetSlot.coerceIn(0, (n - 1).coerceAtLeast(0))
        autoResetTick++
        scope.launch {
            if (motionScale <= 0f) {
                positionAnim.snapTo(clamped.toFloat())
            } else {
                positionAnim.animateTo(clamped.toFloat(), animationSpec = LpSpring.smooth())
            }
        }
    }

    // 8 秒自动推进；拖拽时暂停，手动切换后重置倒计时
    LaunchedEffect(isDragging, n, autoResetTick, motionScale) {
        if (isDragging || n < 2) return@LaunchedEffect
        while (true) {
            delay(HERO_AUTO_INTERVAL_MS)
            val next = if (n >= 3) positionAnim.value.roundToInt() + 1 else (positionAnim.value.roundToInt() + 1) % n
            if (motionScale <= 0f) {
                positionAnim.snapTo(next.toFloat())
            } else {
                positionAnim.animateTo(next.toFloat(), animationSpec = LpSpring.smooth())
            }
        }
    }

    val visibleSlots = when {
        n == 1 -> 0..0
        n == 2 -> 0..1
        else -> (centerSlot - 2)..(centerSlot + 2)
    }

    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val metaInDur = lpDuration(LpDuration.med)
    val metaOutDur = lpDuration(LpDuration.fast)

    Box(
        Modifier
            .fillMaxWidth()
            .height(stageH)
            .graphicsLayer {
                // 仅在 draw 阶段读滚动偏移，零重组
                val off = if (list.firstVisibleItemIndex == 0)
                    list.firstVisibleItemScrollOffset.toFloat() else stageH.toPx()
                translationY = off * 0.36f
                alpha = (1f - off / (stageH.toPx() * 0.88f)).coerceIn(0f, 1f)
            }
            .clipToBounds()
            .background(c.bg)
    ) {
        // 1. 全出血环境氛围背景图 + 无界融底遮罩
        Box(Modifier.fillMaxSize().clipToBounds()) {
            items.forEachIndexed { i, item ->
                val active = i == activeIdx
                val bgAlpha by animateFloatAsState(
                    targetValue = if (active) 1f else 0f,
                    animationSpec = lpTween(LpDuration.slow, LpEasing.standard),
                    label = "heroBgAlpha$i",
                )
                val bgScale by animateFloatAsState(
                    targetValue = if (active) 1.03f else 1.08f,
                    animationSpec = lpTween(LpDuration.slow + 140, LpEasing.standard),
                    label = "heroBgScale$i",
                )
                if (bgAlpha > 0.005f || active) {
                    NetImage(
                        url = app.itemImageUrl(item, "Backdrop", 720),
                        desc = null,
                        m = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = bgAlpha
                                scaleX = bgScale
                                scaleY = bgScale
                            },
                        corner = R.none,
                        scale = ContentScale.Crop,
                    )
                }
            }

            // 影院氛围压暗 + 四向渐溶至 c.bg（纯黑 / 纯白画廊零接缝）
            Box(
                Modifier
                    .fillMaxSize()
                    .background(c.bg.copy(alpha = if (c.isDark) 0.42f else 0.28f))
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.00f to c.bg.copy(alpha = if (c.isDark) 0.72f else 0.56f),
                            0.22f to Color.Transparent,
                            0.50f to c.bg.copy(alpha = if (c.isDark) 0.32f else 0.42f),
                            0.76f to c.bg.copy(alpha = 0.88f),
                            0.94f to c.bg,
                            1.00f to c.bg,
                        )
                    )
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0.00f to c.bg.copy(alpha = 0.72f),
                            0.18f to Color.Transparent,
                            0.82f to Color.Transparent,
                            1.00f to c.bg.copy(alpha = 0.72f),
                        )
                    )
            )
        }

        // 2. 中央 3D 弧形货架（支持触摸水平拖拽 + 速度/位移弹簧吸附）
        BoxWithConstraints(
            Modifier
                .align(Alignment.TopCenter)
                .padding(top = statusTop + Dim.topBar + Sp.x10)
                .fillMaxWidth()
                .height((stageH - statusTop - Dim.topBar - 148.dp).coerceIn(168.dp, 260.dp)),
            contentAlignment = Alignment.Center,
        ) {
            val cardW = (maxWidth * 0.68f).coerceIn(216.dp, 340.dp)
            val cardH = cardW * 9f / 16f
            val stridePx = with(density) { (cardW * 0.62f).toPx() }
            val dragSpanPx = stridePx.coerceAtLeast(120f)

            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(n, dragSpanPx, motionScale) {
                        if (n < 2) return@pointerInput
                        var tracker: VelocityTracker? = null
                        var dragStartSlot = 0
                        detectHorizontalDragGestures(
                            onDragStart = {
                                isDragging = true
                                dragStartSlot = positionAnim.value.roundToInt()
                                tracker = VelocityTracker()
                                scope.launch { positionAnim.stop() }
                            },
                            onHorizontalDrag = { change, dragAmount ->
                                change.consume()
                                tracker?.addPosition(change.uptimeMillis, change.position)
                                val next = positionAnim.value - dragAmount / dragSpanPx
                                val clamped = if (n >= 3) next else next.coerceIn(-0.18f, (n - 1) + 0.18f)
                                scope.launch { positionAnim.snapTo(clamped) }
                            },
                            onDragCancel = {
                                isDragging = false
                                tracker = null
                                animateToSlot(positionAnim.value.roundToInt())
                            },
                            onDragEnd = {
                                val vx = tracker?.calculateVelocity()?.x ?: 0f
                                tracker = null
                                isDragging = false
                                val pos = positionAnim.value
                                val target = when {
                                    abs(vx) > HERO_FLICK_VELOCITY_PX -> {
                                        if (vx < 0f) maxOf(dragStartSlot + 1, ceil(pos).toInt())
                                        else minOf(dragStartSlot - 1, floor(pos).toInt())
                                    }
                                    else -> pos.roundToInt()
                                }
                                animateToSlot(target)
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                for (slot in visibleSlots) {
                    key(slot) {
                        val itemIndex = ((slot % n) + n) % n
                        val item = items[itemIndex]
                        val distance = slot - currentPos
                        val pose = mobileShelfPose(distance, stridePx)
                        val centerWeight = (1f - abs(distance)).coerceIn(0f, 1f)
                        val isCenterCard = abs(distance) < 0.35f
                        val cardShape = RoundedCornerShape(R.lg)

                        Box(
                            Modifier
                                .zIndex(pose.zIndex)
                                .graphicsLayer {
                                    cameraDistance = 11.5f
                                    translationX = pose.translationX
                                    rotationY = pose.rotationY
                                    scaleX = pose.scale
                                    scaleY = pose.scale
                                    alpha = pose.alpha
                                }
                                .size(cardW, cardH)
                                .shadow(
                                    elevation = (4f + 16f * centerWeight).dp,
                                    shape = cardShape,
                                    ambientColor = Color.Black,
                                    spotColor = Color.Black,
                                )
                                .clip(cardShape)
                                .background(c.s1)
                                .border(
                                    width = Dim.hairline,
                                    color = if (isCenterCard) c.line2 else c.line,
                                    shape = cardShape,
                                )
                                .pressable({
                                    if (isCenterCard) onDetail(item) else animateToSlot(slot)
                                })
                        ) {
                            NetImage(
                                url = app.itemImageUrl(item, "Backdrop", 720),
                                desc = item.cardTitle,
                                m = Modifier.fillMaxSize(),
                                corner = R.lg,
                                scale = ContentScale.Crop,
                            )
                            // 侧立邻居卡随角度渐入环境暗影，突出中央主剧照聚光感
                            if (pose.eased > 0.02f) {
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = 0.34f * pose.eased))
                                )
                            }
                            // 顶部微高光 + 底部微压暗，增加剧照卡片厚度
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            0f to Color(0x14FFFFFF),
                                            0.10f to Color.Transparent,
                                            0.78f to Color.Transparent,
                                            1f to Color(0x45000000),
                                        )
                                    )
                            )
                        }
                    }
                }
            }
        }

        // 3. 底部居中片名（艺术字优先）+ 元信息 + 极简指示条
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = Sp.x20)
                .padding(bottom = Sp.x16),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AnimatedContent(
                targetState = cur,
                transitionSpec = {
                    (fadeIn(androidx.compose.animation.core.tween(metaInDur)) +
                        slideInVertically(androidx.compose.animation.core.tween(metaInDur)) { it / 6 })
                        .togetherWith(fadeOut(androidx.compose.animation.core.tween(metaOutDur)))
                },
                label = "heroMobileMeta",
            ) { film ->
                Column(
                    Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    HeroArtTitle(app.imageUrl(film.id, "Logo", 240), film.cardTitle)
                    Spacer(Modifier.height(Sp.x8))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        film.rating?.takeIf { it > 0 }?.let { r ->
                            Text(
                                text = "★ %.1f".format(r),
                                color = c.gold,
                                style = Lp.type.metaNum.copy(fontWeight = FontWeight.SemiBold),
                            )
                        }
                        val metaLine = listOfNotNull(
                            film.year?.toString(),
                            film.genres.take(2).joinToString(" · ").takeIf { it.isNotEmpty() },
                        ).joinToString(" · ")
                        if (metaLine.isNotEmpty()) {
                            Text(
                                text = metaLine,
                                color = c.fg2,
                                style = Lp.type.meta,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            if (n > 1) {
                Spacer(Modifier.height(Sp.x12))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    repeat(n) { i ->
                        val active = i == activeIdx
                        val dotW by animateDpAsState(
                            targetValue = if (active) 18.dp else 5.dp,
                            animationSpec = LpSpring.snappy(),
                            label = "heroMobileDot$i",
                        )
                        Box(
                            Modifier
                                .size(dotW, 4.dp)
                                .clip(RoundedCornerShape(R.pill))
                                .background(if (active) c.fg else c.fg.copy(alpha = 0.28f))
                                .pressable({
                                    val target = if (n >= 3) {
                                        val delta = ((i - activeIdx + n + n / 2) % n) - n / 2
                                        centerSlot + delta
                                    } else i
                                    animateToSlot(target)
                                })
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroArtTitle(logoUrl: String?, fallback: String) {
    val c = Lp.colors
    val painter = rememberAsyncImagePainter(logoUrl)
    val st by painter.state.collectAsState()
    val sz = painter.intrinsicSize
    if (st is AsyncImagePainter.State.Success) {
        val (w, h) = artLogoSize(sz.width, sz.height, ART_MAX_W, ART_MAX_H)
        Image(
            painter = painter,
            contentDescription = fallback,
            modifier = Modifier.size(w.dp, h.dp),
            contentScale = ContentScale.Fit,
        )
    } else {
        Text(
            text = fallback,
            color = c.fg,
            style = Lp.type.display.copy(fontSize = 24.sp, lineHeight = 29.sp),
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
