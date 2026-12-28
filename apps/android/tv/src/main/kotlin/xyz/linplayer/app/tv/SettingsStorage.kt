package xyz.linplayer.app.tv

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.fmtSize

// ---------------------------------------------------------------- 存储 / 备份与搬迁 / 关于

private val SecretLabels = mapOf(
    "trakt_token" to "Trakt 令牌",
    "ducklog_token" to "Ducklog 令牌",
    "bangumi_token" to "Bangumi 令牌",
    "proxy_credentials" to "代理账密",
    "ai_api_key" to "AI API Key",
    "calendar_unlock_order" to "爱发电订单号",
    "uhd_danmaku_token" to "UHD 弹幕源 Token",
)

private fun defaultBackupDir(ctx: Context): File {
    val ext = runCatching { ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) }.getOrNull()
        ?: runCatching { ctx.getExternalFilesDir(null) }.getOrNull()
        ?: ctx.filesDir
    return File(ext, "backups").apply { mkdirs() }
}

@Composable
internal fun StorageGroup(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var size by remember { mutableStateOf<Long?>(null) }
    var root by remember { mutableStateOf<String?>(null) }
    var lastExportPath by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        launch { size = runCatching { app.call("system.cacheSize") }.getOrNull().obj().long("bytes") }
        launch { root = runCatching { app.call("system.dataPaths") }.getOrNull().obj().str("root") }
    }
    Column {
        Group("备份与搬迁")
        PanelItem(
            "导出备份 (.lpbak)",
            sub = "双开关（含账号凭据 / 仅设置），自动剥离敏感凭据并显示完整路径",
            chevron = true,
            modifier = Modifier.memo("set.bak.export"),
            onClick = {
                overlay.open {
                    BackupExportPanel(
                        onClose = { overlay.close() },
                        onExported = { path -> if (path.isNotBlank()) lastExportPath = path },
                    )
                }
            },
        )
        PanelItem(
            "导入备份 (.lpbak)",
            sub = "支持路径输入或系统选择器，强制先预览确认并细粒度勾选",
            chevron = true,
            modifier = Modifier.memo("set.bak.import"),
            onClick = {
                overlay.open {
                    BackupImportPanel(
                        initialPath = lastExportPath,
                        onClose = { overlay.close() },
                    )
                }
            },
        )
        PanelItem(
            "搬迁口令 (LPSYNC1:)",
            sub = "导出二维码/口令或粘贴 LPSYNC1: 文本，导入前同样走预览确认",
            chevron = true,
            modifier = Modifier.memo("set.bak.transfer"),
            onClick = {
                overlay.open {
                    TransferCodePanel(onClose = { overlay.close() })
                }
            },
        )
        Group("缓存")
        val s = size
        if (s == null) SkelRows(1) else PanelItem("缓存", value = fmtSize(s) ?: "0 MB", chevron = true, modifier = Modifier.memo("set.cache"), onClick = {
            overlay.open {
                TvConfirm("清空缓存?", "图片和预取缓存会被删除,之后浏览时会重新下载。", "清空", onCancel = { overlay.close() }, onConfirm = {
                    scope.launch {
                        runCatching { app.call("system.clearCache") }.onSuccess { r ->
                            overlay.close()
                            size = r.obj().long("bytes") ?: 0
                            app.toast("已清空 ${fmtSize(r.obj().long("freed_bytes")) ?: ""}".trim(), ToastKind.Ok)
                        }.onFailure { app.report(it) }
                    }
                })
            }
        })
        Group("数据")
        root?.let { PanelItem("数据目录", sub = it, enabled = false) } ?: SkelRows(1)
        // TV 上拿不出日志文件,一键发给开发者是唯一顺手的路
        val ctx = LocalContext.current
        PanelItem("发送日志给开发者", sub = "遇到 bug 点一下就行。服务器地址、账号和令牌会先抹掉",
            modifier = Modifier.memo("set.report"), onClick = {
                scope.launch { xyz.linplayer.app.data.Report.feedback(ctx, app) }
            })
    }
}

