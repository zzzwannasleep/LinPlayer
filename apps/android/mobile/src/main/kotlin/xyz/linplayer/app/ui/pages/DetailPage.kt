package xyz.linplayer.app.ui.pages

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.Account
import xyz.linplayer.app.data.AppState
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.UiPrefs
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.namedList
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.ErrorState
import xyz.linplayer.app.ui.components.GlassIcon
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.Layer
import xyz.linplayer.app.ui.components.LocalTabClearance
import xyz.linplayer.app.ui.components.LongShotTarget
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpRow
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.LpTag
import xyz.linplayer.app.ui.components.NetImage
import xyz.linplayer.app.ui.components.OptRow
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.components.SectionTitle
import xyz.linplayer.app.ui.components.dissolve
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.plugin.AnchorScope
import xyz.linplayer.app.ui.plugin.Anchored
import xyz.linplayer.app.ui.plugin.LocalAnchors
import xyz.linplayer.app.ui.plugin.PluginAnchors
import xyz.linplayer.app.ui.plugin.detailProps
import xyz.linplayer.app.ui.plugin.pageBg
import xyz.linplayer.app.ui.plugin.rememberAnchorScope
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpR
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.lpTween

/* ───────────────────────────── 数据 ───────────────────────────── */

/** 一位演职人员。 */
internal data class Person(val id: String, val name: String, val role: String? = null)

/**
 * 这一版画面的宽高比。拿不到就 0。
 *
 * 用处是**在进播放页之前**就把横竖屏定下来(见 `Route.Player.ar`)。
 * 0 不是「方形」,是「不知道」—— strm / 网盘源常常没有这份数据,那时不许瞎猜一个方向,
 * 交给播放页自己去问。
 */
internal fun arOf(v: Version?): Float {
    val s = v?.of("Video")?.firstOrNull() ?: return 0f
    val w = s.width ?: return 0f
    val h = s.height ?: return 0f
    return if (w > 0 && h > 0) w.toFloat() / h else 0f
}

/* ───────────────────────────── 页面 ───────────────────────────── */

/**
 * 详情页（纯移动竖屏 Monochrome Gallery：剧集 / 电影 / 合集 + 单集详情）。
 *
 * - 剧 / 影：满屏顶部剧照（~51% 屏高）底部溶解融入纯黑/纯白画布，无左侧叠放小海报，居中 Logo/主标题 + 单行 Meta + 通栏胶囊主播放键 + 4 枚单色动作。
 * - 单集：满宽 16:9 剧照 + 居中毛玻璃播放键 + 标题/Meta/进度条 + 通栏主播放键 + 横滑配置药丸（版本/音频/字幕/线路，均打开 LpSheet）+ 底部复用的横滑分集卡带（自动滚到当前集，无上下集按钮）。
 */
