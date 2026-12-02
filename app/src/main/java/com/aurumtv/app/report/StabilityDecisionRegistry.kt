package com.aurumtv.app.report

/**
 * Owner decisions for the 43 N/A-or-conflict stability techniques
 * plus the 31 missing-feature decisions (2026-12-02). Duplicates
 * share one implementation key and are
 * implemented once. This registry is the honesty boundary: a YES for
 * a provider/server technique is recorded as SERVER_CONTRACT or
 * APP_PARTIAL, never as an APK-present feature.
 * Techniques 91/92/93/177/215 (second source for the same channel)
 * were deleted by the owner on 2026-12-02 and are REJECTED here;
 * their decision slots stay so numbering remains honest.
 */
object StabilityDecisionRegistry {

    enum class Mode {
        REJECTED,
        APP,
        APP_PARTIAL,
        SERVER_CONTRACT,
        CONFLICTING,
    }

    data class Entry(
        val technique: Int,
        val decision: Int,
        val mode: Mode,
        val implementationKey: String,
    )

    private fun e(technique: Int, decision: Int, mode: Mode, key: String) =
        Entry(technique, decision, mode, key)

    val ENTRIES: List<Entry> = listOf(
        e(8, 1, Mode.REJECTED, "ml-abr"),
        e(17, 2, Mode.REJECTED, "audio-offload"),
        e(19, 3, Mode.REJECTED, "ll-hls-partial-segments"),
        e(20, 4, Mode.REJECTED, "owner-deleted-ll-hls"),
        e(21, 5, Mode.REJECTED, "owner-deleted-ll-hls"),
        e(22, 6, Mode.APP, "ll-dash-cmaf-chunked"),
        e(28, 7, Mode.APP, "cmaf-unified"),
        e(29, 8, Mode.REJECTED, "avoid-raw-ts"),
        e(30, 9, Mode.APP_PARTIAL, "rtmp-ingestion"),
        e(31, 10, Mode.APP_PARTIAL, "srt-ingestion"),
        e(33, 11, Mode.APP_PARTIAL, "webrtc"),
        e(34, 12, Mode.APP_PARTIAL, "moq"),
        e(35, 13, Mode.APP_PARTIAL, "hesp"),
        e(51, 14, Mode.REJECTED, "owner-deleted-interstitials-alerts"),
        e(55, 15, Mode.SERVER_CONTRACT, "server-script"),
        e(73, 16, Mode.REJECTED, "owner-deleted-interstitials-alerts"),
        e(78, 17, Mode.REJECTED, "owner-deleted-interstitials-alerts"),
        e(99, 18, Mode.REJECTED, "ll-hls-partial-segments"),
        e(100, 19, Mode.REJECTED, "owner-deleted-ll-hls"),
        e(101, 20, Mode.REJECTED, "owner-deleted-ll-hls"),
        e(106, 21, Mode.SERVER_CONTRACT, "panel-role-split"),
        e(107, 22, Mode.SERVER_CONTRACT, "panel-resource-sizing"),
        e(108, 23, Mode.REJECTED, "owner-deleted-transmuxing"),
        e(109, 24, Mode.SERVER_CONTRACT, "connection-collision"),
        e(110, 25, Mode.REJECTED, "owner-deleted-popular-channels"),
        // Decision 26 rejects VVC *exclusion*: attempt VVC where the
        // engine/device supports it, with honest fallback.
        e(119, 26, Mode.APP_PARTIAL, "vvc-support"),
        e(140, 28, Mode.REJECTED, "external-rum"),
        e(141, 29, Mode.APP_PARTIAL, "cmcd-no-session-id-pending-proxy"),
        e(181, 30, Mode.REJECTED, "owner-deleted-decoder-prewarm"),
        e(184, 31, Mode.APP_PARTIAL, "disjoint-stream-progression"),
        e(185, 32, Mode.APP_PARTIAL, "dynamic-scheduling"),
        e(206, 37, Mode.SERVER_CONTRACT, "bbrv2"),
        e(207, 38, Mode.SERVER_CONTRACT, "l4s"),
        e(208, 39, Mode.SERVER_CONTRACT, "fq-codel"),
        e(209, 40, Mode.SERVER_CONTRACT, "pacing"),
        e(212, 41, Mode.REJECTED, "resolution-cap"),
        e(217, 42, Mode.SERVER_CONTRACT, "srt-arq"),
        e(218, 43, Mode.SERVER_CONTRACT, "fec"),
    )

