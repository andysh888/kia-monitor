/*
 * Единый формат комбинированного журнала OBD-обмена: текстовый вид для чтения глазами
 * и CSV для автоматического разбора. Форматирование не зависит от Android и тестируется
 * на JVM; зона времени передаётся параметром.
 */
package com.kiamonitor.app.obd

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

object CombinedLogFormatter {

    const val FORMAT_HEADER = "kia-log v1"

    private val timeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss.SSS", Locale.US)
    private val dateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val sessionFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)

    /** Форматирует запись в одну или несколько строк TXT-вида. */
    fun formatEntry(entry: LogEntry, zone: ZoneId = ZoneId.systemDefault()): String =
        when (entry.direction) {
            LogEntry.Direction.TX -> "[${time(entry.timestamp, zone)}] >${entry.text}"
            LogEntry.Direction.PAUSE -> {
                val duration = entry.durationMs ?: 0L
                "[${time(entry.timestamp, zone)}] :PAUSE ${duration}ms (${entry.text})"
            }

            LogEntry.Direction.INFO -> "[${time(entry.timestamp, zone)}] :INFO ${entry.text}"
            LogEntry.Direction.ERROR -> "[${time(entry.timestamp, zone)}] !${entry.text}"
            LogEntry.Direction.RX -> formatResponse(entry)
        }

    /** Собирает полный TXT-лог: строки заголовка, затем все записи по порядку. */
    fun formatSession(
        entries: List<LogEntry>,
        header: List<String>,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String = buildString {
        header.forEach { appendLine(it) }
        entries.forEach { appendLine(formatEntry(it, zone)) }
    }

    fun csvHeader(): String = CSV_COLUMNS.joinToString(",")

    /** Форматирует запись в строку CSV: переводы строк заменяются на '|', литеральный '|' экранируется. */
    fun csvRow(entry: LogEntry, zone: ZoneId = ZoneId.systemDefault()): String = listOf(
        time(entry.timestamp, zone),
        entry.timestamp.toString(),
        entry.elapsedMs.toString(),
        entry.direction.name,
        entry.durationMs?.toString().orEmpty(),
        entry.status?.wire.orEmpty(),
        entry.service?.let { "%02X".format(it) }.orEmpty(),
        pidList(entry),
        entry.ecu,
        entry.readKind?.wire.orEmpty(),
        entry.mode?.name.orEmpty(),
        entry.description,
        csvRaw(entry.text),
    ).joinToString(",") { csvField(it) }

    fun time(timestamp: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        timeFormatter.format(Instant.ofEpochMilli(timestamp).atZone(zone))

    fun formatDateTime(timestamp: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        dateTimeFormatter.format(Instant.ofEpochMilli(timestamp).atZone(zone))

    /** Идентификатор сессии вида 20261211-132040. */
    fun sessionStamp(timestamp: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        sessionFormatter.format(Instant.ofEpochMilli(timestamp).atZone(zone))

    private fun formatResponse(entry: LogEntry): String {
        val raw = entry.text.replace("\r\n", "\n").replace('\r', '\n').ifBlank { "—" }
        val meta = meta(entry)
        val lines = raw.split('\n')
        return when {
            meta == null -> raw
            lines.size == 1 -> "$raw ($meta)"
            else -> lines.joinToString("\n") + "\n  ($meta)"
        }
    }

    private fun meta(entry: LogEntry): String? {
        val parts = buildList {
            entry.durationMs?.let { add("${it}ms") }
            if (entry.description.isNotBlank()) add(entry.description)
            entry.status?.let { add(it.wire) }
        }
        return parts.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private fun pidList(entry: LogEntry): String = entry.pids.joinToString(" ") { pid ->
        if (entry.service == 0x22) "%04X".format(pid) else "%02X".format(pid)
    }

    private fun csvRaw(text: String): String = text
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .replace("|", "\\|")
        .replace("\n", "|")

    private fun csvField(value: String): String = "\"${value.replace("\"", "\"\"")}\""

    private val CSV_COLUMNS = listOf(
        "time",
        "epoch_ms",
        "elapsed_ms",
        "kind",
        "duration_ms",
        "status",
        "service",
        "pids",
        "ecu",
        "read_kind",
        "mode",
        "description",
        "raw",
    )
}
