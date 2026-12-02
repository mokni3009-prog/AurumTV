package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Test

class EngineStateTest {

    @Test
    fun `idle after player error keeps terminal error`() {
        val error = EngineState.Error(PlaybackError.Decoder("3003"))
        assertEquals(error, idleEngineState(error))
    }

    @Test
    fun `idle after release keeps released`() {
        assertEquals(EngineState.Released, idleEngineState(EngineState.Released))
    }

    @Test
    fun `idle from preparing or buffering stays preparing`() {
        assertEquals(EngineState.Preparing, idleEngineState(EngineState.Preparing))
        assertEquals(EngineState.Preparing, idleEngineState(EngineState.Buffering))
        assertEquals(EngineState.Preparing, idleEngineState(EngineState.Idle))
    }
}
