package com.aurumtv.app.ui

import android.view.KeyEvent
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
    private val onStarClick: ((RowItem, Int) -> Unit)? = null,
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
    private val safeNotify = SafeHighlightNotifier(
        { positionOf(it) },
        { notifyItemChanged(it, PAYLOAD_HIGHLIGHT) },
    )

    /** Host hook: this list claimed the single highlight — clear siblings. */
    override var onHighlighted: (() -> Unit)? = null

    private var lastClickId: String? = null

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = stableRowId(items[position].stableId)

    fun setItems(newItems: List<RowItem>) {
        safeNotify.runDataSetUpdate {
            items = newItems
            notifyDataSetChanged()
        }
    }

    fun itemAt(position: Int): RowItem? = items.getOrNull(position)

    /** Update one row's favourite star in place (no full list rebuild). */
    fun updateFavorite(stableId: String, isFavorite: Boolean) {
        val pos = positionOf(stableId)
        if (pos < 0) return
        items = items.toMutableList().also {
            it[pos] = it[pos].copy(isFavorite = isFavorite, showStar = true)
        }
        safeNotify.runDataSetUpdate { notifyItemChanged(pos) }
    }

    /**
     * The row currently bound at [position], or null when this holder is
     * stale after a dataset replacement (package switch clears the
     * channel list while an old row can still receive focus/click).
     * Stale callbacks must not reach the host: the captured id is no
     * longer in the host's content list (field report
     * channel-focus-missing-row, 2026-12-02).
     */
    private fun currentRow(item: RowItem, position: Int): RowItem? =
        items.getOrNull(position)?.takeIf { it.stableId == item.stableId }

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

    override fun onViewRecycled(holder: Holder) {
        LongPressHelper.cancel(holder.itemView)
        super.onViewRecycled(holder)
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

    override fun onBindViewHolder(
        holder: Holder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.contains(PAYLOAD_HIGHLIGHT)) {
            // Partial bind: highlight visuals only. A full rebind of
            // the focused row can drop TV focus mid-layout/scroll.
            holder.bindHighlight(items[position])
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val name: MarqueeTextView = view.findViewById(R.id.rowName)
        private val lock: ImageView = view.findViewById(R.id.rowLock)
        private val star: TextView = view.findViewById(R.id.rowStar)
        private var boundItem: RowItem? = null

        init {
            // Listeners are installed once per holder. Rebinding only
            // changes boundItem; it must not stack touch/long-press
            // handlers that can fire on a later normal/second tap.
            itemView.setOnFocusChangeListener { view, focused ->
                FocusFx.apply(view, focused)
                val item = boundItem ?: return@setOnFocusChangeListener
                if (focused) {
                    val current = currentRow(item, bindingAdapterPosition)
                    if (current != null) {
                        setHighlighted(current.stableId)
                        // Apply gold synchronously: the rebind notify is
                        // deferred (layout safety), but the focused row
                        // must already carry the highlight state.
                        itemView.isActivated = true
                        itemView.isSelected = true
                        name.setRowFocused(true)
                        onFocus?.invoke(current, bindingAdapterPosition)
                    }
                } else if (!highlight.isHighlighted(item.stableId)) {
                    name.setRowFocused(false)
                }
            }
            star.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                val current = currentRow(item, bindingAdapterPosition)
                    ?: return@setOnClickListener
                setHighlighted(current.stableId)
                itemView.isActivated = true
                itemView.isSelected = true
                onStarClick?.invoke(current, bindingAdapterPosition)
            }
            star.setOnFocusChangeListener { view, focused ->
                FocusFx.apply(view, focused)
                if (focused) {
                    val item = boundItem ?: return@setOnFocusChangeListener
                    val current = currentRow(item, bindingAdapterPosition)
                    if (current != null) {
                        setHighlighted(current.stableId)
                        itemView.isActivated = true
                        itemView.isSelected = true
                        name.setRowFocused(true)
                        onFocus?.invoke(current, bindingAdapterPosition)
                    }
                }
            }
            star.setOnKeyListener { _, keyCode, event ->
                // The star is at the start edge: in LTR it is left of
                // the name, in RTL it is right of the name. Moving
                // toward the name returns focus to the row.
                val towardName = if (
                    itemView.layoutDirection == View.LAYOUT_DIRECTION_RTL
                ) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == towardName) {
                    itemView.requestFocus(); true
                } else false
            }
            itemView.setOnKeyListener { _, keyCode, event ->
                val towardStar = if (
                    itemView.layoutDirection == View.LAYOUT_DIRECTION_RTL
                ) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                if (event.action == KeyEvent.ACTION_DOWN &&
                    keyCode == towardStar &&
                    onStarClick != null && star.visibility == View.VISIBLE
                ) {
                    star.requestFocus(); true
                } else false
            }
            itemView.setOnClickListener {
                val item = boundItem ?: return@setOnClickListener
                val current = currentRow(item, bindingAdapterPosition)
                    ?: return@setOnClickListener
                setHighlighted(current.stableId)
                itemView.isActivated = true
                itemView.isSelected = true
                itemView.requestFocus()
                if (lastClickId == current.stableId && onDoubleClick != null) {
                    lastClickId = null
                    onDoubleClick.invoke(current, bindingAdapterPosition)
                } else {
                    lastClickId = current.stableId
                    onClick?.invoke(current, bindingAdapterPosition)
                }
            }
            if (onLongPress != null) {
                LongPressHelper.attach(itemView) {
                    val item = boundItem ?: return@attach
                    currentRow(item, bindingAdapterPosition)?.let { current ->
                        onLongPress.invoke(current, bindingAdapterPosition)
                    }
                }
                onRegisterLongPress?.invoke(itemView) {
                    val item = boundItem
                    val current = item?.let { currentRow(it, bindingAdapterPosition) }
                    if (current != null) {
                        onLongPress.invoke(current, bindingAdapterPosition)
                        true
                    } else {
                        false
                    }
                }
            }
        }

        fun bindHighlight(item: RowItem) {
            val highlighted = highlight.isHighlighted(item.stableId)
            itemView.isActivated = highlighted
            itemView.isSelected = highlighted
            name.setRowFocused(highlighted || itemView.isFocused)
            if (item.showStar) {
                star.setTextColor(
                    ContextCompat.getColor(
                        itemView.context,
                        when { highlighted -> R.color.aurum_on_gold; item.isFavorite -> R.color.aurum_gold; else -> R.color.aurum_ink_faint },
                    ),
                )
            }
        }

        fun bind(item: RowItem, position: Int) {
            name.text = item.name
            itemView.alpha = if (item.dimmed) 0.45f else 1f
            lock.visibility = if (item.isLocked) View.VISIBLE else View.GONE
            if (item.showStar) {
                star.visibility = View.VISIBLE
                star.text = if (item.isFavorite) "★" else "☆"
                star.contentDescription = itemView.context.getString(
                    if (item.isFavorite) R.string.in_favs else R.string.add_fav,
                )
                val starAction = onStarClick != null
                star.isFocusable = starAction
                star.isFocusableInTouchMode = starAction
                star.isClickable = starAction
            } else {
                star.visibility = View.GONE
                star.isFocusable = false
                star.isClickable = false
            }
            LongPressHelper.cancel(itemView)
            boundItem = item
            bindHighlight(item)
            if (onLongPress != null) {
                // Re-arm the single holder listener for the new row;
                // cancel() above killed any pending previous-row press.
                LongPressHelper.attach(itemView) {
                    val bound = boundItem ?: return@attach
                    currentRow(bound, bindingAdapterPosition)?.let { current ->
                        onLongPress.invoke(current, bindingAdapterPosition)
                    }
                }
            }
        }
    }
}

/** Payload for highlight-only partial binds (never a full rebind). */
private const val PAYLOAD_HIGHLIGHT = "aurum-highlight"

/**
 * 64-bit FNV-1a stable row id. String.hashCode() is 32-bit and
 * collides across large playlists, which breaks RecyclerView stable
 * identity (wrong holder/focus recovery).
 */
internal fun stableRowId(stableId: String): Long {
    var hash = -3750763034362895579L // FNV offset basis
    for (byte in stableId.toByteArray(Charsets.UTF_8)) {
        hash = hash xor (byte.toLong() and 0xFF)
        hash *= 1099511628211L // FNV prime
    }
    return hash
}
