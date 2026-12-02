package com.aurumtv.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SingleHighlightStateTest {

    @Test
    fun `claiming a new row clears the previous highlight`() {
        val state = SingleHighlightState()
        assertNull(state.claim("all"))
        assertTrue(state.isHighlighted("all"))

        assertEquals("all", state.claim("package-1"))
        assertFalse(state.isHighlighted("all"))
        assertTrue(state.isHighlighted("package-1"))
    }

    @Test
    fun `clear removes the only highlight`() {
        val state = SingleHighlightState()
        state.claim("channel-1")
        assertEquals("channel-1", state.clear())
        assertNull(state.highlightedId)
        assertNull(state.clear())
    }
}

class SafeHighlightNotifierTest {

    @Test
    fun `highlight notify is deferred and coalesced, never synchronous`() {
        val posted = mutableListOf<Runnable>()
        val notified = mutableListOf<Int>()
        val positions = mapOf("a" to 0, "b" to 1)
        val notifier = SafeHighlightNotifier(
            positionOf = { positions[it] ?: -1 },
            notifyChanged = { notified += it },
            post = { posted += it },
        )

        // Simulates focus recovery during RecyclerView layout: the
        // call itself must not notify (that is the phone crash).
        notifier.notifyIds(listOf("a", "b"))
        notifier.notifyIds(listOf("b", "missing"))
        assertTrue(notified.isEmpty())
        assertEquals(1, posted.size)

        posted.single().run()
        assertEquals(listOf(0, 1), notified)
    }
}
