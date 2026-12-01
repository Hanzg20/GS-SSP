package com.goldsky.ssp.payment

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRefreshTest {
    private val min = 60_000L
    private val issued = 1_796_145_271_000L
    private val expires = issued + 60 * min

    @Test fun `left to the SDK while its own refresh isn't late`() {
        assertFalse(refreshDue(expires, issued, null))
        assertFalse(refreshDue(expires, issued + 48 * min, null))   // the SDK's own turn
        assertFalse(refreshDue(expires, issued + 55 * min, null))
    }

    @Test fun `refreshed when the SDK is late, also hours after it ran out`() {
        assertTrue(refreshDue(expires, issued + 56 * min, null))
        assertTrue(refreshDue(expires, issued + 108 * min, null))   // the tablet, 2026-12-01 14:02
        assertTrue(refreshDue(expires, issued + 13 * 60 * min, 12 * 60 * min))
    }

    @Test fun `not tried again at once after a failure`() {
        assertFalse(refreshDue(expires, issued + 108 * min, 0))
        assertFalse(refreshDue(expires, issued + 108 * min, REFRESH_AGAIN_MS - 1))
        assertTrue(refreshDue(expires, issued + 108 * min, REFRESH_AGAIN_MS))
    }

    @Test fun `a new token is left alone`() {
        val now = issued + 108 * min
        assertFalse(refreshDue(now + 60 * min, now + 1_000, REFRESH_AGAIN_MS))
    }
}