@Composable
private fun BoxScope.BackupExportPanel(
    onClose: () -> Unit,
    onExported: (String) -> Unit,
) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = tvType
    var withAccounts by remember { mutableStateOf(false) }
    var withSettings by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var resultPath by remember { mutableStateOf<String?>(null) }
    var resultWarning by remember { mutableStateOf<String?>(null) }
    var resultStripped by remember { mutableStateOf<List<String>>(emptyList()) }
    var resultMeta by remember { mutableStateOf<String?>(null) }

    val safLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            runCatching {
                val r = app.call("prefs.backupExport", args("accounts" to withAccounts, "settings" to withSettings)).obj()
                    ?: error("导出返回为空")
                val content = r.str("content") ?: error("备份内容为空")
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray()) }
                        ?: error("无法写入所选位置")
                }
                resultPath = uri.toString()
                resultWarning = r.str("warning")
                resultStripped = r.strList("stripped_secrets")
                resultMeta = "${r.long("bytes") ?: content.length} 字节" +
                    (r.long("accounts")?.let { " · $it 个账号" } ?: "")
                app.toast("备份已导出", ToastKind.Ok)
            }.onFailure { app.report(it) }
            busy = false
        }
    }

    fun exportToLocalDir() {
        if (!withAccounts && !withSettings) {
            app.toast("请至少勾选一项导出内容", ToastKind.Error)
            return
        }
        busy = true
        scope.launch {
            runCatching {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
                val dir = defaultBackupDir(ctx)
                val outFile = File(dir, "LinPlayer-备份-$stamp.lpbak")
                val r = app.call(
                    "prefs.backupExport",
                    args(
                        "accounts" to withAccounts,
                        "settings" to withSettings,
                        "path" to outFile.absolutePath,
                    ),
                ).obj() ?: error("导出返回为空")
                val savedPath = r.str("path")?.takeIf { it.isNotBlank() } ?: outFile.absolutePath
                resultPath = savedPath
                resultWarning = r.str("warning")
                resultStripped = r.strList("stripped_secrets")
                resultMeta = "${r.long("bytes") ?: 0} 字节" +
                    (r.long("accounts")?.let { " · $it 个账号" } ?: "")
                onExported(savedPath)
                app.toast("备份已导出至应用目录", ToastKind.Ok)
            }.onFailure { app.report(it) }
            busy = false
        }
    }

    TvModalCard("导出备份 (.lpbak)", onClose, width = 540.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
            PanelItem(
                "包含账号凭据",
                sub = "关闭即「仅导出设置」，自动剥离 6 类敏感凭据，可安全分享",
                switch = withAccounts,
                focused = true,
                onClick = { withAccounts = !withAccounts },
            )
            PanelItem(
                "包含软件设置",
                sub = "偏好、自定义弹幕源、主题等（不含 device_id 与 active）",
                switch = withSettings,
                onClick = { withSettings = !withSettings },
            )
            Spacer(Modifier.height(TvSp.x4))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvButton(
                    if (busy) "导出中…" else "导出到应用备份目录",
                    primary = true,
                    enabled = !busy,
                    onClick = { exportToLocalDir() },
                )
                TvButton(
                    "系统选择器导出 (SAF)",
                    enabled = !busy,
                    onClick = {
                        if (!withAccounts && !withSettings) {
                            app.toast("请至少勾选一项导出内容", ToastKind.Error)
                            return@TvButton
                        }
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
                        runCatching { safLauncher.launch("LinPlayer-备份-$stamp.lpbak") }
                            .onFailure { app.toast("此电视未提供系统文件选择器，请使用左侧「导出到应用备份目录」", ToastKind.Info) }
                    },
                )
            }
            if (resultPath != null || resultWarning != null) {
                Column(
                    Modifier.fillMaxWidth().padding(top = TvSp.x8).clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                    verticalArrangement = Arrangement.spacedBy(TvSp.x4),
                ) {
                    resultMeta?.let { TvText("导出完成：$it", t.body, TvC.ok, weight = TvW.semi) }
                    resultPath?.let { TvText("文件路径：$it", t.meta, TvC.fg, maxLines = 4) }
                    resultWarning?.takeIf { it.isNotBlank() }?.let {
                        TvText(it, t.meta, if (withAccounts) TvC.warn else TvC.fg2, maxLines = 3)
                    }
                    if (resultStripped.isNotEmpty()) {
                        val labels = resultStripped.joinToString("、") { SecretLabels[it] ?: it }
                        TvText("已自动剥离：$labels", t.meta, TvC.ok, maxLines = 3)
                    }
                }
            }
        }
    }
}

