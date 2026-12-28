package xyz.linplayer.app.ui.pages

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.core.Logs
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.Report
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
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

// ---------------------------------------------------------------- 数据与存储（缓存 + 备份与还原 + 口令搬迁 + 日志与目录）

private const val MAX_BACKUP_BYTES = 16 * 1024 * 1024

private fun strippedSecretLabel(key: String): String = when (key) {
    "trakt_token" -> "Trakt 令牌"
    "ducklog_token" -> "Ducklog 令牌"
    "bangumi_token" -> "Bangumi 令牌"
    "proxy_credentials" -> "代理账密"
    "ai_api_key" -> "AI API Key"
    "calendar_unlock_order" -> "爱发电订单号"
    "uhd_danmaku_token" -> "UHD 弹幕源 Token"
    else -> key
}

private fun readTextWithLimit(ctx: Context, uri: Uri, maxBytes: Int): String {
    val input = ctx.contentResolver.openInputStream(uri) ?: error("无法打开目标文件")
    input.use { stream ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                error("文件超过安全上限（${maxBytes / (1024 * 1024)}MB）")
            }
            out.write(buf, 0, n)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}

private fun readClipboardText(ctx: Context): String = runCatching {
    val cm = ctx.getSystemService(ClipboardManager::class.java) ?: return@runCatching ""
    val item = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return@runCatching ""
    item.coerceToText(ctx)?.toString().orEmpty()
}.getOrDefault("")

private data class PendingBackupImport(
    val content: String,
    val preview: JsonObject,
    val sourceLabel: String,
)

