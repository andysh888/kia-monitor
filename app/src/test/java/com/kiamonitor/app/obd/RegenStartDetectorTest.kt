package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RegenStartDetectorTest {

    @Test
    fun startsAfterFourNetworkConfirmations() {
        val detector = RegenStartDetector()

        repeat(3) {
            assertEquals(
                RegenStartDetector.Decision.NONE,
                detector.onReading(500.0, 100.0, PollMode.NORMAL_NETWORK),
            )
        }

        assertEquals(
            RegenStartDetector.Decision.START,
            detector.onReading(500.0, 100.0, PollMode.NORMAL_NETWORK),
        )
    }

    @Test
    fun blocksStartWhenDistanceIsAboveLimit() {
        val detector = RegenStartDetector()

        repeat(6) {
            assertEquals(
                RegenStartDetector.Decision.NONE,
                detector.onReading(500.0, 2500.0, PollMode.NORMAL_NETWORK),
            )
        }
    }

    @Test
    fun doesNotStartWithoutDistance() {
        val detector = RegenStartDetector()

        repeat(6) {
            assertEquals(
                RegenStartDetector.Decision.NONE,
                detector.onReading(500.0, null, PollMode.NORMAL_NETWORK),
            )
        }
    }

    @Test
    fun batteryModeRequiresTwoExtraReads() {
        val detector = RegenStartDetector()

        assertEquals(
            RegenStartDetector.Decision.NEEDS_ECONOMY_CHECK,
            detector.onReading(500.0, 100.0, PollMode.NORMAL_BATTERY),
        )

        val confirmed = detector.confirmEconomy(
            RegenStartDetector.Sample(500.0, 100.0),
            RegenStartDetector.Sample(510.0, 100.0),
        )

        assertTrue(confirmed)
    }

    @Test
    fun batteryModeRejectsUnconfirmedReads() {
        val detector = RegenStartDetector()

        detector.onReading(500.0, 100.0, PollMode.NORMAL_BATTERY)

        val confirmed = detector.confirmEconomy(
            RegenStartDetector.Sample(500.0, 100.0),
            RegenStartDetector.Sample(200.0, 100.0),
        )

        assertFalse(confirmed)
    }

    @Test
    fun resetsConfirmationsAfterFailedReading() {
        val detector = RegenStartDetector()

        repeat(3) {
            detector.onReading(500.0, 100.0, PollMode.NORMAL_NETWORK)
        }
        detector.onReading(200.0, 100.0, PollMode.NORMAL_NETWORK)

        assertEquals(
            RegenStartDetector.Decision.NONE,
            detector.onReading(500.0, 100.0, PollMode.NORMAL_NETWORK),
        )
    }
}
