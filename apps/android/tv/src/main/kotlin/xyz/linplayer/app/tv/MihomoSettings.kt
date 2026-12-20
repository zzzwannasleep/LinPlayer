package xyz.linplayer.app.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.tv.kit.PanelGroup
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.TvButton
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvR
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.TvW
import xyz.linplayer.app.tv.kit.tvType
import xyz.linplayer.app.tv.mihomo.MihomoGroup
import xyz.linplayer.app.tv.mihomo.MihomoLanReceiver
import xyz.linplayer.app.tv.mihomo.MihomoManager
import xyz.linplayer.app.tv.mihomo.MihomoSubscription
import xyz.linplayer.app.tv.mihomo.MihomoUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val MihomoModes = listOf(
    "规则模式 (Rule)" to "rule",
    "全局模式 (Global)" to "global",
    "直连模式 (Direct)" to "direct",
)

private val MihomoPortPresets = listOf(
    "17890（推荐）" to "17890",
    "7890" to "7890",
    "27890" to "27890",
)

internal fun mihomoModeLabel(mode: String): String = when (mode.lowercase()) {
    "global" -> "全局模式"
    "direct" -> "直连模式"
    else -> "规则模式"
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    val tb = gb / 1024.0
    return when {
        tb >= 1.0 -> String.format(Locale.US, "%.2f TB", tb)
        gb >= 1.0 -> String.format(Locale.US, "%.1f GB", gb)
        mb >= 1.0 -> String.format(Locale.US, "%.0f MB", mb)
        else -> String.format(Locale.US, "%.0f KB", kb)
    }
}

private fun formatSubMeta(sub: MihomoSubscription): String {
    val parts = ArrayList<String>()
    if (sub.nodeCount > 0) parts.add("${sub.nodeCount} 个节点")
    if (sub.total > 0L) {
        val used = (sub.upload + sub.download).coerceAtLeast(0L)
        parts.add("已用 ${formatBytes(used)} / ${formatBytes(sub.total)}")
    }
    if (sub.expire > 0L) {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        parts.add("到期 ${fmt.format(Date(sub.expire * 1000L))}")
    } else if (sub.updatedAt > 0L) {
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        parts.add("更新于 ${fmt.format(Date(sub.updatedAt))}")
    }
    return parts.joinToString(" · ").ifEmpty { sub.url }
}

/**
 * TV 端独立的「Mihomo」设置页内容：
 * 内核状态概览 + 启停总控 + 模式/端口设置 + 订阅管理（遥控器输入/手机扫码传订阅）+ 策略组与节点选择/测速 + 内核日志。
 */
