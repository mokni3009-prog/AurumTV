package com.aurumtv.app.report

/**
 * Pure screenshot binding rule (unit-tested without Android):
 * attach only when drawn from the reporting activity itself while
 * that activity was current. Anything else attaches none rather
 * than a later/wrong screen.
 */
internal object ScreenshotBinding {
    fun shouldAttach(
        reportingActivity: String?,
        capturedActivity: String?,
        wasCurrentAtCall: Boolean,
    ): Boolean = wasCurrentAtCall && capturedActivity != null &&
        (reportingActivity == null || reportingActivity == capturedActivity)
}
