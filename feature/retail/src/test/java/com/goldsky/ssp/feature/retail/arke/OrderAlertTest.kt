package com.goldsky.ssp.feature.retail.arke

import com.goldsky.ssp.payment.ArkeOrderRepository
import com.goldsky.ssp.payment.ArkeOrderRepository.Address
import com.goldsky.ssp.payment.ArkeOrderRepository.Order
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrderAlertTest {
    private val t0 = com.goldsky.ssp.feature.retail.dine.parseIso("2026-11-29T22:26:13.676655-05:00")!!
    private val min = 60_000L
    private val uber = Order(id = "1", status = ArkeOrderRepository.NEW, channel = ArkeOrderRepository.UBER_EATS,
        created_at = "2026-11-29T22:26:13.676655-05:00")

    @Test fun `a new Uber order turns urgent in its last five minutes, also past the deadline`() {
        assertEquals(11, minutesLeft(uber, t0))
        assertEquals(OrderAlert.NEW, alertOf(uber, t0 + 5 * min))
        assertEquals(OrderAlert.URGENT, alertOf(uber, t0 + 6 * min))
        assertEquals(OrderAlert.URGENT, alertOf(uber, t0 + 12 * min))
    }

    @Test fun `a new order chimes at once, then about every half minute while it waits`() {
        assertTrue(chimeDue(fresh = true, waiting = true, sinceLast = 1_000))
        assertFalse(chimeDue(fresh = false, waiting = true, sinceLast = 24_000))
        assertTrue(chimeDue(fresh = false, waiting = true, sinceLast = 32_000))
        assertTrue(chimeDue(fresh = false, waiting = true, sinceLast = null))
        assertFalse(chimeDue(fresh = false, waiting = false, sinceLast = null))
    }

    @Test fun `accepted is quiet, also when Uber finished it`() {
        val accepted = uber.copy(status = ArkeOrderRepository.ACCEPTED)
        assertNull(alertOf(accepted, t0 + 12 * min))
        assertNull(alertOf(accepted.copy(external_done_at = "2026-11-30T00:30:00-05:00"), t0))
        assertNull(alertOf(uber.copy(external_done_at = "2026-11-30T00:30:00-05:00"), t0 + 12 * min))
    }

    @Test fun `cancelled alerts only when the server says nobody confirmed it`() {
        val cancelled = uber.copy(status = ArkeOrderRepository.CANCELLED)
        assertNull(alertOf(cancelled, t0))
        assertEquals(OrderAlert.CANCELLED, alertOf(cancelled.copy(cancel_alert = true), t0))
    }

    @Test fun `Arke's own order keeps the server's deadline`() {
        val arke = Order(id = "2", status = ArkeOrderRepository.NEW, created_at = uber.created_at)
        assertNull(minutesLeft(arke, t0))
        assertEquals(OrderAlert.NEW, alertOf(arke, t0 + 60 * min))
        assertEquals(20, minutesLeft(arke.copy(accept_by = "2026-11-29T22:46:13.676655-05:00"), t0))
    }

    @Test fun `only merchant delivery carries where to`() {
        assertFalse(uber.copy(external_type = "DELIVERY_BY_UBER").storeDelivers)
        assertFalse(uber.copy(external_type = "PICK_UP").storeDelivers)
        assertTrue(uber.copy(external_type = "DELIVERY_BY_RESTAURANT").storeDelivers)
        assertTrue(Order(id = "3", status = "NEW", fulfilment = ArkeOrderRepository.OWN_DELIVERY).storeDelivers)
    }

    @Test fun `the map link finds a Google place without a street, and a street`() {
        assertEquals("https://www.google.com/maps/search/?api=1&query=Big+Tower&query_place_id=ChIJ1",
            Address(business = "Big Tower", place_id = "ChIJ1").mapsUrl)
        assertEquals("https://www.google.com/maps/search/?api=1&query=1+Main+St%2C+Ottawa",
            Address(line1 = "1 Main St, Ottawa", unit = "5", lat = "45.1", lng = "-75.2").mapsUrl)
        assertEquals("https://www.google.com/maps/search/?api=1&query=45.1%2C-75.2", Address(lat = "45.1", lng = "-75.2").mapsUrl)
        assertEquals("https://www.google.com/maps/search/?api=1&query=place&query_place_id=ChIJ1", Address(place_id = "ChIJ1").mapsUrl)
        assertNull(Address(instructions = "Ring twice").mapsUrl)
    }

    @Test fun `the ticket says where to, and that the street is on the map when Uber sent none`() {
        val o = uber.copy(external_type = "DELIVERY_BY_RESTAURANT", pickup_code = "8F64C", customer_phone = "+1 555",
            delivery_address = Address(business = "Big Tower", unit = "5", place_id = "ChIJ1", dropoff = "LEAVE_AT_DOOR", instructions = "Side door"))
        assertEquals(listOf("STORE DELIVERS", "Big Tower", "Unit 5", "Street: map on Ourea", "Leave at the door", "* Side door", "Tel +1 555"),
            ArkeViewModel.ticketOf(o, null).deliveryTo)
        assertEquals(listOf("STORE DELIVERS", "Address: check Uber Eats", "Tel +1 555"),
            ArkeViewModel.ticketOf(o.copy(delivery_address = null), null).deliveryTo)
        assertNull(ArkeViewModel.ticketOf(o.copy(external_type = "DELIVERY_BY_UBER"), null).deliveryTo)
    }

    @Test fun `Uber's lobby code in the notes replaces the drop-off, other words stay`() {
        val a = Address(place_id = "ChIJ1", dropoff = "DELIVER_TO_DOOR", instructions = "MEET_IN_LOBBY")
        assertEquals("MEET_IN_LOBBY", a.handover)
        assertNull(a.driverNote)
        assertEquals("Ring twice", a.copy(instructions = "Ring twice MEET_IN_LOBBY").driverNote)
        val other = a.copy(instructions = "MEET_OUTSIDE")
        assertEquals("DELIVER_TO_DOOR", other.handover)
        assertEquals("MEET_OUTSIDE", other.driverNote)
        assertEquals("LEAVE_AT_DOOR", Address(dropoff = "LEAVE_AT_DOOR", instructions = "not MEET_IN_LOBBY please").handover)
        val o = uber.copy(external_type = "DELIVERY_BY_RESTAURANT", delivery_address = a)
        assertEquals(listOf("STORE DELIVERS", "Street: map on Ourea", "Meet in the lobby"), ArkeViewModel.ticketOf(o, null).deliveryTo)
    }

    @Test fun `for Uber the minutes are when it is ready, for our own delivery when it arrives`() {
        val own = Order(id = "5", status = "NEW", fulfilment = ArkeOrderRepository.OWN_DELIVERY)
        assertTrue(own.promisesArrival)
        assertFalse(own.copy(channel = ArkeOrderRepository.UBER_EATS).promisesArrival)
        assertTrue(own.copy(channel = ArkeOrderRepository.UBER_EATS).isDelivery)
    }

    @Test fun `our own delivery's ticket is unchanged`() {
        val o = Order(id = "4", status = "NEW", fulfilment = ArkeOrderRepository.OWN_DELIVERY, customer_phone = "613",
            delivery_address = Address(line1 = "1 Main St", unit = "5", city = "Ottawa", postal = "K2K 1X1", instructions = "Side door"))
        assertEquals(listOf("1 Main St, 5", "Ottawa K2K 1X1", "* Side door", "Tel 613"), ArkeViewModel.ticketOf(o, null).deliveryTo)
    }
}
