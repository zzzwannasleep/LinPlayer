package xyz.linplayer.app.ui.pages

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.BlockBox
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.EmptyState
import xyz.linplayer.app.ui.components.ErrorState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.NetImage
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.components.rememberScrolled
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpTween
import xyz.linplayer.app.ui.theme.tnum

/*
 * 发现族两页:排行榜 · 追剧日历。
 * 极简画廊风（Monochrome Gallery）：纯黑/纯白底面、无边框层级、等宽数字、克制语义色。
 *
 * ★ 榜单条目不是本地库里的条目:它的 id 是 TMDB / 弹弹Play 的 id,
 *   拿去开详情页必然 404。点击一律走站内搜标题。
 */

private val PodiumBadgeGold = Color(0xFFD9AE5F)
private val PodiumBadgeSilver = Color(0xFFC0C0C6)
private val PodiumBadgeBronze = Color(0xFF8E8E93)

@Composable
private fun PageDisplayHeader(text: String, sub: String? = null) {
    val c = Lp.colors
    Column(
        Modifier.fillMaxWidth()
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x4, bottom = Sp.x8),
    ) {
        Text(text, color = c.fg, style = Lp.type.display)
        if (sub != null) {
            Spacer(Modifier.height(Sp.x4))
            Text(sub, color = c.fg3, style = Lp.type.metaNum)
        }
    }
}

// ---------------------------------------------------------------- 排行榜

/** 一条榜单。字段名照 `core/ranking/ranking.go` 的 `Entry`。 */
@androidx.compose.runtime.Immutable
private data class Rank(
    val id: String,
    val rank: Int,
    val title: String,
    val image: String?,
    val rating: Double?,
    val subtitle: String?,
    val favorited: Boolean,
) {
    companion object {
        fun list(e: kotlinx.serialization.json.JsonElement?): List<Rank> =
            e.arr().mapNotNull {
                val o = it.obj() ?: return@mapNotNull null
                Rank(
                    id = o.str("id") ?: return@mapNotNull null,
                    rank = (o.long("rank") ?: 0).toInt(),
                    title = o.str("title") ?: return@mapNotNull null,
                    image = o.str("image_url"),
                    rating = o.dbl("rating"),
                    subtitle = o.str("subtitle"),
                    favorited = o.bool("is_favorited"),
                )
            }
    }
}

/**
 * 排行榜(U1.14a)。
 *
 * ★ 取数失败必须向上报错,不许吞成空表。
 * ★ 分类空表（本地 build 无凭据）和取不到（命令失败）在界面上明确区分。
 */
