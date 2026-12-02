package com.goldsky.ssp.payment

import org.junit.Assert.assertEquals
import org.junit.Test

class DineKitchenModeTest {
    @Test fun serverModeWins() =
        assertEquals("FIRST_ROUND", DineRepository.Settings(scan_auto_kitchen = false, scan_kitchen_mode = "FIRST_ROUND").mode)

    @Test fun olderServerFallsBackToTheSwitch() {
        assertEquals(DineRepository.KITCHEN_AUTO, DineRepository.Settings(scan_auto_kitchen = true).mode)
        assertEquals(DineRepository.KITCHEN_CONFIRM, DineRepository.Settings(scan_auto_kitchen = false).mode)
    }
}
