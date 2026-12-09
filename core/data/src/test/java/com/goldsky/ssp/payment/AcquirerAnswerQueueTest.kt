package com.goldsky.ssp.payment

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A declined card's answer queued while offline survives the queue file and is kept until its row is there. */
class AcquirerAnswerQueueTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val answer = JsonObject(mapOf("RespCode" to JsonPrimitive("001"), "RespDesc" to JsonPrimitive("Declined")))

    @Test
    fun `queued answer round-trips through the queue file`() = runBlocking {
        val dir = tempFolder.newFolder()
        OfflineQueueManager.enqueue(dir, PendingOp(type = "insert", record = TransactionRecord(device_sn = "SN", amount = 400, payment_status = "PENDING", ecr_ref_num = "CARD_1")))
        OfflineQueueManager.enqueue(dir, PendingOp(type = "acquirer_response", ecrRefNum = "CARD_1", status = "PurchaseDeclined", answer = answer, queuedAt = 123L))

        val ops = OfflineQueueManager.readFile(OfflineQueueManager.queueFile(dir))
        assertEquals(listOf("insert", "acquirer_response"), ops.map { it.type })
        assertEquals(answer, ops[1].answer)
        assertEquals("PurchaseDeclined", ops[1].status)
        assertEquals(123L, ops[1].queuedAt)
    }

    @Test
    fun `replay is done once the answer lands`() {
        assertTrue(TransactionRepository.acquirerReplayDone(updated = 1, queuedAt = 0L, now = 1L))
    }

    @Test
    fun `replay keeps the answer while its row is not in the cloud yet or the terminal is offline`() {
        assertFalse(TransactionRepository.acquirerReplayDone(updated = 0, queuedAt = 1_000L, now = 2_000L))
        assertFalse(TransactionRepository.acquirerReplayDone(updated = null, queuedAt = 1_000L, now = 2_000L))
    }

    @Test
    fun `replay gives up after three days or without a queue time`() {
        val q = 1_000L
        assertTrue(TransactionRepository.acquirerReplayDone(updated = 0, queuedAt = q, now = q + TransactionRepository.ANSWER_GIVE_UP_MS + 1))
        assertTrue(TransactionRepository.acquirerReplayDone(updated = null, queuedAt = null))
    }
}
