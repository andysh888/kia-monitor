package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PollSchedulerTest {

    @Test
    fun normalBlockContainsThreeHighAndTwoLowParameters() {
        PollScheduler.reset()

        val block = PollScheduler.nextBlock(PollMode.NORMAL_NETWORK, singleRequests = false)

        assertEquals(5, block.parameters.size)
        assertEquals(
            listOf("dpf_egt", "dpf_dp", "ambient_temp", "battery_sensor", "soot_mass"),
            block.parameters.map { it.id },
        )
    }

    @Test
    fun normalBlockCyclesThroughAllGroups() {
        PollScheduler.reset()

        val first = PollScheduler.nextBlock(
            PollMode.NORMAL_NETWORK,
            singleRequests = false,
        ).parameters.map { it.id }
        val second = PollScheduler.nextBlock(
            PollMode.NORMAL_NETWORK,
            singleRequests = false,
        ).parameters.map { it.id }
        val third = PollScheduler.nextBlock(
            PollMode.NORMAL_NETWORK,
            singleRequests = false,
        ).parameters.map { it.id }

        assertNotEquals(first, second)
        assertTrue(third.contains("tcm"))
        assertEquals(5, third.size)
    }

    @Test
    fun regenBlockContainsSelectorAndOneOtherParameter() {
        PollScheduler.reset()

        val first = PollScheduler.nextBlock(PollMode.REGEN, singleRequests = false)
        val second = PollScheduler.nextBlock(PollMode.REGEN, singleRequests = false)

        assertEquals(listOf("tcm", "dpf_egt"), first.parameters.map { it.id })
        assertEquals(listOf("tcm", "dpf_dp"), second.parameters.map { it.id })
    }

    @Test
    fun singleModePollsTcmThreeTimesThenOneOtherParameter() {
        PollScheduler.reset()

        val first = PollScheduler.nextBlock(PollMode.REGEN, singleRequests = true)
        val second = PollScheduler.nextBlock(PollMode.REGEN, singleRequests = true)
        val third = PollScheduler.nextBlock(PollMode.REGEN, singleRequests = true)
        val fourth = PollScheduler.nextBlock(PollMode.REGEN, singleRequests = true)

        assertEquals(listOf("tcm"), first.parameters.map { it.id })
        assertEquals(listOf("tcm"), second.parameters.map { it.id })
        assertEquals(listOf("tcm"), third.parameters.map { it.id })
        assertEquals(1, fourth.parameters.size)
        assertEquals("dpf_egt", fourth.parameters.first().id)
    }

    @Test
    fun returnsIntervalsForEveryMode() {
        assertEquals(500L, PollScheduler.intervalMs(PollMode.NORMAL_NETWORK))
        assertEquals(10_000L, PollScheduler.intervalMs(PollMode.NORMAL_BATTERY))
        assertEquals(250L, PollScheduler.intervalMs(PollMode.REGEN))
    }
}
