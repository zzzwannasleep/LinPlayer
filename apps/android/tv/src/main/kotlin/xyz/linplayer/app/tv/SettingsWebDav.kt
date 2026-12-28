package xyz.linplayer.app.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
import xyz.linplayer.app.tv.kit.DangerButton
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.tv.mihomo.MihomoManager
import xyz.linplayer.app.ui.pages.args

// ---------------------------------------------------------------- WebDAV 云同步 (SPEC §4.6 / §4.7 / P3-3)

private val WebDavScopeDefs = listOf(
    Triple("accounts", "服务器账号表", "强制 E2EE，默认关（含线路，不含本机 active/device_id）"),
    Triple("prefs", "全局偏好设置", "排除本机绝对路径与窗口尺寸"),
    Triple("credentials", "代理与第三方凭据", "强制 E2EE，默认关（含代理账密、Trakt/Bangumi Token）"),
    Triple("danmaku_sources", "自定义弹幕源", "排除动态 uhd-builtin 源"),
    Triple("history", "观看记录与进度", "按规范化 ScopeKey 与 Tombstone 合并"),
    Triple("sources", "数据源收藏与换源链路", "按集合并集与 Tombstone 合并"),
    Triple("hidden_resume", "隐藏续播屏蔽表", "规范化 ScopeKey 作用域"),
    Triple("tvbox", "TVBox 订阅与源设置", "不同步解析接口列表"),
    Triple("plugins", "插件清单 / KV / data", "不同步 secrets.bin 与缓存"),
)

private fun webdavStateLabel(state: String): Pair<String, androidx.compose.ui.graphics.Color> = when (state.lowercase(Locale.ROOT)) {
    "disabled" -> "未启用" to TvC.fg3
    "needs_initial_choice" -> "等待首次接入选择" to TvC.warn
    "idle" -> "已就绪（空闲）" to TvC.ok
    "checking" -> "检查远端更新中…" to TvC.acc
    "merging" -> "合并数据中…" to TvC.acc
    "uploading" -> "上传加密分片中…" to TvC.acc
    "syncing" -> "同步中…" to TvC.acc
    "error" -> "同步出错" to TvC.bad
    else -> state.ifBlank { "未知" } to TvC.fg2
}

private fun formatEpochMs(ms: Long?): String {
    if (ms == null || ms <= 0L) return "从未同步"
    return runCatching {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))
    }.getOrDefault(ms.toString())
}

