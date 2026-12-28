package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.LpTag
import xyz.linplayer.app.ui.components.NetImage
import xyz.linplayer.app.ui.components.dissolve
import xyz.linplayer.app.ui.components.lpMediaGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpPressScale
import xyz.linplayer.app.ui.theme.tnum

/* ───────────────────────────── 浮动顶栏按钮 ───────────────────────────── */

@Composable
internal fun DetailGlassIconButton(
    icon: ImageVector,
    desc: String,
    onClick: () -> Unit,
) {
    val src = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .size(40.dp)
            .lpPressScale(src, pressedScale = 0.92f)
            .lpMediaGlass(shape = CircleShape, border = true, blurRadius = 18.dp)
            .clickable(interactionSource = src, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = desc,
            modifier = Modifier.size(20.dp),
            tint = Lp.colors.fg,
        )
    }
}

/* ───────────────────────────── 头部 ───────────────────────────── */

/**
 * 详情页主封面图：优先使用与首页/列表卡片同源一致的 `Primary` 封面；
 * 若服务端该条目缺失 `Primary`（加载失败），自动回退到 `Backdrop`，避免永久骨架屏。
 */
@Composable
private fun DetailCoverImage(
    app: AppState,
    d: JsonObject?,
    itemId: String,
    modifier: Modifier = Modifier,
) {
    val primaryUrl = app.detailImageUrl(d, itemId, "Primary", 720)
    val backdropUrl = app.detailImageUrl(d, itemId, "Backdrop", 720)
    var useFallback by remember(itemId, primaryUrl) { mutableStateOf(false) }
    val url = if (!useFallback) primaryUrl else backdropUrl

    val painter = rememberAsyncImagePainter(url)
    val state by painter.state.collectAsState()
    LaunchedEffect(state, primaryUrl, backdropUrl) {
        if (state is AsyncImagePainter.State.Error && !useFallback && backdropUrl != null && backdropUrl != primaryUrl) {
            useFallback = true
        }
    }
    NetImage(
        url = url,
        desc = null,
        m = modifier,
        corner = LpRadius.none,
        scale = ContentScale.Crop,
        alignment = Alignment.TopCenter,
    )
}

/**
 * 剧 / 影顶部全宽大图（纯移动竖屏：无左侧叠放小海报）。
 * 深浅双模式统一采用与首页 Hero 一致的主题融底渐变，底部居中放置艺术字 Logo 或 Display 标题。
 */
