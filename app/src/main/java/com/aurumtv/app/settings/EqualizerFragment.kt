package com.aurumtv.app.settings

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.aurumtv.app.R

/**
 * EqualizerFragment — the 10-band equalizer screen (setting #16).
 *
 * Authority: plan §13 #16 + decision 3 (the EQ screen is approved) +
 * `android-audio-effects` (capability is read when the screen opens,
 * not in a constructor; "not probed yet" ≠ "not supported"; store
 * millibels; one value per device band).
 *
 * Bands: 31 / 62 / 125 / 250 / 500 Hz, 1 / 2 / 4 / 8 / 16 kHz, ±15 dB.
 * Presets: Plat, Musique, Cinéma, Voix + Personnalisé (the current
 * custom curve). The screen is opened from Settings (#16) and from the
 * player; it writes to [AudioFxManager] (the service singleton), never
 * to a UI-scoped controller — playback runs in the service when the
 * app is not visible.
 *
 * Three states, never two: content (available + bands) / "not checked
 * yet — play something, then come back" (not probed) / "not supported
 * on this device" (probed, no EQ). The two messages are different
 * strings — if they were the same text, the split in the model would
 * be invisible to the user.
 */
class EqualizerFragment : Fragment() {

    private lateinit var fx: AudioFxManager

    private val bandSeekBars = mutableListOf<SeekBar>()
    private val bandValueViews = mutableListOf<TextView>()
    private var statusView: TextView? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.fragment_equalizer, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val context = requireContext()
        fx = AudioFxManager.get(context)
        statusView = view.findViewById(R.id.eqStatus)

        // The enable switch is the same setting as #16 — turning the EQ
        // off here turns it off in Settings too (one source of truth).
        val enabledSwitch: Switch = view.findViewById(R.id.eqEnabled)
        enabledSwitch.isChecked = fx.isEnabled
        enabledSwitch.setOnCheckedChangeListener { _, checked ->
            fx.setEnabled(checked)
            SettingsStore(context).setBoolean("equalizer_enabled", checked)
            setBandsEnabled(checked && fx.capability().isAvailable)
        }

        // Prototype eq-head back button: back to Settings.
        view.findViewById<Button>(R.id.eqBack).setOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        // Presets row (prototype .seg: Plat / Cinéma / Voix / Musique /
        // Personnalisé). The active preset shows bg_seg_on + gold2 text;
        // focus shows the gold gradient (bg_seg_focused); the rest show
        // bg_seg. "custom" has no gains to apply — it only marks the
        // current hand-tuned curve as selected.
        val presetIds = listOf(
            R.id.eqPresetFlat to "flat",
            R.id.eqPresetMusic to "music",
            R.id.eqPresetMovie to "movie",
            R.id.eqPresetVoice to "voice",
            R.id.eqPresetCustom to "custom"
        )
        val presetButtons = presetIds.map { (id, name) ->
            view.findViewById<Button>(id) to name
        }
        fun updatePresetSelection(selected: String) {
            for ((button, name) in presetButtons) {
                val active = name == selected
                button.setBackgroundResource(
                    if (active) R.drawable.bg_seg_on else R.drawable.bg_seg
                )
                button.setTextColor(
                    if (active) ColorStateList.valueOf(requireContext().getColor(R.color.aurum_gold2))
                    else requireContext().getColorStateList(R.color.seg_button_text)
                )
                button.setOnFocusChangeListener { _, hasFocus ->
                    button.setBackgroundResource(
                        when {
                            hasFocus -> R.drawable.bg_seg_focused
                            name == fx.preset -> R.drawable.bg_seg_on
                            else -> R.drawable.bg_seg
                        }
                    )
                }
            }
        }
        for ((button, name) in presetButtons) {
            button.setOnClickListener {
                if (name != "custom") fx.applyPreset(name)
                refreshBandViews()
                updatePresetSelection(fx.preset)
            }
        }
        updatePresetSelection(fx.preset)
        view.findViewById<Button>(R.id.eqReset).setOnClickListener {
            fx.resetFlat()
            refreshBandViews()
            updatePresetSelection(fx.preset)
        }

        // 10 band sliders, ±15 dB. SeekBar progress 0..30 maps to -15..+15 dB.
        val seekIds = listOf(
            R.id.eqBand0, R.id.eqBand1, R.id.eqBand2, R.id.eqBand3, R.id.eqBand4,
            R.id.eqBand5, R.id.eqBand6, R.id.eqBand7, R.id.eqBand8, R.id.eqBand9
        )
        val valueIds = listOf(
            R.id.eqValue0, R.id.eqValue1, R.id.eqValue2, R.id.eqValue3, R.id.eqValue4,
            R.id.eqValue5, R.id.eqValue6, R.id.eqValue7, R.id.eqValue8, R.id.eqValue9
        )
        val labelIds = listOf(
            R.id.eqLabel0, R.id.eqLabel1, R.id.eqLabel2, R.id.eqLabel3, R.id.eqLabel4,
            R.id.eqLabel5, R.id.eqLabel6, R.id.eqLabel7, R.id.eqLabel8, R.id.eqLabel9
        )
        seekIds.forEachIndexed { band, id ->
            val seek = view.findViewById<SeekBar>(id)
            seek.max = 30
            val label: TextView = view.findViewById(labelIds[band])
            label.text = formatBandLabel(AudioFxManager.BAND_FREQUENCIES_HZ[band])
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val gainDb = progress - 15
                    fx.setBandGainDb(band, gainDb)
                    bandValueViews.getOrNull(band)?.text = formatGain(gainDb)
                    updatePresetSelection(fx.preset)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) {}
                override fun onStopTrackingTouch(seekBar: SeekBar) {}
            })
            bandSeekBars.add(seek)
            bandValueViews.add(view.findViewById(valueIds[band]))
        }

        refreshBandViews()
        refreshCapability()
    }

    /** Capability is re-read when the screen opens (not in a constructor). */
    private fun refreshCapability() {
        val cap = fx.capability()
        val status = statusView ?: return
        when {
            cap.isAvailable && cap.bandCount > 0 -> {
                status.visibility = View.GONE
                setBandsEnabled(true)
            }
            !cap.isProbed -> {
                // Not checked yet — NOT "not supported". The device only
                // reports EQ capability once an audio session exists.
                status.visibility = View.VISIBLE
                status.setText(R.string.eq_not_probed)
                setBandsEnabled(false)
            }
            else -> {
                status.visibility = View.VISIBLE
                status.setText(R.string.eq_not_supported)
                setBandsEnabled(false)
            }
        }
    }

    private fun setBandsEnabled(enabled: Boolean) {
        bandSeekBars.forEach { it.isEnabled = enabled }
    }

    private fun refreshBandViews() {
        val gainsMb = fx.storedGainsMillibels()
        bandSeekBars.forEachIndexed { band, seek ->
            val gainDb = (gainsMb.getOrNull(band) ?: 0) / 100
            seek.progress = (gainDb + 15).coerceIn(0, 30)
            bandValueViews.getOrNull(band)?.text = formatGain(gainDb)
        }
    }

    private fun formatBandLabel(freqHz: Int): String =
        if (freqHz >= 1000) "${freqHz / 1000} kHz" else "$freqHz Hz"

    private fun formatGain(gainDb: Int): String =
        if (gainDb > 0) "+$gainDb dB" else "$gainDb dB"
}