@Composable
fun RankingPage(nav: NavController) {
    val app = LocalApp.current
    val list = rememberLazyListState()
    val scrolled = rememberScrolled(list)

    var cats by remember { mutableStateOf<Block<List<Pair<String, String>>>>(Block.Loading) }
    var cur by remember { mutableStateOf<String?>(null) }
    var block by remember { mutableStateOf<Block<List<Rank>>>(Block.Loading) }
    var reload by remember { mutableStateOf(0) }
    var fetchTick by remember { mutableStateOf(0) }

    LaunchedEffect(reload) {
        cats = app.block("emby.rankingCategories").map { e ->
            e.arr().mapNotNull {
                val o = it.obj() ?: return@mapNotNull null
                // ★ 分类名的字段是 label,不是 name
                (o.str("id") ?: return@mapNotNull null) to (o.str("label") ?: "榜单")
            }
        }
        cur = cats.valueOrNull?.firstOrNull()?.first
    }
    LaunchedEffect(cur, fetchTick) {
        val id = cur ?: return@LaunchedEffect
        block = Block.Loading
        block = when (val r = app.block("emby.rankingFetch", args("category_id" to id))) {
            is Block.Ok -> Block.Ok(Rank.list(r.value))
            is Block.Fail -> r
            else -> Block.Loading
        }
    }

    val open: (Rank) -> Unit = { nav.navigate(Route.Search(q = it.title)) }

    LpScaffold(
        title = if (scrolled) "排行榜" else null,
        onBack = { nav.popBackStack() },
        scrolled = scrolled,
        actions = {
            LpIconButton(LpIcons.search, "搜索") { nav.navigate(Route.Search()) }
        },
    ) { pad ->
        val cf = cats
        if (cf is Block.Fail && !cf.isSilent) {
            Column(Modifier.fillMaxSize()) {
                PageDisplayHeader("排行榜")
                ErrorState(cf.message, { reload++ })
            }
            return@LpScaffold
        }
        val cs = cats.valueOrNull
        if (cs != null && cs.isEmpty()) {
            Column(Modifier.fillMaxSize()) {
                PageDisplayHeader("排行榜")
                EmptyState(
                    "这个版本没有可用的榜单",
                    "榜单要靠弹弹Play / TMDB 的编译期凭据。本地构建里没有它们;" +
                        "发行包里有,如果这里还是空的,那就是凭据没进这次构建。",
                    LpIcons.trophy,
                )
            }
            return@LpScaffold
        }

        val inFade = lpTween<Float>(LpDuration.med)
        val inSlide = lpTween<androidx.compose.ui.unit.IntOffset>(LpDuration.med, LpEasing.emphasizedDecelerate)
        val outFade = lpTween<Float>(LpDuration.fast)

        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = pad) {
            item("title") { PageDisplayHeader("排行榜") }
            if (cs != null && cs.size > 1) {
                item("chips") {
                    Row(
                        Modifier.fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = Sp.x16, vertical = Sp.x8),
                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                    ) {
                        cs.forEach { (id, name) ->
                            LpPill(text = name, selected = id == cur, onClick = { cur = id })
                        }
                    }
                }
            }
            item("body") {
                AnimatedContent(
                    targetState = block,
                    transitionSpec = {
                        (fadeIn(inFade) + slideInHorizontally(inSlide) { it / 16 }) togetherWith
                            fadeOut(outFade)
                    },
                    label = "rank",
                ) { b ->
                    BlockBox(
                        block = b,
                        onRetry = { fetchTick++ },
                        skeleton = { RankingSkeleton() },
                    ) { rows ->
                        if (rows.isEmpty()) {
                            EmptyState("暂无榜单数据", "这个榜单现在是空的。", LpIcons.trophy)
                        } else {
                            Column(Modifier.fillMaxWidth()) {
                                if (rows.size >= 3) {
                                    Podium(rows.take(3), open)
                                    if (rows.size > 3) {
                                        Hairline(Modifier.padding(horizontal = Sp.x16, vertical = Sp.x8))
                                    }
                                }
                                val rest = rows.drop(if (rows.size >= 3) 3 else 0)
                                rest.forEachIndexed { i, r ->
                                    if (i > 0) {
                                        Hairline(Modifier.padding(start = 56.dp, end = Sp.x16))
                                    }
                                    RankRow(r, open)
                                }
                            }
                        }
                    }
                }
            }
            item("tail") { Spacer(Modifier.height(Sp.x26)) }
        }
    }
}

@Composable
private fun RankingSkeleton() {
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x12)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            repeat(3) {
                Column(Modifier.weight(1f)) {
                    Skeleton(Modifier.fillMaxWidth().aspectRatio(2f / 3f), corner = LpRadius.card)
                    Spacer(Modifier.height(Sp.x8))
                    Skeleton(Modifier.fillMaxWidth(0.8f).height(12.dp), corner = LpRadius.tag)
                }
            }
        }
        Spacer(Modifier.height(Sp.x20))
        repeat(5) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = Sp.x8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Skeleton(Modifier.size(46.dp, 68.dp), corner = LpRadius.tag)
                Spacer(Modifier.width(Sp.x12))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.x6)) {
                    Skeleton(Modifier.fillMaxWidth(0.65f).height(14.dp), corner = LpRadius.tag)
                    Skeleton(Modifier.fillMaxWidth(0.4f).height(11.dp), corner = LpRadius.tag)
                }
            }
        }
    }
}

