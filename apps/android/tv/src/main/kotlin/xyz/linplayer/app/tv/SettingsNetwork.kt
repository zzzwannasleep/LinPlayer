package xyz.linplayer.app.tv

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.Account
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.data.strList
import xyz.linplayer.app.ui.pages.CF_IP_MODES
import xyz.linplayer.app.ui.pages.CfLineItem
import xyz.linplayer.app.ui.pages.CfSpeedResult
import xyz.linplayer.app.ui.pages.extractCfValidateHost
import xyz.linplayer.app.ui.pages.loadCfLines
import xyz.linplayer.app.ui.pages.normalizeCfLineKey
import xyz.linplayer.app.ui.pages.parseCfSpeedResults
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.tv.mihomo.MihomoManager
import xyz.linplayer.app.ui.pages.args
import xyz.linplayer.app.ui.pages.jsonArrayOf

// ---------------------------------------------------------------- 网络

private val ProxyTypes = listOf(
    "不使用" to "none",
    "Mihomo 内核" to "mihomo",
    "HTTP" to "http",
    "HTTPS" to "https",
    "SOCKS5" to "socks5",
    "SOCKS4" to "socks4",
)

@Composable
internal fun NetworkGroup(overlay: Overlay, onOpenMihomo: () -> Unit) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mihomo by MihomoManager.state.collectAsStateWithLifecycle()
    var proxy by remember { mutableStateOf<JsonObject?>(null) }
    var prefetch by remember { mutableStateOf<JsonObject?>(null) }
    var preload by remember { mutableStateOf<JsonObject?>(null) }
    var accounts by remember { mutableStateOf<List<Account>>(emptyList()) }
    LaunchedEffect(Unit) {
        MihomoManager.init(ctx)
        launch { proxy = runCatching { app.call("prefs.getProxy") }.getOrNull().obj() }
        launch { prefetch = runCatching { app.call("prefs.getPrefetchSettings") }.getOrNull().obj() }
        launch { preload = runCatching { app.call("prefs.getPreloadSettings") }.getOrNull().obj() }
        launch { accounts = Account.list(runCatching { app.call("account.listAccounts") }.getOrNull()).filter { (it.kind ?: "emby") == "emby" } }
    }
    fun saveProxy(next: JsonObject) {
        val old = proxy
        proxy = next
        scope.launch { runCatching { app.call("prefs.setProxy", JsonObject(mapOf("config" to next))) }.onFailure { proxy = old; app.report(it) } }
    }
    Column {
        Group("代理")
        val px = proxy
        if (px == null) SkelRows(2) else {
            val rawType = px.str("type") ?: "none"
            val effectiveType = if (mihomo.config.enabled) "mihomo" else rawType
            PanelItem(
                "代理类型",
                value = ProxyTypes.firstOrNull { it.second == effectiveType }?.first ?: effectiveType,
                chevron = true,
                modifier = Modifier.memo("set.pxtype"),
                onClick = {
                    overlay.pick("代理类型", ProxyTypes, effectiveType) { v ->
                        if (v == "mihomo") {
                            if (mihomo.config.subscriptions.isEmpty()) {
                                app.toast("请先在 Mihomo 设置中添加订阅", ToastKind.Info)
                                onOpenMihomo()
                            } else {
                                scope.launch {
                                    MihomoManager.setEnabled(true, app)
                                        .onSuccess {
                                            proxy = runCatching { app.call("prefs.getProxy") }.getOrNull().obj()
                                            app.toast("已启用 Mihomo 内核代理", ToastKind.Ok)
                                        }
                                        .onFailure { app.toast(it.message ?: "启动 Mihomo 失败", ToastKind.Error) }
                                }
                            }
                        } else {
                            scope.launch {
                                if (mihomo.config.enabled) {
                                    MihomoManager.setEnabled(false, app)
                                }
                                saveProxy(JsonObject(px + ("type" to JsonPrimitive(v))))
                            }
                        }
                    }
                },
            )
            if (effectiveType == "mihomo") {
                val primary = mihomo.primaryGroup
                PanelItem(
                    "Mihomo 内核状态",
                    sub = if (mihomo.running) "127.0.0.1:${mihomo.config.mixedPort} · ${mihomoModeLabel(mihomo.config.mode)}"
                    else (mihomo.lastError ?: "正在准备内核…"),
                    value = primary?.now ?: if (mihomo.running) "运行中" else "未就绪",
                    enabled = false,
                )
                PanelItem(
                    "管理 Mihomo 订阅与节点",
                    sub = "前往独立 Mihomo 设置页添加订阅、测速与切换节点",
                    chevron = true,
                    modifier = Modifier.memo("set.pxmihomo"),
                    onClick = onOpenMihomo,
                )
            } else if (rawType != "none") {
                // 代理类型为「不使用」时本组其余项隐藏
                ProxyField("服务器地址", px.str("host") ?: "", "set.pxhost") { saveProxy(JsonObject(px + ("host" to JsonPrimitive(it.trim())))) }
                ProxyField("端口", px.long("port")?.takeIf { it > 0 }?.toString() ?: "", "set.pxport", number = true) {
                    it.trim().toIntOrNull()?.let { n -> saveProxy(JsonObject(px + ("port" to JsonPrimitive(n)))) }
                }
                ProxyField("用户名", px.str("username") ?: "", "set.pxuser") { saveProxy(JsonObject(px + ("username" to JsonPrimitive(it)))) }
                ProxyField("密码", px.str("password") ?: "", "set.pxpass", password = true) { saveProxy(JsonObject(px + ("password" to JsonPrimitive(it)))) }
                val media = px.bool("proxy_media")
                PanelItem("播放流也走代理", switch = media, modifier = Modifier.memo("set.pxmedia"),
                    onClick = { saveProxy(JsonObject(px + ("proxy_media" to JsonPrimitive(!media)))) })
            }
        }
        CfOptimizeSection(overlay)
        Group("多线程加载")
        val pf = prefetch
        if (pf == null) SkelRows(1) else {
            val on = pf.strList("servers")
            if (accounts.isEmpty()) PanelItem("还没有 Emby 服务器", enabled = false)
            accounts.forEach { a ->
                val enabled = a.id in on
                PanelItem(a.name, sub = "多线程预取这台服务器的播放流", switch = enabled, modifier = Modifier.memo("set.pf.${a.id}"), onClick = {
                    val next = if (enabled) on - a.id else on + a.id
                    val old = prefetch
                    prefetch = JsonObject(pf + ("servers" to jsonArrayOf(next)))
                    scope.launch {
                        runCatching { app.call("prefs.setPrefetchSettings", args("servers" to jsonArrayOf(next))) }
                            .onFailure { prefetch = old; app.report(it) }
                    }
                })
            }
        }
        Group("预加载")
        val pl = preload
        if (pl == null) SkelRows(2) else {
            val on = pl.bool("enabled")
            PanelItem("预加载", sub = "进详情页就先把片头拉下来,起播更快", switch = on, modifier = Modifier.memo("set.preload"), onClick = {
                val old = preload
                preload = JsonObject(pl + ("enabled" to JsonPrimitive(!on)))
                scope.launch { runCatching { app.call("prefs.setPreloadSettings", args("enabled" to !on)) }.onFailure { preload = old; app.report(it) } }
            })
            if (on) {
                val sizes = listOf(8L, 16L, 32L, 64L, 128L)
                val cur = pl.long("head_mb") ?: 16L
                PanelItem("头部大小", value = "$cur MB", step = true, modifier = Modifier.memo("set.preloadmb"), onStep = { d ->
                    val next = sizes[(sizes.indexOfFirst { it >= cur }.coerceAtLeast(0) + d).coerceIn(0, sizes.lastIndex)]
                    val old = preload
                    preload = JsonObject(pl + ("head_mb" to JsonPrimitive(next)))
                    scope.launch { runCatching { app.call("prefs.setPreloadSettings", args("head_mb" to next)) }.onFailure { preload = old; app.report(it) } }
                })
            }
        }
    }
}

