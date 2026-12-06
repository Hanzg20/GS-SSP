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
}
