package xyz.linplayer.app.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.PageCache
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.dbl
import xyz.linplayer.app.data.keepState
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.FullState
import xyz.linplayer.app.tv.kit.Skel
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.contentArea
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.jsonArrayOf
import xyz.linplayer.app.ui.theme.LpIcons
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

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

private fun shortIso(raw: String?): String {
    val s = raw.orEmpty()
    return if (s.length >= 16) s.substring(5, 16).replace('T', ' ') else s
}

private fun shortDate(raw: String?): String {
    val s = raw.orEmpty()
    return if (s.length >= 10) s.substring(0, 10) else s
}

/** 严格对齐 PC 端与 UHD streaming.json：动漫馆仅允许以下 5 个 system_key。 */
private fun isAnimeHallKey(sysKey: String): Boolean = sysKey in setOf(
    "anime_ongoing", "anime_asia", "anime_cn", "anime_other", "anime_movies",
)

/** 非线性分段映射 Mbps -> 仪表盘归一化比例 [0, 1]，对应刻度 0 / 50 / 100 / 250 / 500 / 1G。 */
private fun mbpsToGaugeRatio(mbps: Double): Float {
    val m = mbps.coerceAtLeast(0.0)
    val r = when {
        m <= 50.0 -> (m / 50.0) * 0.2
        m <= 100.0 -> 0.2 + ((m - 50.0) / 50.0) * 0.2
        m <= 250.0 -> 0.4 + ((m - 100.0) / 150.0) * 0.2
        m <= 500.0 -> 0.6 + ((m - 250.0) / 250.0) * 0.2
        else -> 0.8 + ((m - 500.0) / 500.0).coerceAtMost(1.0) * 0.2
    }
    return r.coerceIn(0.0, 1.0).toFloat()
}

private fun wpPhaseLabel(phase: String): String = when (phase) {
    "preparing" -> "等待房主起播"
    "loading" -> "正在加载"
    "aligning" -> "对齐进度中"
    "waiting" -> "等待房主恢复"
    "playing" -> "同步播放中"
    "paused" -> "已暂停"
    "buffering" -> "缓冲中"
    "ended" -> "已播完"
    else -> "待同步"
}

private fun wpMemberStatusLabel(st: String): String = when (st) {
    "ready" -> "已就绪"
    "loading" -> "加载中"
    "buffering" -> "缓冲中"
    "error" -> "异常"
    "gesture" -> "待确认"
    else -> "在线"
}

private data class UhdLineRow(
    val index: Int,
    val id: String,
    val name: String,
    val description: String,
    val active: Boolean,
    val resultText: String = "",
    val testing: Boolean = false,
)

private data class UhdLibEntry(
    val id: String,
    val name: String,
    val mediaType: String,
    val visible: Boolean,
)

private data class UhdWpMember(
    val userId: String,
    val name: String,
    val isHost: Boolean,
    val online: Boolean,
    val status: String,
)

/**
 * TV 端原生 UHD 中心（完全对标 PC 端 `windows-slint/ui/pages/uhd.slint`）：
 * 4 分栏（概览 / 媒体库 / 线路测速 / 同看），作为顶栏平级入口展示。
 */
