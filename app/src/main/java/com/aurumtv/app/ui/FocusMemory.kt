package com.aurumtv.app.ui

/**
 * Focus memory (navigation plan §6, decision 18): every screen remembers
 * the last focused element by a stable semantic id; BACK returns focus
 * to the same element. After the focused element is deleted → nearest
 * neighbour; after reload with the saved element gone → first element;
 * after a filter change → first element. Popups return focus to the
 * element that opened them.
 *
 * Keys are screen ids (e.g. "live", "movies"); values are stable ids
 * (package id, channel id, ...). The caller owns the mapping from a
 * stable id back to a position/view.
 */
object FocusMemory {

    private val memory = HashMap<String, String>()

    fun save(screen: String, stableId: String) {
        memory[screen] = stableId
    }

    fun recall(screen: String): String? = memory[screen]

    fun forget(screen: String) {
        memory.remove(screen)
    }

    fun clear() = memory.clear()
}
