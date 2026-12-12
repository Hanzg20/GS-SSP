package com.goldsky.ssp.flex.logic

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SlotBoardTest {

    /** A board in memory: what each slot does when vended. */
    private class FakeBoard(
        val outcome: Map<Int, Pair<Int, Int>> = emptyMap(), // slot -> (result, drops)
        var ready: Boolean = true,
        var silent: Boolean = false,
        var silentResult: Boolean = false,
    ) : SlotBoardLink {
        override val description = "fake"
        val vends = mutableListOf<Int>()
        private val orders = mutableMapOf<Int, Pair<Int, Int>>()

        override suspend fun exchange(request: ByteArray, timeoutMs: Int): ByteArray? {
            if (silent) return null
            val cmd = request[1].toInt() and 0xFF
            val seq = request[2].toInt() and 0xFF
            return when (cmd) {
                SlotBoardProtocol.CMD_STATUS -> SlotBoardProtocol.frame(cmd or 0x80, seq, if (ready) 1 else 0, 22)
                SlotBoardProtocol.CMD_VEND -> {
                    val slot = ((request[3].toInt() and 0xFF) shl 8) or (request[4].toInt() and 0xFF)
                    if (!orders.containsKey(seq)) {
                        vends += slot
                        orders[seq] = outcome[slot] ?: (SlotBoardProtocol.RESULT_OK to 1)
                    }
                    SlotBoardProtocol.frame(cmd or 0x80, seq, SlotBoardProtocol.ACCEPTED)
                }
                SlotBoardProtocol.CMD_RESULT -> {
                    if (silentResult) return null
                    val q = request[3].toInt() and 0xFF
                    val o = orders[q] ?: return SlotBoardProtocol.frame(cmd or 0x80, seq, q, SlotBoardProtocol.STATE_UNKNOWN)
                    SlotBoardProtocol.frame(cmd or 0x80, seq, q, SlotBoardProtocol.STATE_DONE, o.first, o.second)
                }
                else -> null
            }
        }
    }

    private var now = 1_000_000L
    private fun controller(board: FakeBoard, faults: SlotFaults = SlotFaults.Memory()) =
        SlotBoardController(android.app.Application(), board, faults, clock = { now }, pause = { now += it })

    private fun request(slot: String, qty: Int = 1, alt: List<String> = emptyList()) = FlexController.DispenseRequest(
        order_id = "T1", product_id = null, slot = slot, name = "x", quantity = qty, amount_cents = 100, currency = "CAD",
        payment_method = "CREDIT_CARD", payment_flow = "SALE", terminal_sn = "SN", deadline_ms = now + 30_000, alt_slots = alt,
    )

    @Test fun crcIsModbus() {
        // CRC-16/MODBUS of "123456789" = 0x4B37
        assertEquals(0x4B37, SlotBoardProtocol.crc16("123456789".toByteArray()))
    }

    @Test fun frameRoundTrip() {
        val f = SlotBoardProtocol.frame(0x82, 7, 0, 1, 2)
        assertArrayEquals(intArrayOf(0, 1, 2, 0, 0, 0, 0), SlotBoardProtocol.reply(f, 0x02, 7))
        assertNull(SlotBoardProtocol.reply(f, 0x02, 8)) // other seq
        f[5] = 9
        assertNull(SlotBoardProtocol.reply(f, 0x02, 7)) // bad crc
    }

    @Test fun slotNames() {
        assertEquals(12, SlotBoardProtocol.slotNumber("12"))
        assertEquals(101, SlotBoardProtocol.slotNumber("a1"))
        assertEquals(210, SlotBoardProtocol.slotNumber("B10"))
        assertNull(SlotBoardProtocol.slotNumber("AA1"))
    }

    @Test fun dropConfirmedKeepsTheSale() = runBlocking {
        val out = controller(FakeBoard()).dispense(request("A1"))
        assertTrue(out.dispensed)
    }

    @Test fun jamTriesTheOtherSlotAndMarksTheFault() = runBlocking {
        val board = FakeBoard(mapOf(101 to (SlotBoardProtocol.RESULT_MOTOR to 0)))
        val faults = SlotFaults.Memory()
        val out = controller(board, faults).dispense(request("A1", alt = listOf("A2")))
        assertTrue(out.dispensed)
        assertEquals(listOf(101, 102), board.vends)
        assertEquals(setOf("A1"), faults.all())
    }

    @Test fun okWithoutDropIsAFailure() = runBlocking {
        val board = FakeBoard(mapOf(101 to (SlotBoardProtocol.RESULT_OK to 0)))
        val out = controller(board).dispense(request("A1"))
        assertFalse(out.dispensed)
    }

    @Test fun faultySlotIsSkipped() = runBlocking {
        val board = FakeBoard()
        val faults = SlotFaults.Memory().apply { add("A1") }
        val out = controller(board, faults).dispense(request("A1", alt = listOf("A2")))
        assertTrue(out.dispensed)
        assertEquals(listOf(102), board.vends)
    }

    @Test fun noResultChargesNothingAndStops() = runBlocking {
        val board = FakeBoard(silentResult = true)
        val out = controller(board).dispense(request("A1", alt = listOf("A2")))
        assertFalse(out.dispensed)
        assertEquals(listOf(101), board.vends) // never a second slot when the first may have dropped
    }

    @Test fun severalUnitsCountOnlyConfirmedDrops() = runBlocking {
        val board = FakeBoard(mapOf(101 to (SlotBoardProtocol.RESULT_OK to 1)))
        val out = controller(board).dispense(request("A1", qty = 3))
        assertTrue(out.dispensed)
        assertEquals(3, out.takenQuantity)
    }

    @Test fun silentBoardIsNotReady() = runBlocking {
        assertFalse(controller(FakeBoard(silent = true)).ready())
        assertTrue(controller(FakeBoard()).ready())
        assertFalse(controller(FakeBoard(ready = false)).ready())
    }
}