/**
 * Top-3 领奖台：2 · 1 · 3 排布。
 * 干净的 2:3 海报 + 左上角紧凑 `#1 / #2 / #3` 徽章，绝不让大号数字遮挡海报或标题。
 */
@Composable
private fun Podium(top3: List<Rank>, open: (Rank) -> Unit) {
    val ordered = listOfNotNull(
        top3.getOrNull(1),
        top3.getOrNull(0),
        top3.getOrNull(2),
    )
    Row(
        Modifier.fillMaxWidth()
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x12, bottom = Sp.x12),
        horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        verticalAlignment = Alignment.Top,
    ) {
        ordered.forEach { r ->
            PodiumCard(
                r = r,
                m = Modifier.weight(1f).padding(top = if (r.rank == 1) 0.dp else 12.dp),
                open = open,
            )
        }
    }
}

@Composable
private fun PodiumCard(r: Rank, m: Modifier, open: (Rank) -> Unit) {
    val c = Lp.colors
    val badgeColor = when (r.rank) {
        1 -> PodiumBadgeGold
        2 -> PodiumBadgeSilver
        else -> PodiumBadgeBronze
    }

    Column(m.pressable({ open(r) })) {
        Box(
            Modifier.fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(LpRadius.card)),
        ) {
            NetImage(r.image, r.title, Modifier.fillMaxSize(), corner = LpRadius.card)
            Box(
                Modifier.align(Alignment.TopStart)
                    .padding(Sp.x6)
                    .lpGlass(shape = RoundedCornerShape(LpRadius.tag), alpha = 0.78f, border = true)
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            ) {
                Text(
                    "#${r.rank}",
                    color = badgeColor,
                    style = Lp.type.metaNum.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                )
            }
        }
        Spacer(Modifier.height(Sp.x8))
        Text(
            r.title,
            color = c.fg,
            style = Lp.type.body.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium, lineHeight = 17.sp),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        r.rating?.takeIf { it > 0 }?.let { rating ->
            Spacer(Modifier.height(Sp.x2))
            Text(
                "★ %.1f".format(rating),
                color = c.gold,
                style = Lp.type.metaNum.copy(fontWeight = FontWeight.SemiBold),
            )
        }
    }
}

/**
 * 榜单第 4 名及以后：无边框紧凑列表行，等宽排名数字 + 2:3 缩略图 + 标题/元信息 + 金色等宽评分。
 */
@Composable
private fun RankRow(r: Rank, open: (Rank) -> Unit) {
    val c = Lp.colors
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(LpRadius.card))
            .pressable({ open(r) })
            .padding(horizontal = Sp.x16, vertical = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            r.rank.toString(),
            Modifier.width(30.dp),
            color = if (r.rank <= 10) c.fg2 else c.fg3,
            style = Lp.type.section.tnum(),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.width(Sp.x10))
        NetImage(r.image, r.title, Modifier.size(46.dp, 68.dp), corner = LpRadius.tag)
        Spacer(Modifier.width(Sp.x12))
        Column(Modifier.weight(1f)) {
            Text(
                r.title,
                color = c.fg,
                style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            r.subtitle?.takeIf { it.isNotBlank() }?.let {
                Dim3(it, Modifier.padding(top = Sp.x2), maxLines = 1)
            }
        }
        r.rating?.takeIf { it > 0 }?.let { rating ->
            Spacer(Modifier.width(Sp.x10))
            Text(
                "%.1f".format(rating),
                color = c.gold,
                style = Lp.type.bodyNum.copy(fontWeight = FontWeight.SemiBold),
            )
        }
    }
}

// ---------------------------------------------------------------- 追剧日历

