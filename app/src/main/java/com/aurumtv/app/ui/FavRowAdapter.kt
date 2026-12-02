package com.aurumtv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.aurumtv.app.R
import com.aurumtv.app.report.ErrorReporter

/**
 * Favorite row (prototype .fav-thumb): thumb + name + sub + remove star.
 * The remove star is a D-pad stop reached with → from the row (the
 * prototype has the button; the plan does not map it — see report).
 */
class FavRowAdapter(
    private val onClick: ((FavRowItem, Int) -> Unit)? = null,
    private val onRemove: ((FavRowItem, Int) -> Unit)? = null,
    private val onFocus: ((FavRowItem, Int) -> Unit)? = null,
) : RecyclerView.Adapter<FavRowAdapter.Holder>(), HighlightOwner {

    data class FavRowItem(
        val stableId: String,
        val kind: String, // CHANNEL / FILM / SERIES
        val name: String,
        val sub: String,
        val thumbUrl: String?,
    )

    private var items: List<FavRowItem> = emptyList()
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

    fun setItems(newItems: List<FavRowItem>) {
        safeNotify.runDataSetUpdate {
            items = newItems
            notifyDataSetChanged()
        }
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
            val highlighted = highlight.isHighlighted(item.stableId)
            itemView.isActivated = highlighted
            itemView.isSelected = highlighted
            name.setRowFocused(highlighted || itemView.isFocused)
            if (item.thumbUrl.isNullOrBlank()) {
                thumb.setImageDrawable(null)
                thumb.setBackgroundResource(R.drawable.bg_art)
            } else {
                thumb.load(item.thumbUrl) {
                    placeholder(R.drawable.bg_art)
                    error(R.drawable.bg_art)
                    listener(onError = { _, result ->
                        ErrorReporter.reportTechnical(
                            itemView.context, ErrorReporter.TYPE_UI_ERROR,
                            "favorites", "poster-load-error",
                            mapOf(
                                "kind" to item.kind,
                                "errorClass" to result.throwable.javaClass.simpleName,
                            ),
                        )
                    })
                }
            }
            name.text = item.name
            sub.text = item.sub
            sub.visibility = if (item.sub.isBlank()) View.GONE else View.VISIBLE
            itemView.nextFocusRightId = R.id.favRemove
            remove.nextFocusLeftId = R.id.favRoot
            itemView.setOnFocusChangeListener { view, focused ->
                FocusFx.apply(view, focused)
                if (focused) {
                    setHighlighted(item.stableId)
                    itemView.isActivated = true
                    itemView.isSelected = true
                    name.setRowFocused(true)
                    onFocus?.invoke(item, bindingAdapterPosition)
                } else if (!highlight.isHighlighted(item.stableId)) {
                    name.setRowFocused(false)
                }
            }
            remove.setOnFocusChangeListener { view, focused ->
                FocusFx.apply(view, focused)
                if (focused) setHighlighted(item.stableId)
            }
            itemView.setOnClickListener {
                setHighlighted(item.stableId)
                itemView.isActivated = true
                itemView.isSelected = true
                itemView.requestFocus()
                onClick?.invoke(item, bindingAdapterPosition)
            }
            remove.setOnClickListener {
                setHighlighted(item.stableId)
                remove.requestFocus()
                onRemove?.invoke(item, bindingAdapterPosition)
            }
        }
    }
}
