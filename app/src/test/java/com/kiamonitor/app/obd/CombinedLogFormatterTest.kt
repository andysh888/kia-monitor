package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class CombinedLogFormatterTest {

    private val zone = ZoneId.of("UTC")

    @Test
    fun formatsTransmitLineWithStartTime() {
        val entry = LogEntry(timestamp(13, 20, 40, 267), LogEntry.Direction.TX, "ATZ")

        assertEquals(
            "[13:20:40.267] >ATZ",
            CombinedLogFormatter.formatEntry(entry, zone),
        )
    }

    @Test
    fun formatsSingleLineResponseWithMeta() {
        val entry = LogEntry(
            timestamp = timestamp(13, 20, 40, 530),
            direction = LogEntry.Direction.RX,
            text = "ELM327 v1.5",
            durationMs = 263,
            description = "AT: сброс адаптера",
            status = LogStatus.OK,
        )

        assertEquals(
            "ELM327 v1.5 (263ms, AT: сброс адаптера, ok)",
            CombinedLogFormatter.formatEntry(entry, zone),
        )
    }

    @Test
    fun formatsMultilineResponseWithIndentedMeta() {
        val entry = LogEntry(
            timestamp = timestamp(13, 20, 41, 197),
            direction = LogEntry.Direction.RX,
            text = "7E8100B62ED9417001A\n7E821AF69292E035555",
            durationMs = 166,
            description = "чтение PID ED94, Mode 22, ECM",
            status = LogStatus.OK,
        )

        assertEquals(
            "7E8100B62ED9417001A\n7E821AF69292E035555\n" +
                "  (166ms, чтение PID ED94, Mode 22, ECM, ok)",
            CombinedLogFormatter.formatEntry(entry, zone),
        )
    }

    @Test
    fun formatsPauseWithMode() {
        val entry = LogEntry(
            timestamp = timestamp(13, 20, 40, 531),
            direction = LogEntry.Direction.PAUSE,
            text = PollMode.NORMAL_NETWORK.name,
            durationMs = 500,
        )

        assertEquals(
            "[13:20:40.531] :PAUSE 500ms (NORMAL_NETWORK)",
            CombinedLogFormatter.formatEntry(entry, zone),
        )
    }

    @Test
    fun formatsInfoAndErrorLines() {
        val info = LogEntry(timestamp(13, 20, 42, 0), LogEntry.Direction.INFO, "mode=NORMAL_BATTERY")
        val error = LogEntry(timestamp(13, 20, 43, 0), LogEntry.Direction.ERROR, "0105: NO DATA", 412)

        assertEquals("[13:20:42.000] :INFO mode=NORMAL_BATTERY", CombinedLogFormatter.formatEntry(info, zone))
        assertEquals("[13:20:43.000] !0105: NO DATA", CombinedLogFormatter.formatEntry(error, zone))
    }

    @Test
    fun writesCsvHeaderWithAllColumns() {
        assertEquals(
            "time,epoch_ms,elapsed_ms,kind,duration_ms,status,service,pids,ecu," +
                "read_kind,mode,description,raw",
            CombinedLogFormatter.csvHeader(),
        )
    }

    @Test
    fun joinsMultilineRawWithPipeInCsv() {
        val entry = LogEntry(
            timestamp = timestamp(13, 20, 41, 197),
            direction = LogEntry.Direction.RX,
            text = "7E8 01\n7E8 02",
            elapsedMs = 1234,
            durationMs = 166,
            description = "чтение 2 PID: ED94, ED95, Mode 22, ECM",
            status = LogStatus.OK,
            service = 0x22,
            pids = listOf(0xED94, 0xED95),
            ecu = "7E0",
            readKind = LogEntry.ReadKind.MULTI,
            mode = PollMode.REGEN,
        )

        val row = CombinedLogFormatter.csvRow(entry, zone)

        assertTrue(row.contains("\"13:20:41.197\""))
        assertTrue(row.contains("\"1234\""))
        assertTrue(row.contains("\"166\""))
        assertTrue(row.contains("\"RX\""))
        assertTrue(row.contains("\"ok\""))
        assertTrue(row.contains("\"22\""))
        assertTrue(row.contains("\"ED94 ED95\""))
        assertTrue(row.contains("\"7E0\""))
        assertTrue(row.contains("\"multi\""))
        assertTrue(row.contains("\"REGEN\""))
        assertTrue(row.contains("\"7E8 01|7E8 02\""))
    }

    @Test
    fun escapesLiteralPipeAndQuotesInCsv() {
        val entry = LogEntry(
            timestamp = timestamp(13, 20, 41, 0),
            direction = LogEntry.Direction.RX,
            text = "A|B\nC \"D\"",
        )

        val row = CombinedLogFormatter.csvRow(entry, zone)

        assertTrue(row.contains("\"A\\|B|C \"\"D\"\"\""))
    }

    @Test
    fun formatsFullSessionWithHeader() {
        val entries = listOf(
            LogEntry(timestamp(13, 20, 40, 267), LogEntry.Direction.TX, "ATZ"),
            LogEntry(timestamp(13, 20, 40, 530), LogEntry.Direction.RX, "OK"),
        )

        val text = CombinedLogFormatter.formatSession(entries, listOf("# kia-log v1"), zone)

        assertEquals("# kia-log v1\n[13:20:40.267] >ATZ\nOK\n", text)
    }

    private fun timestamp(hour: Int, minute: Int, second: Int, millis: Int): Long =
        ZonedDateTime.of(2026, 12, 11, hour, minute, second, millis * 1_000_000, zone)
            .toInstant()
            .toEpochMilli()
}
