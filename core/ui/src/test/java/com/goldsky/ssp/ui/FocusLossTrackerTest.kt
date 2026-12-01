package com.goldsky.ssp.ui

import com.goldsky.ssp.ui.FocusLossTracker.Change
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FocusLossTrackerTest {
    private val t = FocusLossTracker(10_000)

    @Test
    fun reportsALongLossOnceThenTheReturn() {
        assertNull(t.update(false, 0))
        assertNull(t.update(false, 9_999))
        assertEquals(Change.LOST, t.update(false, 10_000))
        assertNull(t.update(false, 60_000))
        assertEquals(Change.BACK, t.update(true, 61_000))
        assertNull(t.update(true, 62_000))
    }

    @Test
    fun shortLossesAreNeverReportedAndDoNotAddUp() {
        assertNull(t.update(false, 0))
        assertNull(t.update(true, 8_000))
        assertNull(t.update(false, 9_000))
        assertNull(t.update(false, 18_000))
    }

    @Test
    fun resetForgetsALoss() {
        t.update(false, 0)
        assertEquals(Change.LOST, t.update(false, 10_000))
        t.reset()
        assertNull(t.update(true, 11_000))
        assertNull(t.update(false, 12_000))
    }
}
