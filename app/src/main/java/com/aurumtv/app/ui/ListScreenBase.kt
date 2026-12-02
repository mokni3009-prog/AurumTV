package com.aurumtv.app.ui

import android.content.Intent
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.R
import com.aurumtv.app.data.ContentStore
import com.aurumtv.app.data.M3uParser
import com.aurumtv.app.report.ErrorReporter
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

    /** Owner rule (2026-12-02): the sidebar collapses ONLY when the
     * user moves into a package list or a channel/content list.
     * Otherwise — initial state, section taps, sidebar focus — it
     * stays expanded. True on screens with such lists. */
    protected open val sidebarCollapsesInLists: Boolean = false

    protected var sidebar: AurumSidebar? = null

    companion object {
        /** Section the user last tapped in the sidebar; the next
         * screen verifies it landed there (wrong-destination report). */
        @Volatile var expectedScreen: AurumSidebar.Screen? = null
        @Volatile var expectedScreenAtMs: Long = 0L
    }
    private var listFocusListener: ViewTreeObserver.OnGlobalFocusChangeListener? = null

    /** Clear callbacks for every list adapter on this screen. */
    private val highlightClearers = LinkedHashMap<Any, () -> Unit>()

    /**
     * Register a list adapter in the screen-wide single-highlight
     * rule: when it claims the highlight, the sidebar and every other
     * registered list clear theirs (and vice versa).
     */
    protected fun registerHighlightOwner(owner: HighlightOwner) {
        highlightClearers[owner] = { owner.clearHighlight() }
        owner.onHighlighted = { claimHighlight(owner) }
    }

    protected fun claimHighlight(owner: Any) {
        sidebar?.clearHighlight()
        for ((candidate, clear) in highlightClearers) {
            if (candidate !== owner) clear()
        }
    }

    private fun clearListHighlights() {
        for (clear in highlightClearers.values) clear()
    }

    /**
     * Run [block] on IO and deliver the result on the main thread.
     * The single funnel for all list loading in this app.
     */
    protected fun <T> load(
        area: String = "content",
        operation: String = "load",
        block: suspend () -> T,
        onResult: (T) -> Unit,
        onError: ((Throwable) -> Unit)? = null,
    ) {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { block() } }
            result.fold(
                onSuccess = { onResult(it) },
                onFailure = { throwable ->
                    if (throwable !is kotlinx.coroutines.CancellationException) {
                        ErrorReporter.reportThrowable(
                            this@ListScreenBase,
                            ErrorReporter.TYPE_CONTENT_LOAD_ERROR,
                            area, operation, throwable,
                            mapOf("screen" to javaClass.simpleName),
                        )
                        onError?.invoke(throwable)
                    }
                },
            )
        }
    }

    /** IO write (favourite toggle, hide, reorder…); failures are reported. */
    protected fun write(
        area: String = "content",
        operation: String = "write",
        block: suspend () -> Unit,
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                block()
            } catch (throwable: Throwable) {
                if (throwable !is kotlinx.coroutines.CancellationException) {
                    ErrorReporter.reportThrowable(
                        this@ListScreenBase,
                        ErrorReporter.TYPE_DATABASE_ERROR,
                        area, operation, throwable,
                        mapOf("screen" to javaClass.simpleName),
                    )
                }
            }
        }
    }

    /** Report a detectable UI/navigation/highlight anomaly (generic only). */
    protected fun reportUiAnomaly(operation: String, extra: Map<String, String> = emptyMap()) {
        val area = when {
            operation.startsWith("sidebar-") -> "sidebar"
            operation == "wrong-destination" -> "navigation"
            operation.contains("focus") || operation.contains("click") ||
                operation.contains("open") || operation.contains("preview") -> "list"
            else -> "ui"
        }
        ErrorReporter.reportUiMovement(
            context = this,
            screen = javaClass.simpleName,
            area = area,
            operation = operation,
            action = extra["action"] ?: operation,
            expected = extra["expected"] ?: "valid-outcome",
            actual = extra["actual"] ?: operation,
        )
    }

    private fun reportMovement(anomaly: UiMovementMonitor.Anomaly?) {
        anomaly ?: return
        ErrorReporter.reportUiMovement(
            context = this,
            screen = javaClass.simpleName,
            area = anomaly.area,
            operation = anomaly.operation,
            action = anomaly.action,
            expected = anomaly.expected,
            actual = anomaly.actual,
        )
    }

    private fun verifySidebar(action: String, expectedCollapsed: Boolean) {
        val bar = sidebar ?: return
        bar.post {
            reportMovement(
                UiMovementMonitor.sidebarState(action, expectedCollapsed, bar.isCollapsed()),
            )
        }
    }

    /**
     * Automatic content-display validation (owner order 2026-12-02):
     * adapter/empty/detail/selection/package mismatches are reported
     * with generic counts only; the screenshot is attached by
     * ErrorReporter. Called after a page is bound.
     */
    protected fun validateContentDisplay(
        screen: String,
        kind: String,
        packageCount: Int,
        contentCount: Int,
        adapterCount: Int,
        emptyVisible: Boolean,
        detailVisible: Boolean,
        selectedPresent: Boolean,
        page: Int,
        wrongPackageCount: Int = 0,
    ) {
        val anomaly = adapterCount != contentCount ||
            (contentCount == 0 && !emptyVisible) ||
            (contentCount > 0 && emptyVisible) ||
            (contentCount > 0 && !detailVisible) ||
            (contentCount > 0 && !selectedPresent) ||
            wrongPackageCount > 0
        if (!anomaly) return
        ErrorReporter.reportTechnical(
            this, ErrorReporter.TYPE_UI_ERROR, screen, "content-display-anomaly",
            mapOf(
                "kind" to kind,
                "packageCount" to packageCount.toString(),
                "contentCount" to contentCount.toString(),
                "adapterCount" to adapterCount.toString(),
                "emptyVisible" to emptyVisible.toString(),
                "detailVisible" to detailVisible.toString(),
                "selectedPresent" to selectedPresent.toString(),
                "page" to page.toString(),
                "wrongPackageCount" to wrongPackageCount.toString(),
            ),
        )
    }

    protected fun reportPosterError(screen: String, kind: String, errorClass: String) {
        ErrorReporter.reportTechnical(
            this, ErrorReporter.TYPE_UI_ERROR, screen, "poster-load-error",
            mapOf("kind" to kind, "errorClass" to errorClass),
        )
    }

    protected fun setupSidebar(view: AurumSidebar) {
        sidebar = view
        val expected = expectedScreen
        if (expected != null && System.currentTimeMillis() - expectedScreenAtMs < 10_000L) {
            reportMovement(
                UiMovementMonitor.destination(expected.name, sidebarScreen?.name),
            )
        }
        if (expected == sidebarScreen) expectedScreen = null
        ErrorReporter.setPhase(
            when (sidebarScreen) {
                AurumSidebar.Screen.LIVE -> "live-tv"
                AurumSidebar.Screen.MOVIES -> "movies"
                AurumSidebar.Screen.SERIES -> "series"
                AurumSidebar.Screen.FAVORITES -> "favorites"
                AurumSidebar.Screen.SETTINGS -> "settings"
                AurumSidebar.Screen.PROFILE -> "profiles"
                else -> "idle"
            },
        )
        // Expanded initially and on section taps; collapse happens
        // only on entry into package/channel lists (owner rule).
        view.setCollapsed(false)
        verifySidebar("screen-entry", expectedCollapsed = false)
        view.onNavigate = { screen ->
            view.setCollapsed(false)
            verifySidebar("section-tap", expectedCollapsed = false)
            view.post {
                reportMovement(
                    UiMovementMonitor.sidebarHighlight(
                        expected = screen.name,
                        actual = view.highlightedScreen()?.name,
                    ),
                )
            }
            navigateTo(screen)
        }
        view.onItemFocused = { screen ->
            view.setCollapsed(false)
            verifySidebar("section-focus", expectedCollapsed = false)
            view.post {
                reportMovement(
                    UiMovementMonitor.sidebarHighlight(
                        expected = screen.name,
                        actual = view.highlightedScreen()?.name,
                    ),
                )
            }
        }
        view.onHighlighted = { clearListHighlights() }
        // Initial single highlight = the current section, visibly gold
        // even before Android focus lands (touch mode). Claiming a
        // package/content row clears it; sidebar focus restores it.
        sidebarScreen?.let { screen ->
            view.setHighlighted(screen)
            if (sidebarCollapsesInLists) {
                view.itemView(screen)?.let { focusSoon(it) }
            }
        }
        load(
            area = "sidebar", operation = "load-profile-summary",
            block = {
                val expiry = UiData.profiles(this).nearestExpiryMs()
                val count = UiData.content(this).loadProfileCards().size
                expiry to count
            },
            onResult = { (expiry, count) ->
                view.setExpiry(
                    expiry?.let {
                        getString(R.string.expiry_label) + " " +
                            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it))
                    },
                )
                view.setCount(AurumSidebar.Screen.PROFILE, count.takeIf { it > 0 })
            },
        )
    }

    /**
     * Collapse the sidebar only when the user actually moves into
     * one of [lists] — by touch (ACTION_DOWN on the list) or by
     * D-pad/keyboard focus landing on a list row. Programmatic
     * loading/selection never collapses it.
     */
    protected fun bindSidebarCollapseOnListEntry(vararg lists: RecyclerView) {
        if (!sidebarCollapsesInLists) return
        for (list in lists) {
            list.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
                override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                    if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                        sidebar?.setCollapsed(true)
                        verifySidebar("list-touch-entry", expectedCollapsed = true)
                    }
                    return false
                }

                override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) = Unit
                override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) = Unit
            })
        }
        val listener = ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
            if (newFocus != null && lists.any {
                    newFocus !== it && isDescendantOf(newFocus, it)
                }
            ) {
                sidebar?.setCollapsed(true)
                verifySidebar("list-focus-entry", expectedCollapsed = true)
                // Double-post: the highlight rebind notify is deferred
                // one message for layout safety, and this global-focus
                // callback can run before the row's own focus listener
                // queues that rebind. Checking after one extra cycle
                // (and on the row ancestor, since focus may land on a
                // child button) avoids false focused-without-highlight
                // reports when the gold row is in fact applied.
                newFocus.post {
                    newFocus.post {
                        if (newFocus.isFocused) {
                            var highlighted = false
                            var current: View? = newFocus
                            while (current != null && current !is RecyclerView && !highlighted) {
                                highlighted = current.isActivated || current.isSelected
                                current = current.parent as? View
                            }
                            reportMovement(
                                UiMovementMonitor.list(
                                    action = "focus",
                                    expected = "highlighted-row",
                                    actual = if (highlighted) {
                                        "highlighted-row"
                                    } else {
                                        "focused-without-highlight"
                                    },
                                ),
                            )
                        }
                    }
                }
            }
        }
        listFocusListener = listener
        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener(listener)
    }

    private fun isDescendantOf(view: View, ancestor: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current === ancestor) return true
            current = current.parent as? View
        }
        return false
    }

    override fun onDestroy() {
        listFocusListener?.let {
            window.decorView.viewTreeObserver.removeOnGlobalFocusChangeListener(it)
        }
        listFocusListener = null
        super.onDestroy()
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
        expectedScreen = screen
        expectedScreenAtMs = System.currentTimeMillis()
        try {
            startActivity(Intent(this, target))
            overridePendingTransition(0, 0)
            finish()
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                this, ErrorReporter.TYPE_NAVIGATION_ERROR,
                "navigation", "open-section", throwable,
                mapOf("from" to javaClass.simpleName, "to" to target.simpleName),
            )
        }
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

    /** Restore saved focus for this screen (decision 18) or fall back to [fallback]. */
    protected fun restoreFocus(screenKey: String, fallback: View, findById: (String) -> View?) {
        // Owner sidebar rule: programmatic load/reload must not pull
        // focus into a list (collapsing the sidebar) before the user
        // moves there. Once the user is in the lists (sidebar
        // collapsed), focus restoration works as before.
        val bar = sidebar
        if (sidebarCollapsesInLists && bar != null && !bar.isCollapsed()) return
        val saved = FocusMemory.recall(screenKey)
        // Resolve by stable id after layout: the row holder may not
        // exist yet when the page is first bound.
        fallback.post {
            val target = saved?.let { findById(it) }
                ?: (fallback as? RecyclerView)?.getChildAt(0)
                ?: fallback.takeIf { it !is RecyclerView }
            // Never focus the RecyclerView container itself: it is not
            // a row, carries no highlight, and produced false
            // focused-without-highlight reports.
            target?.requestFocus()
        }
    }
}
