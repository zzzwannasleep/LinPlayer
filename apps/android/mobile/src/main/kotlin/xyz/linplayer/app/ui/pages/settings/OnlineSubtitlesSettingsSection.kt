package xyz.linplayer.app.ui.pages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.ui.components.BtnKind
import xyz.linplayer.app.ui.components.LpButton
import xyz.linplayer.app.ui.components.LpField
import xyz.linplayer.app.ui.components.LpTag
import xyz.linplayer.app.ui.player.OnlineSubChallengeDialog
import xyz.linplayer.app.ui.player.OnlineSubtitleChallenge
import xyz.linplayer.app.ui.player.OnlineSubtitleConfig
import xyz.linplayer.app.ui.player.OnlineSubtitleSourceStatus
import xyz.linplayer.app.ui.player.parseSubtitleChallenge
import xyz.linplayer.app.ui.player.parseSubtitleConfig
import xyz.linplayer.app.ui.player.verifyStateLabel
import xyz.linplayer.app.ui.theme.Lp
import xyz.linplayer.app.ui.theme.LpIcons
import xyz.linplayer.app.ui.theme.Sp

/**
 * 嵌入「设置 → 播放与字幕」页的「在线字幕」入口卡片。
 */
@Composable
internal fun OnlineSubtitlesSettingsEntryCard(onClick: () -> Unit) {
    val app = LocalApp.current
    var summary by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        val cfg = parseSubtitleConfig(runCatching { app.call("subtitles.getConfig") }.getOrNull().obj())
        if (cfg != null) {
            val enabledCount = cfg.enabledSources.size
            val verifiedCount = cfg.sourceStatuses.count { it.requiresVerify && it.verifyState == "verified" }
            summary = buildList {
                add("已启用 $enabledCount 个源")
                if (verifiedCount > 0) add("$verifiedCount 个已预验证")
            }.joinToString(" · ")
        }
    }

    GroupLabel("在线字幕")
    SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
        SettingsRow(
            label = "在线字幕源与前置验证",
            icon = LpIcons.sub,
            sub = "管理 6 大字幕源开关、SubHD/字幕库提前验证、Token 与镜像地址",
            value = summary,
            arrow = true,
            onClick = onClick,
        )
    }
}

/**
 * 设置页「播放与字幕 → 在线字幕」独立配置子页。
 */
