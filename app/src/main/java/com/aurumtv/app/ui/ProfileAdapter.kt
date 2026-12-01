package com.aurumtv.app.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.SourceType
import java.text.DateFormat
import java.util.Date

/**
 * Profile card (prototype .prof-card): avatar + name, type badge, URL,
 * expiry meta, status, actions (activate / edit / delete). Focus: the
 * card is one stop; → inside the card reaches the actions (plan §3.11).
 */
class ProfileAdapter(
    private val onActivate: ((ContentStore.ProfileCard) -> Unit)? = null,
    private val onEdit: ((ContentStore.ProfileCard) -> Unit)? = null,
    private val onDelete: ((ContentStore.ProfileCard) -> Unit)? = null,
    private val onFocus: ((ContentStore.ProfileCard, Int) -> Unit)? = null,
) : RecyclerView.Adapter<ProfileAdapter.Holder>() {

    private var items: List<ContentStore.ProfileCard> = emptyList()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].profile.id.hashCode().toLong()

    fun setItems(newItems: List<ContentStore.ProfileCard>) {
        items = newItems
        notifyDataSetChanged()
    }

    fun positionOf(profileId: String): Int = items.indexOfFirst { it.profile.id == profileId }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_profile_card, parent, false)
        return Holder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        holder.bind(items[position], position)
    }

    inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
        private val root: View = view.findViewById(R.id.profRoot)
        private val ava: TextView = view.findViewById(R.id.profAva)
        private val name: TextView = view.findViewById(R.id.profName)
        private val type: TextView = view.findViewById(R.id.profType)
        private val url: TextView = view.findViewById(R.id.profUrl)
        private val meta: TextView = view.findViewById(R.id.profMeta)
        private val dot: ImageView = view.findViewById(R.id.profDot)
        private val status: TextView = view.findViewById(R.id.profStatus)
        private val btnActivate: Button = view.findViewById(R.id.btnProfActivate)
        private val btnEdit: Button = view.findViewById(R.id.btnProfEdit)
        private val btnDelete: Button = view.findViewById(R.id.btnProfDelete)

        fun bind(card: ContentStore.ProfileCard, position: Int) {
            val profile = card.profile
            ava.text = profile.name.firstOrNull()?.uppercase() ?: "A"
            name.text = profile.name
            type.setText(
                when (profile.sourceType) {
                    SourceType.LINK_M3U -> R.string.prof_type_url
                    SourceType.LINK_M3U8 -> R.string.prof_type_direct
                    SourceType.FILE -> R.string.prof_type_file
                },
            )
            url.text = profile.sourceRef
            val expires = profile.expiresAtMs
            if (expires != null) {
                val date = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(expires))
                meta.text = itemView.context.getString(R.string.prof_expiry_meta) + date
                meta.visibility = View.VISIBLE
            } else {
                meta.visibility = View.GONE
            }
            val active = profile.enabled
            root.setBackgroundResource(
                if (active) R.drawable.bg_prof_card_active else R.drawable.bg_prof_card,
            )
            dot.setColorFilter(
                ContextCompat.getColor(
                    itemView.context,
                    if (active) R.color.aurum_gold else R.color.aurum_toggle_off,
                ),
            )
            status.setText(if (active) R.string.prof_active else R.string.prof_inactive)
            btnActivate.setText(if (active) R.string.prof_deactivate else R.string.prof_activate)
            FocusFx.attach(root)
            FocusFx.attach(btnActivate)
            FocusFx.attach(btnEdit)
            FocusFx.attach(btnDelete)
            root.nextFocusRightId = R.id.btnProfActivate
            btnActivate.nextFocusLeftId = R.id.profRoot
            btnEdit.nextFocusLeftId = R.id.profRoot
            btnDelete.nextFocusLeftId = R.id.profRoot
            root.setOnFocusChangeListener { _, focused ->
                if (focused) onFocus?.invoke(card, bindingAdapterPosition)
            }
            root.setOnClickListener { onActivate?.invoke(card) }
            btnActivate.setOnClickListener { onActivate?.invoke(card) }
            btnEdit.setOnClickListener { onEdit?.invoke(card) }
            btnDelete.setOnClickListener { onDelete?.invoke(card) }
        }
    }
}
