package com.goldsky.ssp.payment

import android.util.Log
import com.goldsky.ssp.model.KitchenTicket
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * The kitchen display (KDS, docs/migrations/2026-12-05_kitchen_display.sql): every
 * kitchen ticket a terminal prints is also sent to `kitchen.tickets`; a terminal set
 * to "kitchen display" shows the open ones and bumps them when done.
 *
 * Sending never holds a ticket up for long: [send] gives up after a few seconds and
 * the paper ticket still comes out (ReceiptPrinterManager). A ticket's ref is made
 * once, so a retry of the same ticket is not a second one on the screen.
 */
object KitchenRepository {
    private const val TAG = "Kitchen"
    private const val SEND_MS = 5000L

    @Serializable data class Line(
        val name: String,
        val quantity: Int = 1,
        val options: List<String> = emptyList(),
        val note: String? = null,
        val product_id: String? = null,
        /** Filled in by the server from the product (kitchen stations); null = no product / no category. */
        val category: String? = null
    )

    @Serializable data class Ticket(
        val id: String,
        val kind: String = "COUNTER",
        val number: Int? = null,
        val takeout: Boolean = false,
        val table_name: String? = null,
        val round: Int? = null,
        val guests: Int? = null,
        val online_code: String? = null,
        val customer: String? = null,
        val delivery: Boolean = false,
        val platform: String? = null,
        val scheduled_for: String? = null,
        val note: String? = null,
        val staff_name: String? = null,
        val lines: List<Line> = emptyList(),
        val status: String = "NEW",
        val created_at: String? = null,
        val done_at: String? = null,
        val done_by: String? = null,
        val order_id: String? = null,
        /** Lines already cleared by a station (2026-12-06_kitchen_stations.sql). */
        val lines_done: List<Int> = emptyList()
    ) {
        val isUber: Boolean get() = platform == "UBER EATS"
    }

    @Serializable data class Board(
        val success: Boolean = false,
        val message: String? = null,
        val now: String? = null,
        val open: List<Ticket> = emptyList(),
        val done: List<Ticket> = emptyList()
    )

    @Serializable data class AddResult(val success: Boolean = false, val message: String? = null, val id: String? = null, val screen_live: Boolean = false)
    @Serializable private data class Result(val success: Boolean = false, val message: String? = null)

    @Serializable data class AddParams(
        val p_ref: String,
        val p_kind: String,
        val p_lines: List<Line>,
        val p_number: Int?,
        val p_takeout: Boolean,
        val p_table_name: String?,
        val p_round: Int?,
        val p_guests: Int?,
        val p_online_code: String?,
        val p_customer: String?,
        val p_delivery: Boolean,
        val p_platform: String?,
        val p_scheduled_for: String?,
        val p_note: String?,
        val p_staff_name: String?,
        val p_order_id: String?
    )
    @Serializable data class Ready(val success: Boolean = false, val now: String? = null, val ready: List<Ticket> = emptyList())
    @Serializable private data class ReadyParams(val p_after: String?)
    @Serializable private data class BoardParams(val p_done: Int)
    @Serializable private data class SetParams(val p_id: String, val p_done: Boolean, val p_staff_name: String?)
    @Serializable private data class LinesParams(val p_id: String, val p_lines: List<Int>, val p_done: Boolean, val p_staff_name: String?)
    @Serializable data class LinesResult(val success: Boolean = false, val message: String? = null, val all_done: Boolean = false)

    /** What the screen gets for a ticket: the paper ticket's fields, no prices. */
    fun paramsOf(t: KitchenTicket, ref: String = UUID.randomUUID().toString()): AddParams = AddParams(
        p_ref = ref,
        p_kind = when { t.isOnline -> "ONLINE"; t.isDineIn -> "TABLE"; else -> "COUNTER" },
        p_lines = t.lines.map { Line(it.name, it.quantity, it.options, it.note?.takeIf { n -> n.isNotBlank() }, it.productId) },
        p_number = t.number,
        p_takeout = t.takeout,
        p_table_name = t.table,
        p_round = if (t.isDineIn) t.round else null,
        p_guests = t.guests,
        p_online_code = t.onlineCode,
        p_customer = t.customer,
        p_delivery = t.isDelivery,
        p_platform = t.platform,
        p_scheduled_for = t.scheduledFor,
        p_note = t.note.trim().ifBlank { null },
        p_staff_name = t.staffName,
        p_order_id = if (t.isOnline) t.orderId else null
    )

    /** Sends a ticket to the kitchen display; null = not sent (offline, slow, refused). */
    suspend fun send(t: KitchenTicket): AddResult? {
        if (t.lines.isEmpty()) return null
        val params = paramsOf(t)
        return withTimeoutOrNull(SEND_MS) {
            call { SupabaseClientProvider.client.postgrest.rpc("kitchen_ticket_add", params).decodeAs<AddResult>() }
        }?.takeIf { it.success }.also { if (it == null) Log.w(TAG, "Ticket not sent to the kitchen display") }
    }

    /** The display's read (marks this terminal as a live screen); null = the server can't be reached. */
    suspend fun board(doneCount: Int = 12): Board? =
        call { SupabaseClientProvider.client.postgrest.rpc("kitchen_tickets", BoardParams(doneCount)).decodeAs<Board>() }?.takeIf { it.success }

    /** Tickets bumped after [after] (the server time from the last answer; null = only get that time). Null = unreachable. */
    suspend fun ready(after: String?): Ready? =
        call { SupabaseClientProvider.client.postgrest.rpc("kitchen_ready", ReadyParams(after)).decodeAs<Ready>() }?.takeIf { it.success }

    /** Bump (done = true) or recall (false). */
    suspend fun setDone(id: String, done: Boolean, staffName: String?): Boolean =
        call { SupabaseClientProvider.client.postgrest.rpc("kitchen_ticket_set", SetParams(id, done, staffName)).decodeAs<Result>() }?.success == true

    /** A station clears ([done]) or puts back its [lines] of a ticket; all_done = that finished the ticket. Null = not saved. */
    suspend fun linesDone(id: String, lines: List<Int>, done: Boolean, staffName: String?): LinesResult? =
        call { SupabaseClientProvider.client.postgrest.rpc("kitchen_lines_done", LinesParams(id, lines, done, staffName)).decodeAs<LinesResult>() }
            ?.takeIf { it.success }

    private suspend fun <T> call(block: suspend () -> T): T? = withContext(Dispatchers.IO) {
        try {
            SupabaseClientProvider.ensureAuthenticated()
            block()
        } catch (e: Exception) {
            Log.w(TAG, "Kitchen call failed: ${e.message}")
            null
        }
    }
}
