package xyz.linplayer.app.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpTween
import xyz.linplayer.app.ui.theme.tnum

/**
 * 网络图。
 *
 * ☠ **必须看 `painter.state`。** 只画 `AsyncImage` 不看 state 的话,骨架要么永不消失
 * 要么永不出现 —— 那正是历史故障「封面隐身」在 Compose 上的等价漏法
 * (旧栈是手抄卡片时漏了「解码完成 → 加就绪标记」这一步)。
 */
@Composable
fun NetImage(
    url: String?,
    desc: String?,
    m: Modifier = Modifier,
    corner: androidx.compose.ui.unit.Dp = LpRadius.card,
    scale: ContentScale = ContentScale.Crop,
    alignment: Alignment = Alignment.Center,
) {
    Box(m.clip(RoundedCornerShape(corner))) {
        if (url.isNullOrEmpty()) {
            // 没有地址就画一块占位底。**不画骨架** —— 骨架的意思是「在路上」,
            // 而这里是「压根没有」,两者在界面上必须能分开
            Box(Modifier.fillMaxSize().background(Lp.colors.s3))
            if (xyz.linplayer.shared.BuildConfig.DEBUG) {
                android.util.Log.w("LinPlayer", "图片地址为空(数据通道没就绪?)desc=$desc")
            }
            return@Box
        }
        val painter = rememberAsyncImagePainter(url)
        val state by painter.state.collectAsState()
        val ready = state is AsyncImagePainter.State.Success
        val alpha by animateFloatAsState(
            if (ready) 1f else 0f,
            lpTween(LpDuration.med, LpEasing.standardDecelerate),
            label = "imgIn",
        )
        if (!ready) Skeleton(Modifier.fillMaxSize(), corner)
        if (xyz.linplayer.shared.BuildConfig.DEBUG) {
            val st = state
            if (st is AsyncImagePainter.State.Error) android.util.Log.w(
                "LinPlayer", "图片加载失败 $url", st.result.throwable)
        }
        androidx.compose.foundation.Image(
            painter = painter, contentDescription = desc, contentScale = scale,
            alignment = alignment,
            modifier = Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha },
        )
    }
}

/**
 * 海报卡 / 横版卡(UI_MOBILE.md §4.3)。
 *
 * 一张卡最多同时表达五件事:封面 / 角标 / 观看进度 / 标题 / 副标题。
 * ★ **画质标签(4K/DV)整个去掉**【用户定 2026-07-28】——「没人会为了参数去看一部烂片」。
 */
