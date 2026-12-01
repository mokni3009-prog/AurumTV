package com.aurumtv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R

/**
 * Episode rows: full-detail rows (prototype .ep-row: number badge +
 * name + duration) and the Séries panel menu items (prototype .ep-item).
 */
class EpisodeAdapter(
    private val menu: Boolean = false,
    private val onClick: ((EpisodeItem, Int) -> Unit)? = null,
    private val onFocus: ((EpisodeItem, Int) -> Unit)? = null,
) : RecyclerView.Adapter<EpisodeAdapter.Holder>() {

    data class EpisodeItem(
        val stableId: String,
        val numberText: String,
        val name: String,
        val duration: String,
    )

    private var items: List<EpisodeItem> = emptyList()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].stableId.hashCode().toLong()

    fun setItems(newItems: List<EpisodeItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun positionOf(stableId: String): Int = items.indexOfFirst { it.stableId == stableId }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val layout = if (menu) R.layout.item_episode_menu else R.layout.item_episode_row
        val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], position)
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val num: TextView? = view.findViewById(R.id.epNum)
        private val name: MarqueeTextView? = view.findViewById(R.id.epName) ?: view.findViewById(R.id.epMenuName)
        private val dur: TextView? = view.findViewById(R.id.epDur) ?: view.findViewById(R.id.epMenuDur)

        fun bind(item: EpisodeItem, position: Int) {
            num?.text = item.numberText
            name?.text = item.name
            dur?.text = item.duration
            FocusFx.attach(itemView)
            itemView.setOnFocusChangeListener { _, focused ->
                name?.setRowFocused(focused)
                if (focused) onFocus?.invoke(item, bindingAdapterPosition)
            }
            itemView.setOnClickListener { onClick?.invoke(item, bindingAdapterPosition) }
        }
    }
}
