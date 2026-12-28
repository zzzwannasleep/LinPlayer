package xyz.linplayer.app.ui.pages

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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavController
import androidx.navigation.toRoute
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.Body
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.ErrorState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.NetImage
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

/**
 * 本地 / 网盘海报墙专属独立影视详情页（不复用 Emby DetailPage）。
 *
 * 包含：
 * - 沉浸式高清背景图头部 + 浮动玻璃返回与「重新匹配」按钮
 * - 2:3 精装海报 + 标题/原名/评分/年份/时长/类型胶囊
 * - 电影一键播放 / 剧集一键续播 + 收藏/已看标记
 * - 剧集分季 Tab 与选集列表（含缩略图、集数、时长、续播进度）
 * - 原始文件路径 / 媒体版本规格展示 + 「手动纠偏 / 重新匹配」入口（接入 RematchSheet）
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalPosterDetailPage(nav: NavController, entry: NavBackStackEntry) {
    val route = entry.toRoute<Route.LocalDetail>()
    val app = LocalApp.current
    val c = Lp.colors
    val scope = rememberCoroutineScope()
    val session by app.session.collectAsStateWithLifecycle()

    val serverId = route.serverId.ifBlank { session?.server.orEmpty() }
    var currentItemId by remember(route.itemId) { mutableStateOf(route.itemId) }
    var reload by remember { mutableIntStateOf(0) }

    var detail by remember(currentItemId) { mutableStateOf<Block<JsonObject>>(Block.Loading) }
    var versions by remember(currentItemId) { mutableStateOf<List<Version>>(emptyList()) }
    var pickedVersion by remember(currentItemId) { mutableStateOf<Version?>(null) }

    var seasons by remember(currentItemId) { mutableStateOf<List<Item>>(emptyList()) }
    var activeSeason by remember(currentItemId) { mutableStateOf<Item?>(null) }
    var episodes by remember(currentItemId) { mutableStateOf<List<Item>>(emptyList()) }
    var loadingEpisodes by remember(currentItemId) { mutableStateOf(false) }

    var favorite by remember(currentItemId) { mutableStateOf(false) }
    var played by remember(currentItemId) { mutableStateOf(false) }
    var expandOverview by remember(currentItemId) { mutableStateOf(false) }
    var showRematch by remember { mutableStateOf(false) }

    LaunchedEffect(currentItemId, reload) {
        detail = Block.Loading
        launch {
            val d = app.block("emby.itemDetail", args("item_id" to currentItemId))
            detail = when (d) {
                is Block.Ok -> Block.Ok(d.value.obj() ?: JsonObject(emptyMap()))
                is Block.Fail -> d
                else -> Block.Loading
            }
            val o = d.valueOrNull.obj()
            favorite = o.bool("is_favorite")
            played = o.bool("played")

            val itemType = o.str("type_").orEmpty().ifBlank { route.type }
            val seriesId = o.str("series_id") ?: currentItemId.takeIf { itemType == "Series" }
            if (seriesId != null && (itemType == "Series" || itemType == "Season" || itemType == "Episode")) {
                launch {
                    val loadedSeasons = Item.list(
                        app.block("emby.seriesSeasons", args("series_id" to seriesId)).valueOrNull,
                    )
                    seasons = loadedSeasons
                    val targetSeason = loadedSeasons.firstOrNull { it.id == o.str("season_id") }
                        ?: loadedSeasons.firstOrNull()
                    activeSeason = targetSeason
                    if (targetSeason != null) {
                        loadingEpisodes = true
                        episodes = Item.list(
                            app.block("emby.seasonEpisodes", args("parent_id" to targetSeason.id)).valueOrNull,
                        )
                        loadingEpisodes = false
                    }
                }
            }
        }
        launch {
            val vs = Version.list(app.block("emby.itemMedia", args("item_id" to currentItemId)).valueOrNull)
            versions = vs
            pickedVersion = defaultVersion(vs) ?: vs.firstOrNull()
        }
    }

    val d = detail.valueOrNull
    val itemType = d.str("type_").orEmpty().ifBlank { route.type }
    val isSeries = itemType == "Series"
    val title = d.str("name").orEmpty().ifBlank { "影片详情" }
    val originalTitle = d.str("original_title")?.takeIf { it.isNotBlank() && it != title }
    val overview = d.str("overview").orEmpty()
    val year = d.long("year")
    val rating = d.dbl("rating")
    val runtimeSecs = d.dbl("runtime_secs") ?: 0.0
    val genres = d.strList("genres")
    val fileName = d.str("file_name")?.takeIf { it.isNotBlank() }
    val backdropUrl = app.detailImageUrl(d, currentItemId, "Backdrop", 720)
    val posterUrl = app.detailImageUrl(d, currentItemId, "Primary", 480)

    val playMovie: () -> Unit = {
        val v = pickedVersion ?: versions.firstOrNull()
        nav.navigate(Route.Player(currentItemId, title, versionId = v?.id, ar = arOf(v)))
    }

    val playSeriesDefault: () -> Unit = {
        val nextEp = episodes.firstOrNull { !it.played } ?: episodes.firstOrNull()
        if (nextEp != null) {
            val epLabel = if (nextEp.seasonNo != null && nextEp.episodeNo != null) {
                "$title S${nextEp.seasonNo}E${nextEp.episodeNo}"
            } else {
                "$title ${nextEp.name}".trim()
            }
            nav.navigate(Route.Player(nextEp.id, epLabel))
        } else {
            app.toast("暂无可播放的分集")
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bg),
    ) {
        when (val st = detail) {
            is Block.Loading -> {
                Column(Modifier.fillMaxSize()) {
                    Skeleton(Modifier.fillMaxWidth().height(260.dp), 0.dp)
                    Column(
                        Modifier.padding(Sp.x16),
                        verticalArrangement = Arrangement.spacedBy(Sp.x12),
                    ) {
                        Skeleton(Modifier.fillMaxWidth(0.65f).height(24.dp), 6.dp)
                        Skeleton(Modifier.fillMaxWidth().height(46.dp), LpRadius.pill)
                        Skeleton(Modifier.fillMaxWidth().height(90.dp), LpRadius.card)
                    }
                }
            }

            is Block.Fail -> {
                Box(Modifier.fillMaxSize().statusBarsPadding()) {
                    ErrorState(st.message, onRetry = { reload++ })
                }
            }

            is Block.Ok -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 32.dp),
                ) {
                    // 1. 沉浸式背景图头部
                    item(key = "header") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(290.dp),
                        ) {
                            if (!backdropUrl.isNullOrBlank()) {
                                NetImage(
                                    url = backdropUrl,
                                    desc = title,
                                    m = Modifier.fillMaxSize(),
                                    scale = ContentScale.Crop,
                                )
                            } else {
                                Box(
                                    Modifier
                                        .fillMaxSize()
                                        .background(Brush.verticalGradient(listOf(c.s2, c.bg))),
                                )
                            }

                            // 渐变融入背景
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            0.0f to Color.Black.copy(alpha = 0.48f),
                                            0.45f to Color.Black.copy(alpha = 0.24f),
                                            0.82f to c.bg.copy(alpha = 0.88f),
                                            1.0f to c.bg,
                                        ),
                                    ),
                            )

                            // 底部海报 + 标题信息叠加
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .fillMaxWidth()
                                    .padding(horizontal = Sp.x16, vertical = Sp.x8),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                verticalAlignment = Alignment.Bottom,
                            ) {
                                // 2:3 精装海报
                                val posterShape = RoundedCornerShape(14.dp)
                                Box(
                                    modifier = Modifier
                                        .width(102.dp)
                                        .aspectRatio(2f / 3f)
                                        .clip(posterShape)
                                        .background(c.s2)
                                        .border(
                                            1.dp,
                                            Brush.verticalGradient(
                                                listOf(Color.White.copy(alpha = 0.28f), Color.White.copy(alpha = 0.06f)),
                                            ),
                                            posterShape,
                                        ),
                                ) {
                                    NetImage(
                                        url = posterUrl,
                                        desc = title,
                                        m = Modifier.fillMaxSize(),
                                        scale = ContentScale.Crop,
                                    )
                                }

                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(Sp.x6),
                                ) {
                                    Text(
                                        text = title,
                                        color = c.fg,
                                        style = Lp.type.title.copy(fontSize = 21.sp, fontWeight = FontWeight.Bold),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    originalTitle?.let {
                                        Text(
                                            text = it,
                                            color = c.fg3,
                                            style = Lp.type.meta,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                                    ) {
                                        if (rating != null && rating > 0.0) {
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(LpRadius.pill))
                                                    .background(c.goldDim)
                                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                                            ) {
                                                Text(
                                                    text = "★ %.1f".format(rating),
                                                    color = c.gold,
                                                    style = Lp.type.meta.copy(fontWeight = FontWeight.Bold),
                                                )
                                            }
                                        }
                                        year?.let {
                                            Text(it.toString(), color = c.fg2, style = Lp.type.meta)
                                        }
                                        if (runtimeSecs > 60) {
                                            val mins = (runtimeSecs / 60).toInt()
                                            Text("· ${mins} 分钟", color = c.fg2, style = Lp.type.meta)
                                        }
                                    }
                                    if (genres.isNotEmpty()) {
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                                            verticalArrangement = Arrangement.spacedBy(Sp.x4),
                                        ) {
                                            genres.take(4).forEach { g ->
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(LpRadius.pill))
                                                        .background(c.s2)
                                                        .border(Dim.hairline, c.line, RoundedCornerShape(LpRadius.pill))
                                                        .padding(horizontal = 8.dp, vertical = 2.dp),
                                                ) {
                                                    Text(g, color = c.fg2, style = Lp.type.meta.copy(fontSize = 11.sp))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 2. 播放与快捷操作栏
                    item(key = "actions") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Sp.x16, vertical = Sp.x12),
                            verticalArrangement = Arrangement.spacedBy(Sp.x10),
                        ) {
                            // 主播放按钮
                            val playText = if (isSeries) {
                                val nextEp = episodes.firstOrNull { !it.played } ?: episodes.firstOrNull()
                                if (nextEp != null && nextEp.seasonNo != null && nextEp.episodeNo != null) {
                                    "播放 S${nextEp.seasonNo}E${nextEp.episodeNo}"
                                } else {
                                    "播放剧集"
                                }
                            } else {
                                "立即播放"
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .clip(RoundedCornerShape(LpRadius.pill))
                                    .background(c.primaryBg)
                                    .pressable({ if (isSeries) playSeriesDefault() else playMovie() }),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Icon(LpIcons.play, null, Modifier.size(18.dp), tint = c.primaryFg)
                                Spacer(Modifier.width(Sp.x8))
                                Text(
                                    text = playText,
                                    color = c.primaryFg,
                                    style = Lp.type.body.copy(fontWeight = FontWeight.Bold),
                                )
                            }

                            // 收藏 / 已看 / 手动纠偏
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                            ) {
                                DetailActionChip(
                                    icon = if (favorite) LpIcons.heartOn else LpIcons.heart,
                                    label = if (favorite) "已收藏" else "收藏",
                                    active = favorite,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        val next = !favorite
                                        favorite = next
                                        scope.launch {
                                            runCatching {
                                                app.call("emby.setFavorite", args("item_id" to currentItemId, "fav" to next))
                                            }.onFailure {
                                                favorite = !next
                                                app.report(it)
                                            }
                                        }
                                    },
                                )
                                DetailActionChip(
                                    icon = LpIcons.check,
                                    label = if (played) "已观看" else "标为已看",
                                    active = played,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        val next = !played
                                        played = next
                                        scope.launch {
                                            runCatching {
                                                app.call("emby.setPlayed", args("item_id" to currentItemId, "played" to next))
                                            }.onFailure {
                                                played = !next
                                                app.report(it)
                                            }
                                        }
                                    },
                                )
                                DetailActionChip(
                                    icon = LpIcons.sparkle,
                                    label = "重新匹配",
                                    active = false,
                                    modifier = Modifier.weight(1f),
                                    onClick = { showRematch = true },
                                )
                            }
                        }
                    }

                    // 3. 简介
                    if (overview.isNotBlank()) {
                        item(key = "overview") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = Sp.x16, vertical = Sp.x4)
                                    .clip(RoundedCornerShape(LpRadius.card))
                                    .background(c.s1)
                                    .border(Dim.hairline, c.line, RoundedCornerShape(LpRadius.card))
                                    .clickable { expandOverview = !expandOverview }
                                    .padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(Sp.x6),
                            ) {
                                Text(
                                    text = "剧情简介",
                                    color = c.fg,
                                    style = Lp.type.meta.copy(fontWeight = FontWeight.SemiBold),
                                )
                                Text(
                                    text = overview,
                                    color = c.fg2,
                                    style = Lp.type.body.copy(fontSize = 13.5.sp, lineHeight = 20.sp),
                                    maxLines = if (expandOverview) Int.MAX_VALUE else 4,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }

                    // 4. 剧集分季 Tab 与选集列表
                    if (isSeries && seasons.isNotEmpty()) {
                        item(key = "seasons-tabs") {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = Sp.x16),
                                verticalArrangement = Arrangement.spacedBy(Sp.x10),
                            ) {
                                Text(
                                    text = "分集选集",
                                    color = c.fg,
                                    style = Lp.type.section.copy(fontSize = 16.sp, fontWeight = FontWeight.Bold),
                                    modifier = Modifier.padding(horizontal = Sp.x16),
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = Sp.x16),
                                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                                ) {
                                    seasons.forEach { s ->
                                        LpPill(
                                            text = s.name.ifBlank { "第 ${s.seasonNo ?: 1} 季" },
                                            selected = activeSeason?.id == s.id,
                                            onClick = {
                                                if (activeSeason?.id == s.id) return@LpPill
                                                activeSeason = s
                                                scope.launch {
                                                    loadingEpisodes = true
                                                    episodes = Item.list(
                                                        app.block("emby.seasonEpisodes", args("parent_id" to s.id)).valueOrNull,
                                                    )
                                                    loadingEpisodes = false
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        if (loadingEpisodes) {
                            items(4) {
                                Box(Modifier.padding(horizontal = Sp.x16, vertical = Sp.x4)) {
                                    Skeleton(Modifier.fillMaxWidth().height(76.dp), LpRadius.card)
                                }
                            }
                        } else if (episodes.isEmpty()) {
                            item(key = "ep-empty") {
                                Dim3(
                                    "当前季暂无可播放分集",
                                    Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12),
                                )
                            }
                        } else {
                            items(episodes, key = { it.id }) { ep ->
                                EpisodeRowCard(
                                    episode = ep,
                                    seriesTitle = title,
                                    onClick = {
                                        val epTitle = if (ep.seasonNo != null && ep.episodeNo != null) {
                                            "$title S${ep.seasonNo}E${ep.episodeNo}"
                                        } else {
                                            "$title ${ep.name}".trim()
                                        }
                                        nav.navigate(Route.Player(ep.id, epTitle))
                                    },
                                )
                            }
                        }
                    }

                    // 5. 原始文件与媒体版本 + 手动纠偏
                    item(key = "file-info") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Sp.x16, vertical = Sp.x16)
                                .clip(RoundedCornerShape(LpRadius.card))
                                .background(c.s1)
                                .border(Dim.hairline, c.line, RoundedCornerShape(LpRadius.card))
                                .padding(14.dp)
                                .navigationBarsPadding(),
                            verticalArrangement = Arrangement.spacedBy(Sp.x10),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = "文件与匹配信息",
                                    color = c.fg,
                                    style = Lp.type.meta.copy(fontWeight = FontWeight.SemiBold),
                                )
                                LpButton(
                                    text = "手动纠偏",
                                    onClick = { showRematch = true },
                                    kind = BtnKind.Secondary,
                                )
                            }

                            if (versions.isNotEmpty()) {
                                versions.forEachIndexed { idx, v ->
                                    if (idx > 0) Hairline()
                                    val isPicked = pickedVersion?.id == v.id
                                    val specs = buildList {
                                        v.of("Video").firstOrNull()?.let { vs ->
                                            val h = vs.height ?: 0L
                                            if (h >= 2100) add("4K")
                                            else if (h >= 1000) add("1080P")
                                            else if (h >= 700) add("720P")
                                            if (vs.codec.isNotBlank()) add(vs.codec.uppercase())
                                        }
                                        v.container?.takeIf { it.isNotBlank() }?.let { add(it.uppercase()) }
                                        v.sizeBytes?.takeIf { it > 0 }?.let { fmtSize(it)?.let(::add) }
                                    }.joinToString(" · ")

                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(if (isPicked) c.s2 else Color.Transparent)
                                            .clickable { pickedVersion = v }
                                            .padding(horizontal = Sp.x8, vertical = Sp.x6),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                                    ) {
                                        Icon(
                                            LpIcons.file,
                                            null,
                                            Modifier.size(16.dp),
                                            tint = if (isPicked) c.gold else c.fg3,
                                        )
                                        Column(Modifier.weight(1f)) {
                                            Text(
                                                text = v.name,
                                                color = c.fg,
                                                style = Lp.type.meta.copy(fontWeight = FontWeight.Medium),
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (specs.isNotBlank()) {
                                                Text(
                                                    text = specs,
                                                    color = c.fg3,
                                                    style = Lp.type.meta.copy(fontSize = 11.sp),
                                                )
                                            }
                                        }
                                    }
                                }
                            } else if (fileName != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                                ) {
                                    Icon(LpIcons.file, null, Modifier.size(16.dp), tint = c.fg3)
                                    Text(
                                        text = fileName,
                                        color = c.fg2,
                                        style = Lp.type.meta,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            } else {
                                Dim3("如果海报、剧名或分集识别有误，点击右上角「手动纠偏」可搜索 TMDB 重新绑定。")
                            }
                        }
                    }
                }
            }
        }

        // 浮动顶栏：返回 + 重新匹配
        Row(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = Sp.x16, vertical = Sp.x10),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .lpGlass(shape = CircleShape, alpha = 0.72f, border = true)
                    .clickable { nav.popBackStack() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(LpIcons.back, "返回", Modifier.size(20.dp), tint = c.fg)
            }
            Row(
                modifier = Modifier
                    .lpGlass(shape = RoundedCornerShape(LpRadius.pill), alpha = 0.72f, border = true)
                    .clickable { showRematch = true }
                    .padding(horizontal = Sp.x12, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Sp.x6),
            ) {
                Icon(LpIcons.sparkle, null, Modifier.size(14.dp), tint = c.gold)
                Text(
                    text = "重新匹配",
                    color = c.fg,
                    style = Lp.type.meta.copy(fontWeight = FontWeight.SemiBold),
                )
            }
        }
    }

    if (showRematch && serverId.isNotBlank()) {
        RematchSheet(
            serverId = serverId,
            targetId = currentItemId,
            initialQuery = title,
            initialMediaType = if (isSeries) "tv" else "movie",
            onDismiss = { showRematch = false },
            onApplied = { newId ->
                showRematch = false
                if (newId.isNotBlank()) currentItemId = newId
                reload++
            },
        )
    }
}

@Composable
private fun DetailActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val shape = RoundedCornerShape(LpRadius.card)
    Row(
        modifier = modifier
            .height(40.dp)
            .clip(shape)
            .background(if (active) c.goldDim else c.s1)
            .border(Dim.hairline, if (active) c.gold.copy(alpha = 0.45f) else c.line, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = Sp.x8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, Modifier.size(15.dp), tint = if (active) c.gold else c.fg2)
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            color = if (active) c.gold else c.fg2,
            style = Lp.type.meta.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}

@Composable
private fun EpisodeRowCard(
    episode: Item,
    seriesTitle: String,
    onClick: () -> Unit,
) {
    val app = LocalApp.current
    val c = Lp.colors
    val shape = RoundedCornerShape(LpRadius.card)
    val thumbUrl = app.itemImageUrl(episode, "Primary", 330)
    val epTag = episode.episodeNo?.let { "E%02d".format(it) } ?: "集"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.x16, vertical = Sp.x4)
            .clip(shape)
            .background(c.s1)
            .border(Dim.hairline, c.line, shape)
            .pressable(onClick)
            .padding(Sp.x10),
        horizontalArrangement = Arrangement.spacedBy(Sp.x12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 16:9 分集缩略图
        val thumbShape = RoundedCornerShape(10.dp)
        Box(
            modifier = Modifier
                .width(116.dp)
                .aspectRatio(16f / 9f)
                .clip(thumbShape)
                .background(c.s2),
        ) {
            NetImage(
                url = thumbUrl,
                desc = episode.name,
                m = Modifier.fillMaxSize(),
                scale = ContentScale.Crop,
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(5.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.68f))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            ) {
                Text(
                    text = epTag,
                    color = Color.White,
                    style = Lp.type.meta.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                )
            }
            if (episode.progress > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.White.copy(alpha = 0.2f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(episode.progress)
                            .background(c.gold),
                    )
                }
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = episode.name.ifBlank { "$seriesTitle $epTag" },
                color = c.fg,
                style = Lp.type.body.copy(fontSize = 14.sp, fontWeight = FontWeight.Medium),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val sub = buildList {
                if (episode.runtimeSecs > 60) add("${(episode.runtimeSecs / 60).toInt()} 分钟")
                if (episode.played) add("已观看")
                else if (episode.progress > 0f) add("看到 ${(episode.progress * 100).toInt()}%")
            }.joinToString(" · ")
            if (sub.isNotBlank()) {
                Text(
                    text = sub,
                    color = c.fg3,
                    style = Lp.type.meta.copy(fontSize = 11.5.sp),
                    maxLines = 1,
                )
            }
        }

        Icon(LpIcons.play, null, Modifier.size(16.dp), tint = c.fg2)
    }
}