@Composable
fun DetailPage(nav: NavController, entry: NavBackStackEntry) {
    var switching by remember { mutableStateOf(false) }
    val route = entry.toRoute<Route.Detail>()
    val app = LocalApp.current
    val c = Lp.colors
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    if (switching) EmbySwitchSource(nav, route.itemId) { switching = false }
    LongShotTarget(list)

    var detail by remember { mutableStateOf<Block<JsonObject>>(Block.Loading) }
    var versions by remember { mutableStateOf<List<Version>>(emptyList()) }
    /** ☠ 「未选」是 `null` 不是 `0` —— 传了 id 核心层就走「手动指定」分支,版本正则整个被跳过。 */
    var pickedVersion by remember { mutableStateOf<String?>(null) }
    var seasons by remember { mutableStateOf<List<Item>>(emptyList()) }
    var curSeason by remember { mutableStateOf<Item?>(null) }
    var episodes by remember { mutableStateOf<List<Item>>(emptyList()) }
    var similar by remember { mutableStateOf<List<Item>>(emptyList()) }
    var people by remember { mutableStateOf<List<Person>>(emptyList()) }
    var favorite by remember { mutableStateOf(false) }
    var played by remember { mutableStateOf(false) }
    var audioLang by remember { mutableStateOf<String?>(null) }
    var subLang by remember { mutableStateOf<String?>(null) }
    var sheet by remember { mutableStateOf<String?>(null) }
    var serverId by remember { mutableStateOf<String?>(null) }
    var lineLabel by remember { mutableStateOf<String?>(null) }

    // 详情与 itemMedia 并行;相似推荐并发;分集在拿到 series_id 后并发拉取
    LaunchedEffect(route.itemId) {
        launch {
            val d = app.block("emby.itemDetail", args("item_id" to route.itemId))
            detail = when (d) {
                is Block.Ok -> Block.Ok(d.value.obj() ?: JsonObject(emptyMap()))
                is Block.Fail -> d
                else -> Block.Loading
            }
            val o = d.valueOrNull.obj()
            favorite = o.bool("is_favorite")
            played = o.bool("played")
            people = o?.get("people").arr().mapNotNull {
                val p = it.obj() ?: return@mapNotNull null
                Person(
                    id = p.str("id") ?: return@mapNotNull null,
                    name = p.str("name") ?: "",
                    role = p.str("role")?.takeIf { r -> r.isNotBlank() },
                )
            }

            val seriesId = o.str("series_id") ?: route.itemId.takeIf { route.type == "Series" }
            // ★ 这两个值都从**详情**里取,在发下一条命令之前就读完(见 check-android-fields.py)
            val wantSeason = o.str("season_id") ?: route.itemId
            if (seriesId != null &&
                (route.type == "Series" || route.type == "Season" || route.type == "Episode")
            ) {
                launch {
                    seasons = Item.list(
                        app.block("emby.seriesSeasons", args("series_id" to seriesId)).valueOrNull,
                    )
                    val s = seasons.firstOrNull { it.id == wantSeason } ?: seasons.firstOrNull()
                    curSeason = s
                    if (s != null) {
                        episodes = Item.list(
                            app.block("emby.seasonEpisodes", args("parent_id" to s.id)).valueOrNull,
                        )
                    }
                }
            }
        }
        launch {
            versions = Version.list(
                app.block("emby.itemMedia", args("item_id" to route.itemId)).valueOrNull,
            )
        }
        launch {
            similar = Item.list(
                app.block("emby.similarItems", args("item_id" to route.itemId)).valueOrNull,
            )
        }
        launch {
            val p = runCatching { app.call("prefs.getPrefs") }.getOrNull().obj()
            audioLang = p.str("audio_lang")
            subLang = p.str("sub_lang")
        }
        launch {
            val raw = app.block("account.listAccounts").valueOrNull
            val active = Account.list(raw).firstOrNull { it.isActive }
            serverId = active?.id
            val accObj = raw.arr().firstOrNull { it.obj().str("server") == active?.id }.obj()
            val idx = accObj.long("active_line")?.toInt() ?: 0
            val lines = accObj?.get("lines").arr()
            val lineName = lines.getOrNull(idx).obj()?.str("name")?.takeIf { it.isNotBlank() }
                ?: if (lines.isEmpty()) "主线路" else "线路 ${idx + 1}"
            lineLabel = active?.name?.let { "$it · $lineName" } ?: lineName
        }
        launch { runCatching { app.call("prefs.preloadItem", args("item_id" to route.itemId)) } }
    }

    DisposableEffect(route.itemId) {
        onDispose { app.bg.launch { runCatching { app.call("prefs.preloadCancel") } } }
    }

    val d = detail.valueOrNull
    val title = d.str("name") ?: ""
    val isEpisode = route.type == "Episode"
    val isSeries = route.type == "Series" || route.type == "Season"
    val isBoxSet = route.type == "BoxSet"

    var boxMovies by remember(route.itemId) { mutableStateOf<List<Item>>(emptyList()) }
    var boxSeries by remember(route.itemId) { mutableStateOf<List<Item>>(emptyList()) }
    var boxOthers by remember(route.itemId) { mutableStateOf<List<Item>>(emptyList()) }
    var boxLoading by remember(route.itemId) { mutableStateOf(isBoxSet) }
    LaunchedEffect(route.itemId, isBoxSet) {
        if (!isBoxSet) return@LaunchedEffect
        val r = app.block("emby.collectionItems", args("item_id" to route.itemId)).valueOrNull.obj()
        boxMovies = Item.list(r?.get("movies"))
        boxSeries = Item.list(r?.get("series"))
        boxOthers = Item.list(r?.get("others"))
        boxLoading = false
    }

    // 展示可回落到第一条，发命令仍只认 pickedVersion / preferred
    val ver = versions.firstOrNull { it.id == pickedVersion }
        ?: defaultVersion(versions) ?: versions.firstOrNull()

    val toPlayer: (String, String?) -> Unit = { target, engine ->
        nav.navigate(
            Route.Player(
                itemId = target,
                title = title,
                versionId = pickedVersion ?: ver?.takeIf { it.preferred }?.id,
                engine = engine,
                ar = if (target == route.itemId) arOf(ver) else 0f,
            ),
        )
    }

    val onToggleFavorite: () -> Unit = {
        scope.launch {
            val want = !favorite
            favorite = want
            runCatching {
                app.call("emby.setFavorite", args("item_id" to route.itemId, "fav" to want))
            }.onFailure {
                favorite = !want
                app.report(it)
            }
        }
    }

    val onTogglePlayed: () -> Unit = {
        scope.launch {
            val want = !played
            played = want
            runCatching {
                app.call("emby.setPlayed", args("item_id" to route.itemId, "played" to want))
            }.onFailure {
                played = !want
                app.report(it)
            }
        }
    }

    val onDownload: () -> Unit = {
        scope.launch {
            runCatching {
                app.call("download.enqueue", args("item_id" to route.itemId))
            }.onSuccess {
                app.toast("已加入下载队列", ToastKind.Ok)
            }.onFailure { app.report(it) }
        }
    }

    val screenHeightDp = LocalConfiguration.current.screenHeightDp
    val heroHeight = (screenHeightDp * 0.51f).dp.coerceIn(340.dp, 500.dp)
    val density = LocalDensity.current
    val collapseThresholdPx = with(density) {
        (if (isEpisode) 140.dp else (heroHeight - 96.dp)).toPx()
    }
    val scrolledPastHero by remember(list, collapseThresholdPx) {
        derivedStateOf {
            list.firstVisibleItemIndex > 0 ||
                list.firstVisibleItemScrollOffset > collapseThresholdPx
        }
    }

    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() +
        LocalTabClearance.current + Sp.x16

    Box(Modifier.fillMaxSize().background(pageBg(c.bg))) {
        val f = detail
        if (f is Block.Fail && !f.isSilent) {
            ErrorState(f.message, null, Modifier.align(Alignment.Center))
        } else {
            val anchors = rememberAnchorScope(PluginAnchors.Detail, detailProps(d))
            CompositionLocalProvider(
                LocalAnchors provides if (d == null) AnchorScope() else anchors,
            ) {
                val jumps = remember(d) {
                    d.strList("genres").take(4).map { Triple("genre", it, it) } +
                        d.strList("tags").take(6).map { Triple("tag", it, it) } +
                        d.namedList("studios").take(3).map { Triple("studio", it.second, it.first) }
                }
                val plainTags = remember(d) {
                    listOfNotNull(d.str("official_rating"), d.str("status"))
                }
                val videoBadges = remember(ver) { videoQualityBadges(ver) }

                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    state = list,
                    contentPadding = PaddingValues(bottom = bottomInset),
                ) {
                    item("hero") {
                        Anchored(PluginAnchors.DETAIL_HEADER) {
                            if (isEpisode) {
                                EpisodeHero(
                                    app = app,
                                    itemId = route.itemId,
                                    d = d,
                                    list = list,
                                    videoBadges = videoBadges,
                                    onSeries = {
                                        d.str("series_id")?.let { sid ->
                                            nav.navigate(Route.Detail(sid, "Series"))
                                        }
                                    },
                                    onPlay = { toPlayer(route.itemId, null) },
                                    onLongPlay = { toPlayer(route.itemId, UiPrefs.otherEngine()) },
                                )
                            } else {
                                SeriesHero(
                                    app = app,
                                    itemId = route.itemId,
                                    d = d,
                                    heroHeight = heroHeight,
                                    list = list,
                                )
                            }
                        }
                    }

                    item("anchor-title") {
                        Anchored(PluginAnchors.DETAIL_TITLE, Modifier.padding(horizontal = Sp.x16)) {}
                    }

                    // 剧 / 影 单行居中 Meta（单集 Meta 已紧贴在单集标题下方）
                    item("meta") {
                        Anchored(PluginAnchors.DETAIL_RATINGS, Modifier.padding(horizontal = Sp.x16)) {
                            if (!isEpisode) {
                                SeriesMetaLine(
                                    d = d,
                                    isSeries = isSeries,
                                    videoBadges = videoBadges,
                                )
                            }
                        }
                    }

                    // 主播放按钮 + 4 枚单色轻量动作（收藏 / 已看 / 下载 / 换源）
                    item("actions") {
                        Anchored(PluginAnchors.DETAIL_ACTIONS) {
                            if (isBoxSet) return@Anchored
                            val resume = d.dbl("resume_secs") ?: 0.0
                            val runtime = d.dbl("runtime_secs") ?: 0.0
                            val nextEp = episodes.firstOrNull { !it.played } ?: episodes.firstOrNull()
                            val playTarget = if (isSeries) (nextEp?.id ?: route.itemId) else route.itemId
                            val playText = when {
                                resume > 0 && runtime > resume ->
                                    "继续观看 · 还剩 ${fmtDur(runtime - resume)}"
                                isSeries && nextEp != null ->
                                    "播放 S${nextEp.seasonNo ?: 1}E${nextEp.episodeNo ?: 1}"
                                else -> "播放"
                            }
                            Column(Modifier.fillMaxWidth().padding(top = Sp.x16)) {
                                PrimaryButton(
                                    text = playText,
                                    onClick = { toPlayer(playTarget, null) },
                                    m = Modifier.fillMaxWidth().padding(horizontal = Sp.x16),
                                    icon = LpIcons.play,
                                    onLongClick = { toPlayer(playTarget, UiPrefs.otherEngine()) },
                                )
                                DetailActionRow(
                                    favorite = favorite,
                                    played = played,
                                    onFavorite = onToggleFavorite,
                                    onPlayed = onTogglePlayed,
                                    onDownload = onDownload,
                                    onSwitchSource = { switching = true },
                                )
                            }
                        }
                    }

                    // 单集 & 电影：横滑配置药丸（版本 / 音频 / 字幕 / 线路），均唤起 LpSheet 或线路页
                    if (!isSeries && !isBoxSet) {
                        item("config-pills") {
                            ConfigPillsRow(
                                versions = versions,
                                pickedVersion = pickedVersion,
                                ver = ver,
                                audioLang = audioLang,
                                subLang = subLang,
                                lineLabel = lineLabel,
                                hasServer = serverId != null,
                                onVersion = { sheet = "version" },
                                onAudio = { sheet = "audio" },
                                onSub = { sheet = "sub" },
                                onLine = {
                                    serverId?.let { sid ->
                                        nav.navigate(Route.Lines(sid, title))
                                    }
                                },
                            )
                        }
                    }

                    // 可折叠 2 行简介（展开后显示完整简介与可点击的类型/标签/工作室 Facet 药丸）
                    item("overview") {
                        Anchored(PluginAnchors.DETAIL_OVERVIEW) {
                            val ov = d.str("overview")?.takeIf { it.isNotBlank() }
                            if (ov != null || jumps.isNotEmpty() || plainTags.isNotEmpty()) {
                                ExpandableOverview(
                                    text = ov,
                                    jumps = jumps,
                                    plain = plainTags,
                                    onFacet = { kind, value, label ->
                                        nav.navigate(Route.Facet(kind, value, label))
                                    },
                                )
                            }
                        }
                    }

                    // 季选择器（仅 1 季时自动隐藏；多季显示紧凑 LpPill 行）
                    item("seasons") {
                        Anchored(PluginAnchors.DETAIL_SEASONS) {
                            if (seasons.size <= 1) return@Anchored
                            LazyRow(
                                modifier = Modifier.fillMaxWidth().padding(top = Sp.x16),
                                contentPadding = PaddingValues(horizontal = Sp.x16),
                                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                            ) {
                                items(seasons, key = { it.id }) { s2 ->
                                    LpPill(
                                        text = s2.name,
                                        selected = s2.id == curSeason?.id,
                                        onClick = {
                                            if (s2.id == curSeason?.id) return@LpPill
                                            curSeason = s2
                                            episodes = emptyList()
                                            scope.launch {
                                                episodes = Item.list(
                                                    app.block(
                                                        "emby.seasonEpisodes",
                                                        args("parent_id" to s2.id),
                                                    ).valueOrNull,
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // 分集横滑卡带（剧集页与单集页共用同一套：单集页自动滚动并高亮当前集，无底部上下集按钮）
                    item("episodes") {
                        Anchored(PluginAnchors.DETAIL_EPISODES) {
                            if (episodes.isEmpty()) return@Anchored
                            val epTitle = if (seasons.size > 1 && curSeason != null) {
                                "${curSeason!!.name} · 选集"
                            } else {
                                "选集"
                            }
                            SectionTitle(
                                text = epTitle,
                                trailing = {
                                    Row(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(LpR.pill))
                                            .pressable({ sheet = "allEpisodes" })
                                            .padding(horizontal = Sp.x8, vertical = Sp.x6),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = "全部 ${episodes.size} 集",
                                            color = c.fg2,
                                            style = Lp.type.metaNum,
                                        )
                                        Icon(
                                            LpIcons.chevR,
                                            contentDescription = null,
                                            modifier = Modifier.size(15.dp),
                                            tint = c.fg3,
                                        )
                                    }
                                },
                            )
                            EpisodeCarousel(
                                app = app,
                                episodes = episodes,
                                currentId = route.itemId,
                                autoScrollToCurrent = isEpisode,
                                onOpen = { ep ->
                                    if (ep.id != route.itemId) {
                                        nav.navigate(Route.Detail(ep.id, "Episode"))
                                    }
                                },
                            )
                        }
                    }

                    // 合集内容（影片 / 剧集 / 其它分组）
                    if (isBoxSet) {
                        if (boxLoading) {
                            item("boxbusy") { SectionTitle("正在取合集内容…") }
                        } else if (boxMovies.isEmpty() && boxSeries.isEmpty() && boxOthers.isEmpty()) {
                            item("boxempty") { SectionTitle("这个合集里没有内容") }
                        }
                        listOf("影片" to boxMovies, "剧集" to boxSeries, "其它" to boxOthers)
                            .forEach { (label, list2) ->
                                if (list2.isEmpty()) return@forEach
                                item("box-$label") {
                                    LpRow(
                                        title = "$label · ${list2.size}",
                                        items = list2,
                                        imageUrl = { app.itemImageUrl(it, "Primary", 330) },
                                        onOpen = { it2 ->
                                            nav.navigate(
                                                Route.Detail(it2.id, it2.type.ifEmpty { "Movie" }),
                                            )
                                        },
                                    )
                                }
                            }
                    }

                    // 演职人员
                    item("people") {
                        Anchored(PluginAnchors.DETAIL_CAST) {
                            if (people.isNotEmpty()) {
                                CastRow(
                                    app = app,
                                    people = people,
                                    onPersonClick = { person ->
                                        if (person.name.isNotBlank()) {
                                            nav.navigate(Route.Search(q = person.name))
                                        }
                                    },
                                )
                            }
                        }
                    }

                    // 媒体信息（仅电影与单集）
                    if (!isSeries && !isBoxSet && ver != null) {
                        item("media") {
                            SectionTitle("媒体信息")
                            MediaCards(ver)
                        }
                    }

                    // 相似推荐
                    item("similar") {
                        Anchored(PluginAnchors.DETAIL_SIMILAR) {
                            if (similar.isEmpty()) return@Anchored
                            LpRow(
                                title = "相似推荐",
                                items = similar,
                                imageUrl = { app.itemImageUrl(it, "Primary", 330) },
                                onOpen = { nav.navigate(Route.Detail(it.id, it.type)) },
                                menu = { cardActions(app, scope, it) },
                            )
                        }
                    }

                    item("tail") {
                        Anchored(PluginAnchors.DETAIL_FOOTER, Modifier.padding(horizontal = Sp.x16)) {
                            Spacer(Modifier.height(Sp.x26))
                        }
                    }
                }
            }
        }

        // 浮动顶栏：初始透明毛玻璃圆钮，滚过头图后平滑过渡至 bgElevated + 标题
        DetailFloatingTopBar(
            title = title,
            scrolled = scrolledPastHero,
            onBack = { nav.popBackStack() },
            onMore = { sheet = "more" },
        )
    }

    /* ── 底部无边框抽屉（LpSheet） ── */
    when (sheet) {
        "version" -> LpSheet(onDismiss = { sheet = null }, title = "选择版本") {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                val autoSub = defaultVersion(versions)?.name?.let { "规则匹配 · $it" }
                    ?: "交由核心层自动选择"
                OptRow(
                    label = "自动",
                    onClick = { pickedVersion = null; sheet = null },
                    sub = autoSub,
                    selected = pickedVersion == null,
                )
                versions.forEach { v ->
                    OptRow(
                        label = v.name,
                        onClick = { pickedVersion = v.id; sheet = null },
                        sub = listOfNotNull(
                            v.container?.uppercase(),
                            fmtSize(v.sizeBytes),
                            fmtRate(v.bitrate),
                        ).joinToString(" · ").takeIf { it.isNotEmpty() },
                        selected = pickedVersion == v.id,
                        badge = if (v.preferred) "正则选中" else null,
                    )
                }
            }
        }

        "audio" -> LpSheet(onDismiss = { sheet = null }, title = "首选音轨语言") {
            val streams = ver?.of("Audio").orEmpty()
            val langs = streams.mapNotNull { it.lang }.distinct()
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (langs.isEmpty()) {
                    Dim3("这个版本里没有可选的音轨。", Modifier.padding(Sp.x12), maxLines = 3)
                }
                langs.forEach { l ->
                    OptRow(
                        label = langCn(l) ?: l,
                        onClick = {
                            audioLang = l
                            sheet = null
                            // ☠ 两项必须一起发:核心层 setPrefs 是无条件覆盖
                            scope.launch { savePrefs(app, l, subLang) }
                        },
                        sub = streams.firstOrNull { it.lang == l }?.label,
                        selected = l == audioLang,
                    )
                }
            }
        }

        "sub" -> LpSheet(onDismiss = { sheet = null }, title = "字幕轨") {
            val streams = ver?.of("Subtitle").orEmpty()
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (streams.isEmpty()) {
                    Dim3("这个版本里没有字幕轨。", Modifier.padding(Sp.x12), maxLines = 3)
                }
                streams.forEach { st ->
                    OptRow(
                        label = st.label.ifBlank { langCn(st.lang) ?: "字幕轨 ${st.index}" },
                        onClick = {
                            val lang = st.lang.orEmpty()
                            subLang = lang
                            sheet = null
                            scope.launch { savePrefs(app, audioLang, lang) }
                        },
                        sub = st.langAndCodec + if (st.isExternal) " · 外挂" else "",
                        selected = !subLang.isNullOrEmpty() && st.lang == subLang,
                    )
                }
                OptRow(
                    label = "不显示字幕",
                    onClick = {
                        subLang = ""
                        sheet = null
                        scope.launch { savePrefs(app, audioLang, "") }
                    },
                    selected = subLang == "",
                )
            }
        }

        "allEpisodes" -> AllEpisodesSheet(
            app = app,
            seasonName = curSeason?.name,
            episodes = episodes,
            currentId = route.itemId,
            onPick = { ep ->
                sheet = null
                if (ep.id != route.itemId) {
                    nav.navigate(Route.Detail(ep.id, "Episode"))
                }
            },
            onDismiss = { sheet = null },
        )

        "more" -> LpSheet(onDismiss = { sheet = null }, title = title.ifBlank { "更多" }) {
            Column {
                OptRow(
                    label = "屏蔽这个条目",
                    onClick = {
                        sheet = null
                        scope.launch {
                            runCatching {
                                app.call(
                                    "emby.setBlocked",
                                    args("id" to route.itemId, "name" to title, "blocked" to true),
                                )
                            }.onSuccess { nav.popBackStack() }.onFailure { app.report(it) }
                        }
                    },
                    sub = "从首页与媒体库中隐藏",
                )
            }
        }
    }
}

private suspend fun savePrefs(app: AppState, audio: String?, sub: String?) {
    runCatching {
        app.call(
            "prefs.setPrefs",
            JsonObject(
                buildMap {
                    put("audio_lang", JsonPrimitive(audio ?: ""))
                    put("sub_lang", JsonPrimitive(sub ?: ""))
                    put("sub_enabled", JsonPrimitive(sub != ""))
                },
            ),
        )
    }.onFailure { app.report(it) }
}

/* ───────────────────────────── 浮动顶栏 ───────────────────────────── */

@Composable
private fun DetailFloatingTopBar(
    title: String,
    scrolled: Boolean,
    onBack: () -> Unit,
    onMore: () -> Unit,
) {
    val c = Lp.colors
    val barBg by animateColorAsState(
        targetValue = if (scrolled) c.bgElevated.copy(alpha = 0.96f) else Color.Transparent,
        animationSpec = lpTween(LpDuration.fast, LpEasing.standard),
        label = "detailTopBg",
    )
    val titleAlpha by animateFloatAsState(
        targetValue = if (scrolled) 1f else 0f,
        animationSpec = lpTween(LpDuration.fast, LpEasing.standard),
        label = "detailTopTitle",
    )
    Column(Modifier.fillMaxWidth().background(barBg)) {
        Spacer(Modifier.windowInsetsTopHeight(WindowInsets.statusBars))
        Row(
            modifier = Modifier.fillMaxWidth().height(Dim.topBar).padding(horizontal = Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (scrolled) {
                LpIconButton(LpIcons.back, "返回", onClick = onBack)
            } else {
                GlassIcon(LpIcons.back, "返回", onClick = onBack)
            }
            Text(
                text = title,
                color = c.fg,
                style = Lp.type.section,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .weight(1f)
                    .padding(horizontal = Sp.x10)
                    .graphicsLayer { alpha = titleAlpha },
            )
            if (scrolled) {
                LpIconButton(LpIcons.more, "更多", onClick = onMore)
            } else {
                GlassIcon(LpIcons.more, "更多", onClick = onMore)
            }
        }
        if (scrolled) Hairline()
    }
}

/* ───────────────────────────── 头部 ───────────────────────────── */

/**
 * 剧 / 影顶部全宽大图（纯移动竖屏：无左侧叠放小海报）。
 * 顶部压暗保顶栏可读性，底部使用 [dissolve] 平滑溶入 `Lp.colors.bg`，底部居中放置艺术字 Logo 或 Display 标题。
 */
@Composable
private fun SeriesHero(
    app: AppState,
    itemId: String,
    d: JsonObject?,
    heroHeight: androidx.compose.ui.unit.Dp,
    list: LazyListState,
) {
    val c = Lp.colors
    val title = d.str("name") ?: ""
    val tagline = d.str("tagline")?.takeIf { it.isNotBlank() }

    Box(Modifier.fillMaxWidth().height(heroHeight)) {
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
                }
                .dissolve(0.46f, 0.99f),
        ) {
            NetImage(
                url = app.detailImageUrl(d, itemId, "Backdrop", 720),
                desc = null,
                m = Modifier.fillMaxSize(),
                corner = LpR.none,
                scale = ContentScale.Crop,
            )
            // 顶部轻暗幕保障状态栏与返回按钮可读性
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0.00f to Color.Black.copy(alpha = 0.48f),
                        0.26f to Color.Transparent,
                        1.00f to Color.Transparent,
                    ),
                ),
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = Sp.x20, vertical = Sp.x4),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            DetailArtTitle(
                logoUrl = app.imageUrl(itemId, "Logo", 240),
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

/** 剧 / 影居中艺术字（取不到 Logo 时回落为 Display 排版标题）。 */
@Composable
private fun DetailArtTitle(logoUrl: String?, fallback: String) {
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
        Image(
            painter = painter,
            contentDescription = fallback,
            modifier = Modifier.size(w.dp, h.dp),
            contentScale = ContentScale.Fit,
        )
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
private fun SeriesMetaLine(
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
private fun EpisodeHero(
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
                NetImage(
                    url = app.detailImageUrl(d, itemId, "Primary", 720),
                    desc = null,
                    m = Modifier.fillMaxSize(),
                    corner = LpR.none,
                    scale = ContentScale.Crop,
                )
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.verticalGradient(
                            0.00f to Color.Black.copy(alpha = 0.48f),
                            0.35f to Color.Transparent,
                            1.00f to Color.Transparent,
                        ),
                    ),
                )
            }

            // 居中毛玻璃播放图标（短按起播、长按切内核）
            val playShape = RoundedCornerShape(LpR.pill)
            Box(
                modifier = Modifier
                    .align(Alignment.Center)
                    .size(56.dp)
                    .clip(playShape)
                    .background(Color(0x8A000000))
                    .border(Dim.hairline, Color(0x33FFFFFF), playShape)
                    .pressable(onClick = onPlay, onLongClick = onLongPlay),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    LpIcons.play,
                    contentDescription = "播放",
                    modifier = Modifier.size(24.dp),
                    tint = Color.White,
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
                        Modifier.clip(RoundedCornerShape(LpR.xs)).pressable(onSeries)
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
                        .clip(RoundedCornerShape(LpR.pill))
                        .background(c.s3),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(progress)
                            .height(3.dp)
                            .clip(RoundedCornerShape(LpR.pill))
                            .background(c.primaryBg),
                    )
                }
            }
        }
    }
}

