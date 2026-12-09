package xyz.linplayer.app.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.Item
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.PageCache
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.Badge
import xyz.linplayer.app.tv.kit.FullState
import xyz.linplayer.app.tv.kit.PageHead
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.ProvideRowKeyline
import xyz.linplayer.app.tv.kit.RowTitle
import xyz.linplayer.app.tv.kit.ScopeChips
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvDim
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.contentArea
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.theme.LpIcons

private const val UhdGib = 1073741824.0

private fun fmtUhdBytes(bytes: Long): String {
    if (bytes <= 0) return "0 GB"
    val gb = bytes / UhdGib
    return when {
        gb >= 1024.0 -> "%.2f TB".format(gb / 1024.0)
        gb >= 100.0 -> "%.0f GB".format(gb)
        else -> "%.1f GB".format(gb)
    }
}

private val WeekdayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

/**
 * TV 端原生 UHD 中心：账户与流量、普通馆/动漫馆切换、30 日热播、7 日放送日历、线路下载测速、同看房间。
 */
@Composable
fun UhdHubPage() {
    val app = LocalApp.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    val overlay = rememberOverlay()
    val session by app.session.collectAsStateWithLifecycle()

    if (session?.isUhd != true) {
        Box(Modifier.contentArea()) {
            FullState(
                icon = LpIcons.server,
                title = "当前未连接到 UHD 服务器",
                sub = "在服务器页添加或切换到 UHD 账号后，即可使用 UHD 中心。",
                buttons = listOf("去服务器页", "返回"),
                onButton = { if (it == 0) nav.rail(TvRoute.Servers) else nav.pop() },
            )
        }
        return
    }

    var tab by remember { mutableIntStateOf(0) } // 0 概览/馆模式, 1 热播, 2 放送日历, 3 线路测速 & 同看
    var traffic by remember { mutableStateOf<JsonObject?>(null) }
    var sub by remember { mutableStateOf<JsonObject?>(null) }
    var hallMode by remember { mutableStateOf("normal") }
    var hotItems by remember { mutableStateOf<List<Item>>(emptyList()) }
    var calWeekday by remember { mutableIntStateOf(1) }
    var calItems by remember { mutableStateOf<List<JsonObject>>(emptyList()) }
    var speedMsg by remember { mutableStateOf("") }
    var speedBusy by remember { mutableStateOf(false) }
    var wpSnap by remember { mutableStateOf<JsonObject?>(null) }
    var inviteCode by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }

    LaunchedEffect(reload, session?.server) {
        launch { traffic = runCatching { app.call("uhd.traffic") }.getOrNull().obj() }
        launch { sub = runCatching { app.call("uhd.subscription") }.getOrNull().obj() }
        launch {
            val prefs = runCatching { app.call("uhd.getLibraryPrefs") }.getOrNull().obj()
            val m = prefs?.get("preferences").obj()?.str("mode") ?: "normal"
            hallMode = if (m == "anime") "anime" else "normal"
        }
        launch { wpSnap = runCatching { app.call("uhd.watchPartyStatus") }.getOrNull().obj() }
    }
    LaunchedEffect(tab, hallMode, reload) {
        if (tab == 1) {
            hotItems = Item.list(runCatching { app.call("uhd.hot", args("mode" to hallMode, "limit" to 30)) }.getOrNull())
        }
    }
    LaunchedEffect(tab, calWeekday, hallMode, reload) {
        if (tab == 2) {
            calItems = runCatching {
                app.call("uhd.calendarItems", args("mode" to hallMode, "weekday" to calWeekday))
            }.getOrNull().arr().mapNotNull { it.obj() }
        }
    }
    LaunchedEffect(Unit) {
        app.core.events.collect { ev ->
            if (ev.name == "uhd.speedTestProgress") {
                val mbps = ev.data.obj().dbl("inst_mbps") ?: 0.0
                if (mbps > 0) speedMsg = "实时下载速率：%.1f Mbps".format(mbps)
            }
        }
    }

    fun switchHall(next: String) {
        if (next == hallMode) return
        scope.launch {
            runCatching { app.call("uhd.setLibraryPrefs", args("mode" to next)) }
                .onSuccess {
                    hallMode = next
                    PageCache.clear()
                    app.toast(if (next == "anime") "已切换到动漫馆" else "已切换到普通馆", ToastKind.Ok)
                    reload++
                }
                .onFailure { app.report(it) }
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.contentArea(),
            verticalArrangement = Arrangement.spacedBy(TvSp.x20),
            contentPadding = PaddingValues(bottom = 48.dp),
        ) {
            item("head") {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    PageHead("UHD 中心", sub = if (hallMode == "anime") "当前：动漫馆" else "当前：普通馆")
                    Spacer(Modifier.weight(1f))
                    ScopeChips(
                        items = listOf("概览", "30日热播", "放送日历", "测速与同看"),
                        selected = tab,
                        itemModifier = { i -> Modifier.memo("uhd.tab.$i", initial = i == 0) },
                        onSelect = { tab = it },
                    )
                }
            }

            when (tab) {
                0 -> {
                    item("hall") {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(TvR.lg)
                                .background(TvC.surface1)
                                .border(1.dp, TvC.line, TvR.lg)
                                .padding(TvSp.x20),
                            verticalArrangement = Arrangement.spacedBy(TvSp.x12),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TvText("馆模式切换", tvType.title, TvC.fg, weight = TvW.semi)
                                Spacer(Modifier.width(TvSp.x12))
                                Badge(if (hallMode == "anime") "动漫馆" else "普通馆", TvC.accDim, TvC.acc)
                            }
                            TvText("切换后首页与媒体库会自动同步对应馆的推荐与合集目录。", tvType.body, TvC.fg2)
                            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                TvButton("普通馆", LpIcons.home, primary = hallMode == "normal",
                                    modifier = Modifier.memo("uhd.hall.normal")) { switchHall("normal") }
                                TvButton("动漫馆", LpIcons.sparkle, primary = hallMode == "anime",
                                    modifier = Modifier.memo("uhd.hall.anime")) { switchHall("anime") }
                                TvButton("刷新状态", LpIcons.refresh, modifier = Modifier.memo("uhd.refresh")) { reload++ }
                            }
                        }
                    }
                    item("account") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvSp.x16)) {
                            // 流量卡
                            Column(
                                Modifier
                                    .weight(1f)
                                    .clip(TvR.lg)
                                    .background(TvC.surface1)
                                    .border(1.dp, TvC.line, TvR.lg)
                                    .padding(TvSp.x20),
                                verticalArrangement = Arrangement.spacedBy(TvSp.x8),
                            ) {
                                TvText("流量配额", tvType.meta, TvC.fg3)
                                val tr = traffic
                                if (tr == null) {
                                    Skel(Modifier.width(140.dp).height(26.dp))
                                } else {
                                    val unl = tr.bool("display_unlimited_traffic")
                                    val used = tr.long("used_bytes") ?: 0L
                                    val limit = tr.long("limit_bytes") ?: 0L
                                    val left = (limit - used).coerceAtLeast(0L)
                                    TvText(if (unl) "不限流量" else fmtUhdBytes(left), tvType.headline, TvC.fg, weight = TvW.bold)
                                    TvText(
                                        if (unl) "本月已用 ${fmtUhdBytes(used)}" else "已用 ${fmtUhdBytes(used)} / 月额 ${fmtUhdBytes(limit)}",
                                        tvType.body,
                                        TvC.fg2,
                                    )
                                    if (!unl && limit > 0) {
                                        val ratio = (used.toFloat() / limit.toFloat()).coerceIn(0f, 1f)
                                        Box(Modifier.fillMaxWidth().height(5.dp).clip(TvR.pill).background(TvC.surface3)) {
                                            Box(Modifier.fillMaxHeight().fillMaxWidth(ratio).background(TvC.acc))
                                        }
                                    }
                                }
                            }
                            // 套餐卡
                            Column(
                                Modifier
                                    .weight(1f)
                                    .clip(TvR.lg)
                                    .background(TvC.surface1)
                                    .border(1.dp, TvC.line, TvR.lg)
                                    .padding(TvSp.x20),
                                verticalArrangement = Arrangement.spacedBy(TvSp.x8),
                            ) {
                                TvText("订阅套餐", tvType.meta, TvC.fg3)
                                val s = sub
                                if (s == null) {
                                    Skel(Modifier.width(160.dp).height(26.dp))
                                } else {
                                    val planName = s["plan"].obj()?.str("name") ?: "UHD 订阅"
                                    val exp = s.str("expires_at")?.take(10) ?: "—"
                                    val rday = s.long("renew_day") ?: 0L
                                    TvText(planName, tvType.headline, TvC.fg, weight = TvW.bold)
                                    TvText("到期日：$exp · 每月 ${rday} 日重置", tvType.body, TvC.fg2)
                                    TvText("UHD 官方弹幕源已随登录自动同步到播放器", tvType.meta, TvC.acc)
                                }
                            }
                        }
                    }
                }

                1 -> {
                    item("hot") {
                        RowTitle("30 日热播", trailing = if (hotItems.isNotEmpty()) "共 ${hotItems.size} 部" else null)
                        Spacer(Modifier.height(TvSp.x12))
                        if (hotItems.isEmpty()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                repeat(6) { Skel(Modifier.size(TvDim.posterW, TvDim.posterH)) }
                            }
                        } else {
                            val menu: (Item) -> Unit = { item -> overlay.openCardMenu(app, nav, scope, item) }
                            ProvideRowKeyline(TvDim.safeH) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                    itemsIndexed(hotItems, key = { _, it -> it.id }) { idx, it ->
                                        ItemPoster(it, "uhd.hot.${it.id}", menu, rank = idx + 1)
                                    }
                                }
                            }
                        }
                    }
                }

                2 -> {
                    item("cal-days") {
                        ScopeChips(
                            items = WeekdayNames,
                            selected = (calWeekday - 1).coerceIn(0, 6),
                            itemModifier = { i -> Modifier.memo("uhd.cal.d.$i") },
                            onSelect = { calWeekday = it + 1 },
                        )
                    }
                    item("cal-list") {
                        if (calItems.isEmpty()) {
                            TvText("这一天暂无放送安排", tvType.body, TvC.fg3)
                        } else {
                            ProvideRowKeyline(TvDim.safeH) {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                    items(calItems, key = { it.str("id") ?: it.str("title").orEmpty() }) { o ->
                                        val id = o.str("id") ?: return@items
                                        val name = o.str("title") ?: o.str("name") ?: ""
                                        val item = Item(
                                            id = id,
                                            name = name,
                                            type = "Series",
                                            year = o.long("year"),
                                            rating = o.dbl("rating"),
                                            posterUrl = o.str("poster_url")?.takeIf { it.isNotBlank() },
                                            backdropUrl = o.str("fanart_url")?.takeIf { it.isNotBlank() },
                                        )
                                        val subTxt = o.str("air_time")?.takeIf { it.isNotBlank() } ?: posterSubOf(item)
                                        ItemPoster(item, "uhd.cal.$id", { overlay.openCardMenu(app, nav, scope, it) }, sub = subTxt)
                                    }
                                }
                            }
                        }
                    }
                }

                3 -> {
                    item("speedtest") {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(TvR.lg)
                                .background(TvC.surface1)
                                .border(1.dp, TvC.line, TvR.lg)
                                .padding(TvSp.x20),
                            verticalArrangement = Arrangement.spacedBy(TvSp.x12),
                        ) {
                            TvText("当前播放线路测速（MEDIA_BASE）", tvType.title, TvC.fg, weight = TvW.semi)
                            if (speedMsg.isNotBlank()) TvText(speedMsg, tvType.body, TvC.acc, weight = TvW.medium)
                            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                TvButton(
                                    label = if (speedBusy) "测速中…" else "开始 32MB 测速",
                                    icon = LpIcons.sync,
                                    primary = true,
                                    enabled = !speedBusy,
                                    modifier = Modifier.memo("uhd.speed.run"),
                                ) {
                                    speedBusy = true
                                    speedMsg = "正在解析媒体节点并测速…"
                                    scope.launch {
                                        runCatching { app.call("uhd.speedTestRun", args("size_mib" to 32)) }
                                            .onSuccess { r ->
                                                val o = r.obj()
                                                val avg = o.dbl("avg_mbps") ?: o.dbl("speed_mbps") ?: 0.0
                                                speedMsg = "测速完成 · 平均 %.1f Mbps".format(avg)
                                            }
                                            .onFailure { speedMsg = it.message ?: "测速失败"; app.report(it) }
                                        speedBusy = false
                                    }
                                }
                                TvButton("管理所有线路", LpIcons.line, modifier = Modifier.memo("uhd.speed.lines")) {
                                    session?.server?.let { srv -> nav.push(TvRoute.Lines(srv, "UHD")) }
                                }
                            }
                        }
                    }
                    item("watchparty") {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(TvR.lg)
                                .background(TvC.surface1)
                                .border(1.dp, TvC.line, TvR.lg)
                                .padding(TvSp.x20),
                            verticalArrangement = Arrangement.spacedBy(TvSp.x12),
                        ) {
                            TvText("同看房间（Watch Party）", tvType.title, TvC.fg, weight = TvW.semi)
                            val snap = wpSnap
                            if (snap != null && snap.bool("connected")) {
                                val inv = snap.str("invite").orEmpty()
                                val members = snap["members"].arr().size
                                TvText("已加入房间 · 邀请码 $inv · 在线 $members 人", tvType.body, TvC.ok, weight = TvW.semi)
                                Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                    TvButton("离开房间", LpIcons.back, modifier = Modifier.memo("uhd.wp.leave")) {
                                        scope.launch {
                                            runCatching { app.call("uhd.watchPartyLeave") }
                                            wpSnap = null
                                            app.toast("已离开同看房间")
                                        }
                                    }
                                }
                            } else {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
                                ) {
                                    TvTextField(inviteCode, { inviteCode = it }, "输入 8 位同看邀请码", 260.dp, Modifier.memo("uhd.wp.code"))
                                    TvButton("加入房间", LpIcons.play, primary = true, modifier = Modifier.memo("uhd.wp.join")) {
                                        if (inviteCode.isBlank()) { app.toast("请输入邀请码"); return@TvButton }
                                        scope.launch {
                                            runCatching { app.call("uhd.watchPartyJoin", args("invite" to inviteCode.trim())) }
                                                .onSuccess {
                                                    wpSnap = runCatching { app.call("uhd.watchPartyStatus") }.getOrNull().obj()
                                                    app.toast("已加入同看房间", ToastKind.Ok)
                                                }
                                                .onFailure { app.report(it) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        OverlayHost(overlay)
    }
}

/**
 * 首页 UHD 快捷条：仅当前活跃服务器为 UHD 时渲染，支持一键切换普通馆 / 动漫馆或进入 UHD 中心。
 */
@Composable
internal fun UhdHomeQuickStrip(onRefreshHome: () -> Unit) {
    val app = LocalApp.current
    val nav = LocalNav.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf("normal") }
    var trafficText by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        launch {
            val prefs = runCatching { app.call("uhd.getLibraryPrefs") }.getOrNull().obj()
            mode = if (prefs?.get("preferences").obj()?.str("mode") == "anime") "anime" else "normal"
        }
        launch {
            val tr = runCatching { app.call("uhd.traffic") }.getOrNull().obj() ?: return@launch
            val unl = tr.bool("display_unlimited_traffic")
            val used = tr.long("used_bytes") ?: 0L
            val limit = tr.long("limit_bytes") ?: 0L
            trafficText = if (unl) "不限流量" else "剩余 ${fmtUhdBytes((limit - used).coerceAtLeast(0L))}"
        }
    }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = TvDim.safeH, vertical = TvSp.x8),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
    ) {
        Badge("UHD", TvC.accDim, TvC.acc)
        if (trafficText.isNotEmpty()) {
            TvText(trafficText, tvType.meta, TvC.fg2)
        }
        Spacer(Modifier.weight(1f))
        TvButton(
            label = if (mode == "anime") "切回普通馆" else "切到动漫馆",
            icon = LpIcons.sparkle,
            modifier = Modifier.memo("home.uhd.mode"),
        ) {
            val next = if (mode == "anime") "normal" else "anime"
            scope.launch {
                runCatching { app.call("uhd.setLibraryPrefs", args("mode" to next)) }
                    .onSuccess {
                        mode = next
                        PageCache.clear()
                        app.toast(if (next == "anime") "已切换到动漫馆" else "已切换到普通馆", ToastKind.Ok)
                        onRefreshHome()
                    }
                    .onFailure { app.report(it) }
            }
        }
        TvButton("UHD 中心", LpIcons.trophy, modifier = Modifier.memo("home.uhd.hub")) {
            nav.push(TvRoute.Uhd)
        }
    }
}
