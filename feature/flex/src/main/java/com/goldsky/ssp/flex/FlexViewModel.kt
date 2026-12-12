package com.goldsky.ssp.flex

import android.app.Application
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.goldsky.ssp.DeviceAdapter
import com.goldsky.ssp.flex.logic.FlexController
import com.goldsky.ssp.flex.logic.FlexOrder
import com.goldsky.ssp.flex.logic.FlexPayment
import com.goldsky.ssp.flex.logic.FlexRecovery
import com.goldsky.ssp.flex.logic.FlexSyncWorker
import com.goldsky.ssp.flex.logic.OrderRepository
import com.goldsky.ssp.flex.logic.SaleReason
import com.goldsky.ssp.flex.logic.VipScan
import com.goldsky.ssp.model.forVertical
import com.goldsky.ssp.payment.ConfigManager
import com.goldsky.ssp.payment.DeviceRepository
import com.goldsky.ssp.payment.DiagnosticManager
import com.goldsky.ssp.payment.PaymentProviderFactory
import com.goldsky.ssp.payment.VipDeductResult
import com.goldsky.ssp.payment.VipRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Aegis Flex (owner, 2026-11-05): the customer picks on the terminal and pays there; the
 * partner's own controller ([FlexController]) hands the product over. Started from Aegis Vend's
 * showcase grid; the money rules are Vend's:
 *  - the sale is journaled before the card is asked for, so a crash is given back on the next
 *    start (FlexRecovery);
 *  - approved, then the controller is told; only its "dispensed" keeps the money -- anything
 *    else reverses the sale (void, else refund), never charged-but-unfulfilled;
 *  - a reversal that fails goes to Cael as PAID / FAILED (CRITICAL) for a refund by hand.
 * A VIP member code pays the same way: deducted, then given back (vip_refund) if not dispensed.
 */
class FlexViewModel(application: Application) : AndroidViewModel(application) {

    /**
     * [number]: shown on its tile. [quantity]: units the controller hands over (attributes.quantity,
     * else 1). [art]: a drawn, animated picture for the tile (attributes.art, e.g. "firewood"),
     * used before [imageUrl]. [unit] / [unitFr]: what one of [quantity] is called on the pickup
     * screen (attributes.unit / unit_fr, singular, e.g. "bag" / "sac"; default item / article).
     */
    data class Item(
        val number: String, val name: String, val cents: Int,
        val imageUrl: String? = null, val productId: String? = null, val quantity: Int = 1, val art: String? = null,
        val unit: String? = null, val unitFr: String? = null,
        /** Other slots holding the same product (attributes.slots), for our own machine's driver board. */
        val altSlots: List<String> = emptyList(),
    )

    sealed class State {
        /** The terminal can't sell: no payment app, no products from Cael, or locked. */
        object Unavailable : State()
        /** The grid; what's picked is [selected], so picking doesn't redraw the screen. */
        object Choosing : State()
        data class Authorizing(val item: Item) : State()
        /** The VIP member code is being scanned. */
        data class Scanning(val item: Item) : State()
        data class Dispensing(val item: Item) : State()
        /** v1.1 controller: the shutter is opening. */
        data class Opening(val item: Item) : State()
        /** v1.1: the shutter is open -- take them; the countdown runs to [pickupEndsAt]. */
        data class Pickup(val item: Item) : State()
        /** v1.1: pickup over ([timeout] = the window ran out), the controller is closing and weighing. */
        data class Closing(val item: Item, val timeout: Boolean) : State()
        /**
         * Handed over and [chargedCents] charged (a pre-authorization settles at what the controller
         * says, so it can be less than the price); [vip] = paid from a VIP card, whose balance is now
         * [vipBalanceCents]. [taken]: how many the controller saw taken (v1.1; null = a v1 controller);
         * [refundOwedCents]: a charged sale that took fewer -- the operator refunds the difference.
         */
        data class Done(
            val item: Item, val chargedCents: Int, val vip: Boolean = false, val vipBalanceCents: Int? = null,
            val taken: Int? = null, val refundOwedCents: Int = 0,
        ) : State()
        /** Paid but not handed over: [givenBack] false = the reversal failed, a refund by hand is owed. */
        data class NotDispensed(val item: Item, val givenBack: Boolean, val vip: Boolean = false) : State()
        /** [reason] null = the card was declined. */
        data class Declined(val item: Item, val reason: SaleReason? = null) : State()
    }

