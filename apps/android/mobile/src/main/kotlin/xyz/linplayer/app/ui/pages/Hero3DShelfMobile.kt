package xyz.linplayer.app.ui.pages

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.ui.components.NetImage
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.heroHeight
import xyz.linplayer.app.ui.theme.lpDuration
import xyz.linplayer.app.ui.theme.lpPressScale
import kotlin.math.abs

private const val HERO_AUTO_INTERVAL_MS = 8000L
private const val ART_MAX_W = 260f
private const val ART_MAX_H = 72f

/**
 * 移动端全幅沉浸式 Hero 舞台（MOBILE-UI-POLISH-SPEC §3.2(4)）：
 * - 去掉 3D 弧形小卡片，改为全出血背景封面 `HorizontalPager`，支持跟手横滑与背景视差切换
 * - 深浅双模式均平滑融入 `Lp.colors.bg`（深色纯黑融底，浅色轻霜护顶 + 克制融底）
 * - 浅色模式下为 PNG 艺术字底层叠一层柔和深色偏移阴影，保证白色 Logo 立体清晰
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
    val motionScale = LocalMotionScale.current
    val n = items.size
    val stageH = heroHeight()

    val virtualCount = if (n >= 2) n * 400 else 1
    val initialPage = if (n >= 2) n * 200 else 0
    val pagerState = rememberPagerState(initialPage = initialPage, pageCount = { virtualCount })
    val activeIdx = ((pagerState.currentPage % n) + n) % n
    val cur = items[activeIdx]

    var autoResetTick by remember { mutableIntStateOf(0) }

    fun scrollToItem(targetIdx: Int) {
        if (n < 2) return
        autoResetTick++
        val delta = ((targetIdx - activeIdx + n + n / 2) % n) - n / 2
        val targetPage = (pagerState.currentPage + delta).coerceIn(0, virtualCount - 1)
        scope.launch {
            if (motionScale <= 0f) {
                pagerState.scrollToPage(targetPage)
            } else {
                pagerState.animateScrollToPage(targetPage, animationSpec = LpSpring.smooth())
            }
        }
    }

    // 8 秒自动轮播；用户手势滑动时暂停，交互后重新计时
    LaunchedEffect(pagerState.isScrollInProgress, n, autoResetTick, motionScale) {
        if (pagerState.isScrollInProgress || n < 2) return@LaunchedEffect
        while (true) {
            delay(HERO_AUTO_INTERVAL_MS)
            val nextPage = (pagerState.currentPage + 1).coerceAtMost(virtualCount - 1)
            if (motionScale <= 0f) {
                pagerState.scrollToPage(nextPage)
            } else {
                pagerState.animateScrollToPage(nextPage, animationSpec = LpSpring.gentle())
            }
        }
    }

    // 错落前景进场动画（TV Banner 风格：ArtLogo -> 元信息 -> 快捷操作依次错落淡入滑入）
    var reveal by remember(activeIdx) { mutableStateOf(false) }
    LaunchedEffect(activeIdx) {
        reveal = false
        if (motionScale > 0f) delay(36)
        reveal = true
    }

    val logoAlpha by animateFloatAsState(
        targetValue = if (reveal) 1f else 0f,
        animationSpec = if (motionScale <= 0f) snap() else LpSpring.smooth(),
        label = "heroLogoA",
    )
    val logoShift by animateFloatAsState(
        targetValue = if (reveal) 0f else 18f,
        animationSpec = if (motionScale <= 0f) snap() else LpSpring.smooth(),
        label = "heroLogoY",
    )
    val metaAlpha by animateFloatAsState(
        targetValue = if (reveal) 1f else 0f,
        animationSpec = if (motionScale <= 0f) snap() else LpSpring.gentle(),
        label = "heroMetaA",
    )
    val metaShift by animateFloatAsState(
        targetValue = if (reveal) 0f else 24f,
        animationSpec = if (motionScale <= 0f) snap() else LpSpring.gentle(),
        label = "heroMetaY",
    )

    val metaInDur = lpDuration(LpDuration.med)
    val metaOutDur = lpDuration(LpDuration.fast)

    val verticalStops = remember(c.isDark, c.bg) {
        if (c.isDark) {
            arrayOf(
                0.00f to Color.Black.copy(alpha = 0.45f),
                0.24f to Color.Transparent,
                0.46f to Color.Transparent,
                0.72f to c.bg.copy(alpha = 0.52f),
                0.90f to c.bg.copy(alpha = 0.88f),
                1.00f to c.bg,
            )
        } else {
            arrayOf(
                0.00f to c.bg.copy(alpha = 0.42f),
                0.20f to Color.Transparent,
                0.58f to Color.Transparent,
                0.78f to c.bg.copy(alpha = 0.65f),
                0.93f to c.bg.copy(alpha = 0.94f),
                1.00f to c.bg,
            )
        }
    }

    Column(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(stageH)
                .graphicsLayer {
                    // 仅在 draw 阶段读滚动偏移，零重组
                    val off = if (list.firstVisibleItemIndex == 0) {
                        list.firstVisibleItemScrollOffset.toFloat()
                    } else {
                        stageH.toPx()
                    }
                    translationY = off * 0.36f
                    alpha = (1f - off / (stageH.toPx() * 0.88f)).coerceIn(0f, 1f)
                }
                .clipToBounds()
                .background(c.bg)
        ) {
            // 1. 全幅背景封面 HorizontalPager + 水平视差过渡
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                beyondViewportPageCount = 1,
                key = { it },
            ) { page ->
                val itemIdx = ((page % n) + n) % n
                val item = items[itemIdx]
                Box(
                    Modifier
                        .fillMaxSize()
                        .clipToBounds()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { onDetail(item) },
                        )
                ) {
                    NetImage(
                        url = app.itemImageUrl(item, "Backdrop", 960),
                        desc = item.cardTitle,
                        m = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                val pageOffset = (pagerState.currentPage - page) + pagerState.currentPageOffsetFraction
                                val focus = (1f - abs(pageOffset).coerceIn(0f, 1f))
                                val zoom = 1.02f + 0.04f * focus
                                translationX = -pageOffset * size.width * 0.26f
                                scaleX = zoom
                                scaleY = zoom
                            },
                        corner = LpRadius.none,
                        scale = ContentScale.Crop,
                    )
                }
            }

            // 2. 双模式主题融底渐变（深色暗幕融黑，浅色轻霜护顶 + 克制融灰）
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Brush.verticalGradient(colorStops = verticalStops))
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.horizontalGradient(
                            0.00f to c.bg.copy(alpha = if (c.isDark) 0.36f else 0.22f),
                            0.45f to Color.Transparent,
                        )
                    )
            )

            // 3. 前景 ArtLogo / 片名 + 元信息 + 指示条（跟随主题色）
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = Sp.x20)
                    .padding(bottom = Sp.x16)
                    .graphicsLayer {
                        val dragFade = 1f - abs(pagerState.currentPageOffsetFraction).coerceIn(0f, 1f) * 0.55f
                        alpha = dragFade
                    },
            ) {
                AnimatedContent(
                    targetState = cur,
                    transitionSpec = {
                        (fadeIn(tween(metaInDur)) + slideInVertically(tween(metaInDur)) { it / 8 })
                            .togetherWith(fadeOut(tween(metaOutDur)))
                    },
                    label = "heroMobileForeground",
                ) { film ->
                    Column(Modifier.fillMaxWidth()) {
                        Box(
                            Modifier.graphicsLayer {
                                alpha = logoAlpha
                                translationY = logoShift
                            }
                        ) {
                            HeroArtTitle(app.itemImageUrl(film, "Logo", 280), film.cardTitle)
                        }

                        Spacer(Modifier.height(Sp.x8))

                        Row(
                            modifier = Modifier.graphicsLayer {
                                alpha = metaAlpha
                                translationY = metaShift
                            },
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

                        Spacer(Modifier.height(Sp.x12))

                        if (n > 1) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        alpha = metaAlpha
                                        translationY = metaShift * 1.2f
                                    },
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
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
                                                .clip(RoundedCornerShape(LpRadius.pill))
                                                .background(if (active) c.fg else c.fg.copy(alpha = 0.30f))
                                                .pressable({ scrollToItem(i) })
                                        )
                                    }
                                }
                            }
                        }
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
        val logoMod = Modifier
            .widthIn(max = ART_MAX_W.dp)
            .size(w.dp, h.dp)
        if (!c.isDark) {
            Box(logoMod) {
                Image(
                    painter = painter,
                    contentDescription = null,
                    modifier = Modifier
                        .matchParentSize()
                        .offset(y = 1.5.dp)
                        .alpha(0.45f),
                    contentScale = ContentScale.Fit,
                    alignment = Alignment.CenterStart,
                    colorFilter = ColorFilter.tint(Color.Black),
                )
                Image(
                    painter = painter,
                    contentDescription = fallback,
                    modifier = Modifier.matchParentSize(),
                    contentScale = ContentScale.Fit,
                    alignment = Alignment.CenterStart,
                )
            }
        } else {
            Image(
                painter = painter,
                contentDescription = fallback,
                modifier = logoMod,
                contentScale = ContentScale.Fit,
                alignment = Alignment.CenterStart,
            )
        }
    } else {
        Text(
            text = fallback,
            color = c.fg,
            style = Lp.type.display.copy(fontSize = 24.sp, lineHeight = 29.sp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
