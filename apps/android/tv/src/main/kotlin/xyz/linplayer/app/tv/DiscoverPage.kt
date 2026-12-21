package xyz.linplayer.app.tv

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.CardPoster
import xyz.linplayer.app.tv.kit.ProvideColumnSpec
import xyz.linplayer.app.tv.kit.ProvideRowKeyline
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.bleed
import xyz.linplayer.app.tv.kit.contentArea
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.j
import xyz.linplayer.app.ui.pages.jsonArrayOf
import xyz.linplayer.app.ui.pages.map

private data class Entry(
    val title: String,
    val sub: String,
    val image: String?,
    val rank: Int,
    /** `sync.calendarLibrary` 的命中:非空 = 这部剧已在当前 Emby 库里(D366)。 */
    val hit: JsonObject? = null,
)

private val Weekdays = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

/**
 * 探索 = 排行榜 + 放送表（全宽画廊风：顶部标题与模式胶囊 + 单行分类/日程轨 + 6 列海报网格）。
 * ★ 顶部模式胶囊显式绑定 `up = LocalRailFocus`，解决旧左栏在品牌标正下方按 ↑ 无法回到顶栏的问题。
 * ★ 榜单 / 放送条目**不是本地库的条目**:打开 = 在当前服务器按片名搜,命中进详情。
 */
