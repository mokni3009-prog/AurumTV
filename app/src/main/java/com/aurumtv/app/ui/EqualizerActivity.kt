package com.aurumtv.app.ui

import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import com.aurumtv.app.R
import com.aurumtv.app.settings.AudioFxManager
import com.aurumtv.app.settings.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Equalizer (prototype #eqScreen): head (title / sub / master toggle /
 * back), presets Plat / Cinéma / Voix / Musique / Personnalisé, side
 * panel (preamp / bass boost / virtualizer / note / reset), main
 * panel with the curve + 10 vertical bands (31 Hz – 16 kHz,
 * −12..+12 dB, 0.5 dB steps, ←/→ adjust, ↑/↓ move between bands).
 *
 * WIRED: bands + presets + master toggle + reset → AudioFxManager
 * (±15 dB backend; the prototype ±12 dB range is the slider range).
 *
 * BLOCKED — surfaced, not decided (see final report): the prototype
 * side panel (preamp −12..+12, bass boost 0–10, virtualizer 0–10)
 * has NO API in AudioFxManager (no preamp / bass / virtualizer
 * setter). The controls are present per the prototype and update
 * their displayed value, but they do not change the audio until the
 * audio backend exposes them. Do not treat them as working.
 */
class EqualizerActivity : AurumActivity() {

    private lateinit var fx: AudioFxManager
    private lateinit var settings: SettingsStore
    private lateinit var eqCurve: EqCurveView
    private lateinit var eqBands: LinearLayout
    private val sliders = mutableListOf<EqSliderView>()
    private val gains = MutableList(10) { 0f }
    private var presetName: String = "flat"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_equalizer)
        fx = AudioFxManager.get(this)
        settings = UiData.settings(this)
        eqCurve = findViewById(R.id.eqCurve)
        eqBands = findViewById(R.id.eqBands)

        findViewById<TextView>(R.id.eqTitle).setText(R.string.eq_title)
        findViewById<TextView>(R.id.eqSub).setText(R.string.eq_sub)
        findViewById<Button>(R.id.btnEqBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnEqReset).setOnClickListener { resetFlat() }

        val master = findViewById<Switch>(R.id.eqMaster)
        master.isChecked = settings.equalizerEnabled
        master.setOnCheckedChangeListener { _, checked ->
            settings.setBoolean("equalizer_enabled", checked)
            fx.setEnabled(checked)
            setBandsEnabled(checked)
        }

        // Presets (prototype order): Plat / Cinéma / Voix / Musique / Personnalisé.
        bindPreset(R.id.presetFlat, "flat")
        bindPreset(R.id.presetCinema, "movie")
        bindPreset(R.id.presetVoice, "voice")
        bindPreset(R.id.presetMusic, "music")
        findViewById<Button>(R.id.presetCustom).setOnClickListener { selectPreset("custom") }

        // 10 vertical band sliders, initialised from stored gains.
        val stored = fx.storedGainsMillibels()
        for (band in 0 until AudioFxManager.BAND_COUNT) {
            val slider = EqSliderView(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                contentDescription = "${AudioFxManager.BAND_FREQUENCIES_HZ[band]} Hz"
                gainDb = (stored.getOrNull(band) ?: 0) / 100f
                onGainChanged = { gain -> onBandChanged(band, gain) }
            }
            gains[band] = slider.gainDb
            sliders += slider
            eqBands.addView(slider)
        }
        presetName = fx.preset
        eqCurve.setGains(gains)
        setBandsEnabled(master.isChecked)
        refreshPresetButtons()

        // Side panel: preamp / bass / virtualizer — NO backend API
        // (see class doc). Values update on screen only.
        bindSideSeek(R.id.eqPreamp, R.id.eqPreampVal, -12, 12, 0, "dB")
        bindSideSeek(R.id.eqBass, R.id.eqBassVal, 0, 10, 0, "")
        bindSideSeek(R.id.eqVirt, R.id.eqVirtVal, 0, 10, 0, "")
    }

    private fun bindPreset(buttonId: Int, preset: String) {
        findViewById<Button>(buttonId).setOnClickListener {
            fx.applyPreset(preset)
            selectPreset(preset)
            applyStoredGainsToSliders()
        }
    }

    private fun selectPreset(preset: String) {
        presetName = preset
        refreshPresetButtons()
    }

    private fun refreshPresetButtons() {
        val map = mapOf(
            R.id.presetFlat to "flat",
            R.id.presetCinema to "movie",
            R.id.presetVoice to "voice",
            R.id.presetMusic to "music",
            R.id.presetCustom to "custom",
        )
        for ((id, name) in map) {
            findViewById<Button>(id).setBackgroundResource(
                if (name == presetName) R.drawable.bg_seg_on else R.drawable.bg_seg,
            )
        }
    }

    private fun applyStoredGainsToSliders() {
        val stored = fx.storedGainsMillibels()
        sliders.forEachIndexed { band, slider ->
            val gain = (stored.getOrNull(band) ?: 0) / 100f
            gains[band] = gain
            slider.onGainChanged = null
            slider.gainDb = gain
            slider.onGainChanged = { g -> onBandChanged(band, g) }
        }
        eqCurve.setGains(gains)
    }

    private fun onBandChanged(band: Int, gain: Float) {
        gains[band] = gain
        eqCurve.setGains(gains)
        fx.setBandGainDb(band, gain.toInt())
        if (presetName != "custom") selectPreset("custom")
    }

    private fun resetFlat() {
        fx.resetFlat()
        selectPreset("flat")
        applyStoredGainsToSliders()
        toast(R.string.eq_reset_done)
    }

    private fun setBandsEnabled(enabled: Boolean) {
        val available = fx.capability().isAvailable
        for (slider in sliders) slider.isEnabled = enabled && available
        eqCurve.alpha = if (enabled && available) 1f else 0.4f
    }

    /** Side-panel seek bar: label only — no AudioFxManager API exists for it. */
    private fun bindSideSeek(seekId: Int, valueId: Int, min: Int, max: Int, initial: Int, unit: String) {
        val seek = findViewById<SeekBar>(seekId)
        val value = findViewById<TextView>(valueId)
        seek.max = max - min
        seek.progress = initial - min
        value.text = if (unit.isEmpty()) "$initial" else "$initial $unit"
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, progress: Int, fromUser: Boolean) {
                val v = progress + min
                value.text = if (unit.isEmpty()) "$v" else "$v $unit"
            }

            override fun onStartTrackingTouch(s: SeekBar) = Unit
            override fun onStopTrackingTouch(s: SeekBar) = Unit
        })
    }
}
