package com.goldsky.ssp.payment

/**
 * Which SN a desktop POS (Ourea) goes by. An ordinary tablet has no terminal SN, only its
 * plugged-in ID TECH reader's: without a reader every tablet read the same "SN_UNKNOWN",
 * so the second one was refused as someone else (invalid_secret, Lenovo TB375FC 2026-11-29).
 * Such a tablet gets its own "OUREA_<android id>", and keeps it when a reader is plugged in
 * later. WizarPOS / PAX terminals have a real SN: one that can't be read yet is never replaced
 * by a made-up one, it is read again at the next start.
 */
object DeviceSn {
    const val OWN_PREFIX = "OUREA_"

    private val PLACEHOLDERS = setOf("", "UNKNOWN", "SN_UNKNOWN", "WIZAR_SN_UNKNOWN", "WIZAR_SN_ERROR", "PAX_UNKNOWN_SN", "PAX_ERROR_SN")

    fun isPlaceholder(sn: String?): Boolean =
        sn == null || sn.trim().uppercase() in PLACEHOLDERS || sn.startsWith("MOCK_SN")

    /**
     * [read]: what the hardware says now; [saved]: what this install used last; [linked]: the
     * server already linked this install to [saved] (it holds the secret); [externalReader]: the
     * SN would come from a plugged-in reader; [ownId]: this tablet's own id.
     */
    fun resolve(read: String, saved: String?, linked: Boolean, externalReader: Boolean, ownId: String): String = when {
        saved != null && saved.startsWith(OWN_PREFIX) -> saved
        !isPlaceholder(read) -> read
        // The reader is unplugged / not ready: still the same device. An install already linked
        // under a placeholder keeps it, or it would lose its store.
        saved != null && (linked || !isPlaceholder(saved)) -> saved
        externalReader -> OWN_PREFIX + ownId.uppercase()
        else -> read
    }
}
