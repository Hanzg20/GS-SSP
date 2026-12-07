package com.goldsky.ssp.feature.retail.arke

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.goldsky.ssp.feature.retail.R
import com.goldsky.ssp.model.KitchenLine
import com.goldsky.ssp.model.KitchenTicket
import com.goldsky.ssp.payment.ArkeOrderRepository
import com.goldsky.ssp.payment.ArkeOrderRepository.Order
import com.goldsky.ssp.payment.DeviceRepository
import com.goldsky.ssp.payment.ReceiptPrinterManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Arke online orders on the store's terminal (owner 2026-11-16; the store's own delivery
 * 2026-11-17: ready -> out with a driver -> delivered, or brought back): paid orders come
 * in from the store's link, the terminal chimes, staff accept with a ready time (the
 * kitchen ticket prints), mark it ready, then picked up -- or reject it, and the money
 * goes back to the customer's card (arke-pay-refund). Every terminal of the store sees
 * the same orders; the list refreshes every few seconds while the app runs.
 */
class ArkeViewModel : ViewModel() {

    // The orders themselves, refreshed and rung for whatever is on screen: ArkeWatch.
    val orders: List<Order> get() = ArkeWatch.orders
    val online: Boolean get() = ArkeWatch.online
    val latestArrival: Order? get() = ArkeWatch.latestArrival

    /** The order a step is running on. */
    var busyId by mutableStateOf<String?>(null)
        private set
    /** A short message for staff (a refusal, a refund's outcome); cleared by [clearMessage]. */
    var message by mutableStateOf<String?>(null)
        private set

    val newCount: Int get() = orders.count { it.status == ArkeOrderRepository.NEW }
    /** The NEW order closest to being cancelled for nobody accepting it, while within the last [URGENT_MIN] minutes. */
    val mostUrgent: Order? get() = orders.filter { urgent(it) }.minByOrNull { acceptDeadline(it) ?: Long.MAX_VALUE }
    /** Accepted orders the platform cancelled that nobody has confirmed yet. */
    val cancelled: List<Order> get() = orders.filter { it.cancel_alert }

    /** The cancelled order being confirmed. */
    var confirmingId by mutableStateOf<String?>(null)
        private set

    fun clearMessage() { message = null }
    fun dismissArrival() { ArkeWatch.dismissArrival() }

    suspend fun refreshNow() { ArkeWatch.refresh() }

    /** Staff stopped making a cancelled order. The alert goes only once the server has it. */
    fun confirmCancelled(context: Context, o: Order, staffName: String?) {
        if (confirmingId != null) return
        confirmingId = o.id
        viewModelScope.launch {
            if (!ArkeOrderRepository.cancelSeen(o.id, staffName)) message = context.getString(R.string.arke_step_offline)
            refreshNow()
            confirmingId = null
        }
    }

    private fun run(context: Context, o: Order, block: suspend () -> ArkeOrderRepository.Result, after: suspend (Order?) -> Unit = {}) {
        if (busyId != null) return
        busyId = o.id
        viewModelScope.launch {
            val r = block()
            if (r.ok) after(r.order)
            else message = if (r.message == null) context.getString(R.string.arke_step_offline) else context.getString(R.string.arke_step_failed, r.message)
            refreshNow()
            busyId = null
        }
    }

    /** Accept with [minutes] until ready; the kitchen ticket prints. */
    fun accept(context: Context, o: Order, minutes: Int, staffName: String?) =
        run(context, o, { ArkeOrderRepository.accept(o, minutes, staffName) }) { now -> printTicket(context, now ?: o, staffName) }

    fun ready(context: Context, o: Order, staffName: String?) = run(context, o, { ArkeOrderRepository.ready(o, staffName) })

    fun pickedUp(context: Context, o: Order, staffName: String?) = run(context, o, { ArkeOrderRepository.pickedUp(o, staffName) })

    /** The driver (the staff signed in here) takes a delivery out. */
    fun out(context: Context, o: Order, staffName: String?) = run(context, o, { ArkeOrderRepository.out(o, staffName) })

    fun delivered(context: Context, o: Order, staffName: String?) = run(context, o, { ArkeOrderRepository.delivered(o, staffName) })

    /** Couldn't hand it over: back to Ready, [reason] kept. */
    fun back(context: Context, o: Order, reason: String, staffName: String?) =
        run(context, o, { ArkeOrderRepository.back(o, reason, staffName) })

    /** Reject with [reason] (the customer sees it), then give the card its money back. */
    fun reject(context: Context, o: Order, reason: String, staffName: String?) =
        run(context, o, { ArkeOrderRepository.reject(o, reason, staffName) }) {
            val code = o.pickup_code ?: ""
            // Uber took the eater's money and gives it back itself (deny / cancel told Uber already).
            if (o.isUber) { message = context.getString(R.string.arke_uber_rejected, code); return@run }
            val refund = ArkeOrderRepository.refund(o.id)
            message = if (refund.status != null) context.getString(R.string.arke_refunded, code)
                      else context.getString(R.string.arke_refund_failed, code, refund.reason ?: refund.error ?: "?")
        }

    /** This store's Uber Eats stores as Uber says they are; empty = not on Uber Eats, or not asked yet. */
    var uberStores by mutableStateOf<List<ArkeOrderRepository.UberStore>>(emptyList())
        private set
    /** Pausing / resuming Uber Eats is running. */
    var uberBusy by mutableStateOf(false)
        private set

