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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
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

private fun isLanHttpEndpoint(raw: String): Boolean {
    val s = raw.trim().lowercase()
    if (!s.startsWith("http://")) return false
    val host = s.removePrefix("http://").substringBefore('/').substringBefore(':').trim('[', ']')
    if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".local")) return true
    val parts = host.split('.')
    if (parts.size == 4) {
        val a = parts[0].toIntOrNull()
        val b = parts[1].toIntOrNull()
        if (a == 10) return true
        if (a == 192 && b == 168) return true
        if (a == 172 && b != null && b in 16..31) return true
    }
    return false
}

private fun webdavStateLabel(state: String): String = when (state.lowercase()) {
    "idle" -> "已就绪"
    "checking" -> "检查中…"
    "merging" -> "合并中…"
    "uploading" -> "上传中…"
    "syncing" -> "同步中…"
    "needs_initial_choice" -> "需选择首次策略"
    "error" -> "同步出错"
    "disabled", "" -> "未启用"
    else -> state
}

private fun writebackStateLabel(state: String): String = when (state.lowercase()) {
    "pending" -> "等待中"
    "running" -> "回传中"
    "succeeded" -> "已成功"
    "skipped" -> "已跳过"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    else -> state
}

private data class WebDavScopeItem(val key: String, val label: String, val defaultOn: Boolean)

private val WEBDAV_SCOPES = listOf(
    WebDavScopeItem("accounts", "服务器账号与线路（强制端到端加密）", false),
    WebDavScopeItem("prefs", "偏好设置与搜索历史", true),
    WebDavScopeItem("credentials", "代理账密与第三方同步令牌（强制加密）", false),
    WebDavScopeItem("danmaku_sources", "自定义弹幕源", true),
    WebDavScopeItem("history", "观看历史与进度", true),
    WebDavScopeItem("sources", "数据源收藏与换源链路", true),
    WebDavScopeItem("hidden_resume", "隐藏续播屏蔽表", true),
    WebDavScopeItem("tvbox", "TVBox 订阅与源列表设置", true),
    WebDavScopeItem("plugins", "插件清单与私有 KV/数据", true),
)


@Composable
internal fun WritebackQueueDialog(
    status: JsonObject?,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onRetry: (String?) -> Unit,
    onClearFinished: () -> Unit,
) {
    val c = Lp.colors
    val items = status?.get("items").arr().mapNotNull { it.obj() }
    val pending = status?.long("pending") ?: 0L
    val running = status?.long("running") ?: 0L
    val succeeded = status?.long("succeeded_recent") ?: 0L
    val failed = status?.long("failed_recent") ?: 0L

    LpDialog(onDismiss = onDismiss, title = "跨服回传队列") {
        Column(
            Modifier.fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            Text(
                "等待 $pending · 运行 $running · 成功 $succeeded · 失败 $failed",
                color = c.fg2,
                style = Lp.type.metaNum,
            )
            if (items.isEmpty()) {
                Dim3("当前没有回传任务记录。")
            } else {
                items.take(40).forEach { tk ->
                    val taskId = tk.str("task_id").orEmpty()
                    val state = tk.str("state").orEmpty()
                    val title = tk.str("title").orEmpty().ifBlank { tk.str("record_id").orEmpty() }
                    val target = tk.str("target_server").orEmpty()
                    val err = tk.str("last_error").orEmpty()
                    val played = tk.bool("played")
                    val posSec = (tk.long("position_ticks") ?: 0L) / 10_000_000L
                    val progLabel = if (played) "已看完" else "${posSec / 60}:${"%02d".format(posSec % 60)}"
                    Column(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(LpRadius.card))
                            .background(c.s2)
                            .padding(Sp.x12),
                        verticalArrangement = Arrangement.spacedBy(Sp.x4),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                title,
                                color = c.fg,
                                style = Lp.type.body,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                writebackStateLabel(state),
                                color = when (state) {
                                    "succeeded" -> c.ok
                                    "failed" -> c.bad
                                    "pending", "running" -> c.acc
                                    else -> c.fg3
                                },
                                style = Lp.type.meta,
                                modifier = Modifier.padding(start = Sp.x8),
                            )
                        }
                        Text(
                            "$progLabel → $target",
                            color = c.fg3,
                            style = Lp.type.metaNum,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (err.isNotEmpty()) {
                            Text(err, color = c.bad, style = Lp.type.meta, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (state == "failed" && taskId.isNotEmpty()) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                LpButton(
                                    text = "重试",
                                    onClick = { onRetry(taskId) },
                                    kind = BtnKind.Secondary,
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x12))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x8)) {
            LpButton("刷新", onRefresh, Modifier.weight(1f), BtnKind.Secondary)
            LpButton("清理已结束", onClearFinished, Modifier.weight(1f), BtnKind.Secondary)
        }
        Spacer(Modifier.height(Sp.x8))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x8)) {
            LpButton("关闭", onDismiss, Modifier.weight(1f), BtnKind.Secondary)
            PrimaryButton("重试全部失败", { onRetry(null) }, Modifier.weight(1f), enabled = failed > 0L)
        }
    }
}

