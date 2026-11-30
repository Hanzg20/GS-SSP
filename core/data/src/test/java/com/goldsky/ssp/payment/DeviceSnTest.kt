package com.goldsky.ssp.payment

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceSnTest {
    private fun sn(read: String, saved: String? = null, linked: Boolean = false, reader: Boolean = true) =
        DeviceSn.resolve(read, saved, linked, reader, "ab12")

    @Test fun `a tablet without a reader gets its own number`() {
        assertEquals("OUREA_AB12", sn("SN_UNKNOWN"))
        assertEquals("OUREA_AB12", sn("SN_UNKNOWN", saved = "SN_UNKNOWN")) // saved but refused by the server
    }

    @Test fun `it keeps that number when a reader is plugged in`() =
        assertEquals("OUREA_AB12", sn("1234567890", saved = "OUREA_AB12", linked = true))

    @Test fun `a reader's number is used, and kept while the reader is unplugged`() {
        assertEquals("1234567890", sn("1234567890"))
        assertEquals("1234567890", sn("SN_UNKNOWN", saved = "1234567890"))
    }

    @Test fun `an install already linked under a placeholder keeps its store`() {
        assertEquals("SN_UNKNOWN", sn("SN_UNKNOWN", saved = "SN_UNKNOWN", linked = true))
        assertEquals("unknown", sn("unknown", saved = "unknown", linked = true, reader = false))
    }

    @Test fun `a terminal's real number is never replaced by a made-up one`() {
        assertEquals("WIZAR_SN_ERROR", sn("WIZAR_SN_ERROR", reader = false))
        assertEquals("WP123", sn("WP123", saved = "WIZAR_SN_ERROR", reader = false))
        assertEquals("WP123", sn("PAX_ERROR_SN", saved = "WP123", reader = false))
    }
}
