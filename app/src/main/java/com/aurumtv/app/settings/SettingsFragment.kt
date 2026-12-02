package com.aurumtv.app.settings

import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.aurumtv.app.ui.AurumFullScreen
import com.aurumtv.app.R
import com.aurumtv.app.selftest.SelfTestRunner
import com.aurumtv.app.ui.HighlightOwner
import com.aurumtv.app.ui.SafeHighlightNotifier
import com.aurumtv.app.ui.SingleHighlightState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * SettingsFragment — the Settings screen (41 real settings, 8 sections).
 *
 * Hosted by the UI agent's SettingsActivity in its FragmentContainerView
 * (`id=settingsContainer`). The fragment never touches lists, profiles
 * or the player directly — actions go through [SettingsStore.SettingsHost].
 *
 * Remote-first rows: a row is one focusable unit (decision 15 — one
 * highlight only, the focused element). OK/centre activates; LEFT/RIGHT
 * cycles a segmented setting; the switch on a toggle row is the row
 * itself (no second focusable control inside a row).
 *
 * The 41 settings come from [SettingsStore.ALL_SETTINGS]; the section
 * order and the defaults are the registry's. A 42nd UI row — the
 * self-test status (last auto-run result + "run again") — is shown at
 * the end of the last section. It is NOT a setting and is NOT in the
 * registry (the self-test `settings-41` check counts the registry only).
 *
 * Parental code (#29) flow, all through [PinPadDialog] + [KidsLock]:
 * no code → set (enter twice, must match); code set → change (old code
 * first) / enable / disable. The code stays saved while disabled, and
 * re-enabling uses the same code. The "forgotten code = clear app data"
 * warning is shown BEFORE the first set. Locking never asks for the
 * code; unlocking always asks (decision 41) — enforced by the callers
 * of [KidsLock], not here.
 *
 * Reset lists (#31): confirmation first; when the lock is enabled the
 * code is asked FIRST (a reset would unhide/unlock). After a confirmed
 * reset the locks are cleared (lists "comme la source") — the code
 * itself stays set.
 */
class SettingsFragment : Fragment() {

    private lateinit var store: SettingsStore
    private lateinit var adapter: SettingsAdapter

    /** Exposed so the host can join the screen-wide single-highlight rule. */
    fun highlightOwner(): HighlightOwner? =
        if (::adapter.isInitialized) adapter else null
    private var host: SettingsStore.SettingsHost? = null

    /** PIN flow state (set: first entry → confirm; change: old → new → confirm). */
    private var pinFlowStep: PinStep = PinStep.NONE
    private var pinFirstEntry: String? = null

    private enum class PinStep { NONE, SET_FIRST, SET_CONFIRM, CHANGE_OLD, CHANGE_NEW, CHANGE_CONFIRM, UNLOCK_FOR_RESET }

    override fun onAttach(context: Context) {
        super.onAttach(context)
        host = when {
            context is SettingsStore.SettingsHost -> context
            parentFragment is SettingsStore.SettingsHost -> parentFragment as SettingsStore.SettingsHost
            else -> null
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.fragment_settings, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        store = SettingsStore(requireContext())
        adapter = SettingsAdapter(store, ::onRowActivated, ::onRowCycled, ::onSelfTestRerun)
        val list: RecyclerView = view.findViewById(R.id.settingsList)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        // Decision 16: initial focus is the first option of the first section.
        list.post { list.getChildAt(0)?.requestFocus() }
    }

    override fun onResume() {
        super.onResume()
        adapter.refresh()
    }

    // ------------------------------------------------------------------
    // Row activation.
    // ------------------------------------------------------------------
    private fun onRowActivated(def: SettingsStore.SettingDef) {
        when (def.id) {
            "manage_lists" -> host?.onManageLists()
            "reset_lists" -> onResetListsRequested()
            "parental_code" -> onParentalCodeRequested()
            "equalizer_enabled" -> {
                // Opening the EQ screen enables it (first time); when it
                // is already on, the screen's own switch turns it off.
                if (!store.equalizerEnabled) store.setBoolean("equalizer_enabled", true)
                host?.openEqualizer()
                adapter.refresh()
            }
            "language" -> {
                store.cycle("language")
                adapter.refresh()
                host?.onLanguageChanged()
            }
            else -> when (def.type) {
                SettingsStore.SettingType.TOGGLE -> {
                    store.toggle(def.id)
                    adapter.refresh()
                }
                SettingsStore.SettingType.SEGMENTED -> {
                    store.cycle(def.id)
                    adapter.refresh()
                }
                SettingsStore.SettingType.ACTION -> Unit
            }
        }
    }

    private fun onRowCycled(def: SettingsStore.SettingDef, forward: Boolean) {
        if (def.type != SettingsStore.SettingType.SEGMENTED) return
        store.cycle(def.id, forward)
        if (def.id == "language") {
            adapter.refresh()
            host?.onLanguageChanged()
            return
        }
        adapter.refresh()
    }

    private fun onSelfTestRerun() {
        Toast.makeText(requireContext(), R.string.selftest_running, Toast.LENGTH_SHORT).show()
        CoroutineScope(Dispatchers.Main).launch {
            SelfTestRunner.runManual(requireContext().applicationContext)
            adapter.refresh()
        }
    }

    // ------------------------------------------------------------------
    // Reset lists (#31) — confirm, then parental gate, then host.
    // ------------------------------------------------------------------
    private fun onResetListsRequested() {
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.setting_reset_lists)
            .setMessage(R.string.reset_lists_confirm)
            .setPositiveButton(R.string.confirm) { _, _ ->
                if (store.isParentalLockActive()) {
                    // The code is asked FIRST: a reset would unhide/unlock.
                    pinFlowStep = PinStep.UNLOCK_FOR_RESET
                    showPinDialog(PinPadDialog.Mode.UNLOCK, R.string.pin_title_unlock)
                } else {
                    host?.onResetListsConfirmed()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .also { it.window?.let(AurumFullScreen::apply) }
    }

    // ------------------------------------------------------------------
    // Parental code (#29) — set / change / enable / disable.
    // ------------------------------------------------------------------
    private fun onParentalCodeRequested() {
        val codeStore = KidsLock.store(requireContext())
        if (!codeStore.hasCode) {
            // Warning BEFORE the first set: no recovery except clearing data.
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.setting_parental_code)
                .setMessage(R.string.pin_no_recovery_warning)
                .setPositiveButton(R.string.confirm) { _, _ ->
                    pinFlowStep = PinStep.SET_FIRST
                    showPinDialog(PinPadDialog.Mode.ENTER_NEW, R.string.pin_title_set)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
                .also { it.window?.let(AurumFullScreen::apply) }
            return
        }
        val items = arrayOf(
            getString(R.string.pin_change_code),
            if (codeStore.isEnabled) getString(R.string.pin_disable) else getString(R.string.pin_enable)
        )
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.setting_parental_code)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        pinFlowStep = PinStep.CHANGE_OLD
                        showPinDialog(PinPadDialog.Mode.ENTER_OLD, R.string.pin_title_old_code)
                    }
                    1 -> {
                        codeStore.isEnabled = !codeStore.isEnabled
                        adapter.refresh()
                        Toast.makeText(
                            requireContext(),
                            if (codeStore.isEnabled) R.string.pin_enabled else R.string.pin_disabled,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            .show()
            .also { it.window?.let(AurumFullScreen::apply) }
    }

    private fun showPinDialog(mode: PinPadDialog.Mode, titleRes: Int) {
        val context = requireContext()
        val codeStore = KidsLock.store(context)
        val remaining = if (codeStore.isLockedOut()) codeStore.lockoutRemainingMs() else 0L
        val dialog = PinPadDialog.newInstance(mode, titleRes, remaining)
        dialog.listener = object : PinPadDialog.Listener {
            override fun onPinEntered(dialog: PinPadDialog, code: String) {
                onPinCodeEntered(dialog, code)
            }

            override fun onPinCancelled(dialog: PinPadDialog) {
                pinFlowStep = PinStep.NONE
                pinFirstEntry = null
            }
        }
        dialog.show(childFragmentManager, "pin_pad")
    }

    private fun onPinCodeEntered(dialog: PinPadDialog, code: String) {
        val context = requireContext()
        val codeStore = KidsLock.store(context)
        when (pinFlowStep) {
            PinStep.SET_FIRST -> {
                pinFirstEntry = code
                pinFlowStep = PinStep.SET_CONFIRM
                dialog.showMessage(R.string.pin_confirm_code)
                // Re-open a fresh pad for the confirmation entry.
                dialog.dismiss()
                showPinDialog(PinPadDialog.Mode.ENTER_NEW, R.string.pin_title_confirm)
            }
            PinStep.SET_CONFIRM -> {
                if (code == pinFirstEntry) {
                    codeStore.setCode(code) // setting a code enables the lock
                    pinFlowStep = PinStep.NONE
                    pinFirstEntry = null
                    dialog.dismiss()
                    Toast.makeText(context, R.string.pin_set_done, Toast.LENGTH_SHORT).show()
                    adapter.refresh()
                } else {
                    dialog.showWrongCode()
                    pinFlowStep = PinStep.SET_FIRST
                    pinFirstEntry = null
                    dialog.showMessage(R.string.pin_mismatch_retry)
                }
            }
            PinStep.CHANGE_OLD -> {
                when (val result = codeStore.verify(code)) {
                    is KidsLock.VerifyResult.Ok -> {
                        pinFlowStep = PinStep.CHANGE_NEW
                        dialog.dismiss()
                        showPinDialog(PinPadDialog.Mode.ENTER_NEW, R.string.pin_title_new_code)
                    }
                    is KidsLock.VerifyResult.LockedOut -> {
                        dialog.setLockout(result.remainingMs)
                    }
                    else -> dialog.showWrongCode()
                }
            }
            PinStep.CHANGE_NEW -> {
                pinFirstEntry = code
                pinFlowStep = PinStep.CHANGE_CONFIRM
                dialog.dismiss()
                showPinDialog(PinPadDialog.Mode.ENTER_NEW, R.string.pin_title_confirm)
            }
            PinStep.CHANGE_CONFIRM -> {
                if (code == pinFirstEntry) {
                    // changeCode re-checks the old code path; here the old
                    // code was already verified, so set directly.
                    codeStore.setCode(code)
                    pinFlowStep = PinStep.NONE
                    pinFirstEntry = null
                    dialog.dismiss()
                    Toast.makeText(context, R.string.pin_changed_done, Toast.LENGTH_SHORT).show()
                    adapter.refresh()
                } else {
                    dialog.showWrongCode()
                    pinFlowStep = PinStep.CHANGE_NEW
                    pinFirstEntry = null
                    dialog.showMessage(R.string.pin_mismatch_retry)
                }
            }
            PinStep.UNLOCK_FOR_RESET -> {
                when (val result = codeStore.verify(code)) {
                    is KidsLock.VerifyResult.Ok -> {
                        KidsLock.unlockSession()
                        pinFlowStep = PinStep.NONE
                        dialog.dismiss()
                        host?.onResetListsConfirmed()
                    }
                    is KidsLock.VerifyResult.LockedOut -> {
                        dialog.setLockout(result.remainingMs)
                    }
                    else -> dialog.showWrongCode()
                }
            }
            PinStep.NONE -> dialog.dismiss()
        }
    }

    // ------------------------------------------------------------------
    // Adapter — sections + rows (+ the self-test status row, not a setting).
    // ------------------------------------------------------------------
    private class SettingsAdapter(
        private val store: SettingsStore,
        private val onActivate: (SettingsStore.SettingDef) -> Unit,
        private val onCycle: (SettingsStore.SettingDef, Boolean) -> Unit,
        private val onSelfTestRerun: () -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>(), HighlightOwner {
        private val highlight = SingleHighlightState()
        private val safeNotify = SafeHighlightNotifier(
            { id -> items.indexOfFirst { idOf(it) == id } },
            { notifyItemChanged(it) },
        )
        override var onHighlighted: (() -> Unit)? = null

        private fun idOf(item: Item): String? = when (item) {
            is Item.Row -> item.def.id
            Item.SelfTest -> "__selftest__"
            is Item.Section -> null
        }

        fun setHighlighted(id: String) {
            val previous = highlight.claim(id)
            safeNotify.notifyIds(listOfNotNull(previous?.takeIf { it != id }, id))
            onHighlighted?.invoke()
        }

        override fun clearHighlight() {
            val previous = highlight.clear() ?: return
            safeNotify.notifyIds(listOf(previous))
        }

        override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
            super.onAttachedToRecyclerView(recyclerView)
            safeNotify.attach(recyclerView)
        }

        override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
            safeNotify.detach()
            super.onDetachedFromRecyclerView(recyclerView)
        }

        fun isHighlighted(id: String): Boolean = highlight.isHighlighted(id)

        companion object {
            private const val TYPE_SECTION = 0
            private const val TYPE_ROW = 1
            private const val TYPE_SELFTEST = 2
        }

        private sealed class Item {
            data class Section(val section: Int) : Item()
            data class Row(val def: SettingsStore.SettingDef) : Item()
            object SelfTest : Item()
        }

        private var items: List<Item> = buildItems()

        fun refresh() {
            safeNotify.runDataSetUpdate {
                items = buildItems()
                notifyDataSetChanged()
            }
        }

        private fun buildItems(): List<Item> {
            val out = mutableListOf<Item>()
            for (section in 0..7) {
                out.add(Item.Section(section))
                for (def in SettingsStore.ALL_SETTINGS.filter { it.section == section }) {
                    out.add(Item.Row(def))
                }
            }
            out.add(Item.SelfTest)
            return out
        }

        override fun getItemViewType(position: Int): Int = when (items[position]) {
            is Item.Section -> TYPE_SECTION
            is Item.Row -> TYPE_ROW
            is Item.SelfTest -> TYPE_SELFTEST
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_SECTION -> SectionHolder(
                    inflater.inflate(R.layout.item_setting_section, parent, false)
                )
                TYPE_SELFTEST -> SelfTestHolder(
                    inflater.inflate(R.layout.item_setting_selftest, parent, false)
                )
                else -> RowHolder(inflater.inflate(R.layout.item_setting_row, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = items[position]) {
                is Item.Section -> (holder as SectionHolder).bind(item.section)
                is Item.Row -> (holder as RowHolder).bind(
                    item.def, store, onActivate, onCycle,
                    highlighted = isHighlighted(item.def.id),
                    onHighlighted = { setHighlighted(item.def.id) },
                )
                is Item.SelfTest -> (holder as SelfTestHolder).bind(
                    holder.itemView.context, onSelfTestRerun,
                    highlighted = isHighlighted("__selftest__"),
                    onHighlighted = { setHighlighted("__selftest__") },
                )
            }
        }

        private class SectionHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val title: TextView = view.findViewById(R.id.sectionTitle)
            fun bind(section: Int) {
                title.setText(sectionTitleRes(section))
            }
        }

        private class RowHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val title: TextView = view.findViewById(R.id.rowTitle)
            private val summary: TextView = view.findViewById(R.id.rowSummary)
            private val value: TextView = view.findViewById(R.id.rowValue)
            private val toggle: Switch = view.findViewById(R.id.rowToggle)

            fun bind(
                def: SettingsStore.SettingDef,
                store: SettingsStore,
                onActivate: (SettingsStore.SettingDef) -> Unit,
                onCycle: (SettingsStore.SettingDef, Boolean) -> Unit,
                highlighted: Boolean,
                onHighlighted: () -> Unit,
            ) {
                itemView.isActivated = highlighted
                itemView.isSelected = highlighted
                itemView.setOnFocusChangeListener { _, focused ->
                    if (focused) onHighlighted()
                }
                val context = itemView.context
                title.setText(settingTitleRes(def.id))
                summary.setText(settingSummaryRes(def.id))
                itemView.isFocusable = true
                itemView.isFocusableInTouchMode = true
                when (def.type) {
                    SettingsStore.SettingType.TOGGLE -> {
                        toggle.visibility = View.VISIBLE
                        value.visibility = View.GONE
                        toggle.isChecked = store.getBoolean(def.id)
                        // The switch is display-only; the row handles input
                        // (one focusable unit per row).
                        toggle.isFocusable = false
                        toggle.isClickable = false
                    }
                    SettingsStore.SettingType.SEGMENTED -> {
                        toggle.visibility = View.GONE
                        value.visibility = View.VISIBLE
                        value.text = segmentedValueLabel(context, def.id, store.getString(def.id))
                    }
                    SettingsStore.SettingType.ACTION -> {
                        toggle.visibility = View.GONE
                        value.visibility = View.VISIBLE
                        value.text = actionValueLabel(context, def.id, store)
                    }
                }
                if (def.id == "parental_code") {
                    toggle.visibility = View.GONE
                    value.visibility = View.VISIBLE
                    val codeStore = KidsLock.store(context)
                    value.text = when {
                        !codeStore.hasCode -> context.getString(R.string.pin_no_code)
                        codeStore.isEnabled -> context.getString(R.string.pin_code_set_on)
                        else -> context.getString(R.string.pin_code_set_off)
                    }
                }
                itemView.setOnClickListener {
                    onHighlighted()
                    itemView.requestFocus()
                    onActivate(def)
                }
                itemView.setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            onCycle(def, false)
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            onCycle(def, true)
                            true
                        }
                        else -> false
                    }
                }
            }
        }

        private class SelfTestHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val status: TextView = view.findViewById(R.id.selftestStatus)
            private val rerun: TextView = view.findViewById(R.id.selftestRerun)

            fun bind(
                context: Context,
                onRerun: () -> Unit,
                highlighted: Boolean,
                onHighlighted: () -> Unit,
            ) {
                itemView.isActivated = highlighted
                itemView.isSelected = highlighted
                itemView.setOnFocusChangeListener { _, focused ->
                    if (focused) onHighlighted()
                }
                val result = SelfTestRunner.lastResult(context)
                status.text = if (result == null) {
                    context.getString(R.string.selftest_never_run)
                } else {
                    val verdict = if (result.green) {
                        context.getString(R.string.selftest_green)
                    } else {
                        context.getString(R.string.selftest_red)
                    }
                    context.getString(
                        R.string.selftest_status_line,
                        verdict, result.passed, result.failed, result.skipped, result.durationMs
                    )
                }
                itemView.isFocusable = true
                itemView.isFocusableInTouchMode = true
                rerun.setOnClickListener {
                    onHighlighted()
                    itemView.requestFocus()
                    onRerun()
                }
                itemView.setOnClickListener {
                    onHighlighted()
                    itemView.requestFocus()
                    onRerun()
                }
            }
        }
    }
}

