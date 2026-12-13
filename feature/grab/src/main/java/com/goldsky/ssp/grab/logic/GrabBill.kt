package com.goldsky.ssp.grab.logic

import kotlinx.serialization.Serializable

/**
 * What a closed door costs (docs/vending/mode3, owner 2026-12-12):
 *  - only SURE lines of products we know are charged; unsure or unknown ones go to review, not charged;
 *  - never more than the hold (a pre-authorization can't be completed above it): the rest is OVER_HOLD;
 *  - nothing sure = nothing charged (the hold is released).
 */
object GrabBill {
    /** The hold, the same for every store (owner 2026-12-12: fixed, not a store setting). */
    const val HOLD_CENTS = 1500

    data class Product(val id: String, val name: String, val priceCents: Int, val sku: String?)

    @Serializable
    data class Line(
        val name: String,
        val productId: String? = null,
        val sku: String? = null,
        val quantity: Int,
        val unitCents: Int,
        val sure: Boolean,
        /** Counted in [Bill.chargeCents]. */
        val charged: Boolean,
    ) {
        val totalCents get() = quantity * unitCents
    }

    data class Bill(
        val lines: List<Line>,
        val chargeCents: Int,
        /** Unsure / unknown lines, priced where we can: not charged. */
        val unsureCents: Int,
        /** Sure lines above the hold: not chargeable. */
        val overCents: Int,
        /** UNSURE / UNKNOWN_ITEM / OVER_HOLD, or null when nothing needs a person. */
        val reviewReason: String?,
    ) {
        val needsReview get() = reviewReason != null
    }

    fun bill(items: List<GrabController.Item>, catalog: List<Product>, cabinetSaysReview: Boolean = false): Bill {
        val byId = catalog.associateBy { it.id }
        val bySku = catalog.filter { !it.sku.isNullOrBlank() }.associateBy { it.sku!!.trim().uppercase() }
        var unknown = false
        val lines = items.filter { it.quantity > 0 }.map { i ->
            val p = i.product_id?.let { byId[it] } ?: i.sku?.let { bySku[it.trim().uppercase()] }
            if (p == null) unknown = true
            Line(
                name = p?.name ?: i.name ?: i.sku ?: "?", productId = p?.id, sku = i.sku,
                quantity = i.quantity, unitCents = p?.priceCents ?: 0, sure = i.sure, charged = i.sure && p != null,
            )
        }
        val sure = lines.filter { it.charged }.sumOf { it.totalCents }
        val charge = minOf(sure, HOLD_CENTS)
        val over = sure - charge
        val unsure = lines.filter { !it.charged }.sumOf { it.totalCents }
        val reason = when {
            unknown -> "UNKNOWN_ITEM"
            lines.any { !it.sure } || cabinetSaysReview -> "UNSURE"
            over > 0 -> "OVER_HOLD"
            else -> null
        }
        return Bill(lines, charge, unsure, over, reason)
    }
}
