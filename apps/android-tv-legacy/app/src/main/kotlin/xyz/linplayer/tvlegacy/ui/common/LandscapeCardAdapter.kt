package xyz.linplayer.tvlegacy.ui.common

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import xyz.linplayer.tvlegacy.R

data class LandscapeCardModel(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val imageUrl: String? = null,
    val topBadge: String? = null,
    val rightBadge: String? = null,
    val progress: Float = 0f,
    val dimmed: Boolean = false,
    val payload: Any? = null,
)

class LandscapeCardAdapter(
    private val onClick: (LandscapeCardModel, Int) -> Unit,
    private val onLongClick: ((LandscapeCardModel, Int) -> Unit)? = null,
    private val onFocus: ((LandscapeCardModel, Int) -> Unit)? = null,
    private val cardWidthDp: Int? = null,
    private val cardHeightDp: Int? = null,
) : RecyclerView.Adapter<LandscapeCardAdapter.Holder>() {

    companion object {
        const val VIEW_TYPE_LANDSCAPE = 2
    }

    private val items = ArrayList<LandscapeCardModel>()

    fun submitList(list: List<LandscapeCardModel>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun currentItems(): List<LandscapeCardModel> = items

    override fun getItemViewType(position: Int): Int = VIEW_TYPE_LANDSCAPE

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_landscape_card, parent, false)
        val density = parent.resources.displayMetrics.density
        if (cardWidthDp != null) {
            val widthPx = (cardWidthDp * density).toInt()
            val lp = view.layoutParams ?: ViewGroup.LayoutParams(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.width = widthPx
            view.layoutParams = lp
        }
        if (cardHeightDp != null) {
            val heightPx = (cardHeightDp * density).toInt()
            val frame = view.findViewById<View>(R.id.cardFrame)
            frame?.layoutParams?.let { flp ->
                flp.height = heightPx
                frame.layoutParams = flp
            }
        }
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    override fun onViewRecycled(holder: Holder) {
        super.onViewRecycled(holder)
        holder.image.clearGlide()
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val image: ImageView = view.findViewById(R.id.landscapeImage)
        private val topBadge: TextView = view.findViewById(R.id.topBadge)
        private val rightBadge: TextView = view.findViewById(R.id.rightBadge)
        private val progressBar: ProgressBar = view.findViewById(R.id.watchProgress)
        private val title: TextView = view.findViewById(R.id.cardTitle)
        private val subtitle: TextView = view.findViewById(R.id.cardSubtitle)

        private var boundItem: LandscapeCardModel? = null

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

        fun bind(item: LandscapeCardModel) {
            boundItem = item
            itemView.alpha = if (item.dimmed) 0.72f else 1f
            title.text = item.title
            applyFocusStyle(itemView.hasFocus())

            if (item.subtitle.isNullOrBlank()) {
                subtitle.visibility = View.GONE
            } else {
                subtitle.visibility = View.VISIBLE
                subtitle.text = item.subtitle
            }

            if (item.topBadge.isNullOrBlank()) {
                topBadge.visibility = View.GONE
            } else {
                topBadge.visibility = View.VISIBLE
                topBadge.text = item.topBadge
            }

            if (item.rightBadge.isNullOrBlank()) {
                rightBadge.visibility = View.GONE
            } else {
                rightBadge.visibility = View.VISIBLE
                rightBadge.text = item.rightBadge
            }

            if (item.progress > 0f) {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = (item.progress.coerceIn(0f, 1f) * 1000).toInt()
            } else {
                progressBar.visibility = View.GONE
            }

            image.loadBackdrop(item.imageUrl, 480, 270)
        }
    }
}
