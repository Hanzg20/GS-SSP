package com.goldsky.ssp.payment

import android.content.Context
import android.util.Log
import com.goldsky.ssp.common.CoreConfig
import com.goldsky.ssp.db.LocalDatabase
import com.goldsky.ssp.db.OrderEntity
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
data class TransactionRecord(
    val device_sn: String,
    val amount: Int,
    val subtotal_cents: Int? = null,
    val tax_cents: Int? = null,
    val tip_cents: Int? = null,
    val payment_status: String,
    val hardware_status: String? = null,
    val auth_code: String? = null,
    val ecr_ref_num: String? = null,
    // Was a flat "USD", so every Canadian transaction row said USD.
    // @EncodeDefault: a value equal to its default is otherwise dropped from
    // the insert and the column's own DB default ('USD') wins -- which is
    // exactly what happened on the first try (2026-09-24).
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    val currency: String = if (com.goldsky.ssp.common.CoreConfig.region == "CA") "CAD" else "USD",
    val payment_method: String? = null,
    val product_id: String? = null,
    val entry_mode: String? = null,
    // Set for VIP_CARD payments only; transactions.vip_card_uid (see docs/migrations/2026-09-20_vip_card_ledger.sql)
    val vip_card_uid: String? = null,
    // EMV AID / first 6 PAN digits of a card payment, see CardTypeClassifier
    val card_aid: String? = null,
    val card_bin: String? = null,
    val card_brand: String? = null,
    // Dual-bay Aegis Timer: unit '1'/'2' (docs/migrations/2026-10-04_transactions_service_bay.sql)
    val service_bay: String? = null,
    /** Approved payment-app answers by TransType, sanitised (see PaymentResponses). */
    val acquirer_response: kotlinx.serialization.json.JsonObject? = null,
    // "VIP_LOAD" for money loaded onto a VIP card; null = the column default
    // 'SERVICE' (docs/migrations/2026-10-06_vip_terminal_load.sql)
    val txn_kind: String? = null,
    // Who took the payment on an attended terminal (docs/migrations/2026-10-10_staff.sql);
    // null on unattended ones, and then left out of the insert.
    val staff_id: String? = null,
    val staff_name: String? = null,
    // Offline card sale (docs/migrations/2026-11-01_offline_card.sql): approved by the
    // terminal without the bank, PENDING_UPLOAD until OfflineCardManager uploads it. Null = left out.
    val offline_auth: Boolean? = null,
    val offline_status: String? = null,
    // Quick-service counter only (docs/migrations/2026-10-13_quick_service_orders.sql):
    // the call number, DINE_IN / TAKEOUT, and the order note. Null = left out.
    val order_number: Int? = null,
    val order_type: String? = null,
    val order_note: String? = null,
    // Counter-sale discounts (docs/migrations/2026-10-14_discounts.sql): total off before
    // tax, and what was applied. Null = none, left out of the insert.
    val discount_cents: Int? = null,
    val discounts: List<AppliedDiscount>? = null,
    // Aegis Flex, controller API v1.1 (docs/migrations/2026-11-18_transactions_vend_result.sql):
    // what the partner's controller saw taken -- quantity, taken_quantity, adjustment NONE/SHORT/OVER.
    // Null = left out of the insert.
    val vend_result: kotlinx.serialization.json.JsonObject? = null
)

/** A sale's discounts on the transaction row; nothing when it has none. */
fun TransactionRecord.withDiscounts(sale: com.goldsky.ssp.model.CheckoutSale?): TransactionRecord =
    if (sale == null || sale.discountCents == 0) this
    else copy(discount_cents = sale.discountCents, discounts = sale.discounts.ifEmpty { null })

/** A quick-service order's call number, type and note on the transaction row. */
fun TransactionRecord.withOrder(t: com.goldsky.ssp.model.KitchenTicket?): TransactionRecord =
    if (t == null) this else copy(order_number = t.number, order_type = t.orderType, order_note = t.note.trim().ifBlank { null })