// ---------------------------------------------------------------- WebDAV 云端自动同步（SPEC §4 / P3-3）

@Composable
internal fun WebDavCloudSyncSection() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()

    var cfg by remember { mutableStateOf<JsonObject?>(null) }
    var status by remember { mutableStateOf<JsonObject?>(null) }
    var coreUnavailable by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var showConfigDialog by remember { mutableStateOf(false) }
    var showChangePassDialog by remember { mutableStateOf(false) }
    var showDisableDialog by remember { mutableStateOf(false) }
    var initialChoiceSummary by remember { mutableStateOf<JsonObject?>(null) }
    var showInitialChoice by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }

    suspend fun refreshAll() {
        val cfgRes = runCatching { app.call("sync.webdavGetConfig").obj() }
        val stRes = runCatching { app.call("sync.webdavStatus").obj() }
        if (cfgRes.isFailure && stRes.isFailure) {
            coreUnavailable = true
            return
        }
        coreUnavailable = false
        cfgRes.getOrNull()?.let { cfg = it }
        stRes.getOrNull()?.let { st ->
            status = st
            val state = st.str("state").orEmpty()
            if (state == "needs_initial_choice") {
                initialChoiceSummary = st["remote_summary"].obj() ?: st
                showInitialChoice = true
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshAll()
        app.core.events.collect { ev ->
            if (ev.name == "cloudsync.status") {
                refreshAll()
            }
        }
    }

    val enabled = cfg?.bool("enabled") ?: false
    val endpoint = cfg.str("endpoint").orEmpty()
    val username = cfg.str("username").orEmpty()
    val hasPassword = cfg?.bool("has_password") ?: false
    val hasPassphrase = cfg?.bool("has_passphrase") ?: false
    val wifiOnly = if (cfg != null && cfg!!.containsKey("wifi_only")) cfg.bool("wifi_only") else true
    val etagSupported = if (cfg != null && cfg!!.containsKey("etag_supported")) cfg.bool("etag_supported") else true
    val curState = status.str("state")?.takeIf { it.isNotBlank() }
        ?: cfg.str("last_state")?.takeIf { it.isNotBlank() }
        ?: if (enabled) "idle" else "disabled"
    val lastError = status.str("last_error")?.takeIf { it.isNotBlank() }
        ?: cfg.str("last_error").orEmpty()
    val lastSyncMs = status?.long("last_sync_at") ?: cfg?.long("last_sync_at") ?: 0L
    val pendingPlugins = status?.get("pending_plugins").arr().mapNotNull { it.obj() }

    val statusColor = when (curState.lowercase()) {
        "error" -> Lp.colors.bad
        "needs_initial_choice" -> Lp.colors.warn
        "idle" -> if (enabled) Lp.colors.ok else Lp.colors.fg2
        "checking", "merging", "uploading", "syncing" -> Lp.colors.acc
        else -> Lp.colors.fg2
    }

    GroupLabel("WebDAV 云同步")
    SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
        SettingsRow(
            label = "同步状态",
            value = if (coreUnavailable) "核心未就绪" else webdavStateLabel(curState),
            valueColor = if (coreUnavailable) Lp.colors.fg3 else statusColor,
            sub = when {
                coreUnavailable -> "当前核心构建尚未启用 sync.webdav* 命令"
                lastError.isNotEmpty() -> lastError
                lastSyncMs > 0L -> "上次同步：${formatEpochMs(lastSyncMs)}"
                endpoint.isNotEmpty() -> endpoint
                else -> "端到端加密自动同步配置、历史、收藏与插件数据"
            },
            arrow = false,
        )
        if (!etagSupported && enabled) {
            InsetHairline()
            SettingsRow(
                label = "并发锁提示",
                sub = "当前 WebDAV 服务器不支持 ETag/If-Match，已降级为写前校验模式",
                valueColor = Lp.colors.warn,
                arrow = false,
            )
        }
        InsetHairline()
        SettingsRow(
            label = if (endpoint.isEmpty()) "配置 WebDAV" else "编辑 WebDAV 配置",
            sub = if (hasPassphrase) "已设置端到端加密口令" else "需设置独立加密口令以保护敏感数据",
            arrow = true,
            onClick = { showConfigDialog = true },
        )
        InsetHairline()
        SettingsRow(
            label = "仅 Wi-Fi 自动同步",
            sub = "移动端使用蜂窝流量时不自动触发后台同步",
            switch = wifiOnly,
            onSwitch = { v ->
                if (coreUnavailable || endpoint.isEmpty()) {
                    app.toast("请先配置 WebDAV 服务器", ToastKind.Info)
                    return@SettingsRow
                }
                scope.launch {
                    val body = JsonObject(
                        mapOf(
                            "enabled" to JsonPrimitive(enabled),
                            "endpoint" to JsonPrimitive(endpoint),
                            "username" to JsonPrimitive(username),
                            "wifi_only" to JsonPrimitive(v),
                        )
                    )
                    runCatching { app.call("sync.webdavSetConfig", body) }
                        .onSuccess { refreshAll() }
                        .onFailure { app.report(it) }
                }
            },
        )
        if (endpoint.isNotEmpty()) {
            InsetHairline()
            SettingsRow(
                label = "测试连接",
                sub = testMessage ?: "检测 WebDAV 连通性、ETag 与云端现有同步库",
                arrow = true,
                onClick = {
                    if (busy) return@SettingsRow
                    busy = true
                    scope.launch {
                        runCatching {
                            app.call(
                                "sync.webdavTest",
                                args("endpoint" to endpoint, "username" to username),
                            ).obj()
                        }.onSuccess { r ->
                            val hasManifest = r?.bool("has_manifest") == true || r?.bool("exists") == true
                            val etag = r?.bool("etag_supported") == true
                            val msg = buildString {
                                append(if (hasManifest) "连接成功，检测到已有云端同步库" else "连接成功，云端为空可新建")
                                append(if (etag) "（支持 ETag）" else "（不支持 ETag）")
                            }
                            testMessage = msg
                            app.toast(msg, ToastKind.Ok)
                            if (hasManifest || r.str("state") == "needs_initial_choice") {
                                initialChoiceSummary = r?.get("remote_summary").obj() ?: r
                                showInitialChoice = true
                            }
                        }.onFailure { err ->
                            testMessage = err.message ?: "连接失败"
                            app.report(err)
                        }
                        busy = false
                    }
                },
            )
            InsetHairline()
            SettingsRow(
                label = if (busy) "同步中…" else "立即同步",
                sub = "忽略节流立即执行一次双向同步",
                arrow = true,
                onClick = {
                    if (busy) return@SettingsRow
                    busy = true
                    scope.launch {
                        runCatching {
                            app.call("sync.webdavSyncNow", args("force_full" to false)).obj()
                        }.onSuccess { r ->
                            status = r
                            if (r.str("state") == "needs_initial_choice") {
                                initialChoiceSummary = r?.get("remote_summary").obj() ?: r
                                showInitialChoice = true
                            } else {
                                app.toast("云同步已完成", ToastKind.Ok)
                            }
                            refreshAll()
                        }.onFailure { err ->
                            app.report(err)
                        }
                        busy = false
                    }
                },
            )
            if (curState == "needs_initial_choice") {
                InsetHairline()
                SettingsRow(
                    label = "处理首次接入冲突",
                    sub = "检测到云端已有同步库，请选择合并或覆盖策略",
                    value = "去选择",
                    valueColor = Lp.colors.warn,
                    arrow = true,
                    onClick = { showInitialChoice = true },
                )
            }
            if (hasPassphrase) {
                InsetHairline()
                SettingsRow(
                    label = "更改加密口令",
                    sub = "验证旧口令并全量重加密云端分片",
                    arrow = true,
                    onClick = { showChangePassDialog = true },
                )
            }
            InsetHairline()
            SettingsRow(
                label = "断开 WebDAV",
                sub = "停止自动同步，保留云端与本地数据",
                arrow = false,
                danger = true,
                onClick = { showDisableDialog = true },
            )
        }
    }
    if (pendingPlugins.isNotEmpty()) {
        Spacer(Modifier.height(Sp.x8))
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "云端插件同步提示",
                sub = "检测到云端有 ${pendingPlugins.size} 个插件记录，可在「插件」页按需安装",
                arrow = false,
            )
        }
    }
    Dim3(
        "敏感域（账号、偏好、历史、收藏、插件 KV/数据）均采用本地口令派生 AES-256-GCM 端到端加密上传；密钥区（secrets.bin）永不上云。",
        Modifier.padding(horizontal = Sp.x20, vertical = Sp.x8),
        maxLines = 3,
    )

    if (showConfigDialog) {
        val savedScopes = cfg?.get("scopes").obj()
        WebDavConfigDialog(
            initEnabled = enabled,
            initEndpoint = endpoint,
            initUsername = username,
            hasSavedPassword = hasPassword,
            hasSavedPassphrase = hasPassphrase,
            initWifiOnly = wifiOnly,
            initScopes = WEBDAV_SCOPES.associate { item ->
                item.key to (
                    if (savedScopes != null && savedScopes.containsKey(item.key)) savedScopes.bool(item.key)
                    else item.defaultOn
                )
            },
            onDismiss = { showConfigDialog = false },
            onSave = { en, ep, user, pass, passphrase, wifi, scopesMap ->
                scope.launch {
                    val body = buildMap<String, JsonElement> {
                        put("enabled", JsonPrimitive(en))
                        put("endpoint", JsonPrimitive(ep))
                        put("username", JsonPrimitive(user))
                        if (pass.isNotEmpty()) put("password", JsonPrimitive(pass))
                        if (passphrase.isNotEmpty()) put("passphrase", JsonPrimitive(passphrase))
                        put("wifi_only", JsonPrimitive(wifi))
                        put("scopes", JsonObject(scopesMap.mapValues { JsonPrimitive(it.value) }))
                    }
                    runCatching { app.call("sync.webdavSetConfig", JsonObject(body)).obj() }
                        .onSuccess { res ->
                            showConfigDialog = false
                            app.toast("WebDAV 配置已保存", ToastKind.Ok)
                            refreshAll()
                            if (res.str("state") == "needs_initial_choice") {
                                initialChoiceSummary = res?.get("remote_summary").obj() ?: res
                                showInitialChoice = true
                            }
                        }
                        .onFailure { app.report(it) }
                }
            },
        )
    }

    if (showInitialChoice) {
        WebDavInitialChoiceDialog(
            summary = initialChoiceSummary,
            onDismiss = { showInitialChoice = false },
            onSelect = { mode ->
                showInitialChoice = false
                busy = true
                scope.launch {
                    runCatching {
                        app.call("sync.webdavResolveInitial", args("mode" to mode)).obj()
                    }.onSuccess {
                        app.toast("首次云同步已完成", ToastKind.Ok)
                        refreshAll()
                    }.onFailure { app.report(it) }
                    busy = false
                }
            },
        )
    }

    if (showChangePassDialog) {
        WebDavChangePassphraseDialog(
            onDismiss = { showChangePassDialog = false },
            onSubmit = { oldPass, newPass ->
                scope.launch {
                    runCatching {
                        app.call(
                            "sync.webdavChangePassphrase",
                            args("old_passphrase" to oldPass, "new_passphrase" to newPass),
                        )
                    }.onSuccess {
                        showChangePassDialog = false
                        app.toast("云同步加密口令已更新并重加密", ToastKind.Ok)
                        refreshAll()
                    }.onFailure { app.report(it) }
                }
            },
        )
    }

    if (showDisableDialog) {
        LpDialog(onDismiss = { showDisableDialog = false }, title = "断开 WebDAV 云同步") {
            Dim2("断开后将停止自动同步，云端备份与本机数据都会保留。")
            Spacer(Modifier.height(Sp.x16))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("取消", { showDisableDialog = false }, Modifier.weight(1f), BtnKind.Secondary)
                LpButton(
                    text = "确认断开",
                    kind = BtnKind.Danger,
                    onClick = {
                        scope.launch {
                            runCatching { app.call("sync.webdavDisable", args("wipe_local_state" to false)) }
                                .onSuccess {
                                    showDisableDialog = false
                                    app.toast("已断开 WebDAV 云同步", ToastKind.Ok)
                                    refreshAll()
                                }
                                .onFailure { app.report(it) }
                        }
                    },
                    m = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun WebDavConfigDialog(
    initEnabled: Boolean,
    initEndpoint: String,
    initUsername: String,
    hasSavedPassword: Boolean,
    hasSavedPassphrase: Boolean,
    initWifiOnly: Boolean,
    initScopes: Map<String, Boolean>,
    onDismiss: () -> Unit,
    onSave: (Boolean, String, String, String, String, Boolean, Map<String, Boolean>) -> Unit,
) {
    val c = Lp.colors
    var enabled by remember { mutableStateOf(initEnabled) }
    var endpoint by remember { mutableStateOf(initEndpoint) }
    var username by remember { mutableStateOf(initUsername) }
    var password by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var wifiOnly by remember { mutableStateOf(initWifiOnly) }
    var scopes by remember { mutableStateOf(initScopes) }
    val showHttpWarn = endpoint.trim().lowercase().startsWith("http://") && !isLanHttpEndpoint(endpoint)

    LpDialog(onDismiss = onDismiss, title = "配置 WebDAV 云同步") {
        Column(
            Modifier.fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("启用自动云同步", color = c.fg, style = Lp.type.body, modifier = Modifier.weight(1f))
                Switch(
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = c.ok,
                        checkedThumbColor = Color.White,
                        uncheckedTrackColor = c.s3,
                        uncheckedThumbColor = c.fg2,
                        uncheckedBorderColor = Color.Transparent,
                    ),
                )
            }
            LpField(endpoint, { endpoint = it }, "https://dav.example.com/dav", label = "WebDAV 地址")
            if (showHttpWarn) {
                Text(
                    "检测到非局域网 HTTP 地址，建议改用 HTTPS 以防传输风险。",
                    color = c.warn,
                    style = Lp.type.meta,
                )
            }
            LpField(username, { username = it }, "用户名", label = "账号")
            LpField(
                value = password,
                onChange = { password = it },
                placeholder = if (hasSavedPassword) "留空表示保持已保存密码" else "WebDAV 密码 / 应用密码",
                label = "密码",
                password = true,
            )
            LpField(
                value = passphrase,
                onChange = { passphrase = it },
                placeholder = if (hasSavedPassphrase) "留空表示保持当前加密口令" else "用于端到端加密的独立口令",
                label = "端到端加密口令",
                password = true,
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("仅 Wi-Fi 自动同步", color = c.fg, style = Lp.type.body, modifier = Modifier.weight(1f))
                Switch(
                    checked = wifiOnly,
                    onCheckedChange = { wifiOnly = it },
                    colors = SwitchDefaults.colors(
                        checkedTrackColor = c.ok,
                        checkedThumbColor = Color.White,
                        uncheckedTrackColor = c.s3,
                        uncheckedThumbColor = c.fg2,
                        uncheckedBorderColor = Color.Transparent,
                    ),
                )
            }
            Text("同步范围", color = c.fg2, style = Lp.type.meta)
            WEBDAV_SCOPES.forEach { item ->
                val checked = scopes[item.key] ?: item.defaultOn
                Row(
                    Modifier.fillMaxWidth()
                        .pressable({ scopes = scopes + (item.key to !checked) })
                        .padding(vertical = Sp.x2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = checked,
                        onCheckedChange = { scopes = scopes + (item.key to it) },
                        colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                    )
                    Text(item.label, color = c.fg, style = Lp.type.meta, modifier = Modifier.weight(1f))
                }
            }
        }
        Spacer(Modifier.height(Sp.x12))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onDismiss, Modifier.weight(1f), BtnKind.Secondary)
            PrimaryButton(
                text = "保存",
                onClick = {
                    val ep = endpoint.trim()
                    if (ep.isEmpty()) return@PrimaryButton
                    onSave(enabled, ep, username.trim(), password, passphrase, wifiOnly, scopes)
                },
                enabled = endpoint.isNotBlank() && (!enabled || hasSavedPassphrase || passphrase.isNotBlank()),
                m = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun WebDavInitialChoiceDialog(
    summary: JsonObject?,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    val c = Lp.colors
    var confirmOverwriteCloud by remember { mutableStateOf(false) }
    val remoteAccounts = summary?.long("accounts") ?: summary?.long("account_count")
    val remoteHistory = summary?.long("history") ?: summary?.long("history_count")
    val remoteDevices = summary?.long("devices") ?: summary?.long("device_count")
    val updatedMs = summary?.long("updated_at_ms") ?: summary?.long("updated_at") ?: 0L

    LpDialog(onDismiss = onDismiss, title = "检测到云端已有同步库") {
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            Dim2("为避免空状态意外覆盖云端数据，请选择首次接入策略：")
            val summaryText = buildList {
                if (remoteAccounts != null) add("账号 $remoteAccounts 个")
                if (remoteHistory != null) add("历史 $remoteHistory 条")
                if (remoteDevices != null) add("设备 $remoteDevices 台")
                if (updatedMs > 0L) add("更新于 ${formatEpochMs(updatedMs)}")
            }.joinToString(" · ")
            if (summaryText.isNotEmpty()) {
                Text(summaryText, color = c.fg2, style = Lp.type.metaNum)
            }
            PrimaryButton("合并两端（推荐）", { onSelect("merge") }, Modifier.fillMaxWidth())
            LpButton(
                text = "以云端为准（先备份本地）",
                onClick = { onSelect("pull_overwrite") },
                m = Modifier.fillMaxWidth(),
                kind = BtnKind.Secondary,
            )
            if (!confirmOverwriteCloud) {
                LpButton(
                    text = "以本地为准（覆盖云端）",
                    onClick = { confirmOverwriteCloud = true },
                    m = Modifier.fillMaxWidth(),
                    kind = BtnKind.Danger,
                )
            } else {
                Text(
                    "将归档旧云端 manifest 后用本机数据覆盖云端，确定继续吗？",
                    color = c.bad,
                    style = Lp.type.meta,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    LpButton("取消覆盖", { confirmOverwriteCloud = false }, Modifier.weight(1f), BtnKind.Secondary)
                    LpButton("确认覆盖云端", { onSelect("push_overwrite") }, Modifier.weight(1f), BtnKind.Danger)
                }
            }
            LpButton("稍后再说", onDismiss, Modifier.fillMaxWidth(), BtnKind.Secondary)
        }
    }
}

@Composable
private fun WebDavChangePassphraseDialog(
    onDismiss: () -> Unit,
    onSubmit: (String, String) -> Unit,
) {
    var oldPass by remember { mutableStateOf("") }
    var newPass by remember { mutableStateOf("") }
    var confirmPass by remember { mutableStateOf("") }
    val mismatch = confirmPass.isNotEmpty() && newPass != confirmPass

    LpDialog(onDismiss = onDismiss, title = "更改同步加密口令") {
        Column(verticalArrangement = Arrangement.spacedBy(Sp.x10)) {
            Dim3("修改后会验证旧口令，并把全部云端分片用新口令重新加密上传。")
            LpField(oldPass, { oldPass = it }, "输入当前加密口令", label = "旧口令", password = true)
            LpField(newPass, { newPass = it }, "输入新加密口令", label = "新口令", password = true)
            LpField(
                value = confirmPass,
                onChange = { confirmPass = it },
                placeholder = "再次输入新口令",
                label = "确认新口令",
                password = true,
                error = if (mismatch) "两次输入的新口令不一致" else null,
            )
            Spacer(Modifier.height(Sp.x4))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("取消", onDismiss, Modifier.weight(1f), BtnKind.Secondary)
                PrimaryButton(
                    text = "确认修改",
                    enabled = oldPass.isNotBlank() && newPass.isNotBlank() && newPass == confirmPass,
                    onClick = { onSubmit(oldPass, newPass) },
                    m = Modifier.weight(1f),
                )
            }
        }
    }
}

