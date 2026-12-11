/*
 * Клиент ELM327: сериализует обмен командами с адаптером через мьютекс,
 * инициализирует адаптер, выполняет запросы Mode 01 и Mode 21/22,
 * управляет заголовками и выбором ECU, а также ведёт лог TX/RX.
 */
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

    /** Настраивает адаптер набором AT-команд и возвращает его параметры. */
    suspend fun initialize(): AdapterInfo {
        val setup = listOf(
            "ATZ" to 5000L,
            "ATE0" to 1200L,
            "ATS0" to 1200L,
            "ATH1" to 1200L,
            "ATAT1" to 1200L,
            "ATSP6" to 15000L,
            "ATAL" to 1200L,
            "ATCAF1" to 1200L,
            "ATST 32" to 1200L,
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

    /** Отправляет произвольную команду как есть и возвращает ответ адаптера. */
    suspend fun sendRaw(command: String, timeoutMs: Long = 2000L): Result<String> {
        val normalized = command.trim()
        if (normalized.isEmpty()) return Result.success("")
        return execute(normalized, timeoutMs)
    }

    /** Запрашивает Mode 01 PID у ECM и возвращает декодированные байты данных или null. */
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

    /** Читает битовые маски поддерживаемых PID и возвращает список доступных PID. */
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

    /** Выполняет запрос Mode 21/22 по определению PID и возвращает результат с кадрами и значениями. */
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

    /**
     * Отправляет несколько PID одной командой в пределах одного ECU и service.
     * При ошибке или частичном ответе недостающие PID повторяются по одному.
     */
    suspend fun queryMulti(
        requests: List<ObdRequest>,
        timeoutMs: Long = 4000L,
    ): List<ObdResponse> = mutex.withLock {
        if (requests.isEmpty()) return@withLock emptyList()
        if (!setHeadersLocked(true)) {
            return@withLock requests.map { ObdResponse(it, null) }
        }

        val responses = mutableListOf<ObdResponse>()
        val attemptedMulti = mutableSetOf<ObdRequest>()
        for ((key, group) in requests.groupBy { it.ecu to it.service }) {
            val (ecu, service) = key
            if (!ensureEcuLocked(ecu)) {
                group.forEach { responses += ObdResponse(it, null) }
                continue
            }

            for (chunk in group.chunked(MAX_MULTI_PIDS)) {
                val command = multiCommand(service, chunk.map { it.pid })
                val raw = executeLocked(command, timeoutMs).getOrNull()
                val frames = if (raw == null || raw.isErrorResponse()) {
                    emptyList()
                } else {
                    Elm327Parser.parseMessagePayloads(raw, headerLength)
                }

                val extracted = extractMultiData(frames, ecu, service, chunk)
                if (chunk.size > 1) attemptedMulti += chunk
                for (request in chunk) {
                    responses += ObdResponse(request, extracted[request])
                }
            }
        }

        val byRequest = responses.associateBy { it.request }
        var fallbackLogged = false
        requests.map { request ->
            val multi = byRequest[request]
            if (multi?.data != null || request !in attemptedMulti) {
                return@map multi ?: ObdResponse(request, null)
            }
            if (!fallbackLogged) {
                fallbackLogged = true
                onLog(
                    LogEntry.Direction.INFO,
                    "multi-PID fallback: недостающие PID опрашиваются по одному",
                )
            }
            if (!setHeadersLocked(true) || !ensureEcuLocked(request.ecu)) {
                return@map ObdResponse(request, null)
            }
            val raw = executeLocked(
                multiCommand(request.service, listOf(request.pid)),
                timeoutMs,
            ).getOrNull()
            val payload = if (raw == null || raw.isErrorResponse()) {
                null
            } else {
                Elm327Parser.parseMessagePayloads(raw, headerLength).firstOrNull { frame ->
                    val headerMatches = frame.header == null ||
                        frame.header.equals(request.ecu.responseHeader, ignoreCase = true)
                    headerMatches &&
                        Elm327Parser.matchesService(frame.payload, request.service, request.pid)
                }?.payload
            }
            ObdResponse(request, payload?.let { extractData(it, request.service) })
        }
    }

    /** Разбирает произвольный hex-запрос, отправляет его и возвращает сырые кадры и известные значения. */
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

    /** Запрашивает Mode 22 PID по числовому идентификатору. */
    suspend fun probeMode22(pid: Int): Result<Mode22Result> =
        probeRequest("22%04X".format(pid))

    /** Преобразует разобранный кадр в модель Mode22Frame с hex-представлением. */
    private fun toMode22Frame(frame: Elm327Parser.Frame): Mode22Frame =
        Mode22Frame(
            header = frame.header.orEmpty(),
            payload = frame.payload,
            rawHex = Elm327Parser.bytesToHex(frame.payload),
        )

    /** Выполняет команду под мьютексом, сериализуя доступ к транспорту. */
    private suspend fun execute(command: String, timeoutMs: Long): Result<String> =
        mutex.withLock { executeLocked(command, timeoutMs) }

    /** Отправляет команду транспорту без захвата мьютекса, пишет лог и превращает ответ-ошибку в failure. */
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

    /** Включает или выключает вывод заголовков (ATH1/ATH0) при изменении состояния. */
    private suspend fun setHeadersLocked(enabled: Boolean): Boolean {
        if (headersEnabled == enabled) return true
        val result = executeLocked(if (enabled) "ATH1" else "ATH0", 1500L)
        if (result.isSuccess) headersEnabled = enabled
        return result.isSuccess
    }

    /** Переключает заголовок запроса на нужный ECU через ATSH, если он ещё не установлен. */
    private suspend fun ensureEcuLocked(ecu: ObdEcu): Boolean {
        if (currentHeader.equals(ecu.requestHeader, ignoreCase = true)) return true
        val result = executeLocked("ATSH ${ecu.requestHeader}", 1500L)
        if (result.isSuccess) currentHeader = ecu.requestHeader
        return result.isSuccess
    }

    /** Отслеживает AT-команды сброса и заголовков, синхронизируя внутреннее состояние клиента. */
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

    /** Возвращает первую непустую строку ответа, пропуская SEARCHING, OK и «?». */
    private fun String.firstMeaningfulLine(): String =
        Elm327Parser.normalizeLines(this).firstOrNull { line ->
            line.isNotBlank() &&
                !line.startsWith("SEARCHING", ignoreCase = true) &&
                line != "OK" &&
                line != "?"
        }.orEmpty()

    /** Проверяет, является ли ответ текстовой ошибкой адаптера. */
    private fun String.isCommandError(): Boolean {
        val upper = uppercase()
        return upper.contains("?") ||
            upper.contains("ERROR") ||
            upper.contains("UNABLE") ||
            upper.contains("BUFFER FULL")
    }

    /** Проверяет, содержит ли ответ признаки ошибки конкретного запроса (NO DATA, CAN ERROR и т.п.). */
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

    /** Извлекает данные каждого PID из ответа на multi-PID запрос. */
    private fun extractMultiData(
        frames: List<Elm327Parser.Frame>,
        ecu: ObdEcu,
        service: Int,
        requests: List<ObdRequest>,
    ): Map<ObdRequest, ByteArray> {
        val relevant = frames.filter { frame ->
            frame.header == null || frame.header.equals(ecu.responseHeader, ignoreCase = true)
        }
        return if (service == 0x01) {
            extractMode01Data(relevant, requests)
        } else {
            extractMode22Data(relevant, service, requests)
        }
    }

    /** Mode 01 отвечает одной последовательностью PID+данные; длину данных задаёт реестр. */
    private fun extractMode01Data(
        frames: List<Elm327Parser.Frame>,
        requests: List<ObdRequest>,
    ): Map<ObdRequest, ByteArray> {
        val payload = frames.firstOrNull {
            it.payload.size >= 2 && (it.payload[0].toInt() and 0xFF) == 0x41
        }?.payload ?: return emptyMap()

        var offset = 1
        val result = mutableMapOf<ObdRequest, ByteArray>()
        for (request in requests) {
            val length = PidRegistry.dataLength(request.pid) ?: return result
            if (offset >= payload.size) break
            if ((payload[offset].toInt() and 0xFF) != request.pid) break
            offset++
            if (offset + length > payload.size) break
            result[request] = payload.copyOfRange(offset, offset + length)
            offset += length
        }
        return result
    }

    /** Mode 21/22: каждый PID приходит отдельным сообщением с префиксом service+PID. */
    private fun extractMode22Data(
        frames: List<Elm327Parser.Frame>,
        service: Int,
        requests: List<ObdRequest>,
    ): Map<ObdRequest, ByteArray> {
        val result = mutableMapOf<ObdRequest, ByteArray>()
        for (request in requests) {
            val payload = frames.firstOrNull {
                Elm327Parser.matchesService(it.payload, service, request.pid)
            }?.payload ?: continue
            extractData(payload, service)?.let { result[request] = it }
        }
        return result
    }

    /** Собирает команду multi-PID для Mode 01/21/22. */
    private fun multiCommand(service: Int, pids: List<Int>): String =
        if (service == 0x22) {
            "22" + pids.joinToString("") { "%04X".format(it) }
        } else {
            "%02X".format(service) + pids.joinToString("") { "%02X".format(it) }
        }

    /** Отбрасывает service/PID из payload и возвращает байты данных. */
    private fun extractData(payload: ByteArray, service: Int): ByteArray? {
        val offset = if (service == 0x22) 3 else 2
        return if (payload.size < offset) null else payload.copyOfRange(offset, payload.size)
    }

    private companion object {
        const val MAX_MULTI_PIDS = 5
    }
}
