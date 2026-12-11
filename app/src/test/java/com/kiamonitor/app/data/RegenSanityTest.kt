package com.kiamonitor.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegenSanityTest {

    @Test
    fun keepsBoundaryDistance() {
        assertFalse(RegenSanity.isAnomalousRegen(2000.0))
    }

    @Test
    fun flagsDistanceAboveLimit() {
        assertTrue(RegenSanity.isAnomalousRegen(2000.1))
    }

    @Test
    fun ignoresUnknownDistance() {
        assertFalse(RegenSanity.isAnomalousRegen(null))
    }
}
