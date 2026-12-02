package com.aurumtv.app.report

/**
 * Owner decisions for the 43 N/A-or-conflict stability techniques
 * plus the 31 missing-feature decisions (2026-12-02). Duplicates
 * share one implementation key and are
 * implemented once. This registry is the honesty boundary: a YES for
 * a provider/server technique is recorded as SERVER_CONTRACT or
 * APP_PARTIAL, never as an APK-present feature. Final owner rulings:
 * DoH only (QUIC partial, no system-DNS exception); tunnelling is
 * TV-only and off above 100% gain or with subtitles selected.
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
        e(20, 4, Mode.APP, "ll-hls-blocking-reload"),
        e(21, 5, Mode.APP, "ll-hls-delta-updates"),
        e(22, 6, Mode.APP, "ll-dash-cmaf-chunked"),
        e(28, 7, Mode.APP, "cmaf-unified"),
        e(29, 8, Mode.REJECTED, "avoid-raw-ts"),
        e(30, 9, Mode.APP_PARTIAL, "rtmp-ingestion"),
        e(31, 10, Mode.APP_PARTIAL, "srt-ingestion"),
        e(33, 11, Mode.APP_PARTIAL, "webrtc"),
        e(34, 12, Mode.APP_PARTIAL, "moq"),
        e(35, 13, Mode.APP_PARTIAL, "hesp"),
        e(51, 14, Mode.APP_PARTIAL, "scripted-stream-alerts"),
        e(55, 15, Mode.SERVER_CONTRACT, "server-script"),
        e(73, 16, Mode.APP_PARTIAL, "scripted-stream-alerts"),
        e(78, 17, Mode.REJECTED, "scripted-stream-alerts"),
        e(99, 18, Mode.REJECTED, "ll-hls-partial-segments"),
        e(100, 19, Mode.APP, "ll-hls-blocking-reload"),
        e(101, 20, Mode.APP, "ll-hls-delta-updates"),
        e(106, 21, Mode.SERVER_CONTRACT, "panel-role-split"),
        e(107, 22, Mode.SERVER_CONTRACT, "panel-resource-sizing"),
        e(108, 23, Mode.SERVER_CONTRACT, "transcoding-when-needed"),
        e(109, 24, Mode.SERVER_CONTRACT, "connection-collision"),
        e(110, 25, Mode.SERVER_CONTRACT, "popular-channels-always-on"),
        // Decision 26 rejects VVC *exclusion*: attempt VVC where the
        // engine/device supports it, with honest fallback.
        e(119, 26, Mode.APP_PARTIAL, "vvc-support"),
        e(123, 27, Mode.APP_PARTIAL, "video-tunnelling-tv-conditional"),
        e(140, 28, Mode.REJECTED, "external-rum"),
        e(141, 29, Mode.APP_PARTIAL, "cmcd-no-session-id-pending-proxy"),
        e(181, 30, Mode.APP, "decoder-prewarming"),
        e(184, 31, Mode.APP_PARTIAL, "disjoint-stream-progression"),
        e(185, 32, Mode.APP_PARTIAL, "dynamic-scheduling"),
        e(202, 33, Mode.APP_PARTIAL, "quic-doh-only-partial"),
        e(203, 34, Mode.APP_PARTIAL, "quic-doh-only-partial"),
        e(204, 35, Mode.APP_PARTIAL, "early-cronet-init"),
        e(205, 36, Mode.APP_PARTIAL, "multipath-quic-mptcp"),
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
        e(14, 1, Mode.APP_PARTIAL, "adjacent-channel-preload"),
        e(15, 2, Mode.APP_PARTIAL, "smart-segment-prefetch"),
        e(25, 3, Mode.REJECTED, "optional-low-latency-mode"),
        e(63, 4, Mode.APP, "metered-network-gate"),
        e(64, 5, Mode.APP_PARTIAL, "cdn-probe-no-cache"),
        e(66, 6, Mode.APP_PARTIAL, "cdn-probe-no-cache"),
        e(77, 7, Mode.APP_PARTIAL, "cdn-probe-no-cache"),
        e(89, 8, Mode.APP_PARTIAL, "cdn-probe-no-cache"),
        e(90, 9, Mode.APP_PARTIAL, "fastest-edge-selection"),
        e(91, 10, Mode.APP_PARTIAL, "alternate-hls-link"),
        e(92, 11, Mode.APP_PARTIAL, "alternate-ts-link"),
        e(93, 12, Mode.APP_PARTIAL, "alternate-host"),
        e(94, 13, Mode.APP_PARTIAL, "hls-content-steering"),
        e(95, 14, Mode.APP_PARTIAL, "pathway-cloning"),
        e(147, 15, Mode.APP_PARTIAL, "fast-zap-manifest-preload"),
        e(148, 16, Mode.APP_PARTIAL, "stats-download-speed"),
        e(149, 17, Mode.APP_PARTIAL, "stats-buffer"),
        e(150, 18, Mode.APP_PARTIAL, "stats-dropped-frames"),
        e(151, 19, Mode.APP_PARTIAL, "stats-resolution"),
        e(177, 20, Mode.APP_PARTIAL, "client-cdn-url-rewrite"),
        e(180, 21, Mode.APP_PARTIAL, "hls-interstitials"),
        e(188, 22, Mode.APP_PARTIAL, "live-edge-pdt-ntp"),
        e(189, 23, Mode.APP_PARTIAL, "live-edge-resync"),
        e(190, 24, Mode.APP_PARTIAL, "widevine-key-rotation"),
        e(191, 25, Mode.APP_PARTIAL, "drm-license-pre-renewal"),
        e(192, 26, Mode.APP_PARTIAL, "drm-session-recovery"),
        e(193, 27, Mode.APP_PARTIAL, "hls-aes128-key-rotation"),
        e(194, 28, Mode.APP, "hls-key-preload-hint"),
        e(195, 29, Mode.APP_PARTIAL, "independent-key-refetch"),
        e(214, 30, Mode.APP_PARTIAL, "key-reachability-check"),
        e(215, 31, Mode.APP_PARTIAL, "aligned-alternate-origins"),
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
