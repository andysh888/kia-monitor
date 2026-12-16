package com.kiamonitor.app.obd

import android.bluetooth.BluetoothDevice
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Elm327ClientTest {

    private class FakeTransport(
        private val responses: Map<String, String>,
    ) : ObdTransport {

        val commands = mutableListOf<String>()

        override var isConnected: Boolean = true

        override suspend fun connect(device: BluetoothDevice): Result<Unit> =
            Result.success(Unit)

        override suspend fun request(command: String, timeoutMs: Long): String {
            commands += command
            return responses[command].orEmpty()
        }

        override suspend fun disconnect() {
            isConnected = false
        }
    }

    @Test
    fun initializesAdapterInfo() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "ATSH 7E0" to "OK",
                "ATI" to "ELM327 v1.5",
                "ATDP" to "AUTO, ISO 15765-4 (CAN 11/500)",
                "ATDPN" to "A6",
                "ATRV" to "12.6V",
            ),
        )
        val client = Elm327Client(transport)

        val info = client.initialize()

        assertEquals("ELM327 v1.5", info.firmware)
        assertEquals("AUTO, ISO 15765-4 (CAN 11/500)", info.protocol)
        assertEquals("6", info.protocolNumber)
        assertEquals(12.6, info.voltage!!, 0.001)
        assertTrue(transport.commands.contains("ATE0"))
        assertTrue(transport.commands.contains("ATS0"))
        assertTrue(transport.commands.contains("ATSP6"))
        assertTrue(transport.commands.contains("ATAL"))
        assertTrue(transport.commands.contains("ATCAF1"))
        assertTrue(transport.commands.contains("ATH1"))
        assertTrue(transport.commands.contains("ATSH 7E0"))
    }

    @Test
    fun initializeAppliesAdaptiveAtst32() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "ATSH 7E0" to "OK",
                "ATST 32" to "OK",
                "ATI" to "ELM327 v1.5",
                "ATDP" to "AUTO, ISO 15765-4 (CAN 11/500)",
                "ATDPN" to "A6",
                "ATRV" to "12.6V",
            ),
        )
        val adaptive = AdaptiveAtstController(multiEnabled = { false })
        val client = Elm327Client(transport, adaptiveAtst = adaptive)

        client.initialize()

        assertTrue(transport.commands.contains("ATST 32"))
        assertEquals(200, adaptive.status.value.confirmedMs)
    }

    @Test
    fun queriesMode01WithHeaders() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "ATSH 7E0" to "OK",
                "010C" to "7E8 04 41 0C 1A F8",
            ),
        )
        val client = Elm327Client(transport)

        val payload = client.queryMode01(0x0C)

        assertNotNull(payload)
        assertArrayEquals(byteArrayOf(0x1A, 0xF8.toByte()), payload)
    }

    @Test
    fun probesMode22WithHeaders() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "222180" to "7E8 05 62 21 80 00 00",
            ),
        )
        val client = Elm327Client(transport)

        val result = client.probeRequest("222180").getOrThrow()

        assertTrue(result.supported)
        assertEquals(1, result.frames.size)
        assertEquals("7E8", result.frames[0].header)
        assertArrayEquals(
            byteArrayOf(0x62, 0x21, 0x80.toByte(), 0x00, 0x00),
            result.frames[0].payload,
        )

        val probeIndex = transport.commands.indexOf("222180")
        assertTrue(probeIndex > 0)
        assertEquals("ATH1", transport.commands[probeIndex - 1])
    }

    @Test
    fun reportsUnsupportedMode22() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "222180" to "NO DATA",
            ),
        )
        val client = Elm327Client(transport)

        val result = client.probeRequest("222180").getOrThrow()

        assertEquals(false, result.supported)
        assertTrue(result.frames.isEmpty())
    }

    @Test
    fun readsTcm21A0WithMultiFrame() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "ATSH 7E1" to "OK",
                "21A0" to """
                    7E9 10 10 61 A0 FF FF 00 00
                    7E9 21 0C 4C 00 00 00 00 00
                    7E9 22 00 00 6A
                """.trimIndent(),
            ),
        )
        val client = Elm327Client(transport)

        val result = client.probeRequest("21A0").getOrThrow()

        assertTrue(result.supported)
        assertEquals(66.0, result.values.first { it.key == "atf_temp" }.value!!, 0.001)
        assertTrue(transport.commands.contains("ATSH 7E1"))
    }

    @Test
    fun parsesMultiPidMode01Response() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "01050D" to "7E8 05 41 05 7B 0D 32",
            ),
        )
        val client = Elm327Client(transport)
        val coolant = ObdRequest(0x01, 0x05, ObdEcu.ECM)
        val speed = ObdRequest(0x01, 0x0D, ObdEcu.ECM)

        val responses = client.queryMulti(listOf(coolant, speed))

        assertArrayEquals(byteArrayOf(0x7B), responses[0].data)
        assertArrayEquals(byteArrayOf(0x32), responses[1].data)
        assertTrue(transport.commands.contains("01050D"))
        assertTrue(!transport.commands.contains("0105"))
        assertTrue(!transport.commands.contains("010D"))
    }

    @Test
    fun fallsBackToSinglePidWhenMultiFails() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "01050D" to "NO DATA",
                "0105" to "7E8 03 41 05 7B",
                "010D" to "7E8 03 41 0D 32",
            ),
        )
        val client = Elm327Client(transport)
        val coolant = ObdRequest(0x01, 0x05, ObdEcu.ECM)
        val speed = ObdRequest(0x01, 0x0D, ObdEcu.ECM)

        val responses = client.queryMulti(listOf(coolant, speed))

        assertArrayEquals(byteArrayOf(0x7B), responses[0].data)
        assertArrayEquals(byteArrayOf(0x32), responses[1].data)
        assertTrue(transport.commands.contains("0105"))
        assertTrue(transport.commands.contains("010D"))
    }

    @Test
    fun returnsFailureForInvalidRequest() = runBlocking {
        val transport = FakeTransport(emptyMap())
        val client = Elm327Client(transport)

        val result = client.probeRequest("123")

        assertTrue(result.isFailure)
        assertNotNull(result.exceptionOrNull())
    }

    @Test
    fun logsTimedSinglePidExchange() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "ATSH 7E0" to "OK",
                "010C" to "7E8 04 41 0C 1A F8",
            ),
        )
        val events = mutableListOf<LogEvent>()
        var ticks = 0L
        val client = Elm327Client(
            transport,
            { events += it },
            {
                ticks += 100L
                ticks
            },
        )

        client.queryMode01(0x0C)

        val tx = events.first { it.direction == LogEntry.Direction.TX && it.text == "010C" }
        assertEquals(LogEntry.ReadKind.SINGLE, tx.readKind)
        assertEquals(1, tx.service)
        assertEquals(listOf(0x0C), tx.pids)
        assertEquals("7E0", tx.ecu)
        assertTrue(tx.description.contains("PID 0C"))

        val rx = events.first { it.text.startsWith("7E8") }
        assertEquals(100L, rx.durationMs)
        assertEquals(LogStatus.OK, rx.status)
        assertEquals(LogEntry.Direction.RX, rx.direction)
    }

    @Test
    fun logsMultiPidDescriptionAndPids() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "01050D" to "7E8 05 41 05 7B 0D 32",
            ),
        )
        val events = mutableListOf<LogEvent>()
        val client = Elm327Client(transport, onLog = { events += it })

        client.queryMulti(
            listOf(
                ObdRequest(0x01, 0x05, ObdEcu.ECM),
                ObdRequest(0x01, 0x0D, ObdEcu.ECM),
            ),
        )

        val tx = events.first { it.direction == LogEntry.Direction.TX && it.text == "01050D" }
        assertEquals(LogEntry.ReadKind.MULTI, tx.readKind)
        assertEquals(listOf(0x05, 0x0D), tx.pids)
        assertTrue(tx.description.contains("2 PID"))

        val rx = events.first { it.direction == LogEntry.Direction.RX }
        assertEquals(LogStatus.OK, rx.status)
        assertNotNull(rx.durationMs)
    }

    @Test
    fun marksNoDataStatusForUnsupportedPid() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "ATSH 7E0" to "OK",
                "222180" to "NO DATA",
            ),
        )
        val events = mutableListOf<LogEvent>()
        val client = Elm327Client(transport, onLog = { events += it })

        client.probeRequest("222180")

        val rx = events.first { it.direction == LogEntry.Direction.RX && it.text == "NO DATA" }
        assertEquals(LogStatus.NO_DATA, rx.status)
    }

    @Test
    fun logsCommandErrorAsErrorEvent() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATH1" to "OK",
                "ATSH 7E0" to "OK",
                "010C" to "?",
            ),
        )
        val events = mutableListOf<LogEvent>()
        val client = Elm327Client(transport, onLog = { events += it })

        client.queryMode01(0x0C)

        val error = events.first { it.direction == LogEntry.Direction.ERROR }
        assertTrue(error.text.startsWith("010C"))
        assertEquals(LogStatus.ERROR, error.status)
    }

    @Test
    fun logsAtCommandDescriptions() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATZ" to "ELM327 v1.5",
                "ATH1" to "OK",
                "ATSH 7E0" to "OK",
                "ATI" to "ELM327 v1.5",
                "ATDP" to "AUTO, ISO 15765-4 (CAN 11/500)",
                "ATDPN" to "A6",
                "ATRV" to "12.6V",
            ),
        )
        val events = mutableListOf<LogEvent>()
        val client = Elm327Client(transport, onLog = { events += it })

        client.initialize()

        val atz = events.first { it.direction == LogEntry.Direction.TX && it.text == "ATZ" }
        assertEquals(LogEntry.ReadKind.AT, atz.readKind)
        assertEquals("AT: сброс адаптера", atz.description)
        val atrv = events.first { it.direction == LogEntry.Direction.TX && it.text == "ATRV" }
        assertEquals("AT: напряжение питания", atrv.description)
    }
}