@Composable
private fun BoxScope.BackupImportPanel(
    initialPath: String,
    onClose: () -> Unit,
) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = tvType

    var pathInput by remember(initialPath) { mutableStateOf(initialPath) }
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<JsonObject?>(null) }
    var sourceContent by remember { mutableStateOf<String?>(null) }
    var sourcePath by remember { mutableStateOf<String?>(null) }
    var importResult by remember { mutableStateOf<String?>(null) }

    fun runPreview(content: String? = null, path: String? = null) {
        if (busy) return
        busy = true
        importResult = null
        scope.launch {
            val req = if (!content.isNullOrBlank()) args("content" to content) else args("path" to path.orEmpty())
            runCatching { app.call("prefs.backupPreview", req).obj() ?: error("预览结果为空") }
                .onSuccess { pv ->
                    sourceContent = content
                    sourcePath = path
                    preview = pv
                }
                .onFailure { app.report(it) }
            busy = false
        }
    }

    val openDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            runCatching {
                val text = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.use { stream ->
                        val bytes = stream.readBytes()
                        if (bytes.size > 16 * 1024 * 1024) error("备份文件超过 16MB 安全上限")
                        String(bytes)
                    } ?: error("无法读取所选文件")
                }
                val pv = app.call("prefs.backupPreview", args("content" to text)).obj() ?: error("预览结果为空")
                sourceContent = text
                sourcePath = null
                preview = pv
            }.onFailure { app.report(it) }
            busy = false
        }
    }

    val pv = preview
    if (pv != null) {
        BackupPreviewConfirmCard(
            preview = pv,
            sourceContent = sourceContent,
            sourcePath = sourcePath,
            onCancel = { preview = null },
            onImported = { msg ->
                preview = null
                importResult = msg
            },
        )
        return
    }

    TvModalCard("导入备份 (.lpbak)", onClose, width = 540.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            TvText("支持输入电视本地路径或从系统选择器读取；导入前强制展示预览与细粒度勾选项。", t.meta, TvC.fg3, maxLines = 2)
            TvText("备份文件路径", t.meta, TvC.fg2)
            TvTextField(
                value = pathInput,
                onValueChange = { pathInput = it },
                placeholder = "/storage/.../LinPlayer-备份.lpbak",
                width = 460.dp,
                onSubmit = { if (it.isNotBlank()) runPreview(path = it.trim()) },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvButton(
                    if (busy) "读取预览中…" else "读取并预览",
                    primary = true,
                    focused = true,
                    enabled = !busy,
                    onClick = {
                        val p = pathInput.trim()
                        if (p.isBlank()) {
                            app.toast("请先输入备份文件路径", ToastKind.Error)
                            return@TvButton
                        }
                        runPreview(path = p)
                    },
                )
                TvButton(
                    "系统选择器选取 (SAF)",
                    enabled = !busy,
                    onClick = {
                        runCatching { openDoc.launch(arrayOf("*/*")) }
                            .onFailure { app.toast("此电视未提供系统文件选择器，请直接在上方输入路径", ToastKind.Info) }
                    },
                )
            }
            importResult?.let { msg ->
                Column(Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12)) {
                    TvText(msg, t.body, TvC.ok, maxLines = 3)
                }
            }
        }
    }
}

