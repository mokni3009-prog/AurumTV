package com.aurumtv.app.ui

/**
 * Pure expected-vs-actual UI movement checks.
 *
 * Values are generic technical enums/states only. Callers must never pass
 * names, titles, search text, input, URLs, credentials, or account data.
 */
object UiMovementMonitor {

    data class Anomaly(
        val area: String,
        val operation: String,
        val action: String,
        val expected: String,
        val actual: String,
    )

    fun anomaly(
        area: String,
        operation: String,
        action: String,
        expected: String,
        actual: String,
    ): Anomaly? = if (expected == actual) {
        null
    } else {
        Anomaly(area, operation, action, expected, actual)
    }

    fun sidebarState(
        action: String,
        expectedCollapsed: Boolean,
        actualCollapsed: Boolean,
    ): Anomaly? = anomaly(
        area = "sidebar",
        operation = "sidebar-state-mismatch",
        action = action,
        expected = if (expectedCollapsed) "collapsed" else "expanded",
        actual = if (actualCollapsed) "collapsed" else "expanded",
    )

    fun sidebarHighlight(expected: String, actual: String?): Anomaly? = anomaly(
        area = "sidebar",
        operation = "sidebar-highlight-mismatch",
        action = "highlight",
        expected = expected,
        actual = actual ?: "none",
    )

    fun destination(expected: String, actual: String?): Anomaly? = anomaly(
        area = "navigation",
        operation = "wrong-destination",
        action = "section-tap",
        expected = expected,
        actual = actual ?: "none",
    )

    fun button(action: String, expected: String, actual: String): Anomaly? = anomaly(
        area = "button",
        operation = "button-outcome-mismatch",
        action = action,
        expected = expected,
        actual = actual,
    )

    fun list(action: String, expected: String, actual: String): Anomaly? = anomaly(
        area = "list",
        operation = "list-outcome-mismatch",
        action = action,
        expected = expected,
        actual = actual,
    )

    fun screen(action: String, expected: String, actual: String): Anomaly? = anomaly(
        area = "screen",
        operation = "screen-state-mismatch",
        action = action,
        expected = expected,
        actual = actual,
    )
}