@Composable
fun UhdHubPage() {
    val app = LocalApp.current
    val nav = LocalNav.current
    val rail = LocalRailFocus.current
    val setTopBarElevated = LocalSetTopBarElevated.current
    val scope = rememberCoroutineScope()
    val session by app.session.collectAsStateWithLifecycle()

    DisposableEffect(Unit) {
        onDispose { setTopBarElevated(false) }
    }

    if (session?.isUhd != true) {
        Box(Modifier.contentArea()) {
            FullState(
                icon = LpIcons.server,
                title = "当前未连接到 UHD 服务器",
                sub = "在服务器页添加或切换到 UHD 账号后，即可使用 UHD 中心。",
                buttons = listOf("去服务器页", "返回"),
                onButton = { if (it == 0) nav.rail(TvRoute.Servers) else nav.rail(TvRoute.Home) },
            )
        }
        return
    }

    var tab by keepState("tv.uhd.tab") { 0 } // 0=概览, 1=媒体库, 2=线路测速, 3=同看
    var reload by remember { mutableIntStateOf(0) }
    var statusErr by remember { mutableStateOf("") }

    // 1. 概览：订阅、流量、官方弹幕、播放线路
    var traffic by remember { mutableStateOf<JsonObject?>(null) }
    var sub by remember { mutableStateOf<JsonObject?>(null) }
    var danmuSynced by remember { mutableStateOf(false) }
    var serverId by remember { mutableStateOf("") }
    var lines by remember { mutableStateOf<List<UhdLineRow>>(emptyList()) }

    // 2. 媒体库：馆模式 + 合集开关/排序
    var libraryMode by remember { mutableStateOf("normal") }
    var libraryItems by remember { mutableStateOf<List<UhdLibEntry>>(emptyList()) }
    var libraryLoaded by remember { mutableStateOf(false) }

    // 3. 线路测速：出口地区 + 包大小 + 实时仪表盘
    var netInfoText by remember { mutableStateOf("待探测") }
    var speedSizeMiB by remember { mutableIntStateOf(32) }
    var speedRunning by remember { mutableStateOf(false) }
    var speedTargetName by remember { mutableStateOf("") }
    var speedProgress by remember { mutableFloatStateOf(0f) }
    var speedGaugeRatio by remember { mutableFloatStateOf(0f) }
    var speedMbpsText by remember { mutableStateOf("0.0") }
    var speedMbsText by remember { mutableStateOf("") }
    var speedLiveText by remember { mutableStateOf("") }
    var speedAvgText by remember { mutableStateOf("—") }
    var speedPeakText by remember { mutableStateOf("—") }
    var speedMetaText by remember { mutableStateOf("—") }
    var livePeakMbps by remember { mutableDoubleStateOf(0.0) }

    // 4. 同看（Watch Party）
    var wpSnap by remember { mutableStateOf<JsonObject?>(null) }
    var wpJoinCode by remember { mutableStateOf("") }

    val tabReqs = remember { List(4) { FocusRequester() } }
    val refreshReq = remember { FocusRequester() }

    suspend fun loadAccountLines(preserveResults: Boolean = true) {
        val prevResults = if (preserveResults) lines.associate { it.id to (it.resultText to it.testing) } else emptyMap()
        val accs = runCatching { app.call("account.listAccounts") }.getOrNull().arr().mapNotNull { it.obj() }
        val active = accs.firstOrNull { it.bool("active") } ?: return
        serverId = active.str("server").orEmpty()
        val activeIdx = (active.long("active_line") ?: 0L).toInt()
        val larr = active["lines"].arr().mapNotNull { it.obj() }
        lines = larr.mapIndexed { idx, l ->
            val id = l.str("id").orEmpty()
            val name = l.str("name")?.takeIf { it.isNotBlank() } ?: "线路 ${idx + 1}"
            val rawRemark = l.str("remark").orEmpty()
            // 隐私保护：隐藏任何线路 URL/域名，仅展示纯文本备注
            val desc = if (rawRemark.startsWith("http://") || rawRemark.startsWith("https://")) "" else rawRemark
            val prev = prevResults[id]
            UhdLineRow(
                index = idx,
                id = id,
                name = name,
                description = desc,
                active = idx == activeIdx,
                resultText = prev?.first.orEmpty(),
                testing = prev?.second ?: false,
            )
        }
    }

    suspend fun loadDanmuState() {
        val list = runCatching { app.call("danmaku.getDanmakuConfig") }.getOrNull().arr().mapNotNull { it.obj() }
        danmuSynced = list.any { it.str("id") == "uhd-builtin" && !it.str("api_url").isNullOrBlank() }
    }

    suspend fun loadOverview() {
        statusErr = ""
        val trRes = runCatching { app.call("uhd.traffic") }
        trRes.onSuccess { traffic = it.obj() }
            .onFailure { statusErr = "流量读取失败：${it.message ?: "请稍后重试"}" }
        val subRes = runCatching { app.call("uhd.subscription") }
        subRes.onSuccess { sub = it.obj() }
            .onFailure { if (statusErr.isEmpty()) statusErr = "套餐读取失败：${it.message ?: "请稍后重试"}" }
        loadAccountLines(preserveResults = true)
        loadDanmuState()
    }

    suspend fun loadLibraryPrefs() {
        statusErr = ""
        runCatching { app.call("uhd.getLibraryPrefs") }
            .onSuccess { raw ->
                val v = raw.obj() ?: return@onSuccess
                val prefs = v["preferences"].obj()
                val mode = if (prefs.str("mode") == "anime") "anime" else "normal"
                libraryMode = mode
                val idsKey = if (mode == "anime") "anime_collection_ids" else "normal_collection_ids"
                val prefIds = prefs?.get(idsKey)?.let { el ->
                    if (el is JsonArray) el.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) } else null
                }
                data class RawCol(val ord: Long, val id: String, val name: String, val mediaType: String)
                val allCols = v["collections"].arr().mapNotNull { it.obj() }.mapNotNull { c ->
                    val id = c.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val sysKey = c.str("system_key").orEmpty()
                    if (mode == "anime" && !isAnimeHallKey(sysKey)) return@mapNotNull null
                    RawCol(c.long("ord") ?: 999L, id, c.str("name").orEmpty(), c.str("media_type").orEmpty())
                }.sortedBy { it.ord }

                val ordered = ArrayList<UhdLibEntry>()
                if (prefIds != null) {
                    for (pid in prefIds) {
                        allCols.firstOrNull { it.id == pid }?.let {
                            ordered += UhdLibEntry(it.id, it.name, it.mediaType, true)
                        }
                    }
                    for (c in allCols) {
                        if (prefIds.none { it == c.id }) {
                            ordered += UhdLibEntry(c.id, c.name, c.mediaType, false)
                        }
                    }
                } else {
                    for (c in allCols) {
                        ordered += UhdLibEntry(c.id, c.name, c.mediaType, true)
                    }
                }
                libraryItems = ordered
                libraryLoaded = true
            }
            .onFailure { statusErr = "媒体库设置读取失败：${it.message ?: "请稍后重试"}" }
    }

    suspend fun loadSpeedPanel() {
        statusErr = ""
        loadAccountLines(preserveResults = true)
        netInfoText = runCatching { app.call("uhd.speedTestNetworkInfo") }.getOrNull().obj()?.let { v ->
            val loc = v.str("display_location").orEmpty()
            if (loc.isNotBlank()) loc
            else {
                val country = v.str("country_name").orEmpty()
                val subLoc = v.str("province_name")?.takeIf { it.isNotBlank() } ?: v.str("region_name").orEmpty()
                listOf(country, subLoc).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "未知地区" }
            }
        } ?: "地区探测暂不可用"
    }

    suspend fun loadWatchParty() {
        wpSnap = runCatching { app.call("uhd.watchPartyStatus") }.getOrNull().obj()
    }

    fun selectLine(domainId: String) {
        if (speedRunning) return
        val target = lines.firstOrNull { it.id == domainId } ?: return
        if (serverId.isBlank()) return
        scope.launch {
            runCatching {
                app.call("account.setActiveLine", args("server_id" to serverId, "index" to target.index))
            }.onSuccess {
                runCatching { app.call("uhd.traffic") }
                app.toast("已切换 UHD 主线路并同步弹幕源", ToastKind.Ok)
                loadAccountLines(preserveResults = true)
                loadDanmuState()
            }.onFailure { app.report(it) }
        }
    }

    fun syncLines() {
        if (serverId.isBlank()) {
            app.toast("未找到当前活跃的 UHD 账号", ToastKind.Error)
            return
        }
        scope.launch {
            runCatching { app.call("account.syncLines", args("server_id" to serverId)) }
                .onSuccess {
                    app.toast("已刷新播放线路并同步弹幕源", ToastKind.Ok)
                    loadOverview()
                }
                .onFailure { app.report(it) }
        }
    }

    fun syncDanmu() {
        scope.launch {
            runCatching { app.call("uhd.traffic") }
                .onSuccess {
                    loadDanmuState()
                    app.toast("UHD 官方弹幕源已同步至「设置 → 弹幕源」", ToastKind.Ok)
                }
                .onFailure { app.report(it) }
        }
    }

    fun switchHall(next: String) {
        if (next == libraryMode) return
        scope.launch {
            runCatching { app.call("uhd.setLibraryPrefs", args("mode" to next)) }
                .onSuccess {
                    libraryMode = next
                    PageCache.clear()
                    app.toast(if (next == "anime") "已切换至动画馆（UHDAnime）" else "已切换至普通馆（UHDNow）", ToastKind.Ok)
                    loadLibraryPrefs()
                }
                .onFailure { app.report(it) }
        }
    }

    fun saveLibraryPrefs(resetDefault: Boolean) {
        scope.launch {
            val ids = if (resetDefault) {
                val raw = runCatching { app.call("uhd.getLibraryPrefs") }.getOrNull().obj()
                raw?.get("collections").arr().mapNotNull { it.obj() }
                    .filter { c ->
                        val id = c.str("id").orEmpty()
                        val sk = c.str("system_key").orEmpty()
                        id.isNotBlank() && (libraryMode != "anime" || isAnimeHallKey(sk))
                    }
                    .sortedBy { it.long("ord") ?: 999L }
                    .mapNotNull { it.str("id") }
            } else {
                libraryItems.filter { it.visible }.map { it.id }
            }
            runCatching {
                app.call("uhd.setLibraryPrefs", args("mode" to libraryMode, "collection_ids" to jsonArrayOf(ids)))
            }.onSuccess {
                PageCache.clear()
                app.toast(if (resetDefault) "已恢复默认媒体库设置" else "媒体库设置已同步至云端", ToastKind.Ok)
                loadLibraryPrefs()
            }.onFailure { app.report(it) }
        }
    }

    fun runSpeedTest(line: UhdLineRow) {
        if (speedRunning) return
        speedRunning = true
        livePeakMbps = 0.0
        speedTargetName = line.name
        speedProgress = 0f
        speedGaugeRatio = 0f
        speedMbpsText = "0.0"
        speedMbsText = "准备连接测速节点..."
        speedAvgText = "—"
        speedPeakText = "—"
        speedMetaText = "$speedSizeMiB MiB"
        speedLiveText = "正在解析交付节点并建立测速会话..."
        lines = lines.map { it.copy(testing = it.id == line.id) }

        scope.launch {
            runCatching {
                app.call(
                    "uhd.speedTestRun",
                    args("domain_id" to line.id, "domain_name" to line.name, "size_mib" to speedSizeMiB),
                )
            }.onSuccess { r ->
                val v = r.obj()
                val avg = v.dbl("average_mbps") ?: v.dbl("avg_mbps") ?: v.dbl("speed_mbps") ?: 0.0
                val peak = v.dbl("peak_mbps") ?: livePeakMbps.coerceAtLeast(avg)
                val ms = v.long("elapsed_ms") ?: 0L
                val dl = v.long("downloaded_bytes") ?: 0L
                val dlMiB = dl / 1048576.0
                val secs = ms / 1000.0
                val resLine = "均值 %.1f Mbps · 峰值 %.1f Mbps（%.0f MiB / %.1fs）".format(avg, peak, dlMiB, secs)
                speedRunning = false
                speedProgress = 1f
                speedGaugeRatio = mbpsToGaugeRatio(avg)
                speedMbpsText = "%.1f".format(avg)
                speedMbsText = "≈ %.1f MB/s".format(avg / 8.0)
                speedAvgText = "%.1f Mbps".format(avg)
                speedPeakText = "%.1f Mbps".format(peak)
                speedMetaText = "%.1fs · %.0f MiB".format(secs, dlMiB)
                speedLiveText = ""
                lines = lines.map {
                    if (it.id == line.id) it.copy(testing = false, resultText = resLine) else it.copy(testing = false)
                }
                app.toast("${line.name} 测速完成：%.1f Mbps".format(avg), ToastKind.Ok)
            }.onFailure { err ->
                val msg = err.message ?: "测速失败"
                speedRunning = false
                speedGaugeRatio = 0f
                speedMbpsText = "0.0"
                speedMbsText = "测速未完成"
                speedLiveText = ""
                lines = lines.map {
                    if (it.id == line.id) it.copy(testing = false, resultText = msg) else it.copy(testing = false)
                }
                app.report(err)
            }
        }
    }

    LaunchedEffect(tab, reload, session?.server) {
        when (tab) {
            0 -> loadOverview()
            1 -> loadLibraryPrefs()
            2 -> loadSpeedPanel()
            else -> loadWatchParty()
        }
    }

    LaunchedEffect(Unit) {
        app.core.events.collect { ev ->
            when (ev.name) {
                "uhd.speedTestProgress" -> {
                    val d = ev.data.obj() ?: return@collect
                    val dl = d.long("downloaded_bytes") ?: 0L
                    val total = (d.long("total_bytes") ?: 1L).coerceAtLeast(1L)
                    val mbps = d.dbl("inst_mbps") ?: 0.0
                    if (mbps > livePeakMbps) livePeakMbps = mbps
                    speedProgress = (dl.toDouble() / total.toDouble()).coerceIn(0.0, 1.0).toFloat()
                    speedGaugeRatio = mbpsToGaugeRatio(mbps)
                    speedMbpsText = "%.1f".format(mbps)
                    speedMbsText = "≈ %.1f MB/s".format(mbps / 8.0)
                    speedPeakText = "%.1f Mbps".format(livePeakMbps)
                    val dlMiB = dl / 1048576.0
                    val totMiB = total / 1048576.0
                    speedMetaText = "%.1f / %.0f MiB".format(dlMiB, totMiB)
                    speedLiveText = "已下载 %.1f / %.0f MiB".format(dlMiB, totMiB)
                }
                "uhd.watchPartyState" -> {
                    ev.data.obj()?.let { wpSnap = it }
                }
                "uhd.watchPartyError" -> {
                    ev.data.obj()?.str("message")?.takeIf { it.isNotBlank() }?.let {
                        app.toast(it, ToastKind.Error)
                    }
                }
            }
        }
    }

    val listState = rememberLazyListState()
    val scrolled by remember {
        derivedStateOf { listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 12 }
    }
    LaunchedEffect(scrolled) { setTopBarElevated(scrolled) }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.contentArea(),
            verticalArrangement = Arrangement.spacedBy(TvSp.x16),
            contentPadding = PaddingValues(bottom = 48.dp),
        ) {
            // ── 极简单行顶栏：标题 + 4 分段导航 + 刷新（↑ 直达顶栏） ──
            item("head") {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TvText("UHD 中心", tvType.headline, TvC.fg, weight = TvW.semi)

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
                    ) {
                        Row(
                            Modifier
                                .clip(TvR.pill)
                                .background(Color(0xCC111114))
                                .border(1.dp, TvC.line, TvR.pill)
                                .padding(3.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            listOf("概览", "媒体库", "线路测速", "同看").forEachIndexed { i, label ->
                                UhdTabPill(
                                    label = label,
                                    active = tab == i,
                                    modifier = Modifier
                                        .memo("uhd.tab.$i", initial = i == tab)
                                        .focusRequester(tabReqs[i])
                                        .focusProperties {
                                            rail?.let { up = it }
                                        },
                                    onClick = { tab = i },
                                )
                            }
                        }

                        UhdCompactButton(
                            label = "刷新",
                            modifier = Modifier
                                .memo("uhd.refresh")
                                .focusRequester(refreshReq)
                                .focusProperties { rail?.let { up = it } },
                            onClick = { reload++ },
                        )
                    }
                }
            }

            if (statusErr.isNotBlank()) {
                item("err") {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(TvR.md)
                            .background(TvC.bad.copy(alpha = 0.14f))
                            .border(1.dp, TvC.bad.copy(alpha = 0.35f), TvR.md)
                            .padding(horizontal = TvSp.x16, vertical = TvSp.x12),
                    ) {
                        TvText(statusErr, tvType.body, TvC.bad, maxLines = 2)
                    }
                }
            }

            when (tab) {
                // ════════════════════════════════════════════════════════
                // TAB 0: 概览（左 5 = 订阅 + 流量 + 官方弹幕，右 7 = 播放线路）
                // ════════════════════════════════════════════════════════
                0 -> item("overview") {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(TvSp.x16),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(
                            Modifier.weight(5f),
                            verticalArrangement = Arrangement.spacedBy(TvSp.x12),
                        ) {
                            // 订阅卡
                            UhdCard {
                                val s = sub
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    TvText("当前订阅", tvType.meta, TvC.fg3, weight = TvW.semi)
                                    Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                                        if (s?.bool("is_trial") == true) {
                                            UhdPillBadge("体验", TvC.accDim, TvC.acc, TvC.acc.copy(alpha = 0.35f))
                                        }
                                        val allowDl = s?.bool("allow_download") == true
                                        UhdPillBadge(
                                            label = if (allowDl) "可下载" else "仅在线",
                                            bg = if (allowDl) TvC.ok.copy(alpha = 0.16f) else TvC.surface2,
                                            fg = if (allowDl) TvC.ok else TvC.fg3,
                                            bd = if (allowDl) TvC.ok.copy(alpha = 0.32f) else Color.Transparent,
                                        )
                                    }
                                }
                                if (s == null) {
                                    Skel(Modifier.width(140.dp).height(24.dp))
                                    Skel(Modifier.fillMaxWidth().height(16.dp))
                                } else {
                                    val planName = s["plan"].obj()?.str("name")?.takeIf { it.isNotBlank() } ?: "UHD 订阅"
                                    val expires = shortDate(s.str("expires_at")).ifBlank { "—" }
                                    val rday = s.long("renew_day") ?: 0L
                                    val autoRenew = s.bool("auto_renew")
                                    val renewTxt = "每月 ${rday} 日重置 · ${if (autoRenew) "已开自动续费" else "手动续费"}"
                                    TvText(planName, 20.sp, TvC.fg, weight = TvW.bold)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvSp.x16)) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            TvText("到期", 11.sp, TvC.fg3)
                                            TvText(expires, tvType.meta, TvC.fg, weight = TvW.semi)
                                        }
                                        Column(Modifier.weight(1.4f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                            TvText("续费", 11.sp, TvC.fg3)
                                            TvText(renewTxt, tvType.meta, TvC.fg)
                                        }
                                    }
                                }
                            }

                            // 流量卡
                            UhdCard {
                                val tr = traffic
                                val unl = tr?.bool("display_unlimited_traffic") == true
                                val updated = shortIso(tr?.str("updated_at"))
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    TvText(if (unl) "月度流量" else "本月剩余", tvType.meta, TvC.fg3, weight = TvW.semi)
                                    if (updated.isNotBlank()) TvText(updated, 11.sp, TvC.fg3)
                                }
                                if (tr == null) {
                                    Skel(Modifier.width(120.dp).height(26.dp))
                                    Skel(Modifier.fillMaxWidth().height(6.dp), TvR.pill)
                                } else {
                                    val used = tr.long("used_bytes") ?: 0L
                                    val limit = tr.long("limit_bytes") ?: 0L
                                    val left = (limit - used).coerceAtLeast(0L)
                                    val ratio = if (limit > 0) (used.toFloat() / limit.toFloat()).coerceIn(0f, 1f) else 0f
                                    TvText(if (unl) "不限流量" else fmtUhdBytes(left), 22.sp, TvC.fg, weight = TvW.bold)
                                    Box(Modifier.fillMaxWidth().height(6.dp).clip(TvR.pill).background(TvC.surface3)) {
                                        val fillColor = when {
                                            unl -> TvC.ok
                                            ratio > 0.92f -> TvC.bad
                                            ratio > 0.78f -> TvC.acc
                                            else -> TvC.focus
                                        }
                                        Box(Modifier.fillMaxHeight().fillMaxWidth(if (unl) 1f else ratio).background(fillColor))
                                    }
                                    TvText(
                                        if (unl) "本月已用 ${fmtUhdBytes(used)}" else "已用 ${fmtUhdBytes(used)} / 月额 ${fmtUhdBytes(limit)}",
                                        tvType.meta,
                                        TvC.fg2,
                                    )
                                }
                            }

                            // 官方弹幕卡
                            UhdCard(padding = TvSp.x16) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                                        TvText("官方弹幕", tvType.body, TvC.fg, weight = TvW.bold)
                                        UhdPillBadge(
                                            label = if (danmuSynced) "已同步" else "未同步",
                                            bg = if (danmuSynced) TvC.ok.copy(alpha = 0.16f) else TvC.surface2,
                                            fg = if (danmuSynced) TvC.ok else TvC.fg3,
                                            bd = if (danmuSynced) TvC.ok.copy(alpha = 0.32f) else Color.Transparent,
                                            showDot = danmuSynced,
                                        )
                                    }
                                    UhdCompactButton(
                                        label = "同步",
                                        modifier = Modifier.memo("uhd.danmu.sync").focusProperties { up = tabReqs[0] },
                                        onClick = { syncDanmu() },
                                    )
                                }
                            }
                        }

                        // 右栏：播放线路列表（不展示 URL 保护隐私）
                        UhdCard(Modifier.weight(7f)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TvText("播放线路", tvType.body, TvC.fg, weight = TvW.bold)
                                UhdCompactButton(
                                    label = "刷新线路",
                                    modifier = Modifier.memo("uhd.lines.sync").focusProperties { up = tabReqs[0] },
                                    onClick = { syncLines() },
                                )
                            }
                            if (lines.isEmpty()) {
                                TvText("暂无可用线路", tvType.meta, TvC.fg3)
                            } else {
                                lines.forEach { line ->
                                    UhdOverviewLineRow(
                                        line = line,
                                        modifier = Modifier.memo("uhd.ov.line.${line.id}"),
                                        onSelect = { if (!line.active) selectLine(line.id) },
                                    )
                                }
                            }
                        }
                    }
                }

                // ════════════════════════════════════════════════════════
                // TAB 1: 媒体库（馆别切换双卡 + 媒体库列表显示/隐藏/排序）
                // ════════════════════════════════════════════════════════
                1 -> {
                    item("hall-switch") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TvSp.x16)) {
                            UhdHallChoiceCard(
                                title = "UHDNow",
                                subtitle = "普通馆 · 综合影音全库",
                                active = libraryMode != "anime",
                                modifier = Modifier.weight(1f).memo("uhd.hall.normal").focusProperties { up = tabReqs[1] },
                                onClick = { switchHall("normal") },
                            )
                            UhdHallChoiceCard(
                                title = "UHDAnime",
                                subtitle = "动画馆 · 番剧与动画电影",
                                active = libraryMode == "anime",
                                modifier = Modifier.weight(1f).memo("uhd.hall.anime").focusProperties { up = tabReqs[1] },
                                onClick = { switchHall("anime") },
                            )
                        }
                    }
                    item("lib-list") {
                        UhdCard {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TvText("媒体库列表（${libraryItems.size}）", tvType.body, TvC.fg, weight = TvW.bold)
                                Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                                    UhdCompactButton("全显", modifier = Modifier.memo("uhd.lib.all")) {
                                        libraryItems = libraryItems.map { it.copy(visible = true) }
                                    }
                                    UhdCompactButton("重置", modifier = Modifier.memo("uhd.lib.reset")) {
                                        saveLibraryPrefs(resetDefault = true)
                                    }
                                    UhdCompactButton("保存", primary = true, modifier = Modifier.memo("uhd.lib.save")) {
                                        saveLibraryPrefs(resetDefault = false)
                                    }
                                }
                            }
                            if (!libraryLoaded) {
                                repeat(4) { Skel(Modifier.fillMaxWidth().height(42.dp), TvR.sm) }
                            } else if (libraryItems.isEmpty()) {
                                TvText("暂无媒体库", tvType.meta, TvC.fg3)
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                                    libraryItems.forEachIndexed { idx, entry ->
                                        UhdLibraryRow(
                                            idx = idx,
                                            total = libraryItems.size,
                                            item = entry,
                                            onToggle = {
                                                libraryItems = libraryItems.mapIndexed { i, e ->
                                                    if (i == idx) e.copy(visible = !e.visible) else e
                                                }
                                            },
                                            onMoveUp = {
                                                if (idx > 0) {
                                                    val next = libraryItems.toMutableList()
                                                    val tmp = next[idx - 1]
                                                    next[idx - 1] = next[idx]
                                                    next[idx] = tmp
                                                    libraryItems = next
                                                }
                                            },
                                            onMoveDown = {
                                                if (idx + 1 < libraryItems.size) {
                                                    val next = libraryItems.toMutableList()
                                                    val tmp = next[idx + 1]
                                                    next[idx + 1] = next[idx]
                                                    next[idx] = tmp
                                                    libraryItems = next
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // ════════════════════════════════════════════════════════
                // TAB 2: 线路测速（出口地区 + 采样包大小 + 左线路右精密仪表盘）
                // ════════════════════════════════════════════════════════
                2 -> {
                    item("speed-top") {
                        UhdCard(padding = TvSp.x12) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                                    TvText("出口地区", tvType.meta, TvC.fg3, weight = TvW.semi)
                                    TvText(netInfoText, tvType.title, TvC.fg, weight = TvW.bold)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                                    listOf(32, 64, 100).forEach { sz ->
                                        UhdTabPill(
                                            label = "$sz MiB",
                                            active = speedSizeMiB == sz,
                                            modifier = Modifier.memo("uhd.speed.size.$sz").focusProperties { up = tabReqs[2] },
                                            onClick = { if (!speedRunning) speedSizeMiB = sz },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item("speed-body") {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(TvSp.x16),
                            verticalAlignment = Alignment.Top,
                        ) {
                            // 左栏：测速线路
                            UhdCard(Modifier.weight(5f)) {
                                TvText("测速线路", tvType.body, TvC.fg, weight = TvW.bold)
                                if (lines.isEmpty()) {
                                    TvText("暂无可用线路", tvType.meta, TvC.fg3)
                                } else {
                                    lines.forEach { line ->
                                        UhdSpeedLineCard(
                                            line = line,
                                            speedRunning = speedRunning,
                                            onSelectLine = { selectLine(line.id) },
                                            onRunTest = { runSpeedTest(line) },
                                        )
                                    }
                                }
                            }

                            // 右栏：精密刻度测速仪表盘
                            UhdSpeedometerCard(
                                targetName = speedTargetName,
                                running = speedRunning,
                                progress = speedProgress,
                                gaugeRatio = speedGaugeRatio,
                                mbpsText = speedMbpsText,
                                mbsText = speedMbsText,
                                liveText = speedLiveText,
                                avgText = speedAvgText,
                                peakText = speedPeakText,
                                metaText = speedMetaText,
                                modifier = Modifier.weight(7f),
                            )
                        }
                    }
                }

                // ════════════════════════════════════════════════════════
                // TAB 3: 同看（Watch Party：加入房间 + 左房间控制 / 右成员列表）
                // ════════════════════════════════════════════════════════
                3 -> {
                    item("wp-join") {
                        UhdCard(padding = TvSp.x12) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
                            ) {
                                TvTextField(
                                    value = wpJoinCode,
                                    onValueChange = { wpJoinCode = it },
                                    placeholder = "输入 8 位邀请码加入房间（保留前导 0）",
                                    width = 420.dp,
                                    modifier = Modifier.memo("uhd.wp.code").focusProperties { up = tabReqs[3] },
                                )
                                TvButton(
                                    label = "加入房间",
                                    icon = LpIcons.play,
                                    primary = true,
                                    enabled = wpJoinCode.isNotBlank(),
                                    modifier = Modifier.memo("uhd.wp.join").focusProperties { up = tabReqs[3] },
                                ) {
                                    scope.launch {
                                        runCatching { app.call("uhd.watchPartyJoin", args("invite" to wpJoinCode.trim())) }
                                            .onSuccess {
                                                loadWatchParty()
                                                app.toast("已加入同看房间，点击「进入播放」开始同步", ToastKind.Ok)
                                            }
                                            .onFailure { app.report(it) }
                                    }
                                }
                            }
                        }
                    }

                    val snap = wpSnap
                    val roomId = snap.str("id").orEmpty()
                    if (roomId.isNotBlank()) {
                        item("wp-room") {
                            val connected = snap?.bool("connected") == true
                            val isHost = snap?.bool("is_host") == true
                            val invite = snap.str("invite").orEmpty()
                            val hostId = snap.str("host_id").orEmpty()
                            val phase = snap.str("phase").orEmpty()
                            val locked = snap?.bool("locked") == true
                            val endReason = snap.str("end_reason").orEmpty()
                            val mediaTitle = snap.str("media_title").orEmpty().ifBlank { "同看房间" }
                            val media = snap?.get("media").obj()
                            val mediaItemId = media.str("item_id").orEmpty()
                            val mediaAssetId = media.str("asset_id").orEmpty()
                            val mediaType = media.str("item_type").orEmpty()
                            val posMs = snap?.long("position_ms") ?: 0L
                            val rate = (snap?.dbl("rate") ?: 1.0).takeIf { it > 0.0 } ?: 1.0
                            val rev = snap?.long("revision") ?: 0L
                            val mediaInfo = if (media != null) {
                                val secs = posMs / 1000
                                "${if (mediaType == "episode") "剧集分集" else "电影"} · 进度 %02d:%02d · %.2fx".format(secs / 60, secs % 60, rate)
                            } else ""
                            val members = snap?.get("members").arr().mapNotNull { it.obj() }.map { m ->
                                val uid = m.str("user_id").orEmpty()
                                UhdWpMember(
                                    userId = uid,
                                    name = m.str("name").orEmpty(),
                                    isHost = hostId.isNotBlank() && uid == hostId,
                                    online = m.bool("online"),
                                    status = wpMemberStatusLabel(m.str("status").orEmpty()),
                                )
                            }

                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(TvSp.x16),
                                verticalAlignment = Alignment.Top,
                            ) {
                                // 左栏：房间状态 + 邀请码 + 控制按钮
                                UhdCard(Modifier.weight(3f)) {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                                                UhdPillBadge(
                                                    label = if (isHost) "房主" else "成员",
                                                    bg = if (isHost) TvC.primaryBg else TvC.surface2,
                                                    fg = if (isHost) TvC.primaryText else TvC.fg2,
                                                )
                                                UhdPillBadge(
                                                    label = if (connected) "已连 · ${wpPhaseLabel(phase)}" else "已断开",
                                                    bg = if (connected) TvC.ok.copy(alpha = 0.16f) else TvC.bad.copy(alpha = 0.16f),
                                                    fg = if (connected) TvC.ok else TvC.bad,
                                                    bd = if (connected) TvC.ok.copy(alpha = 0.32f) else TvC.bad.copy(alpha = 0.32f),
                                                    showDot = connected,
                                                )
                                                if (locked) {
                                                    UhdPillBadge("已锁定", TvC.accDim, TvC.acc, TvC.acc.copy(alpha = 0.35f))
                                                }
                                            }
                                            TvText(mediaTitle, tvType.title, TvC.fg, weight = TvW.bold)
                                            if (mediaInfo.isNotBlank()) TvText(mediaInfo, tvType.meta, TvC.fg2)
                                            if (endReason.isNotBlank()) TvText(endReason, tvType.meta, TvC.acc)
                                        }
                                        Spacer(Modifier.width(TvSp.x12))
                                        TvButton(
                                            label = "进入播放",
                                            icon = LpIcons.play,
                                            primary = true,
                                            enabled = mediaItemId.isNotBlank(),
                                            modifier = Modifier.memo("uhd.wp.play"),
                                        ) {
                                            scope.launch {
                                                val statusArgs = buildList<Pair<String, Any>> {
                                                    add("type" to "status"); add("status" to "ready")
                                                    if (rev > 0) add("revision" to rev)
                                                }
                                                runCatching { app.call("uhd.watchPartyControl", args(*statusArgs.toTypedArray())) }
                                                if (isHost && phase == "preparing") {
                                                    val pbArgs = buildList<Pair<String, Any>> {
                                                        add("type" to "playback"); add("state" to "loading")
                                                        add("position_ms" to posMs.coerceAtLeast(0L))
                                                        add("rate" to 1.0); add("playing" to true)
                                                        if (rev > 0) add("revision" to rev)
                                                    }
                                                    runCatching { app.call("uhd.watchPartyControl", args(*pbArgs.toTypedArray())) }
                                                }
                                                nav.push(
                                                    TvRoute.Player(
                                                        itemId = mediaItemId,
                                                        title = mediaTitle,
                                                        versionId = mediaAssetId.takeIf { it.isNotBlank() },
                                                        resumeAt = (posMs.coerceAtLeast(0L) / 1000.0).takeIf { it > 0.0 },
                                                    )
                                                )
                                            }
                                        }
                                    }

                                    // 邀请码条
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(TvR.md)
                                            .background(TvC.bg)
                                            .border(1.dp, TvC.line, TvR.md)
                                            .padding(horizontal = TvSp.x16, vertical = TvSp.x12),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
                                    ) {
                                        TvText("邀请码", tvType.meta, TvC.fg3)
                                        Text(
                                            text = invite.ifBlank { roomId },
                                            color = TvC.fg,
                                            fontSize = 18.sp,
                                            fontWeight = TvW.bold,
                                            fontFamily = FontFamily.Monospace,
                                            letterSpacing = 2.sp,
                                        )
                                    }

                                    // 控制行
                                    Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                                        if (isHost) {
                                            UhdCompactButton(
                                                label = if (locked) "解锁房间" else "锁定房间",
                                                modifier = Modifier.memo("uhd.wp.lock"),
                                            ) {
                                                scope.launch {
                                                    runCatching { app.call("uhd.watchPartySetLocked", args("locked" to !locked)) }
                                                        .onSuccess { app.toast(if (!locked) "房间已锁定" else "房间已解锁", ToastKind.Ok) }
                                                        .onFailure { app.report(it) }
                                                }
                                            }
                                        }
                                        UhdCompactButton("离开房间", modifier = Modifier.memo("uhd.wp.leave")) {
                                            scope.launch {
                                                runCatching { app.call("uhd.watchPartyLeave") }
                                                wpSnap = null
                                                app.toast("已离开同看房间")
                                            }
                                        }
                                        if (isHost) {
                                            UhdCompactButton("解散房间", danger = true, modifier = Modifier.memo("uhd.wp.close")) {
                                                scope.launch {
                                                    runCatching { app.call("uhd.watchPartyClose") }
                                                        .onSuccess { wpSnap = null; app.toast("同看房间已解散", ToastKind.Ok) }
                                                        .onFailure { app.report(it) }
                                                }
                                            }
                                        }
                                    }
                                }

                                // 右栏：成员列表
                                UhdCard(Modifier.weight(2f)) {
                                    TvText("成员（${members.size}）", tvType.body, TvC.fg, weight = TvW.bold)
                                    if (members.isEmpty()) {
                                        TvText("暂无成员", tvType.meta, TvC.fg3)
                                    } else {
                                        members.forEach { m ->
                                            Row(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .clip(TvR.sm)
                                                    .background(TvC.bg)
                                                    .border(1.dp, TvC.line, TvR.sm)
                                                    .padding(horizontal = TvSp.x12, vertical = TvSp.x8),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                            ) {
                                                Row(
                                                    Modifier.weight(1f),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
                                                ) {
                                                    Box(Modifier.size(7.dp).clip(TvR.pill).background(if (m.online) TvC.ok else TvC.fg3))
                                                    TvText(
                                                        m.name + if (m.isHost) "（房主）" else "",
                                                        tvType.meta,
                                                        TvC.fg,
                                                        weight = TvW.semi,
                                                    )
                                                    TvText(m.status, 11.sp, TvC.fg3)
                                                }
                                                if (isHost && !m.isHost) {
                                                    Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                                                        UhdCompactButton("转房主", modifier = Modifier.memo("uhd.wp.host.${m.userId}")) {
                                                            scope.launch {
                                                                runCatching { app.call("uhd.watchPartyTransferHost", args("user_id" to m.userId)) }
                                                                    .onSuccess { app.toast("已转让房主权限", ToastKind.Ok) }
                                                                    .onFailure { app.report(it) }
                                                            }
                                                        }
                                                        UhdCompactButton("移出", danger = true, modifier = Modifier.memo("uhd.wp.kick.${m.userId}")) {
                                                            scope.launch {
                                                                runCatching { app.call("uhd.watchPartyKick", args("user_id" to m.userId)) }
                                                                    .onSuccess { app.toast("已移出该成员", ToastKind.Ok) }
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
                        }
                    } else {
                        item("wp-empty") {
                            UhdCard {
                                TvText("输入好友分享的 8 位同看邀请码加入房间，加入后点击「进入播放」即可实时同步进度与倍速。", tvType.body, TvC.fg2, maxLines = 2)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- UHD 专属画廊组件（对标 PC 端）

@Composable
private fun UhdCard(
    modifier: Modifier = Modifier,
    padding: Dp = TvSp.x16,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(TvR.lg)
            .background(TvC.surface1)
            .border(1.dp, TvC.line, TvR.lg)
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(TvSp.x12),
        content = content,
    )
}

@Composable
private fun UhdPillBadge(
    label: String,
    bg: Color,
    fg: Color,
    bd: Color = Color.Transparent,
    showDot: Boolean = false,
) {
    Row(
        Modifier
            .height(22.dp)
            .clip(TvR.pill)
            .background(bg)
            .then(if (bd != Color.Transparent) Modifier.border(1.dp, bd, TvR.pill) else Modifier)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (showDot) Box(Modifier.size(6.dp).clip(TvR.pill).background(fg))
        Text(label, color = fg, fontSize = 11.sp, fontWeight = TvW.semi, maxLines = 1)
    }
}

@Composable
private fun UhdTabPill(
    label: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    Surface(
        onClick = onClick,
        interactionSource = src,
        modifier = modifier.height(32.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.pill),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f, pressedScale = 0.97f),
        border = ClickableSurfaceDefaults.border(
            border = if (active) Border(BorderStroke(1.dp, Color(0x52D9AE5F)), shape = TvR.pill) else Border.None,
            focusedBorder = Border(BorderStroke(1.5.dp, TvC.focus), shape = TvR.pill),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (active) Color(0x26D9AE5F) else Color.Transparent,
            contentColor = if (active) TvC.acc else TvC.fg2,
            focusedContainerColor = TvC.focus,
            focusedContentColor = TvC.onFocus,
        ),
    ) {
        Box(Modifier.fillMaxHeight().padding(horizontal = 14.dp), contentAlignment = Alignment.Center) {
            Text(label, fontSize = 12.5.sp, fontWeight = if (active || focused) TvW.semi else TvW.medium, maxLines = 1)
        }
    }
}

@Composable
private fun UhdCompactButton(
    label: String,
    primary: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(30.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.sm),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f, pressedScale = 0.97f),
        border = ClickableSurfaceDefaults.border(
            border = if (primary) Border.None else Border(BorderStroke(1.dp, if (danger) TvC.bad.copy(alpha = 0.38f) else TvC.lineStrong), shape = TvR.sm),
            focusedBorder = Border(BorderStroke(1.5.dp, TvC.focus), shape = TvR.sm),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = when {
                primary -> TvC.primaryBg
                danger -> TvC.bad.copy(alpha = 0.14f)
                else -> TvC.surface2
            },
            contentColor = when {
                primary -> TvC.primaryText
                danger -> TvC.bad
                else -> TvC.fg
            },
            focusedContainerColor = TvC.focus,
            focusedContentColor = if (danger) TvC.bad else TvC.onFocus,
            disabledContainerColor = TvC.surface1,
            disabledContentColor = TvC.fg3,
        ),
    ) {
        Box(Modifier.fillMaxHeight().padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Text(label, fontSize = 12.sp, fontWeight = TvW.semi, maxLines = 1)
        }
    }
}

@Composable
private fun UhdOverviewLineRow(line: UhdLineRow, modifier: Modifier = Modifier, onSelect: () -> Unit) {
    Surface(
        onClick = onSelect,
        modifier = modifier.fillMaxWidth().height(46.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.sm),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.01f, pressedScale = 0.99f),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, if (line.active) TvC.lineStrong else TvC.line), shape = TvR.sm),
            focusedBorder = Border(BorderStroke(1.5.dp, TvC.focus), shape = TvR.sm),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (line.active) TvC.surface2 else TvC.bg,
            contentColor = TvC.fg,
            focusedContainerColor = TvC.focus,
            focusedContentColor = TvC.onFocus,
        ),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
            ) {
                Text(line.name, fontSize = 13.5.sp, fontWeight = TvW.semi, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (line.active) {
                    UhdPillBadge("当前", TvC.ok.copy(alpha = 0.16f), TvC.ok, TvC.ok.copy(alpha = 0.32f), showDot = true)
                }
                if (line.description.isNotBlank()) {
                    Text(line.description, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (!line.active) {
                Text("切换", fontSize = 12.sp, fontWeight = TvW.semi)
            }
        }
    }
}

@Composable
private fun UhdHallChoiceCard(
    title: String,
    subtitle: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(56.dp),
        shape = ClickableSurfaceDefaults.shape(TvR.md),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.02f, pressedScale = 0.98f),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(if (active) 1.5.dp else 1.dp, if (active) TvC.lineStrong else TvC.line), shape = TvR.md),
            focusedBorder = Border(BorderStroke(2.dp, TvC.focus), shape = TvR.md),
        ),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (active) TvC.surface2 else TvC.surface1,
            contentColor = TvC.fg,
            focusedContainerColor = TvC.focus,
            focusedContentColor = TvC.onFocus,
        ),
    ) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = TvSp.x16),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TvSp.x12),
            ) {
                Text(title, fontSize = 15.sp, fontWeight = TvW.bold, maxLines = 1)
                Text(subtitle, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (active) {
                UhdPillBadge("当前", TvC.ok.copy(alpha = 0.16f), TvC.ok, TvC.ok.copy(alpha = 0.32f), showDot = true)
            }
        }
    }
}

