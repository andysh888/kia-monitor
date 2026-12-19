package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiPidTrackerTest {
    private var stored: String? = null

    private fun MultiPidTracker.connect(address: String) = attach(address, stored) { stored = it }

    @Test
    fun roadTimeoutPreservesFailuresAcrossReconnectAndVerdictsAcrossRestart() {
        val tracker = MultiPidTracker()
        tracker.connect("AA")
        tracker.record(0x22, false)
        tracker.record(0x01, true)
        tracker.record(0x22, false)
        tracker.connect("aa")
        assertTrue(tracker.canAttempt(0x22))
        tracker.record(0x22, false)
        val restarted = MultiPidTracker()
        val status = restarted.connect("AA")
        assertEquals(MultiPidCapability.AVAILABLE, status.mode01)
        assertEquals(MultiPidCapability.UNKNOWN, status.mode21)
        assertFalse(restarted.canAttempt(0x22))
        restarted.record(0x21, true)
        assertEquals(MultiPidCapability.AVAILABLE, MultiPidTracker().connect("AA").mode21)
    }

    @Test
    fun everySwitchIncludingReturnToPreviousAdapterStartsFresh() {
        val tracker = MultiPidTracker()
        tracker.connect("A")
        repeat(3) { tracker.record(0x22, false) }
        assertEquals(MultiPidStatus(), tracker.connect("B"))
        assertTrue(tracker.canAttempt(0x22))
        tracker.record(0x01, true)
        assertEquals(MultiPidStatus(), tracker.connect("A"))
        assertEquals(MultiPidStatus(), MultiPidTracker().connect("A"))
        tracker.record(0x21, true)
        assertEquals(MultiPidStatus(), MultiPidTracker().connect("B"))
    }
}
