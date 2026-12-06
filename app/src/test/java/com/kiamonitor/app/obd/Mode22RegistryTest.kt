package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Mode22RegistryTest {

    private fun hex(text: String): ByteArray =
        text.trim()
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .map { it.toInt(16).toByte() }
            .toByteArray()

    @Test
    fun decodesEd03FromRealLog() {
        val data = hex(
            """
            FF E0 00 01 00 01
            00 00 00 00 00 10 00 01
            00 00 00 00 00 19 00 00
            00 00 00 00 00 00 00 00
            00 00 00 00 FF FF 00 14
            16 00 00 09 E0 15 90 00
            04 96 7B 09 E4 AC 0B 00
            1C 00 01 00 00 00 00 00
            FF FF
            """,
        )
        val values = definition(0x22, 0xED03).decode(data).associateBy { it.key }

        assertEquals(193.196, values["egt1"]!!.value!!, 0.001)
        assertEquals(202.6156, values["egt2"]!!.value!!, 0.001)
        assertEquals(165680.528, values["distance_last_regen"]!!.value!!, 0.001)
        assertEquals(300.667, values["distance_since_regen"]!!.value!!, 0.001)
        assertEquals(35.1372, values["fuel_since_regen"]!!.value!!, 0.001)
        assertEquals(165981.195, values["odometer"]!!.value!!, 0.001)
        assertEquals(0.0, values["regen_counter"]!!.value!!, 0.001)
        assertEquals("сбой", values["regen_result"]!!.display)
    }

    @Test
    fun decodesEd94SootMass() {
        val data = hex("19 01 1A AD 6F 29 2B 0B")
        val value = definition(0x22, 0xED94).decode(data).first()

        assertEquals(4.270588, value.value!!, 0.001)
    }

    @Test
    fun decodesE0f1DpfPressure() {
        val data = hex(
            """
            FF FF FF FC 00 1F 98 49
            AE 00 00 01 00 00 48 C7
            1A 91 73 88 5F 11 19 00
            AD 01 00 10 00 01 05 17
            16 00 00 04 96 7B 00 00
            """,
        )
        val value = definition(0x22, 0xE0F1).decode(data).first()

        assertEquals(-0.78421, value.value!!, 0.0001)
    }

    @Test
    fun decodesEd27BatteryCapacity() {
        val data = hex(
            """
            FF FF A0 80 00 00 0A A4
            6B 45 4A A4 03 69 2B 04
            11 00 00 57 5A 2A 00 00
            FF 00 FF FF FF FF FF 00
            FF FF FF FF FF FF FF
            """,
        )
        val values = definition(0x22, 0xED27).decode(data).associateBy { it.key }

        assertEquals(90.0, values["battery_capacity"]!!.value!!, 0.001)
        assertEquals(74.0, values["battery_soh"]!!.value!!, 0.001)
        assertEquals("нет", values["battery_charging"]!!.display)
    }

    @Test
    fun decodes21a0AtfTemperature() {
        val data = hex(
            """
            FF FF 00 00 0C 4C 00 00
            00 00 00 00 00 6A 12 2B
            14 4C C1 12 08 01 01 FF
            C0 C0 FF 00
            """,
        )
        val value = definition(0x21, 0xA0).decode(data).first()

        assertEquals(66.0, value.value!!, 0.001)
    }

    @Test
    fun decodes21a0GearSelector() {
        val data = ByteArray(28)
        data[13] = 0x6A
        data[20] = 3

        val values = definition(0x21, 0xA0).decode(data).associateBy { it.key }

        assertEquals(3.0, values["gear_raw"]!!.value!!, 0.001)
        assertEquals("P", values["gear_position"]!!.display)
    }

    @Test
    fun mapsGearSelectorValues() {
        GearSelector.byteIndex = 20
        val data = ByteArray(28)

        data[20] = 0
        assertEquals("D", GearSelector.label(GearSelector.raw(data)))
        data[20] = 1
        assertEquals("N", GearSelector.label(GearSelector.raw(data)))
        data[20] = 2
        assertEquals("R", GearSelector.label(GearSelector.raw(data)))
        data[20] = 3
        assertEquals("P", GearSelector.label(GearSelector.raw(data)))
        data[20] = 4
        assertEquals("M", GearSelector.label(GearSelector.raw(data)))
        data[20] = 7
        assertEquals("?", GearSelector.label(GearSelector.raw(data)))
    }

    @Test
    fun decodesEd01TorqueAndFans() {
        val data = ByteArray(31)
        data[30] = 3
        data[22] = 0xFF.toByte()
        data[23] = 0

        val values = definition(0x22, 0xED01).decode(data).associateBy { it.key }

        assertEquals(7.0587, values["torque"]!!.value!!, 0.001)
        assertEquals(100.0, values["fan_low"]!!.value!!, 0.001)
        assertEquals("выкл", values["fan_high"]!!.display)
    }

    @Test
    fun parsesRequestForms() {
        val ed03 = Mode22Registry.parseRequest("22ed03")
        assertNotNull(ed03)
        assertEquals(0x22, ed03!!.service)
        assertEquals(0xED03, ed03.pid)
        assertEquals(ObdEcu.ECM, ed03.ecu)
        assertEquals("22ED03", ed03.command)

        val tcm = Mode22Registry.parseRequest("21A0")
        assertNotNull(tcm)
        assertEquals(0x21, tcm!!.service)
        assertEquals(0xA0, tcm.pid)
        assertEquals(ObdEcu.TCM, tcm.ecu)
        assertEquals("21A0", tcm.command)

        assertNull(Mode22Registry.parseRequest("123"))
        assertTrue(Mode22Registry.parseRequest("22ED03")!!.command.startsWith("22"))
    }

    private fun definition(service: Int, pid: Int): Mode22PidDefinition =
        Mode22Registry.find(service, pid)
            ?: error("No definition for %02X %04X".format(service, pid))
}