@Composable
internal fun WebDavCloudSyncGroup(overlay: Overlay) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = tvType
    val mihomo by MihomoManager.state.collectAsStateWithLifecycle()

    var loaded by remember { mutableStateOf(false) }
    var loadErr by remember { mutableStateOf<String?>(null) }
    var appProxyType by remember { mutableStateOf("none") }

    var enabled by remember { mutableStateOf(false) }
    var endpoint by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var passphrase by remember { mutableStateOf("") }
    var hasPassword by remember { mutableStateOf(false) }
    var hasPassphrase by remember { mutableStateOf(false) }
    var etagSupported by remember { mutableStateOf<Boolean?>(null) }
    var lastState by remember { mutableStateOf("disabled") }
    var lastSyncAt by remember { mutableStateOf<Long?>(null) }
    var lastError by remember { mutableStateOf<String?>(null) }
    var scopes by remember {
        mutableStateOf(
            mapOf(
                "accounts" to false,
                "prefs" to true,
                "credentials" to false,
                "danmaku_sources" to true,
                "history" to true,
                "sources" to true,
                "hidden_resume" to true,
                "tvbox" to true,
                "plugins" to true,
            ),
        )
    }
    var statusObj by remember { mutableStateOf<JsonObject?>(null) }
    var remoteSummary by remember { mutableStateOf<JsonObject?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun applyConfig(o: JsonObject?) {
        if (o == null) return
        enabled = o.bool("enabled")
        o.str("endpoint")?.let { endpoint = it }
        o.str("username")?.let { username = it }
        hasPassword = o.bool("has_password")
        hasPassphrase = o.bool("has_passphrase")
        if (o.containsKey("etag_supported")) etagSupported = o.bool("etag_supported")
        o.str("last_state")?.takeIf { it.isNotBlank() }?.let { lastState = it }
        o.long("last_sync_at")?.let { lastSyncAt = it }
        lastError = o.str("last_error")?.takeIf { it.isNotBlank() }
        o["scopes"].obj()?.let { sc ->
            val next = scopes.toMutableMap()
            WebDavScopeDefs.forEach { (k, _, _) ->
                if (sc.containsKey(k)) next[k] = sc.bool(k)
            }
            scopes = next
        }
    }

    fun applyStatus(o: JsonObject?) {
        if (o == null) return
        statusObj = o
        o.str("state")?.takeIf { it.isNotBlank() }?.let { lastState = it }
        o.str("last_state")?.takeIf { it.isNotBlank() }?.let { lastState = it }
        o.long("last_sync_at")?.let { lastSyncAt = it }
        if (o.containsKey("last_error")) lastError = o.str("last_error")?.takeIf { it.isNotBlank() }
        if (o.containsKey("etag_supported")) etagSupported = o.bool("etag_supported")
        (o["remote_summary"].obj() ?: o["summary"].obj())?.let { remoteSummary = it }
    }

    fun reload() {
        scope.launch {
            loadErr = null
            val cfgRes = runCatching { app.call("sync.webdavGetConfig") }
            if (cfgRes.isFailure) {
                loadErr = cfgRes.exceptionOrNull()?.message ?: "当前核心暂未提供 WebDAV 云同步服务"
            } else {
                applyConfig(cfgRes.getOrNull().obj())
            }
            runCatching { app.call("sync.webdavStatus") }.getOrNull().obj()?.let { applyStatus(it) }
            appProxyType = runCatching { app.call("prefs.getProxy") }.getOrNull().obj().str("type") ?: "none"
            loaded = true
        }
    }

    LaunchedEffect(Unit) {
        MihomoManager.init(ctx)
        reload()
    }

    fun buildScopesJson(): JsonObject = JsonObject(scopes.mapValues { JsonPrimitive(it.value) })

    fun openInitialChoice(summary: JsonObject?) {
        overlay.open {
            WebDavInitialChoicePanel(
                summary = summary ?: remoteSummary,
                onClose = { overlay.close() },
                onResolved = { res ->
                    overlay.close()
                    applyStatus(res)
                    reload()
                },
            )
        }
    }

    fun saveConfig(targetEnabled: Boolean = enabled, showToast: Boolean = true) {
        if (busy) return
        val cleanUrl = endpoint.trim()
        if (targetEnabled && cleanUrl.isBlank()) {
            app.toast("请先填写 WebDAV 地址", ToastKind.Error)
            return
        }
        if (targetEnabled && cleanUrl.startsWith("http://", ignoreCase = true)) {
            app.toast("提示：建议使用 HTTPS（非局域网 HTTP 存在传输风险）", ToastKind.Info)
        }
        busy = true
        scope.launch {
            val payload = linkedMapOf<String, JsonElement>(
                "enabled" to JsonPrimitive(targetEnabled),
                "endpoint" to JsonPrimitive(cleanUrl),
                "username" to JsonPrimitive(username.trim()),
                "scopes" to buildScopesJson(),
            )
            if (password.isNotBlank()) payload["password"] = JsonPrimitive(password)
            if (passphrase.isNotBlank()) payload["passphrase"] = JsonPrimitive(passphrase)
            runCatching { app.call("sync.webdavSetConfig", JsonObject(payload)) }
                .onSuccess { res ->
                    val o = res.obj()
                    enabled = targetEnabled
                    if (password.isNotBlank()) { hasPassword = true; password = "" }
                    if (passphrase.isNotBlank()) { hasPassphrase = true; passphrase = "" }
                    applyConfig(o)
                    applyStatus(o)
                    if (showToast) app.toast("已保存 WebDAV 云同步配置", ToastKind.Ok)
                    if (lastState == "needs_initial_choice") {
                        openInitialChoice(o?.get("remote_summary").obj() ?: o?.get("summary").obj())
                    }
                    reload()
                }
                .onFailure { app.report(it) }
            busy = false
        }
    }

    val hasAppProxy = mihomo.config.enabled || (appProxyType.isNotBlank() && appProxyType != "none")
    val (stateText, stateColor) = webdavStateLabel(lastState)

    Column {
        Group("同步状态")
        if (!loaded) {
            SkelRows(3)
            return@Column
        }
        loadErr?.let { err ->
            Column(
                Modifier.fillMaxWidth().padding(horizontal = TvSp.x16, vertical = TvSp.x6)
                    .clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                verticalArrangement = Arrangement.spacedBy(TvSp.x4),
            ) {
                TvText("WebDAV 云同步状态", t.body, TvC.fg, weight = TvW.semi)
                TvText(err, t.meta, TvC.warn, maxLines = 3)
                TvText("仍可预先检查下方配置项；待核心同步模块就绪后即可连接。", t.meta, TvC.fg3, maxLines = 2)
            }
        }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = TvSp.x16, vertical = TvSp.x4)
                .clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
            verticalArrangement = Arrangement.spacedBy(TvSp.x4),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TvText("状态：$stateText", t.body, stateColor, weight = TvW.semi, modifier = Modifier.weight(1f))
                TvText("上次：${formatEpochMs(lastSyncAt)}", t.meta, TvC.fg3)
            }
            TvText(
                if (hasAppProxy) "代理状态：已开启软件代理 / Mihomo，WebDAV 同步将自动走代理。"
                else "代理状态：当前直连；在「网络 / Mihomo」开启代理后将自动走代理。",
                t.meta,
                if (hasAppProxy) TvC.ok else TvC.fg3,
                maxLines = 2,
            )
            if (etagSupported == false) {
                TvText("提示：该 WebDAV 服务器不支持 ETag / If-Match，已自动降级为二次校验模式。", t.meta, TvC.warn, maxLines = 2)
            }
            lastError?.let { err ->
                TvText("最近错误：$err", t.meta, TvC.bad, maxLines = 3)
            }
        }

        if (lastState == "needs_initial_choice") {
            PanelItem(
                "处理首次接入冲突（三选一）",
                sub = "检测到云端已有同步库，请选择「合并两端 / 以云端为准 / 以本地为准」",
                chevron = true,
                modifier = Modifier.memo("set.dav.initial"),
                onClick = { openInitialChoice(remoteSummary) },
            )
        }

        Group("WebDAV 与加密配置")
        PanelItem(
            "启用 WebDAV 云端自动同步",
            sub = "零知识端到端加密（Argon2id + AES-256-GCM），服务端仅存密文",
            switch = enabled,
            modifier = Modifier.memo("set.dav.on"),
            onClick = { saveConfig(targetEnabled = !enabled) },
        )
        ProxyField("WebDAV 地址", endpoint, "set.dav.url") { endpoint = it.trim() }
        ProxyField("用户名", username, "set.dav.user") { username = it.trim() }
        ProxyField(
            if (hasPassword) "密码（已保存，留空不变）" else "密码",
            password,
            "set.dav.pass",
            password = true,
        ) { password = it }
        ProxyField(
            if (hasPassphrase) "加密口令（已保存，留空不变）" else "端到端加密口令",
            passphrase,
            "set.dav.phrase",
            password = true,
        ) { passphrase = it }

        Row(
            Modifier.fillMaxWidth().padding(horizontal = TvSp.x16, vertical = TvSp.x8),
            horizontalArrangement = Arrangement.spacedBy(TvSp.x8),
        ) {
            TvButton(
                if (busy) "处理中…" else "保存配置",
                primary = true,
                enabled = !busy,
                modifier = Modifier.memo("set.dav.save"),
                onClick = { saveConfig(targetEnabled = enabled) },
            )
            TvButton(
                "测试连接",
                enabled = !busy,
                modifier = Modifier.memo("set.dav.test"),
                onClick = {
                    val cleanUrl = endpoint.trim()
                    if (cleanUrl.isBlank()) {
                        app.toast("请先填写 WebDAV 地址", ToastKind.Error)
                        return@TvButton
                    }
                    busy = true
                    scope.launch {
                        val payload = linkedMapOf<String, JsonElement>(
                            "endpoint" to JsonPrimitive(cleanUrl),
                            "username" to JsonPrimitive(username.trim()),
                        )
                        if (password.isNotBlank()) payload["password"] = JsonPrimitive(password)
                        runCatching { app.call("sync.webdavTest", JsonObject(payload)) }
                            .onSuccess { res ->
                                val o = res.obj()
                                val exists = o.bool("exists") || o.bool("manifest_exists") || o.str("state") == "needs_initial_choice"
                                val etag = if (o?.containsKey("etag_supported") == true) o.bool("etag_supported") else null
                                etag?.let { etagSupported = it }
                                val sum = o?.get("remote_summary").obj() ?: o?.get("summary").obj()
                                if (sum != null) remoteSummary = sum
                                if (exists) {
                                    app.toast("连接成功，检测到云端已有同步库", ToastKind.Ok)
                                    openInitialChoice(sum)
                                } else {
                                    app.toast("连接成功，云端为空（保存并启用后将初始化）", ToastKind.Ok)
                                }
                            }
                            .onFailure { app.report(it) }
                        busy = false
                    }
                },
            )
            TvButton(
                "立即同步",
                enabled = !busy,
                modifier = Modifier.memo("set.dav.now"),
                onClick = {
                    busy = true
                    scope.launch {
                        runCatching { app.call("sync.webdavSyncNow", args("force_full" to false)) }
                            .onSuccess { res ->
                                val o = res.obj()
                                applyStatus(o)
                                if (lastState == "needs_initial_choice") {
                                    openInitialChoice(o?.get("remote_summary").obj() ?: o?.get("summary").obj())
                                } else {
                                    app.toast("同步完成", ToastKind.Ok)
                                }
                            }
                            .onFailure { app.report(it) }
                        busy = false
                    }
                },
            )
        }

        Group("同步范围")
        WebDavScopeDefs.forEach { (key, label, sub) ->
            val on = scopes[key] ?: false
            PanelItem(
                label,
                sub = sub,
                switch = on,
                modifier = Modifier.memo("set.dav.sc.$key"),
                onClick = {
                    val prev = scopes
                    scopes = scopes + (key to !on)
                    if (enabled && endpoint.isNotBlank()) {
                        scope.launch {
                            runCatching {
                                app.call(
                                    "sync.webdavSetConfig",
                                    args(
                                        "enabled" to enabled,
                                        "endpoint" to endpoint.trim(),
                                        "username" to username.trim(),
                                        "scopes" to buildScopesJson(),
                                    ),
                                )
                            }.onFailure {
                                scopes = prev
                                app.report(it)
                            }
                        }
                    }
                },
            )
        }

        val suggestions = (statusObj?.get("plugin_suggestions") ?: statusObj?.get("pending_plugins"))
            .arr().mapNotNull { it.obj() }
        if (suggestions.isNotEmpty()) {
            Group("待安装插件建议（来自云端清单）")
            suggestions.forEach { pg ->
                val name = pg.str("name") ?: pg.str("id") ?: "未知插件"
                val ver = pg.str("version")?.takeIf { it.isNotBlank() }?.let { "v$it" }.orEmpty()
                PanelItem(name, sub = pg.str("source") ?: "云端已安装，可前往插件市场安装", value = ver, enabled = false)
            }
        }

        Group("安全与断开")
        PanelItem(
            "修改端到端加密口令",
            sub = "校验旧口令并全量重加密云端分片",
            chevron = true,
            modifier = Modifier.memo("set.dav.chpass"),
            onClick = {
                overlay.open {
                    WebDavChangePassphrasePanel(
                        onClose = { overlay.close() },
                        onDone = { overlay.close(); reload() },
                    )
                }
            },
        )
        PanelItem(
            "断开连接并关闭云同步",
            sub = "保留云端和本地现有数据，仅停止自动同步",
            danger = true,
            modifier = Modifier.memo("set.dav.disable"),
            onClick = {
                overlay.open {
                    TvConfirm(
                        "断开 WebDAV 云同步？",
                        "将停止后台自动同步，云端备份与本机数据均会保留。",
                        "断开",
                        onCancel = { overlay.close() },
                        onConfirm = {
                            scope.launch {
                                runCatching { app.call("sync.webdavDisable", args("wipe_local_state" to false)) }
                                    .onSuccess {
                                        overlay.close()
                                        enabled = false
                                        lastState = "disabled"
                                        app.toast("已断开 WebDAV 云同步", ToastKind.Ok)
                                        reload()
                                    }
                                    .onFailure { app.report(it) }
                            }
                        },
                    )
                }
            },
        )
    }
}

