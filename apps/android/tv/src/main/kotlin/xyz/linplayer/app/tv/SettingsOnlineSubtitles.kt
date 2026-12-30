package xyz.linplayer.app.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import xyz.linplayer.app.core.CoreException
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.TvC
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.tv.kit.TvText
import xyz.linplayer.app.tv.kit.tvType

private val SettingsSourceOrder = listOf(
    "xunlei",
    "assrt",
    "opensubtitles",
    "shooter",
    "subhd",
    "zimuku",
)

/**
 * TV 设置页「字幕与音轨 → 在线字幕」配置分区。
 *
 * 复用 `Settings*.kt` 一层到底的左栏分类 + 右栏设置项结构：
 * - 无中文字幕自动提示开关（`auto_suggest_zh`）；
 * - 6 大字幕源启停开关 + 验证状态展示（已验证 / 未验证 / 已过期）；
 * - SubHD 提前扫码验证、字幕库提前验证（拉起大屏 [TvOnlineSubChallengeDialog]）；
 * - 伪射手 Assrt Token、OpenSubtitles Api-Key 与可选账号、Zimuku / SubHD 自定义镜像。
 */
@Composable
internal fun OnlineSubtitlesSettingsGroup(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()

    var cfg by remember { mutableStateOf<OnlineSubConfigUi?>(null) }
    var verifyingSource by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        runCatching { callSubtitlesGetConfig(app) }
            .onSuccess { cfg = it }
            .onFailure { app.report(it) }
    }

    LaunchedEffect(Unit) { reload() }

    fun savePatch(patch: Map<String, Any?>, okToast: String? = null) {
        scope.launch {
            runCatching { callSubtitlesSetConfig(app, patch) }
                .onSuccess { updated ->
                    cfg = updated
                    if (!okToast.isNullOrBlank()) app.toast(okToast, ToastKind.Ok)
                }
                .onFailure {
                    app.report(it)
                    reload()
                }
        }
    }

    fun startPreVerify(source: String) {
        if (verifyingSource != null) return
        verifyingSource = source
        scope.launch {
            runCatching { callSubtitlesBeginVerify(app, source, refresh = false) }
                .onSuccess { res ->
                    verifyingSource = null
                    when {
                        res.verified -> {
                            app.toast(res.message.ifBlank { "${sourceDisplayName(source)} 已通过验证" }, ToastKind.Ok)
                            reload()
                        }
                        res.challenge != null -> {
                            overlay.open {
                                TvOnlineSubChallengeDialog(
                                    initialChallenge = res.challenge,
                                    onDismiss = { overlay.close() },
                                    onVerified = {
                                        overlay.close()
                                        scope.launch { reload() }
                                    },
                                )
                            }
                        }
                        else -> {
                            app.toast(res.message.ifBlank { "未能发起验证，请稍后重试" }, ToastKind.Error)
                        }
                    }
                }
                .onFailure { err ->
                    verifyingSource = null
                    app.toast((err as? CoreException)?.advice ?: err.message ?: "发起验证失败", ToastKind.Error)
                }
        }
    }

    val c = cfg
    Group("在线字幕")
    if (c == null) {
        SkelRows(4)
        return
    }

    PanelItem(
        label = "无中文字幕时自动提示匹配字幕",
        sub = "起播检测到当前无中文字幕轨时，静默查询免验证源并在右上角弹出轻量提示条",
        switch = c.autoSuggestZh,
        modifier = Modifier.memo("set.onlinesub.suggest"),
        onClick = {
            val next = !c.autoSuggestZh
            cfg = c.copy(autoSuggestZh = next)
            savePatch(mapOf("auto_suggest_zh" to next))
        },
    )

    Group("在线字幕源与状态")
    val statusMap = c.sourceStatuses.associateBy { it.source }
    SettingsSourceOrder.forEach { srcId ->
        val st = statusMap[srcId]
        val enabled = srcId in c.enabledSources
        val name = st?.name?.ifBlank { sourceDisplayName(srcId) } ?: sourceDisplayName(srcId)
        val subText = buildSourceStatusSummary(srcId, st, c)
        PanelItem(
            label = name,
            sub = subText,
            switch = enabled,
            modifier = Modifier.memo("set.onlinesub.src.$srcId"),
            onClick = {
                val nextSources = if (enabled) {
                    c.enabledSources.filterNot { it == srcId }
                } else {
                    c.enabledSources + srcId
                }
                cfg = c.copy(enabledSources = nextSources)
                savePatch(mapOf("enabled_sources" to nextSources))
            },
        )
    }

    Group("前置验证（看片免打扰）")
    val subhdStatus = statusMap["subhd"]
    val zimukuStatus = statusMap["zimuku"]
    PanelItem(
        label = if (verifyingSource == "subhd") "SubHD · 正在获取二维码…" else "SubHD · 提前扫码验证",
        sub = "大屏展示公众号二维码，手机扫码输入验证码后持久保存会话 Cookie",
        value = verifyStateLabel(subhdStatus?.verifyState ?: "unverified"),
        chevron = true,
        enabled = verifyingSource == null,
        modifier = Modifier.memo("set.onlinesub.verify.subhd"),
        onClick = { startPreVerify("subhd") },
    )
    PanelItem(
        label = if (verifyingSource == "zimuku") "字幕库 Zimuku · 正在获取验证码…" else "字幕库 Zimuku · 提前验证",
        sub = "提前输入一次图形验证码并持久化 Cookie，播放时直接无感搜索下载",
        value = verifyStateLabel(zimukuStatus?.verifyState ?: "unverified"),
        chevron = true,
        enabled = verifyingSource == null,
        modifier = Modifier.memo("set.onlinesub.verify.zimuku"),
        onClick = { startPreVerify("zimuku") },
    )

    Group("凭据与自定义镜像")
    PanelItem(
        label = "伪射手 Assrt Token",
        sub = "获取地址：${c.assrtTokenUrl}（支持手机伴侣页输文字）",
        value = if (c.assrtToken.isBlank()) "内置演示 Token" else "已自定义",
        chevron = true,
        modifier = Modifier.memo("set.onlinesub.assrt"),
        onClick = {
            openSingleFieldEditor(
                overlay = overlay,
                title = "伪射手 Assrt Token",
                initial = c.assrtToken,
                placeholder = "留空使用内置演示 Token",
                hintUrl = c.assrtTokenUrl,
                hintText = "手机扫码打开网页登录即可复制个人 Token，避免公共配额限流",
                onSave = { v -> savePatch(mapOf("assrt_token" to v), "已保存 Assrt Token") },
            )
        },
    )

    PanelItem(
        label = "OpenSubtitles Api-Key",
        sub = "申请地址：${c.openSubtitlesKeyUrl}（支持手机伴侣页输文字）",
        value = if (c.openSubtitlesApiKey.isBlank()) "未配置" else "已配置",
        chevron = true,
        modifier = Modifier.memo("set.onlinesub.oskey"),
        onClick = {
            openSingleFieldEditor(
                overlay = overlay,
                title = "OpenSubtitles Api-Key",
                initial = c.openSubtitlesApiKey,
                placeholder = "填入免费 Api-Key",
                hintUrl = c.openSubtitlesKeyUrl,
                hintText = "手机扫码打开 Consumers 页面申请免费 Api-Key",
                onSave = { v -> savePatch(mapOf("opensubtitles_api_key" to v), "已保存 OpenSubtitles Api-Key") },
            )
        },
    )

    PanelItem(
        label = "OpenSubtitles 账号（可选）",
        sub = "登录账号可提升每日字幕下载配额",
        value = if (c.openSubtitlesUser.isBlank()) "未登录" else c.openSubtitlesUser,
        chevron = true,
        modifier = Modifier.memo("set.onlinesub.osacc"),
        onClick = {
            overlay.open {
                var user by remember { mutableStateOf(c.openSubtitlesUser) }
                var pass by remember { mutableStateOf(c.openSubtitlesPass) }
                TvSidePanel("OpenSubtitles 账号", { overlay.close() }) {
                    Box(Modifier.padding(horizontal = TvSp.x6)) {
                        TvTextField(
                            value = user,
                            onValueChange = { user = it },
                            placeholder = "用户名",
                            width = 218.dp,
                            modifier = Modifier.memo("set.onlinesub.osuser", initial = true),
                        )
                    }
                    Spacer(Modifier.height(TvSp.x6))
                    Box(Modifier.padding(horizontal = TvSp.x6)) {
                        TvTextField(
                            value = pass,
                            onValueChange = { pass = it },
                            placeholder = "密码",
                            width = 218.dp,
                            password = true,
                            modifier = Modifier.memo("set.onlinesub.ospass"),
                        )
                    }
                    PanelItem("保存", onClick = {
                        overlay.close()
                        savePatch(
                            mapOf(
                                "opensubtitles_user" to user.trim(),
                                "opensubtitles_pass" to pass,
                            ),
                            "已保存 OpenSubtitles 账号",
                        )
                    })
                    if (c.openSubtitlesUser.isNotBlank() || c.openSubtitlesPass.isNotBlank()) {
                        PanelItem("清空账号", danger = true, onClick = {
                            overlay.close()
                            savePatch(
                                mapOf("opensubtitles_user" to "", "opensubtitles_pass" to ""),
                                "已清空 OpenSubtitles 账号",
                            )
                        })
                    }
                }
            }
        },
    )

    PanelItem(
        label = "SubHD 自定义镜像",
        sub = "留空自动探测内置镜像列表",
        value = c.subhdMirror.ifBlank { "自动容灾" },
        chevron = true,
        modifier = Modifier.memo("set.onlinesub.subhd.mirror"),
        onClick = {
            openSingleFieldEditor(
                overlay = overlay,
                title = "SubHD 自定义镜像",
                initial = c.subhdMirror,
                placeholder = "https://subhd.me",
                hintUrl = null,
                hintText = "填入完整域名（如 https://subhd.me），留空恢复默认容灾列表",
                onSave = { v -> savePatch(mapOf("subhd_mirror" to v), "已保存 SubHD 镜像") },
            )
        },
    )

    PanelItem(
        label = "字幕库 Zimuku 自定义镜像",
        sub = "留空自动探测内置镜像列表",
        value = c.zimukuMirror.ifBlank { "自动容灾" },
        chevron = true,
        modifier = Modifier.memo("set.onlinesub.zimuku.mirror"),
        onClick = {
            openSingleFieldEditor(
                overlay = overlay,
                title = "字幕库自定义镜像",
                initial = c.zimukuMirror,
                placeholder = "https://srtku.com",
                hintUrl = null,
                hintText = "填入完整域名（如 https://srtku.com），留空恢复默认容灾列表",
                onSave = { v -> savePatch(mapOf("zimuku_mirror" to v), "已保存字幕库镜像") },
            )
        },
    )
}

