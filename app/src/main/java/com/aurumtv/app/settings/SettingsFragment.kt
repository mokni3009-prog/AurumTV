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
import androidx.recyclerview.widget.GridLayoutManager
import android.widget.LinearLayout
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
 * SettingsFragment — the Settings screen (29 real settings, 7 sections).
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
 * The 29 settings come from [SettingsStore.ALL_SETTINGS]; the section
 * order and the defaults are the registry's. A 40th UI row — the
 * self-test status (last auto-run result + "run again") — is shown at
 * the end of the last section. It is NOT a setting and is NOT in the
 * registry (the self-test `settings-32` check counts the registry only).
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
        adapter = SettingsAdapter(store, ::onRowActivated, ::onSegmentedSelected, ::onSelfTestRerun)
        val list: RecyclerView = view.findViewById(R.id.settingsList)
        // Prototype .set-grid: two columns, collapsing to one on narrow
        // widths (prototype breakpoint behavior, not nominal pixels).
        val span = if (resources.configuration.screenWidthDp < 820) 1 else 2
        list.layoutManager = GridLayoutManager(requireContext(), span)
        list.adapter = adapter
        // Initial focus: the SELECTED engine button. Focusing the first
        // button unconditionally made ExoPlayer look selected again
        // (full-gold focus) even when VLC was stored and activated.
        list.post {
            fun findByTag(v: View, tag: String): View? {
                if (v.tag == tag && v.isFocusable && v.isShown) return v
                if (v is ViewGroup) for (i in 0 until v.childCount) {
                    findByTag(v.getChildAt(i), tag)?.let { return it }
                }
                return null
            }
            fun firstFocusable(v: View): View? {
                if (v.isFocusable && v.isShown) return v
                if (v is ViewGroup) for (i in 0 until v.childCount) {
                    firstFocusable(v.getChildAt(i))?.let { return it }
                }
                return null
            }
            val firstCard = list.getChildAt(0)
            val target = firstCard?.let {
                findByTag(it, "engine:${store.engineMode}")
            } ?: firstCard?.let { firstFocusable(it) }
            target?.requestFocus()
        }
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
                SettingsStore.SettingType.TOGGLE -> store.toggle(def.id)
                SettingsStore.SettingType.SEGMENTED -> {
                    store.cycle(def.id)
                    adapter.refresh()
                }
                SettingsStore.SettingType.ACTION -> Unit
            }
        }
    }

    private fun onSegmentedSelected(def: SettingsStore.SettingDef, value: String) {
        if (def.type != SettingsStore.SettingType.SEGMENTED) return
        if (store.getString(def.id) == value && def.id != "language") return
        store.setString(def.id, value)
        if (def.id == "language") host?.onLanguageChanged()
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
        private val onSelect: (SettingsStore.SettingDef, String) -> Unit,
        private val onSelfTestRerun: () -> Unit
    ) : RecyclerView.Adapter<SettingsAdapter.CardHolder>(), HighlightOwner {
        private val highlight = SingleHighlightState()
        private val safeNotify = SafeHighlightNotifier(
            { id -> cardIndexOfControl(id) },
            { notifyItemChanged(it) },
        )
        override var onHighlighted: (() -> Unit)? = null

        // Card order. Registry sections are regrouped only where the
        // same setting sits in another card (buffer in Live,
        // equalizer in Audio). All 29 registry settings remain present.
        private val cards: List<Pair<Int, List<String>>> = listOf(
            SettingsStore.SECTION_PLAYBACK to listOf(
                "engine", "hw_decode", "sleep_timer", "skip_intro",
                "skip_credits", "autoplay_next_episode", "background_playback",
                "pip_auto", "chromecast",
            ),
            SettingsStore.SECTION_LIVE to listOf(
                "buffer_size",
                "live_latency", "preload_neighbors", "timeshift",
            ),
            SettingsStore.SECTION_INTERFACE to listOf(
                "language", "gold_theme",
            ),
            SettingsStore.SECTION_LISTS_PARENTAL to listOf(
                "manage_lists", "parental_code", "parental_adult_categories",
                "kids_lock", "auto_update_lists_startup", "new_packages_visible",
                "reset_lists",
            ),
            SettingsStore.SECTION_AUDIO_SUBS to listOf(
                "audio_delay", "dual_subtitles", "subtitle_offset",
                "online_subtitles", "equalizer_enabled",
            ),
            SettingsStore.SECTION_UPDATES to listOf(
                "error_reports", "check_updates_startup",
            ),
        )

        private fun cardIndexOfControl(controlId: String): Int {
            val settingId = controlId.substringBefore(':')
            return cards.indexOfFirst { (_, ids) -> settingId in ids }
                .takeIf { it >= 0 } ?: cards.lastIndex
        }

        fun setHighlighted(id: String) {
            // No card rebind here: rebuilding a card would destroy the
            // focused control. Focused/selected drawables carry the
            // gold state synchronously on the control itself.
            highlight.claim(id)
            onHighlighted?.invoke()
        }

        override fun clearHighlight() {
            highlight.clear()
        }

        override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
            super.onAttachedToRecyclerView(recyclerView)
            safeNotify.attach(recyclerView)
        }

        override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
            safeNotify.detach()
            super.onDetachedFromRecyclerView(recyclerView)
        }

        fun refresh() {
            safeNotify.runDataSetUpdate { notifyDataSetChanged() }
        }

        override fun getItemCount(): Int = cards.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardHolder =
            CardHolder(
                LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_setting_card, parent, false)
            )

        override fun onBindViewHolder(holder: CardHolder, position: Int) {
            val (section, ids) = cards[position]
            holder.bind(section, ids)
        }

        inner class CardHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val title: TextView = view.findViewById(R.id.cardTitle)
            private val desc: TextView = view.findViewById(R.id.cardDesc)
            private val controls: LinearLayout = view.findViewById(R.id.cardControls)

            fun bind(section: Int, ids: List<String>) {
                val context = itemView.context
                title.setText(sectionTitleRes(section))
                desc.setText(sectionDescRes(section))
                controls.removeAllViews()
                for (id in ids) {
                    val def = SettingsStore.ALL_SETTINGS.firstOrNull { it.id == id } ?: continue
                    when (def.type) {
                        SettingsStore.SettingType.SEGMENTED -> addSegmented(context, def)
                        SettingsStore.SettingType.TOGGLE -> addToggle(context, def)
                        SettingsStore.SettingType.ACTION -> addAction(context, def)
                    }
                }
                if (section == SettingsStore.SECTION_UPDATES) addSelfTest(context)
            }

            private fun dp(value: Int): Int =
                (value * itemView.resources.displayMetrics.density).toInt()

            private fun claimOnFocus(view: View, controlId: String) {
                view.isFocusable = true
                view.isFocusableInTouchMode = true
                view.setOnFocusChangeListener { v, focused ->
                    com.aurumtv.app.ui.FocusFx.apply(v, focused, 1.03f)
                    if (focused) setHighlighted(controlId)
                }
            }

            private fun enableSwitch(
                context: Context, def: SettingsStore.SettingDef,
                controlsToGate: List<View>,
            ): Switch {
                val sw = Switch(context).apply {
                    isChecked = store.isSettingEnabled(def.id)
                    showText = false
                    switchMinWidth = dp(56)
                    thumbDrawable = context.getDrawable(R.drawable.toggle_thumb_selector)
                    trackDrawable = context.getDrawable(R.drawable.toggle_track_selector)
                    layoutParams = LinearLayout.LayoutParams(dp(56), dp(30))
                    contentDescription = context.getString(
                        R.string.setting_enable,
                    ) + " " + context.getString(settingTitleRes(def.id))
                }
                claimOnFocus(sw, "${def.id}:enabled")
                fun gate() {
                    val on = store.isSettingEnabled(def.id)
                    controlsToGate.forEach {
                        it.isEnabled = on
                        it.alpha = if (on) 1f else 0.4f
                    }
                }
                sw.setOnClickListener {
                    setHighlighted("${def.id}:enabled")
                    sw.requestFocus()
                    store.setSettingEnabled(def.id, sw.isChecked)
                    gate()
                }
                gate()
                return sw
            }

            private fun addSegmented(context: Context, def: SettingsStore.SettingDef) {
                val label = TextView(context).apply {
                    setText(settingTitleRes(def.id))
                    textSize = 13f
                    setTextColor(context.getColor(R.color.aurum_ink_dim))
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(12); bottomMargin = dp(6) }
                }
                val labelRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
                label.layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                )
                labelRow.addView(label)
                controls.addView(labelRow)
                val flow = SettingsFlowLayout(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
                val buttons = mutableListOf<android.widget.Button>()
                for (option in def.options) {
                    val button = android.widget.Button(context).apply {
                        text = segmentedValueLabel(context, def.id, option)
                        isAllCaps = false
                        textSize = 13.5f
                        setBackgroundResource(R.drawable.bg_setting_seg_selector)
                        setTextColor(context.getColorStateList(R.color.setting_seg_text))
                        minHeight = 0
                        minimumHeight = 0
                        setPadding(dp(13), dp(9), dp(13), dp(9))
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                        isActivated = store.getString(def.id) == option
                        tag = "${def.id}:$option"
                    }
                    claimOnFocus(button, "${def.id}:$option")
                    button.setOnClickListener {
                        setHighlighted("${def.id}:$option")
                        button.requestFocus()
                        onSelect(def, option)
                        buttons.forEach {
                            it.isActivated = store.getString(def.id) ==
                                def.options[buttons.indexOf(it)]
                        }
                    }
                    buttons += button
                    flow.addView(button)
                }
                controls.addView(flow)
                labelRow.addView(enableSwitch(context, def, listOf(flow)))
            }

            private fun addToggle(context: Context, def: SettingsStore.SettingDef) {
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                    setPadding(0, dp(9), 0, dp(9))
                }
                val label = TextView(context).apply {
                    setText(settingTitleRes(def.id))
                    textSize = 14.5f
                    setTextColor(context.getColor(R.color.aurum_ink))
                    layoutParams = LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                    ).apply { marginEnd = dp(12) }
                }
                val toggle = Switch(context).apply {
                    isChecked = store.getBoolean(def.id)
                    showText = false
                    switchMinWidth = dp(56)
                    thumbDrawable = context.getDrawable(R.drawable.toggle_thumb_selector)
                    trackDrawable = context.getDrawable(R.drawable.toggle_track_selector)
                    layoutParams = LinearLayout.LayoutParams(dp(56), dp(30))
                    contentDescription = context.getString(settingTitleRes(def.id))
                }
                claimOnFocus(toggle, def.id)
                toggle.setOnClickListener {
                    setHighlighted(def.id)
                    toggle.requestFocus()
                    onActivate(def)
                    toggle.isChecked = store.getBoolean(def.id)
                }
                row.addView(enableSwitch(context, def, listOf(label, toggle)))
                row.addView(label)
                row.addView(toggle)
                controls.addView(row)
            }

            private fun addAction(context: Context, def: SettingsStore.SettingDef) {
                val button = android.widget.Button(context).apply {
                    text = context.getString(settingTitleRes(def.id)) +
                        " · " + actionValueLabel(context, def.id, store)
                    isAllCaps = false
                    textSize = 14f
                    setBackgroundResource(R.drawable.bg_setting_seg_selector)
                    setTextColor(context.getColorStateList(R.color.setting_seg_text))
                    minHeight = 0
                    minimumHeight = 0
                    setPadding(dp(16), dp(11), dp(16), dp(11))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(10) }
                }
                claimOnFocus(button, def.id)
                button.setOnClickListener {
                    setHighlighted(def.id)
                    button.requestFocus()
                    onActivate(def)
                }
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
                button.layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                )
                row.addView(enableSwitch(context, def, listOf(button)))
                row.addView(button)
                controls.addView(row)
            }

            private fun addSelfTest(context: Context) {
                val result = SelfTestRunner.lastResult(context)
                val status = TextView(context).apply {
                    text = if (result == null) {
                        context.getString(R.string.selftest_never_run)
                    } else {
                        val verdict = if (result.green) {
                            context.getString(R.string.selftest_green)
                        } else {
                            context.getString(R.string.selftest_red)
                        }
                        context.getString(
                            R.string.selftest_status_line,
                            verdict, result.passed, result.failed,
                            result.skipped, result.durationMs,
                        )
                    }
                    textSize = 12.5f
                    setTextColor(context.getColor(R.color.aurum_ink_faint))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(12) }
                }
                controls.addView(status)
                val rerun = android.widget.Button(context).apply {
                    setText(R.string.selftest_rerun)
                    isAllCaps = false
                    textSize = 14f
                    setBackgroundResource(R.drawable.bg_setting_seg_selector)
                    setTextColor(context.getColorStateList(R.color.setting_seg_text))
                    minHeight = 0
                    minimumHeight = 0
                    setPadding(dp(16), dp(11), dp(16), dp(11))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(8) }
                }
                claimOnFocus(rerun, "__selftest__")
                rerun.setOnClickListener {
                    setHighlighted("__selftest__")
                    rerun.requestFocus()
                    onSelfTestRerun()
                }
                controls.addView(rerun)
            }
        }
    }

}

