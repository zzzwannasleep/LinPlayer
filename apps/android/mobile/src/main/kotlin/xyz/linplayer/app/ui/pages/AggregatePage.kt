package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.EmptyState
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LocalTabReselect
import xyz.linplayer.app.ui.components.LongShotTarget
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpRow
import xyz.linplayer.app.ui.components.LpRowSkeleton
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.components.rememberScrolled
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpR as R
import xyz.linplayer.app.ui.theme.Sp

/**
 * 聚合视界(U1.8)· 底栏第二个 Tab。
 * 极简画廊风：纯黑/纯白底面 + 无边框 s1 快捷入口 + 按服务器分组的规模与继续观看轨道。
 */
@Composable
fun AggregatePage(nav: NavController) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val scrolled = rememberScrolled(list)
    val reselect = LocalTabReselect.current
    // 截长屏认的就是这个滚动容器(设置里开了才画按钮,见 LongShot)
    LongShotTarget(list)

    // 再次点击「聚合视界」Tab（索引 1）平滑回顶
    LaunchedEffect(reselect) {
        reselect?.collect { idx ->
            if (idx == 1) list.animateScrollToItem(0)
        }
    }

    // 一台服务器一组:规模统计 + 继续观看
    var groups by xyz.linplayer.app.data.keepState<List<Overview>>("agg.groups") { emptyList() }
    var done by xyz.linplayer.app.data.keepState("agg.done") { false }
    var reload by remember { mutableStateOf(0) }

    /* ☠ `emby.aggregateOverview` 一次性返回整张表。真实字段是 server_name / counts / resume。
       同一类错(响应字段名对不上)由 scripts/check-android-fields.py 守着。 */
    LaunchedEffect(reload) {
        if (reload == 0 && groups.isNotEmpty()) return@LaunchedEffect
        done = false
        groups = runCatching { app.call("emby.aggregateOverview") }.getOrNull()
            .arr().mapNotNull { Overview.from(it) }
        done = true
    }

    LpScaffold(
        title = if (scrolled) "聚合视界" else null,
        scrolled = scrolled,
        actions = {
            LpIconButton(LpIcons.search, "搜索") { nav.navigate(Route.Search()) }
            LpIconButton(LpIcons.server, "服务器") { nav.navigate(Route.Servers) }
            LpIconButton(LpIcons.refresh, "刷新") { reload++ }
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize(), list, contentPadding = pad) {
            item("header") {
                AggregateHeader(serverCount = groups.size)
            }
            item("shortcuts") {
                Shortcuts(nav)
            }

            if (groups.isEmpty() && !done) {
                item("skel") {
                    LpRowSkeleton(thumb = true)
                    Spacer(Modifier.height(Sp.x8))
                    LpRowSkeleton(thumb = true)
                }
            }

            groups.forEachIndexed { idx, g ->
                if (idx > 0) {
                    item("sep-${g.serverId}") {
                        Hairline(Modifier.padding(start = Sp.x16, end = Sp.x16, top = Sp.x16))
                    }
                }
                item("head-${g.serverId}") { ServerHead(g) }
                g.error?.let { err ->
                    item("err-${g.serverId}") {
                        ServerErrorNote(err)
                    }
                }
                if (g.resume.isNotEmpty()) {
                    item("resume-${g.serverId}") {
                        LpRow(
                            title = "继续观看",
                            items = g.resume,
                            imageUrl = { app.imageUrl(it.id, "Primary", 220) },
                            onOpen = { nav.navigate(Route.Detail(it.id, it.type)) },
                            thumb = true,
                            menu = { cardActions(app, scope, it) },
                        )
                    }
                }
            }

            // ★ 单台服务器照样能用:聚合视界是「跨源总览 + 快捷入口」。空态只在真的一台服都没有时出现。
            if (done && groups.isEmpty()) {
                item("empty") {
                    EmptyState(
                        "还没有添加服务器",
                        "添加一台服务器之后,这里会显示它的规模和继续观看。",
                        LpIcons.globe,
                        actionLabel = "去添加服务器",
                        onAction = { nav.navigate(Route.AddServer) },
                    )
                }
            }
            item("tail") { Spacer(Modifier.height(Sp.x26)) }
        }
    }
}