@Composable
private fun BoxScope.TransferCodePanel(onClose: () -> Unit) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val t = tvType

    var exportedPayload by remember { mutableStateOf<String?>(null) }
    var exportedWarning by remember { mutableStateOf<String?>(null) }
    var exportedCount by remember { mutableStateOf<Long?>(null) }
    var draftCode by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<JsonObject?>(null) }
    var importResult by remember { mutableStateOf<String?>(null) }

    val pv = preview
    if (pv != null) {
        BackupPreviewConfirmCard(
            preview = pv,
            sourceContent = draftCode.trim(),
            sourcePath = null,
            onCancel = { preview = null },
            onImported = { msg ->
                preview = null
                draftCode = ""
                importResult = msg
            },
        )
        return
    }

    TvModalCard("搬迁口令 (LPSYNC1:)", onClose, width = 560.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TvSp.x8)) {
            TvText("导出账号搬迁口令（可通过手机遥控页或剪贴板传递）", t.meta, TvC.fg3)
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvButton(
                    if (busy) "生成中…" else "生成搬迁口令",
                    primary = exportedPayload == null,
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            runCatching { app.call("prefs.configExportQr").obj() ?: error("返回为空") }
                                .onSuccess { r ->
                                    exportedPayload = r.str("payload")
                                    exportedWarning = r.str("warning")
                                    exportedCount = r.long("count")
                                }
                                .onFailure { app.report(it) }
                            busy = false
                        }
                    },
                )
                if (!exportedPayload.isNullOrBlank()) {
                    TvButton("复制口令", onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("LinPlayer Transfer", exportedPayload))
                        app.toast("已复制到剪贴板", ToastKind.Ok)
                    })
                }
            }
            exportedPayload?.let { payload ->
                Column(
                    Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                    verticalArrangement = Arrangement.spacedBy(TvSp.x6),
                ) {
                    exportedWarning?.takeIf { it.isNotBlank() }?.let {
                        TvText(it, t.meta, TvC.warn, maxLines = 2)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12), verticalAlignment = Alignment.CenterVertically) {
                        if (payload.length <= 2000) QrImage(payload, 128.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TvSp.x4)) {
                            TvText("包含 ${exportedCount ?: 0} 个服务器账号", t.body, TvC.fg, weight = TvW.semi)
                            TvText(payload.take(180) + if (payload.length > 180) "…" else "", t.meta, TvC.fg3, maxLines = 4, mono = true)
                        }
                    }
                }
            }

            Spacer(Modifier.height(TvSp.x4))
            TvText("导入搬迁口令（粘贴 LPSYNC1: 文本，预览确认后再合并）", t.meta, TvC.fg3)
            TvTextField(
                value = draftCode,
                onValueChange = { draftCode = it },
                placeholder = "LPSYNC1:...",
                width = 480.dp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x8)) {
                TvButton("从剪贴板粘贴", onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val txt = cm?.primaryClip?.getItemAt(0)?.text?.toString()?.trim().orEmpty()
                    if (txt.isBlank()) app.toast("剪贴板为空", ToastKind.Info)
                    else { draftCode = txt; app.toast("已粘贴口令文本", ToastKind.Ok) }
                })
                TvButton(
                    if (busy) "解析预览中…" else "解析并预览",
                    primary = true,
                    enabled = !busy,
                    onClick = {
                        val trimmed = draftCode.trim()
                        if (trimmed.isBlank()) {
                            app.toast("请先输入或粘贴 LPSYNC1: 口令", ToastKind.Error)
                            return@TvButton
                        }
                        busy = true
                        scope.launch {
                            runCatching { app.call("prefs.backupPreview", args("content" to trimmed)).obj() ?: error("预览结果为空") }
                                .onSuccess { preview = it }
                                .onFailure { app.report(it) }
                            busy = false
                        }
                    },
                )
            }
            importResult?.let { msg ->
                Column(Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12)) {
                    TvText(msg, t.body, TvC.ok, maxLines = 3)
                }
            }
        }
    }
}

