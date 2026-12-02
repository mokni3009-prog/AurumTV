package com.aurumtv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R

/**
 * Generic name row (prototype .list-item): dot + marquee name +
 * optional lock / favourite star. Used for packages, channels,
 * movie names and series names. Rows are names only (plan §0 rule 4).
 */
class ListRowAdapter(
    private val onFocus: ((RowItem, Int) -> Unit)? = null,
    private val onClick: ((RowItem, Int) -> Unit)? = null,
    private val onDoubleClick: ((RowItem, Int) -> Unit)? = null,
    private val onLongPress: ((RowItem, Int) -> Unit)? = null,
    private val onRegisterLongPress: ((View, () -> Boolean) -> Unit)? = null,
) : RecyclerView.Adapter<ListRowAdapter.Holder>(), HighlightOwner {

    data class RowItem(
        val stableId: String,
        val name: String,
        val isLocked: Boolean = false,
        val isFavorite: Boolean = false,
        val showStar: Boolean = false,
        /** Hidden items shown dimmed at the end when "show hidden" is on. */
        val dimmed: Boolean = false,
    )

    private var items: List<RowItem> = emptyList()
    private val highlight = SingleHighlightState()
    private val safeNotify = SafeHighlightNotifier({ positionOf(it) }, { notifyItemChanged(it) })

    /** Host hook: this list claimed the single highlight — clear siblings. */
    override var onHighlighted: (() -> Unit)? = null

    private var lastClickId: String? = null

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].stableId.hashCode().toLong()

    fun setItems(newItems: List<RowItem>) {
        safeNotify.runDataSetUpdate {
            items = newItems
            notifyDataSetChanged()
        }
    }

    fun itemAt(position: Int): RowItem? = items.getOrNull(position)

    fun positionOf(stableId: String): Int = items.indexOfFirst { it.stableId == stableId }

    /** Highlight [stableId] (gold gradient via state_activated). */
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

    fun highlightedId(): String? = highlight.highlightedId

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_list_row, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        holder.bind(item, position)
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: MarqueeTextView = view.findViewById(R.id.rowName)
        private val lock: ImageView = view.findViewById(R.id.rowLock)
        private val star: TextView = view.findViewById(R.id.rowStar)

        fun bind(item: RowItem, position: Int) {
            val highlighted = highlight.isHighlighted(item.stableId)
            itemView.isActivated = highlighted
            itemView.isSelected = highlighted
            name.text = item.name
            name.setRowFocused(highlighted || itemView.isFocused)
            itemView.alpha = if (item.dimmed) 0.45f else 1f
            lock.visibility = if (item.isLocked) View.VISIBLE else View.GONE
            if (item.showStar) {
                star.visibility = View.VISIBLE
                star.text = if (item.isFavorite) "★" else "☆"
                star.setTextColor(
                    ContextCompat.getColor(
                        itemView.context,
                        when { highlighted -> R.color.aurum_on_gold; item.isFavorite -> R.color.aurum_gold; else -> R.color.aurum_ink_faint },
                    ),
                )
            } else {
                star.visibility = View.GONE
            }
            itemView.setOnFocusChangeListener { view, focused ->
                FocusFx.apply(view, focused)
                if (focused) {
                    setHighlighted(item.stableId)
                    name.setRowFocused(true)
                    onFocus?.invoke(item, bindingAdapterPosition)
                } else if (!highlight.isHighlighted(item.stableId)) {
                    name.setRowFocused(false)
                }
            }
            itemView.setOnClickListener {
                // Touch does not move Android focus by itself: claim the
                // single highlight explicitly, then take focus so the
                // D-pad continues from the tapped row.
                setHighlighted(item.stableId)
                itemView.requestFocus()
                // Second click on the same row opens it, however long
                // after the first selection click (owner defect
                // 2026-12-02: a human second tap is rarely <300 ms,
                // so the old double-tap window never opened content).
                if (lastClickId == item.stableId && onDoubleClick != null) {
                    lastClickId = null
                    onDoubleClick.invoke(item, bindingAdapterPosition)
                } else {
                    lastClickId = item.stableId
                    onClick?.invoke(item, bindingAdapterPosition)
                }
            }
            if (onLongPress != null) {
                LongPressHelper.attach(itemView) { onLongPress.invoke(item, bindingAdapterPosition) }
                onRegisterLongPress?.invoke(itemView) { onLongPress.invoke(item, bindingAdapterPosition); true }
            }
        }
    }
}