/* ───────────────────────────── 动作与配置药丸 ───────────────────────────── */

/** 单排 4 枚单色轻量图标动作：收藏（红心）、已看（绿勾）、下载、换源（无分享按钮）。 */
@Composable
private fun DetailActionRow(
    favorite: Boolean,
    played: Boolean,
    onFavorite: () -> Unit,
    onPlayed: () -> Unit,
    onDownload: () -> Unit,
    onSwitchSource: () -> Unit,
) {
    val c = Lp.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x12),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        MonoActionButton(
            icon = if (favorite) LpIcons.heartOn else LpIcons.heart,
            label = "收藏",
            active = favorite,
            activeTint = c.bad,
            onClick = onFavorite,
        )
        MonoActionButton(
            icon = LpIcons.check,
            label = "已看",
            active = played,
            activeTint = c.ok,
            onClick = onPlayed,
        )
        MonoActionButton(
            icon = LpIcons.download,
            label = "下载",
            active = false,
            activeTint = c.fg,
            onClick = onDownload,
        )
        MonoActionButton(
            icon = LpIcons.search,
            label = "换源",
            active = false,
            activeTint = c.fg,
            onClick = onSwitchSource,
        )
    }
}

@Composable
private fun MonoActionButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    activeTint: Color,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(LpR.md))
            .pressable(onClick)
            .padding(horizontal = Sp.x12, vertical = Sp.x6),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(LpR.pill))
                .background(if (active) c.s2 else c.s1),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                modifier = Modifier.size(19.dp),
                tint = if (active) activeTint else c.fg2,
            )
        }
        Spacer(Modifier.height(Sp.x6))
        Text(
            text = label,
            color = if (active) c.fg else c.fg3,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

/** 紧凑横滑配置药丸行：版本 / 音频 / 字幕 / 线路（无边框 `s1` 药丸）。 */
@Composable
private fun ConfigPillsRow(
    versions: List<Version>,
    pickedVersion: String?,
    ver: Version?,
    audioLang: String?,
    subLang: String?,
    lineLabel: String?,
    hasServer: Boolean,
    onVersion: () -> Unit,
    onAudio: () -> Unit,
    onSub: () -> Unit,
    onLine: () -> Unit,
) {
    val versionVal = when {
        pickedVersion != null -> versions.firstOrNull { it.id == pickedVersion }?.name ?: "已选"
        versions.size > 1 -> "自动"
        else -> ver?.name ?: "默认"
    }
    val audioStreams = ver?.of("Audio").orEmpty()
    val subStreams = ver?.of("Subtitle").orEmpty()
    val audioVal = trackShortLabel(audioStreams, audioLang)
    val subVal = trackShortLabel(subStreams, subLang, subOff = subLang == "")
    val lineVal = lineLabel ?: "默认"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(start = Sp.x16, end = Sp.x16, top = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        ConfigPill(
            icon = LpIcons.version,
            label = "版本",
            value = versionVal,
            highlighted = pickedVersion != null,
            enabled = versions.size > 1,
            onClick = onVersion,
        )
        ConfigPill(
            icon = LpIcons.audio,
            label = "音频",
            value = audioVal,
            highlighted = !audioLang.isNullOrEmpty(),
            enabled = audioStreams.size > 1,
            onClick = onAudio,
        )
        ConfigPill(
            icon = LpIcons.sub,
            label = "字幕",
            value = subVal,
            highlighted = subLang != null,
            enabled = subStreams.isNotEmpty(),
            onClick = onSub,
        )
        ConfigPill(
            icon = LpIcons.line,
            label = "线路",
            value = lineVal,
            highlighted = false,
            enabled = hasServer,
            onClick = onLine,
        )
    }
}

@Composable
private fun ConfigPill(
    icon: ImageVector,
    label: String,
    value: String,
    highlighted: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(LpR.pill))
            .background(if (highlighted) c.s2 else c.s1)
            .then(if (enabled) Modifier.pressable(onClick) else Modifier)
            .padding(horizontal = Sp.x12, vertical = Sp.x8),
        horizontalArrangement = Arrangement.spacedBy(Sp.x6),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp), tint = c.fg2)
        Text(
            text = "$label:",
            color = c.fg3,
            fontSize = 12.sp,
            maxLines = 1,
        )
        Text(
            text = value,
            color = c.fg,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 140.dp),
        )
        if (enabled) {
            Icon(LpIcons.chevD, contentDescription = null, modifier = Modifier.size(13.dp), tint = c.fg3)
        }
    }
}

