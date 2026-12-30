package xyz.linplayer.tvlegacy.ui.local

import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.arr
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.dbl
import xyz.linplayer.tvlegacy.data.long
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.data.strList
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import xyz.linplayer.tvlegacy.ui.common.clearGlide
import xyz.linplayer.tvlegacy.ui.common.loadBackdrop
import xyz.linplayer.tvlegacy.ui.common.loadPoster

class LocalPosterDetailFragment : BaseTvFragment() {

    private data class SeasonInfo(val id: String, val name: String, val index: Long?)

    private val itemId: String get() = arguments?.getString(ARG_ITEM_ID).orEmpty()
    private val initialType: String get() = arguments?.getString(ARG_TYPE) ?: "Movie"

    private var ivBackdrop: ImageView? = null
    private var ivPoster: ImageView? = null
    private var tvTitle: TextView? = null
    private var tvMeta: TextView? = null
    private var tvOverview: TextView? = null
    private var tvStatus: TextView? = null
    private var layoutButtons: LinearLayout? = null
    private var tvSectionLines: TextView? = null
    private var rvLines: RecyclerView? = null
    private var tvSectionEpisodes: TextView? = null
    private var rvEpisodes: RecyclerView? = null

    private lateinit var seasonAdapter: SeasonAdapter
    private lateinit var episodeAdapter: EpisodeAdapter

    private var detailObj: JsonObject? = null
    private var seasons: List<SeasonInfo> = emptyList()
    private var selectedSeasonIndex: Int = 0
    private var episodes: List<Item> = emptyList()
    private var isFav: Boolean = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_source_detail, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        ivBackdrop = view.findViewById(R.id.ivBackdrop)
        ivPoster = view.findViewById(R.id.ivPoster)
        tvTitle = view.findViewById(R.id.tvTitle)
        tvMeta = view.findViewById(R.id.tvMeta)
        tvOverview = view.findViewById(R.id.tvOverview)
        tvStatus = view.findViewById(R.id.tvStatus)
        layoutButtons = view.findViewById(R.id.layoutButtons)
        tvSectionLines = view.findViewById(R.id.tvSectionLines)
        rvLines = view.findViewById(R.id.rvLines)
        tvSectionEpisodes = view.findViewById(R.id.tvSectionEpisodes)
        rvEpisodes = view.findViewById(R.id.rvEpisodes)

        seasonAdapter = SeasonAdapter { idx ->
            selectedSeasonIndex = idx
            seasonAdapter.submit(seasons, selectedSeasonIndex)
            loadSeasonEpisodes()
        }
        rvLines?.apply {
            layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            itemAnimator = null
            adapter = seasonAdapter
        }

        episodeAdapter = EpisodeAdapter { ep ->
            host?.openPlayer(TvRoute.Player(ep.id, ep.cardTitle))
        }
        rvEpisodes?.apply {
            layoutManager = GridLayoutManager(requireContext(), 4)
            itemAnimator = null
            adapter = episodeAdapter
        }

