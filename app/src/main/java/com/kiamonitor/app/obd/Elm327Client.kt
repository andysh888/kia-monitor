package com.kiamonitor.app.obd

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

class Elm327Client(
    private val transport: ObdTransport,
    private val onLog: (LogEntry.Direction, String) -> Unit = { _, _ -> },
) {

    private val mutex = Mutex()
    private var headersEnabled = false
    private var headerLength = 3
    private var currentHeader = ObdEcu.ECM.requestHeader

    suspend fun initialize(): AdapterInfo {
        val setup = listOf(
            "ATZ" to 5000L,
            "ATE0" to 1200L,
            "ATL0" to 1200L,
            "ATS0" to 1200L,
            "ATSP0" to 15000L,
            "ATAT1" to 1200L,
            "ATST 32" to 1200L,
            "ATAL" to 1200L,
            "ATCAF1" to 1200L,
            "ATH1" to 1200L,
            "ATSH ${ObdEcu.ECM.requestHeader}" to 1200L,
        )

        for ((command, timeout) in setup) {
            execute(command, timeout)
        }

        val firmware = execute("ATI", 2500L).getOrDefault("").firstMeaningfulLine()
        val protocol = execute("ATDP", 2500L).getOrDefault("").firstMeaningfulLine()
        val protocolNumber = execute("ATDPN", 2500L).getOrDefault("")
            .firstMeaningfulLine()
            .filter { it.isDigit() }
        val voltageRaw = execute("ATRV", 2500L).getOrDefault("")
        val voltage = Regex("""(\d+(?:[.,]\d+)?)\s*V""")
            .find(voltageRaw)
            ?.groupValues
            ?.get(1)
            ?.replace(',', '.')
            ?.toDoubleOrNull()

        headerLength = if (protocolNumber in setOf("7", "9", "A", "B", "C")) 8 else 3

        return AdapterInfo(
            firmware = firmware,
            protocol = protocol,
            protocolNumber = protocolNumber,
            voltage = voltage,
        )
    }

    suspend fun sendRaw(command: String, timeoutMs: Long = 2000L): Result<String> {
        val normalized = command.trim()
        if (normalized.isEmpty()) return Result.success("")
        return execute(normalized, timeoutMs)
    }

    suspend fun queryMode01(pid: Int): ByteArray? = mutex.withLock {
        if (!setHeadersLocked(true)) return@withLock null
        if (!ensureEcuLocked(ObdEcu.ECM)) return@withLock null

        val raw = executeLocked("01%02X".format(pid), 1500L).getOrElse {
            return@withLock null
        }
        if (raw.isErrorResponse()) return@withLock null

        Elm327Parser.parseServiceData(
            raw = raw,
            service = 0x01,
            pid = pid,
            headersEnabled = true,
            headerLength = headerLength,
        )
    }

    suspend fun readSupportedPids(): List<Int> {
        val result = sortedSetOf<Int>()
        var base = 0x00

        while (base <= 0xA0) {
            val data = queryMode01(base) ?: break
            if (data.size < 4) break

            result.addAll(PidRegistry.supportedPids(base, data))

            if ((base + 0x20) !in result) break
            base += 0x20
        }

        return result.toList()
    }

    suspend fun readMode22(definition: Mode22PidDefinition): Result<Mode22Result> =
        mutex.withLock {
            if (!setHeadersLocked(true)) {
                return@withLock Result.failure(IOException("Адаптер не принял команду ATH1"))
            }
            if (!ensureEcuLocked(definition.ecu)) {
                return@withLock Result.failure(
                    IOException("Адаптер не принял ATSH ${definition.ecu.requestHeader}"),
                )
            }

            val raw = executeLocked(definition.command, 3000L).getOrElse {
                return@withLock Result.failure(it)
            }
            val frames = if (raw.isErrorResponse()) {
                emptyList()
            } else {
                Elm327Parser.parseServiceFrames(
                    raw = raw,
                    service = definition.service,
                    pid = definition.pid,
                    headerLength = headerLength,
                )
            }
            val selected = frames.firstOrNull {
                it.header.equals(definition.ecu.responseHeader, ignoreCase = true)
            } ?: frames.firstOrNull()
            val data = selected?.payload?.let { payload ->
                val offset = if (definition.service == 0x22) 3 else 2
                if (payload.size >= offset) payload.copyOfRange(offset, payload.size) else null
            }

            Result.success(
                Mode22Result(
                    command = definition.command,
                    supported = frames.isNotEmpty(),
                    frames = frames.map(::toMode22Frame),
                    rawResponse = raw.trim(),
                    values = data?.let { definition.decode(it) }.orEmpty(),
                    title = definition.title,
                    note = definition.note,
                ),
            )
        }

    suspend fun probeRequest(input: String): Result<Mode22Result> = mutex.withLock {
        val request = Mode22Registry.parseRequest(input)
            ?: return@withLock Result.failure(
                IllegalArgumentException("Введите 4 или 6 hex-символов, например 22ED03 или 21A0"),
            )

        if (!setHeadersLocked(true)) {
            return@withLock Result.failure(IOException("Адаптер не принял команду ATH1"))
        }
        if (!ensureEcuLocked(request.ecu)) {
            return@withLock Result.failure(
                IOException("Адаптер не принял ATSH ${request.ecu.requestHeader}"),
            )
        }

        val raw = executeLocked(request.command, 3000L).getOrElse {
            return@withLock Result.failure(it)
        }
        val frames = if (raw.isErrorResponse()) {
            emptyList()
        } else {
            Elm327Parser.parseServiceFrames(
                raw = raw,
                service = request.service,
                pid = request.pid,
                headerLength = headerLength,
            )
        }
        val definition = Mode22Registry.find(request.service, request.pid)
        val selected = frames.firstOrNull {
            it.header.equals(request.ecu.responseHeader, ignoreCase = true)
        } ?: frames.firstOrNull()
        val data = selected?.payload?.let { payload ->
            val offset = if (request.service == 0x22) 3 else 2
            if (payload.size >= offset) payload.copyOfRange(offset, payload.size) else null
        }

        Result.success(
            Mode22Result(
                command = request.command,
                supported = frames.isNotEmpty(),
                frames = frames.map(::toMode22Frame),
                rawResponse = raw.trim(),
                values = if (definition != null && data != null) {
                    definition.decode(data)
                } else {
                    emptyList()
                },
                title = definition?.title ?: "Mode %02X".format(request.service),
                note = definition?.note.orEmpty(),
            ),
        )
    }

    suspend fun probeMode22(pid: Int): Result<Mode22Result> =
        probeRequest("22%04X".format(pid))

    private fun toMode22Frame(frame: Elm327Parser.Frame): Mode22Frame =
        Mode22Frame(
            header = frame.header.orEmpty(),
            payload = frame.payload,
            rawHex = Elm327Parser.bytesToHex(frame.payload),
        )

    private suspend fun execute(command: String, timeoutMs: Long): Result<String> =
        mutex.withLock { executeLocked(command, timeoutMs) }

    private suspend fun executeLocked(command: String, timeoutMs: Long): Result<String> {
        onLog(LogEntry.Direction.TX, command)

        val result = runCatching { transport.request(command, timeoutMs) }
        result
            .onSuccess { response ->
                val text = response.trim()
                if (text.isCommandError()) {
                    onLog(LogEntry.Direction.ERROR, "$command: $text")
                } else {
                    noteHeaderCommand(command)
                    onLog(LogEntry.Direction.RX, text)
                }
            }
            .onFailure { error ->
                onLog(
                    LogEntry.Direction.ERROR,
                    "$command: ${error.message ?: error.javaClass.simpleName}",
                )
            }

        val response = result.getOrNull()
        if (response != null && response.trim().isCommandError()) {
            return Result.failure(IOException(response.trim()))
        }
        return result
    }

    private suspend fun setHeadersLocked(enabled: Boolean): Boolean {
        if (headersEnabled == enabled) return true
        val result = executeLocked(if (enabled) "ATH1" else "ATH0", 1500L)
        if (result.isSuccess) headersEnabled = enabled
        return result.isSuccess
    }

    private suspend fun ensureEcuLocked(ecu: ObdEcu): Boolean {
        if (currentHeader.equals(ecu.requestHeader, ignoreCase = true)) return true
        val result = executeLocked("ATSH ${ecu.requestHeader}", 1500L)
        if (result.isSuccess) currentHeader = ecu.requestHeader
        return result.isSuccess
    }

    private fun noteHeaderCommand(command: String) {
        val normalized = command.trim().uppercase().replace(" ", "")
        when {
            normalized == "ATZ" -> {
                headersEnabled = false
                currentHeader = "7DF"
            }

            normalized == "ATH1" -> headersEnabled = true
            normalized == "ATH0" -> headersEnabled = false

            normalized.startsWith("ATSH") -> {
                val header = normalized.removePrefix("ATSH")
                if (header.isNotEmpty()) currentHeader = header
            }
        }
    }

    private fun String.firstMeaningfulLine(): String =
        Elm327Parser.normalizeLines(this).firstOrNull { line ->
            line.isNotBlank() &&
                !line.startsWith("SEARCHING", ignoreCase = true) &&
                line != "OK" &&
                line != "?"
        }.orEmpty()

    private fun String.isCommandError(): Boolean {
        val upper = uppercase()
        return upper.contains("?") ||
            upper.contains("ERROR") ||
            upper.contains("UNABLE") ||
            upper.contains("BUFFER FULL")
    }

    private fun String.isErrorResponse(): Boolean {
        val upper = uppercase()
        return listOf(
            "NO DATA",
            "UNABLE",
            "STOPPED",
            "ERROR",
            "BUFFER FULL",
            "BUS INIT",
            "CAN ERROR",
            "?",
        ).any { upper.contains(it) }
    }
}