/** 一条放送。字段名照 `core/sync/calendar.go` 的 `CalendarEntry`。 */
@androidx.compose.runtime.Immutable
private data class Air(
    val title: String,
    val subtitle: String?,
    val weekday: Int,          // 1=周一 … 7=周日
    val hhmm: String?,         // 本地时刻;取不到就是 null(**不编一个时间出来**)
    val at: java.time.Instant?,
    val image: String?,
    val rating: Double?,
    val tmdb: Long? = null,
    val season: Long? = null,
    val episode: Long? = null,
    /** 当前 Emby 服务器上的对应物(D366):playable = 这一集已入库,否则只是剧在库里。 */
    val hit: kotlinx.serialization.json.JsonObject? = null,
)

private val weekLabels = listOf("一", "二", "三", "四", "五", "六", "日")

/**
 * 追剧日历(U1.14b)。
 * 全员直接可用（已移除赞助解锁门槛）；顶部紧凑 7 日弹簧指示条 + 按播出时刻分组的无边框列表。
 */
@Composable
fun CalendarPage(nav: NavController) {
    val app = LocalApp.current
    var src by remember { mutableStateOf(0) } // 0 = Bangumi, 1 = Trakt
    var all by remember { mutableStateOf<Block<List<Air>>>(Block.Loading) }
    var reload by remember { mutableStateOf(0) }
    // 默认落在今天。java.time 的 DayOfWeek 就是 1=周一,和核心层同口径
    val today = java.time.LocalDate.now().dayOfWeek.value
    var day by remember { mutableStateOf(today) }
    var scrolled by remember { mutableStateOf(false) }

    LaunchedEffect(src, reload) {
        all = Block.Loading
        val cmd = if (src == 0) "sync.bangumiCalendar" else "sync.traktCalendar"
        all = when (val r = app.block(cmd, args("only_mine" to false))) {
            is Block.Ok -> Block.Ok(
                r.value.arr().mapNotNull {
                    val o = it.obj() ?: return@mapNotNull null
                    val iso = o.str("broadcast_at") ?: o.str("air_date")
                    val at = parseIso(iso)
                    val wd = (o.long("weekday") ?: 0).toInt().takeIf { d -> d in 1..7 }
                        ?: at?.atZone(java.time.ZoneId.systemDefault())?.dayOfWeek?.value
                        ?: iso?.take(10)?.let { d ->
                            runCatching { java.time.LocalDate.parse(d).dayOfWeek.value }.getOrNull()
                        }
                        ?: 0
                    Air(
                        title = o.str("title") ?: return@mapNotNull null,
                        subtitle = o.str("subtitle"),
                        weekday = wd,
                        hhmm = at?.let { i ->
                            i.atZone(java.time.ZoneId.systemDefault())
                                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
                        },
                        at = at,
                        image = o.str("image_url"),
                        rating = o.dbl("rating"),
                        tmdb = o.long("tmdb_id"),
                        season = o.long("season"),
                        episode = o.long("episode"),
                    )
                },
            )
            is Block.Fail -> r
            else -> Block.Loading
        }
        // 放送表先画出来,再去当前 Emby 服务器对「入库没有」:对得慢不该拖住整页
        val rows = all.valueOrNull ?: return@LaunchedEffect
        val q = rows.mapIndexed { i, a ->
            buildMap<String, Any> {
                put("key", i.toString())
                put("title", a.title)
                a.tmdb?.let { put("tmdb_id", it) }
                a.season?.let { put("season", it) }
                a.episode?.let { put("episode", it) }
            }
        }
        val hits = runCatching { app.call("sync.calendarLibrary", j("entries" to q)) }
            .getOrNull().obj() ?: return@LaunchedEffect
        all = Block.Ok(rows.mapIndexed { i, a -> a.copy(hit = hits[i.toString()].obj()) })
    }

    val openAir: (Air) -> Unit = { a ->
        val h = a.hit
        if (h != null) {
            if (h.bool("playable")) {
                nav.navigate(Route.Player(h.str("item_id") ?: "", a.title))
            } else {
                nav.navigate(Route.Detail(h.str("series_id") ?: h.str("item_id") ?: "", "Series"))
            }
        } else {
            nav.navigate(Route.Search(q = a.title))
        }
    }

    LpScaffold(
        title = "追剧日历",
        onBack = { nav.popBackStack() },
        scrolled = scrolled,
        actions = {
            LpIconButton(LpIcons.refresh, "刷新") { reload++ }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize()) {
            // 数据源切换（Bangumi / Trakt）+ 本周统计
            Row(
                Modifier.fillMaxWidth()
                    .padding(horizontal = Sp.x16, vertical = Sp.x6),
                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LpPill("Bangumi", selected = src == 0, onClick = { src = 0 })
                LpPill("Trakt", selected = src == 1, onClick = { src = 1 })
                Spacer(Modifier.weight(1f))
                all.valueOrNull?.let { rows ->
                    Text("本周 ${rows.size} 集", color = Lp.colors.fg3, style = Lp.type.metaNum)
                }
            }

            val counts = remember(all) {
                all.valueOrNull.orEmpty().groupingBy { it.weekday }.eachCount()
            }
            WeekStrip(cur = day, today = today, counts = counts, onPick = { day = it })
            Hairline(Modifier.padding(horizontal = Sp.x16))

            if (all is Block.Fail && src == 1) {
                EmptyState(
                    "Trakt 未连接",
                    "前往「设置 → 同步」连接 Trakt 账号后即可查看剧集放送表。",
                    LpIcons.calendar,
                )
            } else {
                BlockBox(
                    block = all,
                    onRetry = { reload++ },
                    skeleton = { CalendarSkeleton() },
                ) { rows ->
                    val dIn = lpTween<androidx.compose.ui.unit.IntOffset>(
                        LpDuration.med, LpEasing.emphasizedDecelerate,
                    )
                    val dInFade = lpTween<Float>(LpDuration.fast)
                    val dOut = lpTween<androidx.compose.ui.unit.IntOffset>(LpDuration.fast)
                    val dOutFade = lpTween<Float>(LpDuration.fast)
                    AnimatedContent(
                        targetState = day,
                        transitionSpec = {
                            val fwd = targetState > initialState
                            (slideInHorizontally(dIn) { if (fwd) it / 8 else -it / 8 } +
                                fadeIn(dInFade)) togetherWith
                                (slideOutHorizontally(dOut) { if (fwd) -it / 12 else it / 12 } +
                                    fadeOut(dOutFade))
                        },
                        label = "day",
                        modifier = Modifier.weight(1f),
                    ) { d ->
                        CalendarDayList(
                            rows = rows.filter { it.weekday == d },
                            isToday = d == today,
                            pad = pad,
                            onScrolled = { scrolled = it },
                            onOpen = openAir,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CalendarSkeleton() {
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x16)) {
        Skeleton(Modifier.width(72.dp).height(16.dp), corner = LpRadius.tag)
        Spacer(Modifier.height(Sp.x12))
        repeat(5) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = Sp.x8),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Skeleton(Modifier.size(46.dp, 66.dp), corner = LpRadius.tag)
                Spacer(Modifier.width(Sp.x12))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.x6)) {
                    Skeleton(Modifier.fillMaxWidth(0.65f).height(14.dp), corner = LpRadius.tag)
                    Skeleton(Modifier.fillMaxWidth(0.4f).height(11.dp), corner = LpRadius.tag)
                }
            }
        }
    }
}

