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
) : RecyclerView.Adapter<EpisodeAdapter.Holder>(), HighlightOwner {

    data class EpisodeItem(
        val stableId: String,
        val numberText: String,
        val name: String,
        val duration: String,
    )

    private var items: List<EpisodeItem> = emptyList()
    private val highlight = SingleHighlightState()
    private val safeNotify = SafeHighlightNotifier({ positionOf(it) }, { notifyItemChanged(it) })
    override var onHighlighted: (() -> Unit)? = null

    fun setHighlighted(stableId: String) {
        val previous = highlight.claim(stableId)
        safeNotify.notifyIds(listOfNotNull(previous?.takeIf { it != stableId }, stableId))
        onHighlighted?.invoke()
    }

    override fun clearHighlight() {
        val previous = highlight.clear() ?: return
        safeNotify.notifyIds(listOf(previous))
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        safeNotify.attach(recyclerView)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        safeNotify.detach()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].stableId.hashCode().toLong()

    fun setItems(newItems: List<EpisodeItem>) {
        safeNotify.runDataSetUpdate {
            items = newItems
            notifyDataSetChanged()
        }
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
            val highlighted = highlight.isHighlighted(item.stableId)
            itemView.isActivated = highlighted
            itemView.isSelected = highlighted
            name?.setRowFocused(highlighted || itemView.isFocused)
            num?.text = item.numberText
            name?.text = item.name
            dur?.text = item.duration
            itemView.setOnFocusChangeListener { view, focused ->
                FocusFx.apply(view, focused)
                if (focused) {
                    setHighlighted(item.stableId)
                    itemView.isActivated = true
                    itemView.isSelected = true
                    name?.setRowFocused(true)
                    onFocus?.invoke(item, bindingAdapterPosition)
                } else if (!highlight.isHighlighted(item.stableId)) {
                    name?.setRowFocused(false)
                }
            }
            itemView.setOnClickListener {
                setHighlighted(item.stableId)
                itemView.isActivated = true
                itemView.isSelected = true
                itemView.requestFocus()
                onClick?.invoke(item, bindingAdapterPosition)
            }
        }
    }
}