@Composable
private fun BoxScope.WebDavInitialChoicePanel(
    summary: JsonObject?,
    onClose: () -> Unit,
    onResolved: (JsonObject?) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType
    var busy by remember { mutableStateOf(false) }
    var confirmPush by remember { mutableStateOf(false) }

    val remoteAccounts = summary?.long("accounts") ?: summary?.long("account_count")
    val remoteHistory = summary?.long("history") ?: summary?.long("history_count")
    val remoteDevices = summary?.long("devices") ?: summary?.long("device_count")
    val remoteUpdated = summary?.long("updated_at_ms") ?: summary?.long("prefs_updated_at")
    val localEmpty = summary?.bool("local_empty") == true

    fun resolve(mode: String) {
        if (busy) return
        busy = true
        scope.launch {
            runCatching { app.call("sync.webdavResolveInitial", args("mode" to mode)) }
                .onSuccess { res ->
                    app.toast("已完成首次同步策略设置", ToastKind.Ok)
                    onResolved(res.obj())
                }
                .onFailure { app.report(it) }
            busy = false
        }
    }

    if (confirmPush) {
        TvConfirm(
            "确认以本地为准覆盖云端？",
            "云端原有 manifest 将归档为备份文件，随后使用本机数据全量覆盖云端。此操作影响其他已同步设备。",
            "确认覆盖云端",
            onCancel = { confirmPush = false },
            onConfirm = { resolve("push_overwrite") },
        )
        return
    }

    TvModalCard("首次接入云端同步库", onClose, width = 540.dp) {
        TvText("检测到 WebDAV 目录下已存在同步库。为防止本地空状态误覆写云端，请选择首次同步策略：", t.body, TvC.fg2, maxLines = 3)
        Spacer(Modifier.height(TvSp.x8))
        val sumParts = listOfNotNull(
            remoteAccounts?.let { "账号 $it 个" },
            remoteHistory?.let { "历史 $it 条" },
            remoteDevices?.let { "设备 $it 台" },
            remoteUpdated?.takeIf { it > 0L }?.let { "更新于 ${formatEpochMs(it)}" },
        )
        if (sumParts.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12)) {
                TvText("云端摘要：${sumParts.joinToString(" · ")}", t.meta, TvC.acc, maxLines = 2)
                if (localEmpty) {
                    Spacer(Modifier.height(TvSp.x4))
                    TvText("检测到当前本机数据为空，推荐选择「以云端为准」。", t.meta, TvC.warn, maxLines = 2)
                }
            }
            Spacer(Modifier.height(TvSp.x12))
        }
        Column(verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            TvButton(
                if (busy) "正在执行…" else "以云端为准（新设备推荐）",
                primary = localEmpty,
                focused = localEmpty,
                enabled = !busy,
                onClick = { resolve("pull_overwrite") },
            )
            TvButton(
                if (busy) "正在执行…" else "合并两端（推荐）",
                primary = !localEmpty,
                focused = !localEmpty,
                enabled = !busy,
                onClick = { resolve("merge") },
            )
            DangerButton("以本地为准（覆盖云端）") {
                if (!busy) confirmPush = true
            }
        }
    }
}