@Composable
fun MediaCard(
    item: Item,
    imageUrl: String?,
    onOpen: () -> Unit,
    m: Modifier = Modifier,
    thumb: Boolean = false,
    /** 长按菜单项。**null = 这一处不给长按菜单**(跨服结果就是这样,理由见 §7.5)。 */
    menu: List<CardAction>? = null,
    showCaption: Boolean = true,
    /** 长按交给调用方(插件的 `onLongPress`)。[menu] 在时以菜单为准:同一块区域只能有一个长按。 */
    onLongPress: (() -> Unit)? = null,
) {
    val c = Lp.colors
    var menuOpen by remember { mutableStateOf(false) }
    val width = if (thumb) ThumbW else PosterW
    val corner = LpRadius.card
    val longAction: (() -> Unit)? = when {
        menu != null -> { { menuOpen = true } }
        onLongPress != null -> onLongPress
        else -> null
    }

    // 整卡读成一条:TalkBack 逐个念「图片」「标题」「年份」是噪音
    Column(m.width(width).semantics(mergeDescendants = true) { }) {
        Box {
            Box(
                Modifier.fillMaxWidth()
                    .aspectRatio(if (thumb) 16f / 9f else 2f / 3f)
                    .pressable(onClick = onOpen, onLongClick = longAction)
                    .clip(RoundedCornerShape(corner))
            ) {
                NetImage(imageUrl, item.name, Modifier.fillMaxSize(), corner = corner)

                // 角标:剧集 → 未看集数,全看完 → 打勾;电影 → 评分（克制语义色）
                Badge(item, Modifier.align(Alignment.TopEnd).padding(Sp.x6))

                // 播放进度:底部柔和暗幕 + 纯白细进度条
                if (item.progress > 0f) {
                    Box(
                        Modifier.align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(28.dp)
                            .background(
                                Brush.verticalGradient(listOf(Color.Transparent, Color(0xB3000000)))
                            )
                    )
                    Box(
                        Modifier.align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .padding(horizontal = Sp.x8, vertical = Sp.x8)
                            .height(2.5.dp)
                            .clip(RoundedCornerShape(R.pill))
                            .background(Color(0x40FFFFFF))
                    ) {
                        Box(
                            Modifier.fillMaxWidth(item.progress.coerceIn(0f, 1f))
                                .fillMaxSize()
                                .clip(RoundedCornerShape(R.pill))
                                .background(Color.White)
                        )
                    }
                }
            }
            if (menu != null) CardMenu(menuOpen, { menuOpen = false }, menu)
        }
        if (showCaption) {
            Spacer(Modifier.height(Sp.x6))
            val titleLines = UiPrefs.cardTitleLines.value.coerceIn(1, 2)
            Text(item.cardTitle, color = c.fg, fontSize = 13.sp, lineHeight = CapTitleLh,
                maxLines = titleLines, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
            item.cardSub?.let {
                Text(it, color = c.fg3, fontSize = 11.sp, lineHeight = CapSubLh, maxLines = 1,
                    modifier = Modifier.padding(top = 1.dp))
            }
        }
    }
}

/** 16:9 横版卡便捷封装（继续观看 / 剧集预览）。 */
@Composable
fun WideCard(
    item: Item,
    imageUrl: String?,
    onOpen: () -> Unit,
    m: Modifier = Modifier,
    menu: List<CardAction>? = null,
    showCaption: Boolean = true,
    onLongPress: (() -> Unit)? = null,
) = MediaCard(
    item = item,
    imageUrl = imageUrl,
    onOpen = onOpen,
    m = m,
    thumb = true,
    menu = menu,
    showCaption = showCaption,
    onLongPress = onLongPress,
)

private val BadgeBg = Color(0xB8101014)
private val BadgeBorder = Color(0x29FFFFFF)
private val BadgeGold = Color(0xFFD9AE5F)
private val BadgeShape = RoundedCornerShape(LpRadius.tag)
private val BadgeTextStyle = androidx.compose.ui.text.TextStyle(
    fontSize = 10.sp,
    fontWeight = FontWeight.SemiBold,
).tnum()

@Composable
private fun Badge(item: Item, m: Modifier) {
    val c = Lp.colors
    val showRating = UiPrefs.showRatingBadge.value
    when {
        item.isSeries && item.unplayed > 0 -> Box(
            m.clip(BadgeShape)
                .background(BadgeBg)
                .border(1.dp, BadgeBorder, BadgeShape)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(
                item.unplayed.toString(),
                color = Color.White,
                style = BadgeTextStyle,
            )
        }

        item.played -> Box(
            m.size(18.dp).clip(RoundedCornerShape(LpRadius.pill)).background(c.ok),
            contentAlignment = Alignment.Center,
        ) { Icon(LpIcons.check, "已看完", Modifier.size(11.dp), tint = Color.White) }

        showRating && !item.isSeries && item.rating != null -> Box(
            m.clip(BadgeShape)
                .background(BadgeBg)
                .border(1.dp, BadgeBorder, BadgeShape)
                .padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            Text(
                String.format("%.1f", item.rating),
                color = BadgeGold,
                style = BadgeTextStyle,
            )
        }
    }
}

/** 长按菜单一项。**这份定义是全站唯一的** —— 各页自己拼一套会长出不一致。 */
data class CardAction(val label: String, val danger: Boolean = false, val onClick: () -> Unit)

@Composable
private fun CardMenu(open: Boolean, onDismiss: () -> Unit, actions: List<CardAction>) {
    LpMenu(open, onDismiss) {
        actions.forEach { a ->
            LpMenuItem(a.label, { onDismiss(); a.onClick() }, danger = a.danger)
        }
    }
}


/*
 * 卡片文字区的高度。
 *
 * ☠ **必须按 sp 算出来,不能写死 dp。** 轨道高度是常量(LazyRow 嵌在 LazyColumn 里
 *   不给定高会每次测量重排整列),而卡下面两行字是 sp —— 系统字号调到 1.2 倍以上时,
 *   写死的 dp 就把副标题裁掉半行:「继续观看」里的 SxEy、库里的年份只剩上半截。
 *   这不是审美问题,是**两把不同的尺**被硬凑在一起。
 */
private val CapTitleLh = 17.sp
private val CapSubLh = 14.sp

@Composable
private fun captionHeight(): Dp = with(LocalDensity.current) {
    val lines = UiPrefs.cardTitleLines.value.coerceIn(1, 2)
    Sp.x6 + CapTitleLh.toDp() * lines + 1.dp + CapSubLh.toDp() + 2.dp
}

/** 一条轨道该多高 = 封面 + 文字区。**两处轨道(真卡 / 骨架)共用它**,否则骨架和真卡不等高。 */
@Composable
fun rowHeight(thumb: Boolean): Dp =
    (if (thumb) ThumbW * 9 / 16 else PosterW * 3 / 2) + captionHeight()

private val PosterW = 104.dp
private val ThumbW = 186.dp

/**
 * 横滑轨道。
 *
 * ☠ **高度必须是常量。** `LazyRow` 嵌在 `LazyColumn` 里而不给固定高度,
 * 会在每次测量时重新布局整列 —— 那是「首页滑不动」在 Compose 上的等价形态。
 */
@Composable
fun LpRow(
    title: String,
    items: List<Item>,
    imageUrl: (Item) -> String?,
    onOpen: (Item) -> Unit,
    m: Modifier = Modifier,
    thumb: Boolean = false,
    menu: ((Item) -> List<CardAction>)? = null,
    onMore: (() -> Unit)? = null,
) {
    Column(m.fillMaxWidth()) {
        RowHeader(title, onMore)
        LazyRow(
            Modifier.fillMaxWidth().height(rowHeight(thumb)),
            contentPadding = PaddingValues(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            // key + contentType:不给的话滚动时 item 复用会让 Coil 重复发请求
            items(items, key = { it.id }, contentType = { if (thumb) "thumb" else "poster" }) {
                MediaCard(it, imageUrl(it), { onOpen(it) }, thumb = thumb, menu = menu?.invoke(it))
            }
        }
    }
}

/** 骨架轨道:4 张空卡。**形状和真卡一致**。 */
@Composable
fun LpRowSkeleton(title: String? = null, thumb: Boolean = false, m: Modifier = Modifier) {
    Column(m.fillMaxWidth()) {
        if (title != null) RowHeader(title, null) else Box(Modifier.padding(Sp.x16)) {
            SkeletonLine(104.dp)
        }
        Row(
            Modifier.fillMaxWidth().height(rowHeight(thumb))
                .padding(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            repeat(4) {
                Column(Modifier.width(if (thumb) ThumbW else PosterW)) {
                    Skeleton(
                        Modifier.fillMaxWidth().aspectRatio(if (thumb) 16f / 9f else 2f / 3f),
                        corner = LpRadius.card,
                    )
                    Spacer(Modifier.height(Sp.x8))
                    SkeletonLine(78.dp)
                }
            }
        }
    }
}

/** 轨道标题（极简画廊无装饰竖条）。 */
@Composable
private fun RowHeader(title: String, onMore: (() -> Unit)?) {
    SectionTitle(title, trailing = if (onMore == null) null else ({
        Row(
            Modifier.pressable(onMore).padding(horizontal = Sp.x8, vertical = Sp.x6),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Dim3("更多")
            Icon(LpIcons.chevR, null, Modifier.size(15.dp), tint = Lp.colors.fg3)
        }
    }))
}
