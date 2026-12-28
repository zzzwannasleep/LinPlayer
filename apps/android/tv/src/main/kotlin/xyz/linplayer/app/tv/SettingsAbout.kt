package xyz.linplayer.app.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.tv.kit.PanelGroup
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.tv.mihomo.MihomoManager
import xyz.linplayer.app.ui.pages.args

@Composable
internal fun AboutGroup(overlay: Overlay) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mihomo by MihomoManager.state.collectAsStateWithLifecycle()
    var s by remember { mutableStateOf<JsonObject?>(null) }
    var appProxyType by remember { mutableStateOf("none") }
    var checking by remember { mutableStateOf(false) }
    var checkHint by remember { mutableStateOf<String?>(null) }
    var checkFailed by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        MihomoManager.init(ctx)
        launch { s = runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj() }
        launch { appProxyType = runCatching { app.call("prefs.getProxy") }.getOrNull().obj().str("type") ?: "none" }
    }

    fun updateSettings(patch: JsonObject, onOk: (() -> Unit)? = null) {
        val old = s
        s = JsonObject((s ?: JsonObject(emptyMap())) + patch)
        scope.launch {
            runCatching { app.call("prefs.setUpdateSettings", patch) }
                .onSuccess {
                    runCatching { app.call("prefs.getUpdateSettings") }.getOrNull().obj()?.let { s = it }
                    onOk?.invoke()
                }
                .onFailure {
                    s = old
                    app.report(it)
                }
        }
    }

    val cur = s
    val currentVersion = cur.str("current_version")?.takeIf { it.isNotBlank() } ?: xyz.linplayer.shared.BuildConfig.VERSION_NAME
    Column {
        Group("版本")
        PanelItem("当前版本", value = currentVersion, enabled = false)
        if (cur == null) { SkelRows(3); return@Column }
        val channel = cur.str("channel") ?: "stable"
        val auto = cur.bool("auto_check")
        val proxy = cur.str("proxy")?.trim().orEmpty()
        val presets = cur.strList("proxies")
        val ignoredVer = cur.str("ignored_version")?.trim().orEmpty()
        val hasAppProxy = mihomo.config.enabled || (appProxyType.isNotBlank() && appProxyType != "none")
        val proxyHint = if (hasAppProxy) {
            "已开启软件网络 / Mihomo 代理，更新优先走软件代理直连；未开启或仍超时可配 GitHub 加速镜像"
        } else {
            "未开启软件代理时，可配置 GitHub 加速镜像提升检查与下载成功率"
        }
        val proxyLabel = when {
            proxy.isEmpty() -> "直连"
            else -> runCatching { java.net.URI(proxy).host }.getOrNull()?.takeIf { !it.isNullOrBlank() } ?: proxy
        }

        Group("更新")
        PanelItem(
            "更新渠道",
            value = if (channel == "prerelease") "预览版" else "正式版",
            chevron = true,
            modifier = Modifier.memo("set.channel"),
            onClick = {
                overlay.pick("更新渠道", listOf("正式版" to "stable", "预览版" to "prerelease"), channel) { next ->
                    updateSettings(args("channel" to next))
                }
            },
        )
        PanelItem(
            "自动检查更新",
            sub = "默认关着 —— 这是个会自己联网的行为",
            switch = auto,
            modifier = Modifier.memo("set.autocheck"),
            onClick = { updateSettings(args("auto_check" to !auto)) },
        )
        PanelItem(
            "GitHub 更新代理",
            sub = if (proxy.isEmpty()) proxyHint else "$proxy · $proxyHint",
            value = proxyLabel,
            chevron = true,
            modifier = Modifier.memo("set.updproxy"),
            onClick = {
                overlay.open {
                    UpdateProxyPanel(
                        current = proxy,
                        presets = presets,
                        hasAppProxy = hasAppProxy,
                        onClose = { overlay.close() },
                        onSaved = { saved ->
                            s = JsonObject((s ?: JsonObject(emptyMap())) + ("proxy" to JsonPrimitive(saved)))
                            overlay.close()
                        },
                    )
                }
            },
        )
        if (ignoredVer.isNotEmpty()) {
            PanelItem(
                "恢复此版本提醒",
                sub = "已忽略版本 $ignoredVer，点击后下次自动检查将重新提醒",
                value = ignoredVer,
                modifier = Modifier.memo("set.unignore"),
                onClick = {
                    updateSettings(args("ignored_version" to "")) {
                        app.toast("已恢复版本 $ignoredVer 的更新提醒", ToastKind.Ok)
                    }
                },
            )
        }
        // 三种结果分开说【继承 PC A-5】：检查失败与已是最新严格区分
        PanelItem(
            if (checking) "正在检查…" else "立即检查更新",
            sub = checkHint,
            modifier = Modifier.memo("set.check"),
            onClick = {
                if (checking) return@PanelItem
                checking = true
                checkHint = "正在联系更新服务器…"
                checkFailed = false
                scope.launch {
                    runCatching { app.call("system.checkUpdate", args("force" to true, "variant" to "tv")) }
                        .onSuccess { r ->
                            val o = r.obj()
                            val curVer = o.str("current")?.takeIf { it.isNotBlank() } ?: currentVersion
                            if (o.bool("has_update")) {
                                val u = o?.get("update").obj()
                                val ver = u.str("version")?.takeIf { it.isNotBlank() } ?: u.str("tag").orEmpty()
                                checkFailed = false
                                checkHint = "发现新版本 $ver"
                                if (u != null) {
                                    overlay.open {
                                        UpdateDialog(
                                            u = u,
                                            onClose = { overlay.close() },
                                            onIgnored = { tag ->
                                                s = JsonObject((s ?: JsonObject(emptyMap())) + ("ignored_version" to JsonPrimitive(tag)))
                                                checkHint = "已忽略版本 $tag"
                                            },
                                        )
                                    }
                                } else {
                                    app.toast("发现新版本，但更新信息为空，请稍后重试", ToastKind.Error)
                                }
                            } else {
                                checkFailed = false
                                checkHint = "已是最新版本（$curVer）"
                                app.toast("已经是最新版本（$curVer）", ToastKind.Ok)
                            }
                        }
                        .onFailure { e ->
                            val reason = (e as? xyz.linplayer.app.core.CoreException)?.advice?.takeIf { it.isNotBlank() }
                                ?: e.message?.takeIf { it.isNotBlank() }
                                ?: "网络错误或服务不可达"
                            checkFailed = true
                            checkHint = "检查失败：$reason"
                            app.toast("检查失败：$reason", ToastKind.Error)
                        }
                    checking = false
                }
            },
        )
        if (checkFailed && !checkHint.isNullOrBlank()) {
            TvText(
                checkHint.orEmpty(),
                tvType.meta,
                androidx.compose.ui.graphics.Color(0xFFF28B82),
                Modifier.padding(start = TvSp.x16, end = TvSp.x16, top = TvSp.x2),
                maxLines = 4,
            )
        }
    }
}

