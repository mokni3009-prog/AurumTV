package com.aurumtv.app.data

/**
 * Splash routing decision (owner report 2026-12-02): rows alone do
 * not prove a complete library. A failed pre-fix import could leave
 * committed rows while `lastImportAt` stayed null; those rows are
 * unverified and must not open Live TV as if the import succeeded.
 *
 * Live TV opens only when at least one ENABLED profile has both a
 * successful verified import (`lastImportAt != null`) and stored
 * content rows. Everything else routes to AddList/login. No rows are
 * deleted by this decision.
 */
object SplashRouting {

    data class ProfileContentState(
        val enabled: Boolean,
        val lastImportAt: Long?,
        val rowCount: Int,
    )

    fun shouldOpenLiveTv(states: List<ProfileContentState>): Boolean =
        states.any { it.enabled && it.lastImportAt != null && it.rowCount > 0 }

    /** A profile contributes content only after a verified import. */
    fun isVerifiedActive(profile: ProfileEntity): Boolean =
        profile.enabled && profile.lastImportAt != null
}
