package com.aurumtv.app.report

/**
 * Per-engine coverage audit for the owner rule that all three engines
 * serve approved stability features.
 *
 * This is an honesty registry, not a parity claim:
 * - SHARED: controller/network/app-side support serves both engines.
 * - ENGINE: wired in that engine, still partial until phone proof.
 * - PARTIAL: engine/server/device cannot truly guarantee it.
 * - REJECTED: owner rejected it; it must stay off in both engines.
 */
object EngineCoverage {

    enum class Engine { MPV, VLC, EXO }
    enum class Coverage { SHARED, ENGINE, PARTIAL, REJECTED }

    data class Row(
        val key: String,
        val mpv: Coverage,
        val vlc: Coverage,
        val exo: Coverage,
        val note: String,
    )

    val ROWS: List<Row> = listOf(
        Row("stability-forced-on-selected-engine", Coverage.SHARED, Coverage.SHARED, Coverage.SHARED, "forced-on settings in selected engine; no automatic switching"),
        Row("error-catcher-stability", Coverage.SHARED, Coverage.SHARED, Coverage.SHARED, "per-feature monitor with engine field"),
        Row("adjacent-preload-fast-zap", Coverage.SHARED, Coverage.SHARED, Coverage.SHARED, "active; sequential bounded prefetch, metered gate"),
        Row("smart-prefetch-metered-gate", Coverage.SHARED, Coverage.SHARED, Coverage.SHARED, "active; metered/low-memory gate"),
        Row("cdn-probe-fastest-edge", Coverage.SHARED, Coverage.SHARED, Coverage.SHARED, "active; sequential bounded probe"),
        Row("ll-hls-blocking-delta", Coverage.REJECTED, Coverage.REJECTED, Coverage.REJECTED, "owner deleted LL-HLS; code erased"),
        Row("ll-hls-partial-rejected", Coverage.REJECTED, Coverage.REJECTED, Coverage.REJECTED, "partial segments stripped/rejected"),
        Row("cmcd-stream-server-only", Coverage.PARTIAL, Coverage.PARTIAL, Coverage.PARTIAL, "retained; no CMCD/session id sent direct"),
        Row("protocol-selected-engine-only", Coverage.PARTIAL, Coverage.PARTIAL, Coverage.PARTIAL, "selected engine only; WebRTC not attempted direct pending proxy"),
        Row("subtitles", Coverage.ENGINE, Coverage.ENGINE, Coverage.ENGINE, "mpv native subs; VLC native spu; Exo overlay"),
        Row("buffer-cache-live-latency", Coverage.ENGINE, Coverage.ENGINE, Coverage.ENGINE, "mpv cache vs VLC caching vs LoadControl"),
    )

    fun coverage(engine: Engine, key: String): Coverage? =
        ROWS.firstOrNull { it.key == key }?.let {
            when (engine) {
                Engine.MPV -> it.mpv
                Engine.VLC -> it.vlc
                Engine.EXO -> it.exo
            }
        }

    fun counts(engine: Engine): Map<Coverage, Int> =
        Coverage.entries.associateWith { coverage ->
            ROWS.count {
                (when (engine) {
                    Engine.MPV -> it.mpv
                    Engine.VLC -> it.vlc
                    Engine.EXO -> it.exo
                }) == coverage
            }
        }
}
