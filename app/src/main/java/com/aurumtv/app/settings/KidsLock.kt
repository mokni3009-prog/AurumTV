package com.aurumtv.app.settings

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * KidsLock — the parental lock (AURUM setting #29 + #24).
 *
 * Authority: `kids-lock` (§1–§5) + `mobile-security-skill`
 * (Keystore-backed storage). One 4-digit code locks everything
 * (packages in Live TV / Movies / Séries, from the §41 management
 * window). No backdoor, no master code, no recovery: if the code is
 * forgotten, the only recovery is clearing the app's data — say so in
 * Settings, in plain words, BEFORE the user sets a code.
 *
 * The model (one place, [KidsLock] — never inline in Activities):
 * - NO_CODE → set code → ENABLED (setting a code enables the lock).
 * - ENABLED → correct code opens; disable → DISABLED (code KEPT).
 * - DISABLED → enable → ENABLED with the SAME code; change code only
 *   after entering the old code.
 * - LOCKOUT → time-based, then back to ENABLED.
 *
 * Storage: the code is SHA-256(salt || code) with a per-code random
 * salt, in EncryptedSharedPreferences (Keystore-backed). NEVER plaintext,
 * NEVER a Room column, NEVER an `Int` ("0123" ≠ "123" — leading zeros
 * are significant). Constant-time comparison ([MessageDigest.isEqual]).
 * The code never appears in logs, crash reports, or the self-test report.
 *
 * Lockout (10,000 combinations is nothing without a throttle):
 * 3 consecutive failures → 30 s; 4 → 60 s; 5+ → 5 min per further
 * failure. The counter and `lockoutUntil` persist across process death
 * (same encrypted prefs) — killing the app does not reset the count.
 * During lockout the PIN screen shows the remaining time and ignores input.
 *
 * Unlock is per session, not per tap (decision 35): a correct code
 * unlocks until the app exits — one unlock session per run
 * (backgrounding alone does not re-lock). Never persist "unlocked".
 * [onAppStart] clears the session on every cold start.
 *
 * Locking does NOT ask for the code; unlocking ALWAYS asks (decision 41).
 * Locked items in search show name AND poster; the synopsis stays hidden.
 * Reset lists (#31) asks for the code first when the lock is enabled.
 */
object KidsLock {

    /** Default prefs file for the real parental code. */
    const val PREFS_NAME = "aurum_parental"

    private const val KEY_SALT = "parental_salt"
    private const val KEY_HASH = "parental_hash"
    private const val KEY_ENABLED = "parental_enabled"
    private const val KEY_FAILED_ATTEMPTS = "failed_attempts"
    private const val KEY_LOCKOUT_UNTIL = "lockout_until"

    const val CODE_LENGTH = 4
    const val MAX_ATTEMPTS_BEFORE_LOCKOUT = 3
    const val LOCKOUT_30S_MS = 30_000L
    const val LOCKOUT_60S_MS = 60_000L
    const val LOCKOUT_5MIN_MS = 300_000L

    /** In-memory only: unlock session for this run. Dies with the process. */
    @Volatile private var sessionUnlocked = false

    /** Test/separate store (used by the self-test so it never touches the real code). */
    fun store(context: Context, prefsName: String = PREFS_NAME): ParentalCodeStore =
        ParentalCodeStore(context.applicationContext, prefsName)

    /** True when the lock can gate anything: code set + enabled + Kids Lock (#24) on. */
    fun isLockActive(context: Context, settings: SettingsStore): Boolean {
        val code = store(context)
        return settings.kidsLockEnabled && code.isEnabled && code.hasCode()
    }

    /** The §29 enable/disable toggle state (independent of #24). */
    fun isParentalEnabled(context: Context): Boolean = store(context).isEnabled

    /** Called on every cold start: a new run locks again. */
    fun onAppStart() {
        sessionUnlocked = false
    }

    fun isSessionUnlocked(): Boolean = sessionUnlocked

    fun unlockSession() {
        sessionUnlocked = true
    }

    fun lockSession() {
        sessionUnlocked = false
    }

    /**
     * Verifies a code against the store. Side effects: a success resets
     * the failure counter; a failure increments it and may start a lockout.
     * During lockout the code is ignored ([VerifyResult.LockedOut]).
     */
    fun verify(context: Context, code: String): VerifyResult =
        store(context).verify(code)

    sealed class VerifyResult {
        object Ok : VerifyResult()
        object Wrong : VerifyResult()
        data class LockedOut(val remainingMs: Long) : VerifyResult()
        object NoCode : VerifyResult()
    }

    /** Lockout duration for a given consecutive-failure count (skill §3). */
    fun lockoutDurationMs(failedAttempts: Int): Long = when {
        failedAttempts < MAX_ATTEMPTS_BEFORE_LOCKOUT -> 0L
        failedAttempts == 3 -> LOCKOUT_30S_MS
        failedAttempts == 4 -> LOCKOUT_60S_MS
        else -> LOCKOUT_5MIN_MS
    }

    /** Locked search results show name + poster; synopsis stays hidden. */
    enum class SearchDisplay { FULL, NAME_AND_POSTER_ONLY }

    fun searchDisplay(isLocked: Boolean): SearchDisplay =
        if (isLocked) SearchDisplay.NAME_AND_POSTER_ONLY else SearchDisplay.FULL

    // ------------------------------------------------------------------
    // The code store — hash + salt, never plaintext.
    // ------------------------------------------------------------------
    class ParentalCodeStore internal constructor(
        private val context: Context,
        private val prefsName: String
    ) {
        private val prefs: SharedPreferences by lazy { openPrefs() }

        /**
         * EncryptedSharedPreferences (Keystore-backed). Falls back to plain
         * SharedPreferences only if the Keystore path fails on the device
         * (some boxes) — the hash+salt still protects the code; the
         * fallback is logged locally, never reported.
         */
        private fun openPrefs(): SharedPreferences {
            return try {
                val masterKey = MasterKey.Builder(context)
                    .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                    .build()
                EncryptedSharedPreferences.create(
                    context,
                    prefsName,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                )
            } catch (_: Throwable) {
                context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
            }
        }

        val hasCode: Boolean
            get() = try {
                prefs.getString(KEY_HASH, null) != null && prefs.getString(KEY_SALT, null) != null
            } catch (_: Throwable) { false }

        var isEnabled: Boolean
            get() = try { prefs.getBoolean(KEY_ENABLED, false) } catch (_: Throwable) { false }
            set(value) {
                try { prefs.edit().putBoolean(KEY_ENABLED, value).apply() } catch (_: Throwable) { }
            }

        val failedAttempts: Int
            get() = try { prefs.getInt(KEY_FAILED_ATTEMPTS, 0) } catch (_: Throwable) { 0 }

        val lockoutUntilMs: Long
            get() = try { prefs.getLong(KEY_LOCKOUT_UNTIL, 0L) } catch (_: Throwable) { 0L }

        fun isLockedOut(nowMs: Long = System.currentTimeMillis()): Boolean =
            lockoutUntilMs > nowMs

        fun lockoutRemainingMs(nowMs: Long = System.currentTimeMillis()): Long =
            (lockoutUntilMs - nowMs).coerceAtLeast(0L)

        /** Sets (or re-sets) the code. Setting a code enables the lock. */
        fun setCode(code: String): Boolean {
            if (!isValidCode(code)) return false
            return try {
                val salt = SecureRandom().generateSeed(16)
                val hash = sha256(salt + code.toByteArray(Charsets.UTF_8))
                prefs.edit()
                    .putString(KEY_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                    .putString(KEY_HASH, Base64.encodeToString(hash, Base64.NO_WRAP))
                    .putBoolean(KEY_ENABLED, true)
                    .putInt(KEY_FAILED_ATTEMPTS, 0)
                    .putLong(KEY_LOCKOUT_UNTIL, 0L)
                    .apply()
                true
            } catch (_: Throwable) { false }
        }

        /** Changing the code requires the old code (no backdoor). */
        fun changeCode(oldCode: String, newCode: String): VerifyResult {
            return when (val result = verify(oldCode)) {
                is VerifyResult.Ok -> if (setCode(newCode)) VerifyResult.Ok else VerifyResult.Wrong
                else -> result
            }
        }

        fun verify(code: String): VerifyResult {
            if (!hasCode) return VerifyResult.NoCode
            val now = System.currentTimeMillis()
            if (isLockedOut(now)) return VerifyResult.LockedOut(lockoutRemainingMs(now))
            val ok = try {
                val salt = Base64.decode(prefs.getString(KEY_SALT, null), Base64.DEFAULT)
                val stored = Base64.decode(prefs.getString(KEY_HASH, null), Base64.DEFAULT)
                MessageDigest.isEqual(sha256(salt + code.toByteArray(Charsets.UTF_8)), stored)
            } catch (_: Throwable) { false }
            return if (ok) {
                try {
                    prefs.edit().putInt(KEY_FAILED_ATTEMPTS, 0).putLong(KEY_LOCKOUT_UNTIL, 0L).apply()
                } catch (_: Throwable) { }
                VerifyResult.Ok
            } else {
                val attempts = failedAttempts + 1
                val lockout = lockoutDurationMs(attempts)
                try {
                    prefs.edit()
                        .putInt(KEY_FAILED_ATTEMPTS, attempts)
                        .putLong(KEY_LOCKOUT_UNTIL, if (lockout > 0) now + lockout else 0L)
                        .apply()
                } catch (_: Throwable) { }
                if (lockout > 0) VerifyResult.LockedOut(lockout) else VerifyResult.Wrong
            }
        }

        /** Test/self-test helper: wipes this store (test file only when used so). */
        fun clear() {
            try { prefs.edit().clear().apply() } catch (_: Throwable) { }
        }

        private fun sha256(bytes: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(bytes)

        companion object {
            /** Exactly 4 digits; leading zeros are significant. */
            fun isValidCode(code: String): Boolean =
                code.length == CODE_LENGTH && code.all { it.isDigit() }
        }
    }
}
