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
) : RecyclerView.Adapter<MgmtAdapter.Holder>() {

    sealed class MgmtRow(val id: String, val label: String) {
        class Option(id: String, label: String, val danger: Boolean = false) : MgmtRow(id, label)
        class Check(id: String, label: String, val checked: Boolean) : MgmtRow(id, label)
        class Reorder(id: String, label: String, val grabbed: Boolean = false) : MgmtRow(id, label)
        class Target(id: String, label: String) : MgmtRow(id, label)
    }

    private var items: List<MgmtRow> = emptyList()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

    fun setItems(newItems: List<MgmtRow>) {
        items = newItems
        notifyDataSetChanged()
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
            name.text = row.label
            when (row) {
                is MgmtRow.Option -> {
                    box.visibility = View.GONE
                    grip.visibility = View.GONE
                    itemView.setBackgroundResource(
                        if (row.danger) R.drawable.bg_mgmt_opt_danger else R.drawable.bg_mgmt_opt,
                    )
                    name.setTextColor(
                        ContextCompat.getColor(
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
                        ContextCompat.getColor(itemView.context, R.color.text_mgmt_opt),
                    )
                }
                is MgmtRow.Reorder -> {
                    box.visibility = View.GONE
                    grip.visibility = View.VISIBLE
                    itemView.setBackgroundResource(R.drawable.bg_mgmt_check)
                    name.setTextColor(
                        ContextCompat.getColor(
                            itemView.context,
                            if (row.grabbed) R.color.aurum_gold2 else R.color.text_mgmt_opt,
                        ),
                    )
                }
                is MgmtRow.Target -> {
                    box.visibility = View.GONE
                    grip.visibility = View.GONE
                    itemView.setBackgroundResource(R.drawable.bg_mgmt_opt)
                    name.setTextColor(
                        ContextCompat.getColor(itemView.context, R.color.text_mgmt_opt),
                    )
                }
            }
            FocusFx.attach(itemView)
            itemView.setOnFocusChangeListener { _, focused -> name.setRowFocused(focused) }
            itemView.setOnClickListener { onClick?.invoke(row) }
        }
    }
}