/** One row of transaction_items (docs/migrations/2026-10-10_transaction_items.sql). */
@Serializable
data class TransactionItem(
    val ecr_ref_num: String,
    val device_sn: String,
    val line_no: Int,
    val product_id: String? = null,
    val name: String,
    val barcode: String? = null,
    val quantity: Int,
    val unit_price_cents: Int,
    val line_total_cents: Int,
    val tax_rate_bps: Int,
    // Left out when 0 (encodeDefaults off), so a database without the column still takes the row.
    val discount_cents: Int = 0,
    // Read only (partial refunds); 0 is left out of inserts like discount_cents.
    val refunded_qty: Int = 0
)

/**
 * Handles recording financial transactions and hardware outcomes to Supabase.
 * Dual-write strategy: Local Room DB for instant Records UI & Resilience, 
 * Remote Supabase for Cloud audit.
 */
object TransactionRepository {
    private const val TAG = "TransactionRepository"

    // 8-4-4-4-12. The previous pattern was 8-4-12, which no real UUID
    // matches, so every card sale's product_id was silently nulled.
    private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    internal fun isUuid(value: String): Boolean = UUID_RE.matches(value)

    /**
     * Records a new transaction entry locally and remotely.
     */
    suspend fun recordTransaction(context: Context, record: TransactionRecord): Boolean = withContext(Dispatchers.IO) {
        // 1. Persist Locally First
        try {
            val db = LocalDatabase.getInstance(context)
            db.orderDao().insert(record.toEntity())
            Log.d(TAG, "Local stub created: ${record.ecr_ref_num}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save local stub: ${e.message}")
        }

        // 2. Try Remote
        val ok = recordTransactionRemote(record)
        if (!ok) {
            OfflineQueueManager.enqueue(context.filesDir, PendingOp(type = "insert", record = record))
            Log.w(TAG, "Transaction queued offline: ${record.ecr_ref_num}")
        }
        ok
    }

    /**
     * Records a sale's lines. Call after [recordTransaction] for the same
     * ecr_ref_num: the offline queue replays in order, and the items' FK
     * needs the transaction row in the cloud first.
     */
    suspend fun recordItems(context: Context, ecrRefNum: String, deviceSn: String, lines: List<com.goldsky.ssp.model.SaleLine>): Boolean =
        withContext(Dispatchers.IO) {
            if (lines.isEmpty()) return@withContext true
            val items = toItems(ecrRefNum, deviceSn, lines)
            val ok = recordItemsRemote(items)
            if (!ok) {
                OfflineQueueManager.enqueue(context.filesDir, PendingOp(type = "insert_items", items = items))
                Log.w(TAG, "Transaction items queued offline: $ecrRefNum")
            }
            ok
        }

    internal fun toItems(ecrRefNum: String, deviceSn: String, lines: List<com.goldsky.ssp.model.SaleLine>) =
        lines.mapIndexed { i, l ->
            TransactionItem(
                ecr_ref_num = ecrRefNum, device_sn = deviceSn, line_no = i + 1,
                // products.id is a UUID FK; anything else (bundled ids) is dropped, as for transactions.product_id.
                product_id = l.productId?.takeIf { isUuid(it) },
                name = l.name, barcode = l.barcode, quantity = l.quantity,
                unit_price_cents = l.unitPriceCents, line_total_cents = l.lineTotalCents, tax_rate_bps = l.taxRateBps,
                discount_cents = l.discountCents
            )
        }

    /** Raw network write, no offline queueing. */
    suspend fun recordItemsRemote(items: List<TransactionItem>): Boolean = withContext(Dispatchers.IO) {
        if (CoreConfig.isMock) return@withContext true
        try {
            SupabaseClientProvider.client.postgrest["transaction_items"].insert(items)
            Log.i(TAG, "Transaction items recorded: ${items.firstOrNull()?.ecr_ref_num} (${items.size})")
            true
        } catch (e: Exception) {
            if (e.message?.contains("transaction_items_ref_line_key") == true) {
                // An earlier attempt landed but its answer got lost.
                Log.i(TAG, "Transaction items already recorded: ${items.firstOrNull()?.ecr_ref_num}")
                return@withContext true
            }
            Log.e(TAG, "Error recording transaction items: ${e.message}")
            false
        }
    }