@Composable
internal fun OnlineSubtitlesSettingsPanel() {
    val app = LocalApp.current
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = Lp.colors

    var config by remember { mutableStateOf<OnlineSubtitleConfig?>(null) }
    var loading by remember { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var verifyingSource by remember { mutableStateOf<String?>(null) }
    var activeChallenge by remember { mutableStateOf<OnlineSubtitleChallenge?>(null) }

    // 可编辑表单字段
    var enabledSources by remember { mutableStateOf<Set<String>>(emptySet()) }
    var autoSuggestZh by remember { mutableStateOf(false) }
    var assrtToken by remember { mutableStateOf("") }
    var osApiKey by remember { mutableStateOf("") }
    var osUser by remember { mutableStateOf("") }
    var osPass by remember { mutableStateOf("") }
    var zimukuMirror by remember { mutableStateOf("") }
    var subhdMirror by remember { mutableStateOf("") }

    fun applyConfig(cfg: OnlineSubtitleConfig) {
        config = cfg
        enabledSources = cfg.enabledSources.toSet()
        autoSuggestZh = cfg.autoSuggestZh
        assrtToken = cfg.assrtToken
        osApiKey = cfg.openSubtitlesApiKey
        osUser = cfg.openSubtitlesUser
        osPass = cfg.openSubtitlesPass
        zimukuMirror = cfg.zimukuMirror
        subhdMirror = cfg.subhdMirror
    }

    suspend fun reloadConfig() {
        val raw = runCatching { app.call("subtitles.getConfig") }.getOrNull().obj()
        parseSubtitleConfig(raw)?.let { applyConfig(it) }
        loading = false
    }

    LaunchedEffect(Unit) { reloadConfig() }

    fun pushConfig(
        nextEnabled: Set<String> = enabledSources,
        nextAutoSuggest: Boolean = autoSuggestZh,
        showToast: Boolean = true,
    ) {
        if (saving) return
        saving = true
        scope.launch {
            val payload = JsonObject(
                mapOf(
                    "enabled_sources" to JsonArray(nextEnabled.map { JsonPrimitive(it) }),
                    "assrt_token" to JsonPrimitive(assrtToken.trim()),
                    "opensubtitles_api_key" to JsonPrimitive(osApiKey.trim()),
                    "opensubtitles_user" to JsonPrimitive(osUser.trim()),
                    "opensubtitles_pass" to JsonPrimitive(osPass),
                    "zimuku_mirror" to JsonPrimitive(zimukuMirror.trim()),
                    "subhd_mirror" to JsonPrimitive(subhdMirror.trim()),
                    "auto_suggest_zh" to JsonPrimitive(nextAutoSuggest),
                ),
            )
            runCatching { app.call("subtitles.setConfig", payload).obj() }
                .onSuccess { obj ->
                    parseSubtitleConfig(obj)?.let { applyConfig(it) }
                    if (showToast) app.toast("在线字幕配置已保存", ToastKind.Ok)
                }
                .onFailure { app.report(it) }
            saving = false
        }
    }

    fun startPreVerify(source: String) {
        if (verifyingSource != null) return
        verifyingSource = source
        scope.launch {
            val res = runCatching {
                app.call("subtitles.beginVerify", args("source" to source)).obj()
            }
            verifyingSource = null
            res.onFailure { err ->
                app.toast(err.message ?: "启动验证失败", ToastKind.Error)
            }.onSuccess { obj ->
                val ch = parseSubtitleChallenge(obj?.get("challenge").obj())
                if (ch != null) {
                    activeChallenge = ch
                } else if (obj?.get("verified")?.toString() == "true") {
                    app.toast(obj.str("message")?.takeIf { it.isNotBlank() } ?: "当前验证仍然有效", ToastKind.Ok)
                    reloadConfig()
                } else {
                    app.toast(obj.str("message")?.takeIf { it.isNotBlank() } ?: "未能拉起验证", ToastKind.Error)
                }
            }
        }
    }

    val cfg = config
    val statuses = cfg?.sourceStatuses.orEmpty().ifEmpty {
        listOf(
            OnlineSubtitleSourceStatus("xunlei", "迅雷字幕库", "xunlei" in enabledSources, false, "none", 0L, true, "", ""),
            OnlineSubtitleSourceStatus("assrt", "伪射手 (Assrt)", "assrt" in enabledSources, false, "none", 0L, true, "", ""),
            OnlineSubtitleSourceStatus("opensubtitles", "OpenSubtitles", "opensubtitles" in enabledSources, false, "none", 0L, osApiKey.isNotBlank(), "", ""),
            OnlineSubtitleSourceStatus("shooter", "射手网 (本地哈希)", "shooter" in enabledSources, false, "none", 0L, true, "", ""),
            OnlineSubtitleSourceStatus("subhd", "SubHD", "subhd" in enabledSources, true, "unverified", 0L, true, "", ""),
            OnlineSubtitleSourceStatus("zimuku", "字幕库 (Zimuku)", "zimuku" in enabledSources, true, "unverified", 0L, true, "", ""),
        )
    }

    Column {
        // 自动提示开关
        GroupLabel("智能辅助")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            SettingsRow(
                label = "无中文字幕时自动提示匹配字幕",
                sub = "起播后若当前片源无中文字幕轨，静默搜索高匹配中文字幕并以轻量浮条提示",
                switch = autoSuggestZh,
                onSwitch = { v ->
                    autoSuggestZh = v
                    pushConfig(nextAutoSuggest = v, showToast = false)
                },
            )
        }

        // 6 大字幕源开关与前置验证
        GroupLabel("字幕源与前置验证")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            Text(
                text = "SubHD 与字幕库可在此提前完成验证并持久化 Cookie，看片时免打扰直接下载。",
                color = c.fg3,
                style = Lp.type.meta,
                modifier = Modifier.padding(horizontal = Sp.x16, vertical = Sp.x12),
            )
            statuses.forEach { st ->
                InsetHairline()
                SubtitleSourceStatusRow(
                    status = st,
                    enabled = st.source in enabledSources,
                    verifying = verifyingSource == st.source,
                    onToggle = { on ->
                        val next = if (on) enabledSources + st.source else enabledSources - st.source
                        enabledSources = next
                        pushConfig(nextEnabled = next, showToast = false)
                    },
                    onPreVerify = { startPreVerify(st.source) },
                )
            }
        }

        // 伪射手 Assrt 凭据
        GroupLabel("伪射手 (Assrt)")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            Column(
                Modifier.fillMaxWidth().padding(Sp.x16),
                verticalArrangement = Arrangement.spacedBy(Sp.x10),
            ) {
                Text(
                    text = if (cfg?.usingDefaultAssrtToken != false && assrtToken.isBlank()) {
                        "当前使用内置公开演示 Token（受公共配额限制），建议填入个人 Token 避免 429 限流。"
                    } else {
                        "已配置个人 Assrt Token。"
                    },
                    color = c.fg3,
                    style = Lp.type.meta,
                )
                LpField(
                    value = assrtToken,
                    onChange = { assrtToken = it },
                    placeholder = "留空则使用默认演示 Token",
                    label = "Assrt Token",
                )
                LpButton(
                    text = "前往 assrt.net 获取个人 Token",
                    onClick = {
                        val url = cfg?.assrtTokenUrl ?: "https://assrt.net/usercp.php"
                        if (!openBrowserUrl(ctx, url)) app.toast("无法打开浏览器", ToastKind.Error)
                    },
                    kind = BtnKind.Secondary,
                    icon = LpIcons.globe,
                )
            }
        }

        // OpenSubtitles 凭据
        GroupLabel("OpenSubtitles")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            Column(
                Modifier.fillMaxWidth().padding(Sp.x16),
                verticalArrangement = Arrangement.spacedBy(Sp.x10),
            ) {
                Text(
                    text = "需填入个人 Api-Key 才能搜索与下载；可选填写账号密码以提升每日下载配额。",
                    color = c.fg3,
                    style = Lp.type.meta,
                )
                LpField(
                    value = osApiKey,
                    onChange = { osApiKey = it },
                    placeholder = "OpenSubtitles Api-Key",
                    label = "Api-Key",
                )
                LpField(
                    value = osUser,
                    onChange = { osUser = it },
                    placeholder = "用户名（可选）",
                    label = "账号（可选）",
                )
                LpField(
                    value = osPass,
                    onChange = { osPass = it },
                    placeholder = "密码（可选）",
                    label = "密码（可选）",
                    password = true,
                )
                LpButton(
                    text = "前往 opensubtitles.com 申请 Api-Key",
                    onClick = {
                        val url = cfg?.openSubtitlesKeyUrl ?: "https://www.opensubtitles.com/en/consumers"
                        if (!openBrowserUrl(ctx, url)) app.toast("无法打开浏览器", ToastKind.Error)
                    },
                    kind = BtnKind.Secondary,
                    icon = LpIcons.globe,
                )
            }
        }

        // 自定义镜像地址
        GroupLabel("自定义镜像地址")
        SettingsGroup(Modifier.padding(horizontal = Sp.x16)) {
            Column(
                Modifier.fillMaxWidth().padding(Sp.x16),
                verticalArrangement = Arrangement.spacedBy(Sp.x10),
            ) {
                Text(
                    text = "留空时自动按内置多镜像列表容灾探测；如遇域名变更可在此手动指定。",
                    color = c.fg3,
                    style = Lp.type.meta,
                )
                LpField(
                    value = subhdMirror,
                    onChange = { subhdMirror = it },
                    placeholder = "例如 https://subhd.me",
                    label = "SubHD 自定义镜像",
                )
                LpField(
                    value = zimukuMirror,
                    onChange = { zimukuMirror = it },
                    placeholder = "例如 https://srtku.com",
                    label = "字幕库 (Zimuku) 自定义镜像",
                )
            }
        }

        Spacer(Modifier.height(Sp.x16))
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Sp.x16),
            horizontalArrangement = Arrangement.End,
        ) {
            LpButton(
                text = if (saving) "保存中…" else "保存在线字幕配置",
                onClick = { pushConfig(showToast = true) },
                m = Modifier.fillMaxWidth(),
                kind = BtnKind.Primary,
                enabled = !loading && !saving,
                loading = saving,
                icon = LpIcons.check,
            )
        }
    }

    activeChallenge?.let { ch ->
        OnlineSubChallengeDialog(
            initialChallenge = ch,
            onDismiss = { activeChallenge = null },
            onVerified = { vr ->
                activeChallenge = null
                app.toast(vr.message.ifBlank { "前置验证已完成" }, ToastKind.Ok)
                scope.launch { reloadConfig() }
            },
        )
    }
}

