package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PidRegistryTest {

    @Test
    fun decodesRpm() {
        val value = PidRegistry.decode(0x0C, byteArrayOf(0x1A, 0xF8.toByte()))
        assertNotNull(value)
        assertEquals(1726.0, value!!, 0.001)
    }

    @Test
    fun decodesCoolant() {
        val value = PidRegistry.decode(0x05, byteArrayOf(0x7B))
        assertEquals(83.0, value!!, 0.001)
    }

    @Test
    fun decodesVoltage() {
        val value = PidRegistry.decode(0x42, byteArrayOf(0x30, 0x39))
        assertEquals(12.345, value!!, 0.001)
    }

    @Test
    fun decodesDpfTemperature() {
        val value = PidRegistry.decode(0x7C, byteArrayOf(0x0F, 0xA0.toByte()))
        assertEquals(360.0, value!!, 0.001)
    }

    @Test
    fun decodesNineByteEgt() {
        val data = byteArrayOf(
            0x01,
            0x0F,
            0xA0.toByte(),
            0x00,
            0x00,
            0x00,
            0x00,
            0x00,
            0x00,
        )
        val value = PidRegistry.decode(0x78, data)
        assertEquals(360.0, value!!, 0.001)
    }

    @Test
    fun decodesLegacyTwoByteEgt() {
        val value = PidRegistry.decode(0x78, byteArrayOf(0x0F, 0xA0.toByte()))
        assertEquals(360.0, value!!, 0.001)
    }

    @Test
    fun returnsNullWhenEgtSensorIsNotSupported() {
        val data = ByteArray(9)
        assertNull(PidRegistry.decode(0x78, data))
    }

    @Test
    fun parsesSupportedPidMask() {
        val pids = PidRegistry.supportedPids(
            base = 0x00,
            mask = byteArrayOf(0xBE.toByte(), 0x3E, 0xB8.toByte(), 0x13),
        )

        assertTrue(0x0C in pids)
        assertTrue(0x0D in pids)
        assertTrue(0x20 in pids)
        assertFalse(0x02 in pids)
        assertFalse(0x10 in pids)
    }
}
