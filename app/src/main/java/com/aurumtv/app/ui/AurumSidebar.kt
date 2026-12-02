package com.aurumtv.app.ui

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.aurumtv.app.R

/**
 * Sidebar (prototype #sidebar, navigation plan §0): order is Recherche /
 * Live TV / Movies / Séries / Favori / Paramètres / Profil — Recherche
 * FIRST. NO logo in the sidebar (coach decision 2026-11-29) and NO
 * profile name at the bottom — the footer is the expiry date as plain
 * text under a gold divider. Owner rule (2026-12-02): the sidebar
 * stays expanded and collapses ONLY when the user moves into a
 * package list or a channel/content list; section taps and sidebar
 * focus expand it. Single highlight (plan §0 rule 1): the current /
 * focused / tapped section is gold; claiming a list row clears it.
 */
class AurumSidebar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    enum class Screen(val iconRes: Int, val labelRes: Int) {
        SEARCH(R.drawable.ic_search, R.string.nav_search),
        LIVE(R.drawable.ic_live_tv, R.string.nav_live),
        MOVIES(R.drawable.ic_movies, R.string.nav_movies),
        SERIES(R.drawable.ic_series, R.string.nav_series),
        FAVORITES(R.drawable.ic_star, R.string.nav_fav),
        SETTINGS(R.drawable.ic_settings, R.string.nav_settings),
        PROFILE(R.drawable.ic_profile, R.string.nav_profile),
    }

    var onNavigate: ((Screen) -> Unit)? = null
    var onItemFocused: ((Screen) -> Unit)? = null

    /** Host hook: sidebar claimed the single highlight — clear lists. */
    var onHighlighted: (() -> Unit)? = null

    private val root: LinearLayout
    private val navList: LinearLayout
    private val sideFoot: LinearLayout
    private val expiryDate: TextView
    private val itemViews = LinkedHashMap<Screen, View>()

    private var collapsed = false
    private var highlightedScreen: Screen? = null
    private val counts = HashMap<Screen, Int?>()

    init {
        val inflated = LayoutInflater.from(context).inflate(R.layout.view_sidebar, this, true)
        root = inflated.findViewById(R.id.sidebarRoot)
        navList = inflated.findViewById(R.id.navList)
        sideFoot = inflated.findViewById(R.id.sideFoot)
        expiryDate = inflated.findViewById(R.id.expiryDate)
        val inflater = LayoutInflater.from(context)
        for (screen in Screen.values()) {
            val item = inflater.inflate(R.layout.item_nav, navList, false)
            val icon = item.findViewById<ImageView>(R.id.navIcon)
            val label = item.findViewById<TextView>(R.id.navLabel)
            icon.setImageResource(screen.iconRes)
            label.setText(screen.labelRes)
            item.contentDescription = context.getString(screen.labelRes)
            item.setOnClickListener {
                setHighlighted(screen)
                item.requestFocus()
                onNavigate?.invoke(screen)
            }
            item.setOnFocusChangeListener { view, focused ->
                FocusFx.apply(view, focused)
                if (focused) {
                    setHighlighted(screen)
                    onItemFocused?.invoke(screen)
                }
            }
            navList.addView(item)
            itemViews[screen] = item
        }
    }

    fun itemView(screen: Screen): View? = itemViews[screen]

    /** Gold-highlight one section (state_activated + selected). */
    fun setHighlighted(screen: Screen) {
        highlightedScreen = screen
        for ((candidate, view) in itemViews) {
            val highlighted = candidate == screen
            view.isActivated = highlighted
            view.isSelected = highlighted
        }
        onHighlighted?.invoke()
    }

    fun clearHighlight() {
        highlightedScreen = null
        for (view in itemViews.values) {
            view.isActivated = false
            view.isSelected = false
        }
    }

    fun firstItemView(): View? = itemViews[Screen.SEARCH]

    /** Profile count badge on the Profil item (plan §3.11). */
    fun setCount(screen: Screen, count: Int?) {
        counts[screen] = count
        val item = itemViews[screen] ?: return
        val badge = item.findViewById<TextView>(R.id.navCount)
        if (count == null || count <= 0 || collapsed) {
            badge.visibility = View.GONE
        } else {
            badge.visibility = View.VISIBLE
            badge.text = count.toString()
        }
    }

    /** Expiry footer; hidden entirely when there is no expiry to show. */
    fun setExpiry(text: String?) {
        if (text.isNullOrBlank()) {
            sideFoot.visibility = View.GONE
        } else {
            sideFoot.visibility = View.VISIBLE
            expiryDate.text = text
        }
    }

    fun isCollapsed(): Boolean = collapsed

    fun highlightedScreen(): Screen? = highlightedScreen

    fun setCollapsed(collapse: Boolean) {
        if (collapsed == collapse) return
        collapsed = collapse
        val density = resources.displayMetrics.density
        // Prototype: expanded clamp(168px,16.5vw,280px),
        // mini clamp(58px,6vw,80px) — behaviour, not fixed dp.
        val windowWidth = resources.displayMetrics.widthPixels
        fun dp(v: Int) = (v * density).toInt()
        val expanded = (windowWidth * 0.165f).toInt().coerceIn(dp(168), dp(280))
        val rail = (windowWidth * 0.06f).toInt().coerceIn(dp(58), dp(80))
        root.layoutParams = root.layoutParams.apply { width = if (collapse) rail else expanded }
        val pad = (14 * density).toInt()
        root.setPadding(if (collapse) pad / 2 else pad, root.paddingTop, if (collapse) pad / 2 else pad, root.paddingBottom)
        for ((screen, item) in itemViews) {
            val label = item.findViewById<TextView>(R.id.navLabel)
            val count = item.findViewById<TextView>(R.id.navCount)
            label.visibility = if (collapse) View.GONE else View.VISIBLE
            val badgeCount = counts[screen]
            count.visibility = if (collapse || badgeCount == null || badgeCount <= 0) {
                View.GONE
            } else {
                count.text = badgeCount.toString()
                View.VISIBLE
            }
            item as LinearLayout
            item.gravity = android.view.Gravity.CENTER_VERTICAL
            val hPad = if (collapse) 0 else (12 * density).toInt()
            item.setPadding(hPad, item.paddingTop, hPad, item.paddingBottom)
        }
        sideFoot.visibility = if (collapse) View.GONE else sideFoot.visibility
        requestLayout()
    }
}
