package com.aurumtv.app.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoSkipPolicyTest {
    private val chapters = listOf(
        EngineChapter("Opening", 0L, 90_000L),
        EngineChapter("Episode", 90_000L, 2_700_000L),
        EngineChapter("End Credits", 2_700_000L, 2_790_000L),
    )

    @Test
    fun introChapterSkipsOnce() {
        val segment = AutoSkipPolicy.segmentFor(
            chapters, 10_000L, 2_790_000L,
            isLive = false, skipIntro = true, skipCredits = true,
            alreadySkipped = emptySet(),
        )
        assertEquals(AutoSkipType.INTRO, segment?.type)
        assertEquals(90_000L, segment?.endMs)
        assertNull(
            AutoSkipPolicy.segmentFor(
                chapters, 10_000L, 2_790_000L,
                isLive = false, skipIntro = true, skipCredits = true,
                alreadySkipped = setOf(AutoSkipType.INTRO),
            ),
        )
    }

    @Test
    fun creditsChapterSkipsNearEnd() {
        val segment = AutoSkipPolicy.segmentFor(
            chapters, 2_710_000L, 2_790_000L,
            isLive = false, skipIntro = true, skipCredits = true,
            alreadySkipped = emptySet(),
        )
        assertEquals(AutoSkipType.CREDITS, segment?.type)
    }

    @Test
    fun liveAndUntitledNeverSkip() {
        assertNull(
            AutoSkipPolicy.segmentFor(
                chapters, 10_000L, 2_790_000L,
                isLive = true, skipIntro = true, skipCredits = true,
                alreadySkipped = emptySet(),
            ),
        )
        assertNull(
            AutoSkipPolicy.segmentFor(
                listOf(EngineChapter(null, 0L, 90_000L)),
                10_000L, 2_790_000L,
                isLive = false, skipIntro = true, skipCredits = true,
                alreadySkipped = emptySet(),
            ),
        )
    }

    @Test
    fun disabledSettingsDoNotSkip() {
        assertNull(
            AutoSkipPolicy.segmentFor(
                chapters, 10_000L, 2_790_000L,
                isLive = false, skipIntro = false, skipCredits = false,
                alreadySkipped = emptySet(),
            ),
        )
    }
}
