package xyz.linplayer.app.ui.pages

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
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
import xyz.linplayer.app.ui.Route
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim2
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.Hairline
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpIconButton
import xyz.linplayer.app.ui.components.LpMenu
import xyz.linplayer.app.ui.components.LpMenuItem
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpScaffold
import xyz.linplayer.app.ui.components.LpTag
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.components.Skeleton
import xyz.linplayer.app.ui.components.UhdBrandIcon
import xyz.linplayer.app.ui.components.lpGlass
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Dim
import xyz.linplayer.app.ui.theme.LocalMotionScale
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpDuration
import xyz.linplayer.app.ui.theme.LpEasing
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.LpSpring
import xyz.linplayer.app.ui.theme.LpType
import xyz.linplayer.app.ui.theme.Sp
import xyz.linplayer.app.ui.theme.tnum
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val UhdGib = 1073741824.0
private const val UhdMib = 1048576.0

private val UhdTabLabels = listOf("概览", "媒体库", "线路测速", "同看")

private fun fmtUhdBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 GB"
    val gb = bytes / UhdGib
    return when {
        gb >= 1024.0 -> "%.2f TB".format(gb / 1024.0)
        gb >= 100.0 -> "%.0f GB".format(gb)
        else -> "%.1f GB".format(gb)
    }
}

private fun shortIsoDateTime(raw: String?): String {
    val s = raw.orEmpty()
    return if (s.length >= 16) s.substring(5, 16).replace('T', ' ') else s
}

private fun shortIsoDate(raw: String?): String {
    val s = raw.orEmpty()
    return if (s.length >= 10) s.substring(0, 10) else s
}

/** 严格对齐 PC/TV 端与 UHD streaming.json：动漫馆仅允许以下 5 个 system_key。 */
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
 * 移动端 UHD 中心（概览 / 媒体库 / 线路测速 / 同看）。
 *
 * 严格遵循 Monochrome Gallery + lpGlass + LpRadius 四档语义圆角 + tnum 等宽数字 + 弹簧微交互。
 * 不包含团队管理 v2（uhd.team*）任何能力。
 */
