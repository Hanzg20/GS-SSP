package com.goldsky.ssp.demovmc

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.goldsky.ssp.demovmc.mdb.Box
import com.goldsky.ssp.demovmc.mdb.BoxStatus
import com.goldsky.ssp.demovmc.mdb.Mdb232
import com.goldsky.ssp.demovmc.mdb.RefusedException
import com.goldsky.ssp.demovmc.mdb.TcpTransport
import com.goldsky.ssp.demovmc.mdb.UsbTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class Link { NO_ADAPTER, WAIT_PERMISSION, NO_ANSWER, READY }

data class Conn(
    val link: Link = Link.NO_ADAPTER,
    val adapter: String? = null,
    val level: Int? = null,
    val resolution: Int? = null,
    val status: BoxStatus? = null,
    val detail: String? = null,
) {
    /** A sale can start: the box answers and the card reader behind it is neither faulty nor disabled. */
    val canSell: Boolean get() = link == Link.READY && status?.readerReady == true
}

enum class PayPhase { STARTING, TAP_FIRST, TAP, CANCELLING }
enum class FailReason { TIMEOUT, CANCELLED, DECLINED, OFFLINE, PRICE }

sealed interface Flow {
    object Browse : Flow
    data class Detail(val p: Product) : Flow
    data class Paying(val p: Product, val chargeCents: Int, val phase: PayPhase, val secondsLeft: Int) : Flow
    data class Vending(val p: Product, val chargeCents: Int) : Flow
    data class Done(val p: Product, val dispensed: Boolean) : Flow
    data class Failed(val p: Product, val reason: FailReason) : Flow
}

/**
 * The vending machine's brain (VMC). Talks to the YL-MDB232 box on one thread; the card reader
 * behind the box (an Aegis Vend terminal) takes the money. Nothing here approves a sale by itself:
 * only the reader's approval (box card state 2) moves a sale on to the drop.
 */
class VendMachine(app: Application) : AndroidViewModel(app) {
    private val store = Store(app)
    private val ioThread = Executors.newSingleThreadExecutor { r -> Thread(r, "mdb232") }.asCoroutineDispatcher()

    var products by mutableStateOf(store.loadProducts()); private set
    var settings by mutableStateOf(store.loadSettings()); private set
    var conn by mutableStateOf(Conn()); private set
    var flow by mutableStateOf<Flow>(Flow.Browse); private set
    var attract by mutableStateOf(false); private set
    val log = mutableStateListOf<String>()