@Composable
private fun BoxScope.UpdateProxyPanel(
    current: String,
    presets: List<String>,
    hasAppProxy: Boolean,
    onClose: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var custom by remember(current) { mutableStateOf(current) }
    var saving by remember { mutableStateOf(false) }
    var errMsg by remember { mutableStateOf<String?>(null) }

    fun saveProxy(raw: String) {
        if (saving) return
        val clean = raw.trim()
        saving = true
        errMsg = null
        scope.launch {
            runCatching { app.call("prefs.setUpdateSettings", args("proxy" to clean)) }
                .onSuccess {
                    saving = false
                    app.toast(if (clean.isEmpty()) "已切换为直连" else "已保存 GitHub 更新代理", ToastKind.Ok)
                    onSaved(clean)
                }
                .onFailure { e ->
                    saving = false
                    val msg = (e as? xyz.linplayer.app.core.CoreException)?.advice?.takeIf { it.isNotBlank() }
                        ?: e.message?.takeIf { it.isNotBlank() }
                        ?: "代理地址校验失败"
                    errMsg = msg
                    app.toast(msg, ToastKind.Error)
                }
        }
    }

    TvSidePanel("GitHub 更新代理", onClose) {
        PanelItem(
            "代理说明",
            sub = if (hasAppProxy) {
                "当前已开启软件网络代理或内置 Mihomo 代理，更新将优先走软件代理直连官方 GitHub；如遇超时再选加速镜像。"
            } else {
                "未开启软件代理时，可选择或输入 https:// GitHub 加速镜像，仅用于更新检查与下载（仍强制 SHA-256 校验）。"
            },
            enabled = false,
        )
        PanelGroup("内置预设")
        val isCustomCurrent = current.isNotEmpty() && current !in presets
        PanelItem(
            "直连（不使用镜像）",
            selected = current.isEmpty(),
            check = true,
            focused = current.isEmpty() || isCustomCurrent,
            onClick = { if (!saving) saveProxy("") },
        )
        presets.forEach { preset ->
            PanelItem(
                preset,
                selected = current == preset,
                check = true,
                focused = current == preset,
                onClick = { if (!saving) saveProxy(preset) },
            )
        }
        PanelGroup("自定义地址（仅支持 https://）")
        Box(Modifier.padding(horizontal = TvSp.x6)) {
            TvTextField(
                value = custom,
                onValueChange = { custom = it; errMsg = null },
                placeholder = "https://gh-proxy.com",
                width = 218.dp,
                onSubmit = { if (!saving) saveProxy(it) },
            )
        }
        Spacer(Modifier.height(TvSp.x8))
        Box(Modifier.padding(horizontal = TvSp.x6)) {
            TvButton(
                if (saving) "正在校验保存…" else "应用自定义地址",
                primary = true,
                onClick = { if (!saving) saveProxy(custom) },
            )
        }
        errMsg?.let { msg ->
            Spacer(Modifier.height(TvSp.x8))
            TvText(
                msg,
                tvType.meta,
                androidx.compose.ui.graphics.Color(0xFFF28B82),
                Modifier.padding(horizontal = TvSp.x6),
                maxLines = 4,
            )
        }
    }
}
