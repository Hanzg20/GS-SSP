package com.goldsky.ssp.grab

import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.goldsky.ssp.DeviceAdapter
import com.goldsky.ssp.flex.logic.FlexPayment
import com.goldsky.ssp.grab.logic.GrabBill
import com.goldsky.ssp.grab.logic.GrabController
import com.goldsky.ssp.grab.logic.GrabJournal
import com.goldsky.ssp.grab.logic.GrabSession
import com.goldsky.ssp.model.forVertical
import com.goldsky.ssp.payment.ConfigManager
import com.goldsky.ssp.payment.DeviceRepository
import com.goldsky.ssp.payment.DiagnosticManager
import com.goldsky.ssp.payment.PaymentProviderFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.resume

/**
 * Aegis Grab, the AI open-door fridge (docs/vending/mode3_aegis_grab.md): tap a card -> a fixed $15
 * hold -> the cabinet unlocks -> the customer takes and closes the door -> the cabinet's recognition
 * says what was taken -> the hold is completed for the sure part only; unsure / unknown lines and
 * no result at all go to Cael's review queue. Card only for now (VIP balance later).
 *
 * Money rules: a hold that was asked for is either completed or released -- never left. A session
 * the cabinet never answered stays held while it may still answer (24 h, it is asked again by the
 * same id), then is released: GoldSky charges too little rather than wrongly.
 */
class GrabViewModel(application: Application) : AndroidViewModel(application) {

    sealed class State {
        object Unavailable : State()
        object Ready : State()
        object Authorizing : State()
        object Opening : State()
        /** [sinceMs]: SystemClock.elapsedRealtime() when the door was unlocked. */
        data class DoorOpen(val sinceMs: Long, val longOpen: Boolean = false) : State()
        object Recognizing : State()
        data class Receipt(val bill: GrabBill.Bill, val charged: Int, val completed: Boolean) : State()
        /** No result from the cabinet yet: the receipt comes later (or nothing is charged). */
        object ReceiptLater : State()
        data class NotOpened(val givenBack: Boolean) : State()
        data class Declined(val reason: String? = null) : State()
    }

    private val _state = MutableStateFlow<State>(State.Unavailable)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _french = MutableStateFlow(false)
    val french: StateFlow<Boolean> = _french.asStateFlow()
    fun toggleLanguage() { _french.value = !_french.value }

    data class ShelfItem(val name: String, val cents: Int, val imageUrl: String?)
    private val _shelf = MutableStateFlow<List<ShelfItem>>(emptyList())
    val shelf: StateFlow<List<ShelfItem>> = _shelf.asStateFlow()
    private var catalog: List<GrabBill.Product> = emptyList()

    var controller: GrabController = GrabController.load(application)
        private set
    private val _controllerDetail = MutableStateFlow("")
    val controllerDetail: StateFlow<String> = _controllerDetail.asStateFlow()
    private val _controllerReady = MutableStateFlow<Boolean?>(null)
    val controllerReady: StateFlow<Boolean?> = _controllerReady.asStateFlow()

