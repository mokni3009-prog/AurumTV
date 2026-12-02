package com.aurumtv.app.report

import android.content.Context
import com.aurumtv.app.player.StabilityMissingPolicy

/**
 * Live stability verification + per-feature monitor (owner orders
 * 2026-12-02): every approved stream-stability feature is armed
 * automatically, cannot be disabled by the user, and any observed
 * failure is reported immediately with its time.
 *
 * Honesty rules:
 * - All 218 techniques have a state slot with timestamps:
 *   ARMED / ACTIVE / VERIFIED / FAILED / NOT_APPLICABLE.
 * - VERIFIED only on a direct observable signal for that exact
 *   technique. Group health never fake-verifies individual items.
 * - Owner-rejected techniques are NOT_APPLICABLE and are never
 *   reported as broken approved features.
 * - Reports carry feature ID + status + engine + event time only.
 *   No URL, host, name, account or user data, ever.
 * - Deduplication key is feature+status+engine+detail, so distinct
 *   failures are never hidden by an earlier different failure.
 */
object LiveStabilityProbe {

    enum class Status { ARMED, ACTIVE, VERIFIED, FAILED, NOT_APPLICABLE }

    data class FeatureState(
        val status: Status,
        val armedAtMs: Long = 0L,
        val activeAtMs: Long = 0L,
        val verifiedAtMs: Long = 0L,
        val failedAtMs: Long = 0L,
        val lastEventAtMs: Long = 0L,
        val engine: String = "none",
        val detail: String = "",
    )

    /** Pure monitor core, unit-tested without Android. */
    class MonitorCore(
        private val rejected: Set<Int>,
    ) {
        private val states = HashMap<Int, FeatureState>().apply {
            for (n in 1..218) {
                put(
                    n,
                    FeatureState(
                        if (n in rejected) Status.NOT_APPLICABLE else Status.ARMED,
                    ),
                )
            }
        }
        private val reported = HashSet<String>()

        @Synchronized
        fun record(
            technique: Int,
            status: Status,
            engine: String,
            detail: String,
            nowMs: Long,
        ): Boolean {
            if (technique !in 1..218 || technique in rejected) return false
            val old = states.getValue(technique)
            states[technique] = old.copy(
                status = status,
                armedAtMs = if (status == Status.ARMED && old.armedAtMs == 0L) {
                    nowMs
                } else old.armedAtMs,
                activeAtMs = if (status == Status.ACTIVE) nowMs else old.activeAtMs,
                verifiedAtMs = if (status == Status.VERIFIED) {
                    nowMs
                } else old.verifiedAtMs,
                failedAtMs = if (status == Status.FAILED) nowMs else old.failedAtMs,
                lastEventAtMs = nowMs,
                engine = engine,
                detail = detail,
            )
            if (status != Status.FAILED) return false
            val fingerprint = "$technique|${status.name}|$engine|$detail"
            return reported.add(fingerprint)
        }

        @Synchronized
        fun state(technique: Int): FeatureState? = states[technique]

        @Synchronized
        fun counts(): Map<Status, Int> =
            Status.entries.associateWith { s ->
                states.values.count { it.status == s }
            }
    }

    /**
     * Audit classification after all owner decisions (2026-12-02,
     * including the feature-by-feature deletions). PRESENT = wired
     * app-side (71). PARTIAL = app-partial / server-contract (58),
     * never present. OWNER_REJECTED = owner-deleted/rejected (89).
     * MISSING is empty. 71 + 58 + 89 = 218.
     */
    val PRESENT: Set<Int> = setOf(9,10,11,12,13,14,15,16,18,22,24,26,27,28,32,43,46,52,56,57,58,63,64,66,70,77,81,82,83,87,89,90,96,97,98,102,105,111,112,122,124,125,128,129,130,131,139,142,143,147,152,153,155,156,158,160,162,163,165,168,170,171,173,174,175,196,197,200,201,210,211)
    val PARTIAL: Set<Int> = setOf(30,31,33,34,35,37,38,39,45,50,55,62,72,75,80,84,88,103,104,106,107,109,113,114,115,116,117,118,119,120,121,126,127,141,144,145,146,164,166,172,176,178,179,183,184,185,186,187,198,199,206,207,208,209,213,216,217,218)
    val MISSING: Set<Int> = emptySet()
    val OWNER_REJECTED: Set<Int> =
        StabilityDecisionRegistry.techniques(StabilityDecisionRegistry.Mode.REJECTED) +
            setOf(1,2,3,4,5,6,7,23,36,40,41,42,44,47,48,49,51,53,54,59,60,61,65,67,68,69,71,73,74,76,79,85,86,108,123,132,133,134,135,136,137,138,154,157,159,161,167,169,180,182,202,203,204,205)

    /** Backwards-compatible name for older tests/callers. */
    val NOT_APPLICABLE_OR_CONFLICT: Set<Int> get() = OWNER_REJECTED

    private val core = MonitorCore(OWNER_REJECTED)

    /** Injectable clock for tests; production uses wall time. */
    @Volatile internal var nowMs: () -> Long = System::currentTimeMillis

    fun stateOf(technique: Int): FeatureState? = core.state(technique)

    fun statusOf(featureId: String): Status? =
        featureId.removePrefix("stability-").toIntOrNull()
            ?.let { core.state(it)?.status }

    fun counts(): Map<Status, Int> = core.counts()

