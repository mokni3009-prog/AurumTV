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