@Composable
private fun UhdLibraryRow(
    idx: Int,
    total: Int,
    item: UhdLibEntry,
    onToggle: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(46.dp)
            .clip(TvR.sm)
            .background(if (item.visible) TvC.surface2 else TvC.bg)
            .border(1.dp, if (item.visible) TvC.lineStrong else TvC.line, TvR.sm)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
        ) {
            TvText("${idx + 1}", tvType.meta, TvC.fg3, Modifier.width(22.dp), weight = TvW.semi)
            TvText(item.name, tvType.body, if (item.visible) TvC.fg else TvC.fg3, weight = TvW.semi)
            UhdPillBadge(if (item.mediaType == "tv") "剧集" else "电影", TvC.surface3, TvC.fg2)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x6), verticalAlignment = Alignment.CenterVertically) {
            UhdCompactButton(
                label = if (item.visible) "已显示" else "已隐藏",
                primary = item.visible,
                modifier = Modifier.memo("uhd.lib.vis.${item.id}"),
                onClick = onToggle,
            )
            UhdCompactButton(
                label = "↑",
                enabled = idx > 0,
                modifier = Modifier.memo("uhd.lib.up.${item.id}"),
                onClick = onMoveUp,
            )
            UhdCompactButton(
                label = "↓",
                enabled = idx + 1 < total,
                modifier = Modifier.memo("uhd.lib.dn.${item.id}"),
                onClick = onMoveDown,
            )
        }
    }
}

