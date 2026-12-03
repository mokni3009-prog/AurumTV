package com.aurumtv.app.player

import java.text.Normalizer

/** Chapter metadata exposed by an engine. Titles are display-only. */
data class EngineChapter(
    val title: String?,
    val startMs: Long,
    val endMs: Long,
)

enum class AutoSkipType { INTRO, CREDITS }

data class AutoSkipSegment(
    val type: AutoSkipType,
    val startMs: Long,
    val endMs: Long,
)

/**
 * Chapter-only automatic skip policy.
 *
 * No timestamp is guessed: a segment exists only when the media itself
 * carries a titled chapter. Live items never skip. Intro chapters must
 * start in the first ten minutes and last 20..240 seconds. Credits must
 * be titled as credits/ending, start in the final 15%, and last at most
 * four minutes. This deliberately does not implement SCTE/interstitial
 * automation, which the owner deleted.
 */
object AutoSkipPolicy {
    private val introWords = listOf(
        "intro", "opening", "op", "generique", "générique", "theme",
        "title sequence", "opening credits",
    )
    private val creditsWords = listOf(
        "credits", "credit", "ending", "outro", "ed", "end credits",
        "closing credits", "generique de fin", "générique de fin",
    )

    fun segmentFor(
        chapters: List<EngineChapter>,
        positionMs: Long,
        durationMs: Long,
        isLive: Boolean,
        skipIntro: Boolean,
        skipCredits: Boolean,
        alreadySkipped: Set<AutoSkipType>,
    ): AutoSkipSegment? {
        if (isLive || durationMs <= 0L || positionMs < 0L) return null
        val sorted = chapters
            .filter { it.startMs >= 0L && it.endMs > it.startMs }
            .sortedBy { it.startMs }
        for (chapter in sorted) {
            if (positionMs !in chapter.startMs until chapter.endMs) continue
            val lengthMs = chapter.endMs - chapter.startMs
            if (lengthMs !in 20_000L..240_000L) continue
            val title = normalize(chapter.title.orEmpty())
            if (title.isBlank()) continue
            val isCredits = creditsWords.any { containsWord(title, it) }
            val isIntro = !isCredits && introWords.any { containsWord(title, it) }
            when {
                isIntro && skipIntro && AutoSkipType.INTRO !in alreadySkipped &&
                    chapter.startMs <= 600_000L ->
                    return AutoSkipSegment(
                        AutoSkipType.INTRO, chapter.startMs, chapter.endMs,
                    )
                isCredits && skipCredits && AutoSkipType.CREDITS !in alreadySkipped &&
                    chapter.startMs >= durationMs * 85L / 100L ->
                    return AutoSkipSegment(
                        AutoSkipType.CREDITS, chapter.startMs, chapter.endMs,
                    )
            }
        }
        return null
    }

    private fun normalize(value: String): String =
        Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()

    private fun containsWord(title: String, word: String): Boolean {
        val normalizedWord = normalize(word)
        return title == normalizedWord ||
            title.startsWith("$normalizedWord ") ||
            title.endsWith(" $normalizedWord") ||
            title.contains(" $normalizedWord ")
    }
}