/**
 * 紧凑 7 日切换条：半透明玻璃面板 + `LpSpring.snappy()` 平滑滑动选中指示器（仅在 graphicsLayer 绘制，零重组卡顿）。
 */
@Composable
private fun WeekStrip(
    cur: Int,
    today: Int,
    counts: Map<Int, Int>,
    onPick: (Int) -> Unit,
) {
    val c = Lp.colors
    val density = LocalDensity.current
    val motionScale = LocalMotionScale.current
    val monday = java.time.LocalDate.now().minusDays((today - 1).toLong())
    val selectedIdx = (cur - 1).coerceIn(0, 6)

    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .padding(horizontal = Sp.x16, vertical = Sp.x8)
            .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.72f, border = true)
            .padding(Sp.x4),
    ) {
        val slotW = maxWidth / 7f
        val slotPx = with(density) { slotW.toPx() }
        val indicatorX by animateFloatAsState(
            targetValue = selectedIdx * slotPx,
            animationSpec = if (motionScale <= 0f) tween(0) else LpSpring.snappy(),
            label = "weekIndicator",
        )

        // 滑动选中胶囊底（纯高对比单色，无彩色渐变）
        Box(
            Modifier.width(slotW)
                .height(60.dp)
                .graphicsLayer { translationX = indicatorX }
                .padding(2.dp)
                .clip(RoundedCornerShape(LpRadius.card))
                .background(c.primaryBg),
        )

        Row(Modifier.fillMaxWidth().height(60.dp)) {
            (1..7).forEach { d ->
                val on = d == cur
                val isToday = d == today
                val n = counts[d] ?: 0
                Column(
                    Modifier.weight(1f)
                        .fillMaxSize()
                        .clip(RoundedCornerShape(LpRadius.card))
                        .pressable({ onPick(d) }),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        weekLabels[d - 1],
                        color = when {
                            on -> c.primaryFg.copy(alpha = 0.78f)
                            isToday -> c.gold
                            else -> c.fg3
                        },
                        style = Lp.type.meta.copy(fontSize = 11.sp),
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "%02d".format(monday.plusDays((d - 1).toLong()).dayOfMonth),
                        color = if (on) c.primaryFg else c.fg,
                        style = Lp.type.bodyNum.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                    )
                    Spacer(Modifier.height(1.dp))
                    Text(
                        if (n > 0) n.toString() else "·",
                        color = (if (on) c.primaryFg else c.fg3).copy(alpha = if (n > 0) 0.85f else 0.45f),
                        style = Lp.type.metaNum.copy(fontSize = 10.sp),
                    )
                }
            }
        }
    }
}

