package com.goldsky.ssp.feature.retail.dine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanReminderTest {
    @Test fun nothingWaitingLongEnough() {
        assertFalse(scanReminderDue(emptyList(), 0, 1_000_000))
        assertFalse(scanReminderDue(listOf(1_000_000L), 0, 1_000_000 + REMIND_AFTER_MS - 1))
    }

    @Test fun waitedTwoMinutesThenEveryThirtySeconds() {
        val since = listOf(0L)
        assertTrue(scanReminderDue(since, 0, REMIND_AFTER_MS))
        assertFalse(scanReminderDue(since, REMIND_AFTER_MS, REMIND_AFTER_MS + REMIND_EVERY_MS - 1))
        assertTrue(scanReminderDue(since, REMIND_AFTER_MS, REMIND_AFTER_MS + REMIND_EVERY_MS))
    }

    @Test fun oneOldOrderAmongNewOnes() {
        assertTrue(scanReminderDue(listOf(500_000L, 0L), 0, REMIND_AFTER_MS + 1))
    }
}
