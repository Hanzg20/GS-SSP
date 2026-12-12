package com.goldsky.ssp.flex.logic

import android.content.Context
import android.util.Log
import com.goldsky.ssp.payment.DeviceRepository
import com.goldsky.ssp.payment.DiagnosticManager
import com.goldsky.ssp.payment.hardware.ISerialProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Mode 2 of docs/vending (owner 2026-12-12: our own machine, inside Aegis Flex): the terminal is the
 * machine's brain and drives a slot (motor) driver board itself. Wire format = our GS-SLOT v1,
 * docs/partner/gs_slot_board_protocol.md: fixed 12-byte frames, request / reply.
 *
 * `A5 cmd seq d0..d6 crcLo crcHi` -- CRC-16/MODBUS over the first 10 bytes; a reply's cmd = request's | 0x80.
 */
object SlotBoardProtocol {
    const val FRAME = 12
    const val START: Byte = 0xA5.toByte()
    const val CMD_STATUS = 0x01
    const val CMD_VEND = 0x02
    const val CMD_RESULT = 0x03

    /** VEND accept codes (reply d0). */
    const val ACCEPTED = 0
    const val BUSY = 1
    const val BAD_SLOT = 2
    const val DOOR_OPEN = 3
    const val SLOT_FAULT = 4

    /** RESULT state (d1) and result (d2). */
    const val STATE_UNKNOWN = 0
    const val STATE_RUNNING = 1
    const val STATE_DONE = 2
    const val RESULT_OK = 0
    const val RESULT_MOTOR = 1
    const val RESULT_NO_DROP = 2
    const val RESULT_TIMEOUT = 3
    const val RESULT_BAD_SLOT = 4

    fun crc16(data: ByteArray, len: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in 0 until len) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
        }
        return crc
    }

    fun frame(cmd: Int, seq: Int, vararg data: Int): ByteArray {
        require(data.size <= 7)
        val f = ByteArray(FRAME)
        f[0] = START; f[1] = cmd.toByte(); f[2] = seq.toByte()
        data.forEachIndexed { i, d -> f[3 + i] = d.toByte() }
        val crc = crc16(f, 10)
        f[10] = (crc and 0xFF).toByte(); f[11] = (crc ushr 8).toByte()
        return f
    }

    /** The 7 data bytes of a valid reply to [cmd] (and [seq], when the reply carries it), else null. */
    fun reply(bytes: ByteArray?, cmd: Int, seq: Int): IntArray? {
        if (bytes == null || bytes.size < FRAME || bytes[0] != START) return null
        if (bytes[1].toInt() and 0xFF != (cmd or 0x80)) return null
        if (bytes[2].toInt() and 0xFF != seq and 0xFF) return null
        val crc = crc16(bytes, 10)
        if ((bytes[10].toInt() and 0xFF) != (crc and 0xFF) || (bytes[11].toInt() and 0xFF) != (crc ushr 8)) return null
        return IntArray(7) { bytes[3 + it].toInt() and 0xFF }
    }

    /**
     * Slot name -> the board's slot number: "12" -> 12; a row letter + column, "A1" -> 101, "B10" -> 210
     * (row A = 1, x100). Null when it is neither.
     */
    fun slotNumber(slot: String): Int? {
        val s = slot.trim().uppercase()
        s.toIntOrNull()?.let { return it.takeIf { n -> n in 1..65535 } }
        val m = Regex("^([A-Z])(\\d{1,2})$").find(s) ?: return null
        return (m.groupValues[1][0] - 'A' + 1) * 100 + m.groupValues[2].toInt()
    }
}

/** How the frames reach the board: the terminal's serial port, or TCP (a serial server / the bench simulator). */
interface SlotBoardLink {
    val description: String
    suspend fun exchange(request: ByteArray, timeoutMs: Int): ByteArray?

    class Serial(private val context: Context, private val provider: ISerialProvider, private val baud: Int) : SlotBoardLink {
        override val description = "串口 $baud"
        override suspend fun exchange(request: ByteArray, timeoutMs: Int): ByteArray? {
            if (!provider.isOpened()) {
                if (!provider.open(context)) return null
                provider.configure(baud)
            }
            return provider.exchange(request, SlotBoardProtocol.FRAME, timeoutMs)
        }
    }

    class Tcp(private val host: String, private val port: Int) : SlotBoardLink {
        override val description = "TCP $host:$port"
        private var socket: Socket? = null

