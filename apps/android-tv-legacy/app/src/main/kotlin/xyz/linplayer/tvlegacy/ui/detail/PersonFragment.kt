package xyz.linplayer.tvlegacy.ui.detail

import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.leanback.widget.VerticalGridView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.Block
import xyz.linplayer.tvlegacy.data.Item
import xyz.linplayer.tvlegacy.data.block
import xyz.linplayer.tvlegacy.data.bool
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.PosterCardAdapter
import xyz.linplayer.tvlegacy.ui.common.PosterCardModel
import xyz.linplayer.tvlegacy.ui.common.clearGlide
import xyz.linplayer.tvlegacy.ui.common.loadPoster

class PersonFragment : BaseTvFragment() {

    companion object {
        private const val ARG_PERSON_ID = "person_id"
        private const val ARG_NAME = "name"
        private const val ARG_ROLE = "role"
        private const val ARG_AVATAR = "avatar_url"

        fun newInstance(
            personId: String,
            name: String,
            role: String,
            avatarUrl: String?,
        ): PersonFragment = PersonFragment().apply {
            arguments = Bundle().apply {
                putString(ARG_PERSON_ID, personId)
                putString(ARG_NAME, name)
                putString(ARG_ROLE, role)
                putString(ARG_AVATAR, avatarUrl)
            }
        }
    }

    private val personId: String get() = arguments?.getString(ARG_PERSON_ID).orEmpty()
    private val initialName: String get() = arguments?.getString(ARG_NAME).orEmpty()
    private val initialRole: String get() = arguments?.getString(ARG_ROLE).orEmpty()
    private val initialAvatar: String? get() = arguments?.getString(ARG_AVATAR)

    private lateinit var personAvatar: ImageView
    private lateinit var personRole: TextView
    private lateinit var personName: TextView
    private lateinit var personMeta: TextView
    private lateinit var personBio: TextView
    private lateinit var worksTitle: TextView
    private lateinit var worksFilterRow: LinearLayout
    private lateinit var worksGrid: VerticalGridView
    private lateinit var worksState: TextView

    private lateinit var posterAdapter: PosterCardAdapter

    private var allWorks: List<Item> = emptyList()
    private var filterMode = 0 // 0=All, 1=Movie, 2=Series
    private var loadJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_person, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        personAvatar = view.findViewById(R.id.personAvatar)
        personRole = view.findViewById(R.id.personRole)
        personName = view.findViewById(R.id.personName)
        personMeta = view.findViewById(R.id.personMeta)
        personBio = view.findViewById(R.id.personBio)
        worksTitle = view.findViewById(R.id.worksTitle)
        worksFilterRow = view.findViewById(R.id.worksFilterRow)
        worksGrid = view.findViewById(R.id.worksGrid)
        worksState = view.findViewById(R.id.worksState)

        personName.text = initialName.ifBlank { "演职人员" }
        if (initialRole.isNotBlank()) {
            personRole.visibility = View.VISIBLE
            personRole.text = initialRole
        }
        personAvatar.loadPoster(initialAvatar, 240, 360)

        posterAdapter = PosterCardAdapter(
            onClick = { card, _ ->
                val item = card.payload as? Item ?: return@PosterCardAdapter
                host?.navigate(TvRoute.Detail(item.id, item.type.ifBlank { "Movie" }))
            },
        )
        worksGrid.itemAnimator = null
        worksGrid.setNumColumns(6)
        worksGrid.setHorizontalSpacing(resources.getDimensionPixelSize(R.dimen.tv_card_gap))
        worksGrid.setVerticalSpacing(resources.getDimensionPixelSize(R.dimen.tv_card_gap))
        worksGrid.adapter = posterAdapter

