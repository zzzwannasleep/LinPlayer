package xyz.linplayer.tvlegacy.ui.library

import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.PageCache
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment

/**
 * UHD 中心（账号管理面板，不包含影片海报墙）：
 * - 订阅与月度流量概览
 * - 馆模式切换（普通馆 UHDNow / 动画馆 UHDAnime）
 * - 官方弹幕状态与同步
 * - 播放线路切换、刷新与测速
 * - 同看房间连接状态
 */
class UhdFragment : BaseTvFragment() {

    companion object {
        private const val GIB = 1073741824.0
        private const val SPEED_TEST_SIZE_MIB = 32
        fun newInstance(): UhdFragment = UhdFragment()
    }

    private data class UhdLine(
        val index: Int,
        val id: String,
        val name: String,
        val remark: String,
        val active: Boolean,
        val resultText: String = "",
        val testing: Boolean = false,
    )

    private lateinit var uhdScroll: View
    private lateinit var btnRefreshUhd: Button
    private lateinit var uhdErrorBanner: TextView

    private lateinit var subBadges: TextView
    private lateinit var subPlanName: TextView
    private lateinit var subExpiryText: TextView
    private lateinit var subRenewText: TextView

    private lateinit var trafficTitle: TextView
    private lateinit var trafficUpdatedText: TextView
    private lateinit var trafficMainText: TextView
    private lateinit var trafficProgress: ProgressBar
    private lateinit var trafficDetailText: TextView

    private lateinit var hallStatusText: TextView
    private lateinit var btnHallNormal: Button
    private lateinit var btnHallAnime: Button

    private lateinit var danmuStatusText: TextView
    private lateinit var btnSyncDanmu: Button

    private lateinit var netInfoText: TextView
    private lateinit var btnSyncLines: Button
    private lateinit var speedStatusText: TextView
    private lateinit var linesContainer: LinearLayout

    private lateinit var wpStatusBadge: TextView
    private lateinit var wpDetailText: TextView

    private lateinit var stateContainer: View
    private lateinit var stateMessage: TextView
    private lateinit var stateAction: Button

    private var serverId: String = ""
    private var libraryMode: String = "normal"
    private var danmuSynced: Boolean = false
    private var lines: List<UhdLine> = emptyList()
    private var speedRunning: Boolean = false
    private var livePeakMbps: Double = 0.0
    private var loadJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_uhd, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        uhdScroll = view.findViewById(R.id.uhdScroll)
        btnRefreshUhd = view.findViewById(R.id.btnRefreshUhd)
        uhdErrorBanner = view.findViewById(R.id.uhdErrorBanner)

        subBadges = view.findViewById(R.id.subBadges)
        subPlanName = view.findViewById(R.id.subPlanName)
        subExpiryText = view.findViewById(R.id.subExpiryText)
        subRenewText = view.findViewById(R.id.subRenewText)

        trafficTitle = view.findViewById(R.id.trafficTitle)
        trafficUpdatedText = view.findViewById(R.id.trafficUpdatedText)
        trafficMainText = view.findViewById(R.id.trafficMainText)
        trafficProgress = view.findViewById(R.id.trafficProgress)
        trafficDetailText = view.findViewById(R.id.trafficDetailText)

        hallStatusText = view.findViewById(R.id.hallStatusText)
        btnHallNormal = view.findViewById(R.id.btnHallNormal)
        btnHallAnime = view.findViewById(R.id.btnHallAnime)

        danmuStatusText = view.findViewById(R.id.danmuStatusText)
        btnSyncDanmu = view.findViewById(R.id.btnSyncDanmu)

        netInfoText = view.findViewById(R.id.netInfoText)
        btnSyncLines = view.findViewById(R.id.btnSyncLines)
        speedStatusText = view.findViewById(R.id.speedStatusText)
        linesContainer = view.findViewById(R.id.linesContainer)

        wpStatusBadge = view.findViewById(R.id.wpStatusBadge)
        wpDetailText = view.findViewById(R.id.wpDetailText)

        stateContainer = view.findViewById(R.id.stateContainer)
        stateMessage = view.findViewById(R.id.stateMessage)
        stateAction = view.findViewById(R.id.stateAction)