        override suspend fun exchange(request: ByteArray, timeoutMs: Int): ByteArray? = withContext(Dispatchers.IO) {
            repeat(2) { attempt ->
                try {
                    val s = socket?.takeIf { it.isConnected && !it.isClosed } ?: Socket().also {
                        it.connect(InetSocketAddress(host, port), 2_000); it.tcpNoDelay = true; socket = it
                    }
                    s.soTimeout = timeoutMs
                    val input = s.getInputStream()
                    while (input.available() > 0) input.read(ByteArray(input.available()))  // a late reply isn't this one's
                    s.getOutputStream().apply { write(request); flush() }
                    return@withContext readFrame(input)
                } catch (e: java.net.SocketTimeoutException) {
                    return@withContext null
                } catch (e: Exception) {
                    Log.w(TAG, "TCP $host:$port: ${e.message}")
                    runCatching { socket?.close() }; socket = null
                    if (attempt == 1) return@withContext null
                }
            }
            null
        }

        private fun readFrame(input: InputStream): ByteArray? {
            val out = ByteArray(SlotBoardProtocol.FRAME)
            var n = 0
            while (n < out.size) {
                val r = input.read(out, n, out.size - n)
                if (r < 0) return null
                n += r
            }
            return out
        }
    }

    companion object { private const val TAG = "SlotBoardLink" }
}

/**
 * Flex's controller for our own machine: one VEND per unit, followed with RESULT until the drop sensor
 * has spoken. A slot whose motor jams or drops nothing is marked faulty (its tile greys out, a
 * VEND_SLOT_FAULT alert) and the product's other slots are tried. A VEND the board never answered
 * leaves it unknown whether anything fell: the sale stops there and only what was confirmed is kept
 * (docs/vending/mode2: when in doubt, charge less).
 */
