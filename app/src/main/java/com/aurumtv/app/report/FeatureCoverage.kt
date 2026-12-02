package com.aurumtv.app.report

import com.aurumtv.app.settings.SettingsStore

/**
 * Explicit error-report coverage inventory (owner order 2026-12-02):
 * EVERY feature / technical characteristic present in AURUM TV maps to
 * an automatic failure detector. Generic feature IDs only — a report
 * carries the ID, a status and counts, never user data.
 *
 * Honesty rule: [FeatureEntry.individuallyMonitored] is true only when
 * a failure of that exact feature produces its own signal. The 218
 * stability techniques / 20 quality specs are mostly engine-internal;
 * they are monitored as a group through engine/coordinator/network/UI
 * failure signals and the launch self-test, NOT individually. Live
 * features 13-14 (recording, standalone Catch-up) are absent by spec
 * and must not be added without a new specification.
 */
object FeatureCoverage {

    data class FeatureEntry(
        val id: String,
        /** Detector: report type / self-test check that surfaces failure. */
        val detector: String,
        val uiRelated: Boolean,
        val individuallyMonitored: Boolean,
    )

    private fun grouped(id: String, detector: String, ui: Boolean = false) =
        FeatureEntry(id, detector, ui, individuallyMonitored = false)

    private fun single(id: String, detector: String, ui: Boolean = false) =
        FeatureEntry(id, detector, ui, individuallyMonitored = true)

