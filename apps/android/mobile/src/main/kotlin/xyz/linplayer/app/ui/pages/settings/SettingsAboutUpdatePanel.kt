package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.Dim2
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpDialog
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.LpSheet
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.Sp

// ---------------------------------------------------------------- 关于与更新（合并原更新设置与关于）

private val UpdateNotesMaxHeight = 320.dp

internal val CHANNEL_LABELS = listOf("正式版", "预览版")

internal fun channelLabel(code: String) = if (code == "prerelease") "预览版" else "正式版"

internal fun channelCode(label: String) = if (label == "预览版") "prerelease" else "stable"

internal fun proxyLabel(url: String) =
    url.substringAfter("://").trimEnd('/').ifEmpty { "直连" }

@Composable
internal fun AboutAndUpdatePanel() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val caps by app.caps.collectAsStateWithLifecycle()
    val updateCache by UpdateCheckCache.state.collectAsStateWithLifecycle()
    val pendingApk by PendingInstallState.path.collectAsStateWithLifecycle()

    var checking by remember { mutableStateOf(false) }
    var offer by remember { mutableStateOf<JsonObject?>(null) }

    var channel by remember { mutableStateOf("stable") }
    var auto by remember { mutableStateOf(false) }
    var proxy by remember { mutableStateOf("") }
    var proxies by remember { mutableStateOf<List<String>>(emptyList()) }
    var version by remember { mutableStateOf("") }
    var ignoredVersion by remember { mutableStateOf("") }
    var pickChannel by remember { mutableStateOf(false) }
    var editingProxy by remember { mutableStateOf(false) }

    val displayVersion = version.ifEmpty { caps.version }
    val newest = updateCache.update
    val checkError = updateCache.error
    val checked = updateCache.checked
    val isIgnored = updateCache.ignored ||
        (ignoredVersion.isNotBlank() && newest.str("tag") == ignoredVersion)

    fun runManualCheck() {
        if (checking) return
        checking = true
        scope.launch {
            val res = checkUpdateNow(app, force = true)
            checking = false
            res.onSuccess { r ->
                val hasUpd = r.bool("has_update")
                val u = r["update"].obj()
                if (hasUpd && u != null) {
                    offer = u
                } else {
                    app.toast("已经是最新版本（$displayVersion）")
                }
            }.onFailure { err ->
                val msg = formatUpdateError(err, "检查更新失败")
                app.toast("检查失败：$msg", ToastKind.Error)
            }
        }
    }

    LaunchedEffect(Unit) {
        val o = runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj()
        channel = o.str("channel") ?: "stable"
        auto = o.bool("auto_check")
        proxy = o.str("proxy") ?: ""
        proxies = o.strList("proxies")
        version = o.str("current_version") ?: ""
        ignoredVersion = o.str("ignored_version") ?: ""
    }

    fun pushUpdatePrefs(ch: String, on: Boolean, px: String) {
        val undo = Triple(channel, auto, proxy)
        val invalidate = ch != channel || px.trimEnd('/') != proxy.trimEnd('/')
        channel = ch; auto = on; proxy = px
        scope.launch {
            runCatching {
                app.call(
                    "prefs.setUpdateSettings",
                    args("channel" to ch, "auto_check" to on, "proxy" to px),
                )
            }.onSuccess {
                if (invalidate) UpdateCheckCache.reset()
            }.onFailure {
                channel = undo.first; auto = undo.second; proxy = undo.third
                app.report(it)
            }
        }
    }

    val checkStatusText = when {
        checking -> "检查中…"
        checkError != null -> "检查失败"
        newest != null && !isIgnored -> "有新版 ${newest.str("version").orEmpty()}"
        newest != null && isIgnored -> "已忽略 ${newest.str("version").orEmpty()}"
        checked -> "已是最新"
        else -> "轻点检查"
    }
    val checkStatusColor = when {
        checking -> null
        checkError != null -> Lp.colors.bad
        newest != null && !isIgnored -> Lp.colors.ok
        newest != null && isIgnored -> Lp.colors.fg3
        else -> null
    }
    val checkSubText = when {
        checking -> "正在连接发布服务器…"
        checkError != null -> "$checkError（轻点重试）"
        newest != null && !isIgnored -> "轻点重新检查"
        newest != null && isIgnored -> "当前版本已被忽略，轻点可重新检查"
        checked -> "轻点重新检查更新"
        else -> "仅在你点击时联网检查"
    }

    Column {
        GroupLabel("版本")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow("当前版本", value = displayVersion, numericValue = true, arrow = false)
            InsetHairline()
            SettingsRow(
                label = "检查更新",
                value = checkStatusText,
                valueColor = checkStatusColor,
                sub = checkSubText,
                arrow = true,
                onClick = { runManualCheck() },
            )
            if (newest != null) {
                InsetHairline()
                SettingsRow(
                    label = "查看新版本 ${newest.str("version").orEmpty()}",
                    sub = if (isIgnored) "已忽略此版本，仍可查看说明或安装" else "轻点查看更新说明并下载安装",
                    value = if (newest.str("asset_url").isNullOrBlank()) "前往发布页" else "可更新",
                    valueColor = if (isIgnored) Lp.colors.fg3 else Lp.colors.ok,
                    arrow = true,
                    onClick = { offer = newest },
                )
            }
            if (pendingApk != null) {
                InsetHairline()
                SettingsRow(
                    label = "待安装更新",
                    sub = "安装包已就绪，允许安装未知应用后点此继续",
                    value = "重新安装",
                    valueColor = Lp.colors.ok,
                    arrow = true,
                    onClick = {
                        pendingApk?.let { p ->
                            installApkOrRequestPermission(
                                ctx = ctx,
                                path = p,
                                say = { app.toast(it, ToastKind.Info) },
                                onError = { app.toast(it, ToastKind.Error) },
                            )
                        }
                    },
                )
            }
        }

        GroupLabel("更新设置")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "更新渠道",
                sub = "预览版更新频率较高",
                value = channelLabel(channel),
                arrow = true,
                onClick = { pickChannel = true },
            )
            InsetHairline()
            SettingsRow(
                label = "启动时自动检查更新",
                sub = "默认关闭",
                switch = auto,
                onSwitch = { v -> pushUpdatePrefs(channel, v, proxy) },
            )
            InsetHairline()
            SettingsRow(
                label = "GitHub 代理",
                value = proxyLabel(proxy),
                sub = "查版本与下载安装包时使用",
                arrow = true,
                onClick = { editingProxy = true },
            )
            if (ignoredVersion.isNotBlank()) {
                InsetHairline()
                SettingsRow(
                    label = "已忽略版本",
                    value = ignoredVersion.removePrefix("v").removePrefix("V"),
                    sub = "轻点恢复此版本的更新提醒",
                    arrow = true,
                    onClick = {
                        scope.launch {
                            ignoreUpdateVersion(app, "")
                                .onSuccess {
                                    ignoredVersion = ""
                                    app.toast("已恢复更新提醒", ToastKind.Ok)
                                }
                                .onFailure { app.report(it) }
                        }
                    },
                )
            }
        }
    }

    UpdateFlow(
        u = offer,
        onClose = { offer = null },
        onIgnored = { tag -> ignoredVersion = tag },
    )

    if (pickChannel) {
        OptionPickerSheet(
            title = "更新渠道",
            options = CHANNEL_LABELS,
            current = channelLabel(channel),
            onDismiss = { pickChannel = false },
            onPick = { v -> pushUpdatePrefs(channelCode(v), auto, proxy) },
        )
    }

    if (editingProxy) {
        ProxySheet(proxy, proxies, { editingProxy = false }) { px ->
            editingProxy = false
            pushUpdatePrefs(channel, auto, px)
        }
    }
}

