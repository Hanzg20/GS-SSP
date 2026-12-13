package com.goldsky.ssp.demovmc.mdb

import java.io.IOException

/**
 * YL-MDB232 box (Shenzhen Yanlong, protocol V2.4, C:\goldsky\info\SSP\Vending):
 * Modbus RTU over RS232, 9600 8N1, slave address 1, CRC-16/MODBUS (low byte first).
 * The box is the MDB master; the card reader on its MDB port is an Aegis Vend terminal.
 * It answers only when asked and disables the payment devices after 10 s without a poll.
 */
object Mdb232 {
    const val REG_STATUS = 0x0000   // hi = device faults / disabled bits, lo = card state
    const val REG_VEND = 0x0003     // fn 0x10: [slot, price] -> MDB VEND REQUEST
    const val REG_RESULT = 0x0005   // fn 0x06: 1 = VEND SUCCESS, 0 = VEND FAILURE
    const val REG_ENABLE = 0x0007   // fn 0x06: bit set = disable (0 coin, 1 bill, 2 card, 3 pulse)
    const val REG_RESET = 0x0008    // fn 0x06 value 1: reset the box = enable every payment device
    const val REG_CODES = 0x0009    // coin / bill fault codes
    const val REG_LEVEL = 0x00F5    // hi = box's MDB level, lo = the reader's
    const val REG_RESOLUTION = 0x00F7 // 0 = 0.01, 1 = 1, 2 = 10, 3 = 100

    const val CARD_IDLE = 0
    const val CARD_PRESENTED = 1
    const val CARD_APPROVED = 2
    const val CARD_COIN_LEVER = 3

    fun crc(data: ByteArray, len: Int = data.size): Int {
        var c = 0xFFFF
        for (i in 0 until len) {
            c = c xor (data[i].toInt() and 0xFF)
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0xA001 else c ushr 1 }
        }
        return c
    }

    private fun withCrc(body: ByteArray): ByteArray {
        val c = crc(body)
        return body + byteArrayOf((c and 0xFF).toByte(), (c ushr 8).toByte())
    }

    private fun head(fn: Int, addr: Int) = byteArrayOf(1, fn.toByte(), (addr ushr 8).toByte(), addr.toByte())
    private fun u16(v: Int) = byteArrayOf((v ushr 8).toByte(), v.toByte())

    fun readRegs(addr: Int, count: Int): ByteArray = withCrc(head(3, addr) + u16(count))

    fun writeReg(addr: Int, value: Int): ByteArray = withCrc(head(6, addr) + u16(value))

    fun writeRegs(addr: Int, values: IntArray): ByteArray {
        var body = head(0x10, addr) + u16(values.size) + byteArrayOf((values.size * 2).toByte())
        for (v in values) body += u16(v)
        return withCrc(body)
    }

    /** Total length of the answer to [req] once [got] holds enough of it to tell, else null. */
    fun answerLength(req: ByteArray, got: ByteArray, n: Int): Int? {
        if (n < 2) return null
        if (got[1].toInt() and 0x80 != 0) return 5                 // exception answer
        return when (req[1].toInt()) {
            3 -> if (n < 3) null else 5 + (got[2].toInt() and 0xFF) // addr fn count data.. crc crc
            else -> 8                                               // 06 / 10: echo of 8 bytes
        }
    }

    /** Checks an answer and returns its registers (empty for a write echo). */
    fun parse(req: ByteArray, ans: ByteArray): IntArray {
        if (ans.size < 5) throw IOException("short answer ${ans.hex()}")
        val c = crc(ans, ans.size - 2)
        if ((ans[ans.size - 2].toInt() and 0xFF) != (c and 0xFF) || (ans[ans.size - 1].toInt() and 0xFF) != (c ushr 8)) {
            throw IOException("bad CRC ${ans.hex()}")
        }
        if (ans[1].toInt() and 0x80 != 0) throw RefusedException(ans[2].toInt() and 0xFF)
        if (ans[1] != req[1]) throw IOException("answer to another function ${ans.hex()}")
        if (req[1].toInt() != 3) return IntArray(0)
        val count = (ans[2].toInt() and 0xFF) / 2
        return IntArray(count) { ((ans[3 + 2 * it].toInt() and 0xFF) shl 8) or (ans[4 + 2 * it].toInt() and 0xFF) }
    }

    /** Price in the box's units: it counts in 0.01 by default; other resolutions must divide evenly. */
    fun priceUnits(cents: Int, resolution: Int): Int? {
        val per = when (resolution) { 0 -> 1; 1 -> 100; 2 -> 1000; 3 -> 10000; else -> return null }
        return if (cents % per == 0) cents / per else null
    }
}

class RefusedException(val code: Int) : IOException("box refused the command (exception $code)")

fun ByteArray.hex(len: Int = size): String = (0 until len).joinToString(" ") { "%02x".format(this[it]) }

/** Register 0000 split into what it means. */
data class BoxStatus(val raw: Int) {
    private val xx get() = raw ushr 8
    val card: Int get() = raw and 0xFF
    val readerFault: Boolean get() = xx and 0x04 != 0
    val readerDisabled: Boolean get() = xx and 0x40 != 0
    val coinFault: Boolean get() = xx and 0x01 != 0
    val billFault: Boolean get() = xx and 0x02 != 0
    val readerReady: Boolean get() = !readerFault && !readerDisabled
}
