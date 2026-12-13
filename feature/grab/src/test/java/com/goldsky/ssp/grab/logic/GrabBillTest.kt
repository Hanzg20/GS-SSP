package com.goldsky.ssp.grab.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GrabBillTest {
    private val catalog = listOf(
        GrabBill.Product("p-cola", "Cola", 250, "COLA"),
        GrabBill.Product("p-sandwich", "Sandwich", 699, "SAND"),
    )
    private fun item(sku: String, qty: Int, sure: Boolean = true) = GrabController.Item(sku = sku, quantity = qty, sure = sure)

    @Test fun holdIsFifteenDollars() = assertEquals(1500, GrabBill.HOLD_CENTS)

    @Test fun sureItemsAreCharged() {
        val b = GrabBill.bill(listOf(item("COLA", 2), item("sand", 1)), catalog)
        assertEquals(1199, b.chargeCents)
        assertNull(b.reviewReason)
    }

    @Test fun unsureLinesAreNotChargedAndGoToReview() {
        val b = GrabBill.bill(listOf(item("COLA", 1), item("SAND", 1, sure = false)), catalog)
        assertEquals(250, b.chargeCents)
        assertEquals(699, b.unsureCents)
        assertEquals("UNSURE", b.reviewReason)
    }

    @Test fun unknownItemIsNotCharged() {
        val b = GrabBill.bill(listOf(item("COLA", 1), item("BEER", 1)), catalog)
        assertEquals(250, b.chargeCents)
        assertEquals("UNKNOWN_ITEM", b.reviewReason)
        assertFalse(b.lines.first { it.sku == "BEER" }.charged)
    }

    @Test fun neverAboveTheHold() {
        val b = GrabBill.bill(listOf(item("SAND", 3)), catalog)
        assertEquals(1500, b.chargeCents)
        assertEquals(2097 - 1500, b.overCents)
        assertEquals("OVER_HOLD", b.reviewReason)
    }

    @Test fun nothingTakenNothingCharged() {
        val b = GrabBill.bill(listOf(item("COLA", 0)), catalog)
        assertEquals(0, b.chargeCents)
        assertTrue(b.lines.isEmpty())
        assertFalse(b.needsReview)
    }

    @Test fun productIdWinsOverSku() {
        val b = GrabBill.bill(listOf(GrabController.Item(sku = "X", product_id = "p-cola", quantity = 1)), catalog)
        assertEquals(250, b.chargeCents)
    }

    @Test fun cabinetUnsureFlagSendsToReview() {
        val b = GrabBill.bill(listOf(item("COLA", 1)), catalog, cabinetSaysReview = true)
        assertEquals(250, b.chargeCents)
        assertEquals("UNSURE", b.reviewReason)
    }
}