/* ───────────────────────────── 简介与标签 ───────────────────────────── */

/**
 * 可展开 2 行简介：使用 `animateContentSize(LpSpring.smooth())` 平滑过渡，
 * 展开后展示完整剧情并露出可点击的类型 / 标签 / 工作室 `Route.Facet` 药丸。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExpandableOverview(
    text: String?,
    jumps: List<Triple<String, String, String>>,
    plain: List<String>,
    onFacet: (kind: String, value: String, label: String) -> Unit,
) {
    val c = Lp.colors
    val motionScale = LocalMotionScale.current
    val sizeSpec: FiniteAnimationSpec<IntSize> = remember(motionScale) {
        if (motionScale <= 0f) tween(0) else LpSpring.smooth()
    }
    var expanded by remember { mutableStateOf(false) }

    if (text != null) {
        Layer(
            m = Modifier.padding(start = Sp.x16, end = Sp.x16, top = Sp.x16),
            corner = LpR.md,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .animateContentSize(animationSpec = sizeSpec)
                    .clickable { expanded = !expanded }
                    .padding(horizontal = Sp.x16, vertical = Sp.x12),
            ) {
                Text(
                    text = text,
                    color = c.fg2,
                    style = Lp.type.body,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(Sp.x6))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (expanded) "收起" else "展开详情",
                        color = c.fg3,
                        style = Lp.type.meta.copy(fontWeight = FontWeight.Medium),
                    )
                }
                if (expanded && (jumps.isNotEmpty() || plain.isNotEmpty())) {
                    Spacer(Modifier.height(Sp.x10))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        verticalArrangement = Arrangement.spacedBy(Sp.x8),
                    ) {
                        jumps.forEach { (kind, value, label) ->
                            Text(
                                text = label,
                                color = c.fg2,
                                fontSize = 12.sp,
                                maxLines = 1,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(LpR.pill))
                                    .background(c.s2)
                                    .pressable({ onFacet(kind, value, label) })
                                    .padding(horizontal = Sp.x12, vertical = Sp.x6),
                            )
                        }
                        plain.forEach { p ->
                            LpTag(p)
                        }
                    }
                }
            }
        }
    } else if (jumps.isNotEmpty() || plain.isNotEmpty()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(start = Sp.x16, end = Sp.x16, top = Sp.x12),
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            jumps.forEach { (kind, value, label) ->
                LpPill(
                    text = label,
                    selected = false,
                    onClick = { onFacet(kind, value, label) },
                )
            }
            plain.forEach { p -> LpTag(p) }
        }
    }
}

/* ───────────────────────────── 分集卡带 & 全部剧集抽屉 ───────────────────────────── */