@Composable
private fun UhdSpeedLineCard(
    line: UhdLineRow,
    speedRunning: Boolean,
    onSelectLine: () -> Unit,
    onRunTest: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(TvR.sm)
            .background(if (line.testing || line.active) TvC.surface2 else TvC.bg)
            .border(
                1.dp,
                when {
                    line.testing -> TvC.ok.copy(alpha = 0.55f)
                    line.active -> TvC.lineStrong
                    else -> TvC.line
                },
                TvR.sm,
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TvSp.x6)) {
                TvText(line.name, tvType.body, TvC.fg, weight = TvW.bold)
                if (line.active) {
                    UhdPillBadge("当前", TvC.ok.copy(alpha = 0.16f), TvC.ok, TvC.ok.copy(alpha = 0.32f), showDot = true)
                }
            }
            val subText = when {
                line.resultText.isNotBlank() -> line.resultText
                line.description.isNotBlank() -> line.description
                else -> "待测速"
            }
            TvText(subText, 11.5.sp, if (line.resultText.isNotBlank()) TvC.fg2 else TvC.fg3)
        }
        Spacer(Modifier.width(TvSp.x8))
        Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x6)) {
            if (!line.active) {
                UhdCompactButton(
                    label = "切换",
                    enabled = !speedRunning,
                    modifier = Modifier.memo("uhd.sp.sel.${line.id}"),
                    onClick = onSelectLine,
                )
            }
            UhdCompactButton(
                label = if (line.testing) "测速中" else "测速",
                primary = true,
                enabled = !speedRunning,
                modifier = Modifier.memo("uhd.sp.run.${line.id}"),
                onClick = onRunTest,
            )
        }
    }
}

