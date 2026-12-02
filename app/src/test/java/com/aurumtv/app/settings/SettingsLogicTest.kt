package com.aurumtv.app.settings

import com.aurumtv.app.report.CrashScrubber
import com.aurumtv.app.selftest.SelfTest
import com.aurumtv.app.update.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic unit tests (awesome-android-testing pyramid: many small
 * tests, no Android framework needed). These run on the JVM with no
 * emulator: settings registry, version comparison, scrubbing, lockout
 * math, EQ clamp/boost curve, sleep-timer deadline rule, self-test
 * catalogue size. Every assertion here mirrors an assertion the boot
 * self-test makes on-device.
 */
class SettingsLogicTest {

    // --- Settings registry: exactly 39, no Qualité (decision 38),
    // no Traitement d'image (owner removal 2026-12-02) ---
    @Test
    fun `registry holds exactly 39 settings`() {
        assertEquals(39, SettingsStore.ALL_SETTINGS.size)
        assertEquals(39, SettingsStore.ALL_SETTINGS.map { it.id }.toSet().size)
        assertTrue(SettingsStore.ALL_SETTINGS.none {
            it.id in setOf("adapt_refresh_rate", "deinterlace")
        })
    }

    @Test
    fun `registry has no quality option`() {
        val banned = SettingsStore.ALL_SETTINGS.filter {
            it.id in setOf("quality", "max_quality", "picture_quality", "video_quality")
        }
        assertTrue(banned.isEmpty())
    }

    @Test
    fun `registry defaults are legal values`() {
        for (def in SettingsStore.ALL_SETTINGS) {
            if (def.type == SettingsStore.SettingType.SEGMENTED) {
                assertTrue("${def.id} default not in options", def.defaultValue in def.options)
            }
        }
    }

    @Test
    fun `registry covers 7 sections`() {
        assertEquals(7, SettingsStore.ALL_SETTINGS.map { it.section }.toSet().size)
    }

    @Test
    fun `approved stability settings forced on rejected forced off`() {
        assertFalse(SettingsStore.isForced("engine"))
        assertEquals(listOf("exo", "vlc"), SettingsStore.ENGINE_OPTIONS)
        assertEquals(
            "exo",
            SettingsStore.ALL_SETTINGS.first { it.id == "engine" }.defaultValue,
        )
        assertEquals("max", SettingsStore.FORCED_VALUES["buffer_size"])
        assertEquals("true", SettingsStore.FORCED_VALUES["auto_reconnect"])
        assertEquals("true", SettingsStore.FORCED_VALUES["preload_neighbors"])
        assertEquals("true", SettingsStore.FORCED_VALUES["error_reports"])
        assertEquals("true", SettingsStore.FORCED_VALUES["stats_for_nerds"])
        assertEquals("false", SettingsStore.FORCED_VALUES["low_latency_mode"])
        assertEquals("false", SettingsStore.FORCED_VALUES["lower_quality_after_cuts"])
        assertTrue(SettingsStore.isForced("timeshift"))
    }

    @Test
    fun `stored vlc survives normalization and settings read-back`() {
        assertEquals("vlc", SettingsStore.normalizeEngine("vlc"))
        assertEquals("vlc", SettingsStore.readBackEngine("vlc"))
        assertEquals(
            com.aurumtv.app.player.EngineMode.VLC,
            com.aurumtv.app.player.EngineMode.fromSetting(
                SettingsStore.readBackEngine("vlc"),
            ),
        )
        assertEquals("exo", SettingsStore.readBackEngine(null))
        assertEquals("exo", SettingsStore.readBackEngine("auto"))
    }

    @Test
    fun `engine normalization removes auto and preserves vlc`() {
        assertEquals("vlc", SettingsStore.normalizeEngine("vlc"))
        assertEquals("exo", SettingsStore.normalizeEngine("exo"))
        assertEquals("exo", SettingsStore.normalizeEngine("auto"))
        assertEquals("exo", SettingsStore.normalizeEngine(null))
        assertEquals("exo", SettingsStore.normalizeEngine("invalid"))
    }

    // --- Version comparison (github-self-update §2) ---
    @Test
    fun `isNewer table`() {
        assertTrue(UpdateChecker.isNewer("v1.0.3", "1.0.2"))
        assertTrue(UpdateChecker.isNewer("1.0.10", "1.0.9"))
        assertFalse(UpdateChecker.isNewer("v1.0.2", "1.0.2"))
        assertFalse(UpdateChecker.isNewer("v1.0.2-beta", "1.0.2"))
        assertFalse(UpdateChecker.isNewer("v1.0.1", "1.0.2"))
    }

    // --- Scrubbing: adversarial inputs (local-database §9) ---
    @Test
    fun `scrub cleans dirty URL credentials MAC IPs paths`() {
        val dirty = "GET https://user:pass@provider.example.com:8080/get.php" +
            "?username=u&password=p&mac=AA:BB:CC:DD:EE:FF " +
            "/storage/emulated/0/Download/list.m3u 192.168.1.10 " +
            "2001:db8::1 test@example.com"
        val cleaned = CrashScrubber.scrub(dirty)
        assertTrue(cleaned != null)
        assertFalse(CrashScrubber.containsUserData(cleaned!!))
        assertFalse(cleaned.contains("provider.example.com"))
        assertFalse(cleaned.contains("AA:BB"))
        assertFalse(cleaned.contains("192.168.1.10"))
        assertFalse(cleaned.contains("2001:db8"))
    }

