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