@Composable
internal fun StorageAndBackupPanel() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var paths by remember { mutableStateOf<String?>(null) }
    var size by remember { mutableStateOf<String?>(null) }

    var withAccounts by remember { mutableStateOf(true) }
    var withSettings by remember { mutableStateOf(true) }
    var backupNote by remember { mutableStateOf<String?>(null) }
    var pendingImport by remember { mutableStateOf<PendingBackupImport?>(null) }

    // 口令搬迁（LPSYNC1:）
    var exportedTransfer by remember { mutableStateOf<JsonObject?>(null) }
    var showImportTransfer by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        launch { paths = runCatching { app.call("system.dataPaths") }.getOrNull().obj().str("root") }
        launch {
            size = runCatching { app.call("system.cacheSize") }.getOrNull().obj()
                .long("bytes")?.let { "%.1f MB".format(it / 1024.0 / 1024.0) }
        }
    }

    suspend fun previewAndConfirm(content: String, sourceLabel: String) {
        val pv = app.call("prefs.backupPreview", args("content" to content)).obj()
            ?: error("备份预览失败，无法解析内容")
        pendingImport = PendingBackupImport(content = content, preview = pv, sourceLabel = sourceLabel)
    }

    val saveBackup = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val r = app.call(
                    "prefs.backupExport",
                    args("accounts" to withAccounts, "settings" to withSettings),
                ).obj() ?: error("核心层没有返回导出结果")
                val text = r.str("content") ?: error("核心层没有给出内容")
                withContext(Dispatchers.IO) {
                    val out = ctx.contentResolver.openOutputStream(uri)
                        ?: error("无法打开目标文件进行写入")
                    out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }
                val stripped = r.strList("stripped_secrets")
                val warn = r.str("warning").orEmpty()
                backupNote = buildString {
                    append("已导出 ${r.long("bytes") ?: 0} 字节。")
                    if (warn.isNotEmpty()) append("\n$warn")
                    if (stripped.isNotEmpty()) {
                        append("\n已自动剥离敏感项：")
                        append(stripped.joinToString("、") { strippedSecretLabel(it) })
                    }
                }
            }.onSuccess {
                app.toast("备份已导出", ToastKind.Ok)
            }.onFailure {
                app.report(it)
            }
        }
    }

    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val text = withContext(Dispatchers.IO) {
                    readTextWithLimit(ctx, uri, MAX_BACKUP_BYTES)
                }
                previewAndConfirm(text, "备份文件")
            }.onFailure { app.report(it) }
        }
    }

    val saveLog = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val diag = runCatching { app.call("system.exportDiagnostics") }.getOrNull()
                val text = "== 诊断 ==\n" + (diag?.toString() ?: "取不到") + "\n\n" + Logs.dump()
                withContext(Dispatchers.IO) {
                    val out = ctx.contentResolver.openOutputStream(uri)
                        ?: error("无法打开日志文件进行写入")
                    out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }
            }.onSuccess { app.toast("日志已导出", ToastKind.Ok) }.onFailure { app.report(it) }
        }
    }

    Column {
        GroupLabel("缓存")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow("缓存占用", value = size ?: "…", numericValue = true, arrow = false)
            InsetHairline()
            SettingsRow("清理缓存", arrow = true) {
                scope.launch {
                    runCatching { app.call("system.clearCache") }
                        .onSuccess { app.toast("缓存已清理", ToastKind.Ok); size = "0.0 MB" }
                        .onFailure { app.report(it) }
                }
            }
        }

        GroupLabel("备份与还原")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "包含服务器地址与账号密码",
                switch = withAccounts,
                onSwitch = { withAccounts = it },
            )
            InsetHairline()
            SettingsRow(
                label = "包含软件设置",
                switch = withSettings,
                onSwitch = { withSettings = it },
            )
            InsetHairline()
            SettingsRow(
                label = "导出到文件",
                sub = "PC 与 TV 端可直接读取同一份 .lpbak 备份文件",
                arrow = true,
                onClick = {
                    if (!withAccounts && !withSettings) {
                        app.toast("请至少勾选一项要导出的内容", ToastKind.Info)
                        return@SettingsRow
                    }
                    saveBackup.launch("LinPlayer-备份-" + System.currentTimeMillis() + ".lpbak")
                },
            )
            InsetHairline()
            SettingsRow(
                label = "从文件还原",
                sub = "先预览并勾选要还原的分区，再安全合并导入",
                arrow = true,
                onClick = { openBackup.launch(arrayOf("*/*")) },
            )
        }
        Dim3(
            "包含账号的备份文件带有服务器登录凭据（仅做混淆），请勿公开分享；仅导出设置会自动剥离 6 类敏感凭据。",
            Modifier.padding(horizontal = Sp.x20, vertical = Sp.x8),
            maxLines = 3,
        )
        backupNote?.let {
            Dim2(it, Modifier.padding(horizontal = Sp.x20, vertical = Sp.x4), maxLines = 6)
        }

        GroupLabel("口令搬迁（LPSYNC1）")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "导出搬迁口令",
                sub = "生成包含服务器账号的文本口令，方便粘贴至其他设备",
                arrow = true,
                onClick = {
                    scope.launch {
                        runCatching { app.call("prefs.configExportQr").obj() ?: error("未返回口令") }
                            .onSuccess { exportedTransfer = it }
                            .onFailure { app.report(it) }
                    }
                },
            )
            InsetHairline()
            SettingsRow(
                label = "导入搬迁口令",
                sub = "粘贴 LPSYNC1: 口令，先预览账号后再确认合并",
                arrow = true,
                onClick = { showImportTransfer = true },
            )
        }

        GroupLabel("诊断与目录")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow("导出日志", sub = "包含诊断信息与 logcat", arrow = true) {
                saveLog.launch("linplayer-" + System.currentTimeMillis() + ".log")
            }
            InsetHairline()
            SettingsRow("发送日志给开发者", sub = "自动抹除服务器地址、账号与令牌", arrow = true) {
                scope.launch { Report.feedback(ctx, app) }
            }
            InsetHairline()
            SettingsRow("数据目录", sub = paths ?: "读取中…", arrow = false)
            InsetHairline()
            SettingsRow("日志目录", sub = Logs.dirPath.ifEmpty { "未初始化" }, arrow = false)
        }
    }

    pendingImport?.let { pending ->
        BackupPreviewDialog(
            preview = pending.preview,
            sourceLabel = pending.sourceLabel,
            onDismiss = { pendingImport = null },
            onConfirm = { sections ->
                pendingImport = null
                scope.launch {
                    runCatching {
                        val anyAccounts = sections["accounts"] == true
                        val anySettings = sections.entries.any { it.key != "accounts" && it.value }
                        val sectionsJson = JsonObject(sections.mapValues { JsonPrimitive(it.value) })
                        val req = JsonObject(
                            mapOf(
                                "content" to JsonPrimitive(pending.content),
                                "accounts" to JsonPrimitive(anyAccounts),
                                "settings" to JsonPrimitive(anySettings),
                                "sections" to sectionsJson,
                            )
                        )
                        app.call("prefs.backupImport", req).obj() ?: error("导入未返回结果")
                    }.onSuccess { r ->
                        val pv = pending.preview
                        val skipped = r.long("skipped") ?: 0L
                        backupNote = buildString {
                            append("来源：${pv.str("from") ?: pending.sourceLabel}；")
                            append("合并 ${r.long("imported") ?: 0} 台")
                            if (skipped > 0L) append("（跳过损坏 $skipped 台）")
                            append("，当前共 ${r.long("total") ?: 0} 台。")
                            if (r.bool("settings_restored")) append("所选设置已还原，重启后全部生效。")
                            else append("未还原设置项。")
                        }
                        app.toast("已安全合并导入", ToastKind.Ok)
                    }.onFailure { app.report(it) }
                }
            },
        )
    }

    exportedTransfer?.let { exp ->
        val payload = exp.str("payload").orEmpty()
        val count = exp.long("count") ?: 0L
        val warning = exp.str("warning").orEmpty().ifBlank {
            "这段口令包含你所有服务器的登录凭据，请勿公开分享。"
        }
        LpDialog(onDismiss = { exportedTransfer = null }, title = "搬迁口令（$count 台服务器）") {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.x10)) {
                Text(warning, color = Lp.colors.warn, style = Lp.type.meta)
                Column(
                    Modifier.fillMaxWidth()
                        .heightIn(max = 160.dp)
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(Lp.colors.s2)
                        .verticalScroll(rememberScrollState())
                        .padding(Sp.x10),
                ) {
                    Text(
                        text = if (payload.length > 600) payload.take(600) + "…" else payload,
                        color = Lp.colors.fg2,
                        style = Lp.type.meta,
                    )
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    LpButton("关闭", { exportedTransfer = null }, Modifier.weight(1f), BtnKind.Secondary)
                    PrimaryButton(
                        text = "复制口令",
                        onClick = {
                            copyToClipboard(ctx, "LinPlayer 搬迁口令", payload)
                            app.toast("搬迁口令已复制", ToastKind.Ok)
                        },
                        m = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    if (showImportTransfer) {
        var draft by remember { mutableStateOf("") }
        var previewing by remember { mutableStateOf(false) }
        LpDialog(onDismiss = { if (!previewing) showImportTransfer = false }, title = "导入搬迁口令") {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.x10)) {
                Dim3("粘贴以 LPSYNC1: 开头的搬迁口令，预览确认后才会合并账号。")
                LpField(draft, { draft = it }, "LPSYNC1:...", lines = 4)
                LpButton(
                    text = "从剪贴板粘贴",
                    onClick = {
                        val pasted = readClipboardText(ctx).trim()
                        if (pasted.isEmpty()) app.toast("剪贴板是空的", ToastKind.Info)
                        else draft = pasted
                    },
                    m = Modifier.fillMaxWidth(),
                    kind = BtnKind.Secondary,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    LpButton("取消", { showImportTransfer = false }, Modifier.weight(1f), BtnKind.Secondary, enabled = !previewing)
                    PrimaryButton(
                        text = "预览导入",
                        loading = previewing,
                        enabled = !previewing && draft.isNotBlank(),
                        onClick = {
                            val text = draft.trim()
                            previewing = true
                            scope.launch {
                                runCatching {
                                    previewAndConfirm(text, "搬迁口令")
                                }.onSuccess {
                                    showImportTransfer = false
                                }.onFailure {
                                    app.report(it)
                                }
                                previewing = false
                            }
                        },
                        m = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
private fun BackupPreviewDialog(
    preview: JsonObject,
    sourceLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (Map<String, Boolean>) -> Unit,
) {
    val c = Lp.colors
    val from = preview.str("from")?.takeIf { it.isNotBlank() } ?: sourceLabel
    val exportTime = preview.long("export_time") ?: 0L
    val accountCount = preview.long("accounts") ?: 0L
    val accountNames = preview.strList("account_names")
    val skippedAccounts = preview.long("skipped_accounts") ?: 0L
    val warnings = preview.strList("warnings")

    val hasAccounts = preview.bool("has_accounts") || accountCount > 0L
    val hasPrefs = preview.bool("has_prefs")
    val hasDanmaku = preview.bool("has_danmaku")
    val hasProxy = preview.bool("has_proxy")
    val hasSyncAccounts = preview.bool("has_sync_accounts")
    val hasCompanion = preview.bool("has_companion")
    val hasTheme = preview.bool("has_theme")

    var selAccounts by remember { mutableStateOf(hasAccounts) }
    var selPrefs by remember { mutableStateOf(hasPrefs) }
    var selDanmaku by remember { mutableStateOf(hasDanmaku) }
    var selProxy by remember { mutableStateOf(hasProxy) }
    var selSyncAccounts by remember { mutableStateOf(hasSyncAccounts) }
    var selCompanion by remember { mutableStateOf(hasCompanion) }
    var selTheme by remember { mutableStateOf(hasTheme) }

    val availableSections = buildList {
        if (hasAccounts) add("accounts" to "服务器账号（$accountCount 台）")
        if (hasPrefs) add("prefs" to "偏好设置")
        if (hasDanmaku) add("danmaku_sources" to "自定义弹幕源")
        if (hasProxy) add("proxy" to "网络代理配置")
        if (hasSyncAccounts) add("sync_accounts" to "第三方同步账号（Trakt / Bangumi）")
        if (hasCompanion) add("companion" to "电视扫码遥控开关")
        if (hasTheme) add("theme" to "主题设置")
    }

    val selectedMap = mapOf(
        "accounts" to (hasAccounts && selAccounts),
        "prefs" to (hasPrefs && selPrefs),
        "danmaku_sources" to (hasDanmaku && selDanmaku),
        "proxy" to (hasProxy && selProxy),
        "sync_accounts" to (hasSyncAccounts && selSyncAccounts),
        "companion" to (hasCompanion && selCompanion),
        "theme" to (hasTheme && selTheme),
    )
    val anySelected = selectedMap.values.any { it }

    LpDialog(onDismiss = onDismiss, title = "确认导入预览") {
        Column(
            Modifier.fillMaxWidth()
                .heightIn(max = 460.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Sp.x10),
        ) {
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(LpRadius.card))
                    .background(c.s2)
                    .padding(Sp.x12),
                verticalArrangement = Arrangement.spacedBy(Sp.x4),
            ) {
                Text("来源：$from", color = c.fg, style = Lp.type.body)
                if (exportTime > 0L) {
                    Text("导出时间：${formatEpochSec(exportTime)}", color = c.fg2, style = Lp.type.metaNum)
                }
                if (skippedAccounts > 0L) {
                    Text("检测到 $skippedAccounts 条损坏账号将被跳过", color = c.warn, style = Lp.type.meta)
                }
                if (accountNames.isNotEmpty()) {
                    val more = if (accountCount > accountNames.size) " 等共 $accountCount 台" else ""
                    Text(
                        "包含服务器：${accountNames.joinToString("、")}$more",
                        color = c.fg2,
                        style = Lp.type.meta,
                    )
                }
            }

            if (warnings.isNotEmpty()) {
                Column(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(LpRadius.card))
                        .background(c.s2)
                        .padding(Sp.x12),
                    verticalArrangement = Arrangement.spacedBy(Sp.x4),
                ) {
                    warnings.forEach { w ->
                        Text("⚠ $w", color = c.warn, style = Lp.type.meta)
                    }
                }
            }

            if (availableSections.isEmpty()) {
                Dim3("这份内容不包含可导入的账号或设置项。")
            } else {
                Text("选择要合并导入的项目（本机已有服务器和活跃项不会被覆盖）：", color = c.fg2, style = Lp.type.meta)
                availableSections.forEach { (key, label) ->
                    val checked = when (key) {
                        "accounts" -> selAccounts
                        "prefs" -> selPrefs
                        "danmaku_sources" -> selDanmaku
                        "proxy" -> selProxy
                        "sync_accounts" -> selSyncAccounts
                        "companion" -> selCompanion
                        "theme" -> selTheme
                        else -> false
                    }
                    fun toggle(v: Boolean) {
                        when (key) {
                            "accounts" -> selAccounts = v
                            "prefs" -> selPrefs = v
                            "danmaku_sources" -> selDanmaku = v
                            "proxy" -> selProxy = v
                            "sync_accounts" -> selSyncAccounts = v
                            "companion" -> selCompanion = v
                            "theme" -> selTheme = v
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth()
                            .pressable({ toggle(!checked) })
                            .padding(vertical = Sp.x2),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { toggle(it) },
                            colors = CheckboxDefaults.colors(checkedColor = c.ok, checkmarkColor = Color.White),
                        )
                        Text(label, color = c.fg, style = Lp.type.meta, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
        Spacer(Modifier.height(Sp.x12))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onDismiss, Modifier.weight(1f), BtnKind.Secondary)
            PrimaryButton(
                text = "确认合并导入",
                enabled = anySelected,
                onClick = { onConfirm(selectedMap) },
                m = Modifier.weight(1f),
            )
        }
    }
}