    /** The separate 31 missing-feature decisions, in owner order. */
    val MISSING_ENTRIES: List<Entry> = listOf(
        e(14, 1, Mode.APP, "adjacent-channel-preload"),
        e(15, 2, Mode.APP, "smart-segment-prefetch"),
        e(25, 3, Mode.REJECTED, "optional-low-latency-mode"),
        e(63, 4, Mode.APP, "metered-network-gate"),
        e(64, 5, Mode.APP, "cdn-probe-no-cache"),
        e(66, 6, Mode.APP, "cdn-probe-no-cache"),
        e(77, 7, Mode.APP, "cdn-probe-no-cache"),
        e(89, 8, Mode.APP, "cdn-probe-no-cache"),
        e(90, 9, Mode.APP, "fastest-edge-selection"),
        e(91, 10, Mode.REJECTED, "owner-deleted-second-source"),
        e(92, 11, Mode.REJECTED, "owner-deleted-second-source"),
        e(93, 12, Mode.REJECTED, "owner-deleted-second-source"),
        e(94, 13, Mode.REJECTED, "owner-deleted-content-steering"),
        e(95, 14, Mode.REJECTED, "owner-deleted-content-steering"),
        e(147, 15, Mode.APP, "fast-zap-manifest-preload"),
        e(148, 16, Mode.REJECTED, "owner-deleted-health-monitoring"),
        e(149, 17, Mode.REJECTED, "owner-deleted-health-monitoring"),
        e(150, 18, Mode.REJECTED, "owner-deleted-health-monitoring"),
        e(151, 19, Mode.REJECTED, "owner-deleted-health-monitoring"),
        e(177, 20, Mode.REJECTED, "owner-deleted-second-source"),
        e(180, 21, Mode.REJECTED, "owner-deleted-interstitials-alerts"),
        e(188, 22, Mode.REJECTED, "owner-deleted-live-edge-resync"),
        e(189, 23, Mode.REJECTED, "owner-deleted-live-edge-resync"),
        e(190, 24, Mode.REJECTED, "owner-deleted-drm-key-handling"),
        e(191, 25, Mode.REJECTED, "owner-deleted-drm-key-handling"),
        e(192, 26, Mode.REJECTED, "owner-deleted-drm-key-handling"),
        e(193, 27, Mode.REJECTED, "owner-deleted-drm-key-handling"),
        e(194, 28, Mode.REJECTED, "owner-deleted-drm-key-handling"),
        e(195, 29, Mode.REJECTED, "owner-deleted-drm-key-handling"),
        e(214, 30, Mode.REJECTED, "owner-deleted-drm-key-handling"),
        e(215, 31, Mode.REJECTED, "owner-deleted-second-source"),
    )

    val ALL_ENTRIES: List<Entry> = ENTRIES + MISSING_ENTRIES

    private val byTechnique: Map<Int, Entry> = ALL_ENTRIES.associateBy { it.technique }

    fun entry(technique: Int): Entry? = byTechnique[technique]

    fun techniques(mode: Mode): Set<Int> =
        ALL_ENTRIES.filter { it.mode == mode }.map { it.technique }.toSet()

    fun isOwnerRejected(technique: Int): Boolean =
        entry(technique)?.mode == Mode.REJECTED

    /** Approved decided techniques: forced on, no user disable path. */
    fun forcedOnTechniques(): Set<Int> = ALL_ENTRIES
        .filter { it.mode != Mode.REJECTED }
        .map { it.technique }.toSet()

    /** One implementation per key, however often the doc repeats it. */
    fun implementationKeys(): Set<String> = ALL_ENTRIES.map { it.implementationKey }.toSet()
}