private val EpCardW = 176.dp

/**
 * 16:9 横滑分集卡带（剧集详情页与单集详情页直接复用）。
 * 单集页开启 `autoScrollToCurrent = true` 时自动滚至并高亮当前集。
 */
@Composable
private fun EpisodeCarousel(
    app: AppState,
    episodes: List<Item>,
    currentId: String,
    autoScrollToCurrent: Boolean,
    onOpen: (Item) -> Unit,
) {
    val rowState = rememberLazyListState()
    LaunchedEffect(episodes, currentId, autoScrollToCurrent) {
        if (!autoScrollToCurrent || episodes.isEmpty()) return@LaunchedEffect
        val idx = episodes.indexOfFirst { it.id == currentId }
        if (idx >= 0) rowState.scrollToItem(idx)
    }

    val h = with(LocalDensity.current) {
        EpCardW * 9 / 16 + Sp.x8 + 16.sp.toDp() + 18.sp.toDp() * 2 + 16.sp.toDp() + Sp.x6
    }

    LazyRow(
        state = rowState,
        modifier = Modifier.fillMaxWidth().height(h),
        contentPadding = PaddingValues(horizontal = Sp.x16),
        horizontalArrangement = Arrangement.spacedBy(Sp.x10),
    ) {
        itemsIndexed(episodes, key = { _, e -> e.id }, contentType = { _, _ -> "ep" }) { i, ep ->
            EpisodeCard(
                app = app,
                ep = ep,
                index = i,
                current = ep.id == currentId,
                onOpen = { onOpen(ep) },
            )
        }
    }
}