class SlotBoardController(
    private val context: Context,
    private val link: SlotBoardLink,
    private val faults: SlotFaults = SlotFaults.Prefs(context),
    private val clock: () -> Long = System::currentTimeMillis,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) : FlexController {
    override val description = "货道驱动板（GS-SLOT v1，${link.description}）"
    override val connected = true

    private var seq = (clock() % 250).toInt() + 1
    private var silentSince = 0L
    private var offlineAlerted = false

    sealed class Vend {
        data class Dropped(val drops: Int) : Vend()
        /** The slot is at fault (jam, nothing fell, no such slot): try another. */
        data class SlotFailed(val code: Int) : Vend()
        /** The board refused for a reason that isn't the slot's (busy, door open): stop. */
        data class Refused(val code: Int) : Vend()
        /** No final answer: something may have fallen -- stop, keep only what was confirmed. */
        object Unknown : Vend()
    }

    override suspend fun ready(detail: (String) -> Unit, soldOut: (Set<String>) -> Unit, stock: (Map<String, Int>) -> Unit): Boolean {
        soldOut(faults.all())
        val s = nextSeq()
        val r = ask(SlotBoardProtocol.CMD_STATUS, s)
        if (r == null) {
            detail("驱动板没有应答（${link.description}）")
            noteSilence()
            return false
        }
        silentSince = 0L
        if (offlineAlerted) {
            offlineAlerted = false
            report("FLEX_BOARD_BACK_ONLINE", "INFO", "Slot board answering again")
        }
        val ready = r[0] and 1 != 0
        val door = r[0] and 2 != 0
        val temp = r[1].toByte().toInt()
        val faulty = faults.all()
        detail(buildString {
            append(if (ready && !door) "就绪" else if (door) "维护门开着" else "未就绪")
            if (temp != 0x7F) append(" · ${temp}°C")
            if (faulty.isNotEmpty()) append(" · 故障货道 ${faulty.sorted().joinToString(",")}")
        })
        return ready && !door
    }

    override suspend fun dispense(request: FlexController.DispenseRequest, onProgress: (FlexController.Progress) -> Unit): FlexController.DispenseOutcome {
        val units = request.quantity.coerceAtLeast(1)
        val slots = (listOf(request.slot) + request.alt_slots).distinct()
        var taken = 0
        val log = StringBuilder()
        unit@ for (u in 1..units) {
            if (clock() > request.deadline_ms && taken == 0) { log.append("deadline passed; "); break }
            for (slot in slots) {
                if (slot in faults.all()) continue
                when (val v = vendOnce(slot)) {
                    is Vend.Dropped -> {
                        taken++
                        if (v.drops > 1) {
                            log.append("$slot dropped ${v.drops}; ")
                            report("VEND_EXTRA_DROP", "WARNING", "${request.order_id}: slot $slot dropped ${v.drops} items for one (charged one)")
                        }
                        continue@unit
                    }
                    is Vend.SlotFailed -> {
                        log.append("$slot failed ${v.code}; ")
                        faults.add(slot)
                        report("VEND_SLOT_FAULT", "WARNING", "${request.order_id}: slot $slot ${resultName(v.code)} -- slot stopped, check the motor and drop sensor")
                    }
                    is Vend.Refused -> { log.append("$slot refused ${v.code}; "); break@unit }
                    Vend.Unknown -> {
                        log.append("$slot no final answer; ")
                        report("VEND_RESULT_UNKNOWN", "WARNING", "${request.order_id}: slot $slot never said whether it dropped -- not charged for it")
                        break@unit
                    }
                }
            }
            break // every slot of the product failed
        }
        Log.i(TAG, "Order ${request.order_id}: $taken of $units dropped. $log")
        return if (units == 1) FlexController.DispenseOutcome(taken == 1)
        else FlexController.DispenseOutcome(taken > 0, takenQuantity = taken)
    }

    /** One unit from [slot]. Also the technician's slot test. */
    suspend fun vendOnce(slot: String): Vend {
        val n = SlotBoardProtocol.slotNumber(slot) ?: return Vend.SlotFailed(SlotBoardProtocol.RESULT_BAD_SLOT)
        val s = nextSeq()
        // A repeated VEND with the same seq is the same order to the board (protocol §3), so a lost
        // reply can be asked again without a second drop.
        val accept = ask(SlotBoardProtocol.CMD_VEND, s, n ushr 8, n and 0xFF, MOTOR_TIMEOUT_S)
            ?: return Vend.Unknown
        when (accept[0]) {
            SlotBoardProtocol.ACCEPTED -> Unit
            SlotBoardProtocol.BAD_SLOT, SlotBoardProtocol.SLOT_FAULT -> return Vend.SlotFailed(SlotBoardProtocol.RESULT_BAD_SLOT)
            else -> return Vend.Refused(accept[0])
        }
        val until = clock() + (MOTOR_TIMEOUT_S + RESULT_GRACE_S) * 1000L
        while (clock() < until) {
            pause(POLL_MS)
            val r = ask(SlotBoardProtocol.CMD_RESULT, s, s) ?: continue
            if (r[0] != s) continue
            if (r[1] != SlotBoardProtocol.STATE_DONE) continue
            return when (r[2]) {
                SlotBoardProtocol.RESULT_OK -> if (r[3] >= 1) Vend.Dropped(r[3]) else Vend.SlotFailed(SlotBoardProtocol.RESULT_NO_DROP)
                else -> Vend.SlotFailed(r[2])
            }
        }
        return Vend.Unknown
    }

    private suspend fun ask(cmd: Int, s: Int, vararg data: Int): IntArray? {
        val req = SlotBoardProtocol.frame(cmd, s, *data)
        repeat(TRIES) {
            SlotBoardProtocol.reply(link.exchange(req, ANSWER_MS), cmd, s)?.let { return it }
        }
        return null
    }

    private fun nextSeq(): Int { seq = if (seq >= 255) 1 else seq + 1; return seq }

    private fun noteSilence() {
        val now = clock()
        if (silentSince == 0L) silentSince = now
        if (!offlineAlerted && now - silentSince >= OFFLINE_ALERT_MS) {
            offlineAlerted = true
            report("FLEX_BOARD_OFFLINE", "WARNING", "Slot board silent for ${OFFLINE_ALERT_MS / 60_000} min (${link.description}): sales paused")
        }
    }

    private fun report(code: String, severity: String, trace: String) {
        Log.w(TAG, "$code: $trace")
        DeviceRepository.getPersistedDeviceSn()?.let { DiagnosticManager.reportError(it, code, severity = severity, trace = trace) }
    }

    companion object {
        private const val TAG = "SlotBoard"
        const val MOTOR_TIMEOUT_S = 15
        private const val RESULT_GRACE_S = 5
        private const val ANSWER_MS = 1_000
        private const val TRIES = 2
        private const val POLL_MS = 300L
        private const val OFFLINE_ALERT_MS = 10 * 60_000L

        fun resultName(code: Int) = when (code) {
            SlotBoardProtocol.RESULT_MOTOR -> "motor jam"
            SlotBoardProtocol.RESULT_NO_DROP -> "nothing dropped"
            SlotBoardProtocol.RESULT_TIMEOUT -> "motor timeout"
            SlotBoardProtocol.RESULT_BAD_SLOT -> "no such slot"
            else -> "error $code"
        }
    }
}

/** Slots taken out of sale after a jam / no drop, until the technician clears them. Kept across restarts. */
interface SlotFaults {
    fun all(): Set<String>
    fun add(slot: String)
    fun clear()

    class Prefs(context: Context) : SlotFaults {
        private val prefs = context.getSharedPreferences("flex_slot_faults", Context.MODE_PRIVATE)
        override fun all(): Set<String> = prefs.getStringSet("slots", emptySet()).orEmpty().toSet()
        override fun add(slot: String) { prefs.edit().putStringSet("slots", all() + slot).apply() }
        override fun clear() { prefs.edit().remove("slots").apply() }
    }

    class Memory : SlotFaults {
        private val set = mutableSetOf<String>()
        override fun all() = set.toSet()
        override fun add(slot: String) { set += slot }
        override fun clear() = set.clear()
    }
}
