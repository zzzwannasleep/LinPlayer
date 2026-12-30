package xyz.linplayer.tvlegacy.ui.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import xyz.linplayer.app.core.Logs
import xyz.linplayer.app.core.Native
import xyz.linplayer.app.core.toJsonObject
import xyz.linplayer.tvlegacy.BuildConfig
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.TvLegacyApp
import xyz.linplayer.tvlegacy.data.UiPrefs
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.data.strList
import xyz.linplayer.tvlegacy.mihomo.MihomoLanReceiver
import xyz.linplayer.tvlegacy.mihomo.MihomoManager
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.QrCodeHelper
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsFragment : BaseTvFragment() {

    private val categories = listOf(
        "播放设置", "在线字幕", "网络与代理", "本地刮削",
        "WebDAV 与云同步", "界面与性能", "插件与扩展", "关于与更新",
    )

    private lateinit var rvCategories: RecyclerView
    private lateinit var rvSettings: RecyclerView
    private lateinit var tvHeading: TextView
    private lateinit var catAdapter: SettingsCategoryAdapter
    private lateinit var rowsAdapter: SettingsRowsAdapter

    private var activeCat = 0
    private var subCfg: JsonObject? = null
    private var scrapeCfg: JsonObject? = null
    private var webdavCfg: JsonObject? = null
    private var webdavStatus: JsonObject? = null
    private var traktObj: JsonObject? = null
    private var bangumiObj: JsonObject? = null
    private var cacheBytes: Long? = null
    private var dataRoot: String? = null
    private var cfStatus: String = "点击测速当前活跃线路"
    private var cfBestIp: String? = null
    private var updateHint: String = "点击检查新版本"
    private var lanReceiver: MihomoLanReceiver? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        MihomoManager.init(requireContext())

        rvCategories = view.findViewById(R.id.rvCategories)
        rvSettings = view.findViewById(R.id.rvSettings)
        tvHeading = view.findViewById(R.id.tvSectionHeading)

        catAdapter = SettingsCategoryAdapter(
            categories = categories,
            onSelect = { idx -> activeCat = idx; renderActiveCategory(); loadSectionData(idx) },
            onRightEdge = { focusRightPane() },
            onLeftEdge = { host?.requestNavRailFocus() },
        )
        rowsAdapter = SettingsRowsAdapter(onLeftEdge = { focusCategoryItem(activeCat) })

        rvCategories.apply { layoutManager = LinearLayoutManager(requireContext()); itemAnimator = null; adapter = catAdapter }
        rvSettings.apply { layoutManager = LinearLayoutManager(requireContext()); itemAnimator = null; adapter = rowsAdapter }

        viewLifecycleOwner.lifecycleScope.launch {
            MihomoManager.state.collect { if (activeCat == 2) renderActiveCategory() }
        }
        renderActiveCategory()
        loadSectionData(activeCat)
        rvCategories.post { focusCategoryItem(activeCat) }
    }

    override fun onDestroyView() { lanReceiver?.stop(); lanReceiver = null; super.onDestroyView() }

    override fun onTvBackPressed(): Boolean =
        if (rvSettings.hasFocus()) { focusCategoryItem(activeCat); true } else false

    private fun focusCategoryItem(index: Int) {
        rvCategories.post { rvCategories.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() ?: rvCategories.requestFocus() }
    }

    private fun focusRightPane() {
        rvSettings.post {
            for (i in 0 until rowsAdapter.itemCount) {
                val vh = rvSettings.findViewHolderForAdapterPosition(i)
                if (vh?.itemView?.isFocusable == true) { vh.itemView.requestFocus(); return@post }
            }
            rvSettings.requestFocus()
        }
    }

    private fun loadSectionData(cat: Int) {
        viewLifecycleOwner.lifecycleScope.launch {
            when (cat) {
                1 -> subCfg = runCatching { appState.call("subtitles.getConfig") }.getOrNull().obj()
                3 -> scrapeCfg = runCatching { appState.call("localmedia.getSettings") }.getOrNull().obj()
                4 -> {
                    webdavCfg = runCatching { appState.call("sync.webdavGetConfig") }.getOrNull().obj()
                    webdavStatus = runCatching { appState.call("sync.webdavStatus") }.getOrNull().obj()
                    traktObj = runCatching { appState.call("sync.traktAccount") }.getOrNull().obj()
                    bangumiObj = runCatching { appState.call("sync.bangumiAccount") }.getOrNull().obj()
                }
                5 -> {
                    cacheBytes = runCatching { appState.call("system.cacheSize") }.getOrNull().obj().long("bytes")
                    dataRoot = runCatching { appState.call("system.dataPaths") }.getOrNull().obj().str("root")
                }
                else -> return@launch
            }
            if (activeCat == cat) renderActiveCategory()
        }
    }

    private fun renderActiveCategory() {
        tvHeading.text = categories.getOrElse(activeCat) { "设置" }
        rowsAdapter.submitList(when (activeCat) {
            0 -> buildPlaybackRows(); 1 -> buildOnlineSubRows(); 2 -> buildNetworkRows(); 3 -> buildScraperRows()
            4 -> buildWebDavSyncRows(); 5 -> buildUiPerfRows(); 6 -> buildPluginRows(); else -> buildAboutRows()
        })
    }

    // ---------------------------------------------------------------- 1. 播放设置

    private fun buildPlaybackRows(): List<SettingRow> {
        val ctx = requireContext()
        val engine = UiPrefs.defaultEngine.value
        val hwdec = UiPrefs.mpvHwdec.value
        return listOf(
            SettingRow.Header("h.pb.core", "播放内核与解码"),
            SettingRow.Choice("pb.engine", "默认播放内核", "ExoPlayer 轻量稳定；libmpv 支持 ASS 特效与全格式",
                when (engine) { UiPrefs.ENGINE_MPV -> "libmpv"; UiPrefs.ENGINE_EXTERNAL -> "外部播放器"; else -> "ExoPlayer" }) {
                showChoiceDialog(ctx, "默认播放内核", listOf("ExoPlayer（推荐）" to UiPrefs.ENGINE_EXO, "libmpv" to UiPrefs.ENGINE_MPV, "外部播放器" to UiPrefs.ENGINE_EXTERNAL), engine) {
                    UiPrefs.setDefaultEngine(ctx, it); renderActiveCategory()
                }
            },
            SettingRow.Choice("pb.hwdec", "libmpv 硬解模式", "老盒子推荐 mediacodec-copy", hwdec) {
                showChoiceDialog(ctx, "libmpv 硬解模式", listOf("mediacodec-copy（推荐）" to UiPrefs.HWDEC_MEDIACODEC_COPY, "mediacodec（直通）" to UiPrefs.HWDEC_MEDIACODEC, "no（纯软解）" to UiPrefs.HWDEC_NO), hwdec) {
                    UiPrefs.setMpvHwdec(ctx, it); renderActiveCategory()
                }
            },
            SettingRow.Toggle("pb.softaudio", "音频软解开关（FFmpeg）", "覆盖 AC3 / EAC3 / DTS / TrueHD 音轨", UiPrefs.audioSoftDecode.value) {
                UiPrefs.setAudioSoftDecode(ctx, it); renderActiveCategory()
            },
            SettingRow.Header("h.pb.ctrl", "播控与弹幕"),
            SettingRow.Toggle("pb.autonext", "剧集自动连播", "当前集结束后自动播放下一集", UiPrefs.tvAutoNext.value) {
                UiPrefs.setTvAutoNext(ctx, it); renderActiveCategory()
            },
            SettingRow.Choice("pb.seek", "快进 / 快退步长", value = "${UiPrefs.tvSeekStep.value} 秒") {
                showChoiceDialog(ctx, "快进步长", listOf(5, 10, 15, 30, 60).map { "$it 秒" to it.toString() }, UiPrefs.tvSeekStep.value.toString()) {
                    UiPrefs.setTvSeekStep(ctx, it.toIntOrNull() ?: 10); renderActiveCategory()
                }
            },
            SettingRow.Choice("pb.dm.max", "弹幕同屏上限", "低端盒子建议 20~40 条", "${UiPrefs.danmakuMaxCount.value} 条") {
                showChoiceDialog(ctx, "弹幕同屏上限", listOf(15, 25, 30, 40, 60, 80).map { "$it 条" to it.toString() }, UiPrefs.danmakuMaxCount.value.toString()) {
                    UiPrefs.setDanmakuMaxCount(ctx, it.toIntOrNull() ?: 30); renderActiveCategory()
                }
            },
            SettingRow.Choice("pb.dm.fps", "弹幕渲染帧率", value = "${UiPrefs.danmakuFps.value} FPS") {
                showChoiceDialog(ctx, "弹幕渲染帧率", listOf(15, 30, 60).map { "$it FPS" to it.toString() }, UiPrefs.danmakuFps.value.toString()) {
                    UiPrefs.setDanmakuFps(ctx, it.toIntOrNull() ?: 30); renderActiveCategory()
                }
            },
        )
    }

    // ---------------------------------------------------------------- 2. 在线字幕

    private fun buildOnlineSubRows(): List<SettingRow> {
        val c = subCfg ?: return listOf(SettingRow.Value("sub.load", "正在加载在线字幕配置…"))
        val enabledSources = c.strList("enabled_sources")
        val preferredLang = c.str("preferred_lang")?.ifBlank { "zh" } ?: "zh"
        val assrtTok = c.str("assrt_token").orEmpty()
        val osKey = c.str("opensubtitles_api_key").orEmpty()
        val rows = ArrayList<SettingRow>()
        rows += SettingRow.Header("h.sub.auto", "自动搜索与语言")
        rows += SettingRow.Toggle("sub.auto", "无中文字幕时自动搜索提示", "起播无中文字幕轨时静默查询免验证源", c.bool("auto_suggest_zh")) {
            patchSubConfig(mapOf("auto_suggest_zh" to it))
        }
        rows += SettingRow.Choice(
            "sub.lang", "字幕语言偏好",
            value = when (preferredLang) { "bilingual" -> "中英双语优先"; "en" -> "英语"; else -> "简体中文优先" },
        ) {
            showChoiceDialog(
                requireContext(), "字幕语言偏好",
                listOf("简体中文优先" to "zh", "中英双语优先" to "bilingual", "英语" to "en"),
                preferredLang,
            ) { patchSubConfig(mapOf("preferred_lang" to it)) }
        }
        rows += SettingRow.Header("h.sub.src", "在线字幕源开关")
        listOf(
            "xunlei" to "迅雷（免验证）", "assrt" to "伪射手 Assrt", "opensubtitles" to "OpenSubtitles",
            "shooter" to "射手哈希（仅本地）", "subhd" to "SubHD", "zimuku" to "字幕库 Zimuku",
        ).forEach { (id, label) ->
            rows += SettingRow.Toggle("sub.src.$id", label, checked = id in enabledSources) { want ->
                val next = if (want) (enabledSources + id).distinct() else enabledSources.filterNot { it == id }
                patchSubConfig(mapOf("enabled_sources" to next))
            }
        }
        rows += SettingRow.Header("h.sub.cred", "凭据配置")
        rows += SettingRow.Action("sub.assrt", "伪射手 Assrt Token", value = if (assrtTok.isBlank()) "内置默认" else "已自定义") {
            showTextInputDialog(requireContext(), "伪射手 Assrt Token", assrtTok, "留空恢复内置默认") {
                patchSubConfig(mapOf("assrt_token" to it.trim()), "已保存 Assrt Token")
            }
        }
        rows += SettingRow.Action("sub.oskey", "OpenSubtitles Api-Key", value = if (osKey.isBlank()) "未配置" else "已配置") {
            showTextInputDialog(requireContext(), "OpenSubtitles Api-Key", osKey, "输入免费 Api-Key") {
                patchSubConfig(mapOf("opensubtitles_api_key" to it.trim()), "已保存 OpenSubtitles Api-Key")
            }
        }
        return rows
    }

    private fun patchSubConfig(patch: Map<String, Any?>, toast: String? = null) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("subtitles.setConfig", toJsonObject(patch)) }
                .onSuccess { subCfg = it.obj(); if (!toast.isNullOrBlank()) host?.showToast(toast); renderActiveCategory() }
                .onFailure { host?.showToast("保存失败：${it.message}") }
        }
    }

    // ---------------------------------------------------------------- 3. 网络与代理

    private fun buildNetworkRows(): List<SettingRow> {
        val ctx = requireContext()
        val mh = MihomoManager.state.value
        val cfg = mh.config
        val primary = mh.primaryGroup
        val rows = ArrayList<SettingRow>()

        rows += SettingRow.Header("h.net.mihomo", "Mihomo 内置代理")
        rows += SettingRow.Toggle(
            "net.mh.enable", "启用 Mihomo 代理",
            if (mh.running) "运行中 127.0.0.1:${cfg.mixedPort} (${mh.kernelVersion ?: ""})" else (mh.lastError ?: "已订阅 ${cfg.subscriptions.size} 个配置"),
            cfg.enabled, !mh.starting,
        ) { want ->
            viewLifecycleOwner.lifecycleScope.launch {
                MihomoManager.setEnabled(want, appState)
                    .onSuccess { host?.showToast(if (want) "Mihomo 已启动" else "Mihomo 已停止") }
                    .onFailure { host?.showToast("Mihomo 操作失败：${it.message}") }
                renderActiveCategory()
            }
        }
        rows += SettingRow.Choice(
            "net.mh.mode", "Mihomo 代理模式",
            value = when (cfg.mode) { "global" -> "全局"; "direct" -> "直连"; else -> "规则" },
        ) {
            showChoiceDialog(
                ctx, "Mihomo 代理模式",
                listOf("规则分流 (rule)" to "rule", "全局代理 (global)" to "global", "全部直连 (direct)" to "direct"),
                cfg.mode,
            ) { mode ->
                viewLifecycleOwner.lifecycleScope.launch {
                    MihomoManager.setMode(mode).onFailure { host?.showToast("切换失败：${it.message}") }
                    renderActiveCategory()
                }
            }
        }
        rows += SettingRow.Action("net.mh.lan", "局域网扫码发送 Mihomo 订阅", "手机扫码打开网页粘贴订阅链接") {
            openLanSubscriptionDialog()
        }
        if (mh.running && primary != null) {
            rows += SettingRow.Choice("net.mh.node", "切换节点（${primary.name}）", value = primary.now) {
                val opts = primary.all.map { n -> (mh.nodes[n]?.delayMs?.let { "$n (${it}ms)" } ?: n) to n }
                showChoiceDialog(ctx, "选择节点 · ${primary.name}", opts, primary.now) { node ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        MihomoManager.selectNode(primary.name, node)
                            .onSuccess { host?.showToast("已切换到 $node") }
                            .onFailure { host?.showToast("切换失败：${it.message}") }
                        renderActiveCategory()
                    }
                }
            }
        }
        rows += SettingRow.Header("h.net.ssl", "证书与连接")
        rows += SettingRow.Toggle(
            "net.ssl", "忽略自签 / 不受信任 HTTPS 证书",
            "切换后立即重建网络客户端（OkHttp + Glide）",
            UiPrefs.trustAllSsl.value,
        ) { on ->
            UiPrefs.setTrustAllSsl(ctx, on)
            TvLegacyApp.instance.rebuildHttpClient(on)
            host?.showToast(if (on) "已允许自签 HTTPS 证书" else "已恢复严格证书校验")
            renderActiveCategory()
        }
        rows += SettingRow.Header("h.net.cf", "Cloudflare 优选")
        rows += SettingRow.Action("net.cf.test", "CF 优选测速", cfStatus, cfBestIp ?: "测速") { runCfSpeedTest() }
        if (!cfBestIp.isNullOrBlank()) {
            rows += SettingRow.Action("net.cf.apply", "为当前线路启用优选 IP ($cfBestIp)") { toggleCfProxy(true, cfBestIp!!) }
            rows += SettingRow.Action("net.cf.stop", "停用当前线路 CF 优选", danger = true) { toggleCfProxy(false, "") }
        }
        return rows
    }

    private fun openLanSubscriptionDialog() {
        lanReceiver?.stop()
        val rx = MihomoLanReceiver { name, url ->
            activity?.runOnUiThread { host?.showToast("收到订阅，正在下载…") }
            viewLifecycleOwner.lifecycleScope.launch {
                MihomoManager.addSubscription(name, url, appState, activate = true)
                    .onSuccess { sub -> host?.showToast("已添加订阅：${sub.name}（${sub.nodeCount} 节点）") }
                    .onFailure { host?.showToast("订阅下载失败：${it.message}") }
                renderActiveCategory()
            }
        }
        val url = rx.start()
        if (url.isNullOrBlank()) { rx.stop(); host?.showToast("无法获取局域网 IP，请检查网络连接"); return }
        lanReceiver = rx
        showQrInfoDialog(requireContext(), "手机扫码添加 Mihomo 订阅", "请用同一局域网手机扫码或访问：\n$url", QrCodeHelper.generate(url, 320)) {
            lanReceiver?.stop(); lanReceiver = null
        }
    }

    private fun runCfSpeedTest() {
        val serverUrl = appState.session.value?.server.orEmpty()
        cfStatus = "正在三阶段直连测速 Cloudflare 节点…"
        renderActiveCategory()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                val hostName = runCatching { java.net.URI(serverUrl).host.orEmpty() }.getOrDefault("")
                val req = if (hostName.isNotBlank()) mapOf("validate_host" to hostName, "ip_mode" to "auto") else mapOf("ip_mode" to "auto")
                appState.call("prefs.cfSpeedTest", toJsonObject(req))
            }.onSuccess { res ->
                val best = (res.obj()?.get("results") ?: res).arr().mapNotNull { it.obj() }.firstOrNull()
                if (best != null) {
                    val ip = best.str("ip").orEmpty()
                    cfBestIp = ip.ifBlank { null }
                    cfStatus = "测速完成：最优 $ip（${best.long("latency_ms") ?: 0L}ms）"
                } else {
                    cfStatus = "未找到可用节点，请检查网络"
                }
            }.onFailure { cfStatus = "测速失败：${it.message}" }
            renderActiveCategory()
        }
    }

    private fun toggleCfProxy(enable: Boolean, ip: String) {
        val lineUrl = appState.session.value?.server.orEmpty()
        if (lineUrl.isBlank()) { host?.showToast("当前无活跃服务器线路"); return }
        viewLifecycleOwner.lifecycleScope.launch {
            val cmd = if (enable) "prefs.cfProxyEnable" else "prefs.cfProxyDisable"
            val req = if (enable) mapOf("line_url" to lineUrl, "ip" to ip) else mapOf("line_url" to lineUrl)
            runCatching { appState.call(cmd, toJsonObject(req)) }
                .onSuccess { host?.showToast(if (enable) "已启用优选 IP $ip" else "已停用 CF 优选"); appState.refreshSession() }
                .onFailure { host?.showToast("操作失败：${it.message}") }
        }
    }

    // ---------------------------------------------------------------- 4. 本地刮削

    private fun buildScraperRows(): List<SettingRow> {
        val c = scrapeCfg ?: return listOf(SettingRow.Value("sc.load", "正在加载刮削配置…"))
        val threads = (c.long("threads") ?: 2L).toInt().coerceIn(2, 12)
        val aiMode = c.str("ai_mode")?.ifBlank { "fallback" } ?: "fallback"
        val model = c.str("ai_model_override").orEmpty()
        val rulesVer = c.str("rules_version")?.ifBlank { "内置默认" } ?: "内置默认"
        val rulesUrl = c.str("rules_url").orEmpty()
        return listOf(
            SettingRow.Header("h.sc.perf", "TMDB / MoviePilot 识别词与并发"),
            SettingRow.Choice("sc.threads", "刮削并发线程数", "老盒子与网盘源建议 2~4 线程", "$threads 线程") {
                showChoiceDialog(requireContext(), "刮削并发线程数", listOf(2, 3, 4, 6, 8, 12).map { "$it 线程" to it.toString() }, threads.toString()) {
                    patchScrapeSettings(mapOf("threads" to (it.toIntOrNull() ?: 2)))
                }
            },
            SettingRow.Choice(
                "sc.aimode", "AI 兜底识别模式", "非规范命名目录启用 AI 辅助识别",
                when (aiMode) { "off" -> "关闭"; "always" -> "始终"; else -> "兜底" },
            ) {
                showChoiceDialog(
                    requireContext(), "AI 兜底识别模式",
                    listOf("关闭（仅本地规则+TMDB）" to "off", "兜底（规则未命中时用 AI）" to "fallback", "始终优先使用 AI" to "always"),
                    aiMode,
                ) { patchScrapeSettings(mapOf("ai_mode" to it)) }
            },
            SettingRow.Action("sc.aimodel", "AI 模型覆盖", value = model.ifBlank { "跟随全局默认" }) {
                showTextInputDialog(requireContext(), "AI 模型覆盖", model, "如 gpt-4o-mini / deepseek-chat") {
                    patchScrapeSettings(mapOf("ai_model_override" to it.trim()), "已保存 AI 模型")
                }
            },
            SettingRow.Header("h.sc.rules", "云端识别规则包"),
            SettingRow.Value("sc.rver", "当前规则包版本", value = rulesVer),
            SettingRow.Action("sc.rrefresh", "更新云端规则包", "拉取最新命名解析与 MoviePilot 识别词规则") {
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching { appState.call("localmedia.refreshRules") }
                        .onSuccess {
                            scrapeCfg = runCatching { appState.call("localmedia.getSettings") }.getOrNull().obj()
                            host?.showToast("规则包已更新"); renderActiveCategory()
                        }
                        .onFailure { host?.showToast("更新失败：${it.message}") }
                }
            },
            SettingRow.Action("sc.rurl", "自定义规则包地址", value = rulesUrl.ifBlank { "默认官方源" }) {
                showTextInputDialog(requireContext(), "自定义规则包地址", rulesUrl, "https://.../rules.json") {
                    patchScrapeSettings(mapOf("rules_url" to it.trim()), "已保存规则包地址")
                }
            },
        )
    }

    private fun patchScrapeSettings(patch: Map<String, Any?>, toast: String? = null) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("localmedia.setSettings", toJsonObject(patch)) }
                .onSuccess { scrapeCfg = it.obj() ?: scrapeCfg; if (!toast.isNullOrBlank()) host?.showToast(toast); renderActiveCategory() }
                .onFailure { host?.showToast("保存失败：${it.message}") }
        }
    }

    // ---------------------------------------------------------------- 5. WebDAV 与云同步

    private fun buildWebDavSyncRows(): List<SettingRow> {
        val c = webdavCfg
        val endpoint = c.str("endpoint").orEmpty()
        val user = c.str("username").orEmpty()
        val state = webdavStatus.str("state") ?: c.str("last_state") ?: "disabled"
        val traktUser = if (traktObj.bool("connected")) traktObj.str("username") ?: "已连接" else "未连接"
        val bgmUser = if (bangumiObj.bool("connected")) bangumiObj.str("username") ?: "已连接" else "未连接"

        return listOf(
            SettingRow.Header("h.dav", "WebDAV 端到端加密云同步"),
            SettingRow.Value("dav.st", "同步状态", endpoint.ifBlank { "未配置地址" }, state),
            SettingRow.Toggle("dav.on", "启用 WebDAV 自动同步", checked = c.bool("enabled")) { saveWebDavPatch(mapOf("enabled" to it)) },
            SettingRow.Action("dav.url", "WebDAV 地址", value = endpoint.ifBlank { "未填写" }) {
                showTextInputDialog(requireContext(), "WebDAV 地址", endpoint, "https://dav.example.com/linplayer") { saveWebDavPatch(mapOf("endpoint" to it.trim())) }
            },
            SettingRow.Action("dav.user", "WebDAV 用户名", value = user.ifBlank { "未填写" }) {
                showTextInputDialog(requireContext(), "WebDAV 用户名", user, "输入用户名") { saveWebDavPatch(mapOf("username" to it.trim())) }
            },
            SettingRow.Action("dav.pass", "WebDAV 密码", value = if (c.bool("has_password")) "已保存" else "未设置") {
                showTextInputDialog(requireContext(), "WebDAV 密码", "", "输入密码", password = true) { if (it.isNotBlank()) saveWebDavPatch(mapOf("password" to it)) }
            },
            SettingRow.Action("dav.phrase", "端到端加密口令", value = if (c.bool("has_passphrase")) "已保存" else "未设置") {
                showTextInputDialog(requireContext(), "端到端加密口令", "", "输入加密口令", password = true) { if (it.isNotBlank()) saveWebDavPatch(mapOf("passphrase" to it)) }
            },
            SettingRow.Action("dav.test", "测试 WebDAV 连接") {
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching { appState.call("sync.webdavTest", toJsonObject(mapOf("endpoint" to endpoint, "username" to user))) }
                        .onSuccess { host?.showToast("WebDAV 连接测试成功") }
                        .onFailure { host?.showToast("连接失败：${it.message}") }
                }
            },
            SettingRow.Action("dav.now", "立即触发云同步") {
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching { appState.call("sync.webdavSyncNow", toJsonObject(mapOf("force_full" to false))) }
                        .onSuccess { webdavStatus = it.obj(); host?.showToast("云同步完成"); renderActiveCategory() }
                        .onFailure { host?.showToast("同步失败：${it.message}") }
                }
            },
            SettingRow.Header("h.bak", "本地备份与第三方同步"),
            SettingRow.Action("bak.exp", "导出本地备份 (.lpbak)", "导出设置到应用备份目录") { exportLocalBackup() },
            SettingRow.Value("sync.trakt", "Trakt 同步状态", value = traktUser),
            SettingRow.Value("sync.bgm", "Bangumi 同步状态", value = bgmUser),
        )
    }

    private fun saveWebDavPatch(extra: Map<String, Any?>) {
        val cur = webdavCfg
        val payload = linkedMapOf<String, Any?>(
            "enabled" to (extra["enabled"] ?: cur.bool("enabled")),
            "endpoint" to (extra["endpoint"] ?: cur.str("endpoint").orEmpty()),
            "username" to (extra["username"] ?: cur.str("username").orEmpty()),
        )
        extra["password"]?.let { payload["password"] = it }
        extra["passphrase"]?.let { payload["passphrase"] = it }
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("sync.webdavSetConfig", toJsonObject(payload)) }
                .onSuccess { webdavCfg = it.obj() ?: webdavCfg; host?.showToast("已保存 WebDAV 配置"); renderActiveCategory() }
                .onFailure { host?.showToast("保存失败：${it.message}") }
        }
    }

    private fun exportLocalBackup() {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                val dir = File(runCatching { ctx.getExternalFilesDir(null) }.getOrNull() ?: ctx.filesDir, "backups").apply { mkdirs() }
                val out = File(dir, "LinPlayer-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}.lpbak")
                appState.call("prefs.backupExport", toJsonObject(mapOf("accounts" to false, "settings" to true, "path" to out.absolutePath)))
                out.absolutePath
            }.onSuccess { host?.showToast("已导出备份：$it") }
                .onFailure { host?.showToast("导出失败：${it.message}") }
        }
    }

    // ---------------------------------------------------------------- 6. 界面与性能

    private fun buildUiPerfRows(): List<SettingRow> {
        val ctx = requireContext()
        val theme = UiPrefs.theme.value
        return listOf(
            SettingRow.Header("h.ui.theme", "外观与主题"),
            SettingRow.Choice(
                "ui.theme",
                "界面主题",
                "纯黑深色 / 纯白浅色高对比模式",
                if (theme == "light") "纯白浅色" else "纯黑深色",
            ) {
                showChoiceDialog(
                    ctx,
                    "界面主题",
                    listOf("纯黑深色（默认）" to "dark", "纯白浅色" to "light"),
                    theme,
                ) { selected ->
                    if (selected != UiPrefs.theme.value) {
                        UiPrefs.setTheme(ctx, selected)
                        activity?.recreate()
                    }
                }
            },
            SettingRow.Header("h.ui.perf", "老盒子低开销优化"),
            SettingRow.Toggle("ui.noanim", "关闭所有过渡动画", "焦点缩放与浮层淡入时长置为 0ms", UiPrefs.disableAnimations.value) {
                UiPrefs.setDisableAnimations(ctx, it); renderActiveCategory()
            },
            SettingRow.Toggle("ui.rgb565", "省内存海报模式 (RGB_565)", "海报内存占用减半（重启或清缓存后生效）", UiPrefs.lowMemRgb565.value) {
                UiPrefs.setLowMemRgb565(ctx, it); renderActiveCategory()
            },
            SettingRow.Header("h.ui.storage", "缓存与存储统计"),
            SettingRow.Value("ui.cachesize", "核心缓存占用", value = cacheBytes?.let { formatBytes(it) } ?: "统计中…"),
            SettingRow.Value("ui.dataroot", "数据目录", subtitle = dataRoot ?: ctx.filesDir.absolutePath),
            SettingRow.Action("ui.clearcache", "清除 Glide 与核心图片缓存", "不影响账号与观看记录", danger = true) { clearAllCaches() },
        )
    }

    private fun clearAllCaches() {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                Glide.get(ctx).clearMemory()
                withContext(Dispatchers.IO) { Glide.get(ctx).clearDiskCache() }
                cacheBytes = appState.call("system.clearCache").obj().long("bytes") ?: 0L
            }.onSuccess { host?.showToast("已清空图片与核心缓存"); renderActiveCategory() }
                .onFailure { host?.showToast("清理失败：${it.message}") }
        }
    }

    // ---------------------------------------------------------------- 7. 插件与扩展

    private fun buildPluginRows(): List<SettingRow> = listOf(
        SettingRow.Header("h.plug", "插件系统"),
        SettingRow.Action("plug.installed", "已安装插件管理", "启停、卸载或打开插件自定义页面", ">") { host?.navigate(TvRoute.Plugins) },
        SettingRow.Action("plug.market", "插件市场与扩展仓库", "浏览官方与自定义仓库并安装扩展", ">") { host?.navigate(TvRoute.Extensions) },
    )

    // ---------------------------------------------------------------- 8. 关于与更新

    private fun buildAboutRows(): List<SettingRow> = listOf(
        SettingRow.Header("h.about.ver", "版本信息"),
        SettingRow.Value("about.ver", "应用版本", value = "${BuildConfig.VERSION_NAME} (${BuildConfig.APP_VARIANT})"),
        SettingRow.Value("about.abi", "核心层 ABI 版本", value = "ABI v${Native.abiVersion()}"),
        SettingRow.Value("about.logdir", "日志目录路径", subtitle = Logs.dirPath.ifBlank { "未初始化" }),
        SettingRow.Header("h.about.ops", "诊断与更新"),
        SettingRow.Action("about.flushlog", "导出诊断日志到磁盘", "立即同步落盘当前运行日志") {
            Logs.flushSync()
            host?.showToast("日志已落盘：${Logs.dirPath}")
        },
        SettingRow.Action("about.update", "应用内检查更新", subtitle = updateHint) { checkForUpdate() },
    )

    private fun checkForUpdate() {
        updateHint = "正在检查更新…"
        renderActiveCategory()
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("system.checkUpdate", toJsonObject(mapOf("force" to true, "variant" to "tv-legacy")))
            }.onSuccess { res ->
                val o = res.obj()
                if (o.bool("has_update")) {
                    val u = o?.get("update").obj()
                    val ver = u.str("version")?.ifBlank { u.str("tag").orEmpty() }.orEmpty()
                    updateHint = "发现新版本 $ver"
                    AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
                        .setTitle("发现新版本 $ver")
                        .setMessage(u.str("notes")?.ifBlank { "请前往发布页下载最新 TV Legacy 安装包。" } ?: "")
                        .setPositiveButton("知道了", null)
                        .show()
                } else {
                    updateHint = "已是最新版本（${BuildConfig.VERSION_NAME}）"
                    host?.showToast(updateHint)
                }
            }.onFailure { err -> updateHint = "检查失败：${err.message}"; host?.showToast(updateHint) }
            renderActiveCategory()
        }
    }

    companion object {
        fun newInstance(): SettingsFragment = SettingsFragment()
    }
}