/** 精密刻度测速仪表盘（完全对标 PC 端 31 格放射刻度 + 柔光主弧 + 精密指针 + 三列遥测）。 */
@Composable
private fun UhdSpeedometerCard(
    targetName: String,
    running: Boolean,
    progress: Float,
    gaugeRatio: Float,
    mbpsText: String,
    mbsText: String,
    liveText: String,
    avgText: String,
    peakText: String,
    metaText: String,
    modifier: Modifier = Modifier,
) {
    val dispRatio by animateFloatAsState(
        targetValue = gaugeRatio.coerceIn(0f, 1f),
        animationSpec = tween(220),
        label = "uhdGaugeRatio",
    )
    val dialAccent = when {
        dispRatio >= 0.4f -> Color(0xFF34D399)
        dispRatio >= 0.16f -> Color(0xFF38BDF8)
        else -> Color(0xFFA1A1AA)
    }

    UhdCard(modifier = modifier, padding = TvSp.x20) {
        // 顶栏：目标线路 + 状态胶囊
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TvText(targetName.ifBlank { "实时速率仪表" }, tvType.title, TvC.fg, weight = TvW.bold)
            val statusLabel = when {
                running -> "测速中"
                avgText != "—" -> "已完成"
                else -> "就绪"
            }
            UhdPillBadge(
                label = statusLabel,
                bg = when {
                    running -> TvC.accDim
                    avgText != "—" -> TvC.ok.copy(alpha = 0.16f)
                    else -> TvC.surface2
                },
                fg = when {
                    running -> TvC.acc
                    avgText != "—" -> TvC.ok
                    else -> TvC.fg3
                },
                bd = when {
                    running -> TvC.acc.copy(alpha = 0.35f)
                    avgText != "—" -> TvC.ok.copy(alpha = 0.32f)
                    else -> Color.Transparent
                },
                showDot = running || avgText != "—",
            )
        }

        // 中央刻度表盘
        Box(
            Modifier.fillMaxWidth().height(196.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(280.dp, 196.dp)) {
                val cx = size.width / 2f
                val cy = size.height * 0.64f
                val r = size.height * 0.48f
                val arcTopLeft = Offset(cx - r, cy - r)
                val arcSize = Size(r * 2f, r * 2f)

                // 外环轨道（150° 扫过 240°）
                drawArc(
                    color = TvC.lineStrong,
                    startAngle = 150f,
                    sweepAngle = 240f,
                    useCenter = false,
                    topLeft = arcTopLeft,
                    size = arcSize,
                    style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
                )

                // 柔光外弧 + 实时主弧
                if (dispRatio > 0.004f) {
                    val sweep = 240f * dispRatio
                    drawArc(
                        color = dialAccent.copy(alpha = 0.18f),
                        startAngle = 150f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawArc(
                        color = dialAccent,
                        startAngle = 150f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = arcTopLeft,
                        size = arcSize,
                        style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                // 31 格放射精密刻度线
                for (i in 0..30) {
                    val isMajor = i % 6 == 0
                    val isLit = dispRatio > 0.004f && (i / 30f) <= dispRatio + 0.005f
                    val deg = 150.0 + 8.0 * i
                    val rad = deg * PI / 180.0
                    val rIn = r * (if (isMajor) 0.79f else 0.85f)
                    val rOut = r * 0.92f
                    drawLine(
                        color = if (isLit) dialAccent else if (isMajor) TvC.lineStrong else TvC.line,
                        start = Offset(cx + (rIn * cos(rad)).toFloat(), cy + (rIn * sin(rad)).toFloat()),
                        end = Offset(cx + (rOut * cos(rad)).toFloat(), cy + (rOut * sin(rad)).toFloat()),
                        strokeWidth = (if (isMajor) 2.dp else 1.2.dp).toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                // 内圈悬浮精密指针
                if (dispRatio > 0.004f) {
                    val deg = 150.0 + 240.0 * dispRatio
                    val rad = deg * PI / 180.0
                    val rIn = r * 0.64f
                    val rOut = r * 0.77f
                    drawLine(
                        color = dialAccent,
                        start = Offset(cx + (rIn * cos(rad)).toFloat(), cy + (rIn * sin(rad)).toFloat()),
                        end = Offset(cx + (rOut * cos(rad)).toFloat(), cy + (rOut * sin(rad)).toFloat()),
                        strokeWidth = 2.5.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
            }

            // 表盘中心读数
            Column(
                Modifier.padding(top = 36.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = mbpsText,
                    color = TvC.fg,
                    fontSize = 36.sp,
                    fontWeight = TvW.bold,
                    fontFamily = FontFamily.Monospace,
                    textAlign = TextAlign.Center,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(TvSp.x6),
                ) {
                    TvText("Mbps", tvType.meta, TvC.fg3, weight = TvW.bold)
                    if (mbsText.isNotBlank()) TvText(mbsText, 11.5.sp, TvC.fg2)
                }
            }
        }

        // 流式采样进度条
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(TvSp.x6),
        ) {
            Box(Modifier.width(240.dp).height(4.dp).clip(TvR.pill).background(TvC.surface3)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(dialAccent))
            }
            TvText(
                liveText.ifBlank { if (targetName.isBlank()) "选择左侧线路开始测速" else "采样完成" },
                11.5.sp,
                TvC.fg3,
            )
        }

        // 底部三列遥测读数
        Box(Modifier.fillMaxWidth().height(1.dp).background(TvC.line))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TelemetryCell("平均速度", avgText, Modifier.weight(1f))
            Box(Modifier.size(1.dp, 26.dp).background(TvC.line))
            TelemetryCell("峰值速度", peakText, Modifier.weight(1f))
            Box(Modifier.size(1.dp, 26.dp).background(TvC.line))
            TelemetryCell("采样耗时", metaText, Modifier.weight(1f))
        }
    }
}

@Composable
private fun TelemetryCell(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        TvText(label, 11.sp, TvC.fg3)
        TvText(value, tvType.body, TvC.fg, weight = TvW.bold, mono = true)
    }
}