/** Section titles — 8 sections, plan §13. */
private fun sectionTitleRes(section: Int): Int = when (section) {
    SettingsStore.SECTION_PLAYBACK -> R.string.section_playback
    SettingsStore.SECTION_LIVE -> R.string.section_live
    SettingsStore.SECTION_NETWORK -> R.string.section_network
    SettingsStore.SECTION_AUDIO_SUBS -> R.string.section_audio_subs
    SettingsStore.SECTION_IMAGE -> R.string.section_image
    SettingsStore.SECTION_LISTS_PARENTAL -> R.string.section_lists_parental
    SettingsStore.SECTION_INTERFACE -> R.string.section_interface
    else -> R.string.section_updates
}

/** Title string per setting id (compile-time safe mapping). */
private fun settingTitleRes(id: String): Int = when (id) {
    "engine" -> R.string.setting_engine
    "hw_decode" -> R.string.setting_hw_decode
    "buffer_size" -> R.string.setting_buffer
    "auto_reconnect" -> R.string.setting_auto_reconnect
    "resume_after_network_cut" -> R.string.setting_resume_network
    "skip_intro" -> R.string.setting_skip_intro
    "skip_credits" -> R.string.setting_skip_credits
    "autoplay_next_episode" -> R.string.setting_autoplay_next
    "background_playback" -> R.string.setting_background
    "pip_auto" -> R.string.setting_pip
    "sleep_timer" -> R.string.setting_sleep_timer
    "volume_boost_200" -> R.string.setting_volume_boost
    "equalizer_enabled" -> R.string.setting_equalizer
    "chromecast" -> R.string.setting_chromecast
    "live_latency" -> R.string.setting_live_latency
    "low_latency_mode" -> R.string.setting_low_latency
    "live_catchup" -> R.string.setting_live_catchup
    "preload_neighbors" -> R.string.setting_preload
    "timeshift" -> R.string.setting_timeshift
    "reconnect_attempts" -> R.string.setting_reconnect_attempts
    "lower_quality_after_cuts" -> R.string.setting_lower_quality
    "dns" -> R.string.setting_dns
    "audio_delay" -> R.string.setting_audio_delay
    "dual_subtitles" -> R.string.setting_dual_subtitles
    "subtitle_offset" -> R.string.setting_subtitle_offset
    "online_subtitles" -> R.string.setting_online_subtitles
    "adapt_refresh_rate" -> R.string.setting_refresh_rate
    "deinterlace" -> R.string.setting_deinterlace
    "manage_lists" -> R.string.setting_manage_lists
    "parental_adult_categories" -> R.string.setting_parental_adult
    "auto_update_lists_startup" -> R.string.setting_auto_update_lists
    "kids_lock" -> R.string.setting_kids_lock
    "parental_code" -> R.string.setting_parental_code
    "new_packages_visible" -> R.string.setting_new_packages
    "reset_lists" -> R.string.setting_reset_lists
    "language" -> R.string.setting_language
    "gold_theme" -> R.string.setting_gold_theme
    "tmdb_metadata" -> R.string.setting_tmdb
    "error_reports" -> R.string.setting_error_reports
    "check_updates_startup" -> R.string.setting_check_updates
    "stats_for_nerds" -> R.string.setting_stats
    else -> R.string.setting_unknown
}

