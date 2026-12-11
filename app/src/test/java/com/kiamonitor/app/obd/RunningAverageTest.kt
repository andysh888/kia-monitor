package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RunningAverageTest {

    @Test
    fun averagesCollectedValues() {
        val average = RunningAverage()

        average.add(10.0)
        average.add(20.0)
        average.add(30.0)

        assertEquals(20.0, average.average!!, 0.001)
        assertEquals(3, average.count)
    }

    @Test
    fun resetClearsAccumulator() {
        val average = RunningAverage()
        average.add(42.0)

        average.reset()

        assertNull(average.average)
        assertEquals(0, average.count)
    }
}
