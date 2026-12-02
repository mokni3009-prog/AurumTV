package com.aurumtv.app.settings

import android.content.Context
import android.media.audiofx.Equalizer
import android.util.Log
import kotlinx.coroutines.delay
import kotlin.math.pow

/**
 * AudioFxManager — the 10-band equalizer + volume boost + sleep fade.
 *
 * Authority: `android-audio-effects` (effects attach to the
 * `audioSessionId`, not the player; store millibels, not slider index;
 * persist one comma-separated string, not a stringSet; wrap every
 * effect call; "not probed yet" ≠ "not supported") + `aurum-self-test`
 * §2C `audiofx` (10-band EQ clamped at ±15 dB, 10 bands, presets have
 * 10 bands each; boost curve: linear, +6 dB real at 200%, monotone
 * 0 → 200%) + `sleep-timer` §4 (the fade gets its own gain line).
 *
 * The player owns ONE instance (a singleton injected into the playback
 * service, never the UI — playback runs in the service when the app is
 * not visible). The UI only writes to [SettingsStore]; this manager
 * reads the same store and applies the values.
 *
 * Bands (nominal, per the plan): 31 / 62 / 125 / 250 / 500 Hz, 1 / 2 /
 * 4 / 8 / 16 kHz. The device's native band count/frequencies come from
 * the device itself — the stored 10 gains are mapped onto the device's
 * bands by nearest frequency. Levels are stored in MILLIBELS (the unit
 * is the same on every device; the device's own range differs per OEM,
 * often -1500..1500 mB).
 *
 * Volume boost (setting #15, up to 200%): [boostFactor] returns the
 * amplitude factor — linear 0 → 1.0 over 0–100%, then linear 1.0 → 2.0
 * over 100–200% (+6.02 dB at 200%, monotone). The boost never writes
 * the user's volume level; it is a separate multiplier at the audio path.
 *
 * Sleep fade: [sleepFadeFactor] is the fade's OWN gain line, multiplied
 * with the user's volume at the audio path ([fadeOutForSleep] ramps it
 * linear-in-dB over 20 s by default). Never ramp the user's volume:
 * the slider would crawl to zero, and a mid-fade process death would
 * persist ~zero. The gain is restored in the player's own completion
 * path, in `finally` — see [SleepTimer].
 */
class AudioFxManager private constructor(private val appContext: Context) {

    companion object {
        private const val TAG = "AurumAudioFx"

        /** Nominal band centre frequencies (Hz), per the plan. */
        val BAND_FREQUENCIES_HZ = intArrayOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)
        const val BAND_COUNT = 10

        /** EQ gain clamp: ±15 dB. */
        const val MIN_GAIN_DB = -15
        const val MAX_GAIN_DB = 15

        private const val PREFS = "aurum_audiofx"
        private const val KEY_ENABLED = "eq_enabled"
        private const val KEY_PRESET = "eq_preset"
        private const val KEY_GAINS_MB = "eq_gains_millibels"
        private const val KEY_BOOST = "volume_boost_200"

        @Volatile private var instance: AudioFxManager? = null

        fun get(context: Context): AudioFxManager =
            instance ?: synchronized(this) {
                instance ?: AudioFxManager(context.applicationContext).also { instance = it }
            }

        /** Presets — every preset has exactly 10 band gains (dB). */
        val PRESETS: Map<String, IntArray> = mapOf(
            "flat" to intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
            "music" to intArrayOf(3, 2, 0, -1, 0, 1, 2, 3, 4, 5),
            "movie" to intArrayOf(5, 4, 2, 0, 0, 0, 1, 2, 3, 4),
            "voice" to intArrayOf(-4, -3, -1, 1, 3, 4, 3, 1, 0, -2)
        )
        const val PRESET_CUSTOM = "custom"