@Composable
fun DiscoverPage() {
    val app = LocalApp.current
    val nav = LocalNav.current
    val rail = LocalRailFocus.current
    val setTopBarElevated = LocalSetTopBarElevated.current
    val scope = rememberCoroutineScope()
    val t = tvType
    var tab by keepState("tv.discover.tab") { 0 }
    var cats by keepState<Block<List<Pair<String, String>>>>("tv.rank.cats") { Block.Loading }
    var cat by keepState<Int>("tv.rank.cat") { 0 }
    var calSrc by keepState("tv.cal.src") { 0 }
    // 兼容 Android API 24/25（java.time 需要 API 26+）：Calendar.MONDAY=2..SATURDAY=7, SUNDAY=1 → 1..7
    val today = remember {
        val dow = java.util.Calendar.getInstance().get(java.util.Calendar.DAY_OF_WEEK)
        if (dow == java.util.Calendar.SUNDAY) 7 else dow - 1
    }
    var day by keepState("tv.cal.day") { today }
    var rankSource by remember { mutableStateOf("") }

    val tabReqs = remember { List(2) { FocusRequester() } }
    val filterBarReq = remember { FocusRequester() }
    val mem = LocalFocusMemory.current

    DisposableEffect(Unit) {
        onDispose { setTopBarElevated(false) }
    }

    LaunchedEffect(Unit) {
        if (cats !is Block.Ok) cats = app.block("emby.rankingCategories").map { e ->
            e.arr().mapNotNull { it.obj() }.mapNotNull { o -> o.str("id")?.let { it to (o.str("label") ?: "榜单") } }
        }
    }

    fun open(e: Entry) {
        // 放送表已经对过库(D366):有命中就直奔那一条,不必再按片名搜一遍
        e.hit?.let { h ->
            if (h.bool("playable")) nav.push(TvRoute.Player(h.str("item_id") ?: "", e.title))
            else nav.push(TvRoute.Detail(h.str("series_id") ?: h.str("item_id") ?: "", "Series"))
            return
        }
        scope.launch {
            val hit = Item.list(runCatching {
                app.call("emby.search", args("query" to e.title, "types" to jsonArrayOf(listOf("Movie", "Series")), "limit" to 5))
            }.getOrNull()).firstOrNull()
            if (hit != null) openItem(nav, hit) else app.toast("「${e.title}」不在当前服务器的媒体库里")
        }
    }

    val catList = cats.valueOrNull.orEmpty()
    val safeCat = cat.coerceIn(0, (catList.size - 1).coerceAtLeast(0))

    Column(Modifier.contentArea()) {
        // ── 顶部极简单行：标题 + 实时来源说明 + 模式切换胶囊（↑ 直达顶栏） ──
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.Bottom) {
                TvText("探索", t.headline, TvC.fg, weight = TvW.semi)
                Spacer(Modifier.width(TvSp.x12))
                val subtitle = when {
                    tab == 0 && rankSource.isNotBlank() -> "$rankSource · 每日更新 · 点击海报直搜本服"
                    tab == 0 -> "TMDB · 弹弹play 实时热榜 · 点击海报直搜本服"
                    else -> "追剧放送表 · 每日播出提醒与在库直达"
                }
                TvText(subtitle, t.meta, TvC.fg3, Modifier.padding(bottom = 3.dp))
            }

            // 模式切换胶囊：排行榜 / 放送表
            Row(
                Modifier
                    .clip(TvR.pill)
                    .background(Color(0xCC111114))
                    .border(1.dp, TvC.line, TvR.pill)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf("排行榜", "放送表").forEachIndexed { i, label ->
                    DiscoverPill(
                        label = label,
                        active = i == tab,
                        pillShape = true,
                        modifier = Modifier
                            .memo("discover.tab.$i", initial = (i == tab && (tab == 0 && catList.isEmpty())))
                            .focusRequester(tabReqs[i])
                            .focusProperties {
                                rail?.let { up = it }
                            },
                        onClick = { tab = i },
                    )
                }
            }
        }

        Spacer(Modifier.height(TvSp.x12))

        // ── 第二行：单行统一画廊标签轨（↑ 稳定回到顶部模式切换 → 顶栏） ──
        if (tab == 0) {
            when (val c = cats) {
                is Block.Loading -> Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                    repeat(5) { Skel(Modifier.size(104.dp, 34.dp), TvR.sm) }
                }
                is Block.Fail -> TvText("榜单分类没加载出来:${c.message}", t.meta, TvC.fg3, maxLines = 2)
                is Block.Ok -> if (c.value.isNotEmpty()) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(TvR.md)
                            .background(Color(0xCC101013))
                            .border(1.dp, TvC.line, TvR.md)
                            .padding(horizontal = 6.dp, vertical = 5.dp),
                    ) {
                        ProvideRowKeyline(TvDim.safeH) {
                            LazyRow(
                                modifier = Modifier
                                    .focusRequester(filterBarReq)
                                    .focusProperties {
                                        onEnter = {
                                            runCatching { mem.requesters["rank.cat.$safeCat"]?.requestFocus() }
                                        }
                                    }
                                    .focusGroup(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                itemsIndexed(c.value, key = { _, pair -> pair.first }) { i, (_, label) ->
                                    val selected = i == safeCat
                                    DiscoverPill(
                                        label = label,
                                        active = selected,
                                        modifier = Modifier
                                            .memo("rank.cat.$i", initial = selected)
                                            .focusProperties {
                                                up = tabReqs[0]
                                            },
                                        onClick = { cat = i },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            // 放送表控制轨：数据源（Bangumi / Trakt）+ 分隔线 + 7 天切换
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(TvR.md)
                    .background(Color(0xCC101013))
                    .border(1.dp, TvC.line, TvR.md)
                    .padding(horizontal = 6.dp, vertical = 5.dp),
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .focusRequester(filterBarReq)
                        .focusProperties {
                            onEnter = {
                                runCatching { mem.requesters["cal.day.${day - 1}"]?.requestFocus() }
                            }
                        }
                        .focusGroup(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("Bangumi 番剧", "Trakt 剧集").forEachIndexed { i, label ->
                        val selected = i == calSrc
                        DiscoverPill(
                            label = label,
                            active = selected,
                            modifier = Modifier
                                .memo("cal.src.$i", initial = selected)
                                .focusProperties { up = tabReqs[1] },
                            onClick = { calSrc = i },
                        )
                    }
                    Box(
                        Modifier
                            .padding(horizontal = 4.dp)
                            .size(1.dp, 20.dp)
                            .background(TvC.lineStrong)
                    )
                    Weekdays.forEachIndexed { i, w ->
                        val selected = (i + 1) == day
                        val label = if (i + 1 == today) "今天" else w
                        DiscoverPill(
                            label = label,
                            active = selected,
                            modifier = Modifier
                                .memo("cal.day.$i")
                                .focusProperties { up = tabReqs[1] },
                            onClick = { day = i + 1 },
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(TvSp.x12))

        // ── 主内容区：全宽 6 列海报画廊 ──
        Box(Modifier.weight(1f).fillMaxWidth()) {
            AnimatedContent(
                targetState = Triple(tab, safeCat, calSrc),
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(110)) },
                label = "discover",
            ) { (tb, ct, src) ->
                if (tb == 0) {
                    RankingPane(
                        app = app,
                        cat = catList.getOrNull(ct),
                        cats = cats,
                        upTarget = if (catList.isNotEmpty()) filterBarReq else tabReqs[0],
                        onSource = { rankSource = it },
                        onScrolled = setTopBarElevated,
                        open = ::open,
                    )
                } else {
                    CalendarPane(
                        app = app,
                        src = src,
                        day = day,
                        upTarget = filterBarReq,
                        onScrolled = setTopBarElevated,
                        open = ::open,
                    )
                }
            }
        }
    }
}

/** 探索页画廊胶囊选项卡：选中态香槟金微光边框，聚焦态高对比纯白反色。 */
@Composable
private fun DiscoverPill(
    label: String,
    active: Boolean,
    pillShape: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val shape = if (pillShape) TvR.pill else TvR.sm
    Surface(
        onClick = onClick,
        interactionSource = src,
        modifier = modifier.height(32.dp),
        shape = ClickableSurfaceDefaults.shape(shape),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f, pressedScale = 0.97f),
        border = ClickableSurfaceDefaults.border(
            border = if (active) Border(BorderStroke(1.dp, Color(0x52D9AE5F)), shape = shape) else Border.None,
            focusedBorder = Border(BorderStroke(1.5.dp, TvC.focus), shape = shape),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (active) Color(0x26D9AE5F) else Color.Transparent,
            contentColor = if (active) TvC.acc else TvC.fg2,
            focusedContainerColor = TvC.focus,
            focusedContentColor = TvC.onFocus,
        ),
    ) {
        Box(
            Modifier.fillMaxHeight().padding(horizontal = if (pillShape) 14.dp else 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                fontSize = 12.5.sp,
                fontWeight = if (active || focused) TvW.semi else TvW.medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun RankingPane(
    app: AppState,
    cat: Pair<String, String>?,
    cats: Block<List<Pair<String, String>>>,
    upTarget: FocusRequester,
    onSource: (String) -> Unit,
    onScrolled: (Boolean) -> Unit,
    open: (Entry) -> Unit,
) {
    val t = tvType
    if (cats is Block.Ok && cats.value.isEmpty()) {
        // ☠ **不存在「排行榜开关」**,别写「去设置里打开」:用户照着找只会翻个空
        TvText("这个安装包没有内置榜单凭据,所以没有可用的榜单。", t.body, TvC.fg2, maxLines = 2)
        return
    }
    val c = cat ?: return
    var block by remember(c.first) { mutableStateOf<Block<List<Entry>>>(Block.Loading) }
    LaunchedEffect(c.first) {
        block = app.block("emby.rankingFetch", args("category_id" to c.first)).map { e ->
            val rows = e.arr().mapNotNull { it.obj() }
            onSource(when (rows.firstOrNull().str("source")) { "tmdb" -> "TMDB"; "dandan" -> "弹弹play"; else -> "" })
            rows.mapIndexed { i, o ->
                // ☠ 条目**不是 Emby Item**;rating 为 null = 没人评过,不是 0 分 —— 回落副标题,不画「★ 0.0」
                Entry(
                    o.str("title") ?: "",
                    o.dbl("rating")?.let { "★ %.1f".format(it) } ?: o.str("subtitle").orEmpty(),
                    o.str("image_url"),
                    (o.long("rank") ?: (i + 1).toLong()).toInt(),
                )
            }
        }
    }
    EntryGrid(block, rank = true, keyPrefix = "rank.${c.first}", upTarget = upTarget, onScrolled = onScrolled, open = open)
}

/** 兼容 API 24+ 解析 ISO-8601 时间串为 Date（本地时区）。 */
private fun parseIsoDateCompat(iso: String): java.util.Date? {
    val s = iso.trim()
    if (s.isEmpty()) return null
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd",
    )
    for (p in patterns) {
        val parsed = runCatching {
            val fmt = java.text.SimpleDateFormat(p, java.util.Locale.US)
            if (p.endsWith("'Z'")) fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
            fmt.isLenient = false
            fmt.parse(if (p == "yyyy-MM-dd") s.take(10) else s)
        }.getOrNull()
        if (parsed != null) return parsed
    }
    return null
}

/** 周归组:Bangumi 给 weekday(1=周一);Trakt 给 air_date,按本地时区算星期。 */
internal fun weekdayOf(o: JsonObject): Int? = o.long("weekday")?.toInt()?.takeIf { it in 1..7 }
    ?: (o.str("broadcast_at") ?: o.str("air_date"))?.let { iso ->
        parseIsoDateCompat(iso)?.let { d ->
            val cal = java.util.Calendar.getInstance().apply { time = d }
            val dow = cal.get(java.util.Calendar.DAY_OF_WEEK)
            if (dow == java.util.Calendar.SUNDAY) 7 else dow - 1
        }
    }

@Composable
private fun CalendarPane(
    app: AppState,
    src: Int,
    day: Int,
    upTarget: FocusRequester,
    onScrolled: (Boolean) -> Unit,
    open: (Entry) -> Unit,
) {
    val t = tvType
    var all by remember(src) { mutableStateOf<Block<List<JsonObject>>>(Block.Loading) }
    var login by remember(src) { mutableStateOf<Boolean?>(null) }
    // 索引 → 媒体库命中(D366)。放送表先画出来再去对库:对得慢不该拖住整页
    var hits by remember(src) { mutableStateOf<Map<String, JsonObject>>(emptyMap()) }
    LaunchedEffect(src) {
        launch {
            login = runCatching { app.call(if (src == 0) "sync.bangumiAccount" else "sync.traktAccount") }.getOrNull()
                .let { it != null && it !is kotlinx.serialization.json.JsonNull && it.obj()?.isNotEmpty() == true }
        }
        all = app.block(if (src == 0) "sync.bangumiCalendar" else "sync.traktCalendar", args("only_mine" to false))
            .map { e -> e.arr().mapNotNull { it.obj() } }
        val rows = (all as? Block.Ok)?.value ?: return@LaunchedEffect
        val q = rows.mapIndexed { i, o ->
            buildMap<String, Any> {
                put("key", i.toString()); put("title", o.str("title") ?: "")
                o.long("tmdb_id")?.let { put("tmdb_id", it) }
                o.long("season")?.let { put("season", it) }
                o.long("episode")?.let { put("episode", it) }
            }
        }
        hits = runCatching { app.call("sync.calendarLibrary", j("entries" to q)).obj() }.getOrNull()
            ?.mapNotNull { (k, v) -> v.obj()?.let { k to it } }?.toMap().orEmpty()
    }
    val name = if (src == 0) "Bangumi" else "Trakt"
    Column(Modifier.fillMaxSize()) {
        login?.let {
            TvText(
                if (it) "$name · 已登录" else if (src == 0) "$name · 未登录（显示通用放送表）" else "$name · 未连接",
                t.meta,
                TvC.fg3,
                Modifier.padding(bottom = TvSp.x8),
            )
        }
        val block = all.map { list ->
            // 带着原始下标过滤:calendarLibrary 的 key 是全表的下标,按天筛完就对不上了
            list.withIndex().filter { weekdayOf(it.value) == day }.map { (i, o) ->
                // 取不到时刻就不写时刻,别编播出时间
                val hhmm = o.str("broadcast_at")?.let { iso ->
                    parseIsoDateCompat(iso)?.let { d ->
                        java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(d)
                    }
                }
                val h = hits[i.toString()]
                val mark = h?.let { if (it.bool("playable")) "可播" else "已入库" }
                Entry(o.str("title") ?: "", listOfNotNull(o.str("subtitle"), hhmm, mark).joinToString(" · "), o.str("image_url"), 0, h)
            }
        }
        if (block is Block.Fail && src == 1) TvText("Trakt 没有连接 · 设置 → 同步里连接之后才有放送表", t.body, TvC.fg2)
        else EntryGrid(block, rank = false, keyPrefix = "cal.$src.$day", upTarget = upTarget, onScrolled = onScrolled, open = open)
    }
}

private const val DiscoverGridCols = 6

@Composable
private fun EntryGrid(
    block: Block<List<Entry>>,
    rank: Boolean,
    keyPrefix: String,
    upTarget: FocusRequester,
    onScrolled: (Boolean) -> Unit,
    open: (Entry) -> Unit,
) {
    val t = tvType
    when (block) {
        is Block.Loading -> Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            repeat(DiscoverGridCols) { Skel(Modifier.size(124.dp, 186.dp), TvR.md) }
        }
        is Block.Fail -> TvText("没加载出来:${block.message}", t.meta, TvC.fg3, maxLines = 3)
        is Block.Ok -> if (block.value.isEmpty()) {
            onScrolled(false)
            TvText("这里暂时没有内容", t.body, TvC.fg3)
        } else {
            val grid = rememberLazyGridState()
            val scrolled by remember {
                derivedStateOf { grid.firstVisibleItemIndex > 0 || grid.firstVisibleItemScrollOffset > 12 }
            }
            LaunchedEffect(scrolled) { onScrolled(scrolled) }
            ProvideColumnSpec(above = TvSp.x12, below = TvDim.safeV + TvDim.captionH) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(DiscoverGridCols),
                    state = grid,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(TvSp.x20),
                    contentPadding = PaddingValues(12.dp),
                    modifier = Modifier.fillMaxSize().bleed(12.dp),
                ) {
                    itemsIndexed(block.value, key = { i, e -> "$i.${e.title}" }) { i, e ->
                        CardPoster(
                            cover = { TvImage(e.image) },
                            title = e.title,
                            sub = e.sub,
                            rank = if (rank) e.rank else 0,
                            w = 124.dp,
                            h = 186.dp,
                            modifier = Modifier
                                .memo("$keyPrefix.$i")
                                .then(if (i < DiscoverGridCols) Modifier.focusProperties { up = upTarget } else Modifier),
                            onClick = { open(e) },
                        )
                    }
                }
            }
        }
    }
}
