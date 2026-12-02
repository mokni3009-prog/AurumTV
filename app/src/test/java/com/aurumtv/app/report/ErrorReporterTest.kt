package com.aurumtv.app.report

import com.aurumtv.app.BuildConfig

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorReporterTest {

    @Test
    fun `endpoint includes report route`() {
        assertTrue(ErrorReporter.REPORT_ENDPOINT_URL.endsWith("/report"))
    }

    @Test
    fun `temporary dev screenshot flag is enabled`() {
        assertTrue(BuildConfig.DEV_ERROR_SCREENSHOT)
    }

    @Test
    fun `safe stack trace omits exception message`() {
        val throwable = IllegalStateException(
            "private playlist details must never be reported",
        )
        val stack = ErrorReporter.safeStackTrace(throwable)
        assertTrue(stack.contains("IllegalStateException"))
        assertFalse(stack.contains("private playlist details"))
    }
}