    private val _state = MutableStateFlow<State>(State.Unavailable)
    val state: StateFlow<State> = _state.asStateFlow()

    private val _selected = MutableStateFlow<Item?>(null)
    val selected: StateFlow<Item?> = _selected.asStateFlow()

    private val _items = MutableStateFlow<List<Item>>(emptyList())
    val items: StateFlow<List<Item>> = _items.asStateFlow()

    private val _french = MutableStateFlow(false)
    val french: StateFlow<Boolean> = _french.asStateFlow()

    /** Cael's payment methods for this store (KioskSettings.payment_method_mode), as Wash / Vend. */
    private val _payMode = MutableStateFlow(com.goldsky.ssp.model.PaymentMethodMode.CARD_ONLY)
    val payMode: StateFlow<Int> = _payMode.asStateFlow()

    /** The partner's controller, set in the technician panel (FlexController.load). */
    var controller: FlexController = FlexController.load(application)
        private set

    /** Is the controller there and ready (null = none set up)? Checked every [CONTROLLER_CHECK_MS]. */
    private val _controllerReady = MutableStateFlow<Boolean?>(null)
    val controllerReady: StateFlow<Boolean?> = _controllerReady.asStateFlow()

    /** The slots the controller has run out of: grey tiles, not sold (none set up = none). */
    private val _soldOut = MutableStateFlow<Set<String>>(emptySet())
    val soldOut: StateFlow<Set<String>> = _soldOut.asStateFlow()

    /** Units left per slot, as the controller counts them (v1.1), for the technician panel. */
    private val _stock = MutableStateFlow<Map<String, Int>>(emptyMap())
    val stock: StateFlow<Map<String, Int>> = _stock.asStateFlow()

    /** v1.1 pickup countdown: when it ends, on SystemClock.elapsedRealtime(); re-synced on every answer. */
    private val _pickupEndsAt = MutableStateFlow(0L)
    val pickupEndsAt: StateFlow<Long> = _pickupEndsAt.asStateFlow()

    /** The last check's words, for the technician panel. */
    private val _controllerDetail = MutableStateFlow("")
    val controllerDetail: StateFlow<String> = _controllerDetail.asStateFlow()

