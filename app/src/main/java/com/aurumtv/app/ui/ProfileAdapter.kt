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
) : RecyclerView.Adapter<ProfileAdapter.Holder>(), HighlightOwner {

    private var items: List<ContentStore.ProfileCard> = emptyList()
    private val highlight = SingleHighlightState()
    private val safeNotify = SafeHighlightNotifier({ positionOf(it) }, { notifyItemChanged(it) })
    override var onHighlighted: (() -> Unit)? = null

    fun setHighlighted(profileId: String) {
        val previous = highlight.claim(profileId)
        safeNotify.notifyIds(listOfNotNull(previous?.takeIf { it != profileId }, profileId))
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

    override fun getItemId(position: Int): Long = items[position].profile.id.hashCode().toLong()

    fun setItems(newItems: List<ContentStore.ProfileCard>) {
        safeNotify.runDataSetUpdate {
            items = newItems
            notifyDataSetChanged()
        }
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
            val highlighted = highlight.isHighlighted(profile.id)
            root.isActivated = highlighted
            root.isSelected = highlighted
            itemView.isActivated = highlighted
            itemView.isSelected = highlighted
            ava.text = profile.name.firstOrNull()?.uppercase() ?: "A"
            name.text = profile.name
            type.setText(
                when (profile.sourceType) {
                    SourceType.LINK_M3U -> R.string.prof_type_url
                    SourceType.LINK_M3U8 -> R.string.prof_type_direct
                    SourceType.FILE -> R.string.prof_type_file
                },
            )
            url.text = "••••••••" // privacy: never display source URL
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
            for (button in listOf(btnActivate, btnEdit, btnDelete)) {
                button.setOnFocusChangeListener { view, focused ->
                    FocusFx.apply(view, focused)
                    if (focused) setHighlighted(profile.id)
                }
            }
            root.nextFocusRightId = R.id.btnProfActivate
            btnActivate.nextFocusLeftId = R.id.profRoot
            btnEdit.nextFocusLeftId = R.id.profRoot
            btnDelete.nextFocusLeftId = R.id.profRoot
            root.setOnFocusChangeListener { view, focused ->
                FocusFx.apply(view, focused)
                if (focused) {
                    setHighlighted(profile.id)
                    onFocus?.invoke(card, bindingAdapterPosition)
                }
            }
            root.setOnClickListener {
                setHighlighted(profile.id)
                root.requestFocus()
                onActivate?.invoke(card)
            }
            btnActivate.setOnClickListener {
                setHighlighted(profile.id)
                btnActivate.requestFocus()
                onActivate?.invoke(card)
            }
            btnEdit.setOnClickListener {
                setHighlighted(profile.id)
                btnEdit.requestFocus()
                onEdit?.invoke(card)
            }
            btnDelete.setOnClickListener {
                setHighlighted(profile.id)
                btnDelete.requestFocus()
                onDelete?.invoke(card)
            }
        }
    }
}