    /** The "paused until" message being shown; gone once every store is open again (Uber reopens them by itself). */
    private var uberPausedNote: String? = null

    private fun showUber(stores: List<ArkeOrderRepository.UberStore>?) {
        // Not read: the last answer may be out of date, so it is shown as unknown, never as still open / paused.
        uberStores = stores ?: uberStores.map { it.copy(status = null, offline_reason = null, error = "offline") }
        if (uberPausedNote != null && !stores.isNullOrEmpty() && stores.all { it.online }) {
            if (message == uberPausedNote) message = null
            uberPausedNote = null
        }
    }

    suspend fun refreshUber() {
        if (uberBusy) return
        val r = ArkeOrderRepository.uberStatus()
        // Staff tapped pause / resume meanwhile: that answer is newer.
        if (!uberBusy) showUber(r.stores)
    }

    private fun changeUber(context: Context, done: String, pausing: Boolean, block: suspend () -> ArkeOrderRepository.UberStatusResult) {
        if (uberBusy) return
        uberBusy = true
        viewModelScope.launch {
            val r = block()
            showUber(r.stores)
            message = when {
                r.ok -> done
                r.message == null -> context.getString(R.string.arke_step_offline)
                r.message!!.startsWith("uber_no_permission") -> context.getString(R.string.arke_uber_no_permission)
                else -> context.getString(R.string.arke_step_failed, r.message)
            }
            if (r.ok) uberPausedNote = if (pausing) done else null
            uberBusy = false
        }
    }

    /** No new Uber Eats orders for [minutes] (Uber starts them again by itself after that). */
    fun pauseUber(context: Context, minutes: Int, staffName: String?) {
        val until = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(System.currentTimeMillis() + minutes * 60000L))
        changeUber(context, context.getString(R.string.arke_uber_paused_until, until), pausing = true) { ArkeOrderRepository.uberPause(minutes, staffName) }
    }

    fun resumeUber(context: Context, staffName: String?) =
        changeUber(context, context.getString(R.string.arke_uber_resumed), pausing = false) { ArkeOrderRepository.uberResume(staffName) }

    fun reprint(context: Context, o: Order, staffName: String?) {
        // Paper again; the kitchen display already has it.
        viewModelScope.launch { printTicket(context, o, staffName, toScreen = false) }
    }

    private suspend fun printTicket(context: Context, o: Order, staffName: String?, toScreen: Boolean = true) {
        val ticket = ticketOf(o, staffName)
        withContext(Dispatchers.IO) {
            ReceiptPrinterManager.printKitchenTicket(context, ticket, DeviceRepository.getPersistedHardwareVendor(), toScreen)
        }
    }

    companion object {
        /** Where a delivery goes, as printed for the driver: street, area, the driver's note, the phone. */
        fun deliveryLines(o: Order): List<String>? {
            if (o.isUber) return uberDeliveryLines(o)
            val a = o.delivery_address ?: return null
            return listOfNotNull(a.street.takeIf { it.isNotBlank() }, a.area.takeIf { it.isNotBlank() },
                a.instructions?.takeIf { it.isNotBlank() }?.let { "* $it" }, o.customer_phone?.let { "Tel $it" })
        }

        /** Uber's merchant delivery: often only a Google place, so the ticket says where the street is. */
        private fun uberDeliveryLines(o: Order): List<String> {
            val a = o.delivery_address
            fun text(t: String?) = t?.takeIf { it.isNotBlank() }
            return listOfNotNull("STORE DELIVERS", text(a?.line1), text(a?.business), text(a?.unit)?.let { "Unit $it" },
                when {
                    !a?.line1.isNullOrBlank() -> null
                    a?.mapsUrl != null -> "Street: map on Ourea"
                    else -> "Address: check Uber Eats"
                },
                when (a?.handover) {
                    "MEET_IN_LOBBY" -> "Meet in the lobby"
                    "LEAVE_AT_DOOR" -> "Leave at the door"
                    "DELIVER_TO_DOOR" -> "Hand over at the door"
                    "CURBSIDE" -> "Meet at the curb"
                    else -> null
                },
                a?.driverNote?.let { "* $it" }, o.customer_phone?.let { "Tel $it" })
        }

        /** The kitchen's copy of an online order: its number, the customer's name, dishes, note (+ the address for a delivery). */
        fun ticketOf(o: Order, staffName: String?) = KitchenTicket(
            number = o.pickup_code?.drop(1)?.toIntOrNull() ?: 0,
            takeout = true,
            note = o.note ?: "",
            lines = o.items.map { KitchenLine(it.name, it.quantity, it.options, it.note, it.product_id) },
            staffName = staffName,
            onlineCode = o.pickup_code ?: "A?",
            customer = o.customer_name.takeIf { it.isNotBlank() },
            deliveryTo = if (o.storeDelivers) deliveryLines(o) else null,
            platform = if (o.isUber) "UBER EATS" else null,
            orderId = o.id,
            scheduledFor = o.scheduled_for?.let { com.goldsky.ssp.feature.retail.dine.parseIso(it) }
                ?.let { java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(it)) }
        )
    }
}
