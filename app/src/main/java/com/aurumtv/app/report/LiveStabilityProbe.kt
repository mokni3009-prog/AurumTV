package com.aurumtv.app.report

import android.content.Context

/**
 * Live stability verification (owner order 2026-12-02): during live
 * streaming the error catcher checks that the stability techniques
 * actually work and reports any that fail.
 *
 * Honesty rules:
 * - All 218 techniques have a status slot: ARMED (present in code,
 *   not yet observed this session), ACTIVE (the playback path they
 *   belong to is running), VERIFIED (an observable live signal proved
 *   this exact technique), FAILED (an observable live signal proved
 *   it did not work), NOT_APPLICABLE (conditional technique whose
 *   condition is absent — only set where the condition is knowable).
 * - VERIFIED is claimed only for techniques with a direct observable
 *   signal (stall detector sampling, circuit breaker state,
 *   diagnostics reporting). Engine-internal techniques without an
 *   exposed signal stay ARMED/ACTIVE — never fake-passed.
 * - A FAILED technique sends one generic report per process session:
 *   feature ID + status + engine name only. No user data, ever.
 */
object LiveStabilityProbe {

    enum class Status { ARMED, ACTIVE, VERIFIED, FAILED, NOT_APPLICABLE }

    private val statuses = HashMap<String, Status>().apply {
        for (n in 1..218) put("stability-%03d".format(n), Status.ARMED)
    }
    private val reportedFailures = HashSet<String>()

    /** Audit registry 2026-12-02: every technique classified. */
    val PRESENT: Set<Int> = setOf(1,2,3,9,10,11,12,13,16,18,23,24,26,27,32,36,41,42,43,44,46,52,53,54,56,57,58,59,61,62,65,67,68,70,81,82,83,85,86,87,96,97,98,102,105,111,112,122,124,125,128,129,130,131,139,142,143,152,153,154,155,156,157,158,159,160,161,162,163,165,167,168,170,171,173,174,175,182,196,197,200,201,210,211)
    val PARTIAL: Set<Int> = setOf(4,5,6,7,37,38,39,40,45,47,48,49,50,60,69,71,72,74,75,76,79,80,84,88,103,104,113,114,115,116,117,118,120,121,126,127,132,133,134,135,136,137,138,144,145,146,164,166,169,172,176,178,179,183,186,187,198,199,213,216)
    val MISSING: Set<Int> = setOf(14,15,25,63,64,66,77,89,90,91,92,93,94,95,147,148,149,150,151,177,180,188,189,190,191,192,193,194,195,214,215)
    val NOT_APPLICABLE_OR_CONFLICT: Set<Int> = setOf(8,17,19,20,21,22,28,29,30,31,33,34,35,51,55,73,78,99,100,101,106,107,108,109,110,119,123,140,141,181,184,185,202,203,204,205,206,207,208,209,212,217,218)

    private var auditReported: Boolean = false

    @Synchronized
    fun onPlaybackStart(context: Context, engine: String, isLive: Boolean) {
        if (auditReported) return
        auditReported = true
        for (n in MISSING) fail(context, n, "missing", engine)
        for (n in NOT_APPLICABLE_OR_CONFLICT) {
            fail(context, n, "not-applicable-or-conflict", engine)
        }
    }

    fun statusOf(featureId: String): Status? = statuses[featureId]

    fun counts(): Map<Status, Int> =
        Status.entries.associateWith { s -> statuses.values.count { it == s } }

    /**
     * Healthy live sample: position advancing while Playing. This
     * proves the live path is ACTIVE as a group; it does not verify
     * any single technique (absence of a trigger is never a pass).
     */
    @Synchronized
    fun onHealthyLiveSample() {
        for ((id, status) in statuses) {
            if (status == Status.ARMED) statuses[id] = Status.ACTIVE
        }
    }

    /**
     * Stall watchdog verdict: the detector firing VERIFIES the
     * detector techniques (44/182); the stream failure itself is
     * reported by the existing engine-hang report.
     */
    @Synchronized
    fun onStall(context: Context, engine: String) {
        for (n in listOf(44, 182)) {
            statuses["stability-%03d".format(n)] = Status.VERIFIED
        }
    }

    /** Ladder exhausted: engine-switch recovery (59/61) failed. */
    fun onGiveUp(context: Context, engine: String) {
        fail(context, 59, "failed", engine)
        fail(context, 61, "failed", engine)
    }

    /** Audio without a rendered video frame: surface/frame failed. */
    fun onAudioOnly(context: Context, engine: String) {
        fail(context, 122, "failed", engine)
        fail(context, 196, "failed", engine)
    }

    @Synchronized
    private fun fail(context: Context, technique: Int, status: String, engine: String) {
        val id = "stability-%03d".format(technique)
        statuses[id] = Status.FAILED
        if (!reportedFailures.add(id)) return
        val counts = counts()
        ErrorReporter.reportFeatureFailure(
            context, id, status,
            mapOf(
                "verified" to (counts[Status.VERIFIED] ?: 0),
                "active" to (counts[Status.ACTIVE] ?: 0),
                "failed" to (counts[Status.FAILED] ?: 0),
            ),
        )
        ErrorReporter.reportTechnical(
            context, ErrorReporter.TYPE_PLAYBACK_ERROR,
            "playback", "stability-technique-failed",
            mapOf("featureId" to id, "status" to status, "engine" to engine),
        )
    }
}