        loadPerson()
    }

    override fun onDestroyView() {
        loadJob?.cancel()
        personAvatar.clearGlide()
        super.onDestroyView()
    }

    private fun loadPerson() {
        loadJob?.cancel()
        worksState.visibility = View.VISIBLE
        worksState.text = "正在加载参演作品…"

        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            launch {
                val res = appState.block(
                    "emby.personDetail",
                    buildJsonObject {
                        put("person_id", JsonPrimitive(personId))
                        put("person_name", JsonPrimitive(initialName))
                    },
                )
                if (res is Block.Ok) {
                    bindPersonDetail(res.value.obj() ?: JsonObject(emptyMap()))
                } else if (res is Block.Fail) {
                    personBio.text = "人物简介暂不可用：${res.message}"
                }
            }

            launch {
                val res = appState.block(
                    "emby.personItems",
                    buildJsonObject {
                        put("person_id", JsonPrimitive(personId))
                        put("limit", JsonPrimitive(60))
                    },
                )
                when (res) {
                    is Block.Fail -> {
                        worksState.visibility = View.VISIBLE
                        worksState.text = "参演作品加载失败：${res.message}"
                    }
                    is Block.Ok -> {
                        allWorks = Item.list(res.value)
                        rebuildFilters()
                        renderWorks()
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun bindPersonDetail(d: JsonObject) {
        val displayName = d.str("name")?.takeIf { it.isNotBlank() } ?: initialName.ifBlank { "演职人员" }
        personName.text = displayName

        val role = initialRole.ifBlank { d.str("known_for").orEmpty() }
        if (role.isNotBlank()) {
            personRole.visibility = View.VISIBLE
            personRole.text = role
        }

        val avatar = d.str("image_url")?.takeIf { it.isNotBlank() }?.let { appState.proxiedImage(it, 360) }
            ?: if (d.bool("has_primary")) {
                appState.imageUrl(d.str("id")?.takeIf { it.isNotBlank() } ?: personId, "Primary", 360)
            } else {
                initialAvatar
            }
        personAvatar.loadPoster(avatar, 240, 360)

        val metaBits = buildList {
            d.str("birthday")?.takeIf { it.isNotBlank() }?.let { add("生于 ${it.take(10)}") }
            d.str("death_day")?.takeIf { it.isNotBlank() }?.let { add("卒于 ${it.take(10)}") }
            d.str("birth_place")?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        personMeta.text = metaBits.joinToString("  ·  ")

        val bio = d.str("overview")?.trim().orEmpty()
        personBio.text = bio.ifBlank { "这个人物没有生平简介。" }
    }

    private fun rebuildFilters() {
        val ctx = context ?: return
        val movieCount = allWorks.count { it.type == "Movie" }
        val seriesCount = allWorks.count { it.type == "Series" }
        if (movieCount == 0 || seriesCount == 0) {
            worksFilterRow.visibility = View.GONE
            filterMode = 0
            return
        }
        worksFilterRow.visibility = View.VISIBLE
        worksFilterRow.removeAllViews()
        val gap = resources.getDimensionPixelSize(R.dimen.tv_card_gap)

        val labels = listOf(
            "全部 (${allWorks.size})",
            "电影 ($movieCount)",
            "剧集 ($seriesCount)",
        )
        labels.forEachIndexed { idx, label ->
            val btn = Button(ContextThemeWrapper(ctx, R.style.TvButton), null, 0).apply {
                text = if (idx == filterMode) "● $label" else label
                setOnClickListener {
                    if (idx != filterMode) {
                        filterMode = idx
                        rebuildFilters()
                        renderWorks()
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = gap }
            worksFilterRow.addView(btn, lp)
        }
    }

    private fun renderWorks() {
        val shown = when (filterMode) {
            1 -> allWorks.filter { it.type == "Movie" }
            2 -> allWorks.filter { it.type == "Series" }
            else -> allWorks
        }
        worksTitle.text = "参演作品 (${shown.size})"
        if (shown.isEmpty()) {
            worksState.visibility = View.VISIBLE
            worksState.text = "当前服务器媒体库中没有找到参演作品"
            posterAdapter.submitList(emptyList())
            return
        }
        worksState.visibility = View.GONE
        posterAdapter.submitList(
            shown.map { item ->
                PosterCardModel(
                    id = item.id,
                    title = item.cardTitle,
                    subtitle = item.year?.toString(),
                    imageUrl = appState.itemImageUrl(item, "Primary", 360),
                    ratingText = item.rating?.takeIf { it > 0 }?.let { "★ %.1f".format(it) },
                    payload = item,
                )
            }
        )
    }
}
