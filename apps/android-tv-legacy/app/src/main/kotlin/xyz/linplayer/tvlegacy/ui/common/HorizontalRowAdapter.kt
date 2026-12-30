package xyz.linplayer.tvlegacy.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.leanback.widget.HorizontalGridView
import androidx.recyclerview.widget.RecyclerView
import xyz.linplayer.tvlegacy.R

data class SectionRowModel(
    val id: String,
    val title: String,
    val meta: String? = null,
    val isLandscape: Boolean = false,
    val posters: List<PosterCardModel> = emptyList(),
    val landscapes: List<LandscapeCardModel> = emptyList(),
    val onTitleClick: (() -> Unit)? = null,
)

/**
 * Vertical list of titled horizontal shelves.
 * Every nested [HorizontalGridView] shares a single [RecyclerView.RecycledViewPool]
 * and disables item animations for smooth scrolling on low-RAM Android 5-7 TV boxes.
 */
class HorizontalRowAdapter(
    private val onPosterClick: (SectionRowModel, PosterCardModel) -> Unit,
    private val onPosterLongClick: ((SectionRowModel, PosterCardModel) -> Unit)? = null,
    private val onPosterFocus: ((SectionRowModel, PosterCardModel) -> Unit)? = null,
    private val onLandscapeClick: ((SectionRowModel, LandscapeCardModel) -> Unit)? = null,
    private val onLandscapeLongClick: ((SectionRowModel, LandscapeCardModel) -> Unit)? = null,
    private val onLandscapeFocus: ((SectionRowModel, LandscapeCardModel) -> Unit)? = null,
) : RecyclerView.Adapter<HorizontalRowAdapter.RowHolder>() {

    private val sharedPool = RecyclerView.RecycledViewPool().apply {
        setMaxRecycledViews(PosterCardAdapter.VIEW_TYPE_POSTER, 24)
        setMaxRecycledViews(LandscapeCardAdapter.VIEW_TYPE_LANDSCAPE, 16)
    }

    private val rows = ArrayList<SectionRowModel>()

    fun submitRows(list: List<SectionRowModel>) {
        rows.clear()
        rows.addAll(list)
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RowHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_section_row, parent, false)
        return RowHolder(view)
    }

    override fun onBindViewHolder(holder: RowHolder, position: Int) {
        holder.bind(rows[position])
    }

    inner class RowHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val titleView: TextView = view.findViewById(R.id.rowTitle)
        private val metaView: TextView = view.findViewById(R.id.rowMeta)
        private val grid: HorizontalGridView = view.findViewById(R.id.rowList)

        private var currentRow: SectionRowModel? = null

        private val posterAdapter = PosterCardAdapter(
            onClick = { item, _ -> currentRow?.let { onPosterClick(it, item) } },
            onLongClick = if (onPosterLongClick != null) {
                { item, _ -> currentRow?.let { onPosterLongClick.invoke(it, item) } }
            } else {
                null
            },
            onFocus = if (onPosterFocus != null) {
                { item, _ -> currentRow?.let { onPosterFocus.invoke(it, item) } }
            } else {
                null
            },
        )

        private val landscapeAdapter = LandscapeCardAdapter(
            onClick = { item, _ -> currentRow?.let { onLandscapeClick?.invoke(it, item) } },
            onLongClick = if (onLandscapeLongClick != null) {
                { item, _ -> currentRow?.let { onLandscapeLongClick.invoke(it, item) } }
            } else {
                null
            },
            onFocus = if (onLandscapeFocus != null) {
                { item, _ -> currentRow?.let { onLandscapeFocus.invoke(it, item) } }
            } else {
                null
            },
        )

        init {
            grid.itemAnimator = null
            grid.setRecycledViewPool(sharedPool)
            grid.setHorizontalSpacing(
                view.resources.getDimensionPixelSize(R.dimen.tv_card_gap)
            )
            grid.setNumRows(1)
        }

        fun bind(row: SectionRowModel) {
            currentRow = row
            val click = row.onTitleClick
            titleView.text = row.title
            titleView.isFocusable = click != null
            titleView.isFocusableInTouchMode = false
            titleView.isClickable = click != null
            if (click != null) {
                titleView.setBackgroundResource(R.drawable.bg_nav_item)
                titleView.setOnClickListener { click() }
            } else {
                titleView.background = null
                titleView.setOnClickListener(null)
            }

            if (row.meta.isNullOrBlank()) {
                metaView.visibility = View.GONE
            } else {
                metaView.visibility = View.VISIBLE
                metaView.text = row.meta
            }

            val res = itemView.resources
            val cardHeightPx = res.getDimensionPixelSize(
                if (row.isLandscape) R.dimen.tv_landscape_card_height else R.dimen.tv_poster_height
            )
            val extraContentPx = (74f * res.displayMetrics.density + 0.5f).toInt()
            val rowHeightPx = cardHeightPx + extraContentPx
            val targetHeightPx = rowHeightPx + grid.paddingTop + grid.paddingBottom
            val lp = grid.layoutParams
            if (lp != null && lp.height != targetHeightPx) {
                lp.height = targetHeightPx
                grid.layoutParams = lp
            }
            grid.setRowHeight(rowHeightPx)

            if (row.isLandscape) {
                if (grid.adapter !== landscapeAdapter) {
                    grid.adapter = landscapeAdapter
                }
                landscapeAdapter.submitList(row.landscapes)
            } else {
                if (grid.adapter !== posterAdapter) {
                    grid.adapter = posterAdapter
                }
                posterAdapter.submitList(row.posters)
            }
        }
    }
}