@Composable
private fun EpisodeCard(
    app: AppState,
    ep: Item,
    index: Int,
    current: Boolean,
    onOpen: () -> Unit,
) {
    val c = Lp.colors
    val epNo = ep.episodeNo ?: (index + 1).toLong()

    Column(
        modifier = Modifier.width(EpCardW).pressable(onOpen),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(16f / 9f)
                .clip(RoundedCornerShape(LpR.md))
                .then(
                    if (current) Modifier.border(2.dp, c.primaryBg, RoundedCornerShape(LpR.md))
                    else Modifier,
                ),
        ) {
            NetImage(
                url = app.itemImageUrl(ep, "Primary", 330),
                desc = ep.name,
                m = Modifier.fillMaxSize(),
                corner = LpR.md,
            )
            if (ep.played) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(Sp.x6)
                        .size(18.dp)
                        .clip(RoundedCornerShape(LpR.pill))
                        .background(c.ok),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        LpIcons.check,
                        contentDescription = "已看",
                        modifier = Modifier.size(11.dp),
                        tint = Color.White,
                    )
                }
            }
            if (ep.progress > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(22.dp)
                        .background(
                            Brush.verticalGradient(listOf(Color.Transparent, Color(0xA6000000))),
                        ),
                )
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(horizontal = Sp.x8, vertical = Sp.x6)
                        .height(2.5.dp)
                        .clip(RoundedCornerShape(LpR.pill))
                        .background(Color(0x40FFFFFF)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(ep.progress.coerceIn(0f, 1f))
                            .height(2.5.dp)
                            .clip(RoundedCornerShape(LpR.pill))
                            .background(Color.White),
                    )
                }
            }
        }
        Spacer(Modifier.height(Sp.x8))
        Text(
            text = "EP %02d".format(epNo),
            color = if (current) c.fg else c.fg3,
            style = Lp.type.metaNum.copy(
                fontWeight = if (current) FontWeight.Bold else FontWeight.SemiBold,
            ),
            maxLines = 1,
        )
        Text(
            text = ep.name,
            color = c.fg,
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        val durText = when {
            ep.progress > 0f && ep.runtimeSecs > 0 -> "还剩 ${fmtDur(ep.runtimeSecs - ep.resumeSecs)}"
            ep.runtimeSecs > 0 -> fmtDur(ep.runtimeSecs)
            else -> ""
        }
        if (durText.isNotEmpty()) {
            Text(
                text = durText,
                color = c.fg3,
                style = Lp.type.metaNum,
                maxLines = 1,
            )
        }
    }
}

