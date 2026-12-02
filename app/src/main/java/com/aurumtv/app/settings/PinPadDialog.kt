package com.aurumtv.app.settings

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.TranslateAnimation
import android.widget.Button
import android.widget.TextView
import androidx.fragment.app.DialogFragment
import com.aurumtv.app.R
import com.aurumtv.app.ui.AurumFullScreen

/**
 * PinPadDialog — the PIN screen, built for a remote, not a keyboard.
 *
 * Authority: `kids-lock` §4. One screen works on TV/Box (D-pad) and on
 * phone/tablet (touch): an on-screen 3×4 number pad (1–9, 0, clear,
 * back). Focus starts on "5". Digits move focus naturally; OK enters
 * the digit; the pad never loses focus to a background element. Back
 * cancels (returns to the list, package stays locked).
 *
 * The digits are NEVER shown — four dots fill as digits arrive; a wrong
 * code shakes the dots and clears them. No "show code" eye icon, ever.
 * No autofill, no clipboard paste. The system keyboard is NEVER opened
 * (no `InputType` password field — a keyboard on a TV is unusable and
 * on a phone it leaks the code to the IME). Accessibility: the pad
 * announces "chiffre saisi" per dot via TalkBack without speaking the digit.
 *
 * During lockout the screen shows the remaining time and IGNORES input
 * (no keypress feedback, no error shake that leaks timing).
 *
 * Modes: ENTER_NEW (enter twice, must match), ENTER_OLD (old code first,
 * for a change), UNLOCK (open a locked package). The caller drives the
 * flow through [Listener]; this dialog never stores or verifies a code
 * itself — verification lives in [KidsLock].
 */
class PinPadDialog : DialogFragment() {

    enum class Mode { ENTER_NEW, ENTER_OLD, UNLOCK }

    interface Listener {
        /** A complete 4-digit code was entered. */
        fun onPinEntered(dialog: PinPadDialog, code: String)
        /** The user cancelled (Back). The package stays locked. */
        fun onPinCancelled(dialog: PinPadDialog)
    }

    companion object {
        private const val ARG_MODE = "mode"
        private const val ARG_TITLE_RES = "title_res"
        private const val ARG_LOCKOUT_MS = "lockout_ms"

        fun newInstance(mode: Mode, titleRes: Int, lockoutRemainingMs: Long = 0L): PinPadDialog {
            return PinPadDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_MODE, mode.name)
                    putInt(ARG_TITLE_RES, titleRes)
                    putLong(ARG_LOCKOUT_MS, lockoutRemainingMs)
                }
            }
        }
    }

    var listener: Listener? = null
    var mode: Mode = Mode.UNLOCK
        private set

    private val entered = StringBuilder()
    private var dots: TextView? = null
    private var messageView: TextView? = null
    private var lockoutUntilMs: Long = 0L
    private val handler = Handler(Looper.getMainLooper())
    private var lockoutTicker: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = runCatching {
            Mode.valueOf(requireArguments().getString(ARG_MODE, Mode.UNLOCK.name))
        }.getOrDefault(Mode.UNLOCK)
        val remaining = requireArguments().getLong(ARG_LOCKOUT_MS, 0L)
        if (remaining > 0) lockoutUntilMs = System.currentTimeMillis() + remaining
        isCancelable = true
    }

    override fun onStart() {
        super.onStart()
        val root = view ?: return
        dialog?.let { AurumFullScreen.applySheet(it, root) }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.dialog_pin_pad, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dots = view.findViewById(R.id.pinDots)
        messageView = view.findViewById(R.id.pinMessage)
        val titleView: TextView = view.findViewById(R.id.pinTitle)
        titleView.setText(requireArguments().getInt(ARG_TITLE_RES, R.string.pin_title_unlock))

        // 3×4 pad: 1–9, 0, clear, back. Focus starts on "5".
        val padIds = listOf(
            R.id.pinKey1, R.id.pinKey2, R.id.pinKey3,
            R.id.pinKey4, R.id.pinKey5, R.id.pinKey6,
            R.id.pinKey7, R.id.pinKey8, R.id.pinKey9,
            R.id.pinKeyClear, R.id.pinKey0, R.id.pinKeyBack
        )
        val labels = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "")
        padIds.forEachIndexed { index, id ->
            val button: Button = view.findViewById(id)
            when (index) {
                9 -> button.setText(R.string.pin_key_clear)
                11 -> button.setText(R.string.pin_key_back)
                else -> button.text = labels[index]
            }
            button.setOnClickListener { onPadKey(index) }
        }
        view.findViewById<View>(R.id.pinKey5).requestFocus()
        updateDots()
        updateLockout()
        // Back cancels — the package stays locked.
        dialog?.setOnKeyListener { _, keyCode, _ ->
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                listener?.onPinCancelled(this)
                dismiss()
                true
            } else {
                false
            }
        }
    }

    override fun onDestroyView() {
        lockoutTicker?.let { handler.removeCallbacks(it) }
        lockoutTicker = null
        super.onDestroyView()
    }

    private fun onPadKey(index: Int) {
        if (isLockedOut()) return // lockout ignores input — no feedback
        when (index) {
            9 -> {
                entered.clear()
                updateDots()
            }
            11 -> {
                if (entered.isNotEmpty()) {
                    entered.deleteCharAt(entered.length - 1)
                    updateDots()
                }
            }
            else -> {
                if (entered.length >= KidsLock.CODE_LENGTH) return
                entered.append("1234567890"[if (index == 10) 9 else index])
                updateDots()
                // Announce "chiffre saisi" per dot — never the digit.
                dots?.announceForAccessibility(getString(R.string.pin_digit_entered))
                if (entered.length == KidsLock.CODE_LENGTH) {
                    val code = entered.toString()
                    entered.clear()
                    updateDots()
                    listener?.onPinEntered(this, code)
                }
            }
        }
    }

    /** Wrong code: shake the dots and clear them. */
    fun showWrongCode() {
        val dotsView = dots ?: return
        val shake = TranslateAnimation(-12f, 12f, 0f, 0f).apply {
            duration = 60
            repeatCount = 3
            repeatMode = android.view.animation.Animation.REVERSE
        }
        dotsView.startAnimation(shake)
        messageView?.setText(R.string.pin_wrong_code)
    }

    fun showMessage(resId: Int) {
        messageView?.setText(resId)
    }

    fun setLockout(remainingMs: Long) {
        lockoutUntilMs = System.currentTimeMillis() + remainingMs
        updateLockout()
    }

    private fun isLockedOut(): Boolean = lockoutUntilMs > System.currentTimeMillis()

    private fun updateLockout() {
        val remaining = lockoutUntilMs - System.currentTimeMillis()
        if (remaining <= 0) {
            messageView?.setText(R.string.pin_enter_code)
            return
        }
        val seconds = (remaining + 999) / 1000
        val minutes = seconds / 60
        val secs = seconds % 60
        messageView?.text = if (minutes > 0) {
            getString(R.string.pin_lockout_min, minutes, secs)
        } else {
            getString(R.string.pin_lockout_sec, secs)
        }
        lockoutTicker?.let { handler.removeCallbacks(it) }
        val ticker = Runnable { updateLockout() }
        lockoutTicker = ticker
        handler.postDelayed(ticker, 1000L)
    }

    private fun updateDots() {
        val filled = entered.length
        val text = buildString {
            for (i in 0 until KidsLock.CODE_LENGTH) {
                append(if (i < filled) "●" else "○")
                if (i < KidsLock.CODE_LENGTH - 1) append("  ")
            }
        }
        dots?.text = text
    }
}