@Composable
fun MihomoGroup(overlay: Overlay) {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by MihomoManager.state.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        MihomoManager.init(ctx)
        MihomoManager.refreshLogs(app)
        if (MihomoManager.state.value.running) {
            MihomoManager.refreshProxies()
        }
    }

    val cfg = state.config
    val primaryGroup = state.primaryGroup

    Column {
        MihomoStatusBanner(state)

        MihomoSectionHeading("内核与代理")
        PanelItem(
            "启用 Mihomo 代理",
            sub = when {
                !state.kernelAvailable -> "当前安装包未包含内置 Mihomo 内核 (libmihomo.so)"
                state.starting -> "正在启动 Mihomo 内核并连接控制器…"
                state.running -> "运行中 · TV 端全部请求与播放流已走 127.0.0.1:${cfg.mixedPort}"
                cfg.subscriptions.isEmpty() -> "可先开启或添加订阅，开启后自动接管 TV 端网络代理"
                else -> "开启后启动内置 Mihomo 内核并将 TV 端流量接入本地混合端口"
            },
            switch = cfg.enabled,
            enabled = state.kernelAvailable && !state.starting,
            modifier = Modifier.memo("set.mh.enable"),
            onClick = {
                val target = !cfg.enabled
                scope.launch {
                    MihomoManager.setEnabled(target, app)
                        .onSuccess {
                            app.toast(if (target) "Mihomo 代理已开启" else "Mihomo 代理已关闭", ToastKind.Ok)
                        }
                        .onFailure { app.toast(it.message ?: "操作失败", ToastKind.Error) }
                }
            },
        )
        PanelItem(
            "代理模式",
            sub = "规则模式按分流规则走代理，全局模式所有流量走节点，直连模式不走代理",
            value = mihomoModeLabel(cfg.mode),
            chevron = true,
            modifier = Modifier.memo("set.mh.mode"),
            onClick = {
                overlay.pick("代理模式", MihomoModes, cfg.mode) { next ->
                    scope.launch {
                        MihomoManager.setMode(next)
                            .onSuccess { app.toast("已切换为${mihomoModeLabel(next)}", ToastKind.Ok) }
                            .onFailure { app.toast(it.message ?: "切换失败", ToastKind.Error) }
                    }
                }
            },
        )
        PanelItem(
            "播放流走 Mihomo 代理",
            sub = "关闭后仅 API、封面、字幕与弹幕走代理，视频直连播放",
            switch = cfg.proxyMedia,
            modifier = Modifier.memo("set.mh.media"),
            onClick = {
                scope.launch {
                    MihomoManager.updateOptions(proxyMedia = !cfg.proxyMedia, app = app)
                        .onFailure { app.toast(it.message ?: "更新失败", ToastKind.Error) }
                }
            },
        )
        PanelItem(
            "本地混合端口",
            sub = "HTTP / SOCKS5 混合监听端口（默认 17890）",
            value = cfg.mixedPort.toString(),
            chevron = true,
            modifier = Modifier.memo("set.mh.port"),
            onClick = {
                overlay.open {
                    MihomoPortPanel(
                        currentPort = cfg.mixedPort,
                        onClose = { overlay.close() },
                        onApply = { port ->
                            overlay.close()
                            scope.launch {
                                MihomoManager.updateOptions(mixedPort = port, app = app)
                                    .onSuccess { app.toast("混合端口已更新为 $port", ToastKind.Ok) }
                                    .onFailure { app.toast(it.message ?: "端口更新失败", ToastKind.Error) }
                            }
                        },
                    )
                }
            },
        )
        PanelItem(
            "允许局域网连接",
            sub = "允许同局域网其他设备连接此电视的 Mihomo 代理端口",
            switch = cfg.allowLan,
            modifier = Modifier.memo("set.mh.lan"),
            onClick = {
                scope.launch {
                    MihomoManager.updateOptions(allowLan = !cfg.allowLan, app = app)
                        .onFailure { app.toast(it.message ?: "更新失败", ToastKind.Error) }
                }
            },
        )

        MihomoSectionHeading("订阅管理")
        PanelItem(
            "添加订阅",
            sub = "支持 Clash / Mihomo YAML 及节点订阅，支持手机扫码发送链接到电视",
            chevron = true,
            modifier = Modifier.memo("set.mh.addsub"),
            onClick = {
                overlay.open {
                    AddSubscriptionPanel(
                        onClose = { overlay.close() },
                        onAdded = { sub ->
                            overlay.close()
                            app.toast("已添加订阅「${sub.name}」", ToastKind.Ok)
                        },
                    )
                }
            },
        )
        if (cfg.subscriptions.isEmpty()) {
            PanelItem(
                "暂无订阅",
                sub = "点击上方「添加订阅」导入订阅链接后即可选择节点",
                enabled = false,
            )
        } else {
            cfg.subscriptions.forEach { sub ->
                val isActive = sub.id == cfg.activeSubId
                PanelItem(
                    sub.name,
                    sub = formatSubMeta(sub),
                    value = if (isActive) "当前使用" else null,
                    selected = isActive,
                    check = isActive,
                    chevron = !isActive,
                    modifier = Modifier.memo("set.mh.sub.${sub.id}"),
                    onClick = {
                        overlay.open {
                            SubscriptionActionPanel(
                                sub = sub,
                                isActive = isActive,
                                onClose = { overlay.close() },
                            )
                        }
                    },
                )
            }
        }

        MihomoSectionHeading("节点选择")
        if (!state.running) {
            PanelItem(
                "内核未运行",
                sub = if (cfg.subscriptions.isEmpty()) "请先添加订阅并开启 Mihomo 代理"
                else "开启上方「启用 Mihomo 代理」后即可查看策略组并选择节点",
                enabled = false,
            )
        } else {
            PanelItem(
                "刷新节点与策略组",
                sub = if (primaryGroup != null) "当前主策略组「${primaryGroup.name}」→ ${primaryGroup.now}"
                else "从本地 Mihomo 控制器重新拉取全部策略组与节点",
                value = if (state.groups.isNotEmpty()) "${state.groups.size} 组" else null,
                modifier = Modifier.memo("set.mh.refresh"),
                onClick = {
                    scope.launch {
                        runCatching {
                            MihomoManager.api.updateProxyProviders()
                            MihomoManager.refreshProxies().getOrThrow()
                        }.onSuccess { snap ->
                            app.toast("已刷新 ${snap.groups.size} 个策略组", ToastKind.Ok)
                        }.onFailure {
                            app.toast(it.message ?: "刷新失败", ToastKind.Error)
                        }
                    }
                },
            )
            if (state.groups.isEmpty()) {
                PanelItem("未检测到策略组", sub = "请确认当前订阅包含有效的 proxies / proxy-groups", enabled = false)
            } else {
                state.groups.forEach { group ->
                    val nowNode = state.nodes[group.now]
                    val delayTag = nowNode?.delayMs?.let { " · ${it}ms" }.orEmpty()
                    val groupTypeTag = when {
                        group.type.equals("Selector", true) -> "手动选择"
                        group.type.equals("URLTest", true) -> "自动测速"
                        group.type.equals("Fallback", true) -> "故障转移"
                        group.type.equals("LoadBalance", true) -> "负载均衡"
                        else -> group.type
                    }
                    PanelItem(
                        group.name,
                        sub = "$groupTypeTag · ${group.all.size} 个节点",
                        value = "${group.now}$delayTag",
                        chevron = true,
                        modifier = Modifier.memo("set.mh.grp.${group.name}"),
                        onClick = {
                            overlay.open {
                                NodePickerPanel(
                                    groupName = group.name,
                                    onClose = { overlay.close() },
                                )
                            }
                        },
                    )
                }
            }
        }

        MihomoSectionHeading("诊断与维护")
        PanelItem(
            "重启 Mihomo 内核",
            sub = "重新生成运行配置并重建代理连接",
            enabled = state.kernelAvailable && !state.starting && cfg.enabled,
            modifier = Modifier.memo("set.mh.restart"),
            onClick = {
                scope.launch {
                    MihomoManager.restart(app)
                        .onSuccess { app.toast("Mihomo 内核已重启", ToastKind.Ok) }
                        .onFailure { app.toast(it.message ?: "重启失败", ToastKind.Error) }
                }
            },
        )
        PanelItem(
            "内核运行日志",
            sub = "查看最近 ${state.logs.size} 条 Mihomo 输出，便于排查订阅或连通性问题",
            value = "${state.logs.size} 条",
            chevron = true,
            modifier = Modifier.memo("set.mh.logs"),
            onClick = {
                overlay.open {
                    MihomoLogsPanel(onClose = { overlay.close() })
                }
            },
        )
    }
}

