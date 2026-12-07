package com.goldsky.ssp.feature.retail.screens

import com.goldsky.ssp.model.KitchenLine
import com.goldsky.ssp.model.KitchenTicket
import com.goldsky.ssp.payment.KitchenRepository
import com.goldsky.ssp.payment.KitchenRepository.Ticket
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KitchenDisplayTest {
    @Test fun levelsByAge() {
        assertEquals(Kds.Level.FRESH, Kds.level(4 * 60_000L + 59_000))
        assertEquals(Kds.Level.AMBER, Kds.level(5 * 60_000L))
        assertEquals(Kds.Level.LATE, Kds.level(10 * 60_000L))
    }

    @Test fun clockFormat() {
        assertEquals("0:00", Kds.clock(-5000))
        assertEquals("4:07", Kds.clock(247_000))
        assertEquals("1:02:30", Kds.clock(3_750_000))
    }

    @Test fun nothingArrivesOnTheFirstRead() {
        val open = listOf(Ticket("a"), Ticket("b"))
        assertTrue(Kds.arrived(null, open).isEmpty())
        assertEquals(listOf("c"), Kds.arrived(setOf("a", "b"), open + Ticket("c")).map { it.id })
    }

    @Test fun ageUsesTheServerClock() {
        // Terminal clock 2 minutes fast: a ticket made at the server's "now" is 0 s old.
        val server = "2026-12-05T17:00:00.123456-05:00"
        val serverMs = com.goldsky.ssp.payment.DayReportRepository.parseIsoMillis(server)!!
        val local = serverMs + 120_000
        val skew = Kds.skewMs(server, local)
        assertEquals(0L, Kds.ageMs(Ticket("a", created_at = server), skew, local))
        assertEquals(30_000L, Kds.ageMs(Ticket("a", created_at = server), skew, local + 30_000))
    }

    @Test fun ticketMapping() {
        val counter = KitchenRepository.paramsOf(KitchenTicket(12, true, " no ice ", listOf(KitchenLine("Tea", 2, listOf("Large"), "")), "Ann"), "ref-12345")
        assertEquals("COUNTER", counter.p_kind)
        assertEquals("no ice", counter.p_note)
        assertNull(counter.p_lines[0].note)
        assertNull(counter.p_round)

        val table = KitchenRepository.paramsOf(KitchenTicket(5, false, "", listOf(KitchenLine("Rice", 1, emptyList())), null, table = "T3", round = 2, guests = 4))
        assertEquals("TABLE", table.p_kind)
        assertEquals(2, table.p_round)
        assertNull(table.p_note)

        val online = KitchenRepository.paramsOf(KitchenTicket(0, true, "", listOf(KitchenLine("Soup", 1, emptyList())), null,
            onlineCode = "D7", customer = "Sam", deliveryTo = listOf("1 Main St"), platform = "UBER EATS"))
        assertEquals("ONLINE", online.p_kind)
        assertTrue(online.p_delivery)
        assertEquals("UBER EATS", online.p_platform)
    }

    @Test fun readyCursorIsUtcAndEarlier() {
        assertEquals("2026-12-05T21:59:45.000Z", KdsReady.cursorBefore("2026-12-05T17:00:00.000000-05:00", 15_000))
        assertNull(KdsReady.cursorBefore(null, 15_000))
    }

    @Test fun onlyOnlineTicketsCarryTheOrder() {
        val online = KitchenRepository.paramsOf(KitchenTicket(0, true, "", listOf(KitchenLine("Soup", 1, emptyList())), null, onlineCode = "A1", orderId = "o-1"))
        assertEquals("o-1", online.p_order_id)
        val counter = KitchenRepository.paramsOf(KitchenTicket(1, true, "", listOf(KitchenLine("Soup", 1, emptyList())), null, orderId = "o-2"))
        assertNull(counter.p_order_id)
    }

    @Test fun staffPressesReadyOnlyWhenTheKitchenCouldNot() {
        val repo = com.goldsky.ssp.payment.ArkeOrderRepository
        assertEquals(false, repo.readyNeedsStaff(com.goldsky.ssp.payment.ArkeOrderRepository.Result(true)))
        assertEquals(false, repo.readyNeedsStaff(com.goldsky.ssp.payment.ArkeOrderRepository.Result(false, "order_ready")))
        assertEquals(false, repo.readyNeedsStaff(com.goldsky.ssp.payment.ArkeOrderRepository.Result(false, "order_picked_up")))
        assertEquals(true, repo.readyNeedsStaff(com.goldsky.ssp.payment.ArkeOrderRepository.Result(false, null)))
        assertEquals(true, repo.readyNeedsStaff(com.goldsky.ssp.payment.ArkeOrderRepository.Result(false, "order_new")))
    }

    @Test fun allDayCountsEachDishAcrossTickets() {
        val open = listOf(
            Ticket("a", lines = listOf(KitchenRepository.Line("Rice", 2), KitchenRepository.Line("Noodle", 1, listOf("Spicy")))),
            Ticket("b", lines = listOf(KitchenRepository.Line("Rice", 1), KitchenRepository.Line("Noodle", 1)))
        )
        assertEquals(listOf("Rice" to 3, "Noodle" to 1, "Noodle + Spicy" to 1), Kds.allDay(open))
        assertTrue(Kds.allDay(emptyList()).isEmpty())
        assertEquals(listOf("Noodle" to 1, "Noodle + Spicy" to 1, "Rice" to 1), Kds.allDay(open, mapOf("a" to setOf(0))))
    }

    @Test fun shortClockPastAnHour() {
        assertEquals("7:38", Kds.shortClock(458_000))
        assertEquals("1h40", Kds.shortClock(100 * 60_000L + 30_000))
    }

    @Test fun sideColumnNumbers() {
        val open = listOf(
            Ticket("a", lines = listOf(KitchenRepository.Line("Rice", 2), KitchenRepository.Line("Noodle", 1))),
            Ticket("b", lines = listOf(KitchenRepository.Line("Rice", 3)))
        )
        assertEquals(6, Kds.toMake(open))
        assertEquals(4, Kds.toMake(open, mapOf("a" to setOf(0))))
        assertEquals(0L, Kds.averageAgeMs(emptyList()))
        assertEquals(90_000L, Kds.averageAgeMs(listOf(60_000L, 120_000L)))
    }

    @Test fun stationsSplitATicket() {
        val t = Ticket("a", lines = listOf(
            KitchenRepository.Line("Beef", 1, category = "Hot"),
            KitchenRepository.Line("Cucumber", 1, category = "Cold"),
            KitchenRepository.Line("Custom", 2),            // no product: every station
            KitchenRepository.Line("Rice", 3, category = "Hot")))
        val hot = setOf("Hot")
        assertEquals(listOf(0, 2, 3), Kds.shown(t, hot))
        assertEquals(listOf(0, 1, 2, 3), Kds.shown(t, emptySet()))
        assertEquals(listOf(1, 2), Kds.mine(t, setOf("Cold")))
        // Hot cleared 0, 2, 3: nothing left for hot, cold still has its cucumber.
        val afterHot = t.copy(lines_done = listOf(0, 2, 3))
        assertTrue(Kds.mine(afterHot, hot).isEmpty())
        assertEquals(listOf(1), Kds.mine(afterHot, setOf("Cold")))
        assertEquals(listOf(1), Kds.mine(afterHot, emptySet()))
        assertEquals(listOf("Cucumber" to 1), Kds.allDay(listOf(afterHot), station = setOf("Cold")))
        assertEquals(1, Kds.toMake(listOf(afterHot)))
        // Recall: hot can bring it back (its part done), cold can't (still on its screen).
        assertEquals(listOf("a"), Kds.recallable(listOf(afterHot), emptyList(), hot).map { it.id })
        assertTrue(Kds.recallable(listOf(afterHot), emptyList(), setOf("Cold")).isEmpty())
        // A station with nothing on a ticket never sees it.
        assertTrue(Kds.shown(Ticket("b", lines = listOf(KitchenRepository.Line("Tea", 1, category = "Bar"))), hot).isEmpty())
    }

    @Test fun allergyNotesStandOut() {
        assertTrue(Kds.isAllergy("ALLERGY: peanuts"))
        assertTrue(Kds.isAllergy("花生过敏"))
        assertEquals(false, Kds.isAllergy("no onion"))
    }

    @Test fun localTimeTakesTheSkewOut() {
        assertNull(Kds.localTime(null, 0))
        val iso = "2026-12-05T19:23:00.000000-05:00"
        val ms = com.goldsky.ssp.payment.DayReportRepository.parseIsoMillis(iso)!!
        val expect = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(ms + 120_000))
        assertEquals(expect, Kds.localTime(iso, 120_000))
    }
}
