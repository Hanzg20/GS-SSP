package com.goldsky.ssp.payment

import android.util.Log
import io.github.jan.supabase.postgrest.postgrest
import io.github.jan.supabase.postgrest.rpc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/**
 * The store's close-out by tender (retail_day_close, docs/migrations/2026-12-06_day_close_by_tender.sql): every
 * terminal's sales by payment method plus table QR pay, Arke online orders and Uber Eats, each with its refunds and
 * tips, and every drawer that was open that day with its count. Read only.
 */
@Serializable
data class DayClose(
    val success: Boolean = false,
    val message: String? = null,
    val tenders: List<Tender> = emptyList(),
    val drawers: List<Drawer> = emptyList()
) {
    @Serializable
    data class Tender(
        val tender: String,
        val sales_n: Int = 0,
        val sales_cents: Long = 0,
        val tips_cents: Long = 0,
        val refunds_n: Int = 0,
        val refunds_cents: Long = 0,
        val net_cents: Long = 0
    )

    @Serializable
    data class Drawer(
        val id: String,
        val open: Boolean = false,
        val opened_at: String? = null,
        val opened_by: String? = null,
        val float_cents: Long = 0,
        val cash_sales_cents: Long = 0,
        val cash_refunds_cents: Long = 0,
        val pay_in_cents: Long = 0,
        val pay_out_cents: Long = 0,
        val expected_cents: Long = 0,
        val counted_cents: Long? = null,
        val over_short_cents: Long? = null,
        val closed_at: String? = null,
        val closed_by: String? = null
    )

    /** Where a tender's money ends up, in the order the close-out lists them. */
    enum class Landing { DRAWER, CARD, ONLINE, PLATFORM, PREPAID, OTHER }

    data class Group(val landing: Landing, val tenders: List<Tender>) {
        val netCents: Long get() = tenders.sumOf { it.net_cents }
    }

    /** Tenders grouped by where the money lands; empty groups left out. */
    fun groups(): List<Group> =
        tenders.groupBy { landing(it.tender) }.map { (l, ts) -> Group(l, ts) }.sortedBy { it.landing.ordinal }

    /** Money that came in (prepaid VIP balance and coupons aren't new money). */
    val collectedCents: Long get() = tenders.filter { landing(it.tender) != Landing.PREPAID }.sumOf { it.net_cents }
    val tipsCents: Long get() = tenders.sumOf { it.tips_cents }
    val overShortCents: Long get() = drawers.sumOf { it.over_short_cents ?: 0 }

    companion object {
        fun landing(tender: String): Landing = when (tender) {
            "CASH" -> Landing.DRAWER
            "CREDIT_CARD", "DEBIT_CARD", "QR_CODE" -> Landing.CARD
            "SCAN_PAY", "ARKE" -> Landing.ONLINE
            "UBER_EATS" -> Landing.PLATFORM
            "VIP_CARD", "COUPON" -> Landing.PREPAID
            else -> Landing.OTHER
        }
    }
}

object DayCloseRepository {
    private const val TAG = "DayClose"

    @Serializable private data class RangeParams(val p_start: String, val p_end: String)

    /** The store's close-out for [startIso, endIso) (UTC ISO, at most 36 h); null offline or refused. */
    suspend fun fetch(startIso: String, endIso: String): DayClose? = withContext(Dispatchers.IO) {
        try {
            SupabaseClientProvider.ensureAuthenticated()
            SupabaseClientProvider.client.postgrest.rpc("retail_day_close", RangeParams(startIso, endIso))
                .decodeAs<DayClose>().takeIf { it.success }
        } catch (e: Exception) {
            Log.w(TAG, "Day close failed: ${e.message}"); null
        }
    }
}