    /**
     * A whole sale given back: [status] VOIDED (card reversed before settle),
     * REFUNDED (card refunded after settle, or cash handed back), with the
     * manager who approved it. Local first, then the cloud (queued offline).
     */
    suspend fun recordRefund(context: Context, ecrRefNum: String, status: String, approverId: String?, approverName: String?): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val db = LocalDatabase.getInstance(context)
                db.orderDao().getAll().find { it.ecrRefNum == ecrRefNum }?.let { db.orderDao().update(it.copy(status = status)) }
            } catch (e: Exception) {
                Log.e(TAG, "Local refund update failed: ${e.message}")
            }
            // java.time needs API 26; minSdk is 25.
            val at = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())
            val ok = recordRefundRemote(ecrRefNum, status, approverId, approverName, at)
            if (!ok) {
                OfflineQueueManager.enqueue(
                    context.filesDir,
                    PendingOp(type = "refund", ecrRefNum = ecrRefNum, status = status,
                        approverId = approverId, approverName = approverName, refundedAt = at)
                )
                Log.w(TAG, "Refund queued offline: $ecrRefNum -> $status")
            }
            ok
        }

    /**
     * Some items of a sale back; the sale stays PAID (docs/migrations/2026-11-01_partial_refunds.sql).
     * [how]: CASH / CARD_REFUND / PORTAL. Queued offline like a whole refund.
     */
    suspend fun recordPartialRefund(context: Context, ecrRefNum: String, refund: PartialRefund, how: String, approverId: String?, approverName: String?): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val db = LocalDatabase.getInstance(context)
                db.orderDao().getAll().find { it.ecrRefNum == ecrRefNum }
                    ?.let { db.orderDao().update(it.copy(refundedCents = it.refundedCents + refund.amountCents)) }
            } catch (e: Exception) {
                Log.e(TAG, "Local partial refund update failed: ${e.message}")
            }
            val at = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())
            val result = recordPartialRefundRemote(ecrRefNum, refund, how, approverId, approverName, at)
            if (result == null) {
                OfflineQueueManager.enqueue(
                    context.filesDir,
                    PendingOp(type = "partial_refund", ecrRefNum = ecrRefNum, status = how, approverId = approverId,
                        approverName = approverName, refundedAt = at, amountCents = refund.amountCents, taxCents = refund.taxCents,
                        refundRef = refund.refundRef, refundLines = refund.lines)
                )
                Log.w(TAG, "Partial refund queued offline: $ecrRefNum ${refund.refundRef}")
            } else if (result != "ok") Log.e(TAG, "Partial refund refused: $ecrRefNum ${refund.refundRef} -> $result")
            result == null || result == "ok"
        }

    /** transactions_partial_refund's answer ("ok" / not_found / not_paid / too_much / bad_items); null when unreachable. */
    suspend fun recordPartialRefundRemote(ecrRefNum: String, refund: PartialRefund, how: String?, approverId: String?, approverName: String?, refundedAt: String?): String? =
        withContext(Dispatchers.IO) {
            if (CoreConfig.isMock) return@withContext "ok"
            try {
                val params = kotlinx.serialization.json.buildJsonObject {
                    put("p_refund_ref", kotlinx.serialization.json.JsonPrimitive(refund.refundRef))
                    put("p_ecr_ref_num", kotlinx.serialization.json.JsonPrimitive(ecrRefNum))
                    put("p_amount_cents", kotlinx.serialization.json.JsonPrimitive(refund.amountCents))
                    put("p_tax_cents", kotlinx.serialization.json.JsonPrimitive(refund.taxCents))
                    put("p_items", kotlinx.serialization.json.Json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(RefundLine.serializer()), refund.lines))
                    put("p_how", kotlinx.serialization.json.JsonPrimitive(how))
                    put("p_approver_id", kotlinx.serialization.json.JsonPrimitive(approverId))
                    put("p_approver_name", kotlinx.serialization.json.JsonPrimitive(approverName))
                    refundedAt?.let { put("p_refunded_at", kotlinx.serialization.json.JsonPrimitive(it)) }
                }
                val r = SupabaseClientProvider.client.postgrest.rpc("transactions_partial_refund", params).data.trim().trim('"')
                Log.i(TAG, "Partial refund $ecrRefNum ${refund.refundRef}: $r")
                r
            } catch (e: Exception) {
                Log.e(TAG, "Error recording partial refund: ${e.message}")
                null
            }
        }

    suspend fun recordRefundRemote(ecrRefNum: String, status: String, approverId: String?, approverName: String?, refundedAt: String?): Boolean =
        withContext(Dispatchers.IO) {
            try {
                val updated = updateRows("refund", ecrRefNum) {
                    set("payment_status", status)
                    refundedAt?.let { set("refunded_at", it) }
                    approverId?.let { set("refund_approved_by_staff_id", it) }
                    approverName?.let { set("refund_approved_by_name", it) }
                }
                if (updated) Log.i(TAG, "Refund recorded: $ecrRefNum -> $status (approved by $approverName)")
                updated
            } catch (e: Exception) {
                Log.e(TAG, "Error recording refund: ${e.message}")
                false
            }
        }

    /** A sale's lines from the cloud (transaction_items); null when unreachable. */
    suspend fun fetchItems(ecrRefNum: String): List<TransactionItem>? = withContext(Dispatchers.IO) {
        try {
            SupabaseClientProvider.client.postgrest["transaction_items"]
                .select { filter { eq("ecr_ref_num", ecrRefNum) } }
                .decodeList<TransactionItem>()
                .sortedBy { it.line_no }
        } catch (e: Exception) {
            Log.w(TAG, "Fetch items failed for $ecrRefNum: ${e.message}")
            null
        }
    }

    /**
     * Updates hardware status locally and remotely.
     */
    suspend fun updateHardwareStatus(context: Context, ecrRefNum: String, status: String): Boolean =
        withContext(Dispatchers.IO) {
            // Update local
            try {
                val db = LocalDatabase.getInstance(context)
                val all = db.orderDao().getAll()
                all.find { it.ecrRefNum == ecrRefNum }?.let {
                    db.orderDao().update(it.copy(hardwareStatus = status))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Local HW update failed: ${e.message}")
            }

            val ok = updateHardwareStatusRemote(ecrRefNum, status)
            if (!ok) {
                OfflineQueueManager.enqueue(context.filesDir, PendingOp(type = "update_hw", ecrRefNum = ecrRefNum, status = status))
                Log.w(TAG, "Hardware status update queued offline: $ecrRefNum -> $status")
            }
            ok
        }

    /**
     * Flips payment_status locally and remotely.
     */
    suspend fun updatePaymentStatus(
        context: Context,
        ecrRefNum: String,
        status: String,
        entryMode: String? = null,
        // Card payments only: refines the PENDING row's provisional CREDIT_CARD once the terminal reports the real card.
        paymentMethod: String? = null,
        cardAid: String? = null,
        cardBin: String? = null,
        cardBrand: String? = null,
        // No card was read: clear the provisional CREDIT_CARD (type unknown).
        clearPaymentMethod: Boolean = false,
        // Bank authorization code of an approved card sale (reconciliation /
        // manual refunds). Not written since the PENDING-first flow (2026-09-01).
        authCode: String? = null
    ): Boolean =
        withContext(Dispatchers.IO) {
            // Update local
            try {
                val db = LocalDatabase.getInstance(context)
                val all = db.orderDao().getAll()
                all.find { it.ecrRefNum == ecrRefNum }?.let {
                    db.orderDao().update(it.copy(status = status))
                }
            } catch (e: Exception) {
                Log.e(TAG, "Local payment status update failed: ${e.message}")
            }

            val auth = realAuthCode(authCode)
            val ok = updatePaymentStatusRemote(ecrRefNum, status, entryMode, paymentMethod, cardAid, cardBin, cardBrand, clearPaymentMethod, auth)
            if (!ok) {
                OfflineQueueManager.enqueue(
                    context.filesDir,
                    PendingOp(
                        type = "update_status", ecrRefNum = ecrRefNum, status = status, entryMode = entryMode,
                        paymentMethod = paymentMethod, cardAid = cardAid, cardBin = cardBin, cardBrand = cardBrand,
                        clearPaymentMethod = clearPaymentMethod, authCode = auth
                    )
                )
                Log.w(TAG, "Payment status update queued offline: $ecrRefNum -> $status")
            }
            ok
        }

    /**
     * Final write for a card sale that didn't go through: CANCELLED when the
     * customer cancelled / timed out, DECLINED otherwise. With the card that
     * was read (also on a decline) it records the real card; with none, the
     * card type is unknown and payment_method is cleared.
     */
    suspend fun recordFailedCardSale(
        context: Context,
        ecrRefNum: String,
        card: com.goldsky.ssp.payment.hardware.IPaymentProvider.CardInfo?,
        cancelled: Boolean,
    ): Boolean = updatePaymentStatus(
        context, ecrRefNum, failedCardSaleStatus(cancelled), card?.entryMode,
        paymentMethod = card?.let { CardTypeClassifier.paymentMethod(it.scheme, it.aid, it.brand) },
        cardAid = card?.aid, cardBin = card?.bin, cardBrand = card?.brand,
        clearPaymentMethod = card == null,
    )

    fun failedCardSaleStatus(cancelled: Boolean) = if (cancelled) "CANCELLED" else "DECLINED"

    /** The provider's auth code, minus its "OK" stand-in for an approval that carried none. */
    fun realAuthCode(raw: String?): String? = raw?.trim()?.takeIf { it.isNotEmpty() && it != "OK" && it != "null" }

    /**
     * Pulls all local orders for the Records UI.
     */
    suspend fun getAllLocal(context: Context): List<OrderEntity> = withContext(Dispatchers.IO) {
        try {
            LocalDatabase.getInstance(context).orderDao().getAll()
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun TransactionRecord.toEntity() = OrderEntity(
        ecrRefNum = ecr_ref_num ?: "ERR_${System.currentTimeMillis()}",
        subtotalCents = subtotal_cents ?: amount,
        taxCents = tax_cents ?: 0,
        tipCents = tip_cents ?: 0,
        amountCents = amount,
        status = payment_status,
        hardwareStatus = hardware_status,
        paymentMethod = payment_method ?: "UNKNOWN",
        staffId = staff_id
    )

    /**
     * Raw network write, no offline queueing.
     */
    @kotlinx.serialization.Serializable
    private data class AcquirerParams(val p_ref: String, val p_type: String, val p_response: kotlinx.serialization.json.JsonObject)

    /**
     * Adds a payment-app answer to the row [ref] (approved, declined -- "<TransType>Declined" -- or a
     * failure with no answer, "<TransType>Failed"), moved server-side into transaction_payment_answers.
     * Best effort, never blocks or fails a sale. Queued when it can't land now -- the terminal is
     * offline, or its row isn't in the cloud yet (its insert is queued too): declines while offline
     * used to lose their reason (253 2026-11-29, 254 2026-12-03).
     */
    suspend fun recordAcquirerResponse(ref: String, type: String, answer: kotlinx.serialization.json.JsonObject, filesDir: java.io.File? = null) =
        withContext(Dispatchers.IO) {
            if (CoreConfig.isMock) return@withContext
            val updated = recordAcquirerResponseRemote(ref, type, answer)
            if (filesDir != null && (updated == null || updated == 0)) {
                OfflineQueueManager.enqueue(filesDir, PendingOp(
                    type = "acquirer_response", ecrRefNum = ref, status = type, answer = answer, queuedAt = System.currentTimeMillis()))
                Log.i(TAG, "Acquirer answer for $ref queued (${if (updated == null) "offline" else "row not in the cloud yet"})")
            }
        }

    /** Rows updated (0 = no such row of this terminal yet), null = not reached / refused. */
    suspend fun recordAcquirerResponseRemote(ref: String, type: String, answer: kotlinx.serialization.json.JsonObject): Int? =
        withContext(Dispatchers.IO) {
            runCatching {
                val r = SupabaseClientProvider.client.postgrest.rpc("device_record_acquirer_response", AcquirerParams(ref, type, answer))
                    .decodeAs<AcquirerResult>()
                if (r.success) r.updated else null
            }.onFailure { Log.w(TAG, "Acquirer answer for $ref not recorded: ${it.message}") }.getOrNull()
        }

    @Serializable
    private data class AcquirerResult(val success: Boolean = false, val updated: Int = 0)

    /** Replay of a queued answer: done once it lands, or after [ANSWER_GIVE_UP_MS] if its row never shows up. */
    fun acquirerReplayDone(updated: Int?, queuedAt: Long?, now: Long = System.currentTimeMillis()): Boolean = when {
        updated != null && updated > 0 -> true
        queuedAt == null || now - queuedAt > ANSWER_GIVE_UP_MS -> true
        else -> false
    }

    const val ANSWER_GIVE_UP_MS = 3L * 24 * 60 * 60 * 1000

    suspend fun recordTransactionRemote(record: TransactionRecord): Boolean = withContext(Dispatchers.IO) {
        if (CoreConfig.isMock) {
            Log.i(TAG, "MOCK: Transaction recorded (skipped remote)")
            return@withContext true
        }
        try {
            // transactions.product_id is a UUID FK; drop anything else (e.g. a
            // bundled-config id) rather than fail the whole insert.
            val sanitizedRecord = if (record.product_id != null && !isUuid(record.product_id)) {
                record.copy(product_id = null)
            } else {
                record
            }
            SupabaseClientProvider.client.postgrest["transactions"].insert(sanitizedRecord)
            Log.i(TAG, "Transaction recorded: ${record.ecr_ref_num}")
            true
        } catch (e: Exception) {
            if (isAlreadyRecorded(e.message)) {
                // The row is already in the cloud (an earlier attempt landed but
                // its answer got lost). Done -- retrying it only kept a dead
                // entry in the offline queue, which re-inserted a deleted test
                // sale on bay5 (2026-10-07).
                Log.i(TAG, "Transaction already recorded: ${record.ecr_ref_num}")
                return@withContext true
            }
            Log.e(TAG, "Error recording transaction: ${e.message}")
            false
        }
    }

    @Serializable
    private data class StatusRow(val payment_status: String? = null, val hardware_status: String? = null)

    /** Machine states that mean the customer got (at least part of) the service. */
    val SERVED_HARDWARE = setOf("ACK_RECEIVED", "COMMAND_SENT_UNCONFIRMED", "PARTIAL_DISPENSE")

    /**
     * Whether the cloud row says this sale was paid or served. null when the
     * cloud can't be reached (caller decides). Used before an automatic
     * reversal: a local row left PENDING while the cloud already shows the
     * sale served must not be refunded.
     */
    suspend fun cloudShowsPaidOrServed(ecrRefNum: String): Boolean? = withContext(Dispatchers.IO) {
        try {
            val row = SupabaseClientProvider.client.postgrest["transactions"]
                .select { filter { eq("ecr_ref_num", ecrRefNum) } }
                .decodeSingleOrNull<StatusRow>() ?: return@withContext false
            row.payment_status == "PAID" || row.hardware_status in SERVED_HARDWARE
        } catch (e: Exception) {
            Log.w(TAG, "Cloud status check failed for $ecrRefNum: ${e.message}")
            null
        }
    }

    /** Insert refused because this ecr_ref_num is already there (Postgres 23505 on its unique key). */
    fun isAlreadyRecorded(message: String?): Boolean =
        message != null && message.contains("transactions_ecr_ref_num_key")

    /**
     * UPDATE ... WHERE ecr_ref_num = ? that reports whether a row was actually
     * changed. PostgREST answers 200 with zero rows when RLS hides the row (e.g.
     * the auth session isn't linked to this device in device_auth_map), which
     * used to be logged as success while the transaction stayed PENDING. On zero
     * rows: re-link the session and retry once; still zero -> false, so the
     * caller queues it for replay instead of dropping it.
     */
    private suspend fun updateRows(
        label: String,
        ecrRefNum: String,
        values: io.github.jan.supabase.postgrest.query.PostgrestUpdate.() -> Unit
    ): Boolean {
        repeat(2) { attempt ->
            val result = SupabaseClientProvider.client.postgrest["transactions"].update(values) {
                select()
                filter { eq("ecr_ref_num", ecrRefNum) }
            }
            if (result.data.trim() != "[]") return true
            Log.w(TAG, "$label update matched 0 rows for $ecrRefNum (attempt ${attempt + 1})")
            if (attempt == 0) SupabaseClientProvider.relinkDeviceIdentity()
        }
        return false
    }

    /**
     * An offline sale: PENDING_UPLOAD when approved offline (also sets offline_auth),
     * then its upload outcome -- UPLOADED, or DECLINED, and then the sale is DECLINED
     * too (the bank refused the card; no money came). Queued offline.
     */
    suspend fun updateOfflineStatus(context: Context, ecrRefNum: String, status: String) = withContext(Dispatchers.IO) {
        if (status == "DECLINED") try {
            val db = LocalDatabase.getInstance(context)
            db.orderDao().getAll().find { it.ecrRefNum == ecrRefNum }?.let { db.orderDao().update(it.copy(status = "DECLINED")) }
        } catch (e: Exception) {
            Log.e(TAG, "Local offline status update failed: ${e.message}")
        }
        if (!updateOfflineStatusRemote(ecrRefNum, status)) {
            OfflineQueueManager.enqueue(context.filesDir, PendingOp(type = "offline_status", ecrRefNum = ecrRefNum, status = status))
            Log.w(TAG, "Offline status update queued: $ecrRefNum -> $status")
        }
    }

    suspend fun updateOfflineStatusRemote(ecrRefNum: String, status: String): Boolean = withContext(Dispatchers.IO) {
        try {
            updateRows("offline_status", ecrRefNum) {
                set("offline_status", status)
                if (status == "PENDING_UPLOAD") set("offline_auth", true)
                if (status == "DECLINED") set("payment_status", "DECLINED")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error updating offline status: ${e.message}")
            false
        }
    }

        suspend fun updateHardwareStatusRemote(ecrRefNum: String, status: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val updated = updateRows("hardware_status", ecrRefNum) { set("hardware_status", status) }
            if (!updated) return@withContext false
            Log.i(TAG, "Hardware status updated to $status for $ecrRefNum")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error updating status: ${e.message}")
            false
        }
    }

    suspend fun updatePaymentStatusRemote(
        ecrRefNum: String,
        status: String,
        entryMode: String? = null,
        paymentMethod: String? = null,
        cardAid: String? = null,
        cardBin: String? = null,
        cardBrand: String? = null,
        clearPaymentMethod: Boolean = false,
        authCode: String? = null
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val updated = updateRows("payment_status", ecrRefNum) {
                set("payment_status", status)
                // entryMode was accepted here but never written, so
                // transactions.entry_mode stayed null for every terminal.
                entryMode?.let { set("entry_mode", it) }
                if (paymentMethod != null) set("payment_method", paymentMethod)
                else if (clearPaymentMethod) set<String?>("payment_method", null)
                cardAid?.let { set("card_aid", it) }
                cardBin?.let { set("card_bin", it) }
                cardBrand?.let { set("card_brand", it) }
                authCode?.let { set("auth_code", it) }
            }
            if (!updated) return@withContext false
            Log.i(TAG, "Payment status updated to $status for $ecrRefNum")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Error updating payment status: ${e.message}")
            false
        }
    }
}
