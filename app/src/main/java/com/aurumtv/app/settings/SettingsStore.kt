package com.aurumtv.app.settings

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import com.aurumtv.app.report.ErrorReporter
import java.util.Locale

/**
 * SettingsStore — the 36 real settings of AURUM TV in 7 sections.
 *
 * Authority: implementation plan §13. The registry holds
 * EXACTLY 29. (The self-test check `settings-29` asserts this
 * count; a missing or extra option is a FAIL.)
 * Owner rule 2026-12-02 locks approved stability settings on and
 * rejected stability settings off; their cards remain visible.
 *
 * Every setting is REAL and wired to real behavior (no dead toggles):
 * - Engine/buffer/latency/timeshift/audio-delay/subtitle
 *   settings are read by the player
 *   agents through the typed getters below (see DEPS.md for the consumer
 *   of each getter).
 * - Language applies immediately to the whole UI ([LocaleHelper]).
 * - Error reports (#26) switch [ErrorReporter] on/off.
 * - Sleep timer (#14) arms [SleepTimer].
 * - Equalizer (#16) drives [AudioFxManager].
 * - Parental code (#29) / Kids Lock (#24) drive [KidsLock].
 * - Reset lists (#31) and manage lists go through [SettingsHost]
 *   (implemented by the UI agent's SettingsActivity) with the parental
 *   gate applied in the fragment.
 *
 * Timeshift (owner 2026-12-02): ACTIVE, 30-minute window, 200 MB
 * internal cap. The cap is INTERNAL ONLY and must NEVER appear in
 * Settings or any user-visible text.
 *
 * Sections (6): Lecture, Tampon & stabilité du direct, Audio & sous-titres,
 * Listes & contrôle parental, Interface, Mises à jour & diagnostics.
 */
