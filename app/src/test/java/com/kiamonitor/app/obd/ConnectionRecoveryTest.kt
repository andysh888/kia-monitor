package com.kiamonitor.app.obd

import android.bluetooth.BluetoothDevice
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue

class ConnectionRecoveryTest {
    private class Replay(
        val handler: Replay.(String) -> TransportResult,
    ) : ObdTransport {
        val commands = mutableListOf<String>()
        var late = ""
        override var handedOff = false
        override var readFailure: Throwable? = null

        override val isConnected = true
        override suspend fun connect(device: BluetoothDevice) = Result.success(Unit)
        override suspend fun disconnect() = Unit
        override fun hasPendingInput() = late.isNotEmpty()
        override fun pendingPreview() = late
        override fun consumePendingPrompt(): String? {
            if ('>' !in late) return null
            val response = late.substringBefore('>') + ">"
            late = late.substringAfter('>')
            return response
        }

        override suspend fun requestResult(command: String, timeoutMs: Long): TransportResult {
            commands += command
            return handler(command)
        }
    }

    @Test
    fun searchingWithoutImmediatePromptGetsExtraTimeBeforeHeaderSelection() = runBlocking {
        val transport = Replay {
            if (it == "ATCAF1") late = "SEARCHING...\r"
            TransportResult.Prompt("OK")
        }
        val sender = launch {
            delay(550L)
            transport.late += ">"
        }
        val client = Elm327Client(transport)
        client.initialize()
        sender.join()
        assertFalse(client.isChannelLost())
        assertTrue("ATSH 7E0" in transport.commands)
    }

    @Test
    fun intentionalHandoffDuringPidDoesNotTriggerFailedReconnect() = runBlocking {
        val transport = Replay {
            if (it == "010D") {
                handedOff = true
                TransportResult.Eof("")
            } else TransportResult.Prompt("OK")
        }
        var lost = 0
        val client = Elm327Client(transport, onTransportLost = { lost++ })
        assertNull(client.queryMode01(0x0D))
        assertNull(client.queryMode01(0x05))
        assertEquals(0, lost)
        assertFalse(client.metrics.summary().contains("LOST_PROMPT"))
        assertEquals("010D", transport.commands.last())
    }

    @Test
    fun readerExceptionBeforeNextTxPreservesCause() = runBlocking {
        val transport = Replay { TransportResult.Prompt("OK") }
        val client = Elm327Client(transport)
        transport.readFailure = IOException("read ret: -1")
        assertNull(client.queryMode01(0x0D))
        assertTrue(client.channelLossReason.orEmpty().contains("IOException: read ret: -1"))
        assertTrue(transport.commands.isEmpty())
    }

    @Test
    fun splitLateFramesAreConsumedOnlyThroughTheFirstPromptAndNeverAcrossEof() {
        val queue = LinkedBlockingQueue<Int>()
        val late = "7E906410098188013\r"
        queue.addAll(late.map { it.code })
        assertNull(queue.consumeElmPrompt())
        queue.addAll(">7E9".map { it.code })
        assertEquals("$late>", queue.consumeElmPrompt())
        assertNull(queue.consumeElmPrompt())
        queue.addAll(listOf(-1, '>'.code))
        assertNull(queue.consumeElmPrompt())
        assertEquals(5, queue.size)
    }

    @Test
    fun firstRoadTimeoutCountsOnceAndNoFallbackIsSentWithoutPrompt() = runBlocking {
        val tracker = MultiPidTracker()
        var stored: String? = null
        tracker.attach("A", null) { stored = it }
        val transport = Replay {
            when (it) {
                "22ED02ED01" -> TransportResult.Timeout("")
                "22ED02" -> TransportResult.Prompt("7E80562ED020000")
                "22ED01" -> TransportResult.Prompt("7E80562ED010000")
                else -> TransportResult.Prompt("OK")
            }
        }
        val client = Elm327Client(transport, multi = tracker)
        val requests = listOf(0xED02, 0xED01).map { ObdRequest(0x22, it, ObdEcu.ECM) }
        repeat(2) { client.queryMulti(requests) }
        assertFalse("22ED02ED01" in transport.commands)
        client.queryMulti(requests)
        assertTrue(client.isChannelLost())
        assertEquals("22ED02ED01", transport.commands.last())
        assertTrue(client.finishSession().contains("HOST_TIMEOUT=1"))
        tracker.attach("A", stored) { stored = it }
        repeat(2) {
            assertEquals(2, tracker.chunks(0x22, requests, 5).size)
            tracker.onSingleBlock(0x22)
        }
        assertEquals(1, tracker.chunks(0x22, requests, 5).size)
        tracker.record(0x22, false, AtstError.COMMAND_ERROR)
        assertTrue(tracker.canAttempt(0x22))
        tracker.record(0x22, false, AtstError.COMMAND_ERROR)
        assertFalse(tracker.canAttempt(0x22))
    }

