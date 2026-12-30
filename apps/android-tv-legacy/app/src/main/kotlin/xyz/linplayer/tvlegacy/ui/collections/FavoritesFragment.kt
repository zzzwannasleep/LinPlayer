package xyz.linplayer.tvlegacy.ui.collections

import android.app.AlertDialog
import android.graphics.Rect
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.PosterCardAdapter
import xyz.linplayer.tvlegacy.ui.common.PosterCardModel

class FavoritesFragment : BaseTvFragment() {

    private data class FavCard(
        val id: String,
        val title: String,
        val sub: String,
        val type: String,
        val posterUrl: String?,
        val sourceServerId: String? = null,
        val removed: Boolean = false,
    )

    private val sortOptions = listOf(
        "favorited" to "收藏时间",
        "name" to "名称",
        "updated" to "更新时间",
        "rating" to "评分",
    )

    private var tvCount: TextView? = null
    private var tvEmpty: TextView? = null
    private var rvList: RecyclerView? = null
    private var btnSort: Button? = null
    private lateinit var adapter: PosterCardAdapter
    private var sortIdx: Int = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_list_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.tvTitle).text = "收藏"
        tvCount = view.findViewById(R.id.tvCount)
        tvEmpty = view.findViewById(R.id.tvEmpty)

        val actions = view.findViewById<LinearLayout>(R.id.layoutActions)
        val btnHistory = makeActionButton("观看历史") { host?.navigate(TvRoute.History) }
        btnSort = makeActionButton("排序：${sortOptions[sortIdx].second}") { openSortDialog() }
        val btnRefresh = makeActionButton("刷新") { loadFavorites() }
        actions.addView(btnHistory)
        actions.addView(btnSort)
        actions.addView(btnRefresh)

        adapter = PosterCardAdapter(
            onClick = { card, _ ->
                val fav = card.payload as? FavCard ?: return@PosterCardAdapter
                openCard(fav)
            },
            onLongClick = { card, _ ->
                val fav = card.payload as? FavCard ?: return@PosterCardAdapter
                confirmUnfavorite(fav)
            },
        )
        val gapPx = resources.getDimensionPixelSize(R.dimen.tv_card_gap)
        val gridLm = GridLayoutManager(requireContext(), 6)
        rvList = view.findViewById<RecyclerView>(R.id.rvList).apply {
            layoutManager = gridLm
            itemAnimator = null
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(
                    outRect: Rect,
                    itemView: View,
                    parent: RecyclerView,
                    state: RecyclerView.State,
                ) {
                    outRect.bottom = gapPx
                }
            })
            adapter = this@FavoritesFragment.adapter
            post {
                if (!isAdded) return@post
                val availWidth = width - paddingLeft - paddingRight
                val cardWidthPx = resources.getDimensionPixelSize(R.dimen.tv_poster_width)
                if (availWidth > 0 && cardWidthPx > 0) {
                    val cols = ((availWidth + gapPx) / (cardWidthPx + gapPx)).coerceIn(5, 7)
                    if (gridLm.spanCount != cols) {
                        gridLm.spanCount = cols
                    }
                }
            }
        }

        loadFavorites()
    }

    private fun loadFavorites() {
        viewLifecycleOwner.lifecycleScope.launch {
            val cards = mutableListOf<FavCard>()
            val sortKey = sortOptions[sortIdx].first

            val embyRes = runCatching {
                appState.call(
                    "emby.listFavorites",
                    JsonObject(mapOf("sort_by" to JsonPrimitive(sortKey), "sort_order" to JsonPrimitive("desc"))),
                )
            }.getOrNull()
            Item.list(embyRes).forEach { item ->
                cards += FavCard(
                    id = item.id,
                    title = item.cardTitle,
                    sub = item.cardSub ?: if (item.isSeries) "剧集" else "电影",
                    type = item.type,
                    posterUrl = appState.itemImageUrl(item, "Primary", 330),
                )
            }

            val srcGroups = runCatching { appState.call("source.favorites") }
                .getOrNull().arr().mapNotNull { it.obj() }
            srcGroups.forEach { g ->
                val sid = g.str("server_id") ?: ""
                val sName = g.str("server_name") ?: sid
                val removed = g.bool("removed")
                g["items"].arr().mapNotNull { it.obj() }.forEach { o ->
                    val id = o.str("id") ?: return@forEach
                    val poster = o["poster"].obj().str("url")
                    cards += FavCard(
                        id = id,
                        title = o.str("title") ?: "",
                        sub = if (removed) "$sName (已移除)" else sName,
                        type = "Source",
                        posterUrl = appState.proxiedImage(poster, 330),
                        sourceServerId = sid,
                        removed = removed,
                    )
                }
            }

            tvCount?.text = "${cards.size} 项"
            tvEmpty?.visibility = if (cards.isEmpty()) View.VISIBLE else View.GONE
            tvEmpty?.text = "还没有收藏内容，在详情页点击收藏后会显示在这里"
            adapter.submitList(
                cards.map { c ->
                    PosterCardModel(
                        id = "${c.sourceServerId ?: "emby"}:${c.id}",
                        title = c.title,
                        subtitle = c.sub.takeIf { it.isNotBlank() },
                        imageUrl = c.posterUrl,
                        payload = c,
                    )
                }
            )
        }
    }

    private fun openCard(card: FavCard) {
        if (card.sourceServerId != null) {
            if (card.removed) {
                appState.toast("这个来源已经移除了")
            } else {
                host?.navigate(TvRoute.SourceDetail(card.sourceServerId, card.id))
            }
            return
        }
        if (card.type == "Episode") {
            host?.navigate(TvRoute.Episode(card.id))
        } else {
            host?.navigate(TvRoute.Detail(card.id, card.type.ifBlank { "Movie" }))
        }
    }

    private fun confirmUnfavorite(card: FavCard) {
        if (card.sourceServerId != null) return
        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle(card.title)
            .setItems(arrayOf("取消收藏")) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    runCatching {
                        appState.call(
                            "emby.setFavorite",
                            JsonObject(mapOf("item_id" to JsonPrimitive(card.id), "fav" to JsonPrimitive(false))),
                        )
                    }.onSuccess {
                        appState.toast("已取消收藏", ToastKind.Ok)
                        loadFavorites()
                    }.onFailure { appState.report(it) }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun openSortDialog() {
        val labels = sortOptions.map { it.second }.toTypedArray()
        AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
            .setTitle("排序方式")
            .setSingleChoiceItems(labels, sortIdx) { d, which ->
                sortIdx = which
                btnSort?.text = "排序：${sortOptions[sortIdx].second}"
                d.dismiss()
                loadFavorites()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun makeActionButton(label: String, onClick: () -> Unit): Button =
        Button(requireContext(), null, 0, R.style.TvButton).apply {
            text = label
            isFocusable = true
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                resources.getDimensionPixelSize(R.dimen.tv_control_height),
            ).apply { leftMargin = 10 }
            FocusEffects.bind(this, scale = 1.0f)
            setOnClickListener { onClick() }
        }

    override fun onDestroyView() {
        rvList?.adapter = null
        tvCount = null
        tvEmpty = null
        rvList = null
        btnSort = null
        super.onDestroyView()
    }

    companion object {
        fun newInstance(): FavoritesFragment = FavoritesFragment()
    }
}
