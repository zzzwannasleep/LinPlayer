package xyz.linplayer.tvlegacy.ui.common

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import xyz.linplayer.tvlegacy.R

data class PosterCardModel(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val imageUrl: String? = null,
    val ratingText: String? = null,
    val rank: Int = 0,
    val statusBadge: String? = null,
    val payload: Any? = null,
)

class PosterCardAdapter(
    private val onClick: (PosterCardModel, Int) -> Unit,
    private val onLongClick: ((PosterCardModel, Int) -> Unit)? = null,
    private val onFocus: ((PosterCardModel, Int) -> Unit)? = null,
) : RecyclerView.Adapter<PosterCardAdapter.Holder>() {

    companion object {
        const val VIEW_TYPE_POSTER = 1
    }

    private val items = ArrayList<PosterCardModel>()

    fun submitList(list: List<PosterCardModel>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun appendList(more: List<PosterCardModel>) {
        if (more.isEmpty()) return
        val start = items.size
        items.addAll(more)
        notifyItemRangeInserted(start, more.size)
    }

    fun currentItems(): List<PosterCardModel> = items

    override fun getItemViewType(position: Int): Int = VIEW_TYPE_POSTER

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_poster_card, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.bind(item)
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        holder.poster.clearGlide()
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val poster: ImageView = view.findViewById(R.id.posterImage)
        private val rankBadge: TextView = view.findViewById(R.id.rankBadge)
        private val ratingBadge: TextView = view.findViewById(R.id.ratingBadge)
        private val statusBadge: TextView = view.findViewById(R.id.statusBadge)
        private val title: TextView = view.findViewById(R.id.cardTitle)
        private val subtitle: TextView = view.findViewById(R.id.cardSubtitle)

        private var boundItem: PosterCardModel? = null

        init {
            FocusEffects.bind(itemView, scale = 1.0f) { hasFocus ->
                applyFocusStyle(hasFocus)
                if (hasFocus) {
                    val pos = bindingAdapterPosition
                    val cur = boundItem
                    if (pos != RecyclerView.NO_POSITION && cur != null) {
                        onFocus?.invoke(cur, pos)
                    }
                }
            }
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                val cur = boundItem
                if (pos != RecyclerView.NO_POSITION && cur != null) {
                    onClick(cur, pos)
                }
            }
            itemView.setOnLongClickListener {
                val pos = bindingAdapterPosition
                val cur = boundItem
                if (pos != RecyclerView.NO_POSITION && cur != null && onLongClick != null) {
                    onLongClick.invoke(cur, pos)
                    true
                } else {
                    false
                }
            }
        }

        private fun applyFocusStyle(hasFocus: Boolean) {
            title.setTypeface(null, if (hasFocus) Typeface.BOLD else Typeface.NORMAL)
            title.setTextColor(
                ContextCompat.getColor(
                    itemView.context,
                    if (hasFocus) R.color.tv_text_primary else R.color.tv_text_secondary,
                )
            )
        }

        fun bind(item: PosterCardModel) {
            boundItem = item
            title.text = item.title
            applyFocusStyle(itemView.hasFocus())
            if (item.subtitle.isNullOrBlank()) {
                subtitle.visibility = View.GONE
            } else {
                subtitle.visibility = View.VISIBLE
                subtitle.text = item.subtitle
            }

            if (item.rank > 0) {
                rankBadge.visibility = View.VISIBLE
                rankBadge.text = "#${item.rank}"
            } else {
                rankBadge.visibility = View.GONE
            }

            if (item.ratingText.isNullOrBlank()) {
                ratingBadge.visibility = View.GONE
            } else {
                ratingBadge.visibility = View.VISIBLE
                ratingBadge.text = item.ratingText
            }

            if (item.statusBadge.isNullOrBlank()) {
                statusBadge.visibility = View.GONE
            } else {
                statusBadge.visibility = View.VISIBLE
                statusBadge.text = item.statusBadge
            }

            poster.loadPoster(item.imageUrl, 240, 360)
        }
    }
}
