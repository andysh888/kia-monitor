/*
 * Клиент ELM327: сериализует обмен командами с адаптером через мьютекс,
 * инициализирует адаптер, выполняет запросы Mode 01 и Mode 21/22,
 * управляет заголовками и выбором ECU, а также ведёт лог TX/RX.
 */
package com.kiamonitor.app.obd

import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

class Elm327Client(
    private val transport: ObdTransport,
    private val onLog: (LogEvent) -> Unit = {},
    private val elapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val adaptiveAtst: AdaptiveAtstController? = null,
    private val onTransportLost: () -> Unit = {},
    private val multi: MultiPidTracker = MultiPidState,
) {

    /** true, если канал потерял синхронизацию и требует переподключения. */
    fun isChannelLost(): Boolean = channelLost

    private val mutex = Mutex()

    internal suspend fun finishSession(): String = mutex.withLock {
        channelLost = true
        metrics.summary()
    }

    private var headersEnabled = false
    private var headerLength = 3
    private var currentHeader = ObdEcu.ECM.requestHeader

    @Volatile
    private var channelLost = false
    internal var channelLossReason: String? = null
        private set
    private var lastDurationMs = 0L
    internal val connectionId = System.currentTimeMillis()
    internal val metrics = AtstMetrics(connectionId)
    private var lastDiagnosticCommand: String? = null
    private var lastAppliedMs: Int? = null
    private var transportFailure: AtstError? = null

    /** Настраивает адаптер набором AT-команд и возвращает его параметры. */
    suspend fun initialize(): AdapterInfo {
        if (channelLost) throw IOException("Требуется переподключение ELM327")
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
            if (channelLost) break
            if (command.startsWith("ATSH") && transport.hasPendingInput()) {
                mutex.withLock { awaitStartupBoundary() }
            }
            execute(command, timeout, atMeta(command))
        }
        mutex.withLock {
            if (!channelLost) {
                if (adaptiveAtst == null) {
                    applyAtstLocked(AdaptiveAtstConfig.STEPS.first())
                } else {
                    adaptiveAtst.onConnected()
                    applyPendingAtstLocked()
                }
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
            atstMs = adaptiveAtst?.appliedMs(),
        )
    }

    private fun trace(text: String) = onLog(LogEvent(direction = LogEntry.Direction.INFO, text = text))

    private fun String.preview(): String = take(96).replace("\r", "\\r").replace("\n", "\\n")

    private suspend fun awaitStartupBoundary() {
        var remaining = 4
        var searching = false
        while (remaining-- > 0) {
            delay(100L)
            readerError("ECM")?.let { throw it }
            if (!transport.hasPendingInput()) return
            val completed = transport.consumePendingPrompt()
            if (completed != null) {
                trace("ECM: пропущен запоздалый RX [${completed.preview()}]")
            } else if (!searching && transport.pendingPreview().trim().equals("SEARCHING...", true)) {
                searching = true
                remaining = 30
                trace("ECM: SEARCHING... между командами, ждём завершения до 3 с")
            }
        }
        val reason = "ECM: нет тишины перед TX [${transport.pendingPreview().preview()}]"
        markChannelLost(reason)
        throw IOException(reason)
    }

    private fun readerError(command: String): IOException? {
        if (transport.handedOff) {
            val reason = "$command: обмен остановлен для программы-исключения"
            if (!channelLost) trace(reason)
            channelLost = true
            channelLossReason = reason
            lastDiagnosticCommand = null
            return IOException(reason)
        }
        val failure = transport.readFailure ?: return null
        val reason = "$command: Bluetooth ${failure.javaClass.simpleName}: ${failure.message.orEmpty()}"
        markChannelLost(reason)
        return IOException(reason, failure)
    }

    internal suspend fun verifyEcm(info: AdapterInfo): AdapterInfo = mutex.withLock {
        if (channelLost) throw IOException(channelLossReason)
        repeat(2) { attempt ->
            awaitStartupBoundary()
            trace("Проверка ECM 010D, попытка ${attempt + 1}/2")
            val result = executeLocked(
                "010D", 1500L,
                pidMeta(0x01, listOf(0x0D), ObdEcu.ECM, LogEntry.ReadKind.SINGLE, "проверка ECM: "),
            )
            if (channelLost) throw IOException(channelLossReason)
            val raw = result.getOrNull().orEmpty()
            trace("Проверка ECM RX [${raw.preview()}] >")
            val valid = !raw.isErrorResponse() && Elm327Parser.parseMessagePayloads(raw, headerLength).any {
                it.header.equals(ObdEcu.ECM.responseHeader, true) && it.payload.size == 3 &&
                    Elm327Parser.matchesService(it.payload, 0x01, 0x0D)
            }
            if (valid) {
                awaitStartupBoundary()
                val protocol = executeLocked("ATDPN", 2500L, atMeta("ATDPN")).getOrNull()
                    ?.firstMeaningfulLine()?.uppercase().orEmpty()
                if (channelLost) throw IOException(channelLossReason)
                val number = protocol.removePrefix("A").takeIf { it.length == 1 && Elm327Parser.isHex(it) }
                trace("ECM готов: 010D подтверждён, ATDPN=${protocol.preview()}")
                return@withLock info.copy(protocolNumber = number ?: info.protocolNumber)
            }
            val error = classifyError(result, result.getOrNull(), false, 0x01, 0x0D, ObdEcu.ECM)
            trace("Проверка ECM 010D: $error")
            if (attempt == 1) {
                val reason = "ECM 010D: нет корректного ответа ($error)"
                markChannelLost(reason)
                throw IOException(reason)
            }
            delay(150L)
        }
        throw IOException("ECM не готов")
    }

    internal suspend fun resetMulti() = mutex.withLock {
        if (!channelLost) multi.reset()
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
            Elm327Parser.parseServiceFrames(
                raw = raw,
                service = 0x01,
                pid = pid,
                headersEnabled = true,
                headerLength = headerLength,
            ).firstOrNull { it.header.equals(ObdEcu.ECM.responseHeader, true) }
                ?.payload?.let { extractData(it, 0x01) }
        }
        recordSingleTransaction(
            service = 0x01,
            pid = pid,
            command = "01%02X".format(pid),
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

    /**
     * Выполняет запрос Mode 21/22 по определению PID.
     *
     * @param probe true для служебных проверок TCM-кандидатов: они не влияют на ATST.
     */
    suspend fun readMode22(
        definition: Mode22PidDefinition,
        probe: Boolean = false,
    ): Result<Mode22Result> = mutex.withLock {
        applyPendingAtstLocked()
        var attempt = 0
        val key = requestKey(definition.service, definition.pid)
        while (true) {
            val result = executeMode22Locked(definition)
            if (probe && result.data == null && result.rawText != null) {
                val error = classifyError(
                    result.raw, result.rawText, false, definition.service, definition.pid, definition.ecu,
                )
                onLog(LogEvent(direction = LogEntry.Direction.INFO, text = "Проба ${definition.command}: $error"))
            } else if (!probe) {
                recordSingleTransaction(
                    service = definition.service,
                    pid = definition.pid,
                    command = definition.command,
                    result = result.raw,
                    raw = result.rawText,
                    dataPresent = result.data != null && result.data.isNotEmpty(),
                    kind = kindForDefinition(definition),
                    critical = isCriticalDefinition(definition),
                    ecu = definition.ecu,
                    errorOverride = result.error,
                    keyOverride = key,
                )
            }

            val criticalRetry = if (probe) {
                false
            } else {
                adaptiveAtst?.consumeCriticalRetry(key) == true
            }
            if (probe ||
                result.data != null ||
                attempt >= 1 ||
                !criticalRetry || channelLost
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
        }
        val expectedSize = expectedCriticalPayloadSize(definition.service, definition.pid)
        val payloadValid = selected != null &&
            (expectedSize == null || selected.payload.size == expectedSize)
        val data = if (payloadValid) {
            selected?.payload?.let { payload ->
                val offset = if (definition.service == 0x22) 3 else 2
                if (payload.size > offset) payload.copyOfRange(offset, payload.size) else null
            }
        } else {
            null
        }
        val error = when {
            raw.isFailure -> null
            selected != null && !payloadValid -> AtstError.INCOMPLETE_ISOTP
            else -> null
        }

        return Mode22Attempt(
            result = Result.success(
                Mode22Result(
                    command = definition.command,
                    supported = payloadValid && data != null,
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
            error = error,
        )
    }

    private fun expectedCriticalPayloadSize(service: Int, pid: Int): Int? = when {
        service == 0x22 && pid == 0xED03 -> 67
        service == 0x22 && pid == 0xE0F1 -> 43
        service == 0x21 && (pid == 0xA0 || pid == 0x01A0) -> 30
        else -> null
    }

    private data class Mode22Attempt(
        val result: Result<Mode22Result>,
        val raw: Result<String>,
        val rawText: String?,
        val data: ByteArray?,
        val error: AtstError? = null,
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

            val chunks = multi.chunks(service, group, MAX_MULTI_PIDS)
            val start = responses.size
            for (chunk in chunks) {
                val command = multiCommand(service, chunk.map { it.pid })
                val readKind = if (chunk.size > 1) {
                    LogEntry.ReadKind.MULTI
                } else {
                    LogEntry.ReadKind.SINGLE
                }
                val meta = pidMeta(service, chunk.map { it.pid }, ecu, readKind)
                if (channelLost) break
                val raw = executeLocked(command, timeoutMs, meta)
                if (lastDiagnosticCommand != command) break
                val extracted = extractMultiChunk(raw.getOrNull(), ecu, service, chunk)

                if (chunk.size > 1) {
                    attemptedMulti += chunk
                    val full = chunk.all { extracted[it] != null }
                    var error = recordMulti(command, raw, ecu, chunk, extracted)
                    if (channelLost && adaptiveAtst?.isTrialActive() == true) break
                    val key = chunk.joinToString("|") { requestKey(it.service, it.pid) }
                    adaptiveAtst?.onMultiTransaction(
                        AtstTransaction(
                            key = key,
                            kind = multiKind(service, chunk),
                            success = full,
                            error = error,
                            multi = true,
                            fullResponse = full,
                            service = service,
                        ),
                    )

                    val retry = adaptiveAtst?.consumeMultiRetry() == true
                    val extractedFinal = if (retry && !channelLost) {
                        applyPendingAtstLocked()
                        if (channelLost) break
                        val retryRaw = executeLocked(command, timeoutMs, meta)
                        if (lastDiagnosticCommand != command) break
                        val retryExtracted = extractMultiChunk(
                            retryRaw.getOrNull(),
                            ecu,
                            service,
                            chunk,
                        )
                        error = recordMulti(command, retryRaw, ecu, chunk, retryExtracted)
                        retryExtracted
                    } else {
                        extracted
                    }
                    applyPendingAtstLocked()
                    multi.record(
                        service = service,
                        success = chunk.any { extractedFinal[it] != null },
                        error = error,
                    )
                    for (request in chunk) {
                        responses += ObdResponse(request, extractedFinal[request])
                    }
                } else {
                    val request = chunk.first()
                    val key = requestKey(request.service, request.pid)
                    var attempt = 0
                    var currentRaw = raw
                    var currentExtracted = extracted
                    while (true) {
                        val dataPresent = currentExtracted[request] != null
                        recordSingleTransaction(
                            service = request.service,
                            pid = request.pid,
                            command = command,
                            result = currentRaw,
                            ecu = request.ecu,
                            raw = currentRaw.getOrNull(),
                            dataPresent = dataPresent,
                            kind = singleKind(request.service, request.pid),
                            critical = isCritical(request.service, request.pid),
                            keyOverride = key,
                        )
                        val criticalRetry = adaptiveAtst?.consumeCriticalRetry(key) == true
                        if (dataPresent ||
                            attempt >= 1 ||
                            !criticalRetry ||
                            channelLost
                        ) {
                            break
                        }
                        attempt++
                        applyPendingAtstLocked()
                        currentRaw = executeLocked(command, timeoutMs, meta)
                        currentExtracted = extractMultiChunk(
                            currentRaw.getOrNull(),
                            ecu,
                            service,
                            chunk,
                        )
                    }
                    for (requestItem in chunk) {
                        responses += ObdResponse(requestItem, currentExtracted[requestItem])
                    }
                }
            }
            if (!channelLost && chunks.all { it.size == 1 } &&
                responses.size - start == group.size && responses.drop(start).all { it.data != null }
            ) {
                multi.onSingleBlock(service)
            }
        }

        val byRequest = responses.associateBy { it.request }
        var fallbackLogged = false
        requests.map { request ->
            val multi = byRequest[request]
            if (channelLost || multi?.data != null || request !in attemptedMulti) {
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
            if (channelLost || !setHeadersLocked(true) || !ensureEcuLocked(request.ecu)) {
                return@map ObdResponse(request, null)
            }
            val fallbackCommand = multiCommand(request.service, listOf(request.pid))
            val fallbackMeta = pidMeta(
                request.service,
                listOf(request.pid),
                request.ecu,
                LogEntry.ReadKind.SINGLE,
                prefix = "fallback: ",
            )
            val key = requestKey(request.service, request.pid)
            var attempt = 0
            var currentResult = executeLocked(fallbackCommand, timeoutMs, fallbackMeta)
            var finalData: ByteArray? = null
            while (true) {
                val raw = currentResult.getOrNull()
                val payload = if (raw == null || raw.isErrorResponse()) {
                    null
                } else {
                    Elm327Parser.parseMessagePayloads(raw, headerLength).firstOrNull { frame ->
                        val headerMatches = frame.header.equals(request.ecu.responseHeader, ignoreCase = true)
                        headerMatches &&
                            validLength(frame.payload, request) &&
                            Elm327Parser.matchesService(frame.payload, request.service, request.pid)
                    }?.payload
                }
                finalData = payload?.let { extractData(it, request.service) }
                recordSingleTransaction(
                    service = request.service,
                    pid = request.pid,
                    command = fallbackCommand,
                    result = currentResult,
                    ecu = request.ecu,
                    raw = raw,
                    dataPresent = finalData != null,
                    kind = singleKind(request.service, request.pid),
                    critical = isCritical(request.service, request.pid),
                    keyOverride = key,
                )
                val criticalRetry = adaptiveAtst?.consumeCriticalRetry(key) == true
                if (finalData != null ||
                    attempt >= 1 ||
                    !criticalRetry ||
                    channelLost
                ) {
                    break
                }
                attempt++
                applyPendingAtstLocked()
                currentResult = executeLocked(fallbackCommand, timeoutMs, fallbackMeta)
            }
            ObdResponse(request, finalData)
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
        if (channelLost) return
        val step = adaptive.takePendingStep() ?: return
        applyAtstLocked(step)
    }

    private suspend fun applyAtstLocked(step: AtstStep) {
        val result = executeLocked(
            command = "ATST ${step.code}",
            timeoutMs = 1200L,
            meta = LogMeta(
                description = "AT: таймаут ответа ST=${step.code}",
                readKind = LogEntry.ReadKind.AT,
            ),
        )
        val ok = confirmedOk("ATST ${step.code}", result.getOrNull())
        adaptiveAtst?.onAtstCommandResult(step, ok)
        if (!ok) {
            markChannelLost("ATST ${step.code}: нет подтверждения OK")
        }
    }

    /** Передаёт контроллеру ATST результат одиночной диагностической транзакции. */
    private suspend fun recordSingleTransaction(
        service: Int,
        pid: Int,
        command: String,
        result: Result<String>,
        raw: String?,
        dataPresent: Boolean,
        kind: AtstTransactionKind,
        critical: Boolean,
        ecu: ObdEcu = ObdEcu.ECM,
        errorOverride: AtstError? = null,
        keyOverride: String? = null,
    ) {
        if (lastDiagnosticCommand != command) return
        val error = errorOverride ?: classifyError(result, raw, dataPresent, service, pid, ecu)
        val success = error == AtstError.NONE
        recordOutcome(command, error, raw)
        if (channelLost) return
        val adaptive = adaptiveAtst ?: return
        adaptive.onTransaction(
            AtstTransaction(
                key = keyOverride ?: requestKey(service, pid),
                kind = kind,
                success = success,
                error = error,
                multi = false,
                critical = critical,
                fullResponse = dataPresent,
                service = service,
            ),
        )
        applyPendingAtstLocked()
    }

    private fun recordOutcome(command: String, error: AtstError, raw: String?, expectedMessages: Int = 1) {
        if (lastDiagnosticCommand != command) return
        lastDiagnosticCommand = null
        val extras = if (error == AtstError.NONE && raw != null) {
            (Elm327Parser.parseMessagePayloads(raw, headerLength).size - expectedMessages).coerceAtLeast(0)
        } else 0
        metrics.record(command, lastAppliedMs, lastDurationMs, error, extras)
        if (error != AtstError.NONE) {
            onLog(LogEvent(direction = LogEntry.Direction.INFO, text = "Проверка $command: $error"))
        }
    }

    private fun recordMulti(
        command: String,
        result: Result<String>,
        ecu: ObdEcu,
        chunk: List<ObdRequest>,
        extracted: Map<ObdRequest, ByteArray>,
    ): AtstError {
        val first = chunk.first()
        val error = if (extracted.isNotEmpty() && extracted.size < chunk.size) {
            AtstError.INCOMPLETE_DATA
        } else {
            classifyError(result, result.getOrNull(), extracted.isNotEmpty(), first.service, first.pid, ecu)
        }
        val expected = if (first.service == 0x01) 1 else chunk.size
        recordOutcome(command, error, result.getOrNull(), expected)
        return error
    }

    private fun classifyError(
        result: Result<String>,
        raw: String?,
        dataPresent: Boolean,
        service: Int,
        pid: Int,
        ecu: ObdEcu,
    ): AtstError {
        if (result.isSuccess && dataPresent) return AtstError.NONE
        transportFailure?.let { return it }
        val upper = (raw ?: result.exceptionOrNull()?.message).orEmpty().uppercase()
        return when {
            upper.isBlank() -> AtstError.NO_RESPONSE
            upper.contains("NO DATA") -> AtstError.NO_DATA
            upper.contains("NO RESPONSE") -> AtstError.NO_RESPONSE
            upper.contains("BUFFER FULL") || upper.contains("CAN ERROR") ->
                AtstError.NO_RESPONSE
            upper.contains("?") -> AtstError.COMMAND_ERROR
            result.isFailure -> AtstError.NO_RESPONSE
            else -> classifyPayload(upper, service, pid, ecu)
        }
    }

    private fun classifyPayload(raw: String, service: Int, pid: Int, ecu: ObdEcu): AtstError {
        val frames = Elm327Parser.parseMessagePayloads(raw, headerLength)
        if (frames.isEmpty()) return AtstError.INCOMPLETE_ISOTP
        val expected = frames.filter { it.header.equals(ecu.responseHeader, true) }
        if (expected.isEmpty()) return AtstError.UNEXPECTED_ECU
        val negative = expected.any {
            it.payload.size >= 3 && it.payload[0] == 0x7F.toByte() && it.payload[1] == service.toByte()
        }
        if (negative) return AtstError.NRC
        val matching = expected.filter { it.payload.firstOrNull() == (service + 0x40).toByte() }
        if (matching.isEmpty()) return AtstError.UNEXPECTED_SERVICE
        val frame = matching.firstOrNull { Elm327Parser.matchesService(it.payload, service, pid) }
            ?: return AtstError.UNEXPECTED_PID
        val size = expectedCriticalPayloadSize(service, pid)
        return if (size != null && frame.payload.size != size) {
            AtstError.INCOMPLETE_ISOTP
        } else {
            AtstError.INCOMPLETE_DATA
        }
    }

    private fun validLength(payload: ByteArray, request: ObdRequest): Boolean =
        expectedCriticalPayloadSize(request.service, request.pid)?.let { it == payload.size } ?: true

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
        lastDiagnosticCommand = null
        if (channelLost) {
            return Result.failure(IOException("Канал ELM327 не синхронизирован"))
        }
        readerError(command)?.let { return Result.failure(it) }
        if (transport.hasPendingInput()) {
            val reason = "Запоздалый ответ ELM327: команда $command не отправлена"
            trace("RX перед TX [${transport.pendingPreview().preview()}]")
            onLog(LogEvent(direction = LogEntry.Direction.ERROR, text = reason))
            markChannelLost(reason)
            return Result.failure(IOException(reason))
        }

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

        if (!command.startsWith("AT")) {
            lastDiagnosticCommand = command
            lastAppliedMs = adaptiveAtst?.appliedMs()
        }
        val startedAt = elapsedMs()
        val transportResult = try {
            transport.requestResult(command, timeoutMs)
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            TransportResult.Error(error, "")
        }
        val duration = (elapsedMs() - startedAt).coerceAtLeast(0L)
        if (transport.handedOff) readerError(command)?.let { return Result.failure(it) }
        lastDurationMs = duration
        transportFailure = when (transportResult) {
            is TransportResult.Prompt -> null
            is TransportResult.Timeout -> AtstError.HOST_TIMEOUT
            is TransportResult.Eof -> AtstError.LOST_PROMPT
            is TransportResult.Error -> AtstError.BLUETOOTH
        }

        val result: Result<String>
        val status: LogStatus
        val partial: String
        when (transportResult) {
            is TransportResult.Prompt -> {
                result = Result.success(transportResult.text)
                status = statusOf(result)
                partial = transportResult.text
            }

            is TransportResult.Timeout -> {
                markChannelLost("$command: таймаут ожидания >")
                result = Result.failure(IOException("Таймаут ELM327"))
                status = LogStatus.TIMEOUT
                partial = transportResult.partial
            }

            is TransportResult.Eof -> {
                markChannelLost("$command: соединение закрыто до получения >")
                result = Result.failure(IOException("Соединение ELM327 закрыто"))
                status = LogStatus.NO_RESPONSE
                partial = transportResult.partial
            }

            is TransportResult.Error -> {
                if (transportResult.cause is kotlinx.coroutines.CancellationException) {
                    throw transportResult.cause
                }
                val cause = transportResult.cause
                markChannelLost("$command: Bluetooth ${cause.javaClass.simpleName}: ${cause.message.orEmpty()}")
                result = Result.failure(transportResult.cause)
                status = statusOf(result)
                partial = transportResult.partial
            }
        }

        val text = result.getOrNull()?.trim()
        if (result.isSuccess && command.replace(" ", "").startsWith("ATSH", ignoreCase = true) &&
            !confirmedOk(command, text, allowSearching = true)
        ) {
            val reason = "$command: нет однозначного OK [${text.orEmpty().preview()}] >"
            onLog(
                LogEvent(
                    direction = LogEntry.Direction.ERROR,
                    text = reason,
                    durationMs = duration,
                    status = LogStatus.ERROR,
                ),
            )
            markChannelLost("$command: нет однозначного OK")
            return Result.failure(IOException(reason))
        }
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
            val suffix = partial.trim().takeIf { it.isNotEmpty() }?.let { " [partial=$it]" }.orEmpty()
            onLog(
                LogEvent(
                    direction = LogEntry.Direction.ERROR,
                    text = "$command: $message$suffix",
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

    private fun confirmedOk(command: String, response: String?, allowSearching: Boolean = false): Boolean {
        val lines = Elm327Parser.normalizeLines(response.orEmpty())
        val echo = lines.firstOrNull()?.replace(" ", "").equals(command.replace(" ", ""), true)
        val reply = (if (echo) lines.drop(1) else lines).joinToString("\n").uppercase()
        if (reply == "OK") return true
        if (!allowSearching) return false
        return when (reply) {
            "OKSEARCHING...", "SEARCHING...OK", "OK\nSEARCHING...", "SEARCHING...\nOK" -> true
            else -> false
        }
    }

    private fun markChannelLost(reason: String) {
        if (channelLost) return
        channelLossReason = reason
        channelLost = true
        onLog(
            LogEvent(
                direction = LogEntry.Direction.INFO,
                text = "Канал ELM327 не синхронизирован ($reason): требуется переподключение",
            ),
        )
        onTransportLost()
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
            if (requests.size == 1 && !validLength(payload, request)) continue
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
        return if (payload.size <= offset) null else payload.copyOfRange(offset, payload.size)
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
