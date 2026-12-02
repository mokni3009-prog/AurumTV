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
) : RecyclerView.Adapter<ListRowAdapter.Holder>() {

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
    private var lastClickMs = 0L
    private var lastClickId: String? = null

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].stableId.hashCode().toLong()

    fun setItems(newItems: List<RowItem>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun itemAt(position: Int): RowItem? = items.getOrNull(position)

    fun positionOf(stableId: String): Int = items.indexOfFirst { it.stableId == stableId }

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
            name.text = item.name
            itemView.alpha = if (item.dimmed) 0.45f else 1f
            lock.visibility = if (item.isLocked) View.VISIBLE else View.GONE
            if (item.showStar) {
                star.visibility = View.VISIBLE
                star.text = if (item.isFavorite) "★" else "☆"
                star.setTextColor(
                    ContextCompat.getColor(
                        itemView.context,
                        if (item.isFavorite) R.color.aurum_gold else R.color.aurum_ink_faint,
                    ),
                )
            } else {
                star.visibility = View.GONE
            }
            FocusFx.attach(itemView)
            itemView.setOnFocusChangeListener { _, focused ->
                name.setRowFocused(focused)
                if (focused) onFocus?.invoke(item, bindingAdapterPosition)
            }
            itemView.setOnClickListener {
                val now = System.currentTimeMillis()
                if (lastClickId == item.stableId && now - lastClickMs < 300L) {
                    lastClickId = null
                    onDoubleClick?.invoke(item, bindingAdapterPosition)
                } else {
                    lastClickId = item.stableId
                    lastClickMs = now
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
