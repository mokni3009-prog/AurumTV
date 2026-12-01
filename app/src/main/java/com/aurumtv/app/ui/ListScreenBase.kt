package com.aurumtv.app.ui

import android.content.Intent
import android.view.View
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.M3uParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * Shared base for the content list screens (Live TV / Movies / Séries /
 * Favori / Recherche / Profil / Paramètres).
 *
 * §43 MAXIMUM SPEED (owner order 2026-12-01 22:34, doc §43) — honoured
 * here and in every screen below:
 * - Every database / network read runs on Dispatchers.IO; the main
 *   thread only binds already-loaded rows. Nothing blocks scrolling.
 * - Lists are RecyclerViews with stable ids + view recycling
 *   (setHasFixedSize, item-view cache); onBindViewHolder does binding
 *   only — no I/O, no image decoding on the UI thread (Coil loads
 *   posters asynchronously; see DEPS.md).
 * - Content is paged (ContentStore.PAGE_SIZE = 200); a full 300k-item
 *   list is never loaded into memory at once.
 * - Navigation is instant: startActivity + overridePendingTransition(0, 0)
 *   — no transition animation, no artificial delay, no throttle.
 * - The player opens immediately on selection; playback preparation is
 *   the engine's job and never waits on the UI.
 * - No Handler.postDelayed / Thread.sleep / debounce anywhere in a UI
 *   path. The only timed waits in the app are the ones the prototype
 *   itself specifies: splash 2.2 s (a screen, not a path delay),
 *   controls auto-hide 3 s, D-pad long-press 500 ms, double-BACK 2 s.
 */
abstract class ListScreenBase : AurumActivity() {

    /** Sidebar item that owns this screen (null = no sidebar). */
    protected open val sidebarScreen: AurumSidebar.Screen? = null

    /** True on list screens: the sidebar starts collapsed to the 62dp rail. */
    protected open val sidebarCollapsed: Boolean = false

    protected var sidebar: AurumSidebar? = null

    /**
     * Run [block] on IO and deliver the result on the main thread.
     * The single funnel for all list loading in this app.
     */
    protected fun <T> load(block: suspend () -> T, onResult: (T) -> Unit) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { block() }.getOrNull() }
            if (result != null) onResult(result)
        }
    }

    /** Fire-and-forget IO write (favourite toggle, hide, reorder…). */
    protected fun write(block: suspend () -> Unit) {
        lifecycleScope.launch(Dispatchers.IO) { runCatching { block() } }
    }

    protected fun setupSidebar(view: AurumSidebar) {
        sidebar = view
        view.setCollapsed(sidebarCollapsed)
        view.onNavigate = { screen -> navigateTo(screen) }
        view.onItemFocused = { if (!view.isCollapsed()) view.setCollapsed(false) }
        load {
            val expiry = UiData.profiles(this).nearestExpiryMs()
            val count = UiData.content(this).loadProfileCards().size
            expiry to count
        } onResult@{ (expiry, count) ->
            view.setExpiry(
                expiry?.let {
                    getString(R.string.expiry_label) + " " +
                        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it))
                },
            )
            view.setCount(AurumSidebar.Screen.PROFILE, count.takeIf { it > 0 })
        }
    }

    /** Instant navigation between content screens — no transition animation (§43). */
    protected fun navigateTo(screen: AurumSidebar.Screen) {
        if (screen == sidebarScreen) return
        val target = when (screen) {
            AurumSidebar.Screen.SEARCH -> SearchActivity::class.java
            AurumSidebar.Screen.LIVE -> LiveTvActivity::class.java
            AurumSidebar.Screen.MOVIES -> MoviesActivity::class.java
            AurumSidebar.Screen.SERIES -> SeriesActivity::class.java
            AurumSidebar.Screen.FAVORITES -> FavoritesActivity::class.java
            AurumSidebar.Screen.SETTINGS -> SettingsActivity::class.java
            AurumSidebar.Screen.PROFILE -> ProfileActivity::class.java
        }
        startActivity(Intent(this, target))
        overridePendingTransition(0, 0)
        finish()
    }

    /** Open the player immediately on selection (§43): no pre-loading, no delay. */
    protected fun openPlayer(
        url: String,
        title: String,
        isLive: Boolean,
        contentKind: String = M3uParser.ContentKind.CHANNEL.name,
        contentId: String = "",
        profileId: String = "",
        season: Int = -1,
        episodeIndex: Int = -1,
        positionMs: Long = 0L,
    ) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(NavArgs.EXTRA_URL, url)
            putExtra(NavArgs.EXTRA_TITLE, title)
            putExtra(NavArgs.EXTRA_IS_LIVE, isLive)
            putExtra(NavArgs.EXTRA_CONTENT_KIND, contentKind)
            putExtra(NavArgs.EXTRA_CHANNEL_ID, contentId)
            putExtra(NavArgs.EXTRA_PROFILE_ID, profileId)
            putExtra(NavArgs.EXTRA_SEASON, season)
            putExtra(NavArgs.EXTRA_EPISODE_INDEX, episodeIndex)
            putExtra(NavArgs.EXTRA_POSITION_MS, positionMs)
        }
        startActivity(intent)
        overridePendingTransition(0, 0)
    }

    /** Paged loading for a vertical list: loads the next page when the user nears the end. */
    protected fun attachPaging(
        recycler: RecyclerView,
        onNearEnd: () -> Unit,
    ) {
        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                val lm = rv.layoutManager as? LinearLayoutManager ?: return
                val total = lm.itemCount
                if (total == 0) return
                if (lm.findLastVisibleItemPosition() >= total - 20) onNearEnd()
            }
        })
    }

    /** Request focus on a view as soon as it is laid out (initial focus per screen). */
    protected fun focusSoon(view: View) {
        view.post { view.requestFocus() }
    }

    /** Restore saved focus for this screen (decision 18) or fall back to [fallback]. */
    protected fun restoreFocus(screenKey: String, fallback: View, findById: (String) -> View?) {
        val saved = FocusMemory.recall(screenKey)
        val target = saved?.let { findById(it) } ?: fallback
        focusSoon(target)
    }
}
