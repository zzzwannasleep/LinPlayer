package xyz.linplayer.tvlegacy.ui.source

import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.clearGlide
import xyz.linplayer.tvlegacy.ui.common.loadPoster

class SourceCategoryFragment : BaseTvFragment() {

    private val serverId: String get() = arguments?.getString(ARG_SERVER_ID).orEmpty()
    private val catRaw: String get() = arguments?.getString(ARG_CAT).orEmpty()
    private val catObj: JsonObject? by lazy {
        runCatching { Json.parseToJsonElement(catRaw).obj() }.getOrNull()
    }

    private var tvCount: TextView? = null
    private var tvEmpty: TextView? = null
    private var rvList: RecyclerView? = null
    private var scrollChips: HorizontalScrollView? = null
    private var chipsContainer: LinearLayout? = null

    private lateinit var adapter: SourcePosterAdapter
    private val items = mutableListOf<JsonObject>()
    private val activeFilters = mutableMapOf<String, List<String>>()
    private var nextCursor: String? = null
    private var busy: Boolean = false
    private var done: Boolean = false
    private var gen: Int = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_list_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.tvTitle).text = catObj.str("name") ?: "分类"
        tvCount = view.findViewById(R.id.tvCount)
        tvEmpty = view.findViewById(R.id.tvEmpty)
        scrollChips = view.findViewById(R.id.scrollChips)
        chipsContainer = view.findViewById(R.id.chipsContainer)

        val actions = view.findViewById<LinearLayout>(R.id.layoutActions)
        val btnRefresh = Button(requireContext(), null, 0, R.style.TvButton).apply {
            text = "刷新"
            FocusEffects.bind(this)
            setOnClickListener { resetAndLoad() }
        }
        actions.addView(btnRefresh)

        renderFilterChips()

        adapter = SourcePosterAdapter(
            imageResolver = { url -> appState.proxiedImage(url, 330) },
            onClick = { item ->
                val targetSid = item.str("source")?.takeIf { it.isNotBlank() } ?: serverId
                val itemId = item.str("id") ?: return@SourcePosterAdapter
                host?.navigate(TvRoute.SourceDetail(targetSid, itemId))
            },
        )
        val glm = GridLayoutManager(requireContext(), 5)
        rvList = view.findViewById<RecyclerView>(R.id.rvList).apply {
            layoutManager = glm
            itemAnimator = null
            adapter = this@SourceCategoryFragment.adapter
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    val last = glm.findLastVisibleItemPosition()
                    if (!busy && !done && items.isNotEmpty() && last >= items.size - 10) {
                        loadMore(gen)
                    }
                }
            })
        }

        resetAndLoad()
    }

    private fun renderFilterChips() {
        val container = chipsContainer ?: return
        container.removeAllViews()
        val filterDims = catObj?.get("filters").arr().mapNotNull { it.obj() }
        if (filterDims.isEmpty()) {
            scrollChips?.visibility = View.GONE
            return
        }
        scrollChips?.visibility = View.VISIBLE
        val ctx = requireContext()

        filterDims.forEach { dim ->
            val key = dim.str("key") ?: return@forEach
            val multi = dim.bool("multi")
            val dimLabel = TextView(ctx).apply {
                text = (dim.str("name") ?: key) + ":"
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 12f
                setPadding(12, 0, 8, 0)
            }
            container.addView(dimLabel)

            dim["options"].arr().mapNotNull { it.obj() }.forEach { opt ->
                val v = opt.str("value") ?: ""
                val cur = activeFilters[key].orEmpty()
                val selected = if (v.isEmpty()) cur.isEmpty() else v in cur
                val chip = Button(ctx, null, 0, R.style.TvButton).apply {
                    text = opt.str("name") ?: v.ifBlank { "全部" }
                    isSelected = selected
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        (34 * resources.displayMetrics.density).toInt(),
                    ).apply { rightMargin = 8 }
                    FocusEffects.bind(this)
                    setOnClickListener {
                        activeFilters[key] = when {
                            v.isEmpty() -> emptyList()
                            multi -> if (v in cur) cur - v else cur + v
                            else -> listOf(v)
                        }
                        renderFilterChips()
                        resetAndLoad()
                    }
                }
                container.addView(chip)
            }
        }
    }

    private fun resetAndLoad() {
        gen++
        items.clear()
        nextCursor = null
        done = false
        busy = false
        adapter.submit(emptyList())
        tvEmpty?.visibility = View.GONE
        loadMore(gen)
    }

    private fun loadMore(targetGen: Int) {
        if (busy || done) return
        busy = true
        val filtersJson = JsonObject(
            activeFilters.filterValues { it.isNotEmpty() }.mapValues { (_, vals) ->
                JsonArray(vals.map { JsonPrimitive(it) })
            },
        )
        val payload = buildMap<String, JsonElement> {
            put("server_id", JsonPrimitive(serverId))
            put("category_id", JsonPrimitive(catObj.str("id") ?: ""))
            put("filters", filtersJson)
            nextCursor?.let { put("cursor", JsonPrimitive(it)) }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching { appState.call("source.category", JsonObject(payload)).obj() }
                .onSuccess { p ->
                    if (targetGen != gen) return@onSuccess
                    val batch = p?.get("items").arr().mapNotNull { it.obj() }
                    items.addAll(batch)
                    nextCursor = p.str("next")?.takeIf { it.isNotEmpty() }
                    done = nextCursor == null || batch.isEmpty()
                    adapter.submit(items.toList())
                    tvCount?.text = "${items.size} 项"
                    if (done && items.isEmpty()) {
                        tvEmpty?.visibility = View.VISIBLE
                        tvEmpty?.text = "这个分类下没有内容"
                    }
                }
                .onFailure { e ->
                    if (targetGen == gen) {
                        tvEmpty?.visibility = View.VISIBLE
                        tvEmpty?.text = "加载失败：${e.message ?: "未知错误"}"
                    }
                }
            if (targetGen == gen) busy = false
        }
    }

    override fun onDestroyView() {
        rvList?.adapter = null
        tvCount = null
        tvEmpty = null
        rvList = null
        scrollChips = null
        chipsContainer = null
        super.onDestroyView()
    }

    private class SourcePosterAdapter(
        private val imageResolver: (String?) -> String?,
        private val onClick: (JsonObject) -> Unit,
    ) : RecyclerView.Adapter<SourcePosterAdapter.VH>() {

        private var data: List<JsonObject> = emptyList()

        fun submit(list: List<JsonObject>) {
            data = list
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
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 210)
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
            val item = data[position]
            holder.tvTitle.text = item.str("title") ?: ""
            val year = (item.dbl("year") ?: 0.0).toInt().takeIf { it > 0 }?.toString()
            holder.tvSub.text = listOfNotNull(year, item.str("remarks")?.takeIf { it.isNotBlank() }).joinToString(" · ")
            val poster = item["poster"].obj().str("url")
            holder.iv.loadPoster(imageResolver(poster), 220, 330)
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun onViewRecycled(holder: VH) {
            holder.iv.clearGlide()
            super.onViewRecycled(holder)
        }

        override fun getItemCount(): Int = data.size

        class VH(root: View, val iv: ImageView, val tvTitle: TextView, val tvSub: TextView) :
            RecyclerView.ViewHolder(root)
    }

    companion object {
        private const val ARG_SERVER_ID = "server_id"
        private const val ARG_CAT = "cat"

        fun newInstance(serverId: String, cat: String): SourceCategoryFragment =
            SourceCategoryFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_SERVER_ID, serverId)
                    putString(ARG_CAT, cat)
                }
            }
    }
}