    /** Functional features present in the app (doc + prototype v49). */
    val FUNCTIONAL: List<FeatureEntry> = listOf(
        single("profiles", ErrorReporter.TYPE_PROFILE_ERROR, ui = true),
        single("search", ErrorReporter.TYPE_SEARCH_ERROR, ui = true),
        single("favorites", ErrorReporter.TYPE_FAVORITES_ERROR, ui = true),
        single("management", ErrorReporter.TYPE_MANAGEMENT_ERROR, ui = true),
        single("kids-lock", ErrorReporter.TYPE_MANAGEMENT_ERROR, ui = true),
        single("languages-rtl", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("navigation", ErrorReporter.TYPE_NAVIGATION_ERROR, ui = true),
        single("remote-control", ErrorReporter.TYPE_NAVIGATION_ERROR, ui = true),
        single("touch", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("sidebar", ErrorReporter.TYPE_UI_RAIL, ui = true),
        single("highlight", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("import-link", ErrorReporter.TYPE_IMPORT_ERROR, ui = true),
        single("import-file", ErrorReporter.TYPE_IMPORT_ERROR, ui = true),
        single("database", ErrorReporter.TYPE_DATABASE_ERROR),
        single("content-display", ErrorReporter.TYPE_CONTENT_EMPTY, ui = true),
        single("preview", ErrorReporter.TYPE_PLAYBACK_ERROR, ui = true),
        single("full-player", ErrorReporter.TYPE_PLAYBACK_ERROR, ui = true),
        single("engine-exo", ErrorReporter.TYPE_ENGINE_ERROR),
        single("engine-vlc", ErrorReporter.TYPE_ENGINE_ERROR),
        single("engine-fallback", ErrorReporter.TYPE_COORD_SWITCH_FAILED),
        single("audio-tracks", ErrorReporter.TYPE_PLAYBACK_ERROR, ui = true),
        single("subtitle-tracks", ErrorReporter.TYPE_PLAYBACK_ERROR, ui = true),
        single("gestures", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("equalizer", ErrorReporter.TYPE_SETTINGS_ERROR, ui = true),
        single("update-check", ErrorReporter.TYPE_UPDATE_ERROR, ui = true),
        single("update-install", ErrorReporter.TYPE_INSTALL_ERROR, ui = true),
        single("notifications", ErrorReporter.TYPE_PLAYBACK_ERROR, ui = true),
        single("background-playback", ErrorReporter.TYPE_PLAYBACK_ERROR),
        single("storage", ErrorReporter.TYPE_DATABASE_ERROR),
        single("backup", ErrorReporter.TYPE_DATABASE_ERROR),
        single("self-test", ErrorReporter.TYPE_SELF_TEST),
        single("crash-catcher", ErrorReporter.TYPE_CRASH),
        single("dns", ErrorReporter.TYPE_NETWORK_ERROR),
        single("network", ErrorReporter.TYPE_NETWORK_ERROR),
        single("settings", ErrorReporter.TYPE_SETTINGS_ERROR, ui = true),
        single("detail-screen", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("splash", ErrorReporter.TYPE_BOOTSTRAP_ERROR, ui = true),
        single("add-list", ErrorReporter.TYPE_IMPORT_ERROR, ui = true),
        single("live-tv-screen", ErrorReporter.TYPE_CONTENT_LOAD_ERROR, ui = true),
        single("movies-screen", ErrorReporter.TYPE_CONTENT_LOAD_ERROR, ui = true),
        single("series-screen", ErrorReporter.TYPE_CONTENT_LOAD_ERROR, ui = true),
        single("favorites-screen", ErrorReporter.TYPE_FAVORITES_ERROR, ui = true),
        single("profile-screen", ErrorReporter.TYPE_PROFILE_ERROR, ui = true),
        single("search-screen", ErrorReporter.TYPE_SEARCH_ERROR, ui = true),
        single("settings-screen", ErrorReporter.TYPE_SETTINGS_ERROR, ui = true),
    )

    /** All 41 settings, generated from the registry (never duplicated). */
    val SETTINGS: List<FeatureEntry> = SettingsStore.ALL_SETTINGS.map { def ->
        grouped("setting-${def.id}", ErrorReporter.TYPE_SETTINGS_ERROR, ui = true)
    }

    /** 218 stability techniques: grouped engine/coordinator monitoring. */
    val STABILITY: List<FeatureEntry> = (1..218).map { n ->
        grouped("stability-%03d".format(n), ErrorReporter.TYPE_PLAYBACK_ERROR)
    }

    /** 20 picture-quality specs (doc specs 176-195): grouped. */
    val QUALITY: List<FeatureEntry> = (1..20).map { n ->
        grouped("quality-%02d".format(n), ErrorReporter.TYPE_PLAYBACK_ERROR, ui = true)
    }

    /** 14 live features; 13-14 absent by spec (recording / Catch-up). */
    val LIVE: List<FeatureEntry> = (1..14).map { n ->
        if (n <= 12) grouped("live-%02d".format(n), ErrorReporter.TYPE_PLAYBACK_ERROR, ui = true)
        else FeatureEntry("live-%02d".format(n), "absent-by-spec", uiRelated = false, individuallyMonitored = false)
    }

    /**
     * Anticipated failures (owner expansion 2026-12-02): plausible
     * defects that have not happened yet. Each maps to an
     * expected-result verification or a generic detector; grouped
     * where only a shared signal can surface it.
     */
    val ANTICIPATED: List<FeatureEntry> = listOf(
        single("startup-routing", ErrorReporter.TYPE_BOOTSTRAP_ERROR, ui = true),
        single("orientation-fullscreen", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("activity-recreation", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("focus", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("wrong-destination", ErrorReporter.TYPE_NAVIGATION_ERROR, ui = true),
        single("popup-routing", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("second-tap-open", ErrorReporter.TYPE_UI_ERROR, ui = true),
        single("preview-tap", ErrorReporter.TYPE_PLAYBACK_ERROR, ui = true),
        single("packages-list", ErrorReporter.TYPE_CONTENT_EMPTY, ui = true),
        single("parser", ErrorReporter.TYPE_IMPORT_ERROR),
        single("tls", ErrorReporter.TYPE_NETWORK_ERROR),
        single("http-status", ErrorReporter.TYPE_NETWORK_ERROR),
        single("http-884", ErrorReporter.TYPE_NETWORK_ERROR),
        single("anr", ErrorReporter.TYPE_ANR),
        single("native-crash", ErrorReporter.TYPE_CRASH),
        single("reporter-itself", ErrorReporter.TYPE_CRASH),
        grouped("stalls", ErrorReporter.TYPE_PLAYBACK_ERROR),
        grouped("track-enumeration", ErrorReporter.TYPE_PLAYBACK_ERROR, ui = true),
        grouped("install-permission", ErrorReporter.TYPE_INSTALL_ERROR, ui = true),
        grouped("storage-full", ErrorReporter.TYPE_DATABASE_ERROR),
    )

    val ALL: List<FeatureEntry> = FUNCTIONAL + ANTICIPATED + SETTINGS + STABILITY + QUALITY + LIVE

    private val byId: Map<String, FeatureEntry> = ALL.associateBy { it.id }

    fun entry(featureId: String): FeatureEntry? = byId[featureId]

    fun isKnown(featureId: String): Boolean = byId.containsKey(featureId)

    /** Features that cannot be monitored individually (honest list). */
    fun groupedOnly(): List<FeatureEntry> = ALL.filter { !it.individuallyMonitored }
}
