package xyz.linplayer.app.tv

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.data.LocalApp
import xyz.linplayer.app.data.ToastKind
import xyz.linplayer.app.data.bool
import xyz.linplayer.app.data.long
import xyz.linplayer.app.data.obj
import xyz.linplayer.app.data.str
import xyz.linplayer.app.tv.kit.PanelItem
import xyz.linplayer.app.tv.kit.TvSp
import xyz.linplayer.app.ui.pages.args

// ---------------------------------------------------------------- 刮削与 AI

private val ScrapeAiModes = listOf(
    "关闭（仅本地规则 + TMDB）" to "off",
    "兜底（规则未识别时调用 AI）" to "fallback",
    "始终（优先使用 AI 辅助识别）" to "always",
)

@Composable
internal fun ScrapeAiGroup(overlay: Overlay) {
    val app = LocalApp.current
    val scope = rememberCoroutineScope()
    var cfg by remember { mutableStateOf<JsonObject?>(null) }
    var refreshingRules by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        cfg = runCatching { app.call("localmedia.getSettings") }.getOrNull().obj()
            ?: args("threads" to 2, "ai_mode" to "fallback", "ai_model_override" to "", "rules_url" to "", "rules_version" to "")
    }

    fun updateSettings(vararg pairs: Pair<String, Any>) {
        val prev = cfg
        val patch = args(*pairs)
        if (prev != null) cfg = JsonObject(prev + patch)
        scope.launch {
            runCatching { app.call("localmedia.setSettings", patch) }
                .onSuccess { res -> res.obj()?.let { cfg = it } }
                .onFailure { e ->
                    cfg = prev
                    app.report(e)
                }
        }
    }

    Column {
        Group("本地与网盘刮削")
        val c = cfg
        if (c == null) {
            SkelRows(4)
        } else {
            val threads = (c.long("threads") ?: 2L).toInt().coerceIn(2, 12)
            val aiMode = c.str("ai_mode")?.takeIf { it in listOf("off", "fallback", "always") } ?: "fallback"
            val modelOverride = c.str("ai_model_override").orEmpty()
            val rulesUrl = c.str("rules_url").orEmpty()
            val rulesVer = c.str("rules_version")?.takeIf { it.isNotBlank() } ?: "内置默认"
            val rulesUpdated = c.long("rules_updated_at")?.takeIf { it > 0 }?.let { ts ->
                SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ts * 1000L))
            }

            PanelItem(
                "扫描并发线程",
                value = "$threads 线程",
                sub = "可调范围 2~12；网盘源建议保持 2~4 以降低风控限流风险",
                step = true,
                modifier = Modifier.memo("set.scrape.threads"),
                onStep = { d ->
                    val next = (threads + d).coerceIn(2, 12)
                    if (next != threads) updateSettings("threads" to next)
                },
                onClick = {
                    val opts = (2..12).map { "$it 线程" to it }
                    overlay.pick("扫描并发线程", opts, threads) { picked ->
                        if (picked != threads) updateSettings("threads" to picked)
                    }
                },
            )

            Group("AI 智能识别")
            PanelItem(
                "AI 刮削模式",
                value = ScrapeAiModes.firstOrNull { it.second == aiMode }?.first ?: aiMode,
                sub = "复用 AI 翻译模型配置；用于非规范命名文件夹的批量片名识别",
                chevron = true,
                modifier = Modifier.memo("set.scrape.aimode"),
                onClick = {
                    overlay.pick("AI 刮削模式", ScrapeAiModes, aiMode) { picked ->
                        if (picked != aiMode) updateSettings("ai_mode" to picked)
                    }
                },
            )
            PanelItem(
                "AI 模型覆盖",
                value = modelOverride.ifBlank { "跟随全局默认" },
                sub = "留空则使用全局 AI 配置中的默认模型（支持手机伴侣输文字）",
                chevron = true,
                modifier = Modifier.memo("set.scrape.aimodel"),
                onClick = {
                    overlay.open {
                        var draft by remember { mutableStateOf(modelOverride) }
                        TvSidePanel("AI 模型覆盖", { overlay.close() }) {
                            Box(Modifier.padding(horizontal = TvSp.x6)) {
                                TvTextField(
                                    draft,
                                    { draft = it },
                                    "如 gpt-4o-mini / deepseek-chat",
                                    218.dp,
                                    Modifier.memo("set.scrape.aimodel.in", initial = true),
                                )
                            }
                            PanelItem("保存", onClick = {
                                overlay.close()
                                updateSettings("ai_model_override" to draft.trim())
                                app.toast("已保存 AI 模型配置", ToastKind.Ok)
                            })
                            if (modelOverride.isNotBlank()) {
                                PanelItem("清空并恢复默认", onClick = {
                                    overlay.close()
                                    updateSettings("ai_model_override" to "")
                                    app.toast("已恢复全局默认模型", ToastKind.Ok)
                                })
                            }
                        }
                    }
                },
            )

            Group("云端规则包")
            PanelItem(
                "当前规则包版本",
                value = rulesVer,
                sub = rulesUpdated?.let { "上次更新：$it" } ?: "用于解析片名、剧集季集号、分辨率与动态范围标签",
                enabled = false,
            )
            PanelItem(
                if (refreshingRules) "正在更新规则包…" else "更新规则包",
                sub = "在线拉取最新命名解析规则，无需升级客户端",
                enabled = !refreshingRules,
                modifier = Modifier.memo("set.scrape.refresh"),
                onClick = {
                    refreshingRules = true
                    scope.launch {
                        runCatching { app.call("localmedia.refreshRules") }
                            .onSuccess { res ->
                                val o = res.obj()
                                val ver = o.str("version").orEmpty()
                                val updated = o.bool("updated")
                                cfg = runCatching { app.call("localmedia.getSettings") }.getOrNull().obj() ?: cfg
                                app.toast(
                                    if (updated) "规则包已更新至 $ver" else "当前已是最新规则包（$ver）",
                                    ToastKind.Ok,
                                )
                            }
                            .onFailure { app.report(it) }
                        refreshingRules = false
                    }
                },
            )
            PanelItem(
                "自定义规则包地址",
                value = rulesUrl.ifBlank { "默认官方源" },
                sub = "留空使用内置默认地址（支持手机伴侣输文字）",
                chevron = true,
                modifier = Modifier.memo("set.scrape.rulesurl"),
                onClick = {
                    overlay.open {
                        var draft by remember { mutableStateOf(rulesUrl) }
                        TvSidePanel("自定义规则包地址", { overlay.close() }) {
                            Box(Modifier.padding(horizontal = TvSp.x6)) {
                                TvTextField(
                                    draft,
                                    { draft = it },
                                    "https://…/rules.json",
                                    218.dp,
                                    Modifier.memo("set.scrape.rulesurl.in", initial = true),
                                )
                            }
                            PanelItem("保存", onClick = {
                                overlay.close()
                                updateSettings("rules_url" to draft.trim())
                                app.toast("已保存规则包地址", ToastKind.Ok)
                            })
                            if (rulesUrl.isNotBlank()) {
                                PanelItem("恢复默认地址", onClick = {
                                    overlay.close()
                                    updateSettings("rules_url" to "")
                                    app.toast("已恢复默认规则包地址", ToastKind.Ok)
                                })
                            }
                        }
                    }
                },
            )
        }
    }
}
