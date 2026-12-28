package xyz.linplayer.app.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.tv.kit.CardEpisode
import xyz.linplayer.app.tv.kit.FullState
import xyz.linplayer.app.tv.kit.InlineError
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.ProvideRowKeyline
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.fmtTime
import xyz.linplayer.app.ui.pages.map
import xyz.linplayer.app.ui.theme.LpIcons

// ---------------------------------------------------------------- 独立大屏影院详情页（不复用 Emby DetailPage）

/**
 * 本地 / 网盘专属大屏详情页：
 * - 全幅暗色渐变背景大图；
 * - 左侧 2:3 高清海报 + 右侧标题/评分/年份/类型/简介 + 高对比度焦点按钮组（立即播放 / 重新匹配 / 切换分季 / 收藏）；
 * - 剧集下方展示分季胶囊 + 横向剧集选集卡片行，支持遥控器一键快速选集播放。
 */
@Composable
fun LocalPosterDetailTv(r: TvRoute.LocalPosterDetail) {
    val app = LocalApp.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val overlay = rememberOverlay()
    val scroll = rememberScrollState()
    val scrape = LocalSourceScrapeState.current
    val t = tvType

    var detailBlock by remember(r.itemId) { mutableStateOf<Block<JsonObject>>(Block.Loading) }
    var seasons by remember(r.itemId) { mutableStateOf<List<Season>>(emptyList()) }
    var selectedSeasonIdx by remember(r.itemId) { mutableIntStateOf(0) }
    var episodes by remember(r.itemId) { mutableStateOf<Block<List<Item>>>(Block.Ok(emptyList())) }
    var reload by remember { mutableIntStateOf(0) }
    var rematchOpen by remember { mutableStateOf(false) }

    LaunchedEffect(r.itemId, reload) {
        detailBlock = Block.Loading
        val dRes = app.block("emby.itemDetail", args("item_id" to r.itemId)).map { it.obj() ?: JsonObject(emptyMap()) }
        detailBlock = dRes
        val d = dRes.valueOrNull
        val tp = d.str("type_") ?: r.type
        if (tp == "Series" || tp == "Season") {
            val sList = runCatching {
                seasonsOf(app.call("emby.seriesSeasons", args("series_id" to r.itemId)))
            }.getOrDefault(emptyList())
            seasons = sList
            if (selectedSeasonIdx >= sList.size) selectedSeasonIdx = 0
        }
    }

    val currentSeason = seasons.getOrNull(selectedSeasonIdx)
    LaunchedEffect(currentSeason?.id, reload) {
        val s = currentSeason ?: return@LaunchedEffect
        episodes = Block.Loading
        episodes = app.block(
            "emby.seasonEpisodes",
            args("parent_id" to s.id, "start_index" to 0, "limit" to 200),
        ).map { Item.list(it) }
    }

    val d = detailBlock.valueOrNull
    val type = d.str("type_") ?: r.type
    val isSeries = type == "Series" || type == "Season"
    val title = d.str("name") ?: ""
    val backdropUrl = d?.let {
        it.str("backdrop_url")?.takeIf { u -> u.isNotBlank() }?.let { u -> app.proxiedImage(u, 1080) }
            ?: app.detailImageUrl(it, r.itemId, "Backdrop", 1080)
            ?: app.detailImageUrl(it, r.itemId, "Primary", 1080)
    }
    val posterUrl = d?.let {
        it.str("poster_url")?.takeIf { u -> u.isNotBlank() }?.let { u -> app.proxiedImage(u, 480) }
            ?: app.detailImageUrl(it, r.itemId, "Primary", 480)
    }

    Box(Modifier.fillMaxSize().background(TvC.bg)) {
        // 全幅暗色渐变背景图
        Box(Modifier.fillMaxWidth().height(430.dp)) {
            if (!backdropUrl.isNullOrBlank()) {
                TvImage(backdropUrl, Modifier.fillMaxSize())
            }
            Box(
                Modifier.fillMaxSize().background(
                    Brush.horizontalGradient(
                        0f to TvC.bg.copy(alpha = 0.96f),
                        0.42f to TvC.bg.copy(alpha = 0.84f),
                        0.72f to TvC.bg.copy(alpha = 0.42f),
                        1f to TvC.bg.copy(alpha = 0.18f),
                    )
                )
            )
            Box(
                Modifier.fillMaxSize().background(
                    Brush.verticalGradient(
                        0f to TvC.bg.copy(alpha = 0.30f),
                        0.45f to TvC.bg.copy(alpha = 0.36f),
                        0.78f to TvC.bg.copy(alpha = 0.90f),
                        1f to TvC.bg,
                    )
                )
            )
        }

        when (val b = detailBlock) {
            is Block.Fail -> FullState(
                LpIcons.info,
                "无法加载影视详情",
                detail = b.message,
                buttons = listOf("重试", "返回"),
                tone = TvC.bad,
                onButton = { if (it == 0) reload++ else nav.pop() },
            )
            is Block.Loading -> Row(
                Modifier.fillMaxSize().padding(horizontal = TvDim.safeH, vertical = 52.dp),
                horizontalArrangement = Arrangement.spacedBy(TvSp.x32),
            ) {
                Skel(Modifier.size(176.dp, 264.dp), TvR.lg)
                Column(verticalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                    Skel(Modifier.width(340.dp).height(36.dp))
                    Skel(Modifier.width(260.dp).height(18.dp))
                    Skel(Modifier.width(480.dp).height(64.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                        Skel(Modifier.size(132.dp, 40.dp), TvR.md)
                        Skel(Modifier.size(110.dp, 40.dp), TvR.md)
                    }
                }
            }
            is Block.Ok -> {
                val obj = b.value
                val origTitle = obj.str("original_title")?.takeIf { it.isNotBlank() && it != title }
                val tagline = obj.str("tagline")?.takeIf { it.isNotBlank() }
                val overview = obj.str("overview")?.trim().orEmpty()
                val rating = obj.dbl("rating")?.takeIf { it > 0 }
                val year = obj.long("year")
                val runtime = obj.dbl("runtime_secs")?.takeIf { it > 0 }
                val genres = obj.strList("genres").take(4)
                val fileName = obj.str("file_name")?.takeIf { it.isNotBlank() }
                var isFav by remember(r.itemId, obj) { mutableStateOf(obj.bool("is_favorite")) }
                val epList = episodes.valueOrNull.orEmpty()
                val nextPlayEp = remember(epList) {
                    epList.firstOrNull { it.resumeSecs > 0 && !it.played }
                        ?: epList.firstOrNull { !it.played }
                        ?: epList.firstOrNull()
                }

                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(scroll)
                        .padding(top = 46.dp, bottom = 52.dp),
                ) {
                    // 主视觉分栏：左侧高清海报 + 右侧元数据与操作按钮组
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = TvDim.safeH),
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x32),
                        verticalAlignment = Alignment.Top,
                    ) {
                        // 左侧 2:3 高清海报
                        Box(
                            Modifier
                                .size(176.dp, 264.dp)
                                .shadow(18.dp, TvR.lg)
                                .clip(TvR.lg)
                                .border(1.dp, Color(0x33FFFFFF), TvR.lg),
                        ) {
                            TvImage(posterUrl)
                            if (rating != null) {
                                Box(
                                    Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(8.dp)
                                        .clip(TvR.sm)
                                        .background(Color(0xD90A0A0E))
                                        .border(0.8.dp, Color(0x52D9AE5F), TvR.sm)
                                        .padding(horizontal = 7.dp, vertical = 3.dp),
                                ) {
                                    Text(
                                        text = "★ %.1f".format(rating),
                                        color = TvC.acc,
                                        fontSize = 12.sp,
                                        fontWeight = TvW.bold,
                                    )
                                }
                            }
                        }

                        // 右侧简介、元数据与高对比度按钮组
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = title,
                                style = TextStyle(
                                    color = TvC.fg,
                                    fontSize = 30.sp,
                                    lineHeight = 36.sp,
                                    fontWeight = TvW.bold,
                                    shadow = Shadow(Color(0xCC000000), Offset(0f, 2f), 10f),
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )

                            val subTitle = listOfNotNull(origTitle, tagline).joinToString(" · ")
                            if (subTitle.isNotBlank()) {
                                Spacer(Modifier.height(TvSp.x4))
                                TvText(subTitle, t.meta, TvC.fg2, maxLines = 1)
                            }

                            Spacer(Modifier.height(TvSp.x12))
                            // 元数据胶囊行
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
                            ) {
                                if (rating != null) {
                                    SpecCapsule("★ %.1f".format(rating), accent = true)
                                }
                                if (year != null) {
                                    SpecCapsule(year.toString())
                                }
                                if (runtime != null) {
                                    SpecCapsule(fmtTime(runtime))
                                }
                                if (isSeries && seasons.isNotEmpty()) {
                                    SpecCapsule("共 ${seasons.size} 季")
                                }
                                genres.forEach { g -> SpecCapsule(g) }
                            }

                            if (overview.isNotBlank()) {
                                Spacer(Modifier.height(TvSp.x12))
                                OverviewBlock(overview, lines = 4, overlay = overlay, key = "ldetail.overview")
                            }

                            if (fileName != null && !isSeries) {
                                Spacer(Modifier.height(TvSp.x8))
                                TvText("文件：$fileName", t.meta, TvC.fg3, mono = true, maxLines = 1)
                            }

                            Spacer(Modifier.height(TvSp.x20))
                            // 高对比度焦点按钮组
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val playLabel = when {
                                    isSeries && nextPlayEp != null -> {
                                        val epTag = if (nextPlayEp.seasonNo != null && nextPlayEp.episodeNo != null) {
                                            "S${nextPlayEp.seasonNo}E${nextPlayEp.episodeNo}"
                                        } else {
                                            nextPlayEp.name.take(8)
                                        }
                                        if (nextPlayEp.resumeSecs > 0) "继续播放 $epTag" else "立即播放 $epTag"
                                    }
                                    (obj.dbl("resume_secs") ?: 0.0) > 0 -> "继续播放"
                                    else -> "立即播放"
                                }
                                TvButton(
                                    label = playLabel,
                                    icon = LpIcons.play,
                                    primary = true,
                                    modifier = Modifier.memo("ldetail.play", initial = true),
                                    onClick = {
                                        if (isSeries) {
                                            val target = nextPlayEp
                                            if (target != null) {
                                                nav.push(TvRoute.Player(target.id, cardTitleOf(target)))
                                            } else {
                                                app.toast("当前分季暂无可播放集数", ToastKind.Info)
                                            }
                                        } else {
                                            nav.push(TvRoute.Player(r.itemId, title))
                                        }
                                    },
                                )

                                if (scrape != null) {
                                    TvButton(
                                        label = "重新匹配",
                                        icon = LpIcons.refresh,
                                        modifier = Modifier.memo("ldetail.rematch"),
                                        onClick = { rematchOpen = true },
                                    )
                                }

                                if (isSeries && seasons.size > 1) {
                                    TvButton(
                                        label = "切换分季",
                                        icon = LpIcons.list,
                                        modifier = Modifier.memo("ldetail.seasons"),
                                        onClick = {
                                            overlay.open {
                                                TvSidePanel("选择分季", onClose = { overlay.close() }) {
                                                    seasons.forEachIndexed { idx, s ->
                                                        PanelItem(
                                                            label = s.name.ifBlank { "第 ${s.index ?: (idx + 1)} 季" },
                                                            value = if (s.childCount > 0) "${s.childCount} 集" else null,
                                                            selected = idx == selectedSeasonIdx,
                                                            focused = idx == selectedSeasonIdx,
                                                            onClick = {
                                                                selectedSeasonIdx = idx
                                                                overlay.close()
                                                            },
                                                        )
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }

                                TvButton(
                                    label = if (isFav) "已收藏" else "收藏",
                                    icon = if (isFav) LpIcons.heartOn else LpIcons.heart,
                                    modifier = Modifier.memo("ldetail.fav"),
                                    onClick = {
                                        val nextFav = !isFav
                                        isFav = nextFav
                                        scope.launch {
                                            runCatching {
                                                app.call("emby.setFavorite", args("item_id" to r.itemId, "fav" to nextFav))
                                            }.onSuccess {
                                                app.toast(if (nextFav) "已加入收藏" else "已取消收藏", ToastKind.Ok)
                                            }.onFailure {
                                                isFav = !nextFav
                                                app.report(it)
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }

                    // 下方横向剧集选集卡片行（支持 D-Pad 快速选集播放）
                    if (isSeries && seasons.isNotEmpty()) {
                        Spacer(Modifier.height(TvSp.x32))
                        DetailSectionHeader(
                            title = "分集选看",
                            meta = currentSeason?.let { s ->
                                val sName = s.name.ifBlank { "第 ${s.index ?: (selectedSeasonIdx + 1)} 季" }
                                "$sName · 共 ${epList.size} 集"
                            },
                            modifier = Modifier.padding(horizontal = TvDim.safeH),
                            trailing = if (seasons.size > 1) {
                                {
                                    DetailPillTabs(
                                        items = seasons.mapIndexed { idx, s ->
                                            s.name.ifBlank { "第 ${s.index ?: (idx + 1)} 季" }
                                        },
                                        selected = selectedSeasonIdx,
                                        itemModifier = { idx -> Modifier.memo("ldetail.s.$idx") },
                                        onSelect = { idx -> selectedSeasonIdx = idx },
                                    )
                                }
                            } else null,
                        )
                        Spacer(Modifier.height(TvSp.x12))
                        when (val epBlock = episodes) {
                            is Block.Loading -> Row(
                                Modifier.padding(start = TvDim.safeH),
                                horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
                            ) {
                                repeat(5) { Skel(Modifier.size(TvDim.epW, TvDim.epH), TvR.md) }
                            }
                            is Block.Fail -> InlineError(epBlock.message, Modifier.padding(start = TvDim.safeH))
                            is Block.Ok -> if (epBlock.value.isEmpty()) {
                                TvText("这一季还没有已刮削的视频文件", t.body, TvC.fg3, Modifier.padding(horizontal = TvDim.safeH))
                            } else {
                                ProvideRowKeyline(TvDim.safeH) {
                                    LazyRow(
                                        contentPadding = PaddingValues(start = TvDim.safeH, end = TvDim.safeH, top = 8.dp, bottom = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
                                    ) {
                                        itemsIndexed(epBlock.value, key = { _, ep -> ep.id }) { idx, ep ->
                                            val no = ep.episodeNo?.let { "E%02d".format(it) } ?: "E%02d".format(idx + 1)
                                            val epImg = ep.posterUrl?.let { app.proxiedImage(it, 260) }
                                                ?: app.itemImageUrl(ep, "Primary", 260)
                                                ?: backdropUrl
                                            val epSub = listOfNotNull(
                                                ep.runtimeSecs.takeIf { it > 0 }?.let { fmtTime(it) },
                                                if (ep.resumeSecs > 0 && ep.runtimeSecs > ep.resumeSecs) remainText(ep.runtimeSecs - ep.resumeSecs) else null,
                                            ).joinToString(" · ")
                                            CardEpisode(
                                                cover = { TvImage(epImg) },
                                                no = no,
                                                title = ep.name.ifBlank { "第 ${ep.episodeNo ?: (idx + 1)} 集" },
                                                sub = epSub,
                                                progress = ep.progress.takeIf { it > 0f },
                                                done = ep.played,
                                                current = nextPlayEp?.id == ep.id,
                                                modifier = Modifier.memo("ldetail.ep.${ep.id}"),
                                                onClick = {
                                                    nav.push(TvRoute.Player(ep.id, cardTitleOf(ep)))
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // 演职人员行（若后端返回了 TMDB 演职人员）
                    val people = obj["people"].arr().mapNotNull { it.obj() }.mapNotNull { p ->
                        val pid = p.str("id") ?: return@mapNotNull null
                        Person(
                            id = pid,
                            name = p.str("name") ?: "",
                            role = p.str("role"),
                            type = p.str("type_"),
                            hasPrimary = p.bool("has_primary"),
                            imageUrl = p.str("image_url")?.takeIf { it.isNotBlank() },
                        )
                    }
                    if (people.isNotEmpty()) {
                        PeopleBlock(people, "ldetail.people")
                    }
                }
            }
        }

        OverlayHost(overlay)

        if (rematchOpen && scrape != null && d != null) {
            TvRematchDialog(
                serverId = scrape.serverId,
                targetId = r.itemId,
                initialTitle = title,
                initialMediaType = if (isSeries) "tv" else "movie",
                onDismiss = { rematchOpen = false },
                onMatched = { newId ->
                    rematchOpen = false
                    if (newId.isNotBlank() && newId != r.itemId) {
                        nav.replaceTop(TvRoute.LocalPosterDetail(newId, type))
                    } else {
                        reload++
                    }
                },
            )
        }
    }
}