@Composable
private fun AggregateHeader(serverCount: Int) {
    val c = Lp.colors
    Column(
        Modifier.fillMaxWidth()
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x4, bottom = Sp.x8),
    ) {
        Text("聚合视界", color = c.fg, style = Lp.type.display)
        if (serverCount > 0) {
            Spacer(Modifier.height(Sp.x4))
            Text("已聚合 $serverCount 个媒体源", color = c.fg3, style = Lp.type.metaNum)
        }
    }
}

/** 紧凑 4 列纯色 `s1` 快捷入口：收藏 / 下载 / 榜单 / 日历。 */
@Composable
private fun Shortcuts(nav: NavController) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.x16, vertical = Sp.x10),
        horizontalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        Shortcut("收藏", LpIcons.heart, Modifier.weight(1f)) { nav.navigate(Route.Favorites) }
        Shortcut("下载", LpIcons.download, Modifier.weight(1f)) { nav.navigate(Route.Downloads) }
        Shortcut("榜单", LpIcons.trophy, Modifier.weight(1f)) { nav.navigate(Route.Ranking) }
        Shortcut("日历", LpIcons.calendar, Modifier.weight(1f)) { nav.navigate(Route.Calendar) }
    }
}

@Composable
private fun Shortcut(label: String, icon: ImageVector, m: Modifier, onClick: () -> Unit) {
    val c = Lp.colors
    Column(
        m.clip(RoundedCornerShape(R.md))
            .background(c.s1)
            .pressable(onClick)
            .padding(vertical = Sp.x12, horizontal = Sp.x6),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = c.fg)
        Spacer(Modifier.height(Sp.x6))
        Text(
            label,
            color = c.fg2,
            style = Lp.type.meta,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 一台服务器的总览。字段名照 `core/aggregate/aggregate.go` 的 `SourceOverview`。 */
@androidx.compose.runtime.Immutable
private data class Overview(
    val serverId: String,
    val serverName: String,
    val active: Boolean,
    val movie: Long,
    val series: Long,
    val episode: Long,
    val resume: List<Item>,
    /** 这台连不上的原因。以前吞掉,看着像「这台什么都没在看」。 */
    val error: String?,
) {
    companion object {
        fun from(e: kotlinx.serialization.json.JsonElement?): Overview? {
            val o = e.obj() ?: return null
            val counts = o["counts"].obj()
            return Overview(
                serverId = o.str("server_id") ?: return null,
                serverName = o.str("server_name")?.takeIf { it.isNotBlank() } ?: "服务器",
                active = o.bool("active"),
                movie = counts.long("movie") ?: 0,
                series = counts.long("series") ?: 0,
                episode = counts.long("episode") ?: 0,
                resume = Item.list(o["resume"]),
                error = o.str("error"),
            )
        }
    }
}

@Composable
private fun ServerHead(g: Overview) {
    val c = Lp.colors
    val dotColor = when {
        g.error != null -> c.bad
        g.active -> c.ok
        else -> c.fg3
    }
    val stats = listOfNotNull(
        g.movie.takeIf { it > 0 }?.let { "电影 $it" },
        g.series.takeIf { it > 0 }?.let { "剧集 $it" },
        g.episode.takeIf { it > 0 }?.let { "分集 $it" },
    ).joinToString(" · ")

    Row(
        Modifier.fillMaxWidth()
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x16, bottom = Sp.x4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 状态点（不写地址，地址只是内部键）
        Box(Modifier.size(6.dp).clip(RoundedCornerShape(R.pill)).background(dotColor))
        Spacer(Modifier.width(Sp.x8))
        Text(
            g.serverName,
            color = c.fg,
            style = Lp.type.section,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (stats.isNotEmpty()) {
            Spacer(Modifier.width(Sp.x10))
            Text(
                stats,
                color = c.fg3,
                style = Lp.type.metaNum,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ServerErrorNote(err: String) {
    val c = Lp.colors
    Box(
        Modifier.fillMaxWidth()
            .padding(horizontal = Sp.x16, vertical = Sp.x6)
            .clip(RoundedCornerShape(R.sm))
            .background(c.badDim)
            .padding(horizontal = Sp.x12, vertical = Sp.x8),
    ) {
        Text(
            "暂时无法连接：$err",
            color = c.bad,
            style = Lp.type.meta,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
