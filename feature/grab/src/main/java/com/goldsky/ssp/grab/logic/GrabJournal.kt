package com.goldsky.ssp.grab.logic

import android.content.Context
import android.util.Log
import com.goldsky.ssp.payment.SupabaseClientProvider
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

/**
 * One door opening, kept on the terminal from before the card is asked for until the cloud has its
 * final state: a crash anywhere leaves it unfinished and [GrabRecovery] finishes it on the next start
 * by the same session id (the cabinet answers the same session again -- never charged twice).
 */
@Serializable
data class GrabSession(
    val id: String,
    /** PAYING, OPEN, RECOGNIZING, REVIEW, SETTLED, RELEASED, FAILED (grab.sessions.status). */
    val status: String,
    val holdCents: Int = GrabBill.HOLD_CENTS,
    val chargedCents: Int? = null,
    val unsureCents: Int = 0,
    val overCents: Int = 0,
    /** AUTHORIZED (held), PAID (completed), VOIDED (released / nothing held), CANCELLED (completion refused). */
    val paymentStatus: String? = null,
    val authCode: String? = null,
    val entryMode: String? = null,
    val cardBrand: String? = null,
    val cardBin: String? = null,
    val settleRef: String? = null,
    val acquirerResponse: JsonObject? = null,
    val lines: List<GrabBill.Line>? = null,
    val recognition: JsonObject? = null,
    val media: List<GrabController.Media> = emptyList(),
    /** UNSURE / UNKNOWN_ITEM / OVER_HOLD / NO_RESULT / COMPLETION_FAILED. */
    val reviewReason: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val openedAt: Long? = null,
    val closedAt: Long? = null,
    val settledAt: Long? = null,
    val synced: Boolean = false,
) {
    /** The money is decided: nothing left for the terminal to do but tell the cloud. */
    val finished get() = paymentStatus == "PAID" || paymentStatus == "VOIDED" || paymentStatus == "CANCELLED"
}

object GrabJournal {
    private const val TAG = "GrabJournal"
    private const val KEEP_MS = 7L * 24 * 3600_000
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Any()

    private fun prefs(context: Context) = context.getSharedPreferences("grab_sessions", Context.MODE_PRIVATE)

    fun all(context: Context): List<GrabSession> = synchronized(lock) {
        runCatching { json.decodeFromString<List<GrabSession>>(prefs(context).getString("list", "[]")!!) }
            .onFailure { Log.e(TAG, "Journal unreadable: ${it.message}") }.getOrDefault(emptyList())
    }

    fun get(context: Context, id: String) = all(context).firstOrNull { it.id == id }

    fun put(context: Context, s: GrabSession) = synchronized(lock) {
        val now = System.currentTimeMillis()
        val list = all(context).filter { it.id != s.id && !(it.finished && it.synced && now - it.createdAt > KEEP_MS) } + s
        // commit(), not apply(): this is the money's record, it must be on disk before the next step.
        prefs(context).edit().putString("list", json.encodeToString(list)).commit()
    }

    fun update(context: Context, id: String, change: (GrabSession) -> GrabSession): GrabSession? = synchronized(lock) {
        val s = get(context, id) ?: return null
        change(s).copy(synced = false).also { put(context, it) }
    }

    fun unfinished(context: Context) = all(context).filter { !it.finished }
    fun unsynced(context: Context) = all(context).filter { !it.synced }

    // java.time is API 26; the floor is 25.
    private fun iso(ms: Long?) = ms?.let {
        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(it))
    }

    /** grab_session_save's argument. */
    fun cloudJson(s: GrabSession, currency: String): JsonObject = buildJsonObject {
        put("session_id", s.id)
        put("status", s.status)
        put("hold_cents", s.holdCents)
        s.chargedCents?.let { put("charged_cents", it) }
        put("unsure_cents", s.unsureCents)
        put("over_cents", s.overCents)
        put("currency", currency)
        put("payment_method", "CREDIT_CARD")
        s.paymentStatus?.let { put("payment_status", it) }
        s.authCode?.let { put("auth_code", it) }
        s.entryMode?.let { put("entry_mode", it) }
        s.cardBrand?.let { put("card_brand", it) }
        s.cardBin?.let { put("card_bin", it) }
        s.settleRef?.let { put("settle_ref", it) }
        s.acquirerResponse?.let { put("acquirer_response", it) }
        s.recognition?.let { put("recognition", it) }
        put("needs_review", s.reviewReason != null)
        s.reviewReason?.let { put("review_reason", it) }
        iso(s.openedAt)?.let { put("opened_at", it) }
        iso(s.closedAt)?.let { put("closed_at", it) }
        iso(s.settledAt)?.let { put("settled_at", it) }
        s.lines?.let { lines ->
            put("items", json.encodeToJsonElement(lines.map {
                mapOf("product_id" to it.productId, "sku" to it.sku, "name" to it.name, "quantity" to it.quantity.toString(),
                    "unit_price_cents" to it.unitCents.toString(), "sure" to it.sure.toString(), "charged" to it.charged.toString())
            }))
        }
        if (s.media.isNotEmpty()) put("media", json.encodeToJsonElement(s.media))
    }

    @Serializable
    private data class SaveParams(val p: JsonObject)

    @Serializable
    private data class SaveResult(val success: Boolean = false, val message: String? = null)

    /** Every session the cloud hasn't got yet; offline = later. */
    suspend fun sync(context: Context, currency: String) {
        for (s in unsynced(context)) {
            val ok = runCatching {
                SupabaseClientProvider.client.postgrest.rpc("grab_session_save", SaveParams(cloudJson(s, currency))).decodeAs<SaveResult>()
            }.onFailure { Log.w(TAG, "Session ${s.id} not saved: ${it.message}") }.getOrNull()
            if (ok?.success == true) {
                synchronized(lock) { get(context, s.id)?.takeIf { it == s }?.let { put(context, it.copy(synced = true)) } }
            } else if (ok != null) Log.w(TAG, "Session ${s.id} refused: ${ok.message}")
        }
    }
}