@Composable
private fun MihomoSectionHeading(title: String) {
    TvText(title, tvType.meta, TvC.fg3, Modifier.padding(top = TvSp.x12, bottom = TvSp.x6))
}

@Composable
private fun MihomoStatusBanner(state: MihomoUiState) {
    val cfg = state.config
    val dotColor = when {
        !state.kernelAvailable || state.lastError != null -> Color(0xFFEF6C6C)
        state.starting -> Color(0xFFE8B959)
        state.running -> Color(0xFF5AD48A)
        else -> TvC.fg3
    }
    val statusText = when {
        !state.kernelAvailable -> "缺少内核文件"
        state.starting -> "正在启动…"
        state.running -> "运行中"
        else -> "未启动"
    }
    val primary = state.primaryGroup
    val subLine = buildList {
        state.activeSub?.let { add("订阅: ${it.name}") } ?: add("未选择订阅")
        if (state.running) {
            add("端口: ${cfg.mixedPort}")
            add(mihomoModeLabel(cfg.mode))
            primary?.let { add("当前: ${it.now}") }
        }
    }.joinToString("  ·  ")

    Column(
        Modifier
            .fillMaxWidth()
            .padding(bottom = TvSp.x8)
            .clip(TvR.lg)
            .background(TvC.surface1)
            .border(1.dp, TvC.line, TvR.lg)
            .padding(horizontal = TvSp.x16, vertical = TvSp.x12),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).clip(CircleShape).background(dotColor))
            Spacer(Modifier.width(TvSp.x8))
            TvText("Mihomo 内核 · $statusText", tvType.title, TvC.fg, weight = TvW.semi)
            state.kernelVersion?.takeIf { state.running }?.let { ver ->
                Spacer(Modifier.width(TvSp.x8))
                TvText(ver, tvType.meta, TvC.acc)
            }
        }
        Spacer(Modifier.height(TvSp.x4))
        TvText(subLine, tvType.meta, TvC.fg2, maxLines = 2)
        state.lastError?.takeIf { it.isNotBlank() }?.let { err ->
            Spacer(Modifier.height(TvSp.x6))
            TvText("最近错误: $err", tvType.meta, Color(0xFFF28B82), maxLines = 3)
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.AddSubscriptionPanel(
    onClose: () -> Unit,
    onAdded: (MihomoSubscription) -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(0) } // 0 = 手机扫码发送, 1 = 遥控器直接输入
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var lanUrl by remember { mutableStateOf<String?>(null) }

    fun submit(subName: String, subUrl: String) {
        if (busy) return
        val clean = subUrl.trim()
        if (!clean.startsWith("http://", true) && !clean.startsWith("https://", true)) {
            statusMsg = "请输入 http:// 或 https:// 开头的订阅链接"
            return
        }
        busy = true
        statusMsg = "正在拉取并校验订阅配置…"
        scope.launch {
            MihomoManager.addSubscription(subName, clean, app, activate = true)
                .onSuccess { sub ->
                    busy = false
                    onAdded(sub)
                }
                .onFailure { e ->
                    busy = false
                    statusMsg = e.message ?: "订阅拉取失败"
                }
        }
    }

    // 仅在扫码模式下启动临时局域网接收器，退出面板或切模式立即释放端口
    DisposableEffect(mode) {
        val rx = if (mode == 0) {
            MihomoLanReceiver { rxName, rxUrl ->
                scope.launch { submit(rxName, rxUrl) }
            }.also { lanUrl = it.start() }
        } else {
            lanUrl = null
            null
        }
        onDispose { rx?.stop() }
    }

    TvSidePanel("添加 Mihomo 订阅", onClose) {
        PanelGroup("导入方式")
        PanelItem(
            "手机扫码发送链接（推荐）",
            sub = "手机与电视在同一 Wi-Fi 下扫码粘贴长订阅地址，免遥控器打字",
            selected = mode == 0,
            check = true,
            focused = mode == 0,
            onClick = { mode = 0 },
        )
        PanelItem(
            "遥控器手动输入",
            sub = "直接输入订阅名称与 http(s) 订阅链接",
            selected = mode == 1,
            check = true,
            focused = mode == 1,
            onClick = { mode = 1 },
        )

        if (mode == 0) {
            PanelGroup("微信 / 浏览器扫码")
            val targetUrl = lanUrl
            if (targetUrl != null) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = TvSp.x8),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    QrImage(targetUrl, 176.dp)
                    Spacer(Modifier.height(TvSp.x8))
                    TvText(targetUrl, tvType.meta, TvC.acc)
                    Spacer(Modifier.height(TvSp.x4))
                    TvText("扫码打开网页粘贴订阅链接并提交，电视会自动下载", tvType.meta, TvC.fg3, maxLines = 2)
                }
            } else {
                PanelItem("未获取到局域网 IP", sub = "请确认电视已连接 Wi-Fi 或有线网络，或改用下方手动输入", enabled = false)
            }
        } else {
            PanelGroup("订阅信息")
            TvText("订阅名称（留空则自动识别）", tvType.meta, TvC.fg3, Modifier.padding(horizontal = TvSp.x6, vertical = TvSp.x4))
            Box(Modifier.padding(horizontal = TvSp.x6)) { TvTextField(name, { name = it }, "例如：主力节点", 218.dp) }
            Spacer(Modifier.height(TvSp.x12))
            TvText("订阅地址（Clash / Mihomo / 节点订阅）", tvType.meta, TvC.fg3, Modifier.padding(horizontal = TvSp.x6, vertical = TvSp.x4))
            Box(Modifier.padding(horizontal = TvSp.x6)) { TvTextField(url, { url = it }, "https://...", 218.dp, onSubmit = { if (!busy) submit(name, it) }) }
            Spacer(Modifier.height(TvSp.x12))
            Box(Modifier.padding(horizontal = TvSp.x6)) {
                TvButton(
                    if (busy) "拉取中…" else "拉取并添加订阅",
                    primary = true,
                    onClick = { if (!busy) submit(name, url) },
                )
            }
        }

        statusMsg?.let { msg ->
            Spacer(Modifier.height(TvSp.x12))
            TvText(msg, tvType.meta, if (busy) TvC.acc else Color(0xFFF28B82), maxLines = 4)
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.SubscriptionActionPanel(
    sub: MihomoSubscription,
    isActive: Boolean,
    onClose: () -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    TvSidePanel(sub.name, onClose, back = if (confirmDelete) ({ confirmDelete = false }) else null) {
        if (confirmDelete) {
            PanelItem("确认删除「${sub.name}」？", sub = "将同时移除本地缓存的订阅 YAML 配置文件。", enabled = false)
            PanelItem("取消", focused = true, onClick = { confirmDelete = false })
            PanelItem("确认删除", danger = true, onClick = {
                if (busy) return@PanelItem
                busy = true
                scope.launch {
                    MihomoManager.deleteSubscription(sub.id, app)
                        .onSuccess {
                            app.toast("已删除订阅「${sub.name}」", ToastKind.Ok)
                            onClose()
                        }
                        .onFailure {
                            busy = false
                            app.toast(it.message ?: "删除失败", ToastKind.Error)
                        }
                }
            })
            return@TvSidePanel
        }

        PanelItem("订阅信息", sub = formatSubMeta(sub), enabled = false)
        PanelItem("订阅地址", sub = sub.url, enabled = false)
        PanelGroup("操作")
        if (!isActive) {
            PanelItem("设为当前订阅", focused = true, onClick = {
                if (busy) return@PanelItem
                busy = true
                scope.launch {
                    MihomoManager.activateSubscription(sub.id, app)
                        .onSuccess {
                            app.toast("已切换到「${sub.name}」", ToastKind.Ok)
                            onClose()
                        }
                        .onFailure {
                            busy = false
                            app.toast(it.message ?: "切换失败", ToastKind.Error)
                        }
                }
            })
        }
        PanelItem(
            if (busy) "正在更新订阅…" else "立即更新订阅",
            sub = "重新从远程拉取最新节点与规则配置",
            focused = isActive,
            onClick = {
                if (busy) return@PanelItem
                busy = true
                scope.launch {
                    MihomoManager.updateSubscription(sub.id, app)
                        .onSuccess { u ->
                            app.toast("订阅已更新（${u.nodeCount} 个节点）", ToastKind.Ok)
                            onClose()
                        }
                        .onFailure {
                            busy = false
                            app.toast(it.message ?: "更新失败", ToastKind.Error)
                        }
                }
            },
        )
        PanelGroup("危险")
        PanelItem("删除此订阅", danger = true, chevron = true, onClick = { if (!busy) confirmDelete = true })
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.NodePickerPanel(
    groupName: String,
    onClose: () -> Unit,
) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val state by MihomoManager.state.collectAsStateWithLifecycle()
    val group: MihomoGroup? = state.groups.firstOrNull { it.name == groupName }
    val testing = state.testingGroup == groupName
    var testingNode by remember { mutableStateOf<String?>(null) }

    TvSidePanel(groupName, onClose) {
        if (group == null) {
            PanelItem("策略组已失效（点击关闭）", sub = "请返回重新刷新策略组", focused = true, onClick = onClose)
            return@TvSidePanel
        }
        PanelItem(
            if (testing) "正在测速全部节点…" else "全部节点测速",
            sub = if (group.selectable) "OK 切换节点 · 长按单个节点单独测速"
            else "自动策略组（当前: ${group.now}），点击或长按可测试延迟",
            focused = true,
            onClick = {
                if (testing) return@PanelItem
                scope.launch {
                    val res = MihomoManager.testGroupDelay(group.name)
                    if (res.isEmpty()) app.toast("测速完成，未检测到可用响应", ToastKind.Error)
                    else app.toast("测速完成，${res.size}/${group.all.size} 个节点可用", ToastKind.Ok)
                }
            },
        )
        PanelGroup("节点列表（${group.all.size}）")
        group.all.forEach { nodeName ->
            val node = state.nodes[nodeName]
            val selected = nodeName == group.now
            val delayVal = when {
                testingNode == nodeName -> "测速中…"
                node?.delayMs != null -> "${node.delayMs} ms"
                node != null && !node.alive -> "超时"
                else -> null
            }
            val typeSub = node?.type?.takeIf { it.isNotBlank() }
            PanelItem(
                nodeName,
                sub = typeSub,
                value = delayVal,
                selected = selected,
                check = true,
                onLongClick = {
                    if (testingNode == null) {
                        testingNode = nodeName
                        scope.launch {
                            val ms = MihomoManager.testNodeDelay(nodeName)
                            testingNode = null
                            if (ms != null) app.toast("$nodeName · ${ms}ms", ToastKind.Ok)
                            else app.toast("$nodeName · 测速超时", ToastKind.Error)
                        }
                    }
                },
                onClick = {
                    if (group.selectable) {
                        scope.launch {
                            MihomoManager.selectNode(group.name, nodeName)
                                .onSuccess { app.toast("已切换节点: $nodeName", ToastKind.Ok) }
                                .onFailure { app.toast(it.message ?: "切换失败", ToastKind.Error) }
                        }
                    } else if (testingNode == null) {
                        testingNode = nodeName
                        scope.launch {
                            val ms = MihomoManager.testNodeDelay(nodeName)
                            testingNode = null
                            if (ms != null) app.toast("$nodeName · ${ms}ms", ToastKind.Ok)
                            else app.toast("$nodeName · 测速超时", ToastKind.Error)
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.MihomoPortPanel(
    currentPort: Int,
    onClose: () -> Unit,
    onApply: (Int) -> Unit,
) {
    val app = LocalApp.current
    var custom by remember(currentPort) { mutableStateOf(currentPort.toString()) }
    fun applyCustom(raw: String) {
        val n = raw.trim().toIntOrNull()
        if (n == null || n !in 1024..65000) {
            app.toast("端口需为 1024–65000 之间的数字", ToastKind.Error)
            return
        }
        onApply(n)
    }
    TvSidePanel("本地混合端口", onClose) {
        PanelGroup("常用端口")
        val presetIdx = MihomoPortPresets.indexOfFirst { it.second.toInt() == currentPort }.coerceAtLeast(0)
        MihomoPortPresets.forEachIndexed { idx, (label, portStr) ->
            val p = portStr.toInt()
            PanelItem(
                label,
                selected = currentPort == p,
                check = true,
                focused = idx == presetIdx,
                onClick = { onApply(p) },
            )
        }
        PanelGroup("自定义端口（1024-65000）")
        Box(Modifier.padding(horizontal = TvSp.x6)) {
            TvTextField(custom, { custom = it }, "17890", 218.dp, number = true, onSubmit = { applyCustom(it) })
        }
        Spacer(Modifier.height(TvSp.x8))
        Box(Modifier.padding(horizontal = TvSp.x6)) {
            TvButton("应用自定义端口", primary = true, onClick = { applyCustom(custom) })
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.BoxScope.MihomoLogsPanel(onClose: () -> Unit) {
    val app = LocalApp.current
    val state by MihomoManager.state.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { MihomoManager.refreshLogs(app) }
    TvSidePanel("Mihomo 运行日志", onClose) {
        if (state.logs.isEmpty()) {
            PanelItem("暂无日志（点击关闭）", sub = "启动 Mihomo 内核后这里会显示实时输出", focused = true, onClick = onClose)
        } else {
            state.logs.asReversed().forEachIndexed { idx, line ->
                PanelItem(line, focused = idx == 0, onClick = {})
            }
        }
    }
}