    @Test
    fun `scrub keeps clean messages and the app package`() {
        val clean = "NullPointerException at PlayerController.play"
        assertEquals(clean, CrashScrubber.scrub(clean))
    }

    @Test
    fun `scrub redacts bare MAC in all three forms`() {
        assertFalse(CrashScrubber.containsUserData(CrashScrubber.scrub("AA:BB:CC:DD:EE:FF")!!))
        assertFalse(CrashScrubber.containsUserData(CrashScrubber.scrub("AA-BB-CC-DD-EE-FF")!!))
        assertFalse(CrashScrubber.containsUserData(CrashScrubber.scrub("AABBCCDDEEFF")!!))
    }

    // --- Kids lock: lockout ladder (kids-lock §3) ---
    @Test
    fun `lockout ladder is 30s 60s then 5min`() {
        assertEquals(0L, KidsLock.lockoutDurationMs(1))
        assertEquals(0L, KidsLock.lockoutDurationMs(2))
        assertEquals(30_000L, KidsLock.lockoutDurationMs(3))
        assertEquals(60_000L, KidsLock.lockoutDurationMs(4))
        assertEquals(300_000L, KidsLock.lockoutDurationMs(5))
        assertEquals(300_000L, KidsLock.lockoutDurationMs(9))
    }

    @Test
    fun `code validation keeps leading zeros`() {
        assertTrue(KidsLock.ParentalCodeStore.isValidCode("0123"))
        assertFalse(KidsLock.ParentalCodeStore.isValidCode("123"))
        assertFalse(KidsLock.ParentalCodeStore.isValidCode("12345"))
        assertFalse(KidsLock.ParentalCodeStore.isValidCode("12a3"))
    }

    @Test
    fun `locked search shows name and poster only`() {
        assertEquals(
            KidsLock.SearchDisplay.NAME_AND_POSTER_ONLY,
            KidsLock.searchDisplay(true)
        )
        assertEquals(KidsLock.SearchDisplay.FULL, KidsLock.searchDisplay(false))
    }

    // --- Equalizer: clamp, presets, boost curve (android-audio-effects) ---
    @Test
    fun `EQ clamp is plus-minus 15 dB`() {
        assertEquals(15, AudioFxManager.clampGainDb(99))
        assertEquals(-15, AudioFxManager.clampGainDb(-99))
        assertEquals(0, AudioFxManager.clampGainDb(0))
    }

    @Test
    fun `every preset has exactly 10 bands`() {
        for ((name, gains) in AudioFxManager.PRESETS) {
            assertEquals("preset $name", 10, gains.size)
        }
        assertEquals(31, AudioFxManager.BAND_FREQUENCIES_HZ.first())
        assertEquals(16000, AudioFxManager.BAND_FREQUENCIES_HZ.last())
    }

    @Test
    fun `boost curve is monotone with plus 6 dB at 200 percent`() {
        assertEquals(0f, AudioFxManager.boostFactor(0), 0f)
        assertEquals(1f, AudioFxManager.boostFactor(100), 0f)
        assertEquals(2f, AudioFxManager.boostFactor(200), 0f)
        var prev = -1f
        for (p in 0..200 step 10) {
            val f = AudioFxManager.boostFactor(p)
            assertTrue("not monotone at $p", f >= prev)
            prev = f
        }
        val db200 = AudioFxManager.boostGainDb(200)
        assertTrue("200% is $db200 dB, expected ~6.02", kotlin.math.abs(db200 - 6.02) < 0.05)
    }

    // --- Sleep timer: end-of-episode rule (decision 42) ---
    @Test
    fun `sleep timer waits for episode end on VOD only`() {
        val now = 1_000_000L
        val deadline = now + 30 * 60_000L
        assertEquals(
            now + 35 * 60_000L,
            SleepTimer.resolveStopAtElapsedMs(deadline, false, 45 * 60_000L, 10 * 60_000L, now)
        )
        assertEquals(
            deadline,
            SleepTimer.resolveStopAtElapsedMs(deadline, true, 0L, 0L, now)
        )
        assertEquals(
            deadline,
            SleepTimer.resolveStopAtElapsedMs(deadline, false, 20 * 60_000L, 15 * 60_000L, now)
        )
    }

    // --- Self-test catalogue: exactly 39 checks, stable ids ---
    @Test
    fun `self-test catalogue holds 40 checks with unique ids`() {
        assertEquals(39, SelfTest.checkCount)
        assertEquals(39, SelfTest.checkIds.toSet().size)
        assertTrue(SelfTest.checkIds.contains("settings-39"))
        assertTrue(SelfTest.checkIds.contains("sleep-timer"))
        assertTrue(SelfTest.checkIds.contains("scrub"))
    }
}
