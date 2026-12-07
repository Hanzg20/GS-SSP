package com.goldsky.ssp.payment

import org.junit.Assert.assertEquals
import org.junit.Test

class DayCloseTest {
    private fun t(tender: String, net: Long, tips: Long = 0) = DayClose.Tender(tender, sales_n = 1, sales_cents = net, tips_cents = tips, net_cents = net)

    @Test fun groupsByWhereMoneyLands() {
        val c = DayClose(true, tenders = listOf(t("ARKE", 500), t("CASH", 2250), t("VIP_CARD", 900), t("CREDIT_CARD", 1000),
            t("DEBIT_CARD", 300), t("UBER_EATS", 1300), t("SCAN_PAY", 700), t("GIFT", 50)))
        val g = c.groups()
        assertEquals(listOf(DayClose.Landing.DRAWER, DayClose.Landing.CARD, DayClose.Landing.ONLINE, DayClose.Landing.PLATFORM,
            DayClose.Landing.PREPAID, DayClose.Landing.OTHER), g.map { it.landing })
        assertEquals(1300L, g[1].netCents)
        assertEquals(1200L, g[2].netCents)
    }

    @Test fun collectedLeavesOutPrepaid() {
        val c = DayClose(true, tenders = listOf(t("CASH", 2250, 100), t("VIP_CARD", 900), t("COUPON", 200), t("ARKE", 500, 50)))
        assertEquals(2750L, c.collectedCents)
        assertEquals(150L, c.tipsCents)
    }

    @Test fun overShortAddsClosedDrawersOnly() {
        val c = DayClose(true, drawers = listOf(DayClose.Drawer("a", over_short_cents = -100), DayClose.Drawer("b", open = true), DayClose.Drawer("c", over_short_cents = 25)))
        assertEquals(-75L, c.overShortCents)
    }
}
