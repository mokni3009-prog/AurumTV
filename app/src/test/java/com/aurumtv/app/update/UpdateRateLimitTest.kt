package com.aurumtv.app.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRateLimitTest {

    @Test
    fun `github rate limiting is not an app error`() {
        // 403 = primary unauthenticated limit, 429 = secondary limit.
        // Neither may produce an error report or a red self-test.
        assertTrue(UpdateChecker.isRateLimited(403))
        assertTrue(UpdateChecker.isRateLimited(429))
    }

    @Test
    fun `other statuses are not rate limiting`() {
        assertFalse(UpdateChecker.isRateLimited(200))
        assertFalse(UpdateChecker.isRateLimited(404))
        assertFalse(UpdateChecker.isRateLimited(500))
        assertFalse(UpdateChecker.isRateLimited(884))
    }
}
