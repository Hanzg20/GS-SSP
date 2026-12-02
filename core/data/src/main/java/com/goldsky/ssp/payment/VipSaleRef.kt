package com.goldsky.ssp.payment

/**
 * The reference of a member-card sale at a counter (Ourea, 2026-12-01): OUR-VIP-<card uid>-<millis>.
 *
 * vip_deduct takes a reference's money at most once, so an attempt whose answer was lost (network) keeps its
 * reference: the same card and amount asked again within [REUSE_MS] reuses it instead of risking a second
 * deduction. A finished attempt (approved or refused) is forgotten, so the next sale gets a new one.
 * The card is in the reference so the sale can be refunded later from the sales list (vip_refund needs it).
 */
object VipSaleRef {
    const val PREFIX = "OUR-VIP-"
    const val REUSE_MS = 10 * 60 * 1000L

    private data class Open(val card: String, val cents: Int, val ref: String, val at: Long)
    private var open: Open? = null

    @Synchronized
    fun forAttempt(cardUid: String, cents: Int, now: Long = System.currentTimeMillis()): String {
        open?.let { if (it.card == cardUid && it.cents == cents && now - it.at < REUSE_MS) return it.ref }
        val ref = PREFIX + cardUid + "-" + now
        open = Open(cardUid, cents, ref, now)
        return ref
    }

    /** The attempt has a final answer: the next one gets a new reference. */
    @Synchronized
    fun done(ref: String) {
        if (open?.ref == ref) open = null
    }

    /** The card a counter member sale was paid with, or null when [ref] isn't one of these. */
    fun cardOf(ref: String): String? {
        if (!ref.startsWith(PREFIX)) return null
        val rest = ref.removePrefix(PREFIX)
        val dash = rest.lastIndexOf('-')
        if (dash <= 0 || rest.substring(dash + 1).toLongOrNull() == null) return null
        return rest.substring(0, dash)
    }

    internal fun resetForTest() { open = null }
}
