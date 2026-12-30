package xyz.linplayer.tvlegacy.ui.search

import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.TvCompanionTextBus
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.QrCodeHelper
import xyz.linplayer.tvlegacy.ui.common.clearGlide
import xyz.linplayer.tvlegacy.ui.common.loadPoster

class SearchFragment : BaseTvFragment() {

    private data class SearchHit(
        val id: String,
        val title: String,
        val sub: String,
        val type: String,
        val posterUrl: String?,
        val serverId: String? = null,
        val isSourceItem: Boolean = false,
    )

    private var etQuery: EditText? = null
    private var ivQr: ImageView? = null
    private var tvQrHint: TextView? = null
    private var btnScopeCurrent: Button? = null
    private var btnScopeAgg: Button? = null
    private var btnToggleEps: Button? = null
    private var tvResultStatus: TextView? = null
    private var tvEmpty: TextView? = null
    private var rvResults: RecyclerView? = null

    private lateinit var adapter: SearchResultAdapter
    private var aggregateMode: Boolean = false
    private var includeEpisodes: Boolean = false
    private var searchJob: Job? = null
    private var lastQrUrl: String? = null
    private val aggHits = mutableListOf<SearchHit>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_search, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        etQuery = view.findViewById(R.id.etQuery)
        ivQr = view.findViewById(R.id.ivQr)
        tvQrHint = view.findViewById(R.id.tvQrHint)
        btnScopeCurrent = view.findViewById(R.id.btnScopeCurrent)
        btnScopeAgg = view.findViewById(R.id.btnScopeAgg)
        btnToggleEps = view.findViewById(R.id.btnToggleEps)
        tvResultStatus = view.findViewById(R.id.tvResultStatus)
        tvEmpty = view.findViewById(R.id.tvEmpty)
        rvResults = view.findViewById(R.id.rvResults)

        if (appState.activeSource.value != null) {
            aggregateMode = true
        }

        val gridKeyboard = view.findViewById<GridLayout>(R.id.gridKeyboard)
        buildVirtualKeyboard(gridKeyboard)

        listOfNotNull(btnScopeCurrent, btnScopeAgg, btnToggleEps).forEach { FocusEffects.bind(it) }
        btnScopeCurrent?.setOnClickListener {
            aggregateMode = false
            updateScopeUi()
            triggerSearch(immediate = true)
        }
        btnScopeAgg?.setOnClickListener {
            aggregateMode = true
            updateScopeUi()
            triggerSearch(immediate = true)
        }
        btnToggleEps?.setOnClickListener {
            includeEpisodes = !includeEpisodes
            updateScopeUi()
            triggerSearch(immediate = true)
        }
        updateScopeUi()

