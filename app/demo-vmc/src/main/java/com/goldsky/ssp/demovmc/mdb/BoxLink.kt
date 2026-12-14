package com.goldsky.ssp.demovmc.mdb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.SystemClock
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

/** Bytes in / out; the USB adapter in the app, a fake in tests. */
interface BoxTransport {
    fun write(bytes: ByteArray)
    fun read(buf: ByteArray, timeoutMs: Int): Int
    fun close()
}

class UsbTransport private constructor(private val port: UsbSerialPort) : BoxTransport {
    override fun write(bytes: ByteArray) = port.write(bytes, 500)
    override fun read(buf: ByteArray, timeoutMs: Int): Int = port.read(buf, timeoutMs)
    override fun close() { runCatching { port.close() } }

    sealed interface Open {
        data class Ok(val transport: UsbTransport, val name: String) : Open
        object NoAdapter : Open
        object AskedPermission : Open
        data class Failed(val why: String) : Open
    }

    companion object {
        const val ACTION_PERMISSION = "com.goldsky.ssp.demovmc.USB_PERMISSION"

        /** A USB serial adapter (CH340, FTDI, CP210x, PL2303...) is plugged in. */
        fun present(context: Context): Boolean {
            val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
            return UsbSerialProber.getDefaultProber().findAllDrivers(usb).isNotEmpty()
        }

        fun open(context: Context, baud: Int): Open {
            val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
            val driver = UsbSerialProber.getDefaultProber().findAllDrivers(usb).firstOrNull() ?: return Open.NoAdapter
            if (!usb.hasPermission(driver.device)) {
                val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val pi = PendingIntent.getBroadcast(
                    context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName), flags,
                )
                usb.requestPermission(driver.device, pi)
                return Open.AskedPermission
            }
            val conn = usb.openDevice(driver.device) ?: return Open.Failed("USB open refused")
            val port = driver.ports.first()
            return try {
                port.open(conn)
                port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
                runCatching { port.dtr = true; port.rts = true }
                Open.Ok(UsbTransport(port), driver.javaClass.simpleName.removeSuffix("SerialDriver"))
            } catch (e: IOException) {
                runCatching { port.close() }
                Open.Failed(e.message ?: "open failed")
            }
        }
    }
}

/**
 * The box over the network: a serial-to-Ethernet bridge in front of the box, or, for building
 * screens on an emulator, tools/mdb232-vmc/mdb232_box_sim.py. Address "host:port".
 */
class TcpTransport private constructor(private val socket: Socket) : BoxTransport {
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    override fun write(bytes: ByteArray) { output.write(bytes); output.flush() }
    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        socket.soTimeout = timeoutMs.coerceAtLeast(1)
        return try {
            val n = input.read(buf)
            if (n < 0) throw IOException("connection closed") else n
        } catch (e: SocketTimeoutException) { 0 }
    }
    override fun close() { runCatching { socket.close() } }

    companion object {
        fun open(address: String): TcpTransport {
            val host = address.substringBeforeLast(':')
            val port = address.substringAfterLast(':').toIntOrNull() ?: 9200
            val s = Socket()
            s.connect(InetSocketAddress(host, port), 2000)
            s.tcpNoDelay = true
            return TcpTransport(s)
        }
    }
}

/** One request, one answer. Callers serialise (the view model does it on one thread). */
class Box(private val t: BoxTransport, private val log: (String) -> Unit) {
    private val buf = ByteArray(64)

    fun xfer(req: ByteArray, timeoutMs: Long = 800): IntArray {
        // Drop anything stale first.
        while (t.read(buf, 5) > 0) Unit
        t.write(req)
        val ans = ByteArray(64)
        var n = 0
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < end) {
            val got = t.read(buf, 50)
            if (got > 0) {
                System.arraycopy(buf, 0, ans, n, minOf(got, ans.size - n))
                n = minOf(n + got, ans.size)
                val want = Mdb232.answerLength(req, ans, n)
                if (want != null && n >= want) {
                    val frame = ans.copyOf(want)
                    log(">> ${req.hex()}\n<< ${frame.hex()}")
                    return Mdb232.parse(req, frame)
                }
            }
        }
        log(">> ${req.hex()}\n<< ${if (n == 0) "(nothing)" else ans.hex(n)}")
        throw IOException(if (n == 0) "no answer" else "incomplete answer")
    }

    fun status() = BoxStatus(xfer(Mdb232.readRegs(Mdb232.REG_STATUS, 1))[0])
    fun level() = xfer(Mdb232.readRegs(Mdb232.REG_LEVEL, 1))[0]
    fun resolution() = xfer(Mdb232.readRegs(Mdb232.REG_RESOLUTION, 1))[0]
    fun reset() { xfer(Mdb232.writeReg(Mdb232.REG_RESET, 1)) }
    fun vendRequest(slot: Int, units: Int) { xfer(Mdb232.writeRegs(Mdb232.REG_VEND, intArrayOf(slot, units))) }
    fun vendResult(dispensed: Boolean) { xfer(Mdb232.writeReg(Mdb232.REG_RESULT, if (dispensed) 1 else 0)) }

    fun close() = t.close()
}
