package com.goldsky.ssp.feature.retail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScanWedgeTest {
    private fun type(w: ScanWedge, s: String, start: Long, gap: Long): Long {
        var t = start
        s.forEach { w.key(it, t); t += gap }
        return t - gap
    }

    @Test fun scannerSpeedWithEnterIsACode() {
        val w = ScanWedge()
        val last = type(w, "0123456789012", 1000, 4)
        assertEquals("0123456789012", w.end(last + 5))
        assertFalse(w.holding)
    }

    @Test fun shiftIsHeldButNotPartOfTheCode() {
        val w = ScanWedge()
        w.key(null, 1000) // Shift
        w.key('A', 1002)
        type(w, "BC12", 1004, 3)
        assertEquals(6, w.held)
        assertEquals("ABC12", w.end(1020))
    }

    @Test fun personTypingIsNotACode() {
        val w = ScanWedge()
        // One key, then a pause: the caller replays it.
        w.key('a', 1000)
        assertTrue(w.expired(1200))
        w.reset()
        w.key('b', 1200)
        assertNull(w.end(1400))
    }

    @Test fun shortRunIsNotACode() {
        val w = ScanWedge()
        val last = type(w, "12", 1000, 3)
        assertNull(w.end(last + 3))
    }

    @Test fun slowEnterIsNotACode() {
        val w = ScanWedge()
        val last = type(w, "12345678", 1000, 3)
        assertNull(w.end(last + 500))
    }

    @Test fun enterWithNothingHeldIsNotACode() {
        assertNull(ScanWedge().end(1000))
    }

    @Test fun notExpiredWhileKeysKeepComing() {
        val w = ScanWedge()
        val last = type(w, "1234", 1000, 20)
        assertFalse(w.expired(last + 40))
        assertTrue(w.expired(last + 61))
    }
}
