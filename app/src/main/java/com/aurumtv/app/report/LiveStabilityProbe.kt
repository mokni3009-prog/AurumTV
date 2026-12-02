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
