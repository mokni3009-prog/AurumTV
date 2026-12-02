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
     * Audit classification after all owner decisions (2026-12-02).
     * PRESENT = wired app-side. PARTIAL includes app-partial,
     * server-contract and conflicting techniques — never present.
     * MISSING is now empty: every former missing item was decided;
     * approved items are wired app-side where possible and remain
     * PARTIAL where server/device proof is still required.
     */
    val PRESENT: Set<Int> = setOf(1,2,3,9,10,11,12,13,16,18,20,21,22,23,24,26,27,28,32,36,41,42,43,44,46,52,53,54,56,57,58,59,61,62,63,65,67,68,70,81,82,83,85,86,87,96,97,98,100,101,102,105,111,112,122,124,125,128,129,130,131,139,142,143,152,153,154,155,156,157,158,159,160,161,162,163,165,167,168,170,171,173,174,175,181,182,194,196,197,200,201,210,211)
    val PARTIAL: Set<Int> = setOf(4,5,6,7,14,15,30,31,33,34,35,37,38,39,40,45,47,48,49,50,51,55,60,64,66,69,71,72,73,74,75,76,77,79,80,84,88,89,90,91,92,93,94,95,103,104,106,107,108,109,110,113,114,115,116,117,118,119,120,121,123,126,127,132,133,134,135,136,137,138,141,144,145,146,147,148,149,150,151,164,166,169,172,176,177,178,179,180,183,184,185,186,187,188,189,190,191,192,193,195,198,199,202,203,204,205,206,207,208,209,213,214,215,216,217,218)
    val MISSING: Set<Int> = emptySet()
    val OWNER_REJECTED: Set<Int> =
        StabilityDecisionRegistry.techniques(StabilityDecisionRegistry.Mode.REJECTED)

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
            "EXO" -> EngineCoverage.Engine.EXO
            "VLC" -> EngineCoverage.Engine.VLC
            else -> null
        }
        val coveragePartial = if (coverageEngine == null) emptyList() else {
            EngineCoverage.ROWS.filter {
                (if (coverageEngine == EngineCoverage.Engine.EXO) it.exo else it.vlc) ==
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

    /** Generic HLS tag-shape signals; no playlist content leaves. */
    fun onHlsFeatures(
        context: Context,
        features: StabilityMissingPolicy.HlsFeatures,
        engine: String,
    ) {
        if (features.contentSteering) markActive(context, 94, engine)
        if (features.contentSteering) markActive(context, 95, engine)
        if (features.interstitials) markActive(context, 180, engine)
        if (features.programDateTime) markActive(context, 188, engine)
        if (features.aes128) markActive(context, 193, engine)
        if (features.keyRotation) markVerified(context, 193, engine)
        if (features.keyPreloadHint) markVerified(context, 194, engine)
        if (features.partialSegments) {
            // Rejected partials are stripped by the parser; seeing
            // them here means detection worked, not a failure.
            markActive(context, 20, engine)
        }
    }

    /**
     * Healthy live sample proves only the grouped live path is
     * running. It does not verify any single technique.
     */
    @Synchronized
    fun onHealthyLiveSample() {
        val now = nowMs()
        for (n in PRESENT) {
            val state = core.state(n) ?: continue
            if (state.status == Status.ARMED) {
                core.record(n, Status.ACTIVE, state.engine, "active", now)
            }
        }
    }

    /** Stall watchdog firing verifies the detector techniques. */
    @Synchronized
    fun onStall(context: Context, engine: String) {
        for (n in listOf(44, 182)) markVerified(context, n, engine)
    }

    /**
     * Ladder exhausted because the source/network failed: recovery
     * (59) ran as designed and engine switching (61) is not
     * applicable in selected-engine-only mode. Neither is a broken
     * feature, so no feature-error report is sent; the engine-failure
     * and giveup reports already carry the incident.
     */
    fun onGiveUp(context: Context, engine: String) {
        val now = nowMs()
        core.record(59, Status.ACTIVE, engine, "ladder-exhausted-source-failure", now)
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
