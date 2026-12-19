/*
 * Запись комбинированного журнала OBD-обмена в файлы сессий: буферизованная запись,
 * ротация по размеру, хранение последних сессий, склейка частей и экспорт буфера
 * для действия «Поделиться».
 */
package com.kiamonitor.app.obd

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedWriter
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Сессия записи журнала: идентификатор, время старта и части файла в порядке ротации. */
data class LogSession(
    val id: String,
    val startTs: Long,
    val parts: List<File>,
) {
    val sizeBytes: Long
        get() = parts.sumOf { it.length() }

    val partCount: Int
        get() = parts.size
}

/**
 * Пишет журнал в каталог [directory] отдельными сессиями.
 *
 * Все операции проходят через канал, поэтому порядок записей сохраняется, а диск
 * не трогается в вызывающем потоке. При ошибке ввода-вывода запись останавливается
 * и вызывается [onFailure].
 */
class LogRecorder(
    val directory: File,
    private val maxPartBytes: Long = MAX_PART_BYTES,
    private val onFailure: (String) -> Unit = {},
) {

    private sealed interface Command {
        data class Start(
            val now: Long,
            val version: String,
            val header: List<String>,
            val ack: CompletableDeferred<Result<String>>,
        ) : Command

        data class Stop(val ack: CompletableDeferred<Unit>) : Command

        data class Entry(val entry: LogEntry) : Command

        data class Line(val text: String) : Command
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = Channel<Command>(Channel.UNLIMITED)

    private var writer: BufferedWriter? = null
    private var sessionId: String? = null
    private var partIndex = 0
    private var written = 0L
    private var lastFlushAt = 0L
    private var failed = false

    /** Идентификатор активной сессии записи или null, если запись выключена. */
    @Volatile
    var activeSessionId: String? = null
        private set

    init {
        runCatching { directory.mkdirs() }
        scope.launch { runWriter() }
    }

    /** Добавляет запись журнала в очередь записи. */
    fun append(entry: LogEntry) {
        commands.trySend(Command.Entry(entry))
    }

    /** Добавляет готовую строку журнала (например, обновлённый заголовок адаптера). */
    fun appendComment(text: String) {
        commands.trySend(Command.Line(text))
    }

    /** Начинает новую сессию и возвращает её идентификатор. */
    suspend fun startSession(now: Long, version: String, header: List<String>): Result<String> {
        val ack = CompletableDeferred<Result<String>>()
        commands.send(Command.Start(now, version, header, ack))
        return ack.await()
    }

    /** Дописывает очередь, закрывает файл и завершает сессию. */
    suspend fun stopSession() {
        val ack = CompletableDeferred<Unit>()
        commands.send(Command.Stop(ack))
        ack.await()
    }

    /** Список сохранённых сессий, начиная с самой новой. */
    fun sessions(): List<LogSession> {
        val files = directory.listFiles().orEmpty().filter { PART_FILE.matches(it.name) }
        return files
            .groupBy { it.name.substringBeforeLast("-p") }
            .map { (id, parts) ->
                LogSession(
                    id = id,
                    startTs = startTimestamp(id),
                    parts = parts.sortedBy { partIndex(it.name) },
                )
            }
            .sortedByDescending { it.startTs }
    }

    /** Склеивает все части сессии в один файл в подкаталоге share. */
    fun combine(session: LogSession): Result<File> = runCatching {
        require(session.parts.isNotEmpty()) { "Сессия пуста" }
        val target = shareFile("KIA-Monitor-${session.id.removePrefix(SESSION_PREFIX)}.txt")
        target.bufferedWriter(Charsets.UTF_8).use { output ->
            session.parts.forEach { part ->
                part.bufferedReader(Charsets.UTF_8).use { reader ->
                    reader.copyTo(output)
                }
            }
        }
        pruneShareFiles()
        target
    }

    /** Сохраняет текстовый лог из памяти в файл для «Поделиться». */
    fun exportBuffer(content: String): Result<File> = runCatching {
        val stamp = CombinedLogFormatter.sessionStamp(System.currentTimeMillis())
        val target = shareFile("KIA-Monitor-buffer-$stamp.txt")
        target.writeText(content, Charsets.UTF_8)
        pruneShareFiles()
        target
    }

    private suspend fun runWriter() {
        while (scope.isActive) {
            val command = withTimeoutOrNull(FLUSH_INTERVAL_MS) { commands.receive() }
            if (command != null) {
                handle(command)
                while (true) {
                    val next = commands.tryReceive().getOrNull() ?: break
                    handle(next)
                }
            }
            if (System.currentTimeMillis() - lastFlushAt >= FLUSH_INTERVAL_MS) flush()
        }
    }

    private fun handle(command: Command) {
        when (command) {
            is Command.Start -> command.ack.complete(openSession(command))
            is Command.Stop -> {
                flush()
                closePart()
                sessionId = null
                activeSessionId = null
                command.ack.complete(Unit)
            }

            is Command.Entry -> writeLine(CombinedLogFormatter.formatEntry(command.entry))
            is Command.Line -> writeLine(command.text)
        }
    }

    private fun openSession(command: Command.Start): Result<String> {
        closePart()
        sessionId = null
        failed = false
        return runCatching {
            directory.mkdirs()
            val base = SESSION_PREFIX + CombinedLogFormatter.sessionStamp(command.now)
            var id = base
            var suffix = 1
            while (File(directory, "$id-p01.txt").exists()) {
                suffix++
                id = "$base-$suffix"
            }

            val first = File(directory, "$id-p01.txt")
            val output = first.bufferedWriter(Charsets.UTF_8)
            output.write(
                "# ${CombinedLogFormatter.FORMAT_HEADER} | KIA Monitor ${command.version} | " +
                    "${CombinedLogFormatter.formatDateTime(command.now)}\n",
            )
            output.write("# session $id\n")
            command.header.forEach { output.write(it + "\n") }
            output.flush()

            writer = output
            sessionId = id
            partIndex = 1
            written = first.length()
            lastFlushAt = System.currentTimeMillis()
            activeSessionId = id
            pruneSessions(MAX_SESSIONS)
            id
        }.onFailure { failure(it) }
    }

    private fun writeLine(line: String) {
        if (writer == null) return
        val bytes = (line + "\n").toByteArray(Charsets.UTF_8).size.toLong()
        if (written + bytes > maxPartBytes && written > 0L && !rotate()) return
        runCatching { writer?.write(line + "\n") }.onFailure { failure(it) }
        written += bytes
    }

    private fun rotate(): Boolean {
        val id = sessionId ?: return false
        flush()
        closePart()
        return runCatching {
            val nextIndex = partIndex + 1
            val next = File(directory, "$id-p%02d.txt".format(nextIndex))
            val output = next.bufferedWriter(Charsets.UTF_8)
            output.write("# continued $id p%02d\n".format(nextIndex))
            output.flush()
            writer = output
            partIndex = nextIndex
            written = next.length()
            lastFlushAt = System.currentTimeMillis()
            true
        }.getOrElse {
            failure(it)
            false
        }
    }

    private fun flush() {
        val output = writer ?: return
        runCatching { output.flush() }.onFailure { failure(it) }
        lastFlushAt = System.currentTimeMillis()
    }

    private fun closePart() {
        val output = writer ?: return
        runCatching { output.flush() }
        runCatching { output.close() }
        writer = null
        written = 0L
    }

    private fun failure(cause: Throwable) {
        if (failed) return
        failed = true
        closePart()
        sessionId = null
        activeSessionId = null
        onFailure("Запись лога остановлена: ${cause.message ?: cause.javaClass.simpleName}")
    }

    private fun pruneSessions(keep: Int) {
        val active = sessionId
        val others = sessions().filter { it.id != active }
        others.drop((keep - 1).coerceAtLeast(0)).forEach { session ->
            session.parts.forEach { part -> runCatching { part.delete() } }
        }
    }

    private fun pruneShareFiles() {
        val shareDir = File(directory, SHARE_DIR)
        shareDir.listFiles().orEmpty()
            .sortedByDescending { it.lastModified() }
            .drop(MAX_SHARE_FILES)
            .forEach { runCatching { it.delete() } }
    }

    private fun shareFile(name: String): File {
        val shareDir = File(directory, SHARE_DIR).apply { mkdirs() }
        return File(shareDir, name)
    }

    private fun partIndex(name: String): Int =
        name.substringAfterLast("-p").removeSuffix(".txt").toIntOrNull() ?: 0

    private fun startTimestamp(id: String): Long {
        val stamp = STAMP.find(id)?.value ?: return 0L
        return runCatching {
            LocalDateTime.parse(stamp, STAMP_FORMAT)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        }.getOrDefault(0L)
    }

    private companion object {
        const val MAX_PART_BYTES = 5L * 1024 * 1024
        const val MAX_SESSIONS = 10
        const val MAX_SHARE_FILES = 5
        const val FLUSH_INTERVAL_MS = 1_000L
        const val SESSION_PREFIX = "kia-monitor-"
        const val SHARE_DIR = "share"
        val PART_FILE = Regex("""^kia-monitor-\d{8}-\d{6}(?:-\d+)?-p\d{2,}\.txt$""")
        val STAMP = Regex("""\d{8}-\d{6}""")
        val STAMP_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US)
    }
}