    private val onQ3mini = DeviceAdapter.getModel() == DeviceAdapter.HardwareModel.WIZARPOS_Q3MINI
    /** Emulator (debuggable, off the Q3mini): a stand-in payment, nothing recorded. */
    val simulated = !onQ3mini &&
        (application.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private val payment: FlexPayment? = when {
        onQ3mini -> runCatching { FlexPayment.Real(PaymentProviderFactory.getPaymentProvider(application, "WIZARPOS")) }
            .onFailure { Log.e(TAG, "No WIZARPOS payment provider: ${it.message}") }.getOrNull()
        simulated -> FlexPayment.Simulated()
        else -> null
    }

    private var timer: Job? = null
    private var locked = false
    /** Another of this app's screens is in front (VIP page, technician checks): no sales meanwhile. */
    private var away = false

    /** Nothing under way: ads, the technician panel and remote recalls only then. */
    val idle: Boolean get() = _state.value.let { it is State.Choosing || it is State.Unavailable }

    init {
        OrderRepository.init(application)
        if (payment != null && !simulated) {
            FlexRecovery.run(application, payment) { triggerSync() }
            triggerSync()
        }
        applyAvailability()
        watchController()
    }

    /** Technician panel / Cael (SET_CONTROLLER): a new controller address (blank = none). Checked at once. */
    fun setController(url: String, token: String) {
        FlexController.save(getApplication(), url, token)
        controller = FlexController.load(getApplication())
        Log.i(TAG, "Controller: ${controller.description}")
        _controllerReady.value = null
        _controllerVersion.value++
        viewModelScope.launch { checkController() }
    }

    /**
     * Technician slot test on our own machine's driver board: one unit from [slot], no payment (the
     * panel is PIN-locked). Null when the controller isn't a driver board. Only while nothing is sold.
     */
    suspend fun testSlot(slot: String): String? {
        val board = controller as? com.goldsky.ssp.flex.logic.SlotBoardController ?: return null
        if (!idle) return "正在售卖，稍后再试"
        Log.i(TAG, "Technician slot test: $slot")
        return when (val v = board.vendOnce(slot)) {
            is com.goldsky.ssp.flex.logic.SlotBoardController.Vend.Dropped -> "货道 $slot：出货成功（掉落 ${v.drops} 件）"
            is com.goldsky.ssp.flex.logic.SlotBoardController.Vend.SlotFailed -> "货道 $slot：失败 · ${com.goldsky.ssp.flex.logic.SlotBoardController.resultName(v.code)}"
            is com.goldsky.ssp.flex.logic.SlotBoardController.Vend.Refused -> "货道 $slot：驱动板拒绝（代码 ${v.code}：1 忙 / 3 门开）"
            com.goldsky.ssp.flex.logic.SlotBoardController.Vend.Unknown -> "货道 $slot：驱动板没有给出结果"
        }
    }

    /** Slots stopped after a jam / no drop, back on sale (technician, after fixing them). */
    fun clearSlotFaults() {
        com.goldsky.ssp.flex.logic.SlotFaults.Prefs(getApplication()).clear()
        Log.i(TAG, "Slot faults cleared")
        viewModelScope.launch { checkController() }
    }

    val isSlotBoard: Boolean get() = controller is com.goldsky.ssp.flex.logic.SlotBoardController

    /** SALE or PREAUTH (see FlexController.preauth); the next sale goes the new way. */
    fun setPreauth(on: Boolean) {
        FlexController.savePreauth(getApplication(), on)
        Log.i(TAG, "Card taken by ${if (on) "PRE-AUTHORIZATION" else "SALE"}")
        _controllerVersion.value++
    }

    /** Bumped on every change of [controller] or the card flow, so the screens redraw with it. */
    private val _controllerVersion = MutableStateFlow(0)
    val controllerVersion: StateFlow<Int> = _controllerVersion.asStateFlow()

    /**
     * A controller that's off or unreachable means nothing can be handed over: the grid goes
     * Unavailable until it answers again (a sale in progress is left alone).
     */
    private fun watchController() {
        viewModelScope.launch {
            while (true) {
                checkController()
                delay(CONTROLLER_CHECK_MS)
            }
        }
    }

    suspend fun checkController() {
        val c = controller
        if (!c.connected) {
            _controllerReady.value = null
            _controllerDetail.value = ""
            _soldOut.value = emptySet()
            _stock.value = emptyMap()
        } else {
            var out = emptySet<String>()
            val ready = c.ready({ _controllerDetail.value = it }, { out = it }, { _stock.value = it }) == true
            // v1.1 stock, for the technician panel: "库存 1:42 2:42 3:42".
            _stock.value.takeIf { it.isNotEmpty() }?.let { st ->
                _controllerDetail.value += " · 库存 " + st.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}:${it.value}" }
            }
            if (out != _soldOut.value) Log.i(TAG, "Sold out: ${out.ifEmpty { setOf("none") }.joinToString()}")
            _soldOut.value = out
            _selected.value?.let { if (it.number in out) _selected.value = null }
            if (ready != _controllerReady.value) Log.i(TAG, "Controller ${if (ready) "ready" else "NOT ready"}: ${_controllerDetail.value}")
            _controllerReady.value = ready
        }
        applyAvailability()
    }