    private val onQ3mini = DeviceAdapter.getModel() == DeviceAdapter.HardwareModel.WIZARPOS_Q3MINI
    /** Emulator (debuggable, off the Q3mini): a stand-in payment, nothing recorded -- as Flex. */
    val simulated = !onQ3mini && (application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    private val payment: FlexPayment? = when {
        onQ3mini -> runCatching { FlexPayment.Real(PaymentProviderFactory.getPaymentProvider(application, "WIZARPOS")) }
            .onFailure { Log.e(TAG, "No WIZARPOS payment provider: ${it.message}") }.getOrNull()
        simulated -> FlexPayment.Simulated()
        else -> null
    }

    private var locked = false
    private var away = false
    private var resultJob: Job? = null
    /** Recovery is using the card terminal: no new session meanwhile. */
    @Volatile private var recovering = false
    private var cabinetSilentSince = 0L
    private var cabinetAlerted = false

    val idle: Boolean get() = _state.value.let { it is State.Ready || it is State.Unavailable }
    private val currency get() = if (com.goldsky.ssp.common.CoreConfig.region == "CA") "CAD" else "USD"

    init {
        if (payment != null && !simulated) viewModelScope.launch { recover() }
        viewModelScope.launch {
            var round = 0
            while (true) {
                checkController()
                if (!simulated) {
                    // Held sessions still waiting for the cabinet's result: asked again every minute.
                    if (++round % 6 == 0 && idle) runCatching { recover() }
                    runCatching { GrabJournal.sync(getApplication(), currency) }
                }
                delay(CHECK_MS)
            }
        }
    }

    // ---------------------------------------------------------------- setup

    fun refreshItems() {
        val products = ConfigManager.getConfig()?.products.orEmpty().forVertical(VERTICAL).filter { it.is_active && it.price_cents > 0 }
        catalog = products.map { p ->
            val sku = p.attributes?.get("sku")?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
            GrabBill.Product(p.id, p.name, p.price_cents, sku)
        }
        _shelf.value = products.sortedBy { it.name }.map { ShelfItem(it.name, it.price_cents, it.image_url) }
        applyAvailability()
    }

    fun setController(url: String, token: String) {
        GrabController.save(getApplication(), url, token)
        controller = GrabController.load(getApplication())
        _controllerReady.value = null
        Log.i(TAG, "Cabinet: ${controller.description}")
        viewModelScope.launch { checkController() }
    }

    fun setLocked(on: Boolean) { locked = on; applyAvailability() }
    fun setAway(on: Boolean) { away = on; applyAvailability() }

    suspend fun checkController() {
        val c = controller
        if (!c.connected) {
            _controllerReady.value = null
            _controllerDetail.value = c.description
            applyAvailability()
            return
        }
        val s = c.status()
        val ready = s != null && s.ready && s.door == "CLOSED" && s.locked
        _controllerDetail.value = when {
            s == null -> "没有应答"
            !s.ready -> "未就绪" + (s.message?.let { "：$it" } ?: "")
            s.door != "CLOSED" -> "门没关"
            !s.locked -> "门没锁上"
            else -> "就绪"
        } + (s?.temp_c?.let { " · %.1f°C".format(it) } ?: "")
        _controllerReady.value = ready
        noteCabinet(s != null)
        applyAvailability()
    }

    private fun applyAvailability() {
        val can = payment != null && !locked && !away && catalog.isNotEmpty() && _controllerReady.value == true
        when (_state.value) {
            State.Ready -> if (!can) _state.value = State.Unavailable
            State.Unavailable -> if (can) _state.value = State.Ready
            else -> Unit
        }
    }

    // ---------------------------------------------------------------- one door opening

    fun start() {
        val pay = payment ?: return
        if (_state.value != State.Ready || recovering) return
        val id = "GRB-${System.currentTimeMillis()}"
        journal(GrabSession(id = id, status = "PAYING"))
        _state.value = State.Authorizing
        pay.hold(GrabBill.HOLD_CENTS, id) { r ->
            viewModelScope.launch {
                when (r) {
                    is FlexPayment.Result.Approved -> {
                        GrabJournal.update(getApplication(), id) {
                            it.copy(paymentStatus = "AUTHORIZED", authCode = r.authCode, entryMode = r.entryMode,
                                cardBrand = r.card?.brand, cardBin = r.card?.bin, acquirerResponse = pay.answers(id))
                        }
                        openDoor(pay, id)
                    }
                    FlexPayment.Result.Declined -> {
                        forget(id)
                        show(State.Declined())
                    }
                    is FlexPayment.Result.Failed -> {
                        // The card terminal didn't say: release anything that may be held.
                        release(pay, id, "FAILED")
                        show(State.Declined(r.message))
                    }
                }
            }
        }
    }

    private suspend fun openDoor(pay: FlexPayment, id: String) {
        _state.value = State.Opening
        val now = System.currentTimeMillis()
        val (ok, why) = controller.open(GrabController.OpenRequest(id, GrabBill.HOLD_CENTS, currency,
            DeviceRepository.getPersistedDeviceSn().orEmpty(), now + OPEN_BY_MS))
        if (!ok) {
            Log.w(TAG, "Session $id: cabinet refused to open ($why)")
            // It may have unlocked anyway and only the answer was lost: ask once by the same id.
            val s = controller.session(id)
            if (s == null || s.state == "FAILED" || s.state == "NOT_OPENED") {
                release(pay, id, "RELEASED")
                show(State.NotOpened(givenBack = true))
                return
            }
        }
        GrabJournal.update(getApplication(), id) { it.copy(status = "OPEN", openedAt = now) }
        follow(pay, id)
    }

    /** The cabinet's stages until its result; the door can stay open as long as the customer likes. */
    private fun follow(pay: FlexPayment, id: String) {
        resultJob?.cancel()
        resultJob = viewModelScope.launch {
            val opened = android.os.SystemClock.elapsedRealtime()
            _state.value = State.DoorOpen(opened)
            var lastAnswer = opened
            var closedAt = 0L
            var alerted = false
            while (true) {
                delay(POLL_MS)
                val now = android.os.SystemClock.elapsedRealtime()
                val s = controller.session(id)
                if (s != null) lastAnswer = now
                when (s?.state) {
                    "OPENING", "OPEN", null -> {
                        val st = _state.value
                        if (s?.state == "OPEN" || st is State.DoorOpen) {
                            val long = now - opened > DOOR_REMIND_MS
                            if (st !is State.DoorOpen || st.longOpen != long) _state.value = State.DoorOpen(opened, long)
                            if (!alerted && now - opened > DOOR_ALERT_MS) {
                                alerted = true
                                report("GRAB_DOOR_OPEN", "WARNING", "Session $id: door open over ${DOOR_ALERT_MS / 60_000} min")
                            }
                        }
                    }
                    "CLOSED", "RECOGNIZING" -> {
                        if (closedAt == 0L) {
                            closedAt = now
                            GrabJournal.update(getApplication(), id) { it.copy(status = "RECOGNIZING", closedAt = System.currentTimeMillis()) }
                        }
                        _state.value = State.Recognizing
                    }
                    "DONE" -> { settle(pay, id, s); return@launch }
                    "NOT_OPENED" -> {
                        release(pay, id, "RELEASED")
                        show(State.NotOpened(givenBack = true))
                        return@launch
                    }
                    "FAILED" -> { noResult(id, s.message); return@launch }
                }
                // Closed and no result in time, or the cabinet silent too long: the receipt comes later.
                if ((closedAt != 0L && now - closedAt > RESULT_WAIT_MS) || now - lastAnswer > SILENT_MS) {
                    noResult(id, "no result")
                    return@launch
                }
            }
        }
    }

    private suspend fun settle(pay: FlexPayment, id: String, s: GrabController.Session) {
        val bill = GrabBill.bill(s.items, catalog, s.needs_review)
        val recognition = runCatching { GrabController.json.encodeToJsonElement(s).jsonObject }.getOrNull()
        GrabJournal.update(getApplication(), id) {
            it.copy(status = "RECOGNIZING", lines = bill.lines, unsureCents = bill.unsureCents, overCents = bill.overCents,
                recognition = recognition, media = s.media, reviewReason = bill.reviewReason, closedAt = it.closedAt ?: System.currentTimeMillis())
        }
        if (bill.overCents > 0) report("GRAB_OVER_HOLD", "WARNING", "Session $id: ${bill.overCents} cents taken above the hold, not charged")
        if (bill.needsReview) report("GRAB_REVIEW", "WARNING", "Session $id: ${bill.reviewReason} -- ${bill.unsureCents} cents not charged, check it in Cael")
        if (bill.chargeCents == 0) {
            release(pay, id, if (bill.needsReview) "REVIEW" else "SETTLED")
            show(State.Receipt(bill, 0, completed = true))
            return
        }
        val ok = complete(pay, id, bill.chargeCents)
        val settledRef = if (ok && !simulated) pay.settledRef(id) else null
        GrabJournal.update(getApplication(), id) {
            if (ok) it.copy(status = if (bill.needsReview) "REVIEW" else "SETTLED", chargedCents = bill.chargeCents,
                paymentStatus = "PAID", settleRef = settledRef, settledAt = System.currentTimeMillis(),
                acquirerResponse = pay.answers(id) ?: it.acquirerResponse)
            // Taken, but the completion was refused: the hold lapses, nothing charged.
            else it.copy(status = "REVIEW", chargedCents = 0, paymentStatus = "CANCELLED", reviewReason = "COMPLETION_FAILED",
                settledAt = System.currentTimeMillis())
        }
        if (!ok) report("GRAB_COMPLETION_FAILED", "WARNING", "Session $id: completion of ${bill.chargeCents} cents refused -- not charged")
        show(State.Receipt(bill, if (ok) bill.chargeCents else 0, ok))
    }

    /** No result yet: the hold stays, recovery keeps asking the cabinet by the same id (24 h). */
    private fun noResult(id: String, why: String?) {
        Log.w(TAG, "Session $id: no result ($why) -- held, asked again later")
        GrabJournal.update(getApplication(), id) { it.copy(status = "REVIEW", reviewReason = "NO_RESULT") }
        report("GRAB_REVIEW", "WARNING", "Session $id: the cabinet gave no result ($why) -- hold kept, retried for 24 h")
        show(State.ReceiptLater)
    }

    // ---------------------------------------------------------------- recovery

    /**
     * On start, and every [CHECK_MS] while idle: every session whose money isn't decided.
     * PAYING = the card may have been held -> released. Held with no result -> asked again; DONE ->
     * settled; still nothing after [GIVE_UP_MS] -> released.
     */
    private suspend fun recover() {
        val pay = payment ?: return
        if (recovering) return
        recovering = true
        try { recoverAll(pay) } finally { recovering = false }
    }

    private suspend fun recoverAll(pay: FlexPayment) {
        for (s in GrabJournal.unfinished(getApplication())) {
            if (_state.value !is State.Ready && _state.value !is State.Unavailable) return
            when {
                s.status == "PAYING" || s.paymentStatus == null -> release(pay, s.id, "RELEASED")
                else -> {
                    val r = controller.session(s.id)
                    when {
                        r?.done == true -> settleQuietly(pay, s.id, r)
                        r?.state == "NOT_OPENED" -> release(pay, s.id, "RELEASED")
                        System.currentTimeMillis() - s.createdAt > GIVE_UP_MS -> {
                            report("GRAB_RELEASED_NO_RESULT", "WARNING", "Session ${s.id}: no result in 24 h -- hold released, nothing charged")
                            release(pay, s.id, "RELEASED")
                        }
                    }
                }
            }
        }
    }

    /** As [settle], without taking the screen (a customer may be at the cabinet). */
    private suspend fun settleQuietly(pay: FlexPayment, id: String, r: GrabController.Session) {
        val bill = GrabBill.bill(r.items, catalog, r.needs_review)
        if (bill.chargeCents == 0) { release(pay, id, if (bill.needsReview) "REVIEW" else "SETTLED"); return }
        val ok = complete(pay, id, bill.chargeCents)
        GrabJournal.update(getApplication(), id) {
            it.copy(status = if (ok && !bill.needsReview) "SETTLED" else "REVIEW", chargedCents = if (ok) bill.chargeCents else 0,
                paymentStatus = if (ok) "PAID" else "CANCELLED", lines = bill.lines, unsureCents = bill.unsureCents,
                overCents = bill.overCents, reviewReason = if (ok) bill.reviewReason else "COMPLETION_FAILED",
                settledAt = System.currentTimeMillis(), media = r.media)
        }
        Log.i(TAG, "Recovered $id: ${if (ok) "charged ${bill.chargeCents}" else "completion refused"}")
    }

    // ---------------------------------------------------------------- money helpers

    private suspend fun complete(pay: FlexPayment, id: String, cents: Int): Boolean =
        suspendCancellableCoroutine { c -> pay.complete(id, cents) { ok -> if (c.isActive) c.resume(ok) } }

    /** Release the hold [id]; [status] = the session's final status. A failed release lapses by itself. */
    private suspend fun release(pay: FlexPayment, id: String, status: String) {
        val ok = suspendCancellableCoroutine<Boolean> { c -> pay.release(id) { ok -> if (c.isActive) c.resume(ok) } }
        if (!ok) Log.w(TAG, "Hold $id not released -- it expires by itself")
        GrabJournal.update(getApplication(), id) {
            it.copy(status = status, chargedCents = 0, paymentStatus = "VOIDED", settledAt = System.currentTimeMillis())
        }
    }

    private fun journal(s: GrabSession) { if (!simulated) GrabJournal.put(getApplication(), s) }
    private fun forget(id: String) {
        GrabJournal.update(getApplication(), id) { it.copy(status = "FAILED", paymentStatus = "VOIDED", chargedCents = 0) }
    }

    private fun show(s: State) {
        _state.value = s
        viewModelScope.launch {
            delay(if (s is State.Receipt) RECEIPT_MS else RESULT_MS)
            if (_state.value == s) {
                _state.value = State.Unavailable
                applyAvailability()
                viewModelScope.launch { recover() }
            }
        }
    }

    private fun noteCabinet(answered: Boolean) {
        val now = System.currentTimeMillis()
        if (answered) {
            if (cabinetAlerted) report("GRAB_CABINET_BACK_ONLINE", "INFO", "Cabinet answering again")
            cabinetSilentSince = 0L; cabinetAlerted = false
            return
        }
        if (cabinetSilentSince == 0L) cabinetSilentSince = now
        if (!cabinetAlerted && now - cabinetSilentSince > CABINET_ALERT_MS) {
            cabinetAlerted = true
            report("GRAB_CABINET_OFFLINE", "WARNING", "Cabinet silent for ${CABINET_ALERT_MS / 60_000} min (${controller.description}): sales paused")
        }
    }

    private fun report(code: String, severity: String, trace: String) {
        Log.w(TAG, "$code: $trace")
        if (simulated) return
        DeviceRepository.getPersistedDeviceSn()?.let { DiagnosticManager.reportError(it, code, severity = severity, trace = trace) }
    }

    companion object {
        private const val TAG = "AegisGrab"
        const val VERTICAL = "GRAB"
        private const val CHECK_MS = 10_000L
        private const val POLL_MS = 700L
        private const val OPEN_BY_MS = 30_000L
        const val DOOR_REMIND_MS = 60_000L
        private const val DOOR_ALERT_MS = 3 * 60_000L
        private const val RESULT_WAIT_MS = 60_000L
        private const val SILENT_MS = 90_000L
        private const val GIVE_UP_MS = 24L * 3600_000
        private const val CABINET_ALERT_MS = 10 * 60_000L
        private const val RECEIPT_MS = 15_000L
        private const val RESULT_MS = 6_000L
    }
}
