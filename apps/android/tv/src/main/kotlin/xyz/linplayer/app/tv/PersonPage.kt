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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Text
import coil3.compose.AsyncImage
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.Block
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.block
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.ProvideColumnSpec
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
import xyz.linplayer.app.ui.pages.map
import xyz.linplayer.app.ui.theme.LpIcons

private const val PersonGridCols = 6

/**
 * TV 端演职人员详情页：头像 + 人物生平与出生信息 + 参演电影/剧集画廊网格。
 *
 * ★ 详情与参演作品并发拉取、各自容错：作品接口抖动不隐藏人物信息，详情失败仍显示参演作品。
 */
@Composable
fun PersonPage(r: TvRoute.Person) {
    val app = LocalApp.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val overlay = rememberOverlay()
    val server = app.session.collectAsStateWithLifecycle().value?.server
    val ck = "tv.person.${r.personId}.$server"

    var detail by keepState<Block<JsonObject>>("$ck.d") { Block.Loading }
    var works by keepState<Block<List<Item>>>("$ck.w") { Block.Loading }
    var filter by keepState("$ck.filter") { 0 } // 0=全部 1=电影 2=剧集
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(r.personId, server, reload) {
        launch {
            detail = app.block("emby.personDetail", args("person_id" to r.personId, "person_name" to r.name))
                .map { it.obj() ?: JsonObject(emptyMap()) }
        }
        launch {
            works = app.block("emby.personItems", args("person_id" to r.personId, "limit" to 60))
                .map { Item.list(it) }
        }
    }

    val d = detail.valueOrNull
    val displayName = d.str("name")?.takeIf { it.isNotBlank() } ?: r.name.ifBlank { "演职人员" }
    val roleLabel = r.role.ifBlank { d.str("known_for").orEmpty() }
    val overview = d.str("overview")?.trim().orEmpty()
    val avatarUrl = d.str("image_url")?.takeIf { it.isNotBlank() }?.let { app.proxiedImage(it, 360) }
        ?: if (d?.bool("has_primary") == true) app.imageUrl(d.str("id")?.takeIf { it.isNotBlank() } ?: r.personId, "Primary", 360)
        else r.avatarUrl

    val allWorks = works.valueOrNull.orEmpty()
    val movieCount = remember(allWorks) { allWorks.count { it.type == "Movie" } }
    val seriesCount = remember(allWorks) { allWorks.count { it.type == "Series" } }
    val showFilter = movieCount > 0 && seriesCount > 0
    val safeFilter = if (showFilter) filter.coerceIn(0, 2) else 0
    val shownWorks = remember(allWorks, safeFilter) {
        when (safeFilter) {
            1 -> allWorks.filter { it.type == "Movie" }
            2 -> allWorks.filter { it.type == "Series" }
            else -> allWorks
        }
    }

    val metaBits = buildList {
        d.str("birthday")?.takeIf { it.isNotBlank() }?.let { add("生于 ${it.take(10)}") }
        d.str("death_day")?.takeIf { it.isNotBlank() }?.let { add("卒于 ${it.take(10)}") }
        d.str("birth_place")?.takeIf { it.isNotBlank() }?.let { add(it) }
        if (allWorks.isNotEmpty()) add("库内参演 ${allWorks.size} 部")
    }
    val menu: (Item) -> Unit = { item -> overlay.openCardMenu(app, nav, scope, item) }

    Box(Modifier.fillMaxSize().background(TvC.bg)) {
        // 顶部柔和画廊环境微光
        Box(
            Modifier
                .fillMaxWidth()
                .height(260.dp)
                .background(
                    Brush.verticalGradient(
                        0f to Color(0xFF15151A),
                        0.65f to Color(0xFF0A0A0C),
                        1f to TvC.bg,
                    )
                )
        )

        ProvideColumnSpec(above = 56.dp, below = TvDim.safeV + TvDim.captionH) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(PersonGridCols),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = TvDim.safeH, end = TvDim.safeH, top = 32.dp, bottom = 52.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // ── 人物档案头（2:3 竖版圆角人像 + 职业/生卒/出生地/生平简介） ──
                item(key = "head", span = { GridItemSpan(maxLineSpan) }) {
                    Row(
                        Modifier.fillMaxWidth().padding(bottom = TvSp.x4),
                        verticalAlignment = Alignment.Top,
                    ) {
                        val initial = displayName.trim().firstOrNull()?.uppercase() ?: "?"
                        Box(
                            Modifier
                                .size(width = 128.dp, height = 192.dp)
                                .shadow(18.dp, TvR.md)
                                .clip(TvR.md)
                                .background(Brush.linearGradient(listOf(Color(0xFF2B2B34), Color(0xFF15151A))))
                                .border(1.dp, Color(0x33FFFFFF), TvR.md),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(initial, color = Color(0x99F5F5F7), fontSize = 36.sp, fontWeight = TvW.bold)
                            if (!avatarUrl.isNullOrEmpty()) {
                                AsyncImage(
                                    model = avatarUrl,
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                    contentScale = ContentScale.Crop,
                                )
                            }
                        }

                        Spacer(Modifier.width(28.dp))

                        Column(Modifier.weight(1f)) {
                            if (roleLabel.isNotBlank()) {
                                Text(
                                    text = roleLabel,
                                    color = TvC.acc,
                                    fontSize = 12.sp,
                                    fontWeight = TvW.semi,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(Modifier.height(4.dp))
                            }
                            Text(
                                text = displayName,
                                color = TvC.fg,
                                fontSize = 30.sp,
                                lineHeight = 36.sp,
                                fontWeight = TvW.bold,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (metaBits.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = metaBits.joinToString("  ·  "),
                                    color = Color(0xCCF5F5F7),
                                    fontSize = 13.sp,
                                    fontWeight = TvW.medium,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            when {
                                overview.isNotBlank() -> OverviewBlock(overview, lines = 4, overlay = overlay, key = "person.bio")
                                detail is Block.Loading -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Skel(Modifier.fillMaxWidth(0.75f).height(14.dp))
                                    Skel(Modifier.fillMaxWidth(0.55f).height(14.dp))
                                }
                                detail is Block.Fail -> TvText(
                                    "人物简介暂不可用：${(detail as Block.Fail).message}",
                                    tvType.meta,
                                    TvC.fg3,
                                    maxLines = 2,
                                )
                                else -> TvText("这个人物没有生平简介。", tvType.body, TvC.fg3)
                            }
                        }
                    }
                }

                // ── 参演作品节标题 + 电影/剧集筛选 ──
                item(key = "works.head", span = { GridItemSpan(maxLineSpan) }) {
                    Column {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(TvC.line))
                        Spacer(Modifier.height(14.dp))
                        DetailSectionHeader(
                            title = "参演作品",
                            meta = when (works) {
                                is Block.Ok -> "共 ${shownWorks.size} 部"
                                is Block.Loading -> "正在加载…"
                                is Block.Fail -> null
                            },
                            trailing = if (showFilter) {
                                {
                                    DetailPillTabs(
                                        items = listOf("全部 (${allWorks.size})", "电影 ($movieCount)", "剧集 ($seriesCount)"),
                                        selected = safeFilter,
                                        itemModifier = { i -> Modifier.memo("person.filter.$i") },
                                        onSelect = { filter = it },
                                    )
                                }
                            } else null,
                        )
                    }
                }

                // ── 作品网格 ──
                when (val w = works) {
                    is Block.Loading -> item(key = "works.skel", span = { GridItemSpan(maxLineSpan) }) {
                        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            repeat(PersonGridCols) { Skel(Modifier.size(124.dp, 186.dp), TvR.md) }
                        }
                    }
                    is Block.Fail -> item(key = "works.fail", span = { GridItemSpan(maxLineSpan) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                            TvText("参演作品没加载出来：${w.message}", tvType.body, TvC.fg2, maxLines = 2)
                            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                TvButton("重试", LpIcons.refresh, modifier = Modifier.memo("person.retry", initial = true)) { reload++ }
                                TvButton("返回", LpIcons.back, modifier = Modifier.memo("person.back")) { nav.pop() }
                            }
                        }
                    }
                    is Block.Ok -> if (shownWorks.isEmpty()) {
                        item(key = "works.empty", span = { GridItemSpan(maxLineSpan) }) {
                            Column(verticalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                TvText("当前服务器媒体库中没有找到参演作品。", tvType.body, TvC.fg3)
                                TvButton("返回", LpIcons.back, modifier = Modifier.memo("person.back", initial = true)) { nav.pop() }
                            }
                        }
                    } else {
                        itemsIndexed(shownWorks, key = { _, it -> it.id }) { i, item ->
                            ItemPoster(
                                item = item,
                                key = "person.work.${item.id}",
                                onMenu = menu,
                                initial = i == 0,
                                w = 124.dp,
                                h = 186.dp,
                            )
                        }
                    }
                }
            }
        }

        OverlayHost(overlay)
    }
}