/** 文本行:右侧一个 200dp 输入框(族 E),提交时机 = 完成键或失焦 —— 每字一次 setProxy 会把半截主机名落盘。 */
@Composable
internal fun ProxyField(label: String, value: String, key: String, number: Boolean = false, password: Boolean = false, onSubmit: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    Row(Modifier.fillMaxWidth().height(tvType.rowH).padding(horizontal = TvSp.x16), verticalAlignment = Alignment.CenterVertically) {
        TvText(label, tvType.body, TvC.fg2, Modifier.weight(1f))
        TvTextField(text, { text = it }, "", 200.dp, Modifier.memo(key), number = number, password = password,
            submitOnBlur = true, onSubmit = { if (it != value) onSubmit(it) })
    }
}

/** CF 优选（按全部线路独立优选，对标 PC 端，适配遥控器焦点操作）。 */
@Composable
private fun CfOptimizeSection(overlay: Overlay) {
    val app = LocalApp.current
    val mem = LocalFocusMemory.current
    val scope = rememberCoroutineScope()

    var lines by remember { mutableStateOf<List<CfLineItem>?>(null) }
    var selectedLineUrl by remember { mutableStateOf("") }
    var ipMode by remember { mutableStateOf("auto") }
    var testing by remember { mutableStateOf(false) }
    var enabling by remember { mutableStateOf(false) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var statusText by remember { mutableStateOf("选择目标线路后开始三阶段直连测速，再按确认启用优选 IP") }
    var results by remember { mutableStateOf<List<CfSpeedResult>>(emptyList()) }

    suspend fun refreshLines(updateIdleStatus: Boolean = true) {
        val next = loadCfLines(app)
        lines = next
        val curKey = normalizeCfLineKey(selectedLineUrl)
        if (curKey.isEmpty() || next.none { normalizeCfLineKey(it.lineUrl) == curKey }) {
            selectedLineUrl = next.firstOrNull { it.active }?.lineUrl
                ?: next.firstOrNull()?.lineUrl
                ?: ""
        }
        if (updateIdleStatus && !testing) {
            val activeCnt = next.count { it.enabled }
            statusText = if (activeCnt == 0) {
                "未启用优选反代 · 选择线路后按确认开始测速"
            } else {
                "已为 $activeCnt 条线路启用 CF 优选反代"
            }
        }
    }

    LaunchedEffect(Unit) {
        refreshLines(updateIdleStatus = true)
    }

    DisposableEffect(Unit) {
        onDispose {
            testJob?.cancel()
        }
    }

    val allLines = lines
    val selectedLine = allLines?.firstOrNull {
        normalizeCfLineKey(it.lineUrl) == normalizeCfLineKey(selectedLineUrl)
    }

    fun startSpeedTest() {
        val target = selectedLine?.lineUrl.orEmpty().trim()
        if (target.isEmpty()) {
            app.toast("请先选择要加速的目标线路", ToastKind.Error)
            return
        }
        testJob?.cancel()
        testing = true
        val host = extractCfValidateHost(target)
        statusText = if (host.isEmpty()) {
            "正在三阶段直连测速 Cloudflare 节点（绕过代理）..."
        } else {
            "正在针对 $host 三阶段直连优选测速（绕过代理）..."
        }
        testJob = scope.launch {
            try {
                val reqPairs = buildList<Pair<String, Any>> {
                    if (host.isNotEmpty()) add("validate_host" to host)
                    add("ip_mode" to ipMode)
                }
                val res = app.call("prefs.cfSpeedTest", args(*reqPairs.toTypedArray()))
                val rows = parseCfSpeedResults(res, limit = 8)
                results = rows
                val best = rows.firstOrNull()
                statusText = if (best != null) {
                    "测速完成（${rows.size} 个节点）：最优 ${best.ip}（${best.speedText} · ${best.latencyMs}ms）"
                } else {
                    "未找到可用节点，请检查网络后重试"
                }
            } catch (_: CancellationException) {
                statusText = "已取消测速"
            } catch (e: Throwable) {
                statusText = e.message?.takeIf { it.isNotBlank() } ?: "测速失败"
                app.report(e)
            } finally {
                testing = false
                testJob = null
            }
        }
    }

    fun enableIp(lineUrl: String, ip: String) {
        val target = lineUrl.trim()
        if (target.isEmpty() || enabling) return
        enabling = true
        scope.launch {
            try {
                runCatching {
                    app.call("prefs.cfProxyEnable", args("line_url" to target, "ip" to ip))
                }.onSuccess { res ->
                    val localUrl = res.obj().str("local").orEmpty()
                    app.toast(
                        if (localUrl.isEmpty()) "已为所选线路启用优选 IP $ip"
                        else "已启用优选 IP $ip（本地出口 $localUrl）",
                        ToastKind.Ok,
                    )
                    app.refreshSession()
                    refreshLines(updateIdleStatus = false)
                }.onFailure { app.report(it) }
            } finally {
                enabling = false
            }
        }
    }

    fun disableLine(lineUrl: String) {
        val target = lineUrl.trim()
        if (target.isEmpty()) return
        scope.launch {
            runCatching {
                app.call("prefs.cfProxyDisable", args("line_url" to target))
            }.onSuccess {
                app.toast("已停用该线路的 CF 优选反代", ToastKind.Ok)
                app.refreshSession()
                refreshLines(updateIdleStatus = true)
                // 当前停用项即将从树上移除，主动把焦点交回测速按钮
                mem.restore("set.cf.test")
            }.onFailure { app.report(it) }
        }
    }

    Group("CF 优选")
    when {
        allLines == null -> SkelRows(2)
        allLines.isEmpty() -> PanelItem("暂无可用线路", sub = "请先添加 Emby 服务器", enabled = false)
        else -> {
            val cur = selectedLine ?: allLines.first()
            val lineSub = if (cur.enabled) {
                "已优选 ${cur.pinnedIp} · ${cur.lineUrl}"
            } else {
                cur.lineUrl
            }
            PanelItem(
                "目标线路",
                value = cur.displayName,
                sub = if (testing) "测速中，请先取消测速再切换线路" else lineSub,
                chevron = true,
                modifier = Modifier.memo("set.cf.line"),
                onClick = {
                    if (testing) {
                        app.toast("测速进行中，请先取消测速再切换线路", ToastKind.Info)
                        return@PanelItem
                    }
                    val opts = allLines.map { item ->
                        val suffix = buildString {
                            if (item.active) append(" · 当前")
                            if (item.enabled) append(" · 已优选 ${item.pinnedIp}")
                        }
                        "${item.displayName}$suffix" to item.lineUrl
                    }
                    overlay.pick("选择目标线路", opts, cur.lineUrl) { chosen ->
                        if (normalizeCfLineKey(chosen) != normalizeCfLineKey(selectedLineUrl)) {
                            selectedLineUrl = chosen
                            results = emptyList()
                        }
                    }
                },
            )
            PanelItem(
                "IP 协议",
                value = CF_IP_MODES.firstOrNull { it.second == ipMode }?.first ?: ipMode,
                sub = if (testing) "测速中不可切换" else null,
                chevron = true,
                modifier = Modifier.memo("set.cf.ipmode"),
                onClick = {
                    if (testing) {
                        app.toast("测速进行中，暂不可切换 IP 协议", ToastKind.Info)
                    } else {
                        overlay.pick("IP 协议", CF_IP_MODES, ipMode) { ipMode = it }
                    }
                },
            )
            PanelItem(
                if (testing) "取消测速" else if (results.isEmpty()) "开始优选测速" else "重新测速",
                value = if (testing) "测速中..." else null,
                sub = statusText,
                modifier = Modifier.memo("set.cf.test"),
                onClick = {
                    if (testing) testJob?.cancel() else startSpeedTest()
                },
            )
            if (cur.enabled && !testing) {
                PanelItem(
                    "停用当前线路优选",
                    sub = "${cur.displayName} · 当前优选 IP ${cur.pinnedIp}",
                    danger = true,
                    modifier = Modifier.memo("set.cf.disable.cur"),
                    onClick = { disableLine(cur.lineUrl) },
                )
            }
            results.forEachIndexed { idx, row ->
                val isPinned = cur.pinnedIp == row.ip
                val coloTag = if (row.colo.isNotEmpty()) " · ${row.colo}" else ""
                PanelItem(
                    "#${idx + 1}  ${row.ip}$coloTag",
                    sub = "延迟 ${row.latencyMs}ms · 速度 ${row.speedText}",
                    value = if (isPinned) "使用中" else "启用",
                    selected = isPinned,
                    modifier = Modifier.memo("set.cf.res.$idx"),
                    onClick = { enableIp(cur.lineUrl, row.ip) },
                )
            }
            val otherEnabled = allLines.filter {
                it.enabled && normalizeCfLineKey(it.lineUrl) != normalizeCfLineKey(cur.lineUrl)
            }
            otherEnabled.forEach { item ->
                val stableKey = normalizeCfLineKey(item.lineUrl).ifEmpty { item.displayName }
                PanelItem(
                    "停用 ${item.displayName}",
                    sub = "已优选 IP ${item.pinnedIp}",
                    danger = true,
                    modifier = Modifier.memo("set.cf.disable.other.$stableKey"),
                    onClick = { disableLine(item.lineUrl) },
                )
            }
        }
    }
}
