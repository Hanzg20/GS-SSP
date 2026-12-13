package com.goldsky.ssp.demovmc.mdb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mdb232Test {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun framesMatchTheBoxManual() {
        assertEquals("01 06 00 08 00 01 c9 c8", Mdb232.writeReg(0x0008, 1).hex())
        assertEquals("01 03 00 00 00 01 84 0a", Mdb232.readRegs(0x0000, 1).hex())
        assertEquals("01 03 00 01 00 02 95 cb", Mdb232.readRegs(0x0001, 2).hex())
        assertEquals("01 03 00 00 00 02 c4 0b", Mdb232.readRegs(0x0000, 2).hex())
        assertEquals("01 06 00 05 00 01 58 0b", Mdb232.writeReg(0x0005, 1).hex())
        assertEquals("01 06 00 05 00 00 99 cb", Mdb232.writeReg(0x0005, 0).hex())
        assertEquals("01 06 00 07 00 06 b8 09", Mdb232.writeReg(0x0007, 6).hex())
        assertEquals("01 03 00 06 00 01 64 0b", Mdb232.readRegs(0x0006, 1).hex())
        assertEquals("01 03 00 f7 00 01 35 f8", Mdb232.readRegs(0x00F7, 1).hex())
        assertEquals("01 03 00 09 00 02 14 09", Mdb232.readRegs(0x0009, 2).hex())
        assertEquals("01 06 00 f2 00 01 e9 f9", Mdb232.writeReg(0x00F2, 1).hex())
        assertEquals("01 06 00 f3 00 01 b8 39", Mdb232.writeReg(0x00F3, 1).hex())
    }

    @Test
    fun vendRequestCarriesSlotAndPrice() {
        val f = Mdb232.writeRegs(Mdb232.REG_VEND, intArrayOf(1, 100))
        assertEquals("01 10 00 03 00 02 04 00 01 00 64", f.hex(11))
        assertEquals(13, f.size)
    }

    @Test
    fun parsesManualAnswers() {
        // Manual: resolution read answers 01 03 02 00 00 b8 44.
        val req = Mdb232.readRegs(Mdb232.REG_RESOLUTION, 1)
        assertArrayEquals(intArrayOf(0), Mdb232.parse(req, hex("01030200 00b844".replace(" ", ""))))
        // Manual: 10 write answers 01 10 00 00 00 02 41 c8.
        val vend = Mdb232.writeRegs(Mdb232.REG_VEND, intArrayOf(1, 100))
        assertEquals(0, Mdb232.parse(vend, hex("01100000000241c8")).size)
    }

    @Test
    fun refusalIsReported() {
        val vend = Mdb232.writeRegs(Mdb232.REG_VEND, intArrayOf(1, 100))
        try {
            val body = hex("019002")
            val c = Mdb232.crc(body)
            Mdb232.parse(vend, body + byteArrayOf((c and 0xFF).toByte(), (c ushr 8).toByte()))
            throw AssertionError("expected refusal")
        } catch (e: RefusedException) {
            assertEquals(2, e.code)
        }
    }

    @Test
    fun badCrcIsRejected() {
        val req = Mdb232.readRegs(0, 1)
        try {
            Mdb232.parse(req, hex("0103020002ffff"))
            throw AssertionError("expected CRC error")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("CRC"))
        }
    }

    @Test
    fun answerLength() {
        val read = Mdb232.readRegs(0, 1)
        assertNull(Mdb232.answerLength(read, hex("0103"), 2))
        assertEquals(7, Mdb232.answerLength(read, hex("010302"), 3))
        assertEquals(8, Mdb232.answerLength(Mdb232.writeReg(5, 1), hex("0106"), 2))
        assertEquals(5, Mdb232.answerLength(read, hex("0183"), 2))
    }

    @Test
    fun statusBits() {
        val s = BoxStatus(0x4402)
        assertTrue(s.readerFault)
        assertTrue(s.readerDisabled)
        assertEquals(Mdb232.CARD_APPROVED, s.card)
        assertTrue(BoxStatus(0x0001).readerReady)
    }

    @Test
    fun priceUnits() {
        assertEquals(10, Mdb232.priceUnits(10, 0))
        assertEquals(2, Mdb232.priceUnits(200, 1))
        assertNull(Mdb232.priceUnits(250, 1))
    }
}