@Composable
fun UhdPage(nav: NavController) {
    val app = LocalApp.current
    val c = Lp.colors
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val session by app.session.collectAsStateWithLifecycle()
    val liveWp by app.watchParty.collectAsStateWithLifecycle()
    val motionScale = LocalMotionScale.current

    if (session?.isUhd != true) {
        LpScaffold(
            title = "UHD 中心",
            onBack = { nav.popBackStack() },
        ) { pad ->
            Box(
                Modifier
                    .fillMaxSize()
                    .padding(pad)
                    .padding(horizontal = Sp.x20),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.86f, border = true)
                        .padding(horizontal = Sp.x26, vertical = Sp.x34),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Sp.x12),
                ) {
                    UhdBrandIcon(size = 56.dp, grayscale = true)
                    Spacer(Modifier.height(Sp.x4))
                    Text(
                        "当前未连接 UHD 原生账号",
                        color = c.fg,
                        style = LpType.section,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        "添加或切换到 UHD 原生模式账号后，即可查看流量套餐、编排媒体库、测试播放线路与发起同看。",
                        color = c.fg2,
                        style = LpType.body,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(Sp.x8))
                    PrimaryButton(
                        text = "添加 UHD 服务器",
                        onClick = { nav.navigate(Route.AddUhdServer) },
                        m = Modifier.fillMaxWidth(),
                    )
                    LpButton(
                        text = "前往服务器管理",
                        onClick = { nav.navigate(Route.Servers) },
                        kind = BtnKind.Secondary,
                        m = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        return
    }

    var tab by keepState("mobile.uhd.tab") { 0 } // 0=概览, 1=媒体库, 2=线路测速, 3=同看
    var reload by remember { mutableIntStateOf(0) }
    var statusErr by remember { mutableStateOf("") }

    // 1. 概览状态
    var traffic by remember { mutableStateOf<JsonObject?>(null) }
    var sub by remember { mutableStateOf<JsonObject?>(null) }
    var danmuSynced by remember { mutableStateOf(false) }
    var serverId by remember { mutableStateOf("") }
    var lines by remember { mutableStateOf<List<UhdLineRow>>(emptyList()) }
    var linesLoaded by remember { mutableStateOf(false) }

    // 2. 媒体库状态
    var libraryMode by remember { mutableStateOf("normal") }
    var libraryItems by remember { mutableStateOf<List<UhdLibEntry>>(emptyList()) }
    var libraryLoaded by remember { mutableStateOf(false) }
    var libraryDirty by remember { mutableStateOf(false) }

    // 3. 线路测速状态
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

    // 4. 同看状态
    var wpSnap by remember { mutableStateOf<JsonObject?>(liveWp) }
    var wpJoinCode by remember { mutableStateOf("") }
    var wpJoining by remember { mutableStateOf(false) }

    LaunchedEffect(liveWp) {
        if (liveWp != null) {
            wpSnap = liveWp
        }
    }

    suspend fun loadAccountLines(preserveResults: Boolean = true) {
        val prevResults = if (preserveResults) lines.associate { it.id to (it.resultText to it.testing) } else emptyMap()
        val accs = runCatching { app.call("account.listAccounts") }.getOrNull().arr().mapNotNull { it.obj() }
        val active = accs.firstOrNull { it.bool("active") } ?: run {
            linesLoaded = true
            return
        }
        serverId = active.str("server").orEmpty()
        val activeIdx = (active.long("active_line") ?: 0L).toInt()
        val larr = active["lines"].arr().mapNotNull { it.obj() }
        lines = larr.mapIndexed { idx, l ->
            val id = l.str("id").orEmpty()
            val name = l.str("name")?.takeIf { it.isNotBlank() } ?: "线路 ${idx + 1}"
            val rawRemark = l.str("remark").orEmpty()
            // 隐藏底层 URL/域名，保护隐私
            val desc = if (rawRemark.startsWith("http://", true) || rawRemark.startsWith("https://", true)) {
                ""
            } else {
                rawRemark
            }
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
        linesLoaded = true
    }

    suspend fun loadDanmuState() {
        val list = runCatching { app.call("danmaku.getDanmakuConfig") }.getOrNull().arr().mapNotNull { it.obj() }
        danmuSynced = list.any { it.str("id") == "uhd-builtin" && !it.str("api_url").isNullOrBlank() }
    }

    suspend fun loadOverview() {
        statusErr = ""
        runCatching { app.call("uhd.traffic") }
            .onSuccess { traffic = it.obj() }
            .onFailure { statusErr = "流量读取失败：${it.message ?: "请稍后重试"}" }
        runCatching { app.call("uhd.subscription") }
            .onSuccess { sub = it.obj() }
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
                    if (el is JsonArray) {
                        el.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) }
                    } else {
                        null
                    }
                }
                data class RawCol(val ord: Long, val id: String, val name: String, val mediaType: String)
                val allCols = v["collections"].arr().mapNotNull { it.obj() }.mapNotNull { col ->
                    val id = col.str("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val sysKey = col.str("system_key").orEmpty()
                    if (mode == "anime" && !isAnimeHallKey(sysKey)) return@mapNotNull null
                    RawCol(
                        ord = col.long("ord") ?: 999L,
                        id = id,
                        name = col.str("name").orEmpty(),
                        mediaType = col.str("media_type").orEmpty(),
                    )
                }.sortedBy { it.ord }

                val ordered = ArrayList<UhdLibEntry>()
                if (prefIds != null) {
                    for (pid in prefIds) {
                        allCols.firstOrNull { it.id == pid }?.let {
                            ordered += UhdLibEntry(it.id, it.name, it.mediaType, true)
                        }
                    }
                    for (col in allCols) {
                        if (prefIds.none { it == col.id }) {
                            ordered += UhdLibEntry(col.id, col.name, col.mediaType, false)
                        }
                    }
                } else {
                    for (col in allCols) {
                        ordered += UhdLibEntry(col.id, col.name, col.mediaType, true)
                    }
                }
                libraryItems = ordered
                libraryLoaded = true
                libraryDirty = false
            }
            .onFailure { statusErr = "媒体库设置读取失败：${it.message ?: "请稍后重试"}" }
    }

    suspend fun loadSpeedPanel() {
        statusErr = ""
        loadAccountLines(preserveResults = true)
        netInfoText = runCatching { app.call("uhd.speedTestNetworkInfo") }.getOrNull().obj()?.let { v ->
            val loc = v.str("display_location").orEmpty()
            val isp = v.str("isp").orEmpty()
            val base = if (loc.isNotBlank()) {
                loc
            } else {
                val country = v.str("country_name").orEmpty()
                val subLoc = v.str("province_name")?.takeIf { it.isNotBlank() } ?: v.str("region_name").orEmpty()
                listOf(country, subLoc).filter { it.isNotBlank() }.joinToString(" ")
            }
            listOf(base, isp).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { "未知地区" }
        } ?: "地区探测暂不可用"
    }

    suspend fun loadWatchParty() {
        val snap = runCatching { app.call("uhd.watchPartyStatus") }.getOrNull().obj()
        wpSnap = snap
        app.refreshWatchParty()
    }

    fun selectLine(line: UhdLineRow) {
        if (speedRunning || line.active) return
        if (serverId.isBlank()) return
        scope.launch {
            runCatching {
                app.call("account.setActiveLine", args("server_id" to serverId, "index" to line.index))
            }.onSuccess {
                runCatching { app.call("uhd.traffic") }
                app.refreshSession()
                loadAccountLines(preserveResults = true)
                loadDanmuState()
                app.toast("已切换至「${line.name}」并同步弹幕源", ToastKind.Ok)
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
                    app.refreshSession()
                    loadOverview()
                    app.toast("已刷新播放线路并同步弹幕源", ToastKind.Ok)
                }
                .onFailure { app.report(it) }
        }
    }

    fun syncDanmu() {
        scope.launch {
            runCatching { app.call("uhd.traffic") }
                .onSuccess {
                    loadDanmuState()
                    app.toast("官方弹幕源已同步", ToastKind.Ok)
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
                    app.refreshSession()
                    app.toast(if (next == "anime") "已切换至动漫馆" else "已切换至普通馆", ToastKind.Ok)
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
                    .filter { col ->
                        val id = col.str("id").orEmpty()
                        val sk = col.str("system_key").orEmpty()
                        id.isNotBlank() && (libraryMode != "anime" || isAnimeHallKey(sk))
                    }
                    .sortedBy { it.long("ord") ?: 999L }
                    .mapNotNull { it.str("id") }
            } else {
                libraryItems.filter { it.visible }.map { it.id }
            }
            runCatching {
                app.call(
                    "uhd.setLibraryPrefs",
                    args("mode" to libraryMode, "collection_ids" to jsonArrayOf(ids)),
                )
            }.onSuccess {
                PageCache.clear()
                app.refreshSession()
                libraryDirty = false
                app.toast(if (resetDefault) "已恢复默认媒体库顺序" else "媒体库设置已保存并同步", ToastKind.Ok)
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
        speedMbsText = "准备连接节点…"
        speedAvgText = "—"
        speedPeakText = "—"
        speedMetaText = "$speedSizeMiB MiB"
        speedLiveText = "正在解析交付节点并建立测速会话…"
        lines = lines.map { it.copy(testing = it.id == line.id) }

        scope.launch {
            runCatching {
                app.call(
                    "uhd.speedTestRun",
                    args("domain_id" to line.id, "domain_name" to line.name, "size_mib" to speedSizeMiB),
                )
            }.onSuccess { r ->
                val v = r.obj()
                val avg = v.dbl("average_mbps") ?: 0.0
                val peak = v.dbl("peak_mbps") ?: livePeakMbps.coerceAtLeast(avg)
                val ms = v.long("elapsed_ms") ?: 0L
                val dl = v.long("downloaded_bytes") ?: 0L
                val dlMiB = dl / UhdMib
                val secs = ms / 1000.0
                val resText = "%.1f Mbps".format(avg)
                speedRunning = false
                speedProgress = 1f
                speedGaugeRatio = mbpsToGaugeRatio(avg)
                speedMbpsText = "%.1f".format(avg)
                speedMbsText = "≈ %.1f MB/s".format(avg / 8.0)
                speedAvgText = "%.1f Mbps".format(avg)
                speedPeakText = "%.1f Mbps".format(peak)
                speedMetaText = "%.1fs · %.0fM".format(secs, dlMiB)
                speedLiveText = "采样完成（均值 %.1f · 峰值 %.1f Mbps）".format(avg, peak)
                lines = lines.map {
                    if (it.id == line.id) it.copy(testing = false, resultText = resText) else it.copy(testing = false)
                }
                app.toast("${line.name} 测速完成：%.1f Mbps".format(avg), ToastKind.Ok)
            }.onFailure { err ->
                speedRunning = false
                speedGaugeRatio = 0f
                speedMbpsText = "0.0"
                speedMbsText = "测速未完成"
                speedLiveText = err.message ?: "测速失败"
                lines = lines.map {
                    if (it.id == line.id) it.copy(testing = false, resultText = "失败") else it.copy(testing = false)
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
                    val dlMiB = dl / UhdMib
                    val totMiB = total / UhdMib
                    speedMetaText = "%.1f/%.0fM".format(dlMiB, totMiB)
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

    val scroll0 = rememberScrollState()
    val scroll1 = rememberScrollState()
    val scroll2 = rememberScrollState()
    val scroll3 = rememberScrollState()
    val scrolled by remember {
        derivedStateOf {
            when (tab) {
                0 -> scroll0.value > 8
                1 -> scroll1.value > 8
                2 -> scroll2.value > 8
                else -> scroll3.value > 8
            }
        }
    }

    LpScaffold(
        title = "UHD 中心",
        onBack = { nav.popBackStack() },
        scrolled = scrolled,
        actions = {
            LpIconButton(LpIcons.refresh, "刷新") { reload++ }
        },
    ) { pad ->
        Column(Modifier.fillMaxSize()) {
            // Sticky 4-segment glass pill selector
            Box(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Sp.x16, vertical = Sp.x8),
            ) {
                UhdSegmentedBar(
                    labels = UhdTabLabels,
                    selected = tab,
                    onSelect = { tab = it },
                )
            }

            if (statusErr.isNotBlank()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Sp.x16, vertical = Sp.x4)
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(c.badDim)
                        .border(Dim.hairline, c.bad.copy(alpha = 0.35f), RoundedCornerShape(LpRadius.card))
                        .padding(horizontal = Sp.x12, vertical = Sp.x10),
                ) {
                    Text(statusErr, color = c.bad, style = LpType.meta, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }

            val bottomPad = pad.calculateBottomPadding() + Sp.x20

            AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    val dur = (LpDuration.med * motionScale).toInt().coerceAtLeast(0)
                    val dir = if (targetState > initialState) 1 else -1
                    (fadeIn(tween(dur, easing = LpEasing.standardDecelerate)) +
                        slideInHorizontally(tween(dur, easing = LpEasing.standardDecelerate)) { dir * it / 6 }) togetherWith
                        (fadeOut(tween((dur * 0.7f).toInt().coerceAtLeast(0))) +
                            slideOutHorizontally(tween(dur, easing = LpEasing.standardAccelerate)) { -dir * it / 8 })
                },
                label = "uhdTabContent",
                modifier = Modifier.weight(1f),
            ) { currentTab ->
                when (currentTab) {
                    0 -> UhdOverviewTab(
                        scroll = scroll0,
                        bottomPad = bottomPad,
                        traffic = traffic,
                        sub = sub,
                        danmuSynced = danmuSynced,
                        lines = lines,
                        linesLoaded = linesLoaded,
                        onSyncDanmu = ::syncDanmu,
                        onSyncLines = ::syncLines,
                        onSelectLine = ::selectLine,
                        onJumpSpeedTest = { tab = 2 },
                    )
                    1 -> UhdLibraryTab(
                        scroll = scroll1,
                        bottomPad = bottomPad,
                        libraryMode = libraryMode,
                        libraryItems = libraryItems,
                        libraryLoaded = libraryLoaded,
                        libraryDirty = libraryDirty,
                        onSwitchHall = ::switchHall,
                        onShowAll = {
                            libraryItems = libraryItems.map { it.copy(visible = true) }
                            libraryDirty = true
                        },
                        onReset = { saveLibraryPrefs(resetDefault = true) },
                        onSave = { saveLibraryPrefs(resetDefault = false) },
                        onToggleItem = { idx ->
                            libraryItems = libraryItems.mapIndexed { i, e ->
                                if (i == idx) e.copy(visible = !e.visible) else e
                            }
                            libraryDirty = true
                        },
                        onMoveUp = { idx ->
                            if (idx > 0) {
                                val next = libraryItems.toMutableList()
                                val tmp = next[idx - 1]
                                next[idx - 1] = next[idx]
                                next[idx] = tmp
                                libraryItems = next
                                libraryDirty = true
                            }
                        },
                        onMoveDown = { idx ->
                            if (idx + 1 < libraryItems.size) {
                                val next = libraryItems.toMutableList()
                                val tmp = next[idx + 1]
                                next[idx + 1] = next[idx]
                                next[idx] = tmp
                                libraryItems = next
                                libraryDirty = true
                            }
                        },
                    )
                    2 -> UhdSpeedTestTab(
                        scroll = scroll2,
                        bottomPad = bottomPad,
                        netInfoText = netInfoText,
                        sizeMiB = speedSizeMiB,
                        running = speedRunning,
                        targetName = speedTargetName,
                        progress = speedProgress,
                        gaugeRatio = speedGaugeRatio,
                        mbpsText = speedMbpsText,
                        mbsText = speedMbsText,
                        liveText = speedLiveText,
                        avgText = speedAvgText,
                        peakText = speedPeakText,
                        metaText = speedMetaText,
                        lines = lines,
                        onPickSize = { if (!speedRunning) speedSizeMiB = it },
                        onRunTest = ::runSpeedTest,
                        onSelectLine = ::selectLine,
                    )
                    else -> UhdWatchPartyTab(
                        scroll = scroll3,
                        bottomPad = bottomPad,
                        snap = wpSnap,
                        joinCode = wpJoinCode,
                        joining = wpJoining,
                        onJoinCodeChange = { wpJoinCode = it },
                        onJoin = {
                            val code = wpJoinCode.trim()
                            if (code.isBlank() || wpJoining) return@UhdWatchPartyTab
                            wpJoining = true
                            scope.launch {
                                runCatching { app.call("uhd.watchPartyJoin", args("invite" to code)) }
                                    .onSuccess {
                                        wpJoinCode = ""
                                        loadWatchParty()
                                        app.toast("已加入同看房间", ToastKind.Ok)
                                    }
                                    .onFailure { app.report(it) }
                                wpJoining = false
                            }
                        },
                        onCopyInvite = { invite ->
                            clipboard.setText(AnnotatedString(invite))
                            app.toast("已复制邀请码：$invite", ToastKind.Ok)
                        },
                        onEnterPlayer = { itemId, title, assetId, posMs, isHost, phase, rev ->
                            if (itemId.isBlank()) return@UhdWatchPartyTab
                            scope.launch {
                                val statusArgs = buildList<Pair<String, Any>> {
                                    add("type" to "status")
                                    add("status" to "ready")
                                    if (rev > 0) add("revision" to rev)
                                }
                                runCatching { app.call("uhd.watchPartyControl", args(*statusArgs.toTypedArray())) }
                                if (isHost && phase == "preparing") {
                                    val pbArgs = buildList<Pair<String, Any>> {
                                        add("type" to "playback")
                                        add("state" to "loading")
                                        add("position_ms" to posMs.coerceAtLeast(0L))
                                        add("rate" to 1.0)
                                        add("playing" to true)
                                        if (rev > 0) add("revision" to rev)
                                    }
                                    runCatching { app.call("uhd.watchPartyControl", args(*pbArgs.toTypedArray())) }
                                }
                                nav.navigate(
                                    Route.Player(
                                        itemId = itemId,
                                        title = title,
                                        versionId = assetId.takeIf { it.isNotBlank() },
                                    )
                                ) { launchSingleTop = true }
                            }
                        },
                        onToggleLock = { nextLocked ->
                            scope.launch {
                                runCatching { app.call("uhd.watchPartySetLocked", args("locked" to nextLocked)) }
                                    .onSuccess { app.toast(if (nextLocked) "房间已锁定" else "房间已解锁", ToastKind.Ok) }
                                    .onFailure { app.report(it) }
                            }
                        },
                        onLeave = {
                            scope.launch {
                                runCatching { app.call("uhd.watchPartyLeave") }
                                wpSnap = null
                                app.refreshWatchParty()
                                app.toast("已退出同看房间")
                            }
                        },
                        onClose = {
                            scope.launch {
                                runCatching { app.call("uhd.watchPartyClose") }
                                    .onSuccess {
                                        wpSnap = null
                                        app.refreshWatchParty()
                                        app.toast("已解散同看房间", ToastKind.Ok)
                                    }
                                    .onFailure { app.report(it) }
                            }
                        },
                        onTransferHost = { uid ->
                            scope.launch {
                                runCatching { app.call("uhd.watchPartyTransferHost", args("user_id" to uid)) }
                                    .onSuccess { app.toast("已移交房主权限", ToastKind.Ok) }
                                    .onFailure { app.report(it) }
                            }
                        },
                        onKick = { uid ->
                            scope.launch {
                                runCatching { app.call("uhd.watchPartyKick", args("user_id" to uid)) }
                                    .onSuccess { app.toast("已踢出该成员", ToastKind.Ok) }
                                    .onFailure { app.report(it) }
                            }
                        },
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Shared Glass Chrome

@Composable
private fun UhdGlassCard(
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(Sp.x16),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .lpGlass(shape = RoundedCornerShape(LpRadius.panel), alpha = 0.84f, border = true)
            .padding(padding),
        verticalArrangement = Arrangement.spacedBy(Sp.x12),
        content = content,
    )
}

@Composable
private fun UhdSegmentedBar(
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
) {
    val c = Lp.colors
    val motionScale = LocalMotionScale.current
    val pillShape = RoundedCornerShape(LpRadius.pill)
    val indicatorPos by animateFloatAsState(
        targetValue = selected.coerceIn(0, (labels.size - 1).coerceAtLeast(0)).toFloat(),
        animationSpec = if (motionScale <= 0f) tween(0) else LpSpring.snappy(),
        label = "uhdSegPos",
    )
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .height(40.dp)
            .lpGlass(shape = pillShape, alpha = 0.82f, border = true)
            .padding(3.dp),
    ) {
        val density = LocalDensity.current
        val count = labels.size.coerceAtLeast(1)
        val segWidth = maxWidth / count
        val segWidthPx = with(density) { segWidth.toPx() }
        Box(
            Modifier
                .width(segWidth)
                .fillMaxHeight()
                .graphicsLayer { translationX = indicatorPos * segWidthPx }
                .clip(pillShape)
                .background(c.primaryBg),
        )
        Row(Modifier.fillMaxSize()) {
            labels.forEachIndexed { idx, label ->
                val active = idx == selected
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(pillShape)
                        .pressable({ if (!active) onSelect(idx) }),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = if (active) c.primaryFg else c.fg2,
                        fontSize = 13.sp,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun UhdStatusPill(
    label: String,
    fg: Color,
    bg: Color,
    showDot: Boolean = false,
    onClick: (() -> Unit)? = null,
) {
    val shape = RoundedCornerShape(LpRadius.pill)
    Row(
        Modifier
            .clip(shape)
            .background(bg)
            .then(if (onClick != null) Modifier.pressable(onClick) else Modifier)
            .padding(horizontal = Sp.x8, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (showDot) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(fg))
        }
        Text(label, color = fg, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

// ---------------------------------------------------------------- Tab 0: 概览

@Composable
private fun UhdOverviewTab(
    scroll: androidx.compose.foundation.ScrollState,
    bottomPad: androidx.compose.ui.unit.Dp,
    traffic: JsonObject?,
    sub: JsonObject?,
    danmuSynced: Boolean,
    lines: List<UhdLineRow>,
    linesLoaded: Boolean,
    onSyncDanmu: () -> Unit,
    onSyncLines: () -> Unit,
    onSelectLine: (UhdLineRow) -> Unit,
    onJumpSpeedTest: () -> Unit,
) {
    val c = Lp.colors
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x8, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(Sp.x16),
    ) {
        // 流量与套餐汇总大卡
        UhdGlassCard(padding = PaddingValues(Sp.x20)) {
            val planName = sub?.get("plan").obj()?.str("name")?.takeIf { it.isNotBlank() } ?: "UHD 订阅"
            val isTrial = sub?.bool("is_trial") == true
            val allowDl = sub?.bool("allow_download") == true
            val expires = shortIsoDate(sub?.str("expires_at")).ifBlank { "—" }
            val renewDay = sub?.long("renew_day") ?: 0L
            val autoRenew = sub?.bool("auto_renew") == true

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                ) {
                    UhdBrandIcon(size = 28.dp)
                    Column {
                        Text(planName, color = c.fg, style = LpType.section, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val updated = shortIsoDateTime(traffic?.str("updated_at"))
                        if (updated.isNotBlank()) {
                            Dim3("更新于 $updated")
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Sp.x6)) {
                    if (isTrial) UhdStatusPill("体验", c.gold, c.goldDim)
                    if (sub != null) {
                        UhdStatusPill(
                            label = if (allowDl) "可下载" else "仅在线",
                            fg = if (allowDl) c.ok else c.fg2,
                            bg = if (allowDl) c.okDim else c.s2,
                        )
                    }
                }
            }

            if (traffic == null) {
                Skeleton(Modifier.width(180.dp).height(34.dp), LpRadius.card)
                Skeleton(Modifier.fillMaxWidth().height(6.dp), LpRadius.pill)
            } else {
                val unl = traffic.bool("display_unlimited_traffic")
                val used = traffic.long("used_bytes") ?: 0L
                val limit = traffic.long("limit_bytes") ?: 0L
                val left = (limit - used).coerceAtLeast(0L)
                val usedRatio = if (limit > 0L) (used.toFloat() / limit.toFloat()).coerceIn(0f, 1f) else 0f
                val animRatio by animateFloatAsState(
                    targetValue = if (unl) 1f else usedRatio,
                    animationSpec = LpSpring.smooth(),
                    label = "uhdTrafficBar",
                )
                val barColor = when {
                    unl -> c.ok
                    usedRatio > 0.92f -> c.bad
                    usedRatio > 0.78f -> c.gold
                    else -> c.fg
                }

                Column(verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                        ) {
                            Text(
                                text = if (unl) "不限流量" else fmtUhdBytes(left),
                                color = c.fg,
                                style = LpType.display.copy(fontSize = 30.sp, lineHeight = 34.sp).tnum(),
                            )
                            if (!unl) {
                                Text(
                                    text = "/ ${fmtUhdBytes(limit)}",
                                    color = c.fg3,
                                    style = LpType.bodyNum,
                                    modifier = Modifier.padding(bottom = 3.dp),
                                )
                            }
                        }
                        Text(
                            text = if (unl) "已用 ${fmtUhdBytes(used)}" else "已用 ${fmtUhdBytes(used)} · ${(usedRatio * 100f).toInt()}%",
                            color = c.fg2,
                            style = LpType.metaNum,
                            modifier = Modifier.padding(bottom = 3.dp),
                        )
                    }

                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(LpRadius.pill))
                            .background(c.s3),
                    ) {
                        Box(
                            Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(animRatio.coerceIn(0f, 1f))
                                .clip(RoundedCornerShape(LpRadius.pill))
                                .background(barColor),
                        )
                    }
                }
            }

            Hairline()

            // 三项紧凑元信息：到期日 / 续费规则 / 官方弹幕源状态
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Dim3("到期日")
                    Text(expires, color = c.fg, style = LpType.metaNum.copy(fontWeight = FontWeight.SemiBold))
                }
                Column(Modifier.weight(1.2f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Dim3("周期重置")
                    val renewText = if (renewDay > 0) {
                        "每月 ${renewDay} 日 · ${if (autoRenew) "自动续费" else "手动"}"
                    } else {
                        "—"
                    }
                    Text(renewText, color = c.fg2, style = LpType.meta, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                UhdStatusPill(
                    label = if (danmuSynced) "官方弹幕源已同步" else "同步弹幕源",
                    fg = if (danmuSynced) c.ok else c.fg2,
                    bg = if (danmuSynced) c.okDim else c.s2,
                    showDot = danmuSynced,
                    onClick = onSyncDanmu,
                )
            }
        }

        // 播放线路区块
        Column(verticalArrangement = Arrangement.spacedBy(Sp.x10)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Sp.x4),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    Text("播放线路", color = c.fg, style = LpType.section)
                    if (lines.isNotEmpty()) {
                        Text(
                            "${lines.size}",
                            color = c.fg3,
                            style = LpType.metaNum,
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x12),
                ) {
                    Text(
                        "刷新",
                        color = c.fg3,
                        style = LpType.meta,
                        modifier = Modifier.pressable(onSyncLines).padding(vertical = Sp.x4),
                    )
                    Text(
                        "去测速 →",
                        color = c.fg,
                        style = LpType.meta.copy(fontWeight = FontWeight.SemiBold),
                        modifier = Modifier.pressable(onJumpSpeedTest).padding(vertical = Sp.x4),
                    )
                }
            }

            if (!linesLoaded) {
                repeat(3) { Skeleton(Modifier.fillMaxWidth().height(56.dp), LpRadius.card) }
            } else if (lines.isEmpty()) {
                UhdGlassCard {
                    Dim2("暂无可用播放线路，点击右上角刷新重试。")
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
                    lines.forEach { line ->
                        val shape = RoundedCornerShape(LpRadius.card)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .lpGlass(shape = shape, alpha = if (line.active) 0.90f else 0.72f, border = true)
                                .then(
                                    if (line.active) Modifier.border(1.dp, c.fg.copy(alpha = 0.28f), shape) else Modifier
                                )
                                .pressable({ onSelectLine(line) })
                                .padding(horizontal = Sp.x16, vertical = Sp.x12),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                            ) {
                                Box(
                                    Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(if (line.active) c.ok else c.s3),
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        line.name,
                                        color = c.fg,
                                        fontSize = 14.sp,
                                        fontWeight = if (line.active) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (line.description.isNotBlank()) {
                                        Dim3(line.description, maxLines = 1)
                                    }
                                }
                            }
                            if (line.active) {
                                UhdStatusPill("当前", c.ok, c.okDim, showDot = true)
                            } else {
                                Text("切换", color = c.fg3, style = LpType.meta)
                            }
                        }
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Tab 1: 媒体库

@Composable
private fun UhdLibraryTab(
    scroll: androidx.compose.foundation.ScrollState,
    bottomPad: androidx.compose.ui.unit.Dp,
    libraryMode: String,
    libraryItems: List<UhdLibEntry>,
    libraryLoaded: Boolean,
    libraryDirty: Boolean,
    onSwitchHall: (String) -> Unit,
    onShowAll: () -> Unit,
    onReset: () -> Unit,
    onSave: () -> Unit,
    onToggleItem: (Int) -> Unit,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
) {
    val c = Lp.colors
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x8, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(Sp.x16),
    ) {
        // 馆模式并排双卡
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            UhdHallCard(
                title = "普通馆",
                subtitle = "综合影音全库",
                active = libraryMode != "anime",
                modifier = Modifier.weight(1f),
                onClick = { onSwitchHall("normal") },
            )
            UhdHallCard(
                title = "动漫馆",
                subtitle = "番剧与动画电影",
                active = libraryMode == "anime",
                modifier = Modifier.weight(1f),
                onClick = { onSwitchHall("anime") },
            )
        }

        // 个人合集显隐与排序列表
        UhdGlassCard {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                ) {
                    Text("个人合集编排", color = c.fg, style = LpType.section)
                    Text("${libraryItems.size}", color = c.fg3, style = LpType.metaNum)
                    if (libraryDirty) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(c.gold))
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    Text(
                        "全显",
                        color = c.fg2,
                        style = LpType.meta,
                        modifier = Modifier.pressable(onShowAll).padding(horizontal = Sp.x4, vertical = Sp.x4),
                    )
                    Text(
                        "重置",
                        color = c.fg2,
                        style = LpType.meta,
                        modifier = Modifier.pressable(onReset).padding(horizontal = Sp.x4, vertical = Sp.x4),
                    )
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(LpRadius.pill))
                            .background(if (libraryDirty) c.primaryBg else c.s2)
                            .pressable(onSave)
                            .padding(horizontal = Sp.x12, vertical = 5.dp),
                    ) {
                        Text(
                            "保存",
                            color = if (libraryDirty) c.primaryFg else c.fg,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            if (!libraryLoaded) {
                repeat(4) { Skeleton(Modifier.fillMaxWidth().height(48.dp), LpRadius.card) }
            } else if (libraryItems.isEmpty()) {
                Dim2("当前馆暂无可编排的合集。")
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
                    libraryItems.forEachIndexed { idx, entry ->
                        val shape = RoundedCornerShape(LpRadius.card)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(if (entry.visible) c.s2.copy(alpha = 0.72f) else c.s1.copy(alpha = 0.45f))
                                .border(Dim.hairline, if (entry.visible) c.line2 else c.line, shape)
                                .padding(horizontal = Sp.x12, vertical = Sp.x10),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                Modifier.weight(1f),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                            ) {
                                Text(
                                    "${idx + 1}",
                                    color = c.fg3,
                                    style = LpType.metaNum.copy(fontWeight = FontWeight.SemiBold),
                                    modifier = Modifier.width(20.dp),
                                )
                                Text(
                                    entry.name,
                                    color = if (entry.visible) c.fg else c.fg3,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                LpTag(if (entry.mediaType == "tv") "剧集" else "电影")
                            }
                            Spacer(Modifier.width(Sp.x8))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Sp.x4),
                            ) {
                                UhdStatusPill(
                                    label = if (entry.visible) "显示" else "隐藏",
                                    fg = if (entry.visible) c.primaryFg else c.fg3,
                                    bg = if (entry.visible) c.primaryBg else c.s1,
                                    onClick = { onToggleItem(idx) },
                                )
                                UhdOrderButton("↑", enabled = idx > 0) { onMoveUp(idx) }
                                UhdOrderButton("↓", enabled = idx + 1 < libraryItems.size) { onMoveDown(idx) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UhdHallCard(
    title: String,
    subtitle: String,
    active: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    val shape = RoundedCornerShape(LpRadius.panel)
    Column(
        modifier
            .lpGlass(shape = shape, alpha = if (active) 0.92f else 0.70f, border = true)
            .then(
                if (active) Modifier.border(1.25.dp, c.fg.copy(alpha = 0.72f), shape) else Modifier
            )
            .pressable(onClick)
            .padding(horizontal = Sp.x16, vertical = Sp.x16),
        verticalArrangement = Arrangement.spacedBy(Sp.x6),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(title, color = c.fg, style = LpType.section, fontWeight = FontWeight.Bold)
            if (active) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(c.ok))
            }
        }
        Dim3(subtitle)
    }
}

@Composable
private fun UhdOrderButton(
    symbol: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val c = Lp.colors
    Box(
        Modifier
            .size(30.dp)
            .clip(RoundedCornerShape(LpRadius.tag))
            .background(if (enabled) c.s3 else c.s1.copy(alpha = 0.5f))
            .graphicsLayer { alpha = if (enabled) 1f else 0.35f }
            .pressable(onClick, enabled = enabled),
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, color = c.fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

// ---------------------------------------------------------------- Tab 2: 线路测速

@Composable
private fun UhdSpeedTestTab(
    scroll: androidx.compose.foundation.ScrollState,
    bottomPad: androidx.compose.ui.unit.Dp,
    netInfoText: String,
    sizeMiB: Int,
    running: Boolean,
    targetName: String,
    progress: Float,
    gaugeRatio: Float,
    mbpsText: String,
    mbsText: String,
    liveText: String,
    avgText: String,
    peakText: String,
    metaText: String,
    lines: List<UhdLineRow>,
    onPickSize: (Int) -> Unit,
    onRunTest: (UhdLineRow) -> Unit,
    onSelectLine: (UhdLineRow) -> Unit,
) {
    val c = Lp.colors
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x8, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(Sp.x16),
    ) {
        // 顶部状态条：出口网络信息 + 16M / 32M / 64M 选择
        Row(
            Modifier
                .fillMaxWidth()
                .lpGlass(shape = RoundedCornerShape(LpRadius.card), alpha = 0.80f, border = true)
                .padding(horizontal = Sp.x12, vertical = Sp.x10),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Dim3("出口网络")
                Text(
                    netInfoText,
                    color = c.fg,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(Sp.x8))
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.x6)) {
                listOf(16, 32, 64).forEach { sz ->
                    val on = sizeMiB == sz
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(LpRadius.pill))
                            .background(if (on) c.primaryBg else c.s2)
                            .pressable({ onPickSize(sz) }, enabled = !running)
                            .padding(horizontal = Sp.x10, vertical = 5.dp),
                    ) {
                        Text(
                            "${sz}M",
                            color = if (on) c.primaryFg else c.fg2,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            style = LpType.metaNum,
                        )
                    }
                }
            }
        }

        // 居中精密弧形测速仪表盘
        UhdSpeedGaugeCard(
            targetName = targetName,
            running = running,
            progress = progress,
            gaugeRatio = gaugeRatio,
            mbpsText = mbpsText,
            mbsText = mbsText,
            liveText = liveText,
            avgText = avgText,
            peakText = peakText,
            metaText = metaText,
        )

        // 线路测速列表
        Column(verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
            Text("选择线路测速", color = c.fg, style = LpType.section, modifier = Modifier.padding(horizontal = Sp.x4))
            if (lines.isEmpty()) {
                UhdGlassCard { Dim2("暂无可用线路") }
            } else {
                lines.forEach { line ->
                    val shape = RoundedCornerShape(LpRadius.card)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .lpGlass(shape = shape, alpha = if (line.testing || line.active) 0.90f else 0.72f, border = true)
                            .then(
                                when {
                                    line.testing -> Modifier.border(1.dp, c.ok.copy(alpha = 0.55f), shape)
                                    line.active -> Modifier.border(1.dp, c.fg.copy(alpha = 0.25f), shape)
                                    else -> Modifier
                                }
                            )
                            .pressable({ onSelectLine(line) }, enabled = !running)
                            .padding(horizontal = Sp.x16, vertical = Sp.x12),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                            ) {
                                Text(line.name, color = c.fg, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (line.active) UhdStatusPill("当前", c.ok, c.okDim, showDot = true)
                            }
                            if (line.description.isNotBlank()) {
                                Dim3(line.description, maxLines = 1)
                            }
                        }
                        Spacer(Modifier.width(Sp.x8))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                        ) {
                            if (line.resultText.isNotBlank()) {
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(LpRadius.pill))
                                        .background(c.s2)
                                        .padding(horizontal = Sp.x8, vertical = 4.dp),
                                ) {
                                    Text(
                                        line.resultText,
                                        color = if (line.resultText == "失败") c.bad else c.fg2,
                                        style = LpType.metaNum.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
                                    )
                                }
                            }
                            Box(
                                Modifier
                                    .clip(RoundedCornerShape(LpRadius.pill))
                                    .background(if (!running) c.primaryBg else c.s2)
                                    .graphicsLayer { alpha = if (!running || line.testing) 1f else 0.45f }
                                    .pressable({ onRunTest(line) }, enabled = !running)
                                    .padding(horizontal = Sp.x12, vertical = 6.dp),
                            ) {
                                Text(
                                    if (line.testing) "测速中" else "测速",
                                    color = if (!running) c.primaryFg else c.fg2,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UhdSpeedGaugeCard(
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
) {
    val c = Lp.colors
    val motionScale = LocalMotionScale.current
    val dispRatio by animateFloatAsState(
        targetValue = gaugeRatio.coerceIn(0f, 1f),
        animationSpec = if (motionScale <= 0f) tween(0) else tween(220, easing = LpEasing.standardDecelerate),
        label = "uhdMobileGaugeRatio",
    )
    val dialAccent = when {
        dispRatio >= 0.4f -> if (c.isDark) Color(0xFF34D399) else Color(0xFF059669)
        dispRatio >= 0.16f -> if (c.isDark) Color(0xFF38BDF8) else Color(0xFF0284C7)
        else -> if (c.isDark) Color(0xFFA1A1AA) else Color(0xFF64748B)
    }

    UhdGlassCard(padding = PaddingValues(Sp.x20)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                targetName.ifBlank { "实时速率仪表" },
                color = c.fg,
                style = LpType.section,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            val statusLabel = when {
                running -> "测速中"
                avgText != "—" -> "已完成"
                else -> "就绪"
            }
            UhdStatusPill(
                label = statusLabel,
                fg = when {
                    running -> c.gold
                    avgText != "—" -> c.ok
                    else -> c.fg3
                },
                bg = when {
                    running -> c.goldDim
                    avgText != "—" -> c.okDim
                    else -> c.s2
                },
                showDot = running || avgText != "—",
            )
        }

        // 精密弧形仪表盘 Canvas
        Box(
            Modifier.fillMaxWidth().height(210.dp),
            contentAlignment = Alignment.Center,
        ) {
            val scaleLabels = remember { listOf("0", "50", "100", "250", "500", "1G") }
            val trackColor = if (c.isDark) c.line2 else c.s3
            val tickColor = if (c.isDark) c.line else c.line2
            val glowMidAlpha = if (c.isDark) 0.24f else 0.14f
            val glowEdgeAlpha = if (c.isDark) 0.08f else 0.04f
            Canvas(Modifier.size(260.dp, 200.dp)) {
                val cx = size.width / 2f
                val cy = size.height * 0.62f
                val r = size.height * 0.46f
                val topLeft = Offset(cx - r, cy - r)
                val arcSize = Size(r * 2f, r * 2f)

                // 底轨（150° 扫 240°）
                drawArc(
                    color = trackColor,
                    startAngle = 150f,
                    sweepAngle = 240f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round),
                )

                // 柔光外弧 + 实时主弧
                if (dispRatio > 0.004f) {
                    val sweep = 240f * dispRatio
                    drawArc(
                        brush = Brush.sweepGradient(
                            colors = listOf(
                                dialAccent.copy(alpha = glowEdgeAlpha),
                                dialAccent.copy(alpha = glowMidAlpha),
                                dialAccent.copy(alpha = glowEdgeAlpha),
                            ),
                            center = Offset(cx, cy),
                        ),
                        startAngle = 150f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = 14.dp.toPx(), cap = StrokeCap.Round),
                    )
                    drawArc(
                        color = dialAccent,
                        startAngle = 150f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Round),
                    )
                }

                // 31 格精密放射刻度线
                for (i in 0..30) {
                    val isMajor = i % 6 == 0
                    val isLit = dispRatio > 0.004f && (i / 30f) <= dispRatio + 0.005f
                    val rad = (150.0 + 8.0 * i) * PI / 180.0
                    val rIn = r * (if (isMajor) 0.77f else 0.84f)
                    val rOut = r * 0.91f
                    drawLine(
                        color = if (isLit) dialAccent else if (isMajor) trackColor else tickColor,
                        start = Offset(cx + (rIn * cos(rad)).toFloat(), cy + (rIn * sin(rad)).toFloat()),
                        end = Offset(cx + (rOut * cos(rad)).toFloat(), cy + (rOut * sin(rad)).toFloat()),
                        strokeWidth = (if (isMajor) 2.dp else 1.2.dp).toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                // 精密指针
                val pointerDeg = 150.0 + 240.0 * dispRatio
                val pRad = pointerDeg * PI / 180.0
                val pIn = r * 0.62f
                val pOut = r * 0.78f
                drawLine(
                    color = if (dispRatio > 0.004f) dialAccent else c.fg3,
                    start = Offset(cx + (pIn * cos(pRad)).toFloat(), cy + (pIn * sin(pRad)).toFloat()),
                    end = Offset(cx + (pOut * cos(pRad)).toFloat(), cy + (pOut * sin(pRad)).toFloat()),
                    strokeWidth = 2.5.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }

            // 非线性刻度标签 0 / 50 / 100 / 250 / 500 / 1G
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .padding(horizontal = Sp.x8, vertical = Sp.x2),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                scaleLabels.forEachIndexed { i, lbl ->
                    val lit = dispRatio >= i * 0.2f - 0.01f && dispRatio > 0.01f
                    Text(
                        lbl,
                        color = if (lit) c.fg2 else c.fg3.copy(alpha = 0.72f),
                        style = LpType.metaNum.copy(fontSize = 10.sp),
                    )
                }
            }

            // 中央大字实时 Mbps 读数
            Column(
                Modifier.padding(top = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = mbpsText,
                    color = c.fg,
                    style = LpType.display.copy(fontSize = 38.sp, lineHeight = 42.sp).tnum(),
                    textAlign = TextAlign.Center,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                ) {
                    Text("Mbps", color = c.fg3, style = LpType.meta.copy(fontWeight = FontWeight.SemiBold))
                    if (mbsText.isNotBlank()) {
                        Text(mbsText, color = c.fg2, style = LpType.metaNum)
                    }
                }
            }
        }

        // 流式进度条
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Sp.x6),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(LpRadius.pill))
                    .background(c.s3),
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .background(dialAccent),
                )
            }
            Dim3(liveText.ifBlank { if (targetName.isBlank()) "点击下方任意线路开始测速" else "就绪" })
        }

        Hairline()

        // 三列遥测指标：平均 / 峰值 / 耗时
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            UhdMetricCell("平均", avgText, Modifier.weight(1f))
            Box(Modifier.size(Dim.hairline, 26.dp).background(c.line))
            UhdMetricCell("峰值", peakText, Modifier.weight(1f))
            Box(Modifier.size(Dim.hairline, 26.dp).background(c.line))
            UhdMetricCell("耗时", metaText, Modifier.weight(1f))
        }
    }
}

@Composable
private fun UhdMetricCell(label: String, value: String, modifier: Modifier = Modifier) {
    val c = Lp.colors
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Dim3(label)
        Text(value, color = c.fg, style = LpType.bodyNum.copy(fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold), maxLines = 1)
    }
}

// ---------------------------------------------------------------- Tab 3: 同看 (Watch Party)

@Composable
private fun UhdWatchPartyTab(
    scroll: androidx.compose.foundation.ScrollState,
    bottomPad: androidx.compose.ui.unit.Dp,
    snap: JsonObject?,
    joinCode: String,
    joining: Boolean,
    onJoinCodeChange: (String) -> Unit,
    onJoin: () -> Unit,
    onCopyInvite: (String) -> Unit,
    onEnterPlayer: (itemId: String, title: String, assetId: String, posMs: Long, isHost: Boolean, phase: String, rev: Long) -> Unit,
    onToggleLock: (Boolean) -> Unit,
    onLeave: () -> Unit,
    onClose: () -> Unit,
    onTransferHost: (String) -> Unit,
    onKick: (String) -> Unit,
) {
    val c = Lp.colors
    val roomId = snap.str("id").orEmpty()
    val inRoom = roomId.isNotBlank() && snap?.bool("connected") == true

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(start = Sp.x16, end = Sp.x16, top = Sp.x8, bottom = bottomPad),
        verticalArrangement = Arrangement.spacedBy(Sp.x16),
    ) {
        if (!inRoom) {
            UhdGlassCard(padding = PaddingValues(Sp.x20)) {
                Text("加入同看房间", color = c.fg, style = LpType.section)
                Dim2("输入好友分享的 8 位邀请码（保留前导 0），加入后即可实时同步进度与倍速。")
                LpField(
                    value = joinCode,
                    onChange = onJoinCodeChange,
                    placeholder = "例如 01234567",
                    label = "邀请码",
                )
                PrimaryButton(
                    text = "加入房间",
                    onClick = onJoin,
                    enabled = joinCode.isNotBlank(),
                    loading = joining,
                    m = Modifier.fillMaxWidth(),
                )
            }

            UhdGlassCard(padding = PaddingValues(Sp.x16)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                ) {
                    Icon(LpIcons.info, null, Modifier.size(18.dp), tint = c.fg2)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("如何发起同看？", color = c.fg, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        Dim3("在任意电影或剧集详情页点击「同看」，即可创建房间并生成邀请码。", maxLines = 2)
                    }
                }
            }
        } else {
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
            val members = snap?.get("members").arr().mapNotNull { it.obj() }.map { m ->
                val uid = m.str("user_id").orEmpty()
                UhdWpMember(
                    userId = uid,
                    name = m.str("name").orEmpty().ifBlank { "成员" },
                    isHost = hostId.isNotBlank() && uid == hostId,
                    online = m.bool("online"),
                    status = wpMemberStatusLabel(m.str("status").orEmpty()),
                )
            }

            val phaseColor = when (phase) {
                "playing" -> c.ok
                "buffering", "preparing", "aligning", "loading", "waiting" -> c.gold
                "paused" -> c.fg2
                else -> c.fg2
            }
            val phaseBg = when (phase) {
                "playing" -> c.okDim
                "buffering", "preparing", "aligning", "loading", "waiting" -> c.goldDim
                else -> c.s2
            }

            // 房间状态卡
            UhdGlassCard(padding = PaddingValues(Sp.x20)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    UhdStatusPill(
                        label = if (isHost) "房主" else "成员",
                        fg = if (isHost) c.primaryFg else c.fg2,
                        bg = if (isHost) c.primaryBg else c.s2,
                    )
                    UhdStatusPill(
                        label = wpPhaseLabel(phase),
                        fg = phaseColor,
                        bg = phaseBg,
                        showDot = true,
                    )
                    if (locked) {
                        UhdStatusPill("已锁定", c.gold, c.goldDim)
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(Sp.x4)) {
                    Text(mediaTitle, color = c.fg, style = LpType.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (media != null) {
                        val secs = (posMs / 1000L).coerceAtLeast(0L)
                        val typeLabel = if (mediaType == "episode") "剧集分集" else "电影"
                        Text(
                            "$typeLabel · %02d:%02d · %.2fx".format(secs / 60, secs % 60, rate),
                            color = c.fg2,
                            style = LpType.metaNum,
                        )
                    }
                    if (endReason.isNotBlank()) {
                        Text(endReason, color = c.gold, style = LpType.meta)
                    }
                }

                // 一键复制邀请码条
                val displayCode = invite.ifBlank { roomId }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(c.s1.copy(alpha = 0.85f))
                        .border(Dim.hairline, c.line2, RoundedCornerShape(LpRadius.card))
                        .padding(start = Sp.x16, end = Sp.x10, top = Sp.x10, bottom = Sp.x10),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Dim3("邀请码")
                        Text(
                            displayCode,
                            color = c.fg,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 2.sp,
                            style = LpType.bodyNum,
                        )
                    }
                    LpPill(
                        text = "复制邀请码",
                        selected = false,
                        onClick = { onCopyInvite(displayCode) },
                    )
                }
            }

            // 成员列表
            UhdGlassCard {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("成员", color = c.fg, style = LpType.section)
                    Text("${members.size} 人", color = c.fg3, style = LpType.metaNum)
                }
                if (members.isEmpty()) {
                    Dim3("暂无成员")
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(Sp.x8)) {
                        members.forEach { member ->
                            var menuOpen by remember(member.userId) { mutableStateOf(false) }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(LpRadius.card))
                                    .background(c.s1.copy(alpha = 0.72f))
                                    .border(Dim.hairline, c.line, RoundedCornerShape(LpRadius.card))
                                    .padding(horizontal = Sp.x12, vertical = Sp.x10),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                                ) {
                                    Box(Modifier.size(34.dp)) {
                                        Box(
                                            Modifier
                                                .fillMaxSize()
                                                .clip(CircleShape)
                                                .background(c.s3),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                member.name.take(1).uppercase(),
                                                color = c.fg,
                                                fontSize = 13.sp,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                        }
                                        Box(
                                            Modifier
                                                .size(9.dp)
                                                .align(Alignment.BottomEnd)
                                                .clip(CircleShape)
                                                .background(c.bg)
                                                .padding(1.5.dp)
                                                .clip(CircleShape)
                                                .background(if (member.online) c.ok else c.fg3),
                                        )
                                    }
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                                        ) {
                                            Text(
                                                member.name,
                                                color = c.fg,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (member.isHost) {
                                                LpTag("房主", gold = true)
                                            }
                                        }
                                        Dim3(if (member.online) member.status else "离线")
                                    }
                                }

                                if (isHost && !member.isHost) {
                                    Box {
                                        LpIconButton(LpIcons.more, "成员操作", size = 18) {
                                            menuOpen = true
                                        }
                                        LpMenu(
                                            open = menuOpen,
                                            onDismiss = { menuOpen = false },
                                            alignment = Alignment.TopEnd,
                                        ) {
                                            LpMenuItem(
                                                label = "移交房主",
                                                sub = "将同步控制权转给 TA",
                                                onClick = {
                                                    menuOpen = false
                                                    onTransferHost(member.userId)
                                                },
                                            )
                                            LpMenuItem(
                                                label = "踢出成员",
                                                danger = true,
                                                onClick = {
                                                    menuOpen = false
                                                    onKick(member.userId)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 底部操作按钮组
            Column(verticalArrangement = Arrangement.spacedBy(Sp.x10)) {
                PrimaryButton(
                    text = "进入播放器",
                    icon = LpIcons.play,
                    enabled = mediaItemId.isNotBlank(),
                    onClick = { onEnterPlayer(mediaItemId, mediaTitle, mediaAssetId, posMs, isHost, phase, rev) },
                    m = Modifier.fillMaxWidth(),
                )
                LpButton(
                    text = "退出房间",
                    kind = BtnKind.Secondary,
                    onClick = onLeave,
                    m = Modifier.fillMaxWidth(),
                )
                if (isHost) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                    ) {
                        LpButton(
                            text = if (locked) "解锁房间" else "锁定房间",
                            icon = if (locked) LpIcons.unlock else LpIcons.lock,
                            kind = BtnKind.Secondary,
                            onClick = { onToggleLock(!locked) },
                            m = Modifier.weight(1f),
                        )
                        LpButton(
                            text = "解散房间",
                            kind = BtnKind.Danger,
                            onClick = onClose,
                            m = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}