/** Section titles — 7 sections, plan §13. */
private fun sectionTitleRes(section: Int): Int = when (section) {
    SettingsStore.SECTION_PLAYBACK -> R.string.section_playback
    SettingsStore.SECTION_LIVE -> R.string.section_live
    SettingsStore.SECTION_AUDIO_SUBS -> R.string.section_audio_subs
    SettingsStore.SECTION_LISTS_PARENTAL -> R.string.section_lists_parental
    SettingsStore.SECTION_INTERFACE -> R.string.section_interface
    else -> R.string.section_updates
}

/** Card descriptions — prototype v49 card subtitles. */
private fun sectionDescRes(section: Int): Int = when (section) {
    SettingsStore.SECTION_PLAYBACK -> R.string.section_playback_desc
    SettingsStore.SECTION_LIVE -> R.string.section_live_desc
    SettingsStore.SECTION_AUDIO_SUBS -> R.string.section_audio_subs_desc
    SettingsStore.SECTION_LISTS_PARENTAL -> R.string.section_lists_parental_desc
    SettingsStore.SECTION_INTERFACE -> R.string.section_interface_desc
    else -> R.string.section_updates_desc
}

/** Title string per setting id (compile-time safe mapping). */
private fun settingTitleRes(id: String): Int = when (id) {
    "engine" -> R.string.setting_engine
    "hw_decode" -> R.string.setting_hw_decode
    "buffer_size" -> R.string.setting_buffer
    "skip_intro" -> R.string.setting_skip_intro
    "skip_credits" -> R.string.setting_skip_credits
    "autoplay_next_episode" -> R.string.setting_autoplay_next
    "background_playback" -> R.string.setting_background
    "pip_auto" -> R.string.setting_pip
    "sleep_timer" -> R.string.setting_sleep_timer
    "equalizer_enabled" -> R.string.setting_equalizer
    "chromecast" -> R.string.setting_chromecast
    "live_latency" -> R.string.setting_live_latency
    "preload_neighbors" -> R.string.setting_preload
    "timeshift" -> R.string.setting_timeshift
    "audio_delay" -> R.string.setting_audio_delay
    "dual_subtitles" -> R.string.setting_dual_subtitles
    "subtitle_offset" -> R.string.setting_subtitle_offset
    "online_subtitles" -> R.string.setting_online_subtitles
    "manage_lists" -> R.string.setting_manage_lists
    "parental_adult_categories" -> R.string.setting_parental_adult
    "auto_update_lists_startup" -> R.string.setting_auto_update_lists
    "kids_lock" -> R.string.setting_kids_lock
    "parental_code" -> R.string.setting_parental_code
    "new_packages_visible" -> R.string.setting_new_packages
    "reset_lists" -> R.string.setting_reset_lists
    "language" -> R.string.setting_language
    "gold_theme" -> R.string.setting_gold_theme
    "error_reports" -> R.string.setting_error_reports
    "check_updates_startup" -> R.string.setting_check_updates
    else -> R.string.setting_unknown
}

