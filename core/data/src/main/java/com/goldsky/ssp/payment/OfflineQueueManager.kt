package com.goldsky.ssp.payment

import android.util.Log
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
data class PendingOp(
    val type: String, // "insert" | "insert_items" | "update_hw" | "update_status" | "delivery_paid" | "dine_payment" | "partial_refund" | "clock_in" | "clock_out" | "acquirer_response"
    val record: TransactionRecord? = null,
    // Only on "insert_items" ops (see TransactionRepository.recordItems).
    val items: List<TransactionItem>? = null,
    // Only on "delivery_paid" ops (see DeliveryOrderRepository.markPaid).
    val orderId: String? = null,
    // Only on "refund" ops (see TransactionRepository.recordRefund).
    val approverId: String? = null,
    val approverName: String? = null,
    val refundedAt: String? = null,
    val ecrRefNum: String? = null,
    val status: String? = null,
    // Only ever set on "update_status" ops (see TransactionRepository.updatePaymentStatus).
    val entryMode: String? = null,
    val paymentMethod: String? = null,
    val cardAid: String? = null,
    val cardBin: String? = null,
    val cardBrand: String? = null,
    val clearPaymentMethod: Boolean = false,
    val authCode: String? = null,
    // Only on "dine_payment" ops (DineRepository.recordPayment): orderId = the check.
    val amountCents: Int? = null,
    val taxCents: Int? = null,
    val tipCents: Int? = null,
    val itemIds: List<String>? = null,
    val paidBy: String? = null,
    // Only on "partial_refund" ops (TransactionRepository.recordPartialRefund): amountCents / taxCents /
    // approver / refundedAt / ecrRefNum as above, status = how.
    val refundRef: String? = null,
    val refundLines: List<RefundLine>? = null,
    // Only on "clock_in" / "clock_out" ops (TimeClockRepository): the person, the terminal's punch id, when.
    val staffId: String? = null,
    val punchRef: String? = null,
    val punchAt: String? = null,
    // Only on "acquirer_response" ops (TransactionRepository.recordAcquirerResponse): ecrRefNum, status = the
    // answer's key (e.g. "PurchaseDeclined"), the sanitised answer, and when it was queued (given up after 3 days).
    val answer: kotlinx.serialization.json.JsonObject? = null,
    val queuedAt: Long? = null
)

/**
 * File-backed queue for transaction writes that failed to reach Supabase
 * (offline / network error). Drained by TransactionReplayWorker once
 * connectivity returns, so a network drop mid-wash doesn't leave a paid
 * transaction permanently missing from the audit trail.
 *
 * Operates directly on a File (not Context) so it's plain-JVM unit testable;
 * see [queueFile] for the Android-side convenience wrapper.
 */
object OfflineQueueManager {
    private const val TAG = "OfflineQueueManager"
    const val QUEUE_FILE_NAME = "pending_transactions.json"

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(PendingOp.serializer())
    private val mutex = Mutex()

    fun queueFile(filesDir: File): File = File(filesDir, QUEUE_FILE_NAME)

    suspend fun enqueue(filesDir: File, op: PendingOp) = mutex.withLock {
        val current = readFile(queueFile(filesDir)).toMutableList()
        current.add(op)
        writeFile(queueFile(filesDir), current)
    }

    suspend fun size(filesDir: File): Int = mutex.withLock {
        readFile(queueFile(filesDir)).size
    }

    /**
     * Attempts to flush every queued op via [send]. Ops that fail again stay
     * queued, in original order, for the next drain attempt.
     */
    suspend fun drain(filesDir: File, send: suspend (PendingOp) -> Boolean) = mutex.withLock {
        val file = queueFile(filesDir)
        val pending = readFile(file)
        if (pending.isEmpty()) return@withLock

        val stillPending = mutableListOf<PendingOp>()
        for (op in pending) {
            val ok = try {
                send(op)
            } catch (e: Exception) {
                Log.w(TAG, "Replay failed for $op: ${e.message}")
                false
            }
            if (!ok) stillPending.add(op)
        }
        writeFile(file, stillPending)
        Log.i(
            TAG,
            "Replay drain: ${pending.size - stillPending.size}/${pending.size} succeeded, " +
                "${stillPending.size} remain queued"
        )
    }

    fun readFile(file: File): List<PendingOp> {
        return try {
            if (!file.exists()) emptyList()
            else json.decodeFromString(serializer, file.readText())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read offline queue, resetting: ${e.message}")
            emptyList()
        }
    }

    fun writeFile(file: File, ops: List<PendingOp>) {
        try {
            file.writeText(json.encodeToString(serializer, ops))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to write offline queue: ${e.message}")
        }
    }
}
