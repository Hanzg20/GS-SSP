package com.goldsky.ssp.payment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class VipSaleRefTest {
    @Before fun reset() = VipSaleRef.resetForTest()

    @Test fun unknownAnswerKeepsTheReference() {
        val a = VipSaleRef.forAttempt("VC1", 1234, now = 1_000)
        assertEquals("OUR-VIP-VC1-1000", a)
        assertEquals(a, VipSaleRef.forAttempt("VC1", 1234, now = 1_000 + 60_000))
    }

    @Test fun otherCardAmountOrLaterGetsANewOne() {
        val a = VipSaleRef.forAttempt("VC1", 1234, now = 1_000)
        assertNotEquals(a, VipSaleRef.forAttempt("VC1", 999, now = 2_000))
        val b = VipSaleRef.forAttempt("VC2", 999, now = 3_000)
        assertNotEquals(b, VipSaleRef.forAttempt("VC2", 999, now = 3_000 + VipSaleRef.REUSE_MS))
    }

    @Test fun aFinishedAttemptIsForgotten() {
        val a = VipSaleRef.forAttempt("VC1", 1234, now = 1_000)
        VipSaleRef.done(a)
        assertNotEquals(a, VipSaleRef.forAttempt("VC1", 1234, now = 2_000))
    }

    @Test fun cardFromTheReference() {
        assertEquals("VC0A1B2C3D4E5F60", VipSaleRef.cardOf("OUR-VIP-VC0A1B2C3D4E5F60-1764600000000"))
        assertEquals("VIP_CARD_UID_6789", VipSaleRef.cardOf("OUR-VIP-VIP_CARD_UID_6789-1"))
        assertNull(VipSaleRef.cardOf("OUR-CASH-1764600000000"))
        assertNull(VipSaleRef.cardOf("OUR-VIP-VC1-notatime"))
        assertNull(VipSaleRef.cardOf("OUR-VIP--123"))
    }
}
