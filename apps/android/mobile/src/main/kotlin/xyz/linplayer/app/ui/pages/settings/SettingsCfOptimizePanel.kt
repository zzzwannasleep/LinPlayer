package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpPill
import xyz.linplayer.app.ui.components.PrimaryButton
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.Sp

// ---------------------------------------------------------------- CF 优选（按全部线路粒度，对标 PC 端）

@Composable
internal fun CfOptimizePanel() {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    var lines by remember { mutableStateOf<List<CfLineItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var selectedLineUrl by remember { mutableStateOf("") }
    var ipMode by remember { mutableStateOf("auto") }
    var testing by remember { mutableStateOf(false) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var statusText by remember { mutableStateOf("未启用优选反代 · 请先在下方选择目标线路后测速并一键启用") }
    var results by remember { mutableStateOf<List<CfSpeedResult>>(emptyList()) }

    suspend fun refreshLines(updateIdleStatus: Boolean = true) {
        val next = loadCfLines(app)
        lines = next
        loaded = true
        val curKey = normalizeCfLineKey(selectedLineUrl)
        if (curKey.isEmpty() || next.none { normalizeCfLineKey(it.lineUrl) == curKey }) {
            selectedLineUrl = next.firstOrNull { it.active }?.lineUrl
                ?: next.firstOrNull()?.lineUrl
                ?: ""
        }
        if (updateIdleStatus && !testing) {
            val activeCnt = next.count { it.enabled }
            statusText = if (activeCnt == 0) {
                "未启用优选反代 · 请选择目标线路后测速并一键启用"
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

    val selectedLine = lines.firstOrNull {
        normalizeCfLineKey(it.lineUrl) == normalizeCfLineKey(selectedLineUrl)
    }
    val validateHost = extractCfValidateHost(selectedLine?.lineUrl.orEmpty())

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
                val rows = parseCfSpeedResults(res, limit = 12)
                results = rows
                val best = rows.firstOrNull()
                statusText = if (best != null) {
                    "测速完成（${rows.size} 个节点）：最优 ${best.ip}（${best.speedText} · ${best.latencyMs}ms）"
                } else {
                    "未找到可用节点，请检查网络或切换网络后重试"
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
        if (target.isEmpty()) {
            app.toast("请先选择目标线路", ToastKind.Error)
            return
        }
        scope.launch {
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
            }.onFailure { app.report(it) }
        }
    }

    Column {
        GroupLabel("全部线路（按线路独立优选）")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            when {
                !loaded -> SettingsRow(label = "正在加载线路列表...", arrow = false)
                lines.isEmpty() -> SettingsRow(
                    label = "暂无可用线路",
                    sub = "请先在服务器页添加 Emby 服务器",
                    arrow = false,
                )
                else -> {
                    lines.forEachIndexed { idx, item ->
                        if (idx > 0) InsetHairline()
                        val isSelected = normalizeCfLineKey(item.lineUrl) == normalizeCfLineKey(selectedLineUrl)
                        val titlePrefix = if (isSelected) "● " else ""
                        val activeSuffix = if (item.active) " · 当前" else ""
                        val subText = if (item.enabled) {
                            "已优选 ${item.pinnedIp} · ${item.lineUrl}"
                        } else {
                            item.lineUrl
                        }
                        SettingsRow(
                            label = "$titlePrefix${item.displayName}$activeSuffix",
                            sub = subText,
                            value = if (item.enabled) "已启用" else if (isSelected) "已选中" else null,
                            valueColor = if (item.enabled) c.ok else c.fg2,
                            arrow = false,
                            onClick = { selectedLineUrl = item.lineUrl },
                        )
                    }
                }
            }
        }

        GroupLabel("优选测速")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            Column(Modifier.padding(Sp.x16), verticalArrangement = Arrangement.spacedBy(Sp.x12)) {
                Text(
                    text = if (selectedLine != null) {
                        "目标线路：${selectedLine.displayName}" +
                            if (validateHost.isNotEmpty()) "（校验域名 $validateHost）" else ""
                    } else {
                        "请先在上方选择目标线路"
                    },
                    color = c.fg,
                    style = Lp.type.body,
                )
                Text(
                    text = statusText,
                    color = if (testing) c.ok else c.fg2,
                    style = Lp.type.meta,
                )
                if (testing) {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = c.ok,
                        trackColor = c.s3,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(Sp.x8),
                ) {
                    CF_IP_MODES.forEach { (label, mode) ->
                        LpPill(
                            text = label,
                            selected = ipMode == mode,
                            onClick = { if (!testing) ipMode = mode },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(Sp.x10)) {
                    if (testing) {
                        LpButton(
                            "取消测速",
                            { testJob?.cancel() },
                            Modifier.weight(1f),
                            BtnKind.Secondary,
                        )
                    } else {
                        PrimaryButton(
                            if (results.isEmpty()) "开始测速" else "重新测速",
                            { startSpeedTest() },
                            Modifier.weight(1f),
                            enabled = selectedLine != null,
                        )
                    }
                    if (selectedLine?.enabled == true && !testing) {
                        LpButton(
                            "停用优选",
                            { disableLine(selectedLine.lineUrl) },
                            Modifier.weight(1f),
                            BtnKind.Danger,
                        )
                    }
                }
            }
        }

        if (results.isNotEmpty()) {
            GroupLabel("测速结果（点击节点为所选线路启用）")
            SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                results.forEachIndexed { idx, row ->
                    if (idx > 0) InsetHairline()
                    val isPinned = selectedLine?.pinnedIp == row.ip
                    val coloTag = if (row.colo.isNotEmpty()) " · ${row.colo}" else ""
                    SettingsRow(
                        label = "#${idx + 1}  ${row.ip}$coloTag",
                        sub = "延迟 ${row.latencyMs}ms · 速度 ${row.speedText}",
                        value = if (isPinned) "使用中" else "启用",
                        valueColor = if (isPinned) c.ok else c.fg2,
                        numericValue = false,
                        arrow = false,
                        onClick = {
                            val target = selectedLine?.lineUrl.orEmpty()
                            if (target.isNotEmpty()) enableIp(target, row.ip)
                        },
                    )
                }
            }
        }

        val enabledLines = lines.filter { it.enabled }
        if (enabledLines.isNotEmpty()) {
            GroupLabel("已启用优选的线路（点击停用）")
            SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
                enabledLines.forEachIndexed { idx, item ->
                    if (idx > 0) InsetHairline()
                    SettingsRow(
                        label = item.displayName,
                        sub = "优选 IP ${item.pinnedIp}",
                        value = "停用",
                        valueColor = c.bad,
                        arrow = false,
                        onClick = { disableLine(item.lineUrl) },
                    )
                }
            }
        }
    }
}