        loadDetail()
    }

    private fun loadDetail() {
        tvStatus?.visibility = View.VISIBLE
        tvStatus?.text = "正在加载详情…"
        viewLifecycleOwner.lifecycleScope.launch {
            val res = runCatching {
                appState.call("emby.itemDetail", jsonObj("item_id" to itemId)).obj()
            }
            val d = res.getOrNull()
            if (d == null) {
                tvStatus?.text = "加载失败：${res.exceptionOrNull()?.message ?: "未知错误"}"
                return@launch
            }
            detailObj = d
            isFav = d.bool("is_favorite")
            tvStatus?.visibility = View.GONE

            val title = d.str("name") ?: ""
            val type = d.str("type_") ?: initialType
            val isSeries = type == "Series" || type == "Season"

            tvTitle?.text = title
            val metaParts = listOfNotNull(
                d.dbl("rating")?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
                d.long("year")?.toString(),
                d.dbl("runtime_secs")?.takeIf { it > 0 }?.let { "${(it / 60).toLong()} 分钟" },
                d.strList("genres").take(4).joinToString(" / ").takeIf { it.isNotBlank() },
            )
            tvMeta?.text = metaParts.joinToString(" · ")
            tvOverview?.text = d.str("overview")?.takeIf { it.isNotBlank() } ?: "暂无简介"

            val backdrop = appState.detailImageUrl(d, itemId, "Backdrop", 720)
            val poster = appState.detailImageUrl(d, itemId, "Primary", 360)
            ivBackdrop?.loadBackdrop(backdrop, 640, 360)
            ivPoster?.loadPoster(poster, 240, 360)

            renderButtons(title, isSeries)

            if (isSeries) {
                val rawSeasons = runCatching {
                    appState.call("emby.seriesSeasons", jsonObj("series_id" to itemId))
                }.getOrNull().arr().mapNotNull { it.obj() }
                seasons = rawSeasons.mapIndexedNotNull { idx, o ->
                    val sid = o.str("id") ?: return@mapIndexedNotNull null
                    SeasonInfo(sid, o.str("name")?.takeIf { it.isNotBlank() } ?: "第 ${idx + 1} 季", o.long("index"))
                }
                if (seasons.isNotEmpty()) {
                    tvSectionLines?.visibility = View.VISIBLE
                    tvSectionLines?.text = "分季"
                    rvLines?.visibility = View.VISIBLE
                    selectedSeasonIndex = 0
                    seasonAdapter.submit(seasons, selectedSeasonIndex)
                    loadSeasonEpisodes()
                }
            } else {
                tvSectionLines?.visibility = View.GONE
                rvLines?.visibility = View.GONE
                tvSectionEpisodes?.visibility = View.GONE
                rvEpisodes?.visibility = View.GONE
            }
        }
    }

    private fun loadSeasonEpisodes() {
        val season = seasons.getOrNull(selectedSeasonIndex) ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            val res = runCatching {
                appState.call(
                    "emby.seasonEpisodes",
                    jsonObj("parent_id" to season.id, "start_index" to 0, "limit" to 200),
                )
            }.getOrNull()
            episodes = Item.list(res)
            tvSectionEpisodes?.visibility = View.VISIBLE
            tvSectionEpisodes?.text = "选集 (${episodes.size})"
            rvEpisodes?.visibility = View.VISIBLE
            episodeAdapter.submit(episodes)
        }
    }

    private fun renderButtons(title: String, isSeries: Boolean) {
        val box = layoutButtons ?: return
        box.removeAllViews()

        val btnPlay = makeBtn(if ((detailObj.dbl("resume_secs") ?: 0.0) > 0) "继续播放" else "立即播放") {
            if (isSeries) {
                val ep = episodes.firstOrNull { it.resumeSecs > 0 && !it.played }
                    ?: episodes.firstOrNull { !it.played }
                    ?: episodes.firstOrNull()
                if (ep != null) {
                    host?.openPlayer(TvRoute.Player(ep.id, ep.cardTitle))
                } else {
                    appState.toast("当前分季暂无可播放集数")
                }
            } else {
                host?.openPlayer(TvRoute.Player(itemId, title))
            }
        }
        val btnFav = makeBtn(if (isFav) "已收藏" else "收藏") { toggleFavorite(title, isSeries) }
        val btnRematch = makeBtn("重新匹配") { openRematchDialog(title, isSeries) }

        box.addView(btnPlay)
        box.addView(btnFav)
        box.addView(btnRematch)
        btnPlay.post { btnPlay.requestFocus() }
    }

    private fun toggleFavorite(title: String, isSeries: Boolean) {
        val next = !isFav
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("emby.setFavorite", jsonObj("item_id" to itemId, "fav" to next))
            }.onSuccess {
                isFav = next
                appState.toast(if (next) "已加入收藏" else "已取消收藏", ToastKind.Ok)
                renderButtons(title, isSeries)
            }.onFailure { appState.report(it) }
        }
    }

    private fun openRematchDialog(title: String, isSeries: Boolean) {
        val serverId = appState.activeAccount.value?.server.orEmpty()
        if (serverId.isBlank()) return
        val ctx = requireContext()
        val et = EditText(ctx).apply {
            setText(title)
            setTextColor(Color.WHITE)
        }
        AlertDialog.Builder(ctx, R.style.TvDialogTheme)
            .setTitle("TMDB 重新匹配")
            .setView(et)
            .setPositiveButton("搜索") { _, _ ->
                val q = et.text.toString().trim()
                if (q.isNotBlank()) searchAndPickMatch(serverId, q, if (isSeries) "tv" else "movie")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun searchAndPickMatch(serverId: String, query: String, mediaType: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            val cands = runCatching {
                appState.call("localmedia.searchMatch", jsonObj("query" to query, "media_type" to mediaType))
            }.getOrNull().obj()?.get("candidates").arr().mapNotNull { it.obj() }.take(8)
            if (cands.isEmpty()) {
                appState.toast("未找到 TMDB 匹配候选")
                return@launch
            }
            val labels = cands.map { c ->
                val t = c.str("title") ?: c.str("original_title") ?: ""
                val y = c.long("year")?.takeIf { it > 0 }?.let { " ($it)" } ?: ""
                val kind = if (c.str("media_type") == "tv") "[剧集] " else "[电影] "
                "$kind$t$y"
            }.toTypedArray()

            AlertDialog.Builder(requireContext(), R.style.TvDialogTheme)
                .setTitle("选择匹配条目")
                .setItems(labels) { _, which ->
                    val chosen = cands[which]
                    val tmdbId = chosen.long("tmdb_id") ?: return@setItems
                    val mt = chosen.str("media_type") ?: mediaType
                    viewLifecycleOwner.lifecycleScope.launch {
                        runCatching {
                            appState.call(
                                "localmedia.applyMatch",
                                jsonObj("server_id" to serverId, "target_id" to itemId, "media_type" to mt, "tmdb_id" to tmdbId),
                            )
                        }.onSuccess { res ->
                            val newId = res.obj().str("new_item_id")
                            appState.toast("重新匹配成功", ToastKind.Ok)
                            if (!newId.isNullOrBlank() && newId != itemId) {
                                host?.nav?.replaceTop(TvRoute.LocalPosterDetail(newId, initialType))
                            } else {
                                loadDetail()
                            }
                        }.onFailure { appState.report(it) }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    private fun makeBtn(label: String, onClick: () -> Unit): Button =
        Button(requireContext(), null, 0, R.style.TvButton).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                resources.getDimensionPixelSize(R.dimen.tv_control_height),
            ).apply { rightMargin = 12 }
            FocusEffects.bind(this)
            setOnClickListener { onClick() }
        }

    private fun jsonObj(vararg pairs: Pair<String, Any>): JsonObject =
        JsonObject(pairs.associate { (k, v) ->
            k to when (v) {
                is JsonElement -> v
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        })

    override fun onDestroyView() {
        ivBackdrop?.clearGlide()
        ivPoster?.clearGlide()
        ivBackdrop = null
        ivPoster = null
        tvTitle = null
        tvMeta = null
        tvOverview = null
        tvStatus = null
        layoutButtons = null
        tvSectionLines = null
        rvLines = null
        tvSectionEpisodes = null
        rvEpisodes = null
        super.onDestroyView()
    }

    private class SeasonAdapter(
        private val onSelect: (Int) -> Unit,
    ) : RecyclerView.Adapter<SeasonAdapter.VH>() {

        private var items: List<SeasonInfo> = emptyList()
        private var selected: Int = 0

        fun submit(list: List<SeasonInfo>, sel: Int) {
            items = list
            selected = sel
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val btn = Button(parent.context, null, 0, R.style.TvButton).apply {
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    parent.resources.getDimensionPixelSize(R.dimen.tv_control_height),
                ).apply { rightMargin = 10 }
                FocusEffects.bind(this)
            }
            return VH(btn)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = items[position]
            holder.btn.text = s.name
            holder.btn.isSelected = position == selected
            holder.btn.setOnClickListener { onSelect(position) }
        }

        override fun getItemCount(): Int = items.size

        class VH(val btn: Button) : RecyclerView.ViewHolder(btn)
    }

    private class EpisodeAdapter(
        private val onClick: (Item) -> Unit,
    ) : RecyclerView.Adapter<EpisodeAdapter.VH>() {

        private var items: List<Item> = emptyList()

        fun submit(list: List<Item>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_button_focus)
                setPadding(14, 12, 14, 12)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(6, 6, 6, 6) }
            }
            val tvTitle = TextView(ctx).apply {
                setTextColor(Color.parseColor("#F2F5F8"))
                textSize = 13f
                maxLines = 1
            }
            val tvSub = TextView(ctx).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 11f
                maxLines = 1
                setPadding(0, 4, 0, 0)
            }
            box.addView(tvTitle)
            box.addView(tvSub)
            FocusEffects.bind(box, scale = 1.04f)
            return VH(box, tvTitle, tvSub)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val ep = items[position]
            val tag = ep.episodeNo?.let { "E%02d ".format(it) } ?: ""
            holder.tvTitle.text = "$tag${ep.name}"
            holder.tvSub.text = when {
                ep.played -> "已看完"
                ep.resumeSecs > 0 -> "观看至 ${(ep.resumeSecs / 60).toInt()} 分"
                else -> "未观看"
            }
            holder.itemView.setOnClickListener { onClick(ep) }
        }

        override fun getItemCount(): Int = items.size

        class VH(root: View, val tvTitle: TextView, val tvSub: TextView) : RecyclerView.ViewHolder(root)
    }

    companion object {
        private const val ARG_ITEM_ID = "item_id"
        private const val ARG_TYPE = "type"

        fun newInstance(itemId: String, type: String = "Movie"): LocalPosterDetailFragment =
            LocalPosterDetailFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_ITEM_ID, itemId)
                    putString(ARG_TYPE, type)
                }
            }
    }
}