@Composable
internal fun UpdateFlow(
    u: JsonObject?,
    onIgnored: (String) -> Unit = {},
    onClose: () -> Unit,
) {
    if (u == null) return
    val app = LocalApp.current
    val ctx = LocalContext.current
    var prog by remember(u) { mutableStateOf<JsonObject?>(null) }
    var downloading by remember(u) { mutableStateOf(false) }
    var waitingPermission by remember(u) { mutableStateOf(false) }
    val pendingApk by PendingInstallState.path.collectAsStateWithLifecycle()

    LaunchedEffect(waitingPermission, pendingApk) {
        if (waitingPermission && pendingApk == null) {
            waitingPermission = false
            onClose()
        }
    }

    val awaitingPerm = waitingPermission && pendingApk != null
    if (awaitingPerm) {
        val stillAwaiting = PendingInstallState.isAwaitingPermission()
        LpDialog({
            PendingInstallState.clear()
            waitingPermission = false
            onClose()
        }, "等待安装权限") {
            Dim2(
                if (stillAwaiting) "请先在系统设置中允许 LinPlayer 安装未知应用，授权返回后将自动继续安装。"
                else "尚未获得「安装未知应用」权限，请前往系统设置开启后再点击「重新安装」。"
            )
            Spacer(Modifier.height(Sp.x16))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("关闭", {
                    PendingInstallState.clear()
                    waitingPermission = false
                    onClose()
                }, Modifier.weight(1f), BtnKind.Secondary)
                PrimaryButton("重新安装", {
                    val p = pendingApk ?: return@PrimaryButton
                    val ok = installApkOrRequestPermission(
                        ctx = ctx,
                        path = p,
                        say = { app.toast(it, ToastKind.Info) },
                        onError = { app.toast(it, ToastKind.Error) },
                    )
                    if (ok && PendingInstallState.peek() == null) {
                        waitingPermission = false
                        onClose()
                    }
                }, Modifier.weight(1f))
            }
        }
        return
    }

    if (!downloading) {
        val mb = (u.long("asset_size") ?: 0L) / 1048576.0
        val tag = u.str("tag")?.trim().orEmpty()
        val assetUrl = u.str("asset_url")?.trim().orEmpty()
        val htmlUrl = u.str("html_url")?.trim().orEmpty()
        val hasAsset = assetUrl.isNotEmpty()
        LpDialog(onClose, "新版本 " + (u.str("version") ?: "")) {
            Column(
                Modifier
                    .heightIn(max = UpdateNotesMaxHeight)
                    .verticalScroll(rememberScrollState()),
            ) {
                Dim2(u.str("notes")?.takeIf { it.isNotBlank() } ?: "这一版没有更新说明。")
            }
            Spacer(Modifier.height(Sp.x12))
            Dim2(
                when {
                    !hasAsset -> "当前版本暂无适合本机的安装包，可前往发布页手动下载。"
                    mb > 0 -> "安装包 %.1f MB，下完会跳到系统安装界面。".format(mb)
                    else -> "下完会跳到系统安装界面。"
                }
            )
            Spacer(Modifier.height(Sp.x16))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
                if (hasAsset) {
                    PrimaryButton("下载并安装", {
                        downloading = true
                        app.bg.launch {
                            runUpdateWithTag(app, ctx, tag = tag.ifEmpty { null }) { prog = it }
                            downloading = false
                            if (PendingInstallState.peek() != null) {
                                waitingPermission = true
                            } else {
                                onClose()
                            }
                        }
                    }, Modifier.weight(1f))
                } else {
                    PrimaryButton("前往发布页下载", {
                        val opened = openReleasePage(ctx, htmlUrl) { app.toast(it, ToastKind.Error) }
                        if (opened) onClose()
                    }, Modifier.weight(1f))
                }
            }
            if (tag.isNotEmpty()) {
                Spacer(Modifier.height(Sp.x8))
                LpButton(
                    text = "忽略此版本",
                    onClick = {
                        app.bg.launch {
                            ignoreUpdateVersion(app, tag)
                                .onSuccess {
                                    onIgnored(tag)
                                    app.toast("已忽略此版本，可在「关于与更新」中恢复", ToastKind.Info)
                                    onClose()
                                }
                                .onFailure { app.report(it) }
                        }
                    },
                    m = Modifier.fillMaxWidth(),
                    kind = BtnKind.Secondary,
                )
            }
        }
        return
    }

    val display = parseUpdateProgress(prog)
    val c = Lp.colors
    LpDialog({}, display.label) {
        if (display.phase == "downloading" && display.percent in 0..100) {
            LinearProgressIndicator(
                progress = { display.percent / 100f },
                modifier = Modifier.fillMaxWidth(),
                color = c.acc,
                trackColor = c.s3,
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = c.acc,
                trackColor = c.s3,
            )
        }
        if (display.detail.isNotEmpty()) {
            Spacer(Modifier.height(Sp.x12))
            Text(
                text = display.detail,
                color = Lp.colors.fg2,
                style = Lp.type.metaNum,
            )
        }
        Spacer(Modifier.height(Sp.x16))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            LpButton(
                "取消",
                { app.bg.launch { cancelUpdate(app) } },
                kind = BtnKind.Secondary,
            )
        }
    }
}

@Composable
private fun ProxySheet(
    init: String,
    picks: List<String>,
    onClose: () -> Unit,
    onSave: (String) -> Unit,
) {
    var draft by remember { mutableStateOf(init) }
    LpSheet(onDismiss = onClose, title = "GitHub 代理") {
        LpField(draft, { draft = it }, "留空 = 直连 GitHub")
        Spacer(Modifier.height(Sp.x12))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            LpPill("直连", selected = draft.isBlank(), onClick = { draft = "" })
            picks.forEach { u ->
                LpPill(
                    text = proxyLabel(u),
                    selected = draft.trimEnd('/') == u.trimEnd('/'),
                    onClick = { draft = u },
                )
            }
        }
        Spacer(Modifier.height(Sp.x20))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
            LpButton("取消", onClose, Modifier.weight(1f), BtnKind.Secondary)
            PrimaryButton("保存", { onSave(draft.trim()) }, Modifier.weight(1f))
        }
        Spacer(Modifier.height(Sp.x8))
    }
}

