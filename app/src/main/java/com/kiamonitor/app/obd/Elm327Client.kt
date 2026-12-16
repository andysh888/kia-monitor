/*
 * Клиент ELM327: сериализует обмен командами с адаптером через мьютекс,
 * инициализирует адаптер, выполняет запросы Mode 01 и Mode 21/22,
 * управляет заголовками и выбором ECU, а также ведёт лог TX/RX.
 */
package com.kiamonitor.app.obd

import android.os.SystemClock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

class Elm327Client(
    private val transport: ObdTransport,
    private val onLog: (LogEvent) -> Unit = {},
    private val elapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val adaptiveAtst: AdaptiveAtstController? = null,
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
            "ATSH ${ObdEcu.ECM.requestHeader}" to 1200L,
        )

        for ((command, timeout) in setup) {
            execute(command, timeout, atMeta(command))
        }
        if (adaptiveAtst == null) {
            execute("ATST 32", 1200L, atMeta("ATST 32"))
        } else {
            adaptiveAtst.onConnected()
            mutex.withLock { applyPendingAtstLocked() }
            if (adaptiveAtst.status.value.state == AtstState.DISABLED) {
                execute("ATST 32", 1200L, atMeta("ATST 32"))
            }
        }

        val firmware = execute("ATI", 2500L, atMeta("ATI")).getOrDefault("").firstMeaningfulLine()
        val protocol = execute("ATDP", 2500L, atMeta("ATDP")).getOrDefault("").firstMeaningfulLine()
        val protocolNumber = execute("ATDPN", 2500L, atMeta("ATDPN")).getOrDefault("")
            .firstMeaningfulLine()
            .filter { it.isDigit() }
        val voltageRaw = execute("ATRV", 2500L, atMeta("ATRV")).getOrDefault("")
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
        val meta = if (normalized.uppercase().startsWith("AT")) {
            atMeta(normalized)
        } else {
            LogMeta(description = "команда терминала", readKind = LogEntry.ReadKind.RAW)
        }
        val result = execute(normalized, timeoutMs, meta)
        if (result.isSuccess) {
            adaptiveAtst?.onManualAtSetting(normalized)
        }
        return result
    }

    /** Запрашивает Mode 01 PID у ECM и возвращает декодированные байты данных или null. */
    suspend fun queryMode01(pid: Int): ByteArray? = mutex.withLock {
        applyPendingAtstLocked()
        if (!setHeadersLocked(true)) return@withLock null
        if (!ensureEcuLocked(ObdEcu.ECM)) return@withLock null

        val result = executeLocked(
            command = "01%02X".format(pid),
            timeoutMs = 1500L,
            meta = pidMeta(0x01, listOf(pid), ObdEcu.ECM, LogEntry.ReadKind.SINGLE),
        )
        val raw = result.getOrNull()
        val data = if (raw == null || raw.isErrorResponse()) {
            null
        } else {
            Elm327Parser.parseServiceData(
                raw = raw,
                service = 0x01,
                pid = pid,
                headersEnabled = true,
                headerLength = headerLength,
            )
        }
        recordSingleTransaction(
            service = 0x01,
            pid = pid,
            result = result,
            raw = raw,
            dataPresent = data != null && data.isNotEmpty(),
            kind = AtstTransactionKind.MODE01_SHORT,
            critical = false,
        )
        data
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
            applyPendingAtstLocked()
            var attempt = 0
            while (true) {
                val result = executeMode22Locked(definition)
                val error = classifyMode22Error(result, definition)
                recordSingleTransaction(
                    service = definition.service,
                    pid = definition.pid,
                    result = result.raw,
                    raw = result.rawText,
                    dataPresent = result.data != null && result.data.isNotEmpty(),
                    kind = kindForDefinition(definition),
                    critical = isCriticalDefinition(definition),
                    errorOverride = error,
                    keyOverride = requestKey(definition.service, definition.pid),
                )

                if (result.data != null || attempt >= 1 ||
                    adaptiveAtst?.consumeCriticalRetry() != true
                ) {
                    return@withLock result.result
                }

                attempt++
                applyPendingAtstLocked()
            }
            @Suppress("UNREACHABLE_CODE")
            Result.failure(IOException("ATST retry failed"))
        }

    private suspend fun executeMode22Locked(
        definition: Mode22PidDefinition,
    ): Mode22Attempt {
        if (!setHeadersLocked(true)) {
            return Mode22Attempt(
                result = Result.failure(IOException("Адаптер не принял команду ATH1")),
                raw = Result.failure(IOException("Адаптер не принял команду ATH1")),
                rawText = null,
                data = null,
            )
        }
        if (!ensureEcuLocked(definition.ecu)) {
            return Mode22Attempt(
                result = Result.failure(
                    IOException("Адаптер не принял ATSH ${definition.ecu.requestHeader}"),
                ),
                raw = Result.failure(
                    IOException("Адаптер не принял ATSH ${definition.ecu.requestHeader}"),
                ),
                rawText = null,
                data = null,
            )
        }

        val raw = executeLocked(
            command = definition.command,
            timeoutMs = 1500L,
            meta = pidMeta(
                definition.service,
                listOf(definition.pid),
                definition.ecu,
                LogEntry.ReadKind.SINGLE,
            ),
        )
        val rawText = raw.getOrNull()
        val frames = if (rawText == null || rawText.isErrorResponse()) {
            emptyList()
        } else {
            Elm327Parser.parseServiceFrames(
                raw = rawText,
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

        return Mode22Attempt(
            result = Result.success(
                Mode22Result(
                    command = definition.command,
                    supported = frames.isNotEmpty(),
                    frames = frames.map(::toMode22Frame),
                    rawResponse = rawText?.trim().orEmpty(),
                    values = data?.let { definition.decode(it) }.orEmpty(),
                    title = definition.title,
                    note = definition.note,
                ),
            ),
            raw = raw,
            rawText = rawText,
            data = data,
        )
    }

    private data class Mode22Attempt(
        val result: Result<Mode22Result>,
        val raw: Result<String>,
        val rawText: String?,
        val data: ByteArray?,
    )

    /**
     * Отправляет несколько PID одной командой в пределах одного ECU и service.
     * При ошибке или частичном ответе недостающие PID повторяются по одному.
     */
    suspend fun queryMulti(
        requests: List<ObdRequest>,
        timeoutMs: Long = 1500L,
    ): List<ObdResponse> = mutex.withLock {
        if (requests.isEmpty()) return@withLock emptyList()
        applyPendingAtstLocked()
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

            val allowMulti = MultiPidState.canAttempt(service)
            val chunks = if (allowMulti) {
                group.chunked(MAX_MULTI_PIDS)
            } else {
                group.map { listOf(it) }
            }
            for (chunk in chunks) {
                val command = multiCommand(service, chunk.map { it.pid })
                val readKind = if (chunk.size > 1) {
                    LogEntry.ReadKind.MULTI
                } else {
                    LogEntry.ReadKind.SINGLE
                }
                val meta = pidMeta(service, chunk.map { it.pid }, ecu, readKind)
                val raw = executeLocked(command, timeoutMs, meta)
                val extracted = extractMultiChunk(raw.getOrNull(), ecu, service, chunk)

                if (chunk.size > 1) {
                    attemptedMulti += chunk
                    val full = chunk.all { extracted[it] != null }
                    adaptiveAtst?.onMultiTransaction(
                        AtstTransaction(
                            key = chunk.joinToString("|") {
                                requestKey(it.service, it.pid)
                            },
                            kind = multiKind(service, chunk),
                            success = full,
                            error = if (full) AtstError.NONE else AtstError.INCOMPLETE_DATA,
                            multi = true,
                            fullResponse = full,
                            service = service,
                        ),
                    )

                    val extractedFinal = if (adaptiveAtst?.consumeMultiRetry() == true) {
                        applyPendingAtstLocked()
                        val retryRaw = executeLocked(command, timeoutMs, meta)
                        extractMultiChunk(retryRaw.getOrNull(), ecu, service, chunk)
                    } else {
                        extracted
                    }
                    applyPendingAtstLocked()
                    MultiPidState.record(
                        service = service,
                        success = chunk.any { extractedFinal[it] != null },
                    )
                    for (request in chunk) {
                        responses += ObdResponse(request, extractedFinal[request])
                    }
                } else {
                    val request = chunk.first()
                    val dataPresent = extracted[request] != null
                    recordSingleTransaction(
                        service = request.service,
                        pid = request.pid,
                        result = raw,
                        raw = raw.getOrNull(),
                        dataPresent = dataPresent,
                        kind = singleKind(request.service, request.pid),
                        critical = isCritical(request.service, request.pid),
                        keyOverride = requestKey(request.service, request.pid),
                    )
                    for (requestItem in chunk) {
                        responses += ObdResponse(requestItem, extracted[requestItem])
                    }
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
                    LogEvent(
                        direction = LogEntry.Direction.INFO,
                        text = "multi-PID fallback: недостающие PID опрашиваются по одному",
                    ),
                )
            }
            if (!setHeadersLocked(true) || !ensureEcuLocked(request.ecu)) {
                return@map ObdResponse(request, null)
            }
            val result = executeLocked(
                command = multiCommand(request.service, listOf(request.pid)),
                timeoutMs = timeoutMs,
                meta = pidMeta(
                    request.service,
                    listOf(request.pid),
                    request.ecu,
                    LogEntry.ReadKind.SINGLE,
                    prefix = "fallback: ",
                ),
            )
            val raw = result.getOrNull()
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
            val data = payload?.let { extractData(it, request.service) }
            recordSingleTransaction(
                service = request.service,
                pid = request.pid,
                result = result,
                raw = raw,
                dataPresent = data != null,
                kind = singleKind(request.service, request.pid),
                critical = isCritical(request.service, request.pid),
                keyOverride = requestKey(request.service, request.pid),
            )
            ObdResponse(request, data)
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

        val raw = executeLocked(
            command = request.command,
            timeoutMs = 3000L,
            meta = pidMeta(
                request.service,
                listOf(request.pid),
                request.ecu,
                LogEntry.ReadKind.SINGLE,
            ),
        ).getOrElse {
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
    /** Отправляет следующую ступень ATST, если контроллер её запросил. */
    private suspend fun applyPendingAtstLocked() {
        val adaptive = adaptiveAtst ?: return
        val step = adaptive.takePendingStep() ?: return
        val result = executeLocked(
            command = "ATST ${step.code}",
            timeoutMs = 1200L,
            meta = LogMeta(
                description = "AT: таймаут ответа ST=${step.code}",
                readKind = LogEntry.ReadKind.AT,
            ),
        )
        adaptive.onAtstCommandResult(step, result.isSuccess)
    }

    /** Передаёт контроллеру ATST результат одиночной диагностической транзакции. */
    private suspend fun recordSingleTransaction(
        service: Int,
        pid: Int,
        result: Result<String>,
        raw: String?,
        dataPresent: Boolean,
        kind: AtstTransactionKind,
        critical: Boolean,
        errorOverride: AtstError? = null,
        keyOverride: String? = null,
    ) {
        val adaptive = adaptiveAtst ?: return
        val success = result.isSuccess && dataPresent
        adaptive.onTransaction(
            AtstTransaction(
                key = keyOverride ?: requestKey(service, pid),
                kind = kind,
                success = success,
                error = errorOverride ?: classifyError(result, raw, dataPresent),
                multi = false,
                critical = critical,
                fullResponse = dataPresent,
                service = service,
            ),
        )
        applyPendingAtstLocked()
    }

    private fun classifyError(
        result: Result<String>,
        raw: String?,
        dataPresent: Boolean,
    ): AtstError {
        if (result.isSuccess && dataPresent) return AtstError.NONE
        if (result.exceptionOrNull() is kotlinx.coroutines.CancellationException) {
            return AtstError.CANCELLED
        }

        val message = result.exceptionOrNull()?.message.orEmpty().lowercase()
        if (message.contains("bluetooth") ||
            message.contains("socket") ||
            message.contains("closed")
        ) {
            return AtstError.BLUETOOTH
        }
        if (message.contains("таймаут") || message.contains("timeout")) {
            return AtstError.HOST_TIMEOUT
        }

        val upper = raw?.uppercase().orEmpty()
        return when {
            upper.contains("7F") -> AtstError.NRC
            upper.contains("NO DATA") -> AtstError.NO_DATA
            upper.contains("NO RESPONSE") -> AtstError.NO_RESPONSE
            upper.contains("BUFFER FULL") || upper.contains("CAN ERROR") ->
                AtstError.NO_RESPONSE
            upper.contains("?") -> AtstError.COMMAND_ERROR
            result.isFailure -> AtstError.NO_RESPONSE
            else -> AtstError.INCOMPLETE_DATA
        }
    }

    private fun classifyMode22Error(
        attempt: Mode22Attempt,
        definition: Mode22PidDefinition,
    ): AtstError {
        if (attempt.data != null && attempt.result.isSuccess) return AtstError.NONE
        val upper = attempt.rawText?.uppercase().orEmpty()
        if (upper.contains("7F") &&
            (upper.contains("7F2211") || upper.contains("7F 22 11"))
        ) {
            return AtstError.NRC
        }
        return classifyError(attempt.raw, attempt.rawText, attempt.data != null)
    }

    private fun extractMultiChunk(
        raw: String?,
        ecu: ObdEcu,
        service: Int,
        chunk: List<ObdRequest>,
    ): Map<ObdRequest, ByteArray> {
        val frames = if (raw == null || raw.isErrorResponse()) {
            emptyList()
        } else {
            Elm327Parser.parseMessagePayloads(raw, headerLength)
        }
        return extractMultiData(frames, ecu, service, chunk)
    }

    private fun requestKey(service: Int, pid: Int): String =
        "%02X:%04X".format(service, pid)

    private fun multiKind(service: Int, chunk: List<ObdRequest>): AtstTransactionKind {
        if (chunk.any { it.service == 0x22 && it.pid == 0xED03 }) {
            return AtstTransactionKind.ED03
        }
        if (chunk.any { it.service == 0x22 && it.pid == 0xE0F1 }) {
            return AtstTransactionKind.EOF1
        }
        return if (service == 0x01) {
            AtstTransactionKind.MULTI01
        } else {
            AtstTransactionKind.OTHER
        }
    }

    private fun singleKind(service: Int, pid: Int): AtstTransactionKind = when {
        service == 0x01 -> AtstTransactionKind.MODE01_SHORT
        service == 0x21 -> AtstTransactionKind.TCM
        service == 0x22 && pid == 0x01A0 -> AtstTransactionKind.TCM
        service == 0x22 && pid == 0xED03 -> AtstTransactionKind.ED03
        service == 0x22 && pid == 0xE0F1 -> AtstTransactionKind.EOF1
        else -> AtstTransactionKind.OTHER
    }

    private fun kindForDefinition(definition: Mode22PidDefinition): AtstTransactionKind =
        singleKind(definition.service, definition.pid)

    private fun isCriticalDefinition(definition: Mode22PidDefinition): Boolean =
        isCritical(definition.service, definition.pid)

    private fun isCritical(service: Int, pid: Int): Boolean =
        singleKind(service, pid) == AtstTransactionKind.TCM ||
            (service == 0x22 && pid == 0xED03)

    private suspend fun execute(
        command: String,
        timeoutMs: Long,
        meta: LogMeta = LogMeta(),
    ): Result<String> = mutex.withLock { executeLocked(command, timeoutMs, meta) }

    /** Отправляет команду транспорту без захвата мьютекса, пишет лог и превращает ответ-ошибку в failure. */
    private suspend fun executeLocked(
        command: String,
        timeoutMs: Long,
        meta: LogMeta = LogMeta(),
    ): Result<String> {
        onLog(
            LogEvent(
                direction = LogEntry.Direction.TX,
                text = command,
                description = meta.description,
                service = meta.service,
                pids = meta.pids,
                ecu = meta.ecu,
                readKind = meta.readKind,
            ),
        )

        val startedAt = elapsedMs()
        val result = runCatching { transport.request(command, timeoutMs) }
        val duration = (elapsedMs() - startedAt).coerceAtLeast(0L)
        val status = statusOf(result)
        val text = result.getOrNull()?.trim()

        if (text != null && text.isNotEmpty() && !text.isCommandError()) {
            noteHeaderCommand(command)
            onLog(
                LogEvent(
                    direction = LogEntry.Direction.RX,
                    text = text,
                    durationMs = duration,
                    description = meta.description,
                    status = status,
                    service = meta.service,
                    pids = meta.pids,
                    ecu = meta.ecu,
                    readKind = meta.readKind,
                ),
            )
        } else {
            val message = text?.takeIf { it.isNotEmpty() }
                ?: result.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
                ?: "нет ответа"
            onLog(
                LogEvent(
                    direction = LogEntry.Direction.ERROR,
                    text = "$command: $message",
                    durationMs = duration,
                    description = meta.description,
                    status = status,
                    service = meta.service,
                    pids = meta.pids,
                    ecu = meta.ecu,
                    readKind = meta.readKind,
                ),
            )
        }

        val response = result.getOrNull()
        if (response != null && response.trim().isCommandError()) {
            return Result.failure(IOException(response.trim()))
        }
        return result
    }

    /** Определяет статус обмена по исключению или тексту ответа адаптера. */
    private fun statusOf(result: Result<String>): LogStatus {
        val error = result.exceptionOrNull()
        if (error != null) {
            val message = error.message.orEmpty().lowercase()
            val timeout = message.contains("таймаут") ||
                message.contains("timeout") ||
                message.contains("timed out")
            return if (timeout) LogStatus.TIMEOUT else LogStatus.NO_RESPONSE
        }

        val text = result.getOrNull().orEmpty().trim()
        if (text.isEmpty()) return LogStatus.NO_RESPONSE
        val upper = text.uppercase()
        return when {
            upper.contains("BUFFER FULL") -> LogStatus.BUFFER_FULL
            upper.contains("NO DATA") -> LogStatus.NO_DATA
            text.isCommandError() || text.isErrorResponse() -> LogStatus.ERROR
            else -> LogStatus.OK
        }
    }

    /** Описание AT-команды для меты журнала. */
    private fun atDescription(command: String): String {
        val normalized = command.trim().uppercase().replace(" ", "")
        return when {
            normalized == "ATZ" -> "AT: сброс адаптера"
            normalized == "ATE0" -> "AT: эхо выключено"
            normalized == "ATS0" -> "AT: пробелы выключены"
            normalized == "ATH1" -> "AT: заголовки включены"
            normalized == "ATH0" -> "AT: заголовки выключены"
            normalized == "ATAT1" -> "AT: адаптивное время ожидания"
            normalized == "ATSP6" -> "AT: протокол ISO 15765-4 (11/500)"
            normalized == "ATAL" -> "AT: длинные сообщения разрешены"
            normalized == "ATCAF1" -> "AT: автоформатирование включено"
            normalized.startsWith("ATST") ->
                "AT: таймаут ответа ST=${normalized.removePrefix("ATST")}"
            normalized == "ATI" -> "AT: версия адаптера"
            normalized == "ATDP" -> "AT: описание протокола"
            normalized == "ATDPN" -> "AT: номер протокола"
            normalized == "ATRV" -> "AT: напряжение питания"
            else -> "AT-команда"
        }
    }

    private fun atMeta(command: String): LogMeta = LogMeta(
        description = atDescription(command),
        readKind = LogEntry.ReadKind.AT,
    )

    /** Описание и контекст чтения PID для меты журнала. */
    private fun pidMeta(
        service: Int,
        pids: List<Int>,
        ecu: ObdEcu,
        readKind: LogEntry.ReadKind,
        prefix: String = "",
    ): LogMeta {
        val pidText = pids.joinToString(", ") { pid ->
            if (service == 0x22) "%04X".format(pid) else "%02X".format(pid)
        }
        val head = if (pids.size > 1) "чтение ${pids.size} PID: $pidText" else "чтение PID $pidText"
        return LogMeta(
            description = "$prefix$head, Mode %02X, ${ecu.name}".format(service),
            service = service,
            pids = pids,
            ecu = ecu.requestHeader,
            readKind = readKind,
        )
    }

    /** Включает или выключает вывод заголовков (ATH1/ATH0) при изменении состояния. */
    private suspend fun setHeadersLocked(enabled: Boolean): Boolean {
        if (headersEnabled == enabled) return true
        val command = if (enabled) "ATH1" else "ATH0"
        val result = executeLocked(
            command = command,
            timeoutMs = 1500L,
            meta = LogMeta(
                description = if (enabled) "AT: заголовки включены" else "AT: заголовки выключены",
                readKind = LogEntry.ReadKind.AT,
            ),
        )
        if (result.isSuccess) headersEnabled = enabled
        return result.isSuccess
    }

    /** Переключает заголовок запроса на нужный ECU через ATSH, если он ещё не установлен. */
    private suspend fun ensureEcuLocked(ecu: ObdEcu): Boolean {
        if (currentHeader.equals(ecu.requestHeader, ignoreCase = true)) return true
        val result = executeLocked(
            command = "ATSH ${ecu.requestHeader}",
            timeoutMs = 1500L,
            meta = LogMeta(
                description = "AT: выбор ECU ${ecu.name} (${ecu.requestHeader})",
                ecu = ecu.requestHeader,
                readKind = LogEntry.ReadKind.AT,
            ),
        )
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

    /** Контекст команды для журнала: описание, PID, ECU и тип чтения. */
    private data class LogMeta(
        val description: String = "",
        val service: Int? = null,
        val pids: List<Int> = emptyList(),
        val ecu: String = "",
        val readKind: LogEntry.ReadKind? = null,
    )

    private companion object {
        const val MAX_MULTI_PIDS = 5
    }
}