@Composable
internal fun SeriesHero(
    app: AppState,
    itemId: String,
    d: JsonObject?,
    heroHeight: androidx.compose.ui.unit.Dp,
    list: LazyListState,
) {
    val c = Lp.colors
    val title = d.str("name") ?: ""
    val tagline = d.str("tagline")?.takeIf { it.isNotBlank() }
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
                0.00f to c.bg.copy(alpha = 0.40f),
                0.20f to Color.Transparent,
                0.58f to Color.Transparent,
                0.78f to c.bg.copy(alpha = 0.65f),
                0.93f to c.bg.copy(alpha = 0.94f),
                1.00f to c.bg,
            )
        }
    }

    Box(
        Modifier
            .fillMaxWidth()
            .height(heroHeight)
            .clipToBounds()
            .background(c.bg),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    val off = if (list.firstVisibleItemIndex == 0) {
                        list.firstVisibleItemScrollOffset.toFloat()
                    } else {
                        heroHeight.toPx()
                    }
                    translationY = off * 0.35f
                },
        ) {
            DetailCoverImage(
                app = app,
                d = d,
                itemId = itemId,
                modifier = Modifier.fillMaxSize(),
            )
        }
        // 双模式统一主题融底渐变（顶部浅色轻霜托住深色状态栏，深色轻暗幕，底部平滑融入 c.bg）
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(colorStops = verticalStops)),
        )

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = Sp.x20, vertical = Sp.x4),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val logoUrl = d.str("logo_url")?.takeIf { it.isNotBlank() }?.let { app.proxiedImage(it, 240) }
                ?: app.imageUrl(itemId, "Logo", 240)
            DetailArtTitle(
                logoUrl = logoUrl,
                fallback = title,
            )
            if (tagline != null) {
                Spacer(Modifier.height(Sp.x6))
                Text(
                    text = tagline,
                    color = c.fg2,
                    style = Lp.type.meta,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 剧 / 影居中艺术字（成功加载 Logo 时在其下方展示条目名称；取不到 Logo 时回落为 Display 排版标题）。 */
@Composable
private fun DetailArtTitle(
    logoUrl: String?,
    fallback: String,
) {
    val c = Lp.colors
    val painter = rememberAsyncImagePainter(logoUrl)
    val st by painter.state.collectAsState()
    val sz = painter.intrinsicSize
    if (st is AsyncImagePainter.State.Success) {
        val ar = if (sz.width > 0f && sz.height > 0f && sz.width.isFinite() && sz.height.isFinite()) {
            sz.width / sz.height
        } else {
            3f
        }
        val maxW = 260f
        val maxH = 74f
        val h = minOf(maxH, maxW / ar)
        val w = h * ar
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(w.dp, h.dp)) {
                // 双模式可读性保护：浅色模式用柔暗投影托住浅色 Logo，深色模式用轻白晕托住深色 Logo
                Image(
                    painter = painter,
                    contentDescription = null,
                    modifier = Modifier
                        .matchParentSize()
                        .offset(y = if (!c.isDark) 1.5.dp else 0.5.dp)
                        .alpha(if (!c.isDark) 0.45f else 0.28f),
                    contentScale = ContentScale.Fit,
                    colorFilter = ColorFilter.tint(if (!c.isDark) Color.Black else Color.White),
                )
                Image(
                    painter = painter,
                    contentDescription = fallback,
                    modifier = Modifier.matchParentSize(),
                    contentScale = ContentScale.Fit,
                )
            }
            if (fallback.isNotBlank()) {
                Spacer(Modifier.height(Sp.x8))
                Text(
                    text = fallback,
                    color = c.fg,
                    style = Lp.type.section,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    } else if (fallback.isNotBlank()) {
        Text(
            text = fallback,
            color = c.fg,
            style = Lp.type.display,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 单行居中 Meta：年份 · 香槟金评分（tnum）· 时长/集数 · 香槟金 4K/HDR 标。 */
@Composable
internal fun SeriesMetaLine(
    d: JsonObject?,
    isSeries: Boolean,
    videoBadges: List<String>,
) {
    val c = Lp.colors
    val year = d.long("year")?.toString()
    val rating = d.dbl("rating")?.takeIf { it > 0 }
    val epCount = d.long("child_count")?.takeIf { it > 0 && isSeries }
    val runtime = d.dbl("runtime_secs")?.takeIf { it > 0 && !isSeries }

    if (year == null && rating == null && epCount == null && runtime == null && videoBadges.isEmpty()) return

    Row(
        modifier = Modifier.fillMaxWidth().padding(top = Sp.x8),
        horizontalArrangement = Arrangement.spacedBy(Sp.x8, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        var hasBefore = false
        if (year != null) {
            Text(year, color = c.fg2, style = Lp.type.metaNum)
            hasBefore = true
        }
        if (rating != null) {
            if (hasBefore) MetaDot()
            Text(
                text = "★ %.1f".format(rating),
                color = c.gold,
                style = Lp.type.metaNum.copy(fontWeight = FontWeight.SemiBold),
            )
            hasBefore = true
        }
        if (epCount != null) {
            if (hasBefore) MetaDot()
            Text("共 $epCount 集", color = c.fg2, style = Lp.type.metaNum)
            hasBefore = true
        } else if (runtime != null) {
            if (hasBefore) MetaDot()
            Text(fmtDur(runtime), color = c.fg2, style = Lp.type.metaNum)
            hasBefore = true
        }
        videoBadges.forEach { badge ->
            LpTag(badge, gold = true)
        }
    }
}

@Composable
private fun MetaDot() {
    Text("·", color = Lp.colors.fg3, style = Lp.type.meta)
}

/**
 * 单集头部：满宽 16:9 剧照 + 居中毛玻璃播放图标 + 剧集标题 / Meta（tnum） / 细进度条。
 */
@Composable
internal fun EpisodeHero(
    app: AppState,
    itemId: String,
    d: JsonObject?,
    list: LazyListState,
    videoBadges: List<String>,
    onSeries: () -> Unit,
    onPlay: () -> Unit,
    onLongPlay: () -> Unit,
) {
    val c = Lp.colors
    val runtime = d.dbl("runtime_secs") ?: 0.0
    val resume = d.dbl("resume_secs") ?: 0.0
    val rating = d.dbl("rating")?.takeIf { it > 0 }
    val epCode = listOfNotNull(
        d.long("season_no")?.let { "S%02d".format(it) },
        d.long("episode_no")?.let { "E%02d".format(it) },
    ).joinToString("")

    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val off = if (list.firstVisibleItemIndex == 0) {
                            list.firstVisibleItemScrollOffset.toFloat()
                        } else {
                            size.height
                        }
                        translationY = off * 0.30f
                    }
                    .dissolve(0.65f, 0.99f),
            ) {
                DetailCoverImage(
                    app = app,
                    d = d,
                    itemId = itemId,
                    modifier = Modifier.fillMaxSize(),
                )
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(
                            0.00f to if (c.isDark) Color.Black.copy(alpha = 0.45f) else c.bg.copy(alpha = 0.40f),
                            0.30f to Color.Transparent,
                            1.00f to Color.Transparent,
                        ),
                    ),
                )
            }

            // 居中毛玻璃播放图标（短按起播、长按切内核）
            val playShape = RoundedCornerShape(LpRadius.pill)
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(56.dp)
                    .lpMediaGlass(shape = playShape, border = true, blurRadius = 18.dp)
                    .pressable(onClick = onPlay, onLongClick = onLongPlay),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    LpIcons.play,
                    contentDescription = "播放",
                    modifier = Modifier.size(24.dp),
                    tint = c.fg,
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Sp.x16, end = Sp.x16, top = Sp.x8),
        ) {
            d.str("series_name")?.takeIf { it.isNotBlank() }?.let { seriesName ->
                val linked = !d.str("series_id").isNullOrBlank()
                Row(
                    modifier = if (linked) {
                        Modifier.clip(RoundedCornerShape(LpRadius.tag)).pressable(onSeries)
                            .padding(vertical = Sp.x2)
                    } else {
                        Modifier.padding(vertical = Sp.x2)
                    },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = seriesName,
                        color = c.fg2,
                        style = Lp.type.meta.copy(fontWeight = FontWeight.Medium),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (linked) {
                        Icon(
                            LpIcons.chevR,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = c.fg3,
                        )
                    }
                }
                Spacer(Modifier.height(Sp.x2))
            }

            Text(
                text = d.str("name") ?: "",
                color = c.fg,
                style = Lp.type.title,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Spacer(Modifier.height(Sp.x6))

            Row(
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                var hasBefore = false
                if (epCode.isNotEmpty()) {
                    Text(
                        text = epCode,
                        color = c.fg,
                        style = Lp.type.metaNum.copy(fontWeight = FontWeight.SemiBold),
                    )
                    hasBefore = true
                }
                if (runtime > 0) {
                    if (hasBefore) MetaDot()
                    Text(fmtDur(runtime), color = c.fg2, style = Lp.type.metaNum)
                    hasBefore = true
                }
                if (rating != null) {
                    if (hasBefore) MetaDot()
                    Text(
                        text = "★ %.1f".format(rating),
                        color = c.gold,
                        style = Lp.type.metaNum.copy(fontWeight = FontWeight.SemiBold),
                    )
                    hasBefore = true
                }
                if (resume > 0 && runtime > resume) {
                    if (hasBefore) MetaDot()
                    Text("还剩 ${fmtDur(runtime - resume)}", color = c.fg3, style = Lp.type.metaNum)
                }
                videoBadges.forEach { badge ->
                    LpTag(badge, gold = true)
                }
            }

            // 已看一半时的细进度条
            if (runtime > 0 && resume > 0) {
                Spacer(Modifier.height(Sp.x10))
                val progress = (resume / runtime).toFloat().coerceIn(0f, 1f)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(3.dp)
                        .clip(RoundedCornerShape(LpRadius.pill))
                        .background(c.s3),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(progress)
                            .height(3.dp)
                            .clip(RoundedCornerShape(LpRadius.pill))
                            .background(c.primaryBg),
                    )
                }
            }
        }
    }
}