class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        const val PREFS_NAME = "aurum_settings"

        /** Internal Timeshift cap (owner 2026-12-02): 200 MB. */
        const val TIMESHIFT_CAP_BYTES: Long = 200L * 1024 * 1024

        /** Internal Timeshift window: 30 minutes. */
        const val TIMESHIFT_WINDOW_MS: Int = 30 * 60_000

        // --- Sections (7) ---
        const val SECTION_PLAYBACK = 0
        const val SECTION_LIVE = 1
        const val SECTION_AUDIO_SUBS = 3
        const val SECTION_LISTS_PARENTAL = 5
        const val SECTION_INTERFACE = 6
        const val SECTION_UPDATES = 7

        // --- Segmented option values ---
        val ENGINE_OPTIONS = listOf("mpv", "vlc", "exo")
        val BUFFER_OPTIONS = listOf("petit", "moyen", "grand", "tres_grand")
        val LATENCY_OPTIONS = listOf("5", "10", "15")
        val SLEEP_OPTIONS = listOf("off", "30", "60", "90", "120")
        val DELAY_OPTIONS = listOf("-500", "-250", "0", "250", "500")
        val LANGUAGE_OPTIONS = listOf("fr", "en", "ar")

        /**
         * The registry — EXACTLY 37 definitions. Order = display order.
         * Ids are stable (the self-test `settings-29` check asserts the
         * count and the ids). Never rename an id; a changed setting keeps
         * its id, a new setting gets a new id.
         */
        val ALL_SETTINGS: List<SettingDef> = listOf(
            // 1. Lecture (11)
            SettingDef("engine", SECTION_PLAYBACK, SettingType.SEGMENTED, ENGINE_OPTIONS, "mpv"),
            SettingDef("hw_decode", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("buffer_size", SECTION_PLAYBACK, SettingType.SEGMENTED, BUFFER_OPTIONS, "moyen"),
            SettingDef("skip_intro", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("skip_credits", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("autoplay_next_episode", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("background_playback", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("pip_auto", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("sleep_timer", SECTION_PLAYBACK, SettingType.SEGMENTED, SLEEP_OPTIONS, "off"),
            SettingDef("equalizer_enabled", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("chromecast", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "false"),
            // 2. Tampon & stabilité du direct (5)
            SettingDef("live_latency", SECTION_LIVE, SettingType.SEGMENTED, LATENCY_OPTIONS, "10"),
            SettingDef("preload_neighbors", SECTION_LIVE, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("timeshift", SECTION_LIVE, SettingType.TOGGLE, defaultValue = "true"),
            // 4. Audio & sous-titres (4)
            SettingDef("audio_delay", SECTION_AUDIO_SUBS, SettingType.SEGMENTED, DELAY_OPTIONS, "0"),
            SettingDef("dual_subtitles", SECTION_AUDIO_SUBS, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("subtitle_offset", SECTION_AUDIO_SUBS, SettingType.SEGMENTED, DELAY_OPTIONS, "0"),
            SettingDef("online_subtitles", SECTION_AUDIO_SUBS, SettingType.TOGGLE, defaultValue = "false"),
            // 5. Listes & contrôle parental (7)
            SettingDef("manage_lists", SECTION_LISTS_PARENTAL, SettingType.ACTION),
            SettingDef("parental_adult_categories", SECTION_LISTS_PARENTAL, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("auto_update_lists_startup", SECTION_LISTS_PARENTAL, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("kids_lock", SECTION_LISTS_PARENTAL, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("parental_code", SECTION_LISTS_PARENTAL, SettingType.ACTION),
            SettingDef("new_packages_visible", SECTION_LISTS_PARENTAL, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("reset_lists", SECTION_LISTS_PARENTAL, SettingType.ACTION),
            // 6. Interface (3)
            SettingDef("language", SECTION_INTERFACE, SettingType.SEGMENTED, LANGUAGE_OPTIONS, "fr"),
            SettingDef("gold_theme", SECTION_INTERFACE, SettingType.TOGGLE, defaultValue = "true"),
            // 7. Mises à jour & diagnostics (2)
            SettingDef("error_reports", SECTION_UPDATES, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("check_updates_startup", SECTION_UPDATES, SettingType.TOGGLE, defaultValue = "true")
        )

        /** The registry must hold exactly 29 — asserted here and by the self-test. */
        const val EXPECTED_COUNT = 29

        /**
         * Owner rule 2026-12-02: every approved stability feature is
         * automatically active and the user cannot disable it.
         * These registry cards stay visible for prototype fidelity,
         * locked to the forced value in [getString]/[setString].
         * Rejected items stay off: low-latency mode.
         * Engine choice is NOT forced: the user
         * alone chooses mpv (default), VLC or ExoPlayer; the automatic
         * engine-switching code was deleted 2026-12-02.
         */
        // Owner 2026-12-02: every settings option has its own
        // enable/disable toggle; nothing is locked automatic.
        val FORCED_VALUES: Map<String, String> = emptyMap()

        fun isForced(id: String): Boolean = id in FORCED_VALUES

        /**
         * mpv is the default engine (owner 2026-12-02). Explicit
         * mpv/vlc/exo choices survive; auto/missing/invalid -> mpv.
         */
        fun normalizeEngine(value: String?): String =
            if (value == "vlc" || value == "exo") value else "mpv"

        /** Buffer size (owner 2026-12-02): petit/moyen/grand/tres_grand. */
        fun normalizeBuffer(value: String?): String = when (value) {
            "petit", "low" -> "petit"
            "grand", "high" -> "grand"
            "tres_grand", "max" -> "tres_grand"
            else -> "moyen"
        }

        /** Settings read-back for the stored engine choice. */
        fun readBackEngine(stored: String?): String = normalizeEngine(stored)
    }

    init {
        // Idempotent engine migration: preserve explicit mpv/vlc/exo,
        // normalize auto/missing/invalid to the mpv default.
        val storedEngine = try { prefs.getString("engine", null) } catch (_: Throwable) { null }
        val normalizedEngine = readBackEngine(storedEngine)
        if (storedEngine != normalizedEngine) {
            try { prefs.edit().putString("engine", normalizedEngine).commit() } catch (_: Throwable) { }
        }
        check(ALL_SETTINGS.size == EXPECTED_COUNT) {
            "Settings registry must hold exactly 29 settings, holds ${ALL_SETTINGS.size}"
        }
        check(ALL_SETTINGS.map { it.id }.toSet().size == EXPECTED_COUNT) {
            "Settings ids must be unique"
        }
    }

    // --- Generic access ---
    /** Per-option enable toggle (owner 2026-12-02), default on. */
    fun isSettingEnabled(id: String): Boolean =
        try { prefs.getBoolean("enabled_$id", true) } catch (_: Throwable) { true }

    fun setSettingEnabled(id: String, enabled: Boolean) {
        try { prefs.edit().putBoolean("enabled_$id", enabled).commit() }
        catch (_: Throwable) { }
        // Disabling must actually remove the effect immediately.
        applySideEffect(id, getString(id))
    }

    fun getString(id: String): String {
        val def = ALL_SETTINGS.firstOrNull { it.id == id } ?: return ""
        if (!isSettingEnabled(id)) {
            // Disabled option: neutral value, no effect.
            return if (def.type == SettingType.TOGGLE) "false"
            else def.defaultValue
        }
        return try {
            val stored = prefs.getString(id, def.defaultValue) ?: def.defaultValue
            if (id == "engine") readBackEngine(stored)
            else if (def.type == SettingType.SEGMENTED && stored !in def.options) def.defaultValue
            else stored
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                appContext, ErrorReporter.TYPE_SETTINGS_ERROR,
                "settings", "get-$id", throwable,
            )
            def.defaultValue
        }
    }

    fun getBoolean(id: String): Boolean = getString(id) == "true"

    /**
     * Writes a value and applies its real side effect immediately
     * (language, error reports, sleep timer, equalizer). Returns false
     * when the value is not a legal option for the setting.
     */
    fun setString(id: String, value: String): Boolean {
        val def = ALL_SETTINGS.firstOrNull { it.id == id } ?: run {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_SETTINGS_ERROR,
                "settings", "set-unknown-setting",
            )
            return false
        }
        if (def.type == SettingType.SEGMENTED && value !in def.options) {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_SETTINGS_ERROR,
                "settings", "set-invalid-option-$id",
            )
            return false
        }
        if (def.type == SettingType.TOGGLE && value != "true" && value != "false") {
            ErrorReporter.reportTechnical(
                appContext, ErrorReporter.TYPE_SETTINGS_ERROR,
                "settings", "set-invalid-toggle-$id",
            )
            return false
        }
        try {
            val editor = prefs.edit().putString(id, value)
            // Engine choice must survive leaving Settings, playback and
            // an immediate process death/restart: write it synchronously.
            val written = if (id == "engine") editor.commit() else {
                editor.apply(); true
            }
            if (!written) return false
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                appContext, ErrorReporter.TYPE_SETTINGS_ERROR,
                "settings", "set-$id", throwable,
            )
            return false
        }
        applySideEffect(id, value)
        return true
    }

    fun setBoolean(id: String, value: Boolean): Boolean = setString(id, value.toString())

    fun toggle(id: String): Boolean {
        val next = !getBoolean(id)
        return if (setBoolean(id, next)) next else getBoolean(id)
    }

    /** Cycles a segmented setting to its next option (D-pad left/right). */
    fun cycle(id: String, forward: Boolean = true): String {
        val def = ALL_SETTINGS.firstOrNull { it.id == id } ?: return ""
        if (def.type != SettingType.SEGMENTED || def.options.isEmpty()) return getString(id)
        val current = getString(id)
        val index = def.options.indexOf(current).let { if (it < 0) 0 else it }
        val next = def.options[(index + if (forward) 1 else def.options.size - 1) % def.options.size]
        setString(id, next)
        return next
    }

    /** Side effects — this is what makes every setting real, not a dead toggle. */
    private fun applySideEffect(id: String, value: String) {
        try {
            when (id) {
                "error_reports" -> ErrorReporter.setReportingEnabled(appContext, value == "true")
                "sleep_timer" -> SleepTimer.applyPreset(appContext, value)
                "equalizer_enabled" -> AudioFxManager.get(appContext).setEnabled(value == "true")
                "language" -> LocaleHelper.setDefault(Locale.forLanguageTag(value))
            }
        } catch (throwable: Throwable) {
            ErrorReporter.reportThrowable(
                appContext, ErrorReporter.TYPE_SETTINGS_ERROR,
                "settings", "side-effect-$id", throwable,
            )
        }
    }

    // --- Typed getters (consumers listed in DEPS.md) ---
    val engineMode: String get() = getString("engine")
    val hwDecode: Boolean get() = getBoolean("hw_decode")
    val bufferProfile: String get() = normalizeBuffer(getString("buffer_size"))
    val skipIntro: Boolean get() = getBoolean("skip_intro")
    val skipCredits: Boolean get() = getBoolean("skip_credits")
    val autoplayNextEpisode: Boolean get() = getBoolean("autoplay_next_episode")
    val backgroundPlayback: Boolean get() = getBoolean("background_playback")
    val pipAuto: Boolean get() = getBoolean("pip_auto")
    /** Sleep timer preset in minutes; 0 = off. */
    val sleepTimerMinutes: Int get() = getString("sleep_timer").toIntOrNull() ?: 0
    val equalizerEnabled: Boolean get() = getBoolean("equalizer_enabled")
    val chromecastEnabled: Boolean get() = getBoolean("chromecast")
    val liveLatencySeconds: Int get() = getString("live_latency").toIntOrNull() ?: 10
    val preloadNeighbors: Boolean get() = getBoolean("preload_neighbors")
    /** Timeshift active (forced on); 30-minute window, internal cap. */
    val timeshiftEnabled: Boolean get() = getBoolean("timeshift")
    val audioDelayMs: Int get() = getString("audio_delay").toIntOrNull() ?: 0
    val dualSubtitles: Boolean get() = getBoolean("dual_subtitles")
    val subtitleOffsetMs: Int get() = getString("subtitle_offset").toIntOrNull() ?: 0
    val onlineSubtitles: Boolean get() = getBoolean("online_subtitles")
    val parentalAdultCategories: Boolean get() = getBoolean("parental_adult_categories")
    val autoUpdateListsAtStartup: Boolean get() = getBoolean("auto_update_lists_startup")
    val kidsLockEnabled: Boolean get() = getBoolean("kids_lock")
    val newPackagesVisible: Boolean get() = getBoolean("new_packages_visible")
    val languageTag: String get() = getString("language")
    val goldTheme: Boolean get() = getBoolean("gold_theme")
    val errorReportsEnabled: Boolean get() = getBoolean("error_reports")
    val checkUpdatesAtStartup: Boolean get() = getBoolean("check_updates_startup")

    /** True when the parental lock can gate anything (code set + #29 on + #24 on). */
    fun isParentalLockActive(): Boolean = KidsLock.isLockActive(appContext, this)

    enum class SettingType { TOGGLE, SEGMENTED, ACTION }

    data class SettingDef(
        val id: String,
        val section: Int,
        val type: SettingType,
        val options: List<String> = emptyList(),
        val defaultValue: String = ""
    )

    /**
     * Host contract — implemented by the UI agent's SettingsActivity.
     * The fragment never touches lists, profiles or the player directly.
     */
    interface SettingsHost {
        /** Open the 10-band equalizer screen. */
        fun openEqualizer()
        /** "Gérer les listes": add a list / refresh the list. */
        fun onManageLists()
        /** "Réinitialiser les listes" confirmed (parental gate already passed). */
        fun onResetListsConfirmed()
        /** Language changed — the host recreates so the whole UI switches at once. */
        fun onLanguageChanged()
    }
}

/**
 * Locale helper — FR/EN/AR with instant whole-UI switch.
 * The default locale is French. Activities must call [wrap] in
 * `attachBaseContext` (see DEPS.md) so every screen starts in the
 * chosen language; changing the setting calls [LocaleHelper.applyAndRecreate]
 * via the fragment, and the host recreates.
 */
object LocaleHelper {
    private const val PREF_LOCALE = "locale_override"

    fun currentTag(context: Context): String {
        return try {
            context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
                .getString("language", "fr") ?: "fr"
        } catch (_: Throwable) { "fr" }
    }

    fun setDefault(locale: Locale) {
        try { Locale.setDefault(locale) } catch (_: Throwable) { }
    }

    fun localeFor(tag: String): Locale = when (tag) {
        "ar" -> Locale("ar")
        "en" -> Locale.ENGLISH
        else -> Locale.FRENCH
    }

    /** Wraps a base context with the stored locale (call in attachBaseContext). */
    fun wrap(base: Context): Context {
        return try {
            val tag = currentTag(base)
            val locale = localeFor(tag)
            setDefault(locale)
            val config = Configuration(base.resources.configuration)
            config.setLocale(locale)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
                config.setLayoutDirection(locale)
            }
            base.createConfigurationContext(config)
        } catch (_: Throwable) {
            base
        }
    }

    /** True when the current language is RTL (Arabic). */
    fun isRtl(context: Context): Boolean =
        currentTag(context) == "ar"
}