        /** Clamps an EQ gain to ±15 dB (pure logic — unit-testable). */
        fun clampGainDb(gainDb: Int): Int = gainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB)

        /** dB → millibels is `clampGainDb(db) * 100` at the call site. */        /**
         * Volume-boost amplitude factor for a 0–200% level (pure logic).
         * 0–100% → 0.0–1.0 linear; 100–200% → 1.0–2.0 linear.
         * 200% = 2.0× amplitude = +6.02 dB. Monotone over 0 → 200%.
         */
        fun boostFactor(percent: Int): Float {
            val p = percent.coerceIn(0, 200)
            return if (p <= 100) p / 100f else 1f + (p - 100) / 100f
        }

        /** dB gain of [boostFactor] (20·log10). 200% → +6.02 dB. */
        fun boostGainDb(percent: Int): Double =
            20 * kotlin.math.log10(boostFactor(percent).toDouble().coerceAtLeast(1e-6))
    }

    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile private var equalizer: Equalizer? = null
    @Volatile private var attachedSessionId: Int = -1

    /** The sleep fade's own gain line (0f..1f), multiplied at the audio path. */
    @Volatile var sleepFadeFactor: Float = 1f

    /** Three states: not probed yet ≠ not supported (`android-audio-effects`). */
    data class EqCapability(val isAvailable: Boolean, val isProbed: Boolean, val bandCount: Int)

    @Volatile private var capability = EqCapability(isAvailable = false, isProbed = false, bandCount = 0)

    fun capability(): EqCapability = capability

    /** Read-only: the stored flag. Use [setEnabled] to change it (it also detaches / re-applies). */
    val isEnabled: Boolean
        get() = try { prefs.getBoolean(KEY_ENABLED, false) } catch (_: Throwable) { false }

    fun setEnabled(enabled: Boolean) {
        try { prefs.edit().putBoolean(KEY_ENABLED, enabled).apply() } catch (_: Throwable) { }
        if (!enabled) detach()
        else applyToAttachedSession()
    }

    /**
     * (Re-)applies the stored gains to the attached session, if any.
     * Called when the EQ is switched on after being off: the session
     * may already be attached (no new attach() follows), so the stored
     * curve must be pushed to the existing Equalizer. If no Equalizer
     * exists yet but a session id is attached, attach to it.
     */
    private fun applyToAttachedSession() {
        if (!isEnabled) return
        val eq = equalizer
        if (eq != null) {
            try { eq.enabled = true } catch (_: Throwable) { }
            applyAllToDevice()
        } else if (attachedSessionId > 0) {
            attach(attachedSessionId)
        }
    }

    var preset: String
        get() = try { prefs.getString(KEY_PRESET, "flat") ?: "flat" } catch (_: Throwable) { "flat" }
        private set(value) {
            try { prefs.edit().putString(KEY_PRESET, value).apply() } catch (_: Throwable) { }
        }

    /** Stored gains in millibels, one comma-separated string (order matters). */
    fun storedGainsMillibels(): List<Int> {
        val raw = try { prefs.getString(KEY_GAINS_MB, null) } catch (_: Throwable) { null }
            ?: return List(BAND_COUNT) { 0 }
        val parsed = raw.split(",").mapNotNull { it.trim().toIntOrNull() }
        return List(BAND_COUNT) { i -> parsed.getOrNull(i) ?: 0 }
    }

    fun setBandGainDb(band: Int, gainDb: Int) {
        if (band !in 0 until BAND_COUNT) return
        val gains = storedGainsMillibels().toMutableList()
        gains[band] = clampGainDb(gainDb) * 100
        saveGainsMillibels(gains)
        preset = PRESET_CUSTOM
        applyBandToDevice(band, gains[band])
    }

    fun applyPreset(name: String) {
        val gainsDb = PRESETS[name] ?: return
        preset = name
        saveGainsMillibels(gainsDb.map { clampGainDb(it) * 100 })
        applyAllToDevice()
    }

    fun resetFlat() = applyPreset("flat")

    private fun saveGainsMillibels(gainsMb: List<Int>) {
        try {
            prefs.edit().putString(KEY_GAINS_MB, gainsMb.joinToString(",")).apply()
        } catch (_: Throwable) { }
    }

    /**
     * Attaches the effects to a new audio session. Call from the player's
     * `onAudioSessionIdChanged` listener — never once in `onCreate`
     * (ExoPlayer creates a new session every time the service is rebuilt;
     * an effect attached once silently dies after an app kill).
     * Call [detach] BEFORE `player.release()`.
     */
    fun attach(audioSessionId: Int) {
        if (audioSessionId <= 0) return
        if (audioSessionId == attachedSessionId && equalizer != null) return
        detach()
        attachedSessionId = audioSessionId
        try {
            val eq = Equalizer(0, audioSessionId)
            equalizer = eq
            val nativeBands = try { eq.numberOfBands.toInt() } catch (_: Throwable) { 0 }
            capability = EqCapability(isAvailable = nativeBands > 0, isProbed = true, bandCount = nativeBands)
            if (isEnabled) {
                try { eq.enabled = true } catch (_: Throwable) { }
                applyAllToDevice()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Equalizer attach failed: ${t.message}")
            capability = EqCapability(isAvailable = false, isProbed = true, bandCount = 0)
            equalizer = null
        }
    }

    fun detach() {
        try { equalizer?.release() } catch (_: Throwable) { }
        equalizer = null
        attachedSessionId = -1
    }

    /**
     * Levels for the DEVICE's band count: exactly one value per device
     * band, neutral when the stored list has no value for it. A reset
     * that sends nothing would leave old levels sounding — this sends
     * all of them, always.
     */
    fun levelsForDevice(deviceBandCount: Int): List<Int> {
        if (deviceBandCount <= 0) return emptyList()
        val stored = storedGainsMillibels()
        val deviceFreqs = deviceFrequenciesHz(deviceBandCount)
        return List(deviceBandCount) { deviceBand ->
            val nearest = nearestStoredBand(deviceFreqs[deviceBand])
            stored.getOrNull(nearest) ?: 0
        }
    }

    private fun deviceFrequenciesHz(deviceBandCount: Int): List<Int> {
        val eq = equalizer
        if (eq == null) return List(deviceBandCount) { BAND_FREQUENCIES_HZ.getOrElse(it) { 1000 } }
        return List(deviceBandCount) { band ->
            try { (eq.getCenterFreq(band.toShort()) / 1000).coerceAtLeast(1) } catch (_: Throwable) { 1000 }
        }
    }

    private fun nearestStoredBand(freqHz: Int): Int {
        var best = 0
        var bestDiff = Int.MAX_VALUE
        for (i in BAND_FREQUENCIES_HZ.indices) {
            val diff = kotlin.math.abs(BAND_FREQUENCIES_HZ[i] - freqHz)
            if (diff < bestDiff) {
                bestDiff = diff
                best = i
            }
        }
        return best
    }

    private fun applyAllToDevice() {
        val eq = equalizer ?: return
        val levels = levelsForDevice(capability.bandCount)
        val range = try { eq.bandLevelRange } catch (_: Throwable) { null }
        val minMb = range?.get(0)?.toInt() ?: -1500
        val maxMb = range?.get(1)?.toInt() ?: 1500
        val lo = minOf(minMb, maxMb)
        val hi = maxOf(minMb, maxMb)
        levels.forEachIndexed { band, levelMb ->
            // Wrap every call: a ROM may reject a level inside its own
            // reported range. One rejected band must not fail them all.
            runCatching {
                eq.setBandLevel(band.toShort(), levelMb.coerceIn(lo, hi).toShort())
            }.onFailure {
                Log.w(TAG, "Band $band rejected: ${it.message}")
            }
        }
    }

    private fun applyBandToDevice(band: Int, levelMb: Int) {
        val eq = equalizer ?: return
        val deviceBand = nearestDeviceBand(BAND_FREQUENCIES_HZ[band])
        if (deviceBand < 0) return
        val range = try { eq.bandLevelRange } catch (_: Throwable) { null }
        val lo = minOf(range?.get(0)?.toInt() ?: -1500, range?.get(1)?.toInt() ?: 1500)
        val hi = maxOf(range?.get(0)?.toInt() ?: -1500, range?.get(1)?.toInt() ?: 1500)
        runCatching {
            eq.setBandLevel(deviceBand.toShort(), levelMb.coerceIn(lo, hi).toShort())
        }.onFailure {
            Log.w(TAG, "Band $band rejected: ${it.message}")
        }
    }

    private fun nearestDeviceBand(freqHz: Int): Int {
        val count = capability.bandCount
        if (count <= 0) return -1
        val freqs = deviceFrequenciesHz(count)
        var best = -1
        var bestDiff = Int.MAX_VALUE
        for (i in freqs.indices) {
            val diff = kotlin.math.abs(freqs[i] - freqHz)
            if (diff < bestDiff) {
                bestDiff = diff
                best = i
            }
        }
        return best
    }

    /**
     * Sleep fade-out on its own gain line: linear-in-dB over [fadeMs]
     * (default 20 s, `sleep-timer` §4). The user's volume is never
     * touched. The caller restores [sleepFadeFactor] to 1f in the
     * player's own completion path, in `finally` — never from here.
     */
    suspend fun fadeOutForSleep(fadeMs: Long = 20_000L) {
        val steps = 40
        val stepMs = (fadeMs / steps).coerceAtLeast(1L)
        for (step in 1..steps) {
            // Linear-in-dB: equal perceptual steps.
            val db = -60.0 * step / steps
            sleepFadeFactor = (10.0.pow(db / 20.0)).toFloat().coerceIn(0f, 1f)
            delay(stepMs)
        }
        sleepFadeFactor = 0f
    }

    fun restoreSleepFade() {
        sleepFadeFactor = 1f
    }
}