    /**
     * The store's products from Cael (those with a price), in slot order and numbered by
     * attributes.slot, else in order: the store's FLEX products (Cael "partner machine").
     */
    fun refreshItems() {
        _items.value = ConfigManager.getConfig()?.products.orEmpty().forVertical(PRODUCT_VERTICAL)
            .filter { it.is_active && it.price_cents > 0 }
            .sortedWith(compareBy(nullsLast(SLOT_ORDER)) { it.slot })
            .mapIndexed { i, p ->
                val qty = p.attributes?.get("quantity")?.jsonPrimitive?.intOrNull?.takeIf { it > 0 } ?: 1
                val art = p.attributes?.get("art")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                fun text(key: String) = p.attributes?.get(key)?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                val slot = p.slot ?: number(i)
                val alt = (p.attributes?.get("slots") as? kotlinx.serialization.json.JsonArray).orEmpty()
                    .mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s -> s.isNotBlank() && s != slot } }
                Item(slot, p.name, p.price_cents, p.image_url, p.id, qty, art, text("unit"), text("unit_fr"), alt)
            }
        if (_selected.value !in _items.value) _selected.value = null
        applyAvailability()
    }

    fun refreshPayMode() {
        _payMode.value = ConfigManager.getConfig()?.settings?.payment_method_mode
            ?: com.goldsky.ssp.model.PaymentMethodMode.CARD_ONLY
        Log.i(TAG, "Payment methods: ${_payMode.value} (0 card + scan, 1 card, 2 scan)")
    }

    /** Remote LOCK / admin deactivation from Cael: no new sales while locked. */
    fun setLocked(locked: Boolean) {
        this.locked = locked
        applyAvailability()
    }

    fun setAway(on: Boolean) {
        away = on
        applyAvailability()
    }

    fun toggleLanguage() {
        _french.value = !_french.value
    }

    /** Idle <-> Unavailable; a sale in progress is left alone. */
    private fun applyAvailability() {
        val controllerOk = !controller.connected || _controllerReady.value == true
        // Everything sold out = nothing to sell.
        val canSell = payment != null && _items.value.any { it.number !in _soldOut.value } && !locked && !away && controllerOk
        val s = _state.value
        if (!canSell && s is State.Choosing) {
            _selected.value = null
            _state.value = State.Unavailable
        } else if (canSell && s is State.Unavailable) {
            _state.value = State.Choosing
        }
    }

    fun select(item: Item) {
        if (_state.value !is State.Choosing || item.number in _soldOut.value) return
        _selected.value = item
        // Walked away: clear the choice.
        timer?.cancel()
        timer = viewModelScope.launch {
            delay(CHOICE_MS)
            if (_selected.value == item) _selected.value = null
        }
    }

    fun pay() {
        val pay = payment ?: return
        if (_state.value != State.Choosing) return
        val item = _selected.value ?: return
        _selected.value = null
        timer?.cancel()
        if (item.number in _soldOut.value) return
        val ref = newRef()
        // Technician panel / Cael: held at the price and settled after the hand-over, or charged at once.
        val preauth = FlexController.preauth(getApplication())
        journal(FlexOrder(
            orderId = ref, amountCents = item.cents, slot = item.name.take(40),
            paymentStatus = "PENDING", dispenseStatus = "PENDING", kind = if (preauth) "HOLD" else "SALE", productId = item.productId,
        ))
        _state.value = State.Authorizing(item)
        val take: (Int, String, (FlexPayment.Result) -> Unit) -> Unit = if (preauth) pay::hold else pay::sale
        take(item.cents, ref) { r ->
            when (r) {
                is FlexPayment.Result.Approved -> viewModelScope.launch {
                    if (!simulated) OrderRepository.update(getApplication(), ref) {
                        it.copy(paymentStatus = if (preauth) "AUTHORIZED" else "PAID", authCode = r.authCode, entryMode = r.entryMode,
                            cardBrand = r.card?.brand, cardAid = r.card?.aid, cardBin = r.card?.bin)
                    }
                    _state.value = State.Dispensing(item)
                    val outcome = dispense(ref, item, "CARD", if (preauth) "PREAUTH" else "SALE")
                    when {
                        preauth -> settleHold(pay, ref, item, outcome)
                        outcome.dispensed -> keptSale(ref, item, outcome)
                        else -> pay.reverse(ref, item.cents) { ok -> notDispensed(ref, item, ok, outcome = outcome) }
                    }
                }
                FlexPayment.Result.Declined -> {
                    if (!simulated) OrderRepository.remove(getApplication(), ref)
                    show(State.Declined(item))
                }
                // No answer from the payment app: left PENDING in the journal, and
                // FlexRecovery reverses it on the next start if it was charged after all.
                is FlexPayment.Result.Failed -> show(State.Declined(item))
            }
        }
    }

    /** VIP: scan the member code, deduct the price, dispense; not dispensed = given back. */
    fun payVip() {
        if (_state.value != State.Choosing) return
        val item = _selected.value ?: return
        _selected.value = null
        timer?.cancel()
        if (item.number in _soldOut.value) return
        val scanning = State.Scanning(item)
        _state.value = scanning
        timer = viewModelScope.launch {
            val code = VipScan.code(getApplication())
            if (_state.value !== scanning) return@launch
            val uid = code?.let { VipRepository.resolveCardUidByQrCode(it.trim()) }
            if (_state.value !== scanning) return@launch
            if (uid == null) {
                show(State.Declined(item, if (code == null) SaleReason.NO_CODE else SaleReason.VIP_INVALID))
                return@launch
            }
            val ref = newRef()
            // Journaled first: a crash in between is given back by FlexRecovery.
            journal(FlexOrder(
                orderId = ref, amountCents = item.cents, slot = item.name.take(40),
                paymentStatus = "PENDING", dispenseStatus = "PENDING", kind = "VIP", vipCardUid = uid, entryMode = "QR",
                productId = item.productId,
            ))
            when (val r = VipRepository.deduct(uid, item.cents, ref)) {
                is VipDeductResult.Success -> {
                    if (!simulated) OrderRepository.update(getApplication(), ref) { it.copy(paymentStatus = "PAID") }
                    _state.value = State.Dispensing(item)
                    // A VIP code pays the price; the controller's own amount applies to a card hold only.
                    val outcome = dispense(ref, item, "VIP", "SALE")
                    if (outcome.dispensed) {
                        keptSale(ref, item, outcome, vip = true, vipBalanceCents = r.newBalanceCents)
                    } else {
                        notDispensed(ref, item, VipRepository.refund(uid, ref), vip = true, outcome = outcome)
                    }
                }
                is VipDeductResult.Rejected -> {
                    if (!simulated) OrderRepository.remove(getApplication(), ref)
                    show(State.Declined(item,
                        if (r.reason == "insufficient_balance") SaleReason.VIP_LOW_BALANCE else SaleReason.VIP_INVALID))
                }
                VipDeductResult.NetworkError -> {
                    // Unclear: give back whatever this order took (nothing, if it never arrived).
                    if (VipRepository.refund(uid, ref) && !simulated) OrderRepository.remove(getApplication(), ref)
                    show(State.Declined(item, SaleReason.VIP_OFFLINE))
                }
            }
        }
    }

    /** CANCEL while the code is being scanned. */
    fun cancel() {
        val s = _state.value as? State.Scanning ?: return
        timer?.cancel()
        VipScan.stop(getApplication())
        show(State.Declined(s.item, SaleReason.CANCELLED))
    }

    /**
     * Cael's VOID_PAYMENT: give back the paid card order [ref] -- void before the batch closes,
     * refund after; a settled hold through its completion. [ids] = the original's identifiers when
     * this process doesn't know them (ori_index, trace, invoice, trans_id, rrn). Null = not an
     * order of this terminal's Flex journal.
     */
    suspend fun voidPayment(ref: String, ids: Map<String, String?>): Pair<Boolean, String>? {
        val order = OrderRepository.orders.value.firstOrNull { it.orderId == ref } ?: return null
        val pay = payment ?: return false to "No card terminal on this device"
        if (!idle) return false to "Not done: a payment is in progress -- try again"
        if (order.vipCardUid != null) return false to "A VIP payment: give it back from the VIP card ledger"
        val answers = pay.answers(ref) ?: order.acquirerResponse
        // A pre-authorization never completed (nothing dispensed, and the release then failed: the
        // order says VOIDED but the hold may still sit on the card) -- released again on request.
        val openHold = order.kind == "HOLD" && answers?.get("AuthCompletion") == null && answers?.get("PreAuth") != null
        if (!openHold && order.paymentStatus != "PAID") return false to "Nothing to give back: the order is ${order.paymentStatus}"
        // WizarPOS 2026-11-05: a completed pre-authorization can't be reversed (only a PreAuth or a
        // Purchase can), and the unattended payment app has no Refund.
        if (order.kind == "HOLD" && !openHold) return false to "Not sent: a completed pre-authorization can't be reversed on this terminal -- refund it in the WizarPOS merchant back-office"
        // The original's ids: Cael's payload, else the payment app's saved answer (the completion
        // is the charge). Without them PAYWizard asks for OriTransId on screen -- never on a kiosk.
        val saved = answers?.let { if (openHold) it["PreAuth"] else it["AuthCompletion"] ?: it["Purchase"] }
            as? kotlinx.serialization.json.JsonObject
        fun id(key: String, field: String) = ids[key]
            ?: (saved?.get(field) as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        val target = id("ori_index", "TransIndexCode") ?: order.settleRef ?: pay.settledRef(ref) ?: ref
        val transId = id("trans_id", "TransID")
        if (transId == null) return false to "Not sent: the original's OriTransId is unknown on this terminal -- give it in the command (trans_id)"
        pay.rememberSale(target, order.amountCents, id("trace", "TraceNum"), id("invoice", "InvoiceNum"), transId, id("rrn", "RRN"))
        away = true // no new sale while the card terminal works on it
        applyAvailability()
        val (ok, how) = kotlinx.coroutines.suspendCancellableCoroutine<Pair<Boolean, String>> { c ->
            // A hold: AuthVoid, else Reversal -- never a Refund (it would pay back money never taken).
            if (openHold) pay.release(target) { ok -> if (c.isActive) c.resumeWith(Result.success(ok to "RELEASE")) }
            else pay.undo(target, order.amountCents) { ok, how -> if (c.isActive) c.resumeWith(Result.success(ok to how)) }
        }
        away = false
        applyAvailability()
        val money = String.format(java.util.Locale.US, "$%.2f", order.amountCents / 100.0)
        if (openHold) {
            Log.w(TAG, "Remote hold release $ref ($target): ${if (ok) "released" else "refused"} ($money)")
            return if (ok) true to "Hold of $money released ($target) -- nothing was charged"
            else false to "Card terminal refused to release the $money hold ($target): it expires by itself"
        }
        if (!ok) return false to "Card terminal refused to give back $money ($target): void and refund both failed"
        val status = if (how == "REFUND") "REFUNDED" else "VOIDED"
        OrderRepository.update(getApplication(), ref) { it.copy(paymentStatus = status) }
        val synced = com.goldsky.ssp.payment.TransactionRepository.updatePaymentStatusRemote(ref, status)
        Log.w(TAG, "Remote void $ref ($target): $how of $money")
        return true to "$how of $money approved ($target)" + if (synced) "" else " -- Cael row not updated yet"
    }

    /**
     * A pre-authorization after the hand-over: dispensed = settle at the controller's amount (never
     * more than held; none given = the price; 0 = release), else release -- nothing charged.
     */
    private fun settleHold(pay: FlexPayment, ref: String, item: Item, outcome: FlexController.DispenseOutcome) {
        if (!outcome.dispensed) {
            pay.release(ref) { ok ->
                // A hold that couldn't be released expires on its own: nothing was taken either way.
                if (!ok) Log.w(TAG, "Hold $ref not released -- it expires by itself")
                notDispensed(ref, item, givenBack = true, outcome = outcome)
            }
            return
        }
        // v1: the controller's amount. v1.1: how many were taken, priced by the store's packages. The
        // Cael test simulator sends both, and its amount wins (live-card tests stay at $0.10).
        val charge = (outcome.chargeCents ?: outcome.takenQuantity?.let { chargeFor(item, it) } ?: item.cents).coerceIn(0, item.cents)
        val result = vendResult(item, outcome, charge, item.cents)
        val taken = outcome.takenQuantity
        if (charge == 0) {
            pay.release(ref) { _ ->
                finishOrder(ref, "SUCCESS", "VOIDED", 0, result)
                show(State.Done(item, 0, taken = taken))
            }
            return
        }
        pay.complete(ref, charge) { ok ->
            if (ok) {
                // Kept for a later void: the completion is the charge.
                if (!simulated) pay.settledRef(ref)?.let { s -> OrderRepository.update(getApplication(), ref) { it.copy(settleRef = s) } }
                finishOrder(ref, "SUCCESS", "PAID", charge, result)
                show(State.Done(item, charge, taken = taken))
            } else {
                // Handed over, but the settlement was refused: the hold lapses, nothing is charged.
                Log.e(TAG, "Hold $ref: completion of $charge refused -- handed over, not charged")
                finishOrder(ref, "SUCCESS", "CANCELLED", charge, result)
                DeviceRepository.getPersistedDeviceSn()?.let {
                    DiagnosticManager.reportError(it, "FLEX_COMPLETION_FAILED", severity = "WARNING",
                        trace = "Hold $ref: dispensed, completion of $charge cents refused -- not charged")
                }
                show(State.Done(item, 0))
            }
        }
    }

    private suspend fun dispense(ref: String, item: Item, method: String, flow: String): FlexController.DispenseOutcome {
        val now = System.currentTimeMillis()
        val request = FlexController.DispenseRequest(
            order_id = ref, product_id = item.productId, slot = item.number, name = item.name,
            quantity = item.quantity, amount_cents = item.cents,
            currency = if (com.goldsky.ssp.common.CoreConfig.region == "CA") "CAD" else "USD",
            payment_method = method, payment_flow = flow, terminal_sn = DeviceRepository.getPersistedDeviceSn().orEmpty(),
            deadline_ms = now + FlexController.START_WINDOW_MS,
            charge_by_quantity = (0..item.quantity).associate { it.toString() to chargeFor(item, it) },
            complete_by_ms = now + FlexController.COMPLETE_WINDOW_MS,
            alt_slots = item.altSlots,
        )
        // v1.1 stages: the screen follows them while this sale is still being handed over.
        val onProgress: (FlexController.Progress) -> Unit = { p ->
            val s = _state.value
            val ours = (s is State.Dispensing && s.item == item) || (s is State.Opening && s.item == item) ||
                (s is State.Pickup && s.item == item) || (s is State.Closing && s.item == item)
            if (ours) when (p) {
                FlexController.Progress.Opening -> if (s is State.Dispensing) _state.value = State.Opening(item)
                is FlexController.Progress.Open -> {
                    _pickupEndsAt.value = android.os.SystemClock.elapsedRealtime() + p.remainingMs
                    if (s !is State.Pickup && s !is State.Closing) _state.value = State.Pickup(item)
                }
                is FlexController.Progress.Closing -> if (s !is State.Closing) _state.value = State.Closing(item, p.timeout)
            }
        }
        return runCatching { controller.dispense(request, onProgress) }
            .onFailure { Log.e(TAG, "Controller failed on $ref: ${it.message}") }
            .getOrDefault(FlexController.DispenseOutcome.FAILED)
    }

    /**
     * What [taken] of [item] costs: nothing for none, its price for all of it (or more -- never more
     * than paid), else the price of the store's package of that many of the same unit (Cael: 2 Bags),
     * else its share of [item]'s price.
     */
    private fun chargeFor(item: Item, taken: Int): Int = when {
        taken <= 0 -> 0
        taken >= item.quantity -> item.cents
        else -> _items.value.firstOrNull { it.quantity == taken && it.unit == item.unit && it.art == item.art }?.cents
            ?.coerceAtMost(item.cents) ?: (item.cents.toLong() * taken / item.quantity).toInt()
    }

    /** The controller's result for the transaction row (transactions.vend_result), null for a v1 one. */
    private fun vendResult(item: Item, o: FlexController.DispenseOutcome, chargedCents: Int, paidCents: Int): kotlinx.serialization.json.JsonObject? {
        val taken = o.takenQuantity ?: return null
        return kotlinx.serialization.json.buildJsonObject {
            put("quantity", kotlinx.serialization.json.JsonPrimitive(item.quantity))
            put("taken_quantity", kotlinx.serialization.json.JsonPrimitive(taken))
            put("adjustment", kotlinx.serialization.json.JsonPrimitive(when {
                taken < item.quantity -> "SHORT"
                taken > item.quantity -> "OVER"
                else -> "NONE"
            }))
            o.pickupEnd?.let { put("pickup_end", kotlinx.serialization.json.JsonPrimitive(it)) }
            o.startWeightG?.let { put("start_weight_g", kotlinx.serialization.json.JsonPrimitive(it)) }
            o.endWeightG?.let { put("end_weight_g", kotlinx.serialization.json.JsonPrimitive(it)) }
            put("paid_cents", kotlinx.serialization.json.JsonPrimitive(paidCents))
            put("charged_cents", kotlinx.serialization.json.JsonPrimitive(chargedCents))
            put("api_version", kotlinx.serialization.json.JsonPrimitive(FlexController.API_VERSION))
        }
    }

    /**
     * A charged sale (card SALE or VIP) that was handed over: the money stays. Fewer taken than
     * paid for (v1.1) can't be partly given back on an unattended terminal -- the row says SHORT and
     * Cael gets a warning, so the operator refunds the difference from the back office.
     */
    private fun keptSale(ref: String, item: Item, outcome: FlexController.DispenseOutcome, vip: Boolean = false, vipBalanceCents: Int? = null) {
        val taken = outcome.takenQuantity
        val owed = if (taken != null && taken < item.quantity) item.cents - chargeFor(item, taken) else 0
        finishOrder(ref, "SUCCESS", "PAID", null, vendResult(item, outcome, item.cents, item.cents))
        if (owed > 0) {
            Log.w(TAG, "Sale $ref: $taken of ${item.quantity} taken -- $owed cents to refund by hand")
            DeviceRepository.getPersistedDeviceSn()?.let {
                DiagnosticManager.reportError(it, "FLEX_SHORT_PICKUP", severity = "WARNING",
                    trace = "Sale $ref (${item.cents} cents, ${if (vip) "VIP" else "card"}): $taken of ${item.quantity} taken -- refund $owed cents")
            }
        }
        show(State.Done(item, item.cents, vip, vipBalanceCents, taken, owed))
    }

    /** Paid, not handed over: [givenBack] = voided / refunded (to the card or the VIP balance). */
    private fun notDispensed(
        ref: String, item: Item, givenBack: Boolean, vip: Boolean = false,
        outcome: FlexController.DispenseOutcome? = null,
    ) {
        val result = outcome?.let { vendResult(item, it, 0, item.cents) }
        if (givenBack) {
            finishOrder(ref, "FAILED", "VOIDED", null, result)
        } else if (vip) {
            // Left PAID / PENDING: FlexRecovery gives the balance back on the next start.
            Log.e(TAG, "VIP $ref not given back yet -- FlexRecovery retries it")
        } else {
            Log.e(TAG, "Sale $ref not dispensed and not reversed -- refund it by hand")
            finishOrder(ref, "FAILED", "PAID", null, result)
            DeviceRepository.getPersistedDeviceSn()?.let {
                DiagnosticManager.reportError(it, "FLEX_REVERSE_FAILED", severity = "CRITICAL",
                    trace = "Sale $ref (${item.cents} cents) not dispensed and not reversed: refund by hand")
            }
        }
        show(State.NotDispensed(item, givenBack, vip))
    }

    /**
     * [chargedCents]: what a settled hold came to (the row's amount), else the price stays.
     * [vendResult]: what the controller saw taken (v1.1), for the row.
     */
    private fun finishOrder(
        ref: String, dispense: String, payment: String, chargedCents: Int? = null,
        vendResult: kotlinx.serialization.json.JsonObject? = null,
    ) {
        if (simulated) return
        val answers = this.payment?.answers(ref)
        OrderRepository.update(getApplication(), ref) {
            it.copy(dispenseStatus = dispense, paymentStatus = payment, amountCents = chargedCents ?: it.amountCents,
                acquirerResponse = answers ?: it.acquirerResponse, vendResult = vendResult ?: it.vendResult)
        }
        triggerSync()
    }

    /** Written before the card is asked for, so a crash can't lose a payment (FlexRecovery). */
    private fun journal(order: FlexOrder) {
        if (!simulated) OrderRepository.saveOrder(getApplication(), order)
    }

    private fun triggerSync() {
        WorkManager.getInstance(getApplication()).enqueue(OneTimeWorkRequestBuilder<FlexSyncWorker>().build())
    }

    private fun show(state: State) {
        _state.value = state
        timer?.cancel()
        timer = viewModelScope.launch {
            delay(RESULT_MS)
            if (_state.value == state) {
                _state.value = State.Choosing
                _french.value = false
                applyAvailability()
            }
        }
    }

    private fun newRef() = "FLX-${System.currentTimeMillis()}"

    /** 01, 02, ... for items without a number of their own. */
    private fun number(i: Int) = (i + 1).toString().padStart(2, '0')

    private companion object {
        const val TAG = "FlexVM"
        /** See [refreshItems]. */
        const val PRODUCT_VERTICAL = "FLEX"
        const val CHOICE_MS = 60_000L
        const val RESULT_MS = 6_000L
        const val CONTROLLER_CHECK_MS = 10_000L

        /** Natural order: A2 before A10, 9 before 12 (runs of digits compared as numbers). */
        val SLOT_ORDER = Comparator<String> { a, b ->
            val split = Regex("\\d+|\\D+")
            val x = split.findAll(a.uppercase()).map { it.value }.toList()
            val y = split.findAll(b.uppercase()).map { it.value }.toList()
            for (i in 0 until minOf(x.size, y.size)) {
                val nx = x[i].toBigIntegerOrNull()
                val ny = y[i].toBigIntegerOrNull()
                val c = if (nx != null && ny != null) nx.compareTo(ny) else x[i].compareTo(y[i])
                if (c != 0) return@Comparator c
            }
            x.size - y.size
        }
    }
}