@Composable
private fun BoxScope.WebDavChangePassphrasePanel(
    onClose: () -> Unit,
    onDone: () -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType
    var oldPass by remember { mutableStateOf("") }
    var newPass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    TvModalCard("修改 WebDAV 加密口令", onClose, width = 460.dp) {
        TvText("将校验旧口令并逐分片重加密上传至云端，请勿在过程中断网或退出。", t.meta, TvC.fg3, maxLines = 2)
        Spacer(Modifier.height(TvSp.x12))
        TvText("旧口令", t.meta, TvC.fg2)
        Spacer(Modifier.height(TvSp.x4))
        TvTextField(oldPass, { oldPass = it }, "输入当前加密口令", 380.dp, password = true)
        Spacer(Modifier.height(TvSp.x12))
        TvText("新口令", t.meta, TvC.fg2)
        Spacer(Modifier.height(TvSp.x4))
        TvTextField(newPass, { newPass = it }, "输入新加密口令", 380.dp, password = true)
        Spacer(Modifier.height(TvSp.x16))
        Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            TvButton("取消", enabled = !busy, onClick = onClose)
            TvButton(
                if (busy) "重加密中…" else "确认修改",
                primary = true,
                enabled = !busy,
                onClick = {
                    if (oldPass.isBlank() || newPass.isBlank()) {
                        app.toast("旧口令与新口令均不能为空", ToastKind.Error)
                        return@TvButton
                    }
                    busy = true
                    scope.launch {
                        runCatching {
                            app.call(
                                "sync.webdavChangePassphrase",
                                args("old_passphrase" to oldPass, "new_passphrase" to newPass),
                            )
                        }.onSuccess {
                            app.toast("加密口令已更新并重加密完成", ToastKind.Ok)
                            onDone()
                        }.onFailure { app.report(it) }
                        busy = false
                    }
                },
            )
        }
    }
}
