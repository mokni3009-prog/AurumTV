package com.aurumtv.app.settings

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import com.aurumtv.app.report.ErrorReporter
import java.util.Locale

/**
 * SettingsStore — the 39 real settings of AURUM TV in 7 sections.
 *
 * Authority: implementation plan §13 + decision 38. The plan lists 42
 * options; decision 38 removes the «Qualité» option — the player ALWAYS
 * gives the highest possible picture quality, there is no quality
 * setting — and the owner removed Traitement d'image
 * (adapt_refresh_rate + deinterlace) on 2026-12-02, so the registry
 * holds EXACTLY 39. (The self-test check `settings-39` asserts this
 * count; a missing or extra option is a FAIL.)
 * There is no setting whose purpose is choosing picture quality.
 * Owner rule 2026-12-02 locks approved stability settings on and
 * rejected stability settings off; their cards remain visible.
 *
 * Every setting is REAL and wired to real behavior (no dead toggles):
 * - Engine/buffer/DNS/latency/timeshift/audio-delay/subtitle/
 *   reconnect settings are read by the player and network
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
 * Timeshift buffer (decision 43): 30 minutes — the 500 MB cap is
 * INTERNAL ONLY and must NEVER appear in Settings or any user-visible
 * text. It lives in the timeshift module, not here; this store only
 * holds the on/off toggle.
 *
 * Sections (7): Lecture, Tampon & stabilité du direct, Réseau, Audio & sous-titres,
 * Listes & contrôle parental, Interface, Mises à jour & diagnostics.
 */
class SettingsStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        const val PREFS_NAME = "aurum_settings"

        // --- Sections (7) ---
        const val SECTION_PLAYBACK = 0
        const val SECTION_LIVE = 1
        const val SECTION_NETWORK = 2
        const val SECTION_AUDIO_SUBS = 3
        const val SECTION_LISTS_PARENTAL = 5
        const val SECTION_INTERFACE = 6
        const val SECTION_UPDATES = 7

        // --- Segmented option values ---
        val ENGINE_OPTIONS = listOf("exo", "vlc")
        val BUFFER_OPTIONS = listOf("low", "balanced", "high", "max")
        val LATENCY_OPTIONS = listOf("5", "10", "15")
        val RECONNECT_OPTIONS = listOf("3", "5", "10")
        val SLEEP_OPTIONS = listOf("off", "30", "60", "90", "120")
        val DNS_OPTIONS = listOf("google", "cloudflare")
        val DELAY_OPTIONS = listOf("-500", "-250", "0", "250", "500")
        val LANGUAGE_OPTIONS = listOf("fr", "en", "ar")

        /**
         * The registry — EXACTLY 39 definitions. Order = display order.
         * Ids are stable (the self-test `settings-39` check asserts the
         * count and the ids). Never rename an id; a changed setting keeps
         * its id, a new setting gets a new id.
         */
        val ALL_SETTINGS: List<SettingDef> = listOf(
            // 1. Lecture (14)
            SettingDef("engine", SECTION_PLAYBACK, SettingType.SEGMENTED, ENGINE_OPTIONS, "exo"),
            SettingDef("hw_decode", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("buffer_size", SECTION_PLAYBACK, SettingType.SEGMENTED, BUFFER_OPTIONS, "balanced"),
            SettingDef("auto_reconnect", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("resume_after_network_cut", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("skip_intro", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("skip_credits", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("autoplay_next_episode", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("background_playback", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("pip_auto", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("sleep_timer", SECTION_PLAYBACK, SettingType.SEGMENTED, SLEEP_OPTIONS, "off"),
            SettingDef("volume_boost_200", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("equalizer_enabled", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("chromecast", SECTION_PLAYBACK, SettingType.TOGGLE, defaultValue = "false"),
            // 2. Tampon & stabilité du direct (7)
            SettingDef("live_latency", SECTION_LIVE, SettingType.SEGMENTED, LATENCY_OPTIONS, "10"),
            SettingDef("low_latency_mode", SECTION_LIVE, SettingType.TOGGLE, defaultValue = "false"),
            SettingDef("live_catchup", SECTION_LIVE, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("preload_neighbors", SECTION_LIVE, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("timeshift", SECTION_LIVE, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("reconnect_attempts", SECTION_LIVE, SettingType.SEGMENTED, RECONNECT_OPTIONS, "5"),
            SettingDef("lower_quality_after_cuts", SECTION_LIVE, SettingType.TOGGLE, defaultValue = "false"),
            // 3. Réseau (1)
            SettingDef("dns", SECTION_NETWORK, SettingType.SEGMENTED, DNS_OPTIONS, "google"),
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
            SettingDef("tmdb_metadata", SECTION_INTERFACE, SettingType.TOGGLE, defaultValue = "false"),
            // 7. Mises à jour & diagnostics (3)
            SettingDef("error_reports", SECTION_UPDATES, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("check_updates_startup", SECTION_UPDATES, SettingType.TOGGLE, defaultValue = "true"),
            SettingDef("stats_for_nerds", SECTION_UPDATES, SettingType.TOGGLE, defaultValue = "true")
        )

        /** The registry must hold exactly 39 — asserted here and by the self-test. */
        const val EXPECTED_COUNT = 39

        /**
         * Owner rule 2026-12-02: every approved stability feature is
         * automatically active and the user cannot disable it.
         * These registry cards stay visible for prototype fidelity,
         * locked to the forced value in [getString]/[setString].
         * Rejected items stay off: low-latency mode and lower
         * quality after cuts. Engine choice is NOT forced: the user
         * alone chooses ExoPlayer or VLC (AUTO removed 2026-12-02).
         * Maximum-speed buffer profile is forced to "max" so no
         * user setting throttles prefetch below connection capacity.
         */
        val FORCED_VALUES: Map<String, String> = mapOf(
            "buffer_size" to "max",
            "hw_decode" to "true",
            "auto_reconnect" to "true",
            "resume_after_network_cut" to "true",
            "low_latency_mode" to "false",
            "live_catchup" to "true",
            "preload_neighbors" to "true",
            "timeshift" to "true",
            "lower_quality_after_cuts" to "false",
            "error_reports" to "true",
            "stats_for_nerds" to "true",
        )

        fun isForced(id: String): Boolean = id in FORCED_VALUES

        /** AUTO removed: only explicit VLC survives; auto/missing/invalid -> ExoPlayer. */
        fun normalizeEngine(value: String?): String =
            if (value == "vlc") "vlc" else "exo"

        /** Settings read-back for the stored engine choice. */
        fun readBackEngine(stored: String?): String = normalizeEngine(stored)
    }

    init {
        // Traitement d'image removed by owner 2026-12-02: drop its
        // stored keys so no orphan preference remains.
        try {
            prefs.edit().remove("adapt_refresh_rate").remove("deinterlace").apply()
        } catch (_: Throwable) { }
        // One-time/idempotent AUTO migration. Preserve explicit VLC.
        val storedEngine = try { prefs.getString("engine", null) } catch (_: Throwable) { null }
        val normalizedEngine = readBackEngine(storedEngine)
        if (storedEngine != normalizedEngine) {
            try { prefs.edit().putString("engine", normalizedEngine).commit() } catch (_: Throwable) { }
        }
        check(ALL_SETTINGS.size == EXPECTED_COUNT) {
            "Settings registry must hold exactly 39 settings, holds ${ALL_SETTINGS.size}"
        }
        check(ALL_SETTINGS.map { it.id }.toSet().size == EXPECTED_COUNT) {
            "Settings ids must be unique"
        }
    }

    // --- Generic access ---
    fun getString(id: String): String {
        FORCED_VALUES[id]?.let { return it }
        val def = ALL_SETTINGS.firstOrNull { it.id == id } ?: return ""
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
        // Locked stability/rejected values: no user disable path.
        FORCED_VALUES[id]?.let { forced -> return value == forced }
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
    val bufferProfile: String get() = getString("buffer_size")
    val autoReconnect: Boolean get() = getBoolean("auto_reconnect")
    val resumeAfterNetworkCut: Boolean get() = getBoolean("resume_after_network_cut")
    val skipIntro: Boolean get() = getBoolean("skip_intro")
    val skipCredits: Boolean get() = getBoolean("skip_credits")
    val autoplayNextEpisode: Boolean get() = getBoolean("autoplay_next_episode")
    val backgroundPlayback: Boolean get() = getBoolean("background_playback")
    val pipAuto: Boolean get() = getBoolean("pip_auto")
    /** Sleep timer preset in minutes; 0 = off. */
    val sleepTimerMinutes: Int get() = getString("sleep_timer").toIntOrNull() ?: 0
    val volumeBoost200: Boolean get() = getBoolean("volume_boost_200")
    val equalizerEnabled: Boolean get() = getBoolean("equalizer_enabled")
    val chromecastEnabled: Boolean get() = getBoolean("chromecast")
    val liveLatencySeconds: Int get() = getString("live_latency").toIntOrNull() ?: 10
    val lowLatencyMode: Boolean get() = getBoolean("low_latency_mode")
    val liveCatchup: Boolean get() = getBoolean("live_catchup")
    val preloadNeighbors: Boolean get() = getBoolean("preload_neighbors")
    /** Timeshift on/off. The buffer itself is 30 minutes (decision 43) — internal only. */
    val timeshiftEnabled: Boolean get() = getBoolean("timeshift")
    val reconnectAttempts: Int get() = getString("reconnect_attempts").toIntOrNull() ?: 5
    val lowerQualityAfterCuts: Boolean get() = getBoolean("lower_quality_after_cuts")
    val dnsProvider: String get() = getString("dns")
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
    val tmdbMetadata: Boolean get() = getBoolean("tmdb_metadata")
    val errorReportsEnabled: Boolean get() = getBoolean("error_reports")
    val checkUpdatesAtStartup: Boolean get() = getBoolean("check_updates_startup")
    val statsForNerds: Boolean get() = getBoolean("stats_for_nerds")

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
