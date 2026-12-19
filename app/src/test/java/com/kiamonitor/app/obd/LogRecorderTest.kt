package com.kiamonitor.app.obd

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LogRecorderTest {

    private lateinit var directory: File

    @Before
    fun setUp() {
        directory = Files.createTempDirectory("kia-log").toFile()
    }

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun writesSessionHeaderAndEntries() = runBlocking {
        val recorder = LogRecorder(directory)

        val id = recorder.startSession(NOW, "0.9.1", listOf("# poll net=500ms")).getOrThrow()
        recorder.append(entry(LogEntry.Direction.TX, "ATZ"))
        recorder.append(entry(LogEntry.Direction.RX, "ELM327 v1.5"))
        recorder.stopSession()

        val text = File(directory, "$id-p01.txt").readText()
        assertTrue(text.startsWith("# kia-log v1 | KIA Monitor 0.9.1"))
        assertTrue(text.contains("# session $id"))
        assertTrue(text.contains("# poll net=500ms"))
        assertTrue(text.contains(">ATZ"))
        assertTrue(text.contains("ELM327 v1.5"))
    }

    @Test
    fun rotatesPartWhenSizeLimitReached() = runBlocking {
        val recorder = LogRecorder(directory, maxPartBytes = 150)

        val id = recorder.startSession(NOW, "0.9.1", emptyList()).getOrThrow()
        repeat(6) { recorder.append(entry(LogEntry.Direction.TX, "010C")) }
        recorder.stopSession()

        val session = recorder.sessions().first()
        assertTrue(session.partCount >= 2)
        val continued = File(directory, "$id-p02.txt").readText()
        assertTrue(continued.startsWith("# continued $id p02"))
    }

    @Test
    fun keepsOnlyTenNewestSessions() = runBlocking {
        val recorder = LogRecorder(directory)
        val ids = mutableListOf<String>()

        repeat(12) { index ->
            val id = recorder.startSession(NOW + index * 1_000L, "0.9.1", emptyList()).getOrThrow()
            recorder.append(entry(LogEntry.Direction.TX, "ATI"))
            recorder.stopSession()
            ids += id
        }

        val sessions = recorder.sessions()
        assertEquals(10, sessions.size)
        val keptIds = sessions.map { it.id }.toSet()
        assertFalse(ids[0] in keptIds)
        assertFalse(ids[1] in keptIds)
        assertTrue(ids.last() in keptIds)
        assertEquals(sessions.sortedByDescending { it.startTs }, sessions)
    }

    @Test
    fun combinesPartsInOrder() = runBlocking {
        val recorder = LogRecorder(directory, maxPartBytes = 150)

        val id = recorder.startSession(NOW, "0.9.1", emptyList()).getOrThrow()
        repeat(6) { recorder.append(entry(LogEntry.Direction.TX, "ATZ")) }
        recorder.stopSession()

        val session = recorder.sessions().first { it.id == id }
        val combined = recorder.combine(session).getOrThrow()
        val text = combined.readText()

        assertEquals("share", combined.parentFile?.name)
        assertTrue(text.startsWith("# kia-log v1"))
        assertTrue(text.contains("# continued $id p02"))
        assertTrue(text.contains(">ATZ"))
    }

    @Test
    fun exportsBufferToShareDirectory() {
        val recorder = LogRecorder(directory)

        val file = recorder.exportBuffer("# kia-log v1\n[13:20:40.267] >ATZ\n").getOrThrow()

        assertEquals("share", file.parentFile?.name)
        assertEquals("# kia-log v1\n[13:20:40.267] >ATZ\n", file.readText())
    }

    private fun entry(direction: LogEntry.Direction, text: String): LogEntry =
        LogEntry(timestamp = NOW + 267L, direction = direction, text = text)

    private companion object {
        const val NOW = 1_766_000_000_000L
    }
}
