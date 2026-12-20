package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdapterHandoffTest {
    private var now = 0L
    private val events = mutableListOf<String>()
    private val handoff = AdapterHandoff({ now }, events::add)

    @Test
    fun switchingBackRestartsFullDelayAndRepeatedForegroundEventsDoNotExtendIt() {
        handoff.entered("Car Scanner")
        now += 120_000
        assertFalse(handoff.allow(automatic = true))
        assertFalse(handoff.allow(automatic = false))
        assertEquals(ConnectionState.Paused("Car Scanner"), handoff.pause())
        handoff.left()
        now += 59_999
        handoff.left()
        assertEquals(1, handoff.pause()?.seconds)
        assertFalse(handoff.allow(automatic = true))
        handoff.entered("Car Scanner")
        now += 1_000
        assertFalse(handoff.allow(automatic = true))
        handoff.left()
        assertEquals(60, handoff.pause()?.seconds)
        now += 60_000
        assertTrue(handoff.allow(automatic = true))
        handoff.completed(true)
        assertNull(handoff.pause())
        assertTrue(events.last().contains("возобновлён"))
    }

    @Test
    fun busyAfterPauseRetriesOncePerMinuteUntilSuccess() {
        handoff.entered("Car Scanner")
        handoff.left()
        repeat(3) {
            now += 60_000
            assertTrue(handoff.allow(automatic = true))
            handoff.completed(false)
            assertEquals(60, handoff.pause()?.seconds)
            assertFalse(handoff.allow(automatic = true))
        }
        now += 60_000
        handoff.completed(true)
        handoff.completed(false)
        assertNull(handoff.pause())
    }

    @Test
    fun manualConnectCancelsWaitAndRestoresNormalFailurePolicy() {
        handoff.entered("Car Scanner")
        handoff.left()
        now += 2_000
        assertTrue(handoff.allow(automatic = false))
        assertNull(handoff.pause())
        handoff.completed(false)
        assertTrue(handoff.allow(automatic = true))
    }

    @Test
    fun lateCompletionCannotClearNewConflict() {
        assertTrue(handoff.allow(automatic = true))
        handoff.entered("Car Scanner")
        handoff.completed(true)
        assertFalse(handoff.allow(automatic = true))
        handoff.left()
        handoff.completed(false)
        handoff.entered("Torque")
        assertEquals(ConnectionState.Paused("Torque"), handoff.pause())
    }
}
