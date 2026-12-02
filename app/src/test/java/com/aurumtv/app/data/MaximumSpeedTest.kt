package com.aurumtv.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class MaximumSpeedTest {
    @Test
    fun `dispatcher ceilings are raised automatically`() {
        val dispatcher = DnsModule.maximumSpeedDispatcher()
        assertEquals(128, dispatcher.maxRequests)
        assertEquals(32, dispatcher.maxRequestsPerHost)
        assertEquals(32, DnsModule.CONNECTION_POOL_SIZE)
    }
}
