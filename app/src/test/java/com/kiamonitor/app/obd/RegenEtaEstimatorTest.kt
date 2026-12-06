package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class RegenEtaEstimatorTest {

    @Before
    fun reset() {
        RegenEtaEstimator.reset()
    }

    @Test
    fun estimatesFromSootDrop() {
        val start = 1_000_000L
        RegenEtaEstimator.add(10.0, start)
        RegenEtaEstimator.add(4.0, start + 5 * 60_000L)

        assertEquals(3, RegenEtaEstimator.etaMinutes(start + 5 * 60_000L))
    }

    @Test
    fun returnsNullWhenSootRises() {
        val start = 1_000_000L
        RegenEtaEstimator.add(4.0, start)
        RegenEtaEstimator.add(6.0, start + 5 * 60_000L)

        assertNull(RegenEtaEstimator.etaMinutes(start + 5 * 60_000L))
    }

    @Test
    fun returnsNullForShortSpan() {
        val start = 1_000_000L
        RegenEtaEstimator.add(4.0, start)
        RegenEtaEstimator.add(3.0, start + 30_000L)

        assertNull(RegenEtaEstimator.etaMinutes(start + 30_000L))
    }

    @Test
    fun resetClearsSamples() {
        val start = 1_000_000L
        RegenEtaEstimator.add(10.0, start)
        RegenEtaEstimator.add(4.0, start + 5 * 60_000L)
        RegenEtaEstimator.reset()

        assertNull(RegenEtaEstimator.etaMinutes(start + 5 * 60_000L))
    }
}