/** Summary string per setting id. */
private fun settingSummaryRes(id: String): Int = when (id) {
    "engine" -> R.string.summary_engine
    "hw_decode" -> R.string.summary_hw_decode
    "buffer_size" -> R.string.summary_buffer
    "skip_intro" -> R.string.summary_skip_intro
    "skip_credits" -> R.string.summary_skip_credits
    "autoplay_next_episode" -> R.string.summary_autoplay_next
    "background_playback" -> R.string.summary_background
    "pip_auto" -> R.string.summary_pip
    "sleep_timer" -> R.string.summary_sleep_timer
    "equalizer_enabled" -> R.string.summary_equalizer
    "chromecast" -> R.string.summary_chromecast
    "live_latency" -> R.string.summary_live_latency
    "preload_neighbors" -> R.string.summary_preload
    "timeshift" -> R.string.summary_timeshift
    "audio_delay" -> R.string.summary_audio_delay
    "dual_subtitles" -> R.string.summary_dual_subtitles
    "subtitle_offset" -> R.string.summary_subtitle_offset
    "online_subtitles" -> R.string.summary_online_subtitles
    "manage_lists" -> R.string.summary_manage_lists
    "parental_adult_categories" -> R.string.summary_parental_adult
    "auto_update_lists_startup" -> R.string.summary_auto_update_lists
    "kids_lock" -> R.string.summary_kids_lock
    "parental_code" -> R.string.summary_parental_code
    "new_packages_visible" -> R.string.summary_new_packages
    "reset_lists" -> R.string.summary_reset_lists
    "language" -> R.string.summary_language
    "gold_theme" -> R.string.summary_gold_theme
    "error_reports" -> R.string.summary_error_reports
    "check_updates_startup" -> R.string.summary_check_updates
    else -> R.string.summary_unknown
}

/** Display label for a segmented value. */
private fun segmentedValueLabel(context: Context, id: String, value: String): String = when (id) {
    "engine" -> when (value) { "vlc" -> "VLC"; "exo" -> "ExoPlayer"; else -> "mpv" }
    "buffer_size" -> when (value) {
        "petit" -> context.getString(R.string.buffer_petit)
        "grand" -> context.getString(R.string.buffer_grand)
        "tres_grand" -> context.getString(R.string.buffer_tres_grand)
        else -> context.getString(R.string.buffer_moyen)
    }
    "live_latency" -> context.getString(R.string.value_seconds, value)
    "sleep_timer" -> if (value == "off") context.getString(R.string.value_off)
        else context.getString(R.string.value_minutes, value)
    "audio_delay", "subtitle_offset" -> when (value) {
        "0" -> "0 ms"
        else -> "$value ms"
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