    /**
     * Playback start arms every approved feature automatically.
     * Partial/server/conflicting decided items are reported once per
     * distinct status+engine with event time — not as present and
     * not as owner-rejected failures.
     */
    @Synchronized
    fun onPlaybackStart(context: Context, engine: String, isLive: Boolean) {
        val now = nowMs()
        for (n in 1..218) {
            if (n !in OWNER_REJECTED) {
                core.record(n, Status.ARMED, engine, "armed", now)
            }
        }
        // Partial/server-contract/coverage states are known audit
        // classifications, not observed failures. One aggregated
        // informational status per engine per process (counts +
        // generic IDs, no screenshot) preserves owner monitoring
        // without flooding; FAILED reports immediately via markFailed.
        reportAggregateOnce(context, engine, now)
    }

    private val reportedAggregates = HashSet<String>()

    /** Pure aggregate spec, unit-tested: counts + generic IDs only. */
    internal fun aggregateExtra(engine: String, nowMs: Long): Map<String, String> {
        val partial = mutableListOf<Int>()
        val server = mutableListOf<Int>()
        val conflicting = mutableListOf<Int>()
        for (entry in StabilityDecisionRegistry.ALL_ENTRIES) {
            when (entry.mode) {
                StabilityDecisionRegistry.Mode.APP_PARTIAL -> partial += entry.technique
                StabilityDecisionRegistry.Mode.SERVER_CONTRACT -> server += entry.technique
                StabilityDecisionRegistry.Mode.CONFLICTING -> conflicting += entry.technique
                else -> Unit
            }
        }
        val coverageEngine = when (engine) {
            "MPV" -> EngineCoverage.Engine.MPV
            "VLC" -> EngineCoverage.Engine.VLC
            "EXO" -> EngineCoverage.Engine.EXO
            else -> null
        }
        val coveragePartial = if (coverageEngine == null) emptyList() else {
            EngineCoverage.ROWS.filter {
                (when (coverageEngine) {
                    EngineCoverage.Engine.MPV -> it.mpv
                    EngineCoverage.Engine.VLC -> it.vlc
                    EngineCoverage.Engine.EXO -> it.exo
                }) ==
                    EngineCoverage.Coverage.PARTIAL
            }.map { it.key }
        }
        return mapOf(
            "engine" to engine,
            "status" to "partial-aggregate",
            "partialCount" to partial.size.toString(),
            "serverContractCount" to server.size.toString(),
            "conflictingCount" to conflicting.size.toString(),
            "coveragePartialCount" to coveragePartial.size.toString(),
            "partialIds" to partial.joinToString(","),
            "serverContractIds" to server.joinToString(","),
            "conflictingIds" to conflicting.joinToString(","),
            "coveragePartialIds" to coveragePartial.joinToString(","),
            "eventTimeMs" to nowMs.toString(),
        )
    }

    @Synchronized
    private fun reportAggregateOnce(context: Context, engine: String, nowMs: Long) {
        if (!reportedAggregates.add(engine)) return
        ErrorReporter.reportTechnical(
            context, ErrorReporter.TYPE_STABILITY_STATUS,
            "playback", "stability-status-aggregate",
            aggregateExtra(engine, nowMs),
            attachScreenshot = false,
        )
    }

    fun markActive(context: Context, technique: Int, engine: String) {
        core.record(technique, Status.ACTIVE, engine, "active", nowMs())
    }

    fun markVerified(context: Context, technique: Int, engine: String) {
        core.record(technique, Status.VERIFIED, engine, "verified", nowMs())
    }

    /** Immediate generic report on an observed approved failure. */
    fun markFailed(
        context: Context,
        technique: Int,
        engine: String,
        detail: String,
    ) {
        val now = nowMs()
        val shouldReport = core.record(
            technique, Status.FAILED, engine, detail, now,
        )
        if (shouldReport) reportFailure(context, technique, "failed", engine, detail, now)
    }




    /**
     * Recovery exhausted because the source/network failed: recovery
     * (59) ran as designed and engine switching (61) is not
     * applicable in selected-engine-only mode. Neither is a broken
     * feature, so no feature-error report is sent; the engine-failure
     * and giveup reports already carry the incident.
     */
    fun onGiveUp(context: Context, engine: String) {
        val now = nowMs()
        core.record(59, Status.ACTIVE, engine, "recovery-exhausted-source-failure", now)
        core.record(61, Status.NOT_APPLICABLE, engine, "selected-engine-only", now)
    }

    /** Audio without a rendered video frame. */
    fun onAudioOnly(context: Context, engine: String) {
        markFailed(context, 122, engine, "no-rendered-video-frame")
        markFailed(context, 196, engine, "no-rendered-video-frame")
    }

    private fun reportFailure(
        context: Context,
        technique: Int,
        status: String,
        engine: String,
        detail: String,
        nowMs: Long,
    ) {
        val id = "stability-%03d".format(technique)
        val counts = counts()
        // One report per distinct technique failure. Previously the
        // same failure was sent twice (feature-error plus a second
        // playback-error), inflating every batch.
        ErrorReporter.reportFeatureFailure(
            context, id, status,
            mapOf(
                "verified" to (counts[Status.VERIFIED] ?: 0),
                "active" to (counts[Status.ACTIVE] ?: 0),
                "failed" to (counts[Status.FAILED] ?: 0),
            ),
            mapOf(
                "engine" to engine,
                "detail" to detail,
                "eventTimeMs" to nowMs.toString(),
            ),
        )
    }
}