/**
 * 按播出时刻分组的无边框列表（去掉旧版左侧笨重时间轨和带底卡片）。
 */
@Composable
private fun CalendarDayList(
    rows: List<Air>,
    isToday: Boolean,
    pad: PaddingValues,
    onScrolled: (Boolean) -> Unit,
    onOpen: (Air) -> Unit,
) {
    if (rows.isEmpty()) {
        LaunchedEffect(Unit) { onScrolled(false) }
        EmptyState("这一天没有放送", "放送表按上游时区分组,这一栏是空的。", LpIcons.calendar)
        return
    }
    val listState = rememberLazyListState()
    val scrolled = rememberScrolled(listState)
    LaunchedEffect(scrolled) { onScrolled(scrolled) }

    val slots = rows.groupBy { it.hhmm ?: "待定" }.toSortedMap()
    val now = java.time.Instant.now()
    val nextSlot = if (!isToday) null else slots.entries
        .firstOrNull { e -> e.value.any { it.at != null && it.at.isAfter(now) } }?.key

    LazyColumn(Modifier.fillMaxSize(), state = listState, contentPadding = pad) {
        slots.forEach { (hhmm, list) ->
            item("slot-$hhmm") {
                TimeSlotHeader(hhmm = hhmm, count = list.size, isNext = hhmm == nextSlot)
            }
            list.forEachIndexed { idx, a ->
                item("air-$hhmm-$idx-${a.title}") {
                    if (idx > 0) {
                        Hairline(Modifier.padding(start = 74.dp, end = Sp.x16))
                    }
                    CalendarRow(a = a, now = now, onOpen = { onOpen(a) })
                }
            }
        }
        item("note") {
            Dim3(
                "放送表来自 Bangumi / Trakt；可在设置 → 同步中绑定账号。",
                Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12),
                maxLines = 2,
            )
        }
        item("tail") { Spacer(Modifier.height(Sp.x26)) }
    }
}