private const val EP_RANGE_SIZE = 50

/** 全部剧集无边框底部抽屉：超长剧集按 50 集分段（1-50, 51-100…）。 */
@Composable
private fun AllEpisodesSheet(
    app: AppState,
    seasonName: String?,
    episodes: List<Item>,
    currentId: String,
    onPick: (Item) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = Lp.colors
    val rangeCount = ((episodes.size - 1).coerceAtLeast(0) / EP_RANGE_SIZE) + 1
    val initialRange = remember(episodes, currentId) {
        val idx = episodes.indexOfFirst { it.id == currentId }
        if (idx >= 0) idx / EP_RANGE_SIZE else 0
    }
    var rangeIdx by remember(episodes) { mutableIntStateOf(initialRange) }
    val slice = remember(episodes, rangeIdx) {
        val start = rangeIdx * EP_RANGE_SIZE
        val end = minOf(start + EP_RANGE_SIZE, episodes.size)
        if (start < end) episodes.subList(start, end) else emptyList()
    }
    val sheetTitle = seasonName?.let { "$it · 全部 ${episodes.size} 集" } ?: "全部 ${episodes.size} 集"

    LpSheet(onDismiss = onDismiss, title = sheetTitle) {
        Column(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
            if (rangeCount > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = Sp.x12),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    repeat(rangeCount) { idx ->
                        val from = idx * EP_RANGE_SIZE + 1
                        val to = minOf((idx + 1) * EP_RANGE_SIZE, episodes.size)
                        LpPill(
                            text = "$from-$to",
                            selected = idx == rangeIdx,
                            onClick = { rangeIdx = idx },
                        )
                    }
                }
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                verticalArrangement = Arrangement.spacedBy(Sp.x8),
            ) {
                itemsIndexed(slice, key = { _, e -> e.id }) { localIdx, ep ->
                    val globalIdx = rangeIdx * EP_RANGE_SIZE + localIdx
                    val epNo = ep.episodeNo ?: (globalIdx + 1).toLong()
                    val isCur = ep.id == currentId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(LpR.sm))
                            .background(if (isCur) c.s2 else c.s1)
                            .pressable({ onPick(ep) })
                            .padding(Sp.x8),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .width(104.dp)
                                .aspectRatio(16f / 9f)
                                .clip(RoundedCornerShape(LpR.xs)),
                        ) {
                            NetImage(
                                url = app.itemImageUrl(ep, "Primary", 220),
                                desc = ep.name,
                                m = Modifier.fillMaxSize(),
                                corner = LpR.xs,
                            )
                            if (ep.progress > 0f) {
                                Box(
                                    Modifier
                                        .align(Alignment.BottomStart)
                                        .fillMaxWidth()
                                        .height(2.5.dp)
                                        .background(Color(0x40FFFFFF)),
                                ) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth(ep.progress.coerceIn(0f, 1f))
                                            .height(2.5.dp)
                                            .background(Color.White),
                                    )
                                }
                            }
                        }
                        Spacer(Modifier.width(Sp.x12))
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "EP %02d".format(epNo),
                                color = if (isCur) c.fg else c.fg3,
                                style = Lp.type.metaNum.copy(fontWeight = FontWeight.SemiBold),
                            )
                            Text(
                                text = ep.name,
                                color = c.fg,
                                style = Lp.type.body.copy(fontWeight = FontWeight.Medium),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (ep.runtimeSecs > 0) {
                                Text(
                                    text = fmtDur(ep.runtimeSecs),
                                    color = c.fg3,
                                    style = Lp.type.metaNum,
                                )
                            }
                        }
                        if (ep.played) {
                            Icon(
                                LpIcons.check,
                                contentDescription = "已看",
                                modifier = Modifier.padding(start = Sp.x8).size(16.dp),
                                tint = c.ok,
                            )
                        }
                    }
                }
            }
        }
    }
}

