package com.goldsky.ssp.payment

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * Periodically drains OfflineQueueManager, replaying transaction writes that
 * failed while the device was offline. Scheduled alongside the ad-sync /
 * heartbeat workers in AdManager.init.
 */
class TransactionReplayWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        return try {
            OfflineQueueManager.drain(applicationContext.filesDir) { op ->
                when (op.type) {
                    "insert" -> op.record?.let { TransactionRepository.recordTransactionRemote(it) } ?: true
                    // Queued after its "insert", so the parent row lands first (FK on ecr_ref_num).
                    "insert_items" -> op.items?.let { TransactionRepository.recordItemsRemote(it) } ?: true
                    // A refusal (false) is final -- only a transport failure (null) stays queued.
                    "delivery_paid" -> {
                        val id = op.orderId
                        val ref = op.ecrRefNum
                        if (id != null && ref != null) {
                            DeliveryOrderRepository.markPaidRemote(id, ref, op.paymentMethod ?: "UNKNOWN") != null
                        } else {
                            true // malformed entry, drop it rather than retry forever
                        }
                    }
                    "dine_payment" -> {
                        val id = op.orderId
                        val ref = op.ecrRefNum
                        val amount = op.amountCents
                        if (id != null && ref != null && amount != null) {
                            DineRepository.recordPaymentRemote(id, ref, amount, op.taxCents ?: 0, op.tipCents ?: 0, op.paymentMethod, op.paidBy, op.itemIds) != null
                        } else {
                            true // malformed entry, drop it rather than retry forever
                        }
                    }
                    // orderId = the member, amountCents = points used, approverName = the cashier.
                    "member_sale" -> {
                        val m = op.orderId; val ref = op.ecrRefNum
                        if (m != null && ref != null) LoyaltyRepository.recordSaleRemote(m, ref, op.amountCents ?: 0, op.approverName) != null else true
                    }
                    "offline_status" -> {
                        val ref = op.ecrRefNum; val st = op.status
                        if (ref != null && st != null) TransactionRepository.updateOfflineStatusRemote(ref, st) else true
                    }
                    "clock_in", "clock_out" -> {
                        val id = op.staffId; val ref = op.punchRef
                        if (id != null && ref != null) TimeClockRepository.punchRemote(op.type == "clock_in", id, ref, op.punchAt) != null
                        else true
                    }
                    "partial_refund" -> {
                        val ref = op.ecrRefNum; val rr = op.refundRef; val amt = op.amountCents
                        if (ref != null && rr != null && amt != null) {
                            TransactionRepository.recordPartialRefundRemote(ref, PartialRefund(rr, op.refundLines.orEmpty(), amt, op.taxCents ?: 0),
                                op.status, op.approverId, op.approverName, op.refundedAt) != null
                        } else true
                    }
                    "refund" -> {
                        val ref = op.ecrRefNum
                        val status = op.status
                        if (ref != null && status != null) {
                            TransactionRepository.recordRefundRemote(ref, status, op.approverId, op.approverName, op.refundedAt)
                        } else {
                            true // malformed entry, drop it rather than retry forever
                        }
                    }
                    "update_hw" -> {
                        val ref = op.ecrRefNum
                        val status = op.status
                        if (ref != null && status != null) {
                            TransactionRepository.updateHardwareStatusRemote(ref, status)
                        } else {
                            true // malformed entry, drop it rather than retry forever
                        }
                    }
                    "update_status" -> {
                        val ref = op.ecrRefNum
                        val status = op.status
                        if (ref != null && status != null) {
                            // Iris used to queue "FAILED", which payment_status doesn't
                            // allow -- those rows sat PENDING forever. Land them as DECLINED.
                            val landable = if (status == "FAILED") "DECLINED" else status
                            TransactionRepository.updatePaymentStatusRemote(ref, landable, op.entryMode, op.paymentMethod, op.cardAid, op.cardBin, op.cardBrand, op.clearPaymentMethod, op.authCode)
                        } else {
                            true // malformed entry, drop it rather than retry forever
                        }
                    }
                    // Its row's "insert" may still be queued ahead of it: kept until it lands (3 days at most).
                    "acquirer_response" -> {
                        val ref = op.ecrRefNum; val key = op.status; val answer = op.answer
                        if (ref != null && key != null && answer != null) {
                            TransactionRepository.acquirerReplayDone(TransactionRepository.recordAcquirerResponseRemote(ref, key, answer), op.queuedAt)
                        } else true
                    }
                    else -> true // unknown op type, drop it
                }
            }
            Result.success()
        } catch (e: Exception) {
            Log.e("TransactionReplayWorker", "Replay worker failed: ${e.message}")
            Result.retry()
        }
    }
}