    private var box: Box? = null
    private var configured = false
    private var fails = 0
    private var onUsb = false
    private var permissionPending = false   // asked once; wait for the answer or a replug, never re-ask every loop
    private var loops = 0
    private var selling = false
    private var cancelRequested = false
    private var retryNow = false
    private var saleJob: Job? = null
    private var lastTouch = SystemClock.uptimeMillis()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)

    init {
        viewModelScope.launch { linkLoop() }
        viewModelScope.launch {
            while (isActive) {
                delay(1000)
                val idle = (SystemClock.uptimeMillis() - lastTouch) / 1000
                if (!attract && flow == Flow.Browse && idle >= settings.attractAfterS) attract = true
                if (flow is Flow.Detail && idle >= 45) flow = Flow.Browse
            }
        }
    }

    private fun note(s: String) {
        val line = "${clock.format(Date())}  $s"
        viewModelScope.launch(Dispatchers.Main.immediate) {
            log.add(0, line)
            while (log.size > 300) log.removeAt(log.size - 1)
        }
    }

    // ---------------------------------------------------------------- link to the box

    private suspend fun linkLoop() {
        while (viewModelScope.isActive) {
            val b = box
            if (b == null) {
                openAdapter()
                if (box == null) waitOrRetry(2000)
                continue
            }
            // A USB adapter plugged in while we talk over the network wins: plug in and go.
            if (!selling && !onUsb && ++loops % 4 == 0 && io { UsbTransport.present(getApplication()) }) {
                note("USB adapter plugged in, switching from the network to USB")
                io { b.close() }; box = null; configured = false
                continue
            }
            if (!selling) {
                try {
                    if (!configured) configure(b)
                    val st = io { b.status() }
                    if (fails > 0 || conn.link != Link.READY) note("box answering")
                    fails = 0
                    if (st != conn.status) {
                        conn = conn.copy(link = Link.READY, status = st, detail = null)
                    }
                } catch (e: IOException) {
                    fails++
                    if (fails >= 10) {
                        io { b.close() }; box = null; configured = false
                    }
                    if (fails == 3) {
                        note("box not answering: ${e.message}")
                        conn = conn.copy(link = Link.NO_ANSWER, status = null, detail = e.message)
                        configured = false
                    }
                }
            }
            // The box turns its payment devices off after 10 s without a poll.
            waitOrRetry(if (conn.link == Link.READY) 500 else 1500)
        }
    }

    private suspend fun waitOrRetry(ms: Long) {
        var left = ms
        while (left > 0 && !retryNow) { delay(100); left -= 100 }
        retryNow = false
    }

    private suspend fun openAdapter() {
        val baud = settings.baud
        val address = settings.boxAddress.trim()
        // USB first when an adapter is plugged in; the network address is the fallback.
        val usbHere = io { UsbTransport.present(getApplication()) }
        if (!usbHere && address.isNotEmpty()) {
            val t = runCatching { io { TcpTransport.open(address) } }
            t.onSuccess {
                box = Box(it) { line -> note(line) }
                onUsb = false
                configured = false
                fails = 0
                note("box over TCP $address")
                conn = Conn(link = Link.NO_ANSWER, adapter = "TCP $address")
            }.onFailure {
                if (conn.detail != it.message) note("TCP $address: ${it.message}")
                conn = Conn(link = Link.NO_ADAPTER, adapter = "TCP $address", detail = it.message)
            }
            return
        }
        if (!usbHere) {
            if (conn.link != Link.NO_ADAPTER || conn.detail != null) conn = Conn(link = Link.NO_ADAPTER)
            return
        }
        if (permissionPending) return
        when (val r = io { UsbTransport.open(getApplication(), baud) }) {
            is UsbTransport.Open.Ok -> {
                box = Box(r.transport) { note(it) }
                onUsb = true
                configured = false
                fails = 0
                note("adapter ${r.name} open at ${settings.baud}")
                conn = Conn(link = Link.NO_ANSWER, adapter = r.name)
            }
            UsbTransport.Open.NoAdapter -> if (conn.link != Link.NO_ADAPTER) conn = Conn(link = Link.NO_ADAPTER)
            UsbTransport.Open.AskedPermission -> { permissionPending = true; note("asked for USB permission"); conn = Conn(link = Link.WAIT_PERMISSION) }
            is UsbTransport.Open.Failed -> conn = Conn(link = Link.NO_ADAPTER, detail = r.why)
        }
    }

    private suspend fun configure(b: Box) {
        val level = io { b.level() }
        val res = io { b.resolution() }
        io { b.reset() } // enables the card reader (and any coin / bill device) on the MDB bus
        configured = true
        note("box ready: MDB level box L${level ushr 8}, reader L${level and 0xFF}, resolution $res")
        conn = conn.copy(link = Link.READY, level = level, resolution = res)
    }

    fun usbAttached() { permissionPending = false; loops = 3; retryNow = true }
    fun usbPermissionAnswered() { permissionPending = false; retryNow = true }

    fun usbDetached() {
        permissionPending = false
        if (!onUsb) return   // some other USB device; the network link stays
        viewModelScope.launch {
            onUsb = false
            box?.let { b -> io { b.close() } }
            box = null
            configured = false
            note("adapter unplugged")
            conn = Conn(link = Link.NO_ADAPTER)
        }
    }

    fun resetBox() {
        viewModelScope.launch {
            val b = box ?: return@launch
            runCatching { configure(b) }.onFailure { note("reset failed: ${it.message}") }
        }
    }

    // ---------------------------------------------------------------- customer

    fun touched() {
        lastTouch = SystemClock.uptimeMillis()
        if (attract) attract = false
    }

    fun open(p: Product) { touched(); if (flow == Flow.Browse) flow = Flow.Detail(p) }
    fun back() { touched(); if (flow is Flow.Detail || flow is Flow.Failed || flow is Flow.Done) flow = Flow.Browse }
    fun cancel() { touched(); cancelRequested = true }

    fun setLang(l: Lang) { touched(); updateSettings(settings.copy(lang = l)) }

    fun pay(p: Product) {
        touched()
        if (saleJob?.isActive == true || p.soldOut) return
        cancelRequested = false
        saleJob = viewModelScope.launch { sell(p) }
    }

    private suspend fun sell(p: Product) {
        val charge = if (settings.testPrice) 10 else p.priceCents
        flow = Flow.Paying(p, charge, PayPhase.STARTING, SALE_TIMEOUT_S)
        val b = box
        if (b == null || !conn.canSell) return finish(p, FailReason.OFFLINE)
        val units = Mdb232.priceUnits(charge, conn.resolution ?: 0) ?: return finish(p, FailReason.PRICE)
        selling = true
        try {
            // A previous sale's approval must not be read as this one's.
            var st = io { b.status() }
            var waited = 0
            while (st.card == Mdb232.CARD_APPROVED && waited < 10) { delay(300); st = io { b.status() }; waited++ }
            if (st.card == Mdb232.CARD_APPROVED) { note("stale approval, resetting box"); io { b.reset() } }

            val deadline = SystemClock.uptimeMillis() + SALE_TIMEOUT_S * 1000L
            fun left() = ((deadline - SystemClock.uptimeMillis()) / 1000).toInt().coerceAtLeast(0)

            // MDB level 1/2 readers want the card before the price (box manual 3.2.5).
            val readerLevel = (conn.level ?: 0x0303) and 0xFF
            if (readerLevel in 1..2) {
                while (true) {
                    flow = Flow.Paying(p, charge, PayPhase.TAP_FIRST, left())
                    if (cancelRequested) return abort(b, p, FailReason.CANCELLED)
                    if (left() == 0) return abort(b, p, FailReason.TIMEOUT)
                    if (io { b.status() }.card == Mdb232.CARD_PRESENTED) break
                    delay(300)
                }
            }

            note("VEND REQUEST ${p.code} (item ${p.slot}) ${money(charge)}")
            io { b.vendRequest(p.slot, units) }
            // The box has no "declined" state: a card read (1) that falls back to idle (0) and stays
            // there 2 s means the reader turned the card down or the customer cancelled on it. Ending
            // early is safe: abort() sends VEND FAILURE and refuses a late approval again.
            var cardSeen = readerLevel in 1..2
            var idleSince = 0L
            while (true) {
                flow = Flow.Paying(p, charge, PayPhase.TAP, left())
                st = io { b.status() }
                if (st.card == Mdb232.CARD_APPROVED) break
                if (st.card == Mdb232.CARD_PRESENTED) { cardSeen = true; idleSince = 0L }
                if (cardSeen && st.card == 0) {
                    val now = SystemClock.uptimeMillis()
                    if (idleSince == 0L) idleSince = now
                    else if (now - idleSince >= DECLINE_SETTLE_MS) { note("card read, then idle again: declined or cancelled on the reader"); return abort(b, p, FailReason.DECLINED) }
                }
                if (cancelRequested) return abort(b, p, FailReason.CANCELLED)
                if (left() == 0) return abort(b, p, FailReason.TIMEOUT)
                delay(250)
            }

            note("approved ${money(charge)}")
            flow = Flow.Vending(p, charge)
            delay(VEND_ANIMATION_MS)
            val dispensed = settings.reportDispensed
            var sent = false
            repeat(3) { if (!sent) sent = runCatching { io { b.vendResult(dispensed) } }.isSuccess }
            note(if (dispensed) "VEND SUCCESS sent=$sent" else "VEND FAILURE sent=$sent (reader refunds)")
            if (dispensed) {
                products = products.map { if (it.slot == p.slot) it.copy(stock = (it.stock - 1).coerceAtLeast(0)) else it }
                store.saveProducts(products)
            }
            flow = Flow.Done(p, dispensed)
        } catch (e: IOException) {
            note("sale stopped: ${if (e is RefusedException) "box refused the vend" else e.message}")
            abort(b, p, FailReason.OFFLINE)
            return
        } finally {
            selling = false
        }
        delay(DONE_SCREEN_MS)
        if (flow is Flow.Done) { flow = Flow.Browse; touched() }
    }

    /** No approval: tell the reader nothing came out, and keep telling it if an approval lands late. */
    private suspend fun abort(b: Box, p: Product, reason: FailReason) {
        val f = flow
        if (f is Flow.Paying) flow = f.copy(phase = PayPhase.CANCELLING)
        runCatching { io { b.vendResult(false) } }
        note("sale ${reason.name.lowercase()}: VEND FAILURE sent")
        repeat(12) {
            delay(250)
            val st = runCatching { io { b.status() } }.getOrNull()
            if (st?.card == Mdb232.CARD_APPROVED) {
                note("late approval -> VEND FAILURE (reader refunds)")
                runCatching { io { b.vendResult(false) } }
                delay(500)
            }
        }
        finish(p, reason)
    }

    private suspend fun finish(p: Product, reason: FailReason) {
        flow = Flow.Failed(p, reason)
        delay(FAILED_SCREEN_MS)
        if (flow is Flow.Failed) { flow = Flow.Browse; touched() }
    }

    // ---------------------------------------------------------------- staff panel

    fun updateSettings(s: Settings) {
        val baudChanged = s.baud != settings.baud || s.boxAddress != settings.boxAddress
        settings = s
        store.saveSettings(s)
        if (baudChanged) viewModelScope.launch { box?.let { b -> io { b.close() } }; box = null; configured = false; retryNow = true }
    }

    fun updateProduct(old: Product, new: Product) {
        products = products.map { if (it === old) new else it }.sortedBy { it.slot }
        store.saveProducts(products)
    }

    fun refillAll() {
        products = products.map { it.copy(stock = it.capacity) }
        store.saveProducts(products)
    }

    fun restoreCatalog() {
        products = defaultCatalog()
        store.saveProducts(products)
    }

    /** Serial I/O runs on its own thread; everything else (and all Compose state) stays on main. */
    private suspend fun <T> io(block: () -> T): T = withContext(ioThread) { block() }

    override fun onCleared() {
        box?.close()
        ioThread.close()
    }

    companion object {
        const val SALE_TIMEOUT_S = 60
        const val VEND_ANIMATION_MS = 4200L
        const val DECLINE_SETTLE_MS = 2000L
        const val DONE_SCREEN_MS = 7000L
        const val FAILED_SCREEN_MS = 6000L
    }
}
