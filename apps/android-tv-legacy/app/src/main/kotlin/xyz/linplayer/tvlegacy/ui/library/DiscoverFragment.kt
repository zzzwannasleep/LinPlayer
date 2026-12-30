package xyz.linplayer.tvlegacy.ui.library

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Block
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.block
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.PosterCardAdapter
import xyz.linplayer.tvlegacy.ui.common.PosterCardModel
import xyz.linplayer.tvlegacy.ui.common.TvDialogs
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class DiscoverFragment : BaseTvFragment() {

    companion object {
        private val WEEKDAYS = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        private val SECRET_QUERY_REGEX = Regex("""(?i)\b(api_key|token|key)=([^&\s"']+)""")
        private const val TMDB_NET_HINT =
            "\n提示：若国内网络直连 TMDB 超时，可在「设置 → 网络与代理」开启代理，或切换至「放送表」/「Bangumi 排名」"
        fun newInstance(): DiscoverFragment = DiscoverFragment()
    }

    private data class DiscoverEntry(
        val title: String,
        val sub: String,
        val imageUrl: String?,
        val rank: Int,
        val hit: JsonObject? = null,
    )

    private lateinit var pageTitle: TextView
    private lateinit var pageSubtitle: TextView
    private lateinit var filterScroll: View
    private lateinit var filterBar: LinearLayout
    private lateinit var gridView: VerticalGridView
    private lateinit var stateContainer: View
    private lateinit var stateMessage: TextView
    private lateinit var stateAction: Button

    private lateinit var posterAdapter: PosterCardAdapter

    private var modeTab = 0 // 0 = Rankings, 1 = Calendar
    private var rankCategories: List<Pair<String, String>> = emptyList()
    private var selectedCatIdx = 0
    private var calendarSource = 0 // 0 = Bangumi, 1 = Trakt
    private var selectedDay: Int = todayWeekday()

    private var loadJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_grid_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        pageTitle = view.findViewById(R.id.pageTitle)
        pageSubtitle = view.findViewById(R.id.pageSubtitle)
        filterScroll = view.findViewById(R.id.filterScroll)
        filterBar = view.findViewById(R.id.filterBar)
        gridView = view.findViewById(R.id.gridView)
        stateContainer = view.findViewById(R.id.stateContainer)
        stateMessage = view.findViewById(R.id.stateMessage)
        stateAction = view.findViewById(R.id.stateAction)

        pageTitle.text = "发现"
        filterScroll.visibility = View.VISIBLE
        stateAction.isFocusable = true
        stateAction.isClickable = true
        FocusEffects.bind(stateAction)

        posterAdapter = PosterCardAdapter(
            onClick = { card, _ ->
                val entry = card.payload as? DiscoverEntry ?: return@PosterCardAdapter
                openEntry(entry)
            },
        )
        gridView.itemAnimator = null
        gridView.setNumColumns(6)
        gridView.setHorizontalSpacing(resources.getDimensionPixelSize(R.dimen.tv_card_gap))
        gridView.setVerticalSpacing(resources.getDimensionPixelSize(R.dimen.tv_card_gap))
        gridView.adapter = posterAdapter

        loadRankingCategoriesAndContent()
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        super.onDestroyView()
    }

    private fun rebuildControls() {
        val ctx = context ?: return
        filterBar.removeAllViews()
        val gap = resources.getDimensionPixelSize(R.dimen.tv_card_gap)

        fun addBtn(label: String, selected: Boolean = false, onClick: () -> Unit) {
            val btn = Button(ctx, null, 0, R.style.TvButton).apply {
                id = View.generateViewId()
                text = if (selected) "● $label" else label
                isFocusable = true
                isClickable = true
                FocusEffects.bind(this)
                setOnClickListener { onClick() }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = gap }
            filterBar.addView(btn, lp)
        }

        addBtn("排行榜", selected = modeTab == 0) {
            if (modeTab != 0) {
                modeTab = 0
                rebuildControls()
                loadRankingItems()
            }
        }
        addBtn("放送表", selected = modeTab == 1) {
            if (modeTab != 1) {
                modeTab = 1
                rebuildControls()
                loadCalendarItems()
            }
        }

        if (modeTab == 0) {
            val curLabel = rankCategories.getOrNull(selectedCatIdx)?.second ?: "分类"
            addBtn("榜单：$curLabel") {
                if (rankCategories.isEmpty()) return@addBtn
                TvDialogs.showChoiceDialog(
                    ctx,
                    "选择榜单",
                    rankCategories.map { it.second },
                    selectedCatIdx,
                ) { idx ->
                    if (idx != selectedCatIdx) {
                        selectedCatIdx = idx
                        rebuildControls()
                        loadRankingItems()
                    }
                }
            }
        } else {
            val srcLabel = if (calendarSource == 0) "Bangumi 番剧" else "Trakt 剧集"
            addBtn("源：$srcLabel") {
                TvDialogs.showChoiceDialog(
                    ctx,
                    "放送表数据源",
                    listOf("Bangumi 番剧", "Trakt 剧集"),
                    calendarSource,
                ) { idx ->
                    if (idx != calendarSource) {
                        calendarSource = idx
                        rebuildControls()
                        loadCalendarItems()
                    }
                }
            }
            val dayLabel = if (selectedDay == todayWeekday()) "今天" else WEEKDAYS[selectedDay - 1]
            addBtn("日期：$dayLabel") {
                val labels = WEEKDAYS.mapIndexed { idx, w ->
                    if (idx + 1 == todayWeekday()) "$w（今天）" else w
                }
                TvDialogs.showChoiceDialog(ctx, "选择星期", labels, selectedDay - 1) { idx ->
                    val nextDay = idx + 1
                    if (nextDay != selectedDay) {
                        selectedDay = nextDay
                        rebuildControls()
                        loadCalendarItems()
                    }
                }
            }
        }
        syncFilterFocusLinks()
    }

    private fun syncFilterFocusLinks() {
        val showRetry = stateContainer.visibility == View.VISIBLE && stateAction.visibility == View.VISIBLE
        val downTargetId = if (showRetry) R.id.stateAction else R.id.gridView
        val firstBtnId = filterBar.getChildAt(0)?.id ?: View.NO_ID
        for (i in 0 until filterBar.childCount) {
            val child = filterBar.getChildAt(i)
            child.nextFocusUpId = View.NO_ID
            child.nextFocusDownId = downTargetId
        }
        stateAction.nextFocusUpId = firstBtnId
    }

    private fun loadRankingCategoriesAndContent() {
        loadJob?.cancel()
        showState("正在加载发现榜单…", showButton = false)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val res = appState.block("emby.rankingCategories")
            when (res) {
                is Block.Fail -> {
                    rebuildControls()
                    showState("榜单分类加载失败：${res.message}", showButton = true) {
                        loadRankingCategoriesAndContent()
                    }
                }
                is Block.Ok -> {
                    rankCategories = res.value.arr().mapNotNull { it.obj() }.mapNotNull { o ->
                        o.str("id")?.let { it to (o.str("label") ?: "榜单") }
                    }
                    selectedCatIdx = 0
                    rebuildControls()
                    if (rankCategories.isEmpty()) {
                        showState("当前安装包未配置榜单数据源", showButton = false)
                    } else {
                        loadRankingItems()
                    }
                }
                else -> Unit
            }
        }
    }

    private fun loadRankingItems() {
        val cat = rankCategories.getOrNull(selectedCatIdx) ?: return
        loadJob?.cancel()
        posterAdapter.submitList(emptyList())
        showState("正在加载「${cat.second}」…", showButton = false)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val res = appState.block(
                "emby.rankingFetch",
                buildJsonObject { put("category_id", JsonPrimitive(cat.first)) },
            )
            when (res) {
                is Block.Fail -> showState("加载失败：${res.message}", showButton = true) { loadRankingItems() }
                is Block.Ok -> {
                    val rows = res.value.arr().mapNotNull { it.obj() }
                    val src = when (rows.firstOrNull().str("source")) {
                        "tmdb" -> "TMDB"
                        "dandan" -> "弹弹play"
                        else -> ""
                    }
                    pageSubtitle.text = listOfNotNull(src.takeIf { it.isNotEmpty() }, "点击海报直搜本服")
                        .joinToString(" · ")
                    val entries = rows.mapIndexed { i, o ->
                        val ratingText = o.dbl("rating")?.let { "★ %.1f".format(it) }
                        DiscoverEntry(
                            title = o.str("title") ?: "",
                            sub = ratingText ?: o.str("subtitle").orEmpty(),
                            imageUrl = o.str("image_url"),
                            rank = (o.long("rank") ?: (i + 1).toLong()).toInt(),
                        )
                    }
                    renderEntries(entries, showRank = true)
                }
                else -> Unit
            }
        }
    }

    private fun loadCalendarItems() {
        loadJob?.cancel()
        posterAdapter.submitList(emptyList())
        val cmd = if (calendarSource == 0) "sync.bangumiCalendar" else "sync.traktCalendar"
        showState("正在加载放送表…", showButton = false)
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val res = appState.block(cmd, buildJsonObject { put("only_mine", JsonPrimitive(false)) })
            when (res) {
                is Block.Fail -> {
                    val msg = if (calendarSource == 1) {
                        "Trakt 未连接，请先在「设置 → 同步」中连接"
                    } else {
                        "加载失败：${res.message}"
                    }
                    showState(msg, showButton = true) { loadCalendarItems() }
                }
                is Block.Ok -> {
                    val rows = res.value.arr().mapNotNull { it.obj() }
                    val hits = fetchCalendarLibraryHits(rows)
                    pageSubtitle.text = "${if (calendarSource == 0) "Bangumi" else "Trakt"} · ${WEEKDAYS[selectedDay - 1]}"
                    val entries = rows.withIndex()
                        .filter { weekdayOf(it.value) == selectedDay }
                        .map { (idx, o) ->
                            val hit = hits[idx.toString()]
                            val mark = hit?.let { if (it.bool("playable")) "可播" else "已入库" }
                            val sub = listOfNotNull(o.str("subtitle"), mark).joinToString(" · ")
                            DiscoverEntry(
                                title = o.str("title") ?: "",
                                sub = sub,
                                imageUrl = o.str("image_url"),
                                rank = 0,
                                hit = hit,
                            )
                        }
                    renderEntries(entries, showRank = false)
                }
                else -> Unit
            }
        }
    }

    private suspend fun fetchCalendarLibraryHits(rows: List<JsonObject>): Map<String, JsonObject> {
        if (rows.isEmpty()) return emptyMap()
        val entriesArr = JsonArray(
            rows.mapIndexed { idx, o ->
                buildJsonObject {
                    put("key", JsonPrimitive(idx.toString()))
                    put("title", JsonPrimitive(o.str("title") ?: ""))
                    o.long("tmdb_id")?.let { put("tmdb_id", JsonPrimitive(it)) }
                    o.long("season")?.let { put("season", JsonPrimitive(it)) }
                    o.long("episode")?.let { put("episode", JsonPrimitive(it)) }
                }
            }
        )
        return runCatching {
            appState.call("sync.calendarLibrary", buildJsonObject { put("entries", entriesArr) }).obj()
        }.getOrNull()
            ?.mapNotNull { (k, v) -> v.obj()?.let { k to it } }
            ?.toMap()
            .orEmpty()
    }

    private fun renderEntries(entries: List<DiscoverEntry>, showRank: Boolean) {
        if (entries.isEmpty()) {
            showState("这里暂时没有内容", showButton = false)
            return
        }
        hideState()
        posterAdapter.submitList(
            entries.mapIndexed { idx, e ->
                PosterCardModel(
                    id = "$idx.${e.title}",
                    title = e.title,
                    subtitle = e.sub.takeIf { it.isNotBlank() },
                    imageUrl = appState.proxiedImage(e.imageUrl, 360) ?: e.imageUrl,
                    rank = if (showRank) e.rank else 0,
                    statusBadge = e.hit?.let { if (it.bool("playable")) "可播" else "在库" },
                    payload = e,
                )
            }
        )
    }

    private fun openEntry(entry: DiscoverEntry) {
        entry.hit?.let { h ->
            if (h.bool("playable")) {
                host?.openPlayer(TvRoute.Player(h.str("item_id") ?: "", entry.title))
            } else {
                host?.navigate(TvRoute.Detail(h.str("series_id") ?: h.str("item_id") ?: "", "Series"))
            }
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val args = buildJsonObject {
                put("query", JsonPrimitive(entry.title))
                put("types", JsonArray(listOf(JsonPrimitive("Movie"), JsonPrimitive("Series"))))
                put("limit", JsonPrimitive(5))
            }
            val hit = Item.list(runCatching { appState.call("emby.search", args) }.getOrNull()).firstOrNull()
            if (hit != null) {
                val route = if (hit.isEpisode) TvRoute.Episode(hit.id)
                else TvRoute.Detail(hit.id, hit.type.ifBlank { "Movie" })
                host?.navigate(route)
            } else {
                host?.showToast("「${entry.title}」不在当前服务器的媒体库里")
            }
        }
    }

    private fun todayWeekday(): Int {
        val dow = Calendar.getInstance().get(Calendar.DAY_OF_WEEK)
        return if (dow == Calendar.SUNDAY) 7 else dow - 1
    }

    private fun weekdayOf(o: JsonObject): Int? {
        o.long("weekday")?.toInt()?.takeIf { it in 1..7 }?.let { return it }
        val iso = o.str("broadcast_at") ?: o.str("air_date") ?: return null
        val d = parseIsoDate(iso) ?: return null
        val cal = Calendar.getInstance().apply { time = d }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        return if (dow == Calendar.SUNDAY) 7 else dow - 1
    }

    private fun parseIsoDate(iso: String): Date? {
        val s = iso.trim()
        if (s.isEmpty()) return null
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd",
        )
        for (p in patterns) {
            val parsed = runCatching {
                val fmt = SimpleDateFormat(p, Locale.US)
                if (p.endsWith("'Z'")) fmt.timeZone = TimeZone.getTimeZone("UTC")
                fmt.isLenient = false
                fmt.parse(if (p == "yyyy-MM-dd") s.take(10) else s)
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return null
    }

    private fun showState(msg: String, showButton: Boolean, onClick: (() -> Unit)? = null) {
        val sanitized = SECRET_QUERY_REGEX.replace(msg, "$1=***")
        val lower = sanitized.lowercase(Locale.ROOT)
        val finalMsg = if (
            lower.contains("timeout") ||
            lower.contains("eof") ||
            lower.contains("connection")
        ) {
            sanitized + TMDB_NET_HINT
        } else {
            sanitized
        }
        stateContainer.visibility = View.VISIBLE
        stateMessage.text = finalMsg
        stateAction.visibility = if (showButton) View.VISIBLE else View.GONE
        stateAction.setOnClickListener { onClick?.invoke() }
        syncFilterFocusLinks()
    }

    private fun hideState() {
        stateContainer.visibility = View.GONE
        syncFilterFocusLinks()
    }
}
