package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.arr
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim2
import xyz.linplayer.app.ui.components.Dim3
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpDialog
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.components.pressable
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpRadius
import xyz.linplayer.app.ui.theme.Sp

// ---------------------------------------------------------------- 同步与内容（Trakt / Bangumi + 跨服同步 + WebDAV 云同步 + 已屏蔽）

private val WRITEBACK_RANGE_LABELS = listOf("全部服务器", "最早观看", "最近观看")

private fun writebackRangeLabel(code: String): String = when (code) {
    "first" -> "最早观看"
    "latest" -> "最近观看"
    else -> "全部服务器"
}

private fun writebackRangeCode(label: String): String = when (label) {
    "最早观看" -> "first"
    "最近观看" -> "latest"
    else -> "all"
}


@Composable
internal fun SyncAndContentPanel() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var trakt by remember { mutableStateOf<JsonObject?>(null) }
    var ducklog by remember { mutableStateOf<JsonObject?>(null) }
    var bangumi by remember { mutableStateOf<JsonObject?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var reload by remember { mutableStateOf(0) }
    var device by remember { mutableStateOf<JsonObject?>(null) }
    var duckDevice by remember { mutableStateOf<JsonObject?>(null) }
    var showDuckMigrateDialog by remember { mutableStateOf(false) }
    var duckMigrating by remember { mutableStateOf(false) }
    var duckMigrateResult by remember { mutableStateOf<String?>(null) }
    var bgmUrl by remember { mutableStateOf("") }
    var bgmToken by remember { mutableStateOf("") }

    // 跨服续播与跨服进度回传
    var crossResume by remember { mutableStateOf(false) }
    var crossResumeLoaded by remember { mutableStateOf(false) }
    var wbEnabled by remember { mutableStateOf(false) }
    var wbRange by remember { mutableStateOf("all") }
    var wbProgress by remember { mutableStateOf(true) }
    var wbPrefsLoaded by remember { mutableStateOf(false) }
    var wbStatus by remember { mutableStateOf<JsonObject?>(null) }
    var pickWbRange by remember { mutableStateOf(false) }
    var showWbQueue by remember { mutableStateOf(false) }

    var blockedItems by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var blockedLoaded by remember { mutableStateOf(false) }
    var blockedReload by remember { mutableStateOf(0) }

    suspend fun refreshWritebackStatus() {
        wbStatus = runCatching { app.call("emby.writebackStatus") }.getOrNull().obj()
    }

    LaunchedEffect(reload) {
        loaded = false
        coroutineScope {
            val tDef = async { runCatching { app.call("sync.traktAccount") }.getOrNull().obj() }
            val dDef = async { runCatching { app.call("sync.ducklogAccount") }.getOrNull().obj() }
            val bDef = async { runCatching { app.call("sync.bangumiAccount") }.getOrNull().obj() }
            val uDef = async {
                runCatching { app.call("sync.bangumiAuthorizeUrl") }.getOrNull().let {
                    (it as? JsonPrimitive)?.content ?: it.obj().str("url")
                } ?: ""
            }
            trakt = tDef.await()
            ducklog = dDef.await()
            bangumi = bDef.await()
            bgmUrl = uDef.await()
        }
        loaded = true
    }

    LaunchedEffect(Unit) {
        launch {
            val raw = runCatching { app.call("account.getCrossServerResume") }.getOrNull()
            crossResume = (raw as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
            crossResumeLoaded = true
        }
        launch {
            val o = runCatching { app.call("prefs.getWritebackSettings") }.getOrNull().obj()
            wbEnabled = o?.bool("enabled") ?: false
            wbRange = o.str("range")?.takeIf { it in listOf("all", "first", "latest") } ?: "all"
            wbProgress = if (o != null && o.containsKey("include_progress")) o.bool("include_progress") else true
            wbPrefsLoaded = true
        }
        launch { refreshWritebackStatus() }
    }

    LaunchedEffect(blockedReload) {
        blockedItems = runCatching { app.call("emby.blockedList") }.getOrNull().arr().mapNotNull {
            val o = it.obj() ?: return@mapNotNull null
            (o.str("id") ?: return@mapNotNull null) to (o.str("name") ?: "(没有名字)")
        }
        blockedLoaded = true
    }

    fun pushWritebackPrefs(newEnabled: Boolean, newRange: String, newProgress: Boolean) {
        if (!wbPrefsLoaded) return
        val old = Triple(wbEnabled, wbRange, wbProgress)
        wbEnabled = newEnabled
        wbRange = newRange
        wbProgress = newProgress
        scope.launch {
            val body = JsonObject(
                mapOf(
                    "enabled" to JsonPrimitive(newEnabled),
                    "range" to JsonPrimitive(newRange),
                    "include_progress" to JsonPrimitive(newProgress),
                )
            )
            runCatching {
                app.call("prefs.setWritebackSettings", JsonObject(mapOf("settings" to body)))
            }.onSuccess {
                refreshWritebackStatus()
            }.onFailure {
                wbEnabled = old.first
                wbRange = old.second
                wbProgress = old.third
                app.report(it)
            }
        }
    }

    LaunchedEffect(device) {
        val d = device ?: return@LaunchedEffect
        var interval = ((d.long("interval") ?: 5L).coerceIn(2L, 30L)) * 1000L
        val expiresSec = (d.long("expires_in") ?: 600L).coerceIn(60L, 600L)
        val deadlineMs = System.currentTimeMillis() + expiresSec * 1000L
        var consecutiveErrors = 0
        while (true) {
            if (System.currentTimeMillis() >= deadlineMs) {
                device = null
                app.toast("设备码已过期，请重新点击连接 Trakt", ToastKind.Error)
                return@LaunchedEffect
            }
            delay(interval)
            val res = runCatching {
                app.call("sync.traktPoll", args("device_code" to (d.str("device_code") ?: "")))
            }
            val r = res.getOrNull().obj()
            if (res.isFailure || r == null) {
                consecutiveErrors++
                if (consecutiveErrors >= 3) {
                    device = null
                    app.toast("网络不稳定，Trakt 授权轮询已中断，请重试", ToastKind.Error)
                    return@LaunchedEffect
                }
                continue
            }
            consecutiveErrors = 0
            when (r.str("state")) {
                "pending" -> Unit
                "slowDown" -> interval = (interval + 5_000L).coerceAtMost(30_000L)
                "authorized" -> {
                    device = null
                    reload++
                    app.toast("Trakt 已连接", ToastKind.Ok)
                    return@LaunchedEffect
                }
                "expired" -> {
                    device = null
                    app.toast("设备码已过期，请重新点击连接", ToastKind.Error)
                    return@LaunchedEffect
                }
                "denied" -> {
                    device = null
                    app.toast("授权请求已被拒绝", ToastKind.Error)
                    return@LaunchedEffect
                }
                else -> {
                    val detail = r.str("error").orEmpty()
                    device = null
                    app.toast(
                        if (detail.isNotEmpty()) "Trakt 连接失败：$detail" else "Trakt 连接失败",
                        ToastKind.Error,
                    )
                    return@LaunchedEffect
                }
            }
        }
    }

    LaunchedEffect(duckDevice) {
        val d = duckDevice ?: return@LaunchedEffect
        var interval = ((d.long("interval") ?: 5L).coerceIn(2L, 30L)) * 1000L
        val expiresSec = (d.long("expires_in") ?: 600L).coerceIn(60L, 600L)
        val deadlineMs = System.currentTimeMillis() + expiresSec * 1000L
        var consecutiveErrors = 0
        while (true) {
            if (System.currentTimeMillis() >= deadlineMs) {
                duckDevice = null
                app.toast("设备码已过期，请重新点击连接 Ducklog", ToastKind.Error)
                return@LaunchedEffect
            }
            delay(interval)
            val res = runCatching {
                app.call("sync.ducklogPoll", args("device_code" to (d.str("device_code") ?: "")))
            }
            val r = res.getOrNull().obj()
            if (res.isFailure || r == null) {
                consecutiveErrors++
                if (consecutiveErrors >= 3) {
                    duckDevice = null
                    app.toast("网络不稳定，Ducklog 授权轮询已中断，请重试", ToastKind.Error)
                    return@LaunchedEffect
                }
                continue
            }
            consecutiveErrors = 0
            when (r.str("state")) {
                "pending" -> Unit
                "slowDown" -> interval = (interval + 5_000L).coerceAtMost(30_000L)
                "authorized" -> {
                    duckDevice = null
                    reload++
                    app.toast("Ducklog 已连接", ToastKind.Ok)
                    return@LaunchedEffect
                }
                "expired" -> {
                    duckDevice = null
                    app.toast("设备码已过期，请重新点击连接 Ducklog", ToastKind.Error)
                    return@LaunchedEffect
                }
                "denied" -> {
                    duckDevice = null
                    app.toast("Ducklog 授权请求已被拒绝", ToastKind.Error)
                    return@LaunchedEffect
                }
                else -> {
                    val detail = r.str("error").orEmpty()
                    duckDevice = null
                    app.toast(
                        if (detail.isNotEmpty()) "Ducklog 连接失败：$detail" else "Ducklog 连接失败",
                        ToastKind.Error,
                    )
                    return@LaunchedEffect
                }
            }
        }
    }

    Column {
        GroupLabel("追剧账号同步")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            val tr = trakt
            val trConnected = tr != null && tr.bool("connected")
            if (!loaded) {
                SettingsRow("Trakt", value = "查询中…", arrow = false)
            } else if (trConnected) {
                val trNeedsReauth = tr.bool("needs_reauth")
                SettingsRow(
                    label = "Trakt",
                    value = tr.str("username") ?: "已连接",
                    sub = if (trNeedsReauth) "授权已过期，建议断开后重新连接" else null,
                    valueColor = if (trNeedsReauth) Lp.colors.warn else null,
                    arrow = false,
                )
                InsetHairline()
                SettingsRow("断开 Trakt", arrow = false, danger = true) {
                    scope.launch {
                        runCatching { app.call("sync.traktLogout") }
                            .onSuccess { reload++ }.onFailure { app.report(it) }
                    }
                }
            } else {
                SettingsRow("连接 Trakt", sub = "获取设备码并在浏览器授权", arrow = true) {
                    scope.launch {
                        runCatching { app.call("sync.traktDeviceCode") }
                            .onSuccess { device = it.obj() }.onFailure { app.report(it) }
                    }
                }
                device?.let { d ->
                    val verifyUrl = d.str("verification_url").orEmpty()
                    val code = d.str("user_code").orEmpty()
                    InsetHairline()
                    Column(Modifier.padding(Sp.x16)) {
                        Dim2("在浏览器中打开 $verifyUrl 并输入设备码：")
                        Spacer(Modifier.height(Sp.x6))
                        Text(
                            text = code,
                            color = Lp.colors.fg,
                            style = Lp.type.titleNum,
                        )
                        Spacer(Modifier.height(Sp.x12))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                        ) {
                            LpButton(
                                text = "复制设备码",
                                onClick = {
                                    copyToClipboard(ctx, "Trakt 设备码", code)
                                    app.toast("设备码已复制", ToastKind.Ok)
                                },
                                m = Modifier.weight(1f),
                                kind = BtnKind.Secondary,
                            )
                            PrimaryButton(
                                text = "打开授权页",
                                onClick = {
                                    copyToClipboard(ctx, "Trakt 设备码", code)
                                    if (openBrowserUrl(ctx, verifyUrl)) {
                                        app.toast("设备码已复制，请在浏览器粘贴授权", ToastKind.Ok)
                                    } else {
                                        app.toast("未找到浏览器，已复制设备码", ToastKind.Info)
                                    }
                                },
                                m = Modifier.weight(1f),
                            )
                        }
                        Spacer(Modifier.height(Sp.x8))
                        LpButton(
                            text = "取消授权",
                            onClick = { device = null },
                            m = Modifier.fillMaxWidth(),
                            kind = BtnKind.Secondary,
                        )
                    }
                }
            }
            InsetHairline()
            val dl = ducklog
            val dlConnected = dl != null && dl.bool("connected")
            if (!loaded) {
                SettingsRow("Ducklog", value = "查询中…", arrow = false)
            } else if (dlConnected) {
                val dlNeedsReauth = dl.bool("needs_reauth")
                SettingsRow(
                    label = "Ducklog",
                    value = dl.str("username") ?: "已连接",
                    sub = if (dlNeedsReauth) "授权已过期，建议断开后重新连接" else null,
                    valueColor = if (dlNeedsReauth) Lp.colors.warn else null,
                    arrow = false,
                )
                InsetHairline()
                SettingsRow("断开 Ducklog", arrow = false, danger = true) {
                    scope.launch {
                        runCatching { app.call("sync.ducklogLogout") }
                            .onSuccess { reload++ }.onFailure { app.report(it) }
                    }
                }
            } else {
                SettingsRow("连接 Ducklog", sub = "兼容 Trakt · 设备码直连授权", arrow = true) {
                    scope.launch {
                        runCatching { app.call("sync.ducklogDeviceCode") }
                            .onSuccess { duckDevice = it.obj() }.onFailure { app.report(it) }
                    }
                }
                duckDevice?.let { d ->
                    val verifyUrl = d.str("verification_url").orEmpty()
                    val code = d.str("user_code").orEmpty()
                    InsetHairline()
                    Column(Modifier.padding(Sp.x16)) {
                        Dim2("在浏览器中打开 $verifyUrl 并输入设备码：")
                        Spacer(Modifier.height(Sp.x6))
                        Text(
                            text = code,
                            color = Lp.colors.fg,
                            style = Lp.type.titleNum,
                        )
                        Spacer(Modifier.height(Sp.x12))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Sp.x10),
                        ) {
                            LpButton(
                                text = "复制设备码",
                                onClick = {
                                    copyToClipboard(ctx, "Ducklog 设备码", code)
                                    app.toast("设备码已复制", ToastKind.Ok)
                                },
                                m = Modifier.weight(1f),
                                kind = BtnKind.Secondary,
                            )
                            PrimaryButton(
                                text = "打开授权页",
                                onClick = {
                                    copyToClipboard(ctx, "Ducklog 设备码", code)
                                    if (openBrowserUrl(ctx, verifyUrl)) {
                                        app.toast("设备码已复制，请在浏览器粘贴授权", ToastKind.Ok)
                                    } else {
                                        app.toast("未找到浏览器，已复制设备码", ToastKind.Info)
                                    }
                                },
                                m = Modifier.weight(1f),
                            )
                        }
                        Spacer(Modifier.height(Sp.x8))
                        LpButton(
                            text = "取消授权",
                            onClick = { duckDevice = null },
                            m = Modifier.fillMaxWidth(),
                            kind = BtnKind.Secondary,
                        )
                    }
                }
            }
            if (loaded && dlConnected) {
                InsetHairline()
                SettingsRow(
                    label = "从 Trakt 一键迁移到 Ducklog",
                    sub = if (!trConnected) {
                        "请先在上方连接 Trakt 账号，连接后可一键迁移观看历史、待看与收藏"
                    } else {
                        duckMigrateResult ?: "将 Trakt 观看历史、待看列表与收藏迁移至 Ducklog"
                    },
                    value = if (duckMigrating) "迁移中…" else if (!trConnected) "需先连 Trakt" else null,
                    arrow = !duckMigrating,
                ) {
                    if (!trConnected) {
                        app.toast("请先在上方连接 Trakt 账号", ToastKind.Info)
                    } else if (!duckMigrating) {
                        showDuckMigrateDialog = true
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x10))
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            val bg = bangumi
            val bgConnected = bg != null && bg.bool("connected")
            if (!loaded) {
                SettingsRow("Bangumi", value = "查询中…", arrow = false)
            } else if (bgConnected) {
                val bgNeedsReauth = bg.bool("needs_reauth")
                SettingsRow(
                    label = "Bangumi",
                    value = bg.str("username") ?: "已连接",
                    sub = if (bgNeedsReauth) "授权已过期，建议断开后重新连接" else null,
                    valueColor = if (bgNeedsReauth) Lp.colors.warn else null,
                    arrow = false,
                )
                InsetHairline()
                SettingsRow("断开 Bangumi", arrow = false, danger = true) {
                    scope.launch {
                        runCatching { app.call("sync.bangumiLogout") }
                            .onSuccess { reload++ }.onFailure { app.report(it) }
                    }
                }
            } else {
                Column(Modifier.padding(Sp.x16)) {
                    if (bgmUrl.isNotBlank()) {
                        Dim3("打开 Bangumi 授权页登录，把拿到的 Access Token 粘贴到下方。", maxLines = 3)
                        Spacer(Modifier.height(Sp.x10))
                        LpButton(
                            text = "打开 Bangumi 授权页",
                            onClick = {
                                if (!openBrowserUrl(ctx, bgmUrl)) {
                                    copyToClipboard(ctx, "Bangumi 授权链接", bgmUrl)
                                    app.toast("未找到浏览器，授权链接已复制", ToastKind.Info)
                                }
                            },
                            m = Modifier.fillMaxWidth(),
                            kind = BtnKind.Secondary,
                        )
                        Spacer(Modifier.height(Sp.x12))
                    }
                    LpField(bgmToken, { bgmToken = it }, "Access Token")
                    Spacer(Modifier.height(Sp.x12))
                    PrimaryButton("连接 Bangumi", {
                        val tok = bgmToken.trim()
                        if (tok.isBlank()) return@PrimaryButton
                        scope.launch {
                            runCatching { app.call("sync.bangumiLoginToken", args("token" to tok)) }
                                .onSuccess {
                                    bgmToken = ""
                                    reload++
                                    app.toast("Bangumi 已连接", ToastKind.Ok)
                                }
                                .onFailure { app.report(it) }
                        }
                    }, Modifier.fillMaxWidth())
                }
            }
        }
        Dim3(
            "连接后，配合「Trakt / Bangumi 同步」插件可自动记录进度；追剧日历也共用此账号。",
            Modifier.padding(horizontal = Sp.x20, vertical = Sp.x8),
            maxLines = 3,
        )

        GroupLabel("跨服务器同步")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "跨服务器续播",
                sub = "换服播放同一部影片时参考其他服务器的本机进度（默认关闭）",
                switch = crossResume,
                onSwitch = { v ->
                    if (!crossResumeLoaded) return@SettingsRow
                    val prev = crossResume
                    crossResume = v
                    scope.launch {
                        runCatching {
                            app.call("account.setCrossServerResume", args("enabled" to v))
                        }.onFailure {
                            crossResume = prev
                            app.report(it)
                        }
                    }
                },
            )
            InsetHairline()
            SettingsRow(
                label = "跨服务器进度回传",
                sub = "停播或标记已看后，异步回传强匹配条目到其他服务器",
                switch = wbEnabled,
                onSwitch = { v -> pushWritebackPrefs(v, wbRange, wbProgress) },
            )
            if (wbEnabled) {
                InsetHairline()
                SettingsRow(
                    label = "回传范围",
                    value = writebackRangeLabel(wbRange),
                    arrow = true,
                    onClick = { pickWbRange = true },
                )
                InsetHairline()
                SettingsRow(
                    label = "同步播放进度",
                    sub = "关闭时仅回传「已看完」状态",
                    switch = wbProgress,
                    onSwitch = { v -> pushWritebackPrefs(wbEnabled, wbRange, v) },
                )
            }
            InsetHairline()
            val pending = wbStatus?.long("pending") ?: 0L
            val running = wbStatus?.long("running") ?: 0L
            val failed = wbStatus?.long("failed_recent") ?: 0L
            val succeeded = wbStatus?.long("succeeded_recent") ?: 0L
            val lastWbErr = wbStatus.str("last_error").orEmpty()
            val wbSummary = buildString {
                if (pending + running > 0L) append("待处理 ${pending + running}")
                else if (failed > 0L) append("失败 $failed")
                else if (succeeded > 0L) append("已成功 $succeeded")
                else append("空闲")
            }
            SettingsRow(
                label = "回传队列状态",
                value = wbSummary,
                valueColor = if (failed > 0L) Lp.colors.bad else null,
                sub = lastWbErr.ifEmpty { "查看任务明细、重试失败项或清理已完成记录" },
                arrow = true,
                onClick = {
                    scope.launch { refreshWritebackStatus() }
                    showWbQueue = true
                },
            )
        }

        // WebDAV 云端自动配置同步（SPEC §4 / P3-3）
        WebDavCloudSyncSection()

        GroupLabel("已屏蔽的内容")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            if (!blockedLoaded) {
                SettingsRow("读取中…", arrow = false)
            } else if (blockedItems.isEmpty()) {
                SettingsRow(
                    label = "暂未屏蔽任何内容",
                    sub = "在封面上长按可屏蔽单个条目或整个媒体库",
                    arrow = false,
                )
            } else {
                blockedItems.forEachIndexed { i, (id, name) ->
                    if (i > 0) InsetHairline()
                    SettingsRow(
                        label = name,
                        value = "解除",
                        arrow = false,
                        onClick = {
                            scope.launch {
                                runCatching {
                                    app.call(
                                        "emby.setBlocked",
                                        args("id" to id, "name" to name, "blocked" to false),
                                    )
                                }.onSuccess { blockedReload++ }.onFailure { app.report(it) }
                            }
                        },
                    )
                }
            }
        }
    }

    if (showDuckMigrateDialog) {
        var selHistory by remember { mutableStateOf(true) }
        var selWatchlist by remember { mutableStateOf(true) }
        var selFavorites by remember { mutableStateOf(false) }
        val anySelected = selHistory || selWatchlist || selFavorites
        val c = Lp.colors
        LpDialog(onDismiss = { showDuckMigrateDialog = false }, title = "确认从 Trakt 迁移到 Ducklog") {
            Column(
                Modifier.fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Sp.x12),
            ) {
                Text(
                    text = "请勾选需要迁移的项目。重复记录会自动跳过，不会删除或修改 Trakt 原数据。",
                    color = c.fg2,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 22.sp,
                )
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(c.s2)
                        .padding(Sp.x10),
                    verticalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    Row(
                        Modifier.fillMaxWidth()
                            .pressable({ selHistory = !selHistory })
                            .padding(vertical = Sp.x6),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = selHistory,
                            onCheckedChange = { selHistory = it },
                            colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                        )
                        Column(Modifier.weight(1f).padding(start = Sp.x6)) {
                            Text("观看历史（电影 + 剧集单集）", color = c.fg, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("保留原始观看时间，按 TMDB / IMDb 精确匹配", color = c.fg2, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .pressable({ selWatchlist = !selWatchlist })
                            .padding(vertical = Sp.x6),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = selWatchlist,
                            onCheckedChange = { selWatchlist = it },
                            colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                        )
                        Column(Modifier.weight(1f).padding(start = Sp.x6)) {
                            Text("待看列表（Watchlist）", color = c.fg, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("同步 Trakt 中的想看电影与追剧清单", color = c.fg2, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .pressable({ selFavorites = !selFavorites })
                            .padding(vertical = Sp.x6),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = selFavorites,
                            onCheckedChange = { selFavorites = it },
                            colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                        )
                        Column(Modifier.weight(1f).padding(start = Sp.x6)) {
                            Text("收藏列表（Favorites，可选）", color = c.fg, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                            Text("Ducklog 收藏上限 100 部，超出部分自动跳过", color = c.fg2, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    LpButton("取消", { showDuckMigrateDialog = false }, Modifier.weight(1f), BtnKind.Secondary)
                    PrimaryButton(
                        text = "确认开始迁移",
                        enabled = anySelected,
                        onClick = {
                            showDuckMigrateDialog = false
                            duckMigrating = true
                            duckMigrateResult = "正在从 Trakt 迁移到 Ducklog，请稍候…"
                            val h = selHistory
                            val w = selWatchlist
                            val f = selFavorites
                            scope.launch {
                                runCatching {
                                    app.call(
                                        "sync.migrateTraktToDucklog",
                                        args(
                                            "include_history" to h,
                                            "include_watchlist" to w,
                                            "include_favorites" to f,
                                        ),
                                    ).obj()
                                }.onSuccess { res ->
                                    val hm = res.long("history_movies_added") ?: 0L
                                    val he = res.long("history_episodes_added") ?: 0L
                                    val wm = res.long("watchlist_movies_added") ?: 0L
                                    val ws = res.long("watchlist_shows_added") ?: 0L
                                    val fa = res.long("favorites_added") ?: 0L
                                    val nf = (res.long("history_not_found") ?: 0L) +
                                        (res.long("watchlist_not_found") ?: 0L) +
                                        (res.long("favorites_not_found") ?: 0L)
                                    val parts = buildList {
                                        if (h) add("电影 $hm / 剧集 $he")
                                        if (w) add("待看 ${wm + ws}")
                                        if (f) add("收藏 $fa")
                                    }
                                    val summary = "迁移完成：${parts.joinToString(" · ")}" +
                                        if (nf > 0L) "（未匹配 $nf 条）" else ""
                                    duckMigrateResult = summary
                                    duckMigrating = false
                                    app.toast(summary, ToastKind.Ok)
                                }.onFailure { err ->
                                    duckMigrateResult = "迁移失败：${err.message ?: "请重试"}"
                                    duckMigrating = false
                                    app.report(err)
                                }
                            }
                        },
                        m = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    if (pickWbRange) {
        OptionPickerSheet(
            title = "跨服回传范围",
            options = WRITEBACK_RANGE_LABELS,
            current = writebackRangeLabel(wbRange),
            onDismiss = { pickWbRange = false },
            onPick = { picked -> pushWritebackPrefs(wbEnabled, writebackRangeCode(picked), wbProgress) },
        )
    }

    if (showWbQueue) {
        WritebackQueueDialog(
            status = wbStatus,
            onDismiss = { showWbQueue = false },
            onRefresh = { scope.launch { refreshWritebackStatus() } },
            onRetry = { taskId ->
                scope.launch {
                    runCatching {
                        val a = if (taskId.isNullOrBlank()) null else args("task_id" to taskId)
                        if (a == null) app.call("emby.writebackRetry")
                        else app.call("emby.writebackRetry", a)
                    }.onSuccess { res ->
                        val n = res.obj().long("retried") ?: 0L
                        app.toast(if (n > 0) "已将 $n 条任务重新加入队列" else "没有可重试的失败任务", ToastKind.Ok)
                        refreshWritebackStatus()
                    }.onFailure { app.report(it) }
                }
            },
            onClearFinished = {
                scope.launch {
                    runCatching { app.call("emby.writebackClearFinished") }
                        .onSuccess { res ->
                            val n = res.obj().long("cleared") ?: 0L
                            app.toast("已清理 $n 条已结束记录", ToastKind.Ok)
                            refreshWritebackStatus()
                        }
                        .onFailure { app.report(it) }
                }
            },
        )
    }
}