/** Summary string per setting id. */
private fun settingSummaryRes(id: String): Int = when (id) {
    "engine" -> R.string.summary_engine
    "hw_decode" -> R.string.summary_hw_decode
    "buffer_size" -> R.string.summary_buffer
    "auto_reconnect" -> R.string.summary_auto_reconnect
    "resume_after_network_cut" -> R.string.summary_resume_network
    "skip_intro" -> R.string.summary_skip_intro
    "skip_credits" -> R.string.summary_skip_credits
    "autoplay_next_episode" -> R.string.summary_autoplay_next
    "background_playback" -> R.string.summary_background
    "pip_auto" -> R.string.summary_pip
    "sleep_timer" -> R.string.summary_sleep_timer
    "volume_boost_200" -> R.string.summary_volume_boost
    "equalizer_enabled" -> R.string.summary_equalizer
    "chromecast" -> R.string.summary_chromecast
    "live_latency" -> R.string.summary_live_latency
    "low_latency_mode" -> R.string.summary_low_latency
    "live_catchup" -> R.string.summary_live_catchup
    "preload_neighbors" -> R.string.summary_preload
    "timeshift" -> R.string.summary_timeshift
    "reconnect_attempts" -> R.string.summary_reconnect_attempts
    "lower_quality_after_cuts" -> R.string.summary_lower_quality
    "dns" -> R.string.summary_dns
    "audio_delay" -> R.string.summary_audio_delay
    "dual_subtitles" -> R.string.summary_dual_subtitles
    "subtitle_offset" -> R.string.summary_subtitle_offset
    "online_subtitles" -> R.string.summary_online_subtitles
    "adapt_refresh_rate" -> R.string.summary_refresh_rate
    "deinterlace" -> R.string.summary_deinterlace
    "manage_lists" -> R.string.summary_manage_lists
    "parental_adult_categories" -> R.string.summary_parental_adult
    "auto_update_lists_startup" -> R.string.summary_auto_update_lists
    "kids_lock" -> R.string.summary_kids_lock
    "parental_code" -> R.string.summary_parental_code
    "new_packages_visible" -> R.string.summary_new_packages
    "reset_lists" -> R.string.summary_reset_lists
    "language" -> R.string.summary_language
    "gold_theme" -> R.string.summary_gold_theme
    "tmdb_metadata" -> R.string.summary_tmdb
    "error_reports" -> R.string.summary_error_reports
    "check_updates_startup" -> R.string.summary_check_updates
    "stats_for_nerds" -> R.string.summary_stats
    else -> R.string.summary_unknown
}

