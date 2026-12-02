package com.aurumtv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R

/**
 * Management window rows (prototype .mgmt-opt / .mgmt-check /
 * .mgmt-ro-row, decision 41): one layout, three modes — plain option,
 * checkbox (multi-select flows), reorder grip.
 */
class MgmtAdapter(
    private val onClick: ((MgmtRow) -> Unit)? = null,
) : RecyclerView.Adapter<MgmtAdapter.Holder>(), HighlightOwner {

    sealed class MgmtRow(val id: String, val label: String) {
        class Option(id: String, label: String, val danger: Boolean = false) : MgmtRow(id, label)
        class Check(id: String, label: String, val checked: Boolean) : MgmtRow(id, label)
        class Reorder(id: String, label: String, val grabbed: Boolean = false) : MgmtRow(id, label)
        class Target(id: String, label: String) : MgmtRow(id, label)
    }

    private var items: List<MgmtRow> = emptyList()
    private val highlight = SingleHighlightState()
    private val safeNotify = SafeHighlightNotifier({ positionOf(it) }, { notifyItemChanged(it) })
    override var onHighlighted: (() -> Unit)? = null

    private fun positionOf(id: String): Int = items.indexOfFirst { it.id == id }

    fun setHighlighted(id: String) {
        val previous = highlight.claim(id)
        safeNotify.notifyIds(listOfNotNull(previous?.takeIf { it != id }, id))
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

    override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

    fun setItems(newItems: List<MgmtRow>) {
        safeNotify.runDataSetUpdate {
            items = newItems
            notifyDataSetChanged()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_mgmt_row, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position])
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val box: TextView = view.findViewById(R.id.mgmtBox)
        private val grip: TextView = view.findViewById(R.id.mgmtGrip)
        private val name: MarqueeTextView = view.findViewById(R.id.mgmtName)

        fun bind(row: MgmtRow) {
            val highlighted = highlight.isHighlighted(row.id)
            itemView.isActivated = highlighted
            itemView.isSelected = highlighted
            name.setRowFocused(highlighted || itemView.isFocused)
            name.text = row.label
            when (row) {
                is MgmtRow.Option -> {
                    box.visibility = View.GONE
                    grip.visibility = View.GONE
                    itemView.setBackgroundResource(
                        if (row.danger) R.drawable.bg_mgmt_opt_danger else R.drawable.bg_mgmt_opt,
                    )
                    name.setTextColor(
                        ContextCompat.getColorStateList(
                            itemView.context,
                            if (row.danger) R.color.text_mgmt_opt_danger else R.color.text_mgmt_opt,
                        ),
                    )
                }
                is MgmtRow.Check -> {
                    box.visibility = View.VISIBLE
                    grip.visibility = View.GONE
                    itemView.setBackgroundResource(R.drawable.bg_mgmt_check)
                    box.setBackgroundResource(
                        if (row.checked) R.drawable.bg_mgmt_box_on else R.drawable.bg_mgmt_box,
                    )
                    box.setTextColor(
                        ContextCompat.getColor(
                            itemView.context,
                            if (row.checked) R.color.aurum_on_gold else android.R.color.transparent,
                        ),
                    )
                    name.setTextColor(
                        ContextCompat.getColorStateList(itemView.context, R.color.text_mgmt_opt),
                    )
                }
                is MgmtRow.Reorder -> {
                    box.visibility = View.GONE
                    grip.visibility = View.VISIBLE
                    itemView.setBackgroundResource(R.drawable.bg_mgmt_check)
                    if (row.grabbed && !highlighted) {
                        name.setTextColor(
                            ContextCompat.getColor(itemView.context, R.color.aurum_gold2),
                        )
                    } else {
                        name.setTextColor(
                            ContextCompat.getColorStateList(itemView.context, R.color.text_mgmt_opt),
                        )
                    }
                }
                is MgmtRow.Target -> {
                    box.visibility = View.GONE
                    grip.visibility = View.GONE
                    itemView.setBackgroundResource(R.drawable.bg_mgmt_opt)
                    name.setTextColor(
                        ContextCompat.getColorStateList(itemView.context, R.color.text_mgmt_opt),
                    )
                }
            }
            itemView.setOnFocusChangeListener { view, focused ->
                FocusFx.apply(view, focused)
                if (focused) {
                    setHighlighted(row.id)
                    name.setRowFocused(true)
                } else if (!highlight.isHighlighted(row.id)) {
                    name.setRowFocused(false)
                }
            }
            itemView.setOnClickListener {
                setHighlighted(row.id)
                itemView.requestFocus()
                onClick?.invoke(row)
            }
        }
    }
}
