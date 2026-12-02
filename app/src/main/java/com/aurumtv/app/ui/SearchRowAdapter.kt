package com.aurumtv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.aurumtv.app.R
import com.aurumtv.app.report.ErrorReporter

/**
 * Search result / continue-watching row (prototype .sr-row): thumb +
 * name + sub + optional progress + percent + lock. A locked item shows
 * name + poster; its synopsis stays hidden (kids-lock, decision 35).
 */
class SearchRowAdapter(
    private val onClick: ((SearchRowItem, Int) -> Unit)? = null,
    private val onFocus: ((SearchRowItem, Int) -> Unit)? = null,
) : RecyclerView.Adapter<SearchRowAdapter.Holder>(), HighlightOwner {

    data class SearchRowItem(
        val stableId: String,
        val kind: String, // CHANNEL / FILM / SERIES
        val name: String,
        val sub: String,
        val thumbUrl: String?,
        val wideThumb: Boolean = false,
        val progress01: Float? = null,
        val pctText: String? = null,
        val isLocked: Boolean = false,
    )

    private var items: List<SearchRowItem> = emptyList()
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

    fun setItems(newItems: List<SearchRowItem>) {
        safeNotify.runDataSetUpdate {
            items = newItems
            notifyDataSetChanged()
        }
    }

    fun positionOf(stableId: String): Int = items.indexOfFirst { it.stableId == stableId }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_search_row, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], position)
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val thumb: ImageView = view.findViewById(R.id.srThumb)
        private val name: MarqueeTextView = view.findViewById(R.id.srName)
        private val sub: TextView = view.findViewById(R.id.srSub)
        private val progress: ProgressBar = view.findViewById(R.id.srProgress)
        private val pct: TextView = view.findViewById(R.id.srPct)
        private val lock: ImageView = view.findViewById(R.id.srLock)

        fun bind(item: SearchRowItem, position: Int) {
            val highlighted = highlight.isHighlighted(item.stableId)
            itemView.isActivated = highlighted
            itemView.isSelected = highlighted
            name.setRowFocused(highlighted || itemView.isFocused)
            val density = itemView.resources.displayMetrics.density
            thumb.layoutParams = thumb.layoutParams.apply {
                width = if (item.wideThumb) (64 * density).toInt() else (48 * density).toInt()
                height = if (item.wideThumb) (40 * density).toInt() else (64 * density).toInt()
            }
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
                            "search", "poster-load-error",
                            mapOf(
                                "kind" to item.kind,
                                "errorClass" to result.throwable.javaClass.simpleName,
                            ),
                        )
                    })
                }
            }
            name.text = item.name
            // Locked: synopsis hidden (kids-lock).
            sub.text = if (item.isLocked) "" else item.sub
            sub.visibility = if (item.isLocked || item.sub.isBlank()) View.GONE else View.VISIBLE
            if (item.progress01 != null) {
                progress.visibility = View.VISIBLE
                progress.progress = (item.progress01 * 100).toInt().coerceIn(0, 100)
                pct.visibility = if (item.pctText.isNullOrBlank()) View.GONE else View.VISIBLE
                pct.text = item.pctText
            } else {
                progress.visibility = View.GONE
                pct.visibility = View.GONE
            }
            lock.visibility = if (item.isLocked) View.VISIBLE else View.GONE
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
                setHighlighted(item.stableId)
                itemView.requestFocus()
                onClick?.invoke(item, bindingAdapterPosition)
            }
        }
    }
}
