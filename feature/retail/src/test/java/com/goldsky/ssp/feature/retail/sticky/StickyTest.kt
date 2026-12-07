package com.goldsky.ssp.feature.retail.sticky

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class StickyTest {
    @Test fun aNoteRestsTheSameWayEveryTime() {
        assertEquals(Sticky.lay("9b51c6e5"), Sticky.lay("9b51c6e5"))
        assertNotEquals(Sticky.lay("9b51c6e5"), Sticky.lay("bd0802f0"))
    }

    @Test fun crookedButReadable() {
        repeat(500) { i ->
            val l = Sticky.lay("order-$i")
            assertTrue(l.rotation in -2.4f..2.4f)
            assertTrue(l.dx in -7f..7f)
            assertTrue(l.dy in -3f..3f)
            val p = Sticky.pileLay("order-$i")
            assertTrue(p.rotation in -1.1f..1.1f && p.dy == 0f)
        }
    }

    @Test fun everySlapStartsFromSomewhereElse() {
        val r = Random(1)
        val starts = List(50) { Sticky.slapStart(r) }
        assertTrue(starts.all { it.dy < -17f && it.scale in 1.1f..1.22f && kotlin.math.abs(it.rotation) in 4f..13f })
        assertTrue(starts.any { it.dx > 0 } && starts.any { it.dx < 0 })   // from either side
        assertTrue(starts.distinct().size > 45)
    }

    @Test fun countdownRoundsLikeAPerson() {
        val m = 60_000L
        // 9:01 left of 10 = 10'; 59 s = 1'; exactly 0 = 0'; 30 s over is still +1'; 3:30 over = +3'.
        assertEquals(10 to 0.9017f, countdown(0, 9 * m + 1_000, 10 * m).let { it.first to (Math.round(it.second * 10000) / 10000f) })
        assertEquals(1, countdown(0, 59_000, 10 * m).first)
        assertEquals(0, countdown(5 * m, 5 * m, 10 * m).first)
        assertEquals(-1, countdown(30_000, 0, 10 * m).first)
        assertEquals(-3, countdown(210_000, 0, 10 * m).first)
        assertEquals(0f, countdown(210_000, 0, 10 * m).second)
        assertEquals(0f, countdown(0, 5 * m, 0).second)
    }
}
