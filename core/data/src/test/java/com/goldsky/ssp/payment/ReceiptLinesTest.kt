package com.goldsky.ssp.payment

import com.goldsky.ssp.model.SaleLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ReceiptLinesTest {

    private val sale = ReceiptPrinterManager.ReceiptData(
        subtotalCents = 100, taxCents = 13, amountCents = 113, refNum = "795481040665", deviceSn = "WP6360PQ26000005",
        lines = listOf(SaleLine("Keypad amount", 1, 100, 1300))
    )

    @Test
    fun `a cash sale shows what was handed over and the change under the total`() {
        val out = ReceiptPrinterManager.receiptLines(sale.copy(cashReceivedCents = 500))
        val total = out.indexOf("TOTAL:           $1.13")
        assertEquals("CASH                       $5.00", out[total + 1])
        assertEquals("CHANGE                     $3.87", out[total + 2])
    }

    @Test
    fun `a card sale has no cash lines`() {
        val out = ReceiptPrinterManager.receiptLines(sale)
        assertFalse(out.any { it.startsWith("CASH") || it.startsWith("CHANGE") })
    }
}