private fun buildSourceStatusSummary(
    srcId: String,
    st: OnlineSubSourceStatusUi?,
    cfg: OnlineSubConfigUi,
): String {
    val parts = mutableListOf<String>()
    when (srcId) {
        "xunlei" -> parts += "免验证 · 全场景可用"
        "assrt" -> parts += if (cfg.usingDefaultAssrtToken) "使用默认演示 Token（易限流）" else "已配置个人 Token"
        "opensubtitles" -> parts += if (cfg.openSubtitlesApiKey.isBlank()) "需配置 Api-Key" else "已配置 Api-Key"
        "shooter" -> parts += "仅本地视频自动启用"
        "subhd", "zimuku" -> {
            parts += "验证状态：${verifyStateLabel(st?.verifyState ?: "unverified")}"
            st?.activeMirror?.takeIf { it.isNotBlank() }?.let { parts += it }
        }
    }
    st?.message?.takeIf { it.isNotBlank() }?.let { parts += it }
    return parts.joinToString(" · ")
}

private fun openSingleFieldEditor(
    overlay: Overlay,
    title: String,
    initial: String,
    placeholder: String,
    hintUrl: String?,
    hintText: String,
    onSave: (String) -> Unit,
) {
    overlay.open {
        var draft by remember { mutableStateOf(initial) }
        TvSidePanel(title, { overlay.close() }) {
            Box(Modifier.padding(horizontal = TvSp.x6)) {
                TvTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = placeholder,
                    width = 218.dp,
                    modifier = Modifier.memo("set.onlinesub.edit", initial = true),
                    onSubmit = {
                        overlay.close()
                        onSave(it.trim())
                    },
                )
            }
            PanelItem("保存", onClick = {
                overlay.close()
                onSave(draft.trim())
            })
            if (initial.isNotBlank()) {
                PanelItem("清空并恢复默认", onClick = {
                    overlay.close()
                    onSave("")
                })
            }
            if (!hintUrl.isNullOrBlank()) {
                Spacer(Modifier.height(TvSp.x8))
                Row(
                    Modifier.padding(horizontal = TvSp.x12),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    QrImage(hintUrl, 76.dp)
                    Spacer(Modifier.width(TvSp.x8))
                    Column(Modifier.weight(1f)) {
                        TvText(hintText, tvType.meta, TvC.fg2, maxLines = 4)
                        Spacer(Modifier.height(TvSp.x2))
                        TvText(hintUrl, tvType.meta, TvC.fg3, maxLines = 2)
                    }
                }
            } else if (hintText.isNotBlank()) {
                PanelItem(hintText, enabled = false)
            }
        }
    }
}