@Composable
private fun TimeSlotHeader(hhmm: String, count: Int, isNext: Boolean) {
    val c = Lp.colors
    Row(
        Modifier.fillMaxWidth()
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x16, bottom = Sp.x6),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            hhmm,
            color = if (isNext) c.gold else c.fg,
            style = Lp.type.section.tnum(),
        )
        if (isNext) {
            Spacer(Modifier.width(Sp.x8))
            Text(
                "即将播出",
                Modifier.clip(RoundedCornerShape(LpRadius.tag))
                    .background(c.goldDim)
                    .padding(horizontal = Sp.x8, vertical = 2.dp),
                color = c.gold,
                style = Lp.type.meta.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
            )
        }
        Spacer(Modifier.weight(1f))
        Text("$count 部", color = c.fg3, style = Lp.type.metaNum)
    }
}

@Composable
private fun CalendarRow(a: Air, now: java.time.Instant, onOpen: () -> Unit) {
    val c = Lp.colors
    val cd = countdown(a.at, now)
    val epLabel = a.episode?.takeIf { it > 0 }?.let { ep ->
        a.season?.takeIf { it > 0 }?.let { s -> "S${s}E$ep" } ?: "第 $ep 集"
    }

    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(LpRadius.card))
            .pressable(onOpen)
            .padding(horizontal = Sp.x16, vertical = Sp.x10),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NetImage(a.image, a.title, Modifier.size(46.dp, 66.dp), corner = LpRadius.tag)
        Spacer(Modifier.width(Sp.x12))
        Column(Modifier.weight(1f)) {
            Text(
                a.title,
                color = c.fg,
                style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = a.subtitle?.takeIf { it.isNotBlank() } ?: epLabel
            if (sub != null) {
                Dim3(sub, Modifier.padding(top = Sp.x2), maxLines = 1)
            }
            if (cd != null || a.hit != null) {
                Spacer(Modifier.height(Sp.x6))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (cd != null) {
                        val (label, soon) = cd
                        Text(
                            label,
                            Modifier.clip(RoundedCornerShape(LpRadius.tag))
                                .background(if (soon) c.goldDim else c.okDim)
                                .padding(horizontal = Sp.x8, vertical = 2.dp),
                            color = if (soon) c.gold else c.ok,
                            style = Lp.type.metaNum.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                    a.hit?.let { h ->
                        val playable = h.bool("playable")
                        val badgeMod = if (playable) {
                            Modifier.clip(RoundedCornerShape(LpRadius.tag)).background(c.okDim)
                        } else {
                            Modifier.lpGlass(shape = RoundedCornerShape(LpRadius.tag), alpha = 0.72f, border = true)
                        }
                        Text(
                            if (playable) "可播" else "已入库",
                            badgeMod.padding(horizontal = Sp.x8, vertical = 2.dp),
                            color = if (playable) c.ok else c.fg2,
                            style = Lp.type.meta.copy(fontSize = 10.5.sp, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }
        }
        a.rating?.takeIf { it > 0 }?.let { rating ->
            Spacer(Modifier.width(Sp.x10))
            Text(
                "%.1f".format(rating),
                color = c.gold,
                style = Lp.type.bodyNum.copy(fontWeight = FontWeight.SemiBold),
            )
        }
    }
}

/**
 * 「26 分钟后」/「已更新」。返回 null 表示算不出来 —— 时刻缺失时不编一个出来。
 */
private fun countdown(at: java.time.Instant?, now: java.time.Instant): Pair<String, Boolean>? {
    if (at == null) return null
    val mins = java.time.Duration.between(now, at).toMinutes()
    return when {
        mins < 0 -> "已更新" to false
        mins < 60 -> "$mins 分钟后" to true
        mins < 24 * 60 -> "${mins / 60} 小时后" to true
        else -> null
    }
}

private fun parseIso(iso: String?): java.time.Instant? {
    if (iso.isNullOrBlank()) return null
    return runCatching { java.time.Instant.parse(iso) }.getOrNull()
}