@Composable
private fun SubtitleSourceStatusRow(
    status: OnlineSubtitleSourceStatus,
    enabled: Boolean,
    verifying: Boolean,
    onToggle: (Boolean) -> Unit,
    onPreVerify: () -> Unit,
) {
    val c = Lp.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Sp.x16, vertical = Sp.x10),
        verticalArrangement = Arrangement.spacedBy(Sp.x8),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.x8),
        ) {
            Column(Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Sp.x6),
                ) {
                    Text(
                        text = status.name,
                        color = c.fg,
                        style = Lp.type.body,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (status.requiresVerify) {
                        LpTag(
                            text = verifyStateLabel(status.verifyState),
                            ok = status.verifyState == "verified",
                            danger = status.verifyState == "expired",
                            gold = status.verifyState == "unverified",
                        )
                    }
                }
                val subInfo = buildList {
                    if (status.activeMirror.isNotBlank()) add(status.activeMirror)
                    if (status.verifiedAt > 0L) add("验证于 ${formatEpochSec(status.verifiedAt)}")
                    if (status.message.isNotBlank()) add(status.message)
                }.joinToString(" · ")
                if (subInfo.isNotBlank()) {
                    Text(
                        text = subInfo,
                        color = c.fg3,
                        style = Lp.type.meta,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = Sp.x2),
                    )
                }
            }
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(
                    checkedTrackColor = c.ok,
                    checkedThumbColor = Color.White,
                    uncheckedTrackColor = c.s3,
                    uncheckedThumbColor = c.fg2,
                    uncheckedBorderColor = Color.Transparent,
                ),
            )
        }

        if (status.requiresVerify && (status.source == "subhd" || status.source == "zimuku")) {
            val btnLabel = when {
                verifying -> "拉起验证中…"
                status.source == "subhd" -> if (status.verifyState == "verified") "重新扫码验证" else "提前扫码验证"
                else -> if (status.verifyState == "verified") "重新验证" else "提前验证"
            }
            LpButton(
                text = btnLabel,
                onClick = onPreVerify,
                kind = if (status.verifyState == "verified") BtnKind.Secondary else BtnKind.Primary,
                enabled = !verifying,
                loading = verifying,
                icon = if (status.source == "subhd") LpIcons.qr else LpIcons.check,
            )
        }
    }
}
