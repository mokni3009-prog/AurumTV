package com.aurumtv.app.ui

/**
 * The prototype's single-highlight rule for one list: exactly one row
 * id is highlighted at a time. Android focus alone is not enough on a
 * phone — a tap does not necessarily move focus in touch mode — so
 * adapters keep this id and bind it to `state_activated`, while the
 * host screen clears the highlight of every sibling list/sidebar.
 */
class SingleHighlightState {
    var highlightedId: String? = null
        private set

    /** Claim the highlight for [id]; returns the previously highlighted id. */
    fun claim(id: String): String? {
        val previous = highlightedId
        highlightedId = id
        return previous
    }

    /** Clear the highlight; returns the id that was highlighted, if any. */
    fun clear(): String? {
        val previous = highlightedId
        highlightedId = null
        return previous
    }

    fun isHighlighted(id: String): Boolean = highlightedId == id
}

/** A list that participates in the screen-wide single-highlight rule. */
interface HighlightOwner {
    var onHighlighted: (() -> Unit)?
    fun clearHighlight()
}

/**
 * Posts highlight `notifyItemChanged` calls to the main looper.
 *
 * Focus recovery can run inside RecyclerView layout/scroll, where a
 * synchronous adapter notify throws IllegalStateException
 * (assertNotInLayoutOrScroll — owner phone crash in Live TV). The
 * highlight state itself is claimed synchronously, so binding and the
 * focused-state drawable are correct immediately; only the rebind
 * notification is deferred one message, coalesced by id, and resolved
 * against the adapter's current items when it runs.
 */
class SafeHighlightNotifier(
    private val positionOf: (String) -> Int,
    private val notifyChanged: (Int) -> Unit,
    private val post: (Runnable) -> Unit = { runnable ->
        android.os.Handler(android.os.Looper.getMainLooper()).post(runnable)
    },
) {
    private val pendingIds = linkedSetOf<String>()
    private var scheduled = false
    private var recyclerView: androidx.recyclerview.widget.RecyclerView? = null

    fun attach(recyclerView: androidx.recyclerview.widget.RecyclerView) {
        this.recyclerView = recyclerView
    }

    fun detach() {
        recyclerView = null
    }

    /** Queue rebinds for [ids]; never notifies synchronously. */
    fun notifyIds(ids: Collection<String>) {
        if (ids.isEmpty()) return
        pendingIds.addAll(ids)
        if (scheduled) return
        scheduled = true
        post(
            Runnable {
                scheduled = false
                val toNotify = pendingIds.toList()
                pendingIds.clear()
                for (id in toNotify) {
                    positionOf(id).takeIf { it >= 0 }?.let(notifyChanged)
                }
            },
        )
    }

    /**
     * Run a data-set replacement + notify now, unless the RecyclerView
     * is computing layout, in which case both are deferred together so
     * the adapter data never changes ahead of its notification.
     */
    fun runDataSetUpdate(update: () -> Unit) {
        if (recyclerView?.isComputingLayout == true) {
            // Re-check when the posted update runs: layout may still
            // be computing, and notifying then is the same crash.
            post(Runnable { runDataSetUpdate(update) })
        } else {
            update()
        }
    }
}