    @Test
    fun roadReconnectAcceptsZeroSpeedOnlyAfterCleanReplyAndRereadsProtocol() = runBlocking {
        for (first in listOf(
            "7E906410098188013",
            "7E8064100983BA013\r7E906410098188013\r7E90341056A",
            "7E8064100983BA013",
            "7E906410098188013\r7E8064100983BA013",
        )) {
            var probes = 0
            val transport = Replay {
                val reply = when (it) {
                    "ATSH 7E0" -> "OK\rSEARCHING..."
                    "010D" -> if (++probes == 1) {
                        late = "7E9037F2211\r>"
                        first
                    } else "7E803410D00"
                    "ATDPN" -> if (probes == 0) "A0" else "A6"
                    else -> "OK"
                }
                TransportResult.Prompt(reply)
            }
            val client = Elm327Client(transport)
            val info = client.verifyEcm(client.initialize())
            assertEquals("6", info.protocolNumber)
            assertEquals(listOf("010D", "010D", "ATDPN"), transport.commands.takeLast(3))
            assertFalse(client.metrics.summary().contains("010D"))
            assertFalse(client.isChannelLost())
        }
    }

    @Test
    fun noRetryAfterMissingPromptEofOrUnterminatedLateInput() = runBlocking {
        for (loss in listOf(
            TransportResult.Timeout("7E803410D00"),
            TransportResult.Eof(""),
            TransportResult.Prompt("7E8064100983BA013"),
        )) {
            val transport = Replay {
                if (loss is TransportResult.Prompt) late = "7E9101E61A0FFFF0000"
                loss
            }
            val client = Elm327Client(transport)
            assertTrue(runCatching { client.verifyEcm(AdapterInfo()) }.isFailure)
            assertNull(client.queryMode01(0x0D))
            assertEquals(listOf("010D"), transport.commands)
        }
    }

    @Test
    fun wrongEcuPidLengthOrNrcNeverPublishesReady() = runBlocking {
        for (raw in listOf("7E903410D00", "7E80341056A", "7E804410D0000", "7E9037F2211", "7E81011410D00")) {
            val transport = Replay { TransportResult.Prompt(raw) }
            val client = Elm327Client(transport)
            assertTrue(runCatching { client.verifyEcm(AdapterInfo()) }.isFailure)
            assertEquals(listOf("010D", "010D"), transport.commands)
            assertTrue(client.channelLossReason.orEmpty().contains("010D"))
        }
    }

    @Test
    fun mixedTcmResponsesCannotConfirmReturnToEcm() = runBlocking {
        for (mixed in listOf("OK\r7E8037F2111", "7E9101E61A0FFFF0000\rOK")) {
            val transport = Replay {
                TransportResult.Prompt(
                    when (it) {
                        "2201A0" -> "7E906410098188013"
                        "21A0" -> "7E9037F2211"
                        "ATSH 7E0" -> mixed
                        else -> "OK"
                    },
                )
            }
            val client = Elm327Client(transport)
            for (candidate in Mode22Registry.tcmCandidates) {
                assertFalse(client.readMode22(candidate, probe = true).getOrThrow().supported)
            }
            assertNull(client.queryMode01(0x0D))
            assertEquals("ATSH 7E0", transport.commands.last())
            assertTrue(client.isChannelLost())
        }
    }

    @Test
    fun contaminatedGroupDoesNotPoisonSavedCapabilityAndManualResetRestartsWarmup() = runBlocking {
        val tracker = MultiPidTracker()
        var stored: String? = null
        tracker.attach("A", null) { stored = it }
        repeat(2) { tracker.record(0x22, false, AtstError.COMMAND_ERROR) }
        repeat(2) { tracker.onSingleBlock(0x22) }
        val transport = Replay {
            TransportResult.Prompt(
                when (it) {
                    "22E0F1ED01" -> "7E906410098188013\r7E8064100983BA013"
                    "22E0F1" -> "7E9024300\r7E8024300"
                    "22ED01" -> "7E9024700\r7E8024700"
                    else -> "OK"
                },
            )
        }
        val client = Elm327Client(transport, multi = tracker)
        val group = listOf(0xE0F1, 0xED01).map { ObdRequest(0x22, it, ObdEcu.ECM) }
        assertTrue(client.queryMulti(group).all { it.data == null })
        assertTrue("22E0F1ED01" in transport.commands)
        assertTrue(tracker.canAttempt(0x22))
        tracker.record(0x22, false, AtstError.COMMAND_ERROR)
        assertFalse(tracker.canAttempt(0x22))
        client.resetMulti()
        assertEquals(MultiPidStatus(), MultiPidTracker().attach("A", stored) {})
        assertEquals(2, tracker.chunks(0x22, group, 5).size)
        repeat(2) { tracker.onSingleBlock(0x22) }
        assertEquals(listOf(2, 1, 1), tracker.chunks(0x22, group + group, 5).map { it.size })
    }

    @Test
    fun shortConnectionsKeepAttemptNumberAndReasonUntilStable() {
        var clock = 0L
        val attempts = ConnectionAttempts { clock }
        for (number in 1..4) {
            assertEquals(number, attempts.begin())
            attempts.ready()
            clock += 400
            val failure = attempts.failed("ATSH 7E0")
            assertEquals(number, failure.attempt)
            val visible = failure.copy(retrySeconds = 2).description
            assertTrue(visible.contains("ATSH 7E0"))
            assertTrue(visible.contains("№${number + 1}"))
        }
        assertEquals(5, attempts.begin())
        attempts.ready()
        clock += 12_000
        assertEquals(1, attempts.failed("Таймаут").attempt)
        attempts.reset()
        assertEquals(1, attempts.begin())
    }
}
