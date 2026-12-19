package com.kiamonitor.app.obd

import android.bluetooth.BluetoothDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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

    private class ResultTransport(
        private val handler: (String) -> TransportResult,
    ) : ObdTransport {
        var pending = false
        override fun hasPendingInput(): Boolean = pending

        val commands = mutableListOf<String>()

        override var isConnected: Boolean = true

        override suspend fun connect(device: BluetoothDevice): Result<Unit> =
            Result.success(Unit)

        override suspend fun requestResult(command: String, timeoutMs: Long): TransportResult {
            commands += command
            return handler(command)
        }

        override suspend fun disconnect() {
            isConnected = false
        }
    }

    private fun okForAt(command: String): TransportResult =
        if (command.startsWith("AT") || command == "ATZ") {
            TransportResult.Prompt("OK")
        } else {
            TransportResult.Prompt("")
        }

    @Test
    fun initializesAdapterInfo() = runBlocking {
        val transport = FakeTransport(
            mapOf(
                "ATST 32" to "OK",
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
                "ATST 32" to "OK",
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

    @Test
    fun readMode22RejectsWrongEcu() = runBlocking {
        val transport = ResultTransport { command ->
            when (command) {
                "22ED03" -> TransportResult.Prompt("7E9 05 62 ED 03 00 00")
                else -> okForAt(command)
            }
        }
        val client = Elm327Client(transport)

        val result = client.readMode22(Mode22Registry.dpfEgt).getOrNull()

        assertNotNull(result)
        assertFalse(result!!.supported)
        assertTrue(result.values.isEmpty())
    }

    @Test
    fun readMode22RejectsTruncatedCriticalFrame() = runBlocking {
        val transport = ResultTransport { command ->
            when (command) {
                "22ED03" -> TransportResult.Prompt("7E8 05 62 ED 03 00 00")
                else -> okForAt(command)
            }
        }
        val client = Elm327Client(transport)

        val result = client.readMode22(Mode22Registry.dpfEgt).getOrNull()

        assertNotNull(result)
        assertFalse(result!!.supported)
        assertTrue(result.values.isEmpty())
    }

    @Test
    fun initializeRequiresExplicitOkForAtst() = runBlocking {
        val adaptive = AdaptiveAtstController(multiEnabled = { false })
        val transport = ResultTransport { command ->
            if (command == "ATST 32") {
                TransportResult.Prompt("?")
            } else if (command.startsWith("AT")) {
                TransportResult.Prompt("OK")
            } else {
                TransportResult.Prompt("")
            }
        }
        val client = Elm327Client(transport, adaptiveAtst = adaptive)

        client.initialize()

        assertTrue(transport.commands.contains("ATST 32"))
        assertEquals(AtstState.SUSPENDED, adaptive.status.value.state)
        assertNull(adaptive.status.value.appliedMs)
        assertNull(adaptive.status.value.confirmedMs)
    }

    @Test
    fun missingPromptBlocksFurtherCommands() = runBlocking {
        var lost = 0
        val transport = ResultTransport { command ->
            when {
                command == "010D" -> TransportResult.Timeout("7E8 03 41")
                command.startsWith("AT") -> TransportResult.Prompt("OK")
                else -> TransportResult.Prompt("")
            }
        }
        val client = Elm327Client(transport, onTransportLost = { lost++ })

        client.initialize()
        assertNull(client.queryMode01(0x0D))
        assertNull(client.queryMode01(0x0D))

        assertEquals(1, transport.commands.count { it == "010D" })
        assertEquals(1, lost)
    }

    @Test
    fun disablesMulti22AfterThreeFailuresWithoutTouchingMode01() = runBlocking {
        val transport = ResultTransport { command ->
            when (command) {
                "ATH1", "ATSH 7E0", "ATST 32" -> TransportResult.Prompt("OK")
                "22ED02ED01" -> TransportResult.Prompt("?")
                "22ED02" -> TransportResult.Prompt("7E8 05 62 ED 02 00 00")
                "22ED01" -> TransportResult.Prompt("7E8 05 62 ED 01 00 00")
                else -> okForAt(command)
            }
        }
        val client = Elm327Client(transport)
        val requests = listOf(
            ObdRequest(0x22, 0xED02, ObdEcu.ECM),
            ObdRequest(0x22, 0xED01, ObdEcu.ECM),
        )

        repeat(3) { client.queryMulti(requests) }
        transport.commands.clear()
        client.queryMulti(requests)

        assertFalse(MultiPidState.canAttempt(0x22))
        assertTrue(MultiPidState.canAttempt(0x01))
        assertTrue(transport.commands.contains("22ED02"))
        assertTrue(transport.commands.contains("22ED01"))
        assertFalse(transport.commands.contains("22ED02ED01"))
    }

    @Test
    fun fixedAtstRequiresOnlyOkWithOptionalEchoAndNeverStepsDown() = runBlocking {
        for (reply in listOf("OK", "ATST32\rOK", "NOT OK", "OK\r43", "", "ATST 28\rOK", "OK\rSEARCHING...")) {
            val transport = ResultTransport {
                when (it) {
                    "ATST 32" -> TransportResult.Prompt(reply)
                    "010D" -> TransportResult.Prompt("7E8 03 41 0D 12")
                    else -> okForAt(it)
                }
            }
            val controller = AdaptiveAtstController(enabled = false, multiEnabled = { false })
            val client = Elm327Client(transport, adaptiveAtst = controller)
            val info = client.initialize()
            val valid = reply == "OK" || reply == "ATST32\rOK"
            assertEquals(!valid, client.isChannelLost())
            assertEquals(if (valid) 200 else null, info.atstMs)
            repeat(70) { client.queryMode01(0x0D) }
            assertEquals(if (valid) 70 else 0, transport.commands.count { it == "010D" })
            assertEquals(listOf("ATST 32"), transport.commands.filter { it.startsWith("ATST") })
        }
    }

    @Test
    fun classifiesRoadFramesByServiceEcuAndPid() = runBlocking {
        val responses = ArrayDeque(
            listOf(
                "7E8024300\r7E9024300\r7E8024700\r7E9024700",
                "7E9024700\r7E8024700",
                "7E90562ED030000",
                "7E80562ED947F00",
                "7E8037F2211",
                "7E8104362ED03FFE7FF",
            ),
        )
        val transport = ResultTransport {
            if (it.startsWith("AT")) okForAt(it) else TransportResult.Prompt(responses.removeFirst())
        }
        val client = Elm327Client(transport)
        val tcm = ObdRequest(0x21, 0xA0, ObdEcu.TCM)
        assertNull(client.queryMulti(listOf(tcm)).single().data)
        repeat(5) { assertFalse(client.readMode22(Mode22Registry.dpfEgt).getOrThrow().supported) }
        val summary = client.metrics.summary()
        assertEquals(2, Regex("UNEXPECTED_SERVICE=1").findAll(summary).count())
        for (reason in listOf("UNEXPECTED_ECU", "UNEXPECTED_PID", "NRC", "INCOMPLETE_ISOTP")) {
            assertTrue(summary, summary.contains("$reason=1"))
        }
        assertFalse(Elm327Client(transport).metrics.summary().contains("ED03"))
    }

    @Test
    fun criticalTcmRetryAndFallbackRequireSuccessfulRestore() = runBlocking {
        val request = ObdRequest(0x21, 0xA0, ObdEcu.TCM)
        for (path in listOf("direct", "singleton", "fallback", "rejected")) {
            val controller = AdaptiveAtstController(enabled = true, multiEnabled = { false })
            var initial = true
            val transport = ResultTransport {
                when (it) {
                    "ATST 32" -> TransportResult.Prompt(if (!initial && path == "rejected") "NOT OK" else "OK")
                    "21A0" -> TransportResult.Prompt("7E9024300\r7E9024700")
                    "21A0A1" -> TransportResult.Prompt("7E90361A101")
                    else -> okForAt(it)
                }
            }
            val client = Elm327Client(transport, adaptiveAtst = controller)
            client.initialize()
            initial = false
            repeat(AdaptiveAtstConfig.BASELINE_SUCCESS) {
                controller.onTransaction(AtstTransaction("22:ED94", AtstTransactionKind.OTHER, true))
            }
            if (path == "fallback") {
                controller.onAtstCommandResult(controller.takePendingStep()!!, true)
                val coverage = listOf(
                    AtstTransaction("22:ED03", AtstTransactionKind.ED03, true),
                    AtstTransaction("22:E0F1", AtstTransactionKind.EOF1, true),
                    AtstTransaction("01:000D", AtstTransactionKind.MODE01_SHORT, true),
                    AtstTransaction("22:ED94", AtstTransactionKind.OTHER, true),
                )
                repeat(AdaptiveAtstConfig.TRIAL_SUCCESS) {
                    controller.onTransaction(coverage[it % coverage.size])
                }
            }
            when (path) {
                "direct" -> client.readMode22(Mode22Registry.tcmCandidates.last())
                "fallback" -> client.queryMulti(listOf(request, request.copy(pid = 0xA1)))
                else -> client.queryMulti(listOf(request))
            }
            val commands = transport.commands
            if (path == "fallback") {
                assertEquals(2, commands.count { it == "21A0A1" })
            }
            val first = commands.indexOf("21A0")
            assertEquals("ATST 32", commands[first + 1])
            assertEquals(if (path == "rejected") 1 else 2, commands.count { it == "21A0" })
            assertEquals(path == "rejected", client.isChannelLost())
        }
    }

    @Test
    fun eofAndTimeoutNeverAcceptEvenCompletePayloadWithoutPrompt() = runBlocking {
        val raw = "7E8 03 41 0D 12"
        for (loss in listOf(TransportResult.Timeout(raw), TransportResult.Eof(raw), TransportResult.Timeout(""))) {
            val transport = ResultTransport { if (it == "010D") loss else okForAt(it) }
            val client = Elm327Client(transport)
            client.initialize()
            assertNull(client.queryMode01(0x0D))
            assertNull(client.queryMode01(0x0D))
            assertTrue(client.sendRaw("ATST 32").isFailure)
            assertEquals(1, transport.commands.count { it == "010D" })
            assertEquals("010D", transport.commands.last())
            assertTrue(client.metrics.summary().contains("total=1 valid=0 err=1"))
        }
    }

    @Test
    fun connectsAndReadsFirstPidWithRoadSearchingStatusDuringHeaderSetup() = runBlocking {
        for (reply in listOf(
            "OKSEARCHING...", "SEARCHING...OK", "OK\rSEARCHING...", "SEARCHING...\rOK",
            "ATSH 7E0\rOK\rSEARCHING...\r",
        )) {
            val transport = ResultTransport {
                when (it) {
                    "ATSH 7E0" -> TransportResult.Prompt(reply)
                    "ATI" -> TransportResult.Prompt("ELM327 v1.5")
                    "010D" -> TransportResult.Prompt("7E803410D12")
                    else -> okForAt(it)
                }
            }
            val controller = AdaptiveAtstController(enabled = false, multiEnabled = { false })
            val client = Elm327Client(transport, adaptiveAtst = controller)
            val info = client.initialize()
            assertFalse(reply, client.isChannelLost())
            assertEquals("ELM327 v1.5", info.firmware)
            assertEquals(200, info.atstMs)
            assertArrayEquals(byteArrayOf(0x12), client.queryMode01(0x0D))
        }
    }

    @Test
    fun rejectsMixedHeaderAcknowledgementsBeforeAnyPid() = runBlocking {
        for (reply in listOf(
            "7E906410098188013\rOK", "7E9101E61A0FFFF0000OK", "NOT OK", "ATSH7E0\rOK", "",
            "SEARCHING...", "OK\rSEARCHING...\r7E8024300", "SEARCHING...NOT OK", "O\rK",
        )) {
            val transport = ResultTransport {
                if (it == "ATSH 7E1") TransportResult.Prompt(reply) else okForAt(it)
            }
            val client = Elm327Client(transport)
            client.initialize()
            assertTrue(client.readMode22(Mode22Registry.tcm, probe = true).isFailure)
            assertTrue(client.isChannelLost())
            assertNull(client.queryMode01(0x0D))
            assertEquals("ATSH 7E1", transport.commands.last())
        }
        val setup = ResultTransport {
            if (it == "ATSH 7E0") TransportResult.Prompt("OK\r7E9024300") else okForAt(it)
        }
        val client = Elm327Client(setup)
        client.initialize()
        assertTrue(client.channelLossReason.orEmpty().contains("ATSH 7E0"))
        assertEquals("ATSH 7E0", setup.commands.last())
    }

    @Test
    fun rejectsLateTcmProbeAndTruncatedPayloadThenAcceptsCompleteResponse() = runBlocking {
        val replies = ArrayDeque(
            listOf(
                "7E9037F2211",
                "7E90361A000",
                "7E9101E61A0FFFF0000\r7E921149022343411FC\r7E9220CF85E056A0A98\r7E923C32C080404FFC0\r7E924C0FF00AAAAAAAA",
            ),
        )
        val transport = ResultTransport {
            when (it) {
                "ATSH 7E1" -> TransportResult.Prompt("ATSH7E1\rOK")
                "21A0" -> TransportResult.Prompt(replies.removeFirst())
                else -> okForAt(it)
            }
        }
        val client = Elm327Client(transport)
        val legacy = Mode22Registry.tcmCandidates.last()
        repeat(2) { assertFalse(client.readMode22(legacy, probe = true).getOrThrow().supported) }
        assertTrue(client.readMode22(legacy, probe = true).getOrThrow().supported)
    }

    @Test
    fun unexpectedInputBeforeTxDoesNotCreateAnRttSample() = runBlocking {
        val transport = ResultTransport(::okForAt)
        val client = Elm327Client(transport)
        client.initialize()
        transport.pending = true
        assertNull(client.queryMode01(0x0D))
        assertTrue(client.isChannelLost())
        assertFalse("010D" in transport.commands)
        assertFalse("010D" in client.metrics.summary())
    }

    @Test
    fun finalSummaryWaitsForTimeoutAccounting() = runBlocking {
        lateinit var summary: Deferred<String>
        lateinit var client: Elm327Client
        val transport = ResultTransport {
            if (it == "010D") TransportResult.Timeout("") else okForAt(it)
        }
        client = Elm327Client(
            transport,
            onTransportLost = {
                summary = async(start = CoroutineStart.UNDISPATCHED) { client.finishSession() }
            },
        )
        client.queryMode01(0x0D)
        assertTrue(summary.await().contains("HOST_TIMEOUT=1"))
    }

    @Test
    fun validRoadEd03WithTwoAdditionalFramesRemainsUsable() = runBlocking {
        val ed03 = listOf(
            "7E8104362ED03FFE7FF", "7E821E0000100010700", "7E82200000010000100",
            "7E82300000000190000", "7E82400000000000000", "7E825000000FFFF0012",
            "7E8260B00000A010084", "7E827000391710A0491", "7E828F5001700010000",
            "7E829000000FFFF5555", "7E8024300", "7E9024300",
        ).joinToString("\r")
        val transport = ResultTransport {
            if (it == "22ED03") TransportResult.Prompt(ed03) else okForAt(it)
        }
        val client = Elm327Client(transport)
        val request = ObdRequest(0x22, 0xED03, ObdEcu.ECM)
        assertEquals(64, client.queryMulti(listOf(request)).single().data?.size)
        val summary = client.metrics.summary()
        assertTrue(summary, summary.contains("valid=1 err=0"))
        assertTrue(summary, summary.contains("EXTRA_FRAMES=2"))
    }

    @Test
    fun cancellationIsNotSwallowed() = runBlocking {
        val transport = ResultTransport { command ->
            when {
                command == "010D" -> throw CancellationException("cancel")
                command.startsWith("AT") -> TransportResult.Prompt("OK")
                else -> TransportResult.Prompt("")
            }
        }
        val client = Elm327Client(transport)
        client.initialize()

        var cancelled = false
        try {
            client.queryMode01(0x0D)
        } catch (_: CancellationException) {
            cancelled = true
        }

        assertTrue(cancelled)
    }
}
