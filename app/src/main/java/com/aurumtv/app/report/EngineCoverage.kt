package com.aurumtv.app.report

/**
 * Per-engine coverage audit for the owner rule that both engines
 * serve approved stability and image-quality features.
 *
 * This is an honesty registry, not a parity claim:
 * - SHARED: controller/network/app-side support serves both engines.
 * - ENGINE: wired in that engine, still partial until phone proof.
 * - PARTIAL: engine/server/device cannot truly guarantee it.
 * - REJECTED: owner rejected it; it must stay off in both engines.
 */
object EngineCoverage {

    enum class Engine { EXO, VLC }
    enum class Coverage { SHARED, ENGINE, PARTIAL, REJECTED }

    data class Row(
        val key: String,
        val exo: Coverage,
        val vlc: Coverage,
        val note: String,
    )

    val ROWS: List<Row> = listOf(
        Row("stability-forced-on-selected-engine", Coverage.SHARED, Coverage.SHARED, "forced-on settings in selected engine; no AUTO"),
        Row("error-catcher-stability", Coverage.SHARED, Coverage.SHARED, "per-feature monitor with engine field"),
        Row("adjacent-preload-fast-zap", Coverage.PARTIAL, Coverage.PARTIAL, "retained; direct egress suspended pending proxy"),
        Row("smart-prefetch-metered-gate", Coverage.PARTIAL, Coverage.PARTIAL, "retained; direct egress suspended pending proxy"),
        Row("cdn-probe-fastest-edge", Coverage.PARTIAL, Coverage.PARTIAL, "retained; no direct probe pending proxy"),
        Row("alternate-hls-ts-host-origin", Coverage.SHARED, Coverage.SHARED, "L3 same channel, another enabled profile"),
        Row("hls-feature-detection", Coverage.SHARED, Coverage.SHARED, "manifest tag-shape detection"),
        Row("key-reachability-refetch", Coverage.PARTIAL, Coverage.PARTIAL, "retained; no direct key check pending proxy"),
        Row("ll-hls-blocking-delta", Coverage.ENGINE, Coverage.PARTIAL, "Exo parser retains; VLC native partial"),
        Row("ll-hls-partial-rejected", Coverage.REJECTED, Coverage.REJECTED, "partial segments stripped/rejected"),
        Row("drm-widevine-rotation-renewal-recovery", Coverage.ENGINE, Coverage.PARTIAL, "Exo DRM session; VLC no equivalent guarantee"),
        Row("video-tunnelling", Coverage.ENGINE, Coverage.PARTIAL, "Exo TV-only conditional; VLC no tunnelling API"),
        Row("quic-doh-only", Coverage.PARTIAL, Coverage.PARTIAL, "DoH only; QUIC partial, VLC DNS is system DNS"),
        Row("cmcd-stream-server-only", Coverage.PARTIAL, Coverage.PARTIAL, "retained; no CMCD/session id sent direct"),
        Row("stats-download-buffer-dropped-resolution", Coverage.ENGINE, Coverage.ENGINE, "measured where engine exposes it; -1 otherwise"),
        Row("live-edge-resync", Coverage.ENGINE, Coverage.PARTIAL, "Exo live offset; VLC live caching only"),
        Row("protocol-selected-engine-only", Coverage.PARTIAL, Coverage.PARTIAL, "selected engine only; WebRTC not attempted direct pending proxy"),
        Row("hw-decode-sw-fallback", Coverage.ENGINE, Coverage.ENGINE, "both request HW with fallback"),
        Row("maximum-quality-no-cap", Coverage.ENGINE, Coverage.ENGINE, "highest rendition, no resolution cap"),
        Row("volume-boost-always", Coverage.ENGINE, Coverage.ENGINE, "Exo gain stage; VLC 0..200 volume"),
        Row("subtitles", Coverage.ENGINE, Coverage.ENGINE, "Exo overlay; VLC native spu"),
        Row("buffer-cache-live-latency", Coverage.ENGINE, Coverage.ENGINE, "LoadControl vs network/live caching"),
        Row("image-hdr-native-fallback", Coverage.PARTIAL, Coverage.PARTIAL, "native passthrough, device dependent"),
        Row("image-format-monitor", Coverage.ENGINE, Coverage.ENGINE, "generic width/height/fps/HDR signal"),
        Row("image-deinterlace", Coverage.PARTIAL, Coverage.ENGINE, "Exo native; VLC yadif locked auto"),
        Row("image-frame-rate-matching", Coverage.SHARED, Coverage.SHARED, "activity display-mode choice"),
        Row("image-libplacebo-ai-memc-llhls-two-mode", Coverage.PARTIAL, Coverage.PARTIAL, "native fallback only by owner ruling"),
        Row("image-scaling-gpu-surface", Coverage.PARTIAL, Coverage.PARTIAL, "SurfaceView native scaling"),
        Row("maximum-internet-speed", Coverage.SHARED, Coverage.SHARED, "forced max buffer, no bitrate cap, raised dispatcher/pool"),
    )

    fun coverage(engine: Engine, key: String): Coverage? =
        ROWS.firstOrNull { it.key == key }?.let {
            if (engine == Engine.EXO) it.exo else it.vlc
        }

    fun counts(engine: Engine): Map<Coverage, Int> =
        Coverage.entries.associateWith { coverage ->
            ROWS.count {
                (if (engine == Engine.EXO) it.exo else it.vlc) == coverage
            }
        }
}