@Composable
private fun BoxScope.BackupPreviewConfirmCard(
    preview: JsonObject,
    sourceContent: String?,
    sourcePath: String?,
    onCancel: () -> Unit,
    onImported: (String) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val t = tvType

    val hasAccounts = preview.bool("has_accounts") || (preview.long("accounts") ?: 0L) > 0L
    val hasPrefs = preview.bool("has_prefs")
    val hasDanmaku = preview.bool("has_danmaku")
    val hasProxy = preview.bool("has_proxy")
    val hasSync = preview.bool("has_sync_accounts")
    val hasCompanion = preview.bool("has_companion")
    val hasTheme = preview.bool("has_theme")

    var selAccounts by remember(preview) { mutableStateOf(hasAccounts) }
    var selPrefs by remember(preview) { mutableStateOf(hasPrefs) }
    var selDanmaku by remember(preview) { mutableStateOf(hasDanmaku) }
    var selProxy by remember(preview) { mutableStateOf(hasProxy) }
    var selSync by remember(preview) { mutableStateOf(hasSync) }
    var selCompanion by remember(preview) { mutableStateOf(hasCompanion) }
    var selTheme by remember(preview) { mutableStateOf(hasTheme) }
    var busy by remember { mutableStateOf(false) }

    val from = preview.str("from")?.takeIf { it.isNotBlank() } ?: "未知来源"
    val expTime = preview.long("export_time") ?: 0L
    val expLabel = if (expTime > 0L) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(expTime * 1000L))
    } else "未记录"
    val accCount = preview.long("accounts") ?: 0L
    val accNames = preview.strList("account_names")
    val warnings = preview.strList("warnings")

    TvModalCard("确认合并导入", onCancel, width = 560.dp) {
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(TvSp.x6)) {
            Column(
                Modifier.fillMaxWidth().clip(TvR.md).background(TvC.surface1).padding(TvSp.x12),
                verticalArrangement = Arrangement.spacedBy(TvSp.x4),
            ) {
                TvText("来源端：$from · 导出时间：$expLabel", t.body, TvC.fg, weight = TvW.semi)
                TvText("合并策略：原位合并，保留本机已有元数据、备用线与当前活跃服务器。", t.meta, TvC.fg2, maxLines = 2)
                if (accNames.isNotEmpty()) {
                    TvText("账号预览（共 $accCount 个）：${accNames.joinToString("、")}", t.meta, TvC.acc, maxLines = 3)
                }
                warnings.forEach { w ->
                    TvText("⚠ $w", t.meta, TvC.warn, maxLines = 3)
                }
            }

            TvText("请选择要恢复的内容（细粒度勾选）", t.meta, TvC.fg3, Modifier.padding(top = TvSp.x4))
            if (hasAccounts) PanelItem("服务器账号（$accCount 个）", switch = selAccounts, onClick = { selAccounts = !selAccounts })
            if (hasPrefs) PanelItem("全局偏好设置", switch = selPrefs, onClick = { selPrefs = !selPrefs })
            if (hasDanmaku) PanelItem("弹幕源", switch = selDanmaku, onClick = { selDanmaku = !selDanmaku })
            if (hasProxy) PanelItem("网络代理配置", switch = selProxy, onClick = { selProxy = !selProxy })
            if (hasSync) PanelItem("第三方同步账号（Trakt / Bangumi）", switch = selSync, onClick = { selSync = !selSync })
            if (hasCompanion) PanelItem("手机扫码遥控开关", switch = selCompanion, onClick = { selCompanion = !selCompanion })
            if (hasTheme) PanelItem("界面主题", switch = selTheme, onClick = { selTheme = !selTheme })

            Spacer(Modifier.height(TvSp.x8))
            Row(horizontalArrangement = Arrangement.spacedBy(TvSp.x12)) {
                TvButton("取消", focused = true, enabled = !busy, onClick = onCancel)
                TvButton(
                    if (busy) "正在合并导入…" else "确认合并导入",
                    primary = true,
                    enabled = !busy,
                    onClick = {
                        val anySettings = selPrefs || selDanmaku || selProxy || selSync || selCompanion || selTheme
                        if (!selAccounts && !anySettings) {
                            app.toast("请至少勾选一项要导入的内容", ToastKind.Error)
                            return@TvButton
                        }
                        busy = true
                        scope.launch {
                            val sections = args(
                                "accounts" to selAccounts,
                                "prefs" to selPrefs,
                                "danmaku_sources" to selDanmaku,
                                "proxy" to selProxy,
                                "sync_accounts" to selSync,
                                "companion" to selCompanion,
                                "theme" to selTheme,
                            )
                            val payload = linkedMapOf<String, JsonElement>(
                                "accounts" to JsonPrimitive(selAccounts),
                                "settings" to JsonPrimitive(anySettings),
                                "sections" to sections,
                            )
                            if (!sourceContent.isNullOrBlank()) payload["content"] = JsonPrimitive(sourceContent)
                            else if (!sourcePath.isNullOrBlank()) payload["path"] = JsonPrimitive(sourcePath)
                            runCatching { app.call("prefs.backupImport", JsonObject(payload)).obj() ?: error("导入返回为空") }
                                .onSuccess { r ->
                                    val imp = r.long("imported") ?: 0L
                                    val sk = r.long("skipped") ?: 0L
                                    val tot = r.long("total") ?: 0L
                                    val sr = r.bool("settings_restored")
                                    val msg = buildString {
                                        append("已合并导入：账号 $imp 个")
                                        if (sk > 0L) append("（跳过损坏 $sk 条）")
                                        append("，现有共 $tot 个。")
                                        if (sr) append("软件设置已还原，重启后全部生效。")
                                    }
                                    app.toast("导入成功", ToastKind.Ok)
                                    onImported(msg)
                                }
                                .onFailure { app.report(it) }
                            busy = false
                        }
                    },
                )
            }
        }
    }
}