/** Display label for a segmented value. */
private fun segmentedValueLabel(context: Context, id: String, value: String): String = when (id) {
    "engine" -> when (value) {
        "exo" -> "ExoPlayer"
        "vlc" -> "VLC"
        else -> context.getString(R.string.engine_auto)
    }
    "buffer_size" -> when (value) {
        "low" -> context.getString(R.string.buffer_low)
        "high" -> context.getString(R.string.buffer_high)
        "max" -> context.getString(R.string.buffer_max)
        else -> context.getString(R.string.buffer_balanced)
    }
    "live_latency" -> context.getString(R.string.value_seconds, value)
    "reconnect_attempts" -> value
    "sleep_timer" -> if (value == "off") context.getString(R.string.value_off)
        else context.getString(R.string.value_minutes, value)
    "dns" -> if (value == "cloudflare") "Cloudflare (1.1.1.1)" else "Google (8.8.8.8)"
    "audio_delay", "subtitle_offset" -> when (value) {
        "0" -> "0 ms"
        else -> "$value ms"
    }
    "deinterlace" -> when (value) {
        "on" -> context.getString(R.string.value_on)
        "off" -> context.getString(R.string.value_off)
        else -> context.getString(R.string.value_auto)
    }
    "language" -> when (value) {
        "en" -> "English"
        "ar" -> "العربية"
        else -> "Français"
    }
    else -> value
}

/** Display label for an ACTION row's current state. */
private fun actionValueLabel(context: Context, id: String, store: SettingsStore): String = when (id) {
    "manage_lists" -> context.getString(R.string.action_open)
    "reset_lists" -> context.getString(R.string.action_open)
    "parental_code" -> context.getString(R.string.action_open)
    else -> ""
}