/* ───────────────────────────── 演职人员 & 媒体信息 ───────────────────────────── */

@Composable
private fun CastRow(
    app: AppState,
    people: List<Person>,
    onPersonClick: (Person) -> Unit,
) {
    val c = Lp.colors
    SectionTitle("演职人员")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Sp.x16),
        horizontalArrangement = Arrangement.spacedBy(Sp.x12),
    ) {
        people.take(20).forEach { p ->
            Column(
                modifier = Modifier
                    .width(64.dp)
                    .clip(RoundedCornerShape(LpR.sm))
                    .pressable({ onPersonClick(p) })
                    .padding(vertical = Sp.x2),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                NetImage(
                    url = app.imageUrl(p.id, "Primary", 120),
                    desc = p.name,
                    m = Modifier.size(56.dp),
                    corner = LpR.pill,
                )
                Spacer(Modifier.height(Sp.x6))
                Text(
                    text = p.name,
                    color = c.fg,
                    fontSize = 11.5.sp,
                    lineHeight = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
                if (!p.role.isNullOrBlank()) {
                    Text(
                        text = p.role,
                        color = c.fg3,
                        fontSize = 10.sp,
                        lineHeight = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

/** 媒体信息卡（按常规 / 视频 / 音频 / 字幕分组，无描边 `s1` 层级 + `tnum` 数字）。 */
@Composable
private fun MediaCards(v: Version) {
    val video = v.of("Video").firstOrNull()
    val audio = v.of("Audio")
    val subs = v.of("Subtitle")

    InfoCard(
        title = "常规",
        summary = listOfNotNull(v.container?.uppercase(), fmtSize(v.sizeBytes)).joinToString(" · "),
        rows = listOfNotNull(
            v.container?.let { "容器" to it.uppercase() },
            fmtRate(v.bitrate)?.let { "总比特率" to it },
            v.sizeBytes?.let { "文件大小" to fmtSize(it).orEmpty() },
        ),
    )

    if (video != null) {
        InfoCard(
            title = "视频",
            summary = listOfNotNull(
                video.codec.uppercase(),
                video.height?.let { "${it}p" },
            ).joinToString(" · "),
            rows = listOfNotNull(
                "编解码器" to listOfNotNull(video.codec.uppercase(), video.profile).joinToString(" "),
                video.width?.let { w -> video.height?.let { h -> "分辨率" to "$w × $h" } },
                video.fps?.takeIf { it > 0 }?.let { "帧率" to "%.3f fps".format(it) },
                video.range?.let { "动态范围" to it },
                fmtRate(video.bitrate)?.let { "比特率" to it },
            ),
        )
    }

    audio.forEachIndexed { i, a ->
        InfoCard(
            title = if (audio.size > 1) "音频 ${i + 1}" else "音频",
            summary = listOfNotNull(langCn(a.lang), a.codec.uppercase()).joinToString(" · "),
            rows = listOfNotNull(
                "编解码器" to listOfNotNull(a.codec.uppercase(), a.profile).joinToString(" "),
                a.layout?.let { "声道" to it } ?: a.channels?.let { "声道数" to it.toString() },
                langCn(a.lang)?.let { "语言" to it },
                fmtRate(a.bitrate)?.let { "比特率" to it },
            ),
        )
    }

    if (subs.isNotEmpty()) {
        InfoCard(
            title = "字幕",
            summary = "${subs.size} 条",
            rows = subs.take(8).map { s ->
                (langCn(s.lang) ?: s.codec.uppercase()) to
                    listOfNotNull(s.codec.uppercase(), if (s.isExternal) "外挂" else "内封")
                        .joinToString(" · ")
            },
        )
    }
}

@Composable
private fun InfoCard(title: String, summary: String, rows: List<Pair<String, String>>) {
    val c = Lp.colors
    if (rows.isEmpty()) return
    Layer(
        m = Modifier.padding(start = Sp.x16, end = Sp.x16, bottom = Sp.x10),
        corner = LpR.md,
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = Sp.x16, end = Sp.x16, top = Sp.x12, bottom = Sp.x6),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, color = c.fg, style = Lp.type.body.copy(fontWeight = FontWeight.SemiBold))
                Spacer(Modifier.weight(1f))
                Text(summary, color = c.fg3, style = Lp.type.metaNum, maxLines = 1)
            }
            rows.forEachIndexed { i, (k, val2) ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = Sp.x16,
                            end = Sp.x16,
                            top = Sp.x4,
                            bottom = if (i == rows.lastIndex) Sp.x12 else Sp.x4,
                        ),
                ) {
                    Text(k, color = c.fg3, style = Lp.type.meta)
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = val2,
                        color = c.fg2,
                        style = Lp.type.metaNum,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.End,
                    )
                }
            }
        }
    }
}

/* ───────────────────────────── 小工具 ───────────────────────────── */

private fun videoQualityBadges(v: Version?): List<String> {
    val video = v?.of("Video")?.firstOrNull() ?: return emptyList()
    return buildList {
        val w = video.width ?: 0L
        val h = video.height ?: 0L
        if (w >= 3800L || h >= 2000L) add("4K")
        val range = video.range?.uppercase().orEmpty()
        when {
            "DOVI" in range || "DOLBY" in range || range == "DV" -> add("DV")
            "HDR" in range || "HLG" in range -> add("HDR")
        }
    }
}

private fun trackShortLabel(
    streams: List<Stream>?,
    prefer: String?,
    subOff: Boolean = false,
): String {
    if (subOff) return "关闭"
    val ss = streams.orEmpty()
    if (ss.isEmpty()) return "无"
    val hit = prefer?.takeIf { it.isNotEmpty() }?.let { p -> ss.firstOrNull { it.lang == p } }
    val use = hit ?: ss.firstOrNull { it.isDefault } ?: ss.first()
    return langCn(use.lang) ?: use.label.ifBlank { use.codec.uppercase() }
}