        if (!appState.isUhd) {
            uhdScroll.visibility = View.GONE
            showState("当前未连接到 UHD 服务器，请在服务器页添加或切换 UHD 账号", "去服务器页") {
                host?.nav?.rail(TvRoute.Servers)
            }
            return
        }

        uhdScroll.visibility = View.VISIBLE
        stateContainer.visibility = View.GONE

        btnRefreshUhd.setOnClickListener { loadAll() }
        btnHallNormal.setOnClickListener { switchHallMode("normal") }
        btnHallAnime.setOnClickListener { switchHallMode("anime") }
        btnSyncDanmu.setOnClickListener { syncOfficialDanmu() }
        btnSyncLines.setOnClickListener { syncLines() }

        observeEvents()
        loadAll()
        btnRefreshUhd.post { btnRefreshUhd.requestFocus() }
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        super.onDestroyView()
    }

    private fun observeEvents() {
        viewLifecycleOwner.lifecycleScope.launch {
            appState.watchParty.collect { renderWatchParty(it) }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            appState.core.events.collect { ev ->
                if (ev.name == "uhd.speedTestProgress" && speedRunning) {
                    val d = ev.data.obj() ?: return@collect
                    val dl = d.long("downloaded_bytes") ?: 0L
                    val total = (d.long("total_bytes") ?: 1L).coerceAtLeast(1L)
                    val mbps = d.dbl("inst_mbps") ?: 0.0
                    if (mbps > livePeakMbps) livePeakMbps = mbps
                    val pct = ((dl * 100) / total).coerceIn(0L, 100L)
                    speedStatusText.visibility = View.VISIBLE
                    speedStatusText.text = "测速中：%d%% · 实时 %.1f Mbps（峰值 %.1f Mbps）".format(pct, mbps, livePeakMbps)
                }
            }
        }
    }

    private fun loadAll() {
        loadJob?.cancel()
        uhdErrorBanner.visibility = View.GONE
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            launch { loadSubscription() }
            launch { loadTraffic() }
            launch { loadDanmuState() }
            launch { loadHallMode() }
            launch { loadAccountLines(preserveResults = true) }
            launch { loadNetworkInfo() }
            launch {
                appState.refreshWatchParty()
                renderWatchParty(appState.watchParty.value)
            }
        }
    }

    private suspend fun loadSubscription() {
        runCatching { appState.call("uhd.subscription") }
            .onSuccess { raw ->
                val s = raw.obj() ?: return@onSuccess
                val plan = s["plan"].obj()?.str("name")?.takeIf { it.isNotBlank() }
                    ?: s.str("plan_name")?.takeIf { it.isNotBlank() }
                    ?: "UHD 订阅"
                val badges = buildList {
                    if (s.bool("is_trial")) add("体验")
                    add(if (s.bool("allow_download")) "可下载" else "仅在线")
                }.joinToString("  ·  ")
                val expiry = shortDate(s.str("expires_at")).ifBlank { "—" }
                val renewDay = s.long("renew_day") ?: 0L
                val renewMode = if (s.bool("auto_renew")) "已开自动续费" else "手动续费"

                subBadges.text = badges
                subPlanName.text = plan
                subExpiryText.text = "到期时间：$expiry"
                subRenewText.text = if (renewDay > 0) "每月 ${renewDay} 日重置 · $renewMode" else renewMode
            }
            .onFailure { showError("订阅信息读取失败：${it.message ?: "请稍后重试"}") }
    }

    private suspend fun loadTraffic() {
        runCatching { appState.call("uhd.traffic") }
            .onSuccess { raw ->
                val tr = raw.obj() ?: return@onSuccess
                val unlimited = tr.bool("display_unlimited_traffic")
                val used = tr.long("used_bytes") ?: 0L
                val limit = tr.long("limit_bytes") ?: tr.long("quota_bytes") ?: tr.long("total_bytes") ?: 0L
                val updated = shortIso(tr.str("updated_at"))

                trafficTitle.text = if (unlimited) "月度流量" else "本月剩余"
                trafficUpdatedText.text = if (updated.isNotBlank()) "更新于 $updated" else ""
                if (unlimited) {
                    trafficMainText.text = "不限流量"
                    trafficProgress.progress = 1000
                    trafficDetailText.text = "本月已用 ${fmtBytes(used)}"
                } else {
                    val left = (limit - used).coerceAtLeast(0L)
                    val ratio = if (limit > 0) ((used.toDouble() / limit.toDouble()) * 1000.0).toInt().coerceIn(0, 1000) else 0
                    trafficMainText.text = if (limit > 0) fmtBytes(left) else "—"
                    trafficProgress.progress = ratio
                    trafficDetailText.text = if (limit > 0) {
                        "已用 ${fmtBytes(used)} / 月额 ${fmtBytes(limit)}"
                    } else {
                        "本月已用 ${fmtBytes(used)}"
                    }
                }
            }
            .onFailure { showError("流量信息读取失败：${it.message ?: "请稍后重试"}") }
    }

    private suspend fun loadDanmuState() {
        val ctx = context ?: return
        val activeUhd = appState.isUhd && appState.session.value != null
        val hasBuiltin = if (activeUhd) {
            true
        } else {
            val list = runCatching { appState.call("danmaku.getDanmakuConfig") }
                .getOrNull().arr().mapNotNull { it.obj() }
            list.any { it.str("id") == "uhd-builtin" && !it.str("api_url").isNullOrBlank() }
        }
        danmuSynced = activeUhd || hasBuiltin
        danmuStatusText.text = if (danmuSynced) "● 已自动同步" else "未同步"
        danmuStatusText.setTextColor(
            ContextCompat.getColor(ctx, if (danmuSynced) R.color.tv_status_ok else R.color.tv_text_secondary)
        )
        btnSyncDanmu.text = if (danmuSynced) "重新同步" else "同步弹幕源"
    }

    private fun syncOfficialDanmu() {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("uhd.traffic") }
                .onSuccess {
                    loadDanmuState()
                    host?.showToast("UHD 官方弹幕源已同步")
                }
                .onFailure { appState.report(it) }
        }
    }

    private suspend fun loadHallMode() {
        val prefs = runCatching { appState.call("uhd.getLibraryPrefs") }
            .getOrNull().obj()?.get("preferences").obj()
        libraryMode = if (prefs.str("mode") == "anime") "anime" else "normal"
        renderHallButtons()
    }

    private fun renderHallButtons() {
        val isAnime = libraryMode == "anime"
        hallStatusText.text = if (isAnime) "当前：动画馆" else "当前：普通馆"
        btnHallNormal.text = if (!isAnime) "● 普通馆 (UHDNow)" else "普通馆 (UHDNow)"
        btnHallAnime.text = if (isAnime) "● 动画馆 (UHDAnime)" else "动画馆 (UHDAnime)"
    }

    private fun switchHallMode(next: String) {
        if (next == libraryMode) return
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("uhd.setLibraryPrefs", buildJsonObject { put("mode", JsonPrimitive(next)) })
            }.onSuccess {
                libraryMode = next
                PageCache.clear()
                renderHallButtons()
                host?.showToast(if (next == "anime") "已切换至动画馆 (UHDAnime)" else "已切换至普通馆 (UHDNow)")
            }.onFailure { appState.report(it) }
        }
    }

    private suspend fun loadNetworkInfo() {
        val loc = runCatching { appState.call("uhd.speedTestNetworkInfo") }.getOrNull().obj()?.let { v ->
            v.str("display_location")?.takeIf { it.isNotBlank() }
                ?: listOfNotNull(
                    v.str("country_name")?.takeIf { it.isNotBlank() },
                    (v.str("province_name")?.takeIf { it.isNotBlank() } ?: v.str("region_name"))?.takeIf { it.isNotBlank() },
                ).joinToString(" ").takeIf { it.isNotBlank() }
        }
        netInfoText.text = "出口地区：${loc ?: "暂不可用"}"
    }

    private suspend fun loadAccountLines(preserveResults: Boolean) {
        val prev = if (preserveResults) lines.associate { it.id to (it.resultText to it.testing) } else emptyMap()
        val accs = runCatching { appState.call("account.listAccounts") }.getOrNull().arr().mapNotNull { it.obj() }
        val active = accs.firstOrNull { it.bool("active") } ?: return
        serverId = active.str("server").orEmpty()
        val activeIdx = (active.long("active_line") ?: 0L).toInt()
        lines = active["lines"].arr().mapNotNull { it.obj() }.mapIndexed { idx, l ->
            val id = l.str("id").orEmpty()
            val name = l.str("name")?.takeIf { it.isNotBlank() } ?: "线路 ${idx + 1}"
            val rawRemark = l.str("remark").orEmpty()
            val safeRemark = if (rawRemark.startsWith("http://") || rawRemark.startsWith("https://")) "" else rawRemark
            val old = prev[id]
            UhdLine(
                index = idx,
                id = id,
                name = name,
                remark = safeRemark,
                active = idx == activeIdx,
                resultText = old?.first.orEmpty(),
                testing = old?.second ?: false,
            )
        }
        renderLines()
    }

    private fun renderLines() {
        val ctx = context ?: return
        linesContainer.removeAllViews()
        if (lines.isEmpty()) {
            val empty = TextView(ctx).apply {
                text = "暂无可用播放线路"
                setTextColor(ContextCompat.getColor(ctx, R.color.tv_text_muted))
                textSize = 14f
            }
            linesContainer.addView(empty)
            return
        }

        val gap = dp(10)
        lines.forEach { line ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_nav_item)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                clipChildren = false
            }

            val infoCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
            }
            val title = TextView(ctx).apply {
                text = if (line.active) "● ${line.name}   [当前线路]" else line.name
                textSize = 15f
                setTextColor(
                    ContextCompat.getColor(ctx, if (line.active) R.color.tv_accent else R.color.tv_text_primary)
                )
            }
            infoCol.addView(title)

            val subBits = buildList {
                if (line.remark.isNotBlank()) add(line.remark)
                if (line.resultText.isNotBlank()) add(line.resultText)
            }.joinToString("  ·  ")
            if (subBits.isNotBlank()) {
                val sub = TextView(ctx).apply {
                    text = subBits
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(ctx, R.color.tv_text_secondary))
                }
                infoCol.addView(sub)
            }
            row.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            val switchBtn = Button(ContextThemeWrapper(ctx, R.style.TvButton), null, 0).apply {
                text = if (line.active) "当前" else "切换"
                isEnabled = !line.active && !speedRunning
                alpha = if (line.active) 0.65f else 1f
                setOnClickListener { selectLine(line) }
            }
            row.addView(
                switchBtn,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = gap },
            )

            val speedBtn = Button(ContextThemeWrapper(ctx, R.style.TvButton), null, 0).apply {
                text = if (line.testing) "测速中…" else "测速"
                isEnabled = !speedRunning
                setOnClickListener { runSpeedTest(line) }
            }
            row.addView(
                speedBtn,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { marginStart = gap },
            )

            linesContainer.addView(
                row,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                    .apply { bottomMargin = dp(8) },
            )
        }
    }

    private fun selectLine(line: UhdLine) {
        if (speedRunning || line.active || serverId.isBlank()) return
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "account.setActiveLine",
                    buildJsonObject {
                        put("server_id", JsonPrimitive(serverId))
                        put("index", JsonPrimitive(line.index))
                    },
                )
            }.onSuccess {
                runCatching { appState.call("uhd.traffic") }
                host?.showToast("已切换至线路：${line.name}")
                loadAccountLines(preserveResults = true)
                loadDanmuState()
            }.onFailure { appState.report(it) }
        }
    }

    private fun syncLines() {
        if (serverId.isBlank()) {
            host?.showToast("未找到当前 UHD 账号")
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("account.syncLines", buildJsonObject { put("server_id", JsonPrimitive(serverId)) })
            }.onSuccess {
                host?.showToast("已刷新播放线路并同步弹幕源")
                loadAccountLines(preserveResults = true)
                loadDanmuState()
            }.onFailure { appState.report(it) }
        }
    }

    private fun runSpeedTest(line: UhdLine) {
        if (speedRunning) return
        speedRunning = true
        livePeakMbps = 0.0
        speedStatusText.visibility = View.VISIBLE
        speedStatusText.text = "正在测试「${line.name}」(${SPEED_TEST_SIZE_MIB} MiB)…"
        lines = lines.map { it.copy(testing = it.id == line.id) }
        renderLines()

        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call(
                    "uhd.speedTestRun",
                    buildJsonObject {
                        put("domain_id", JsonPrimitive(line.id))
                        put("domain_name", JsonPrimitive(line.name))
                        put("size_mib", JsonPrimitive(SPEED_TEST_SIZE_MIB))
                    },
                )
            }.onSuccess { raw ->
                val v = raw.obj()
                val avg = v.dbl("average_mbps") ?: v.dbl("avg_mbps") ?: v.dbl("speed_mbps") ?: 0.0
                val peak = v.dbl("peak_mbps") ?: livePeakMbps.coerceAtLeast(avg)
                val secs = (v.long("elapsed_ms") ?: 0L) / 1000.0
                val summary = "均值 %.1f Mbps · 峰值 %.1f Mbps (%.1fs)".format(avg, peak, secs)
                speedRunning = false
                speedStatusText.visibility = View.GONE
                lines = lines.map {
                    if (it.id == line.id) it.copy(testing = false, resultText = summary) else it.copy(testing = false)
                }
                renderLines()
                host?.showToast("${line.name} 测速完成：%.1f Mbps".format(avg))
            }.onFailure { err ->
                speedRunning = false
                speedStatusText.visibility = View.GONE
                val msg = err.message ?: "测速失败"
                lines = lines.map {
                    if (it.id == line.id) it.copy(testing = false, resultText = msg) else it.copy(testing = false)
                }
                renderLines()
                appState.report(err)
            }
        }
    }

    private fun renderWatchParty(wp: JsonObject?) {
        val ctx = context ?: return
        val connected = wp?.bool("connected") == true
        wpStatusBadge.text = if (connected) "● 已连接" else "未连接"
        wpStatusBadge.setTextColor(
            ContextCompat.getColor(ctx, if (connected) R.color.tv_status_ok else R.color.tv_text_muted)
        )
        if (wp == null || !connected) {
            wpDetailText.text = "当前未加入同看房间"
            return
        }
        val title = wp.str("media_title")?.takeIf { it.isNotBlank() } ?: "同看房间"
        val invite = wp.str("invite")?.takeIf { it.isNotBlank() } ?: wp.str("id").orEmpty()
        val phase = when (wp.str("phase")) {
            "playing" -> "同步播放中"
            "paused" -> "已暂停"
            "buffering" -> "缓冲中"
            "preparing" -> "等待房主起播"
            else -> "已连接"
        }
        val membersCount = wp["members"].arr().size
        wpDetailText.text = buildList {
            add(title)
            add(phase)
            if (invite.isNotBlank()) add("邀请码：$invite")
            if (membersCount > 0) add("在线成员：$membersCount 人")
        }.joinToString("  ·  ")
    }

    private fun showError(msg: String) {
        uhdErrorBanner.visibility = View.VISIBLE
        uhdErrorBanner.text = msg
    }

    private fun showState(msg: String, buttonText: String, onClick: () -> Unit) {
        stateContainer.visibility = View.VISIBLE
        stateMessage.text = msg
        stateAction.visibility = View.VISIBLE
        stateAction.text = buttonText
        stateAction.setOnClickListener { onClick() }
    }

    private fun fmtBytes(bytes: Long): String {
        if (bytes <= 0) return "0 GB"
        val gb = bytes / GIB
        return when {
            gb >= 1024.0 -> "%.2f TB".format(gb / 1024.0)
            gb >= 100.0 -> "%.0f GB".format(gb)
            else -> "%.1f GB".format(gb)
        }
    }

    private fun shortDate(raw: String?): String = raw.orEmpty().let { if (it.length >= 10) it.substring(0, 10) else it }

    private fun shortIso(raw: String?): String =
        raw.orEmpty().let { if (it.length >= 16) it.substring(5, 16).replace('T', ' ') else it }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