        etQuery?.setOnFocusChangeListener { _, hasFocus ->
            TvCompanionTextBus.onFieldFocusChanged(hasFocus)
        }
        etQuery?.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!aggregateMode) triggerSearch(immediate = false)
            }
        })
        etQuery?.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                triggerSearch(immediate = true)
                true
            } else {
                false
            }
        }

        adapter = SearchResultAdapter { hit -> openHit(hit) }
        rvResults?.apply {
            layoutManager = GridLayoutManager(requireContext(), 4)
            itemAnimator = null
            adapter = this@SearchFragment.adapter
        }

        observeCompanion()
    }

    private fun buildVirtualKeyboard(grid: GridLayout) {
        val keys = listOf(
            "A", "B", "C", "D", "E", "F", "G",
            "H", "I", "J", "K", "L", "M", "N",
            "O", "P", "Q", "R", "S", "T", "U",
            "V", "W", "X", "Y", "Z", "0", "1",
            "2", "3", "4", "5", "6", "7", "8",
            "9", "空", "删", "清", "搜",
        )
        val ctx = requireContext()
        val keySize = (38 * resources.displayMetrics.density).toInt()
        val gap = (3 * resources.displayMetrics.density).toInt()

        keys.forEachIndexed { idx, label ->
            val btn = Button(ctx, null, 0, R.style.TvButton).apply {
                text = label
                textSize = 13f
                setPadding(0, 0, 0, 0)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                val lp = GridLayout.LayoutParams().apply {
                    width = if (label == "搜") keySize * 2 + gap * 2 else keySize
                    height = keySize
                    setMargins(gap, gap, gap, gap)
                    if (label == "搜") columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 2)
                }
                layoutParams = lp
                FocusEffects.bind(this, scale = 1.06f)
                setOnClickListener { onVirtualKey(label) }
            }
            grid.addView(btn)
            if (idx == 0) {
                btn.post { btn.requestFocus() }
            }
        }
    }

    private fun onVirtualKey(key: String) {
        val et = etQuery ?: return
        val cur = et.text?.toString().orEmpty()
        when (key) {
            "删" -> if (cur.isNotEmpty()) {
                et.setText(cur.dropLast(1))
                et.setSelection(et.text.length)
            }
            "清" -> {
                et.setText("")
                adapter.submit(emptyList())
                tvResultStatus?.text = ""
                tvEmpty?.visibility = View.VISIBLE
                tvEmpty?.text = "输入片名或使用左侧键盘开始搜索"
            }
            "空" -> {
                et.setText("$cur ")
                et.setSelection(et.text.length)
            }
            "搜" -> triggerSearch(immediate = true)
            else -> {
                et.setText(cur + key)
                et.setSelection(et.text.length)
            }
        }
    }

    private fun updateScopeUi() {
        btnScopeCurrent?.isSelected = !aggregateMode
        btnScopeAgg?.isSelected = aggregateMode
        btnToggleEps?.text = if (includeEpisodes) "含分集：开" else "含分集：关"
        btnToggleEps?.visibility = if (aggregateMode) View.GONE else View.VISIBLE
    }

    private fun triggerSearch(immediate: Boolean) {
        val query = etQuery?.text?.toString()?.trim().orEmpty()
        searchJob?.cancel()
        if (query.isEmpty()) {
            adapter.submit(emptyList())
            tvResultStatus?.text = ""
            tvEmpty?.visibility = View.VISIBLE
            tvEmpty?.text = "输入片名或使用左侧键盘开始搜索"
            return
        }
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            if (!immediate) delay(400)
            if (aggregateMode) {
                runAggregateSearch(query)
            } else {
                runEmbySearch(query)
            }
        }
    }

    private suspend fun runEmbySearch(query: String) {
        tvResultStatus?.text = "搜索中…"
        tvEmpty?.visibility = View.GONE
        val types = if (includeEpisodes) listOf("Movie", "Series", "Episode") else listOf("Movie", "Series")
        val args = JsonObject(
            mapOf(
                "query" to JsonPrimitive(query),
                "types" to JsonArray(types.map { JsonPrimitive(it) }),
                "limit" to JsonPrimitive(60),
            ),
        )
        runCatching { appState.call("emby.search", args) }
            .onSuccess { res ->
                val hits = Item.list(res).map { item ->
                    SearchHit(
                        id = item.id,
                        title = item.cardTitle,
                        sub = listOfNotNull(item.cardSub, if (item.isSeries) "剧集" else if (item.isEpisode) "分集" else "电影").joinToString(" · "),
                        type = item.type,
                        posterUrl = appState.itemImageUrl(item, "Primary", 330),
                    )
                }
                adapter.submit(hits)
                tvResultStatus?.text = "共 ${hits.size} 条"
                tvEmpty?.visibility = if (hits.isEmpty()) View.VISIBLE else View.GONE
                tvEmpty?.text = "没有找到「$query」"
            }
            .onFailure { e ->
                tvResultStatus?.text = "搜索失败"
                tvEmpty?.visibility = View.VISIBLE
                tvEmpty?.text = e.message ?: "搜索失败"
            }
    }

    private suspend fun runAggregateSearch(query: String) {
        aggHits.clear()
        adapter.submit(emptyList())
        tvResultStatus?.text = "聚合搜索中…"
        tvEmpty?.visibility = View.GONE

        val args = JsonObject(mapOf("query" to JsonPrimitive(query)))
        runCatching {
            appState.call("source.aggregateSearch", args) { partial ->
                val g = partial.obj() ?: return@call
                val sid = g.str("server_id") ?: ""
                val sName = g.str("server_name") ?: sid
                val isPlugin = g.str("kind") == "plugin"
                val newHits = if (isPlugin) {
                    g["items"].arr().mapNotNull { it.obj() }.mapNotNull { o ->
                        val itemId = o.str("id") ?: return@mapNotNull null
                        val poster = o["poster"].obj().str("url")
                        SearchHit(
                            id = itemId,
                            title = o.str("title") ?: "",
                            sub = listOfNotNull(sName, o.str("remarks")).joinToString(" · "),
                            type = "Source",
                            posterUrl = appState.proxiedImage(poster, 330),
                            serverId = o.str("source") ?: sid,
                            isSourceItem = true,
                        )
                    }
                } else {
                    Item.list(g["emby_items"]).map { item ->
                        SearchHit(
                            id = item.id,
                            title = item.cardTitle,
                            sub = listOfNotNull(sName, item.cardSub).joinToString(" · "),
                            type = item.type,
                            posterUrl = appState.itemImageUrl(item, "Primary", 330),
                            serverId = sid,
                            isSourceItem = false,
                        )
                    }
                }
                if (newHits.isNotEmpty()) {
                    viewLifecycleOwner.lifecycleScope.launch {
                        aggHits.addAll(newHits)
                        adapter.submit(aggHits.toList())
                        tvResultStatus?.text = "已找到 ${aggHits.size} 条"
                    }
                }
            }
        }.onFailure { appState.report(it) }

        tvResultStatus?.text = "聚合完成 · ${aggHits.size} 条"
        if (aggHits.isEmpty()) {
            tvEmpty?.visibility = View.VISIBLE
            tvEmpty?.text = "「$query」在允许聚合的来源中没有结果"
        }
    }

    private fun openHit(hit: SearchHit) {
        val term = etQuery?.text?.toString()?.trim().orEmpty()
        if (term.isNotEmpty()) {
            appState.bg.launch {
                runCatching { appState.call("prefs.pushSearch", JsonObject(mapOf("query" to JsonPrimitive(term)))) }
            }
        }
        if (hit.isSourceItem) {
            host?.navigate(TvRoute.SourceDetail(hit.serverId.orEmpty(), hit.id))
            return
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val targetSid = hit.serverId
            if (!targetSid.isNullOrBlank() && appState.session.value?.server != targetSid) {
                val ok = runCatching {
                    appState.call("account.setActiveServer", JsonObject(mapOf("server_id" to JsonPrimitive(targetSid))))
                    appState.refreshSession()
                }.isSuccess
                if (!ok) {
                    host?.showToast("切换服务器失败")
                    return@launch
                }
            }
            if (hit.type == "Episode") {
                host?.navigate(TvRoute.Episode(hit.id))
            } else {
                host?.navigate(TvRoute.Detail(hit.id, hit.type.ifBlank { "Movie" }))
            }
        }
    }

    private fun observeCompanion() {
        viewLifecycleOwner.lifecycleScope.launch {
            launch {
                TvCompanionTextBus.events.collect { ev ->
                    etQuery?.setText(ev.text)
                    etQuery?.setSelection(ev.text.length)
                    if (ev.submit) triggerSearch(immediate = true)
                }
            }
            launch {
                core.events.collect { ev ->
                    if (ev.name == "companion.status") renderQr(ev.data.obj())
                }
            }
            while (isActive) {
                renderQr(runCatching { appState.call("companion.status") }.getOrNull().obj())
                delay(6000)
            }
        }
    }

    private fun renderQr(s: JsonObject?) {
        val url = s?.takeIf { it.bool("enabled") }?.str("url")
        if (url.isNullOrBlank()) {
            tvQrHint?.text = "设置 → 通用开启手机伴侣"
            ivQr?.setImageDrawable(null)
            return
        }
        tvQrHint?.text = url
        if (url != lastQrUrl) {
            lastQrUrl = url
            ivQr?.setImageBitmap(QrCodeHelper.generate(url, 180))
        }
    }

    override fun onDestroyView() {
        searchJob?.cancel()
        TvCompanionTextBus.onFieldFocusChanged(false)
        rvResults?.adapter = null
        etQuery = null
        ivQr = null
        tvQrHint = null
        btnScopeCurrent = null
        btnScopeAgg = null
        btnToggleEps = null
        tvResultStatus = null
        tvEmpty = null
        rvResults = null
        super.onDestroyView()
    }

    private class SearchResultAdapter(
        private val onClick: (SearchHit) -> Unit,
    ) : RecyclerView.Adapter<SearchResultAdapter.VH>() {

        private var items: List<SearchHit> = emptyList()

        fun submit(list: List<SearchHit>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_card_focus)
                setPadding(6, 6, 6, 8)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(6, 6, 6, 10) }
            }
            val iv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundResource(R.drawable.bg_placeholder)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 196)
            }
            val tvTitle = TextView(ctx).apply {
                setTextColor(Color.parseColor("#F2F5F8"))
                textSize = 13f
                maxLines = 1
                setPadding(4, 6, 4, 0)
            }
            val tvSub = TextView(ctx).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 11f
                maxLines = 1
                setPadding(4, 2, 4, 0)
            }
            card.addView(iv)
            card.addView(tvTitle)
            card.addView(tvSub)
            FocusEffects.bind(card, scale = 1.04f)
            return VH(card, iv, tvTitle, tvSub)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvTitle.text = item.title
            holder.tvSub.text = item.sub
            holder.iv.loadPoster(item.posterUrl, 200, 300)
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun onViewRecycled(holder: VH) {
            holder.iv.clearGlide()
            super.onViewRecycled(holder)
        }

        override fun getItemCount(): Int = items.size

        class VH(root: View, val iv: ImageView, val tvTitle: TextView, val tvSub: TextView) :
            RecyclerView.ViewHolder(root)
    }

    companion object {
        fun newInstance(): SearchFragment = SearchFragment()
    }
}
