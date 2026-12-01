package com.aurumtv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.aurumtv.app.R

/**
 * Favorite row (prototype .fav-thumb): thumb + name + sub + remove star.
 * The remove star is a D-pad stop reached with → from the row (the
 * prototype has the button; the plan does not map it — see report).
 */
class FavRowAdapter(
    private val onClick: ((FavRowItem, Int) -> Unit)? = null,
    private val onRemove: ((FavRowItem, Int) -> Unit)? = null,
    private val onFocus: ((FavRowItem, Int) -> Unit)? = null,
) : RecyclerView.Adapter<FavRowAdapter.Holder>() {

    data class FavRowItem(
        val stableId: String,
        val kind: String, // CHANNEL / MOVIE / SERIES
        val name: String,
        val sub: String,
        val thumbUrl: String?,
    )

    private var items: List<FavRowItem> = emptyList()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].stableId.hashCode().toLong()

    fun setItems(newItems: List<FavRowItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun positionOf(stableId: String): Int = items.indexOfFirst { it.stableId == stableId }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_fav_row, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], position)
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val thumb: ImageView = view.findViewById(R.id.favThumb)
        private val name: MarqueeTextView = view.findViewById(R.id.favName)
        private val sub: TextView = view.findViewById(R.id.favSub)
        private val remove: TextView = view.findViewById(R.id.favRemove)

        fun bind(item: FavRowItem, position: Int) {
            if (item.thumbUrl.isNullOrBlank()) {
                thumb.setImageDrawable(null)
                thumb.setBackgroundResource(R.drawable.bg_art)
            } else {
                thumb.load(item.thumbUrl) {
                    placeholder(R.drawable.bg_art)
                    error(R.drawable.bg_art)
                }
            }
            name.text = item.name
            sub.text = item.sub
            sub.visibility = if (item.sub.isBlank()) View.GONE else View.VISIBLE
            FocusFx.attach(itemView)
            FocusFx.attach(remove)
            itemView.nextFocusRightId = R.id.favRemove
            remove.nextFocusLeftId = R.id.favRoot
            itemView.setOnFocusChangeListener { _, focused ->
                name.setRowFocused(focused)
                if (focused) onFocus?.invoke(item, bindingAdapterPosition)
            }
            itemView.setOnClickListener { onClick?.invoke(item, bindingAdapterPosition) }
            remove.setOnClickListener { onRemove?.invoke(item, bindingAdapterPosition) }
        }
    }
}
