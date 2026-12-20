/*
 * Фасад OBD-слоя: единственная точка подключения к адаптеру, управления
 * состоянием соединения, чтения PID/Mode 22, обмена сырыми командами,
 * а также ведения комбинированного журнала, записи сессий и экспорта.
 */
package com.kiamonitor.app.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.core.content.FileProvider
import com.kiamonitor.app.BuildConfig
import com.kiamonitor.app.settings.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

object ObdController {

    private const val MAX_LOG_ENTRIES = 2000
    private const val LOG_PUBLISH_MS = 250L
    private const val AUTO_RECORD_DURATION_MS = 12 * 60_000L
    private const val LOG_DIR = "logs"
    private const val FILE_PROVIDER_SUFFIX = ".fileprovider"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state = _state.asStateFlow()

    private val _adapterInfo = MutableStateFlow(AdapterInfo())
    val adapterInfo = _adapterInfo.asStateFlow()

    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    val log = _log.asStateFlow()

    private val _recording = MutableStateFlow(false)
    val recording = _recording.asStateFlow()

    private val _logSessions = MutableStateFlow<List<LogSession>>(emptyList())
    val logSessions = _logSessions.asStateFlow()

    private val logLock = Any()
    private val logBuffer = ArrayDeque<LogEntry>()
    private var logDirty = false
    private val nextLogId = AtomicLong(1L)
    private val sessionStartElapsed = SystemClock.elapsedRealtime()

    private var recorder: LogRecorder? = null

    @Volatile
    private var recordingRequested = false

    @Volatile
    private var autoRecordingActive = false

    private var autoRecordJob: Job? = null

    @Volatile
    var pollMode: PollMode = PollMode.NORMAL_NETWORK

    /** Адаптивный ATST: общий для клиента, движка и UI. */
    val adaptiveAtst = AdaptiveAtstController(onLog = { addInfo(it) })

    @Volatile
    var manualDiagnostics: Boolean = false

    @Volatile
    private var transport: BluetoothSppTransport? = null
    @Volatile
    private var client: Elm327Client? = null
    private val connectionMutex = Mutex()
    private val attempts = ConnectionAttempts { SystemClock.elapsedRealtime() }
    internal val handoff = AdapterHandoff({ SystemClock.elapsedRealtime() }, ::addInfo)
    private val readyClient: Elm327Client?
        get() = client?.takeIf {
            _state.value is ConnectionState.Connected && !it.isChannelLost() && handoff.pause() == null
        }

    internal suspend fun applyHandoff() {
        val active = transport
        val pause = handoff.pause()
        if (pause != null) {
            if (active != null) {
                addInfo("Освобождение ELM327 для ${pause.app}")
                active.interruptForHandoff()
            }
        } else if (_state.value !is ConnectionState.Paused) {
            return
        }
        connectionMutex.withLock {
            val current = handoff.pause()
            if (current != null) {
                if (transport != null) {
                    disconnectLocked()
                }
                _state.value = current
            } else if (_state.value is ConnectionState.Paused) {
                _state.value = ConnectionState.Disconnected
            }
        }
    }

    internal suspend fun withPollSession(session: ConnectionState.Connected, block: suspend () -> Unit) {
        connectionMutex.withLock {
            if (_state.value === session && readyClient != null) block()
        }
    }

    suspend fun retestMulti() = connectionMutex.withLock {
        readyClient?.resetMulti()
    }

    suspend fun awaitRetry(failure: ConnectionState.Failed): Boolean {
        val seconds = minOf(30, 2 * failure.attempt)
        addInfo("Повтор №${failure.attempt + 1} через $seconds с: ${failure.message}")
        var shown = failure
        try {
            for (left in seconds downTo 1) {
                if (handoff.pause() != null) return false
                val next = failure.copy(retrySeconds = left)
                if (!_state.compareAndSet(shown, next)) return false
                shown = next
                delay(1000L)
            }
            return _state.value == shown
        } finally {
            _state.compareAndSet(shown, failure)
        }
    }

    fun atstSummary(): String? = client?.metrics?.summary()

    /** Готовит каталог журнала и запускает публикацию накопленных записей в UI. */
    @Synchronized
    fun init(context: Context) {
        if (recorder != null) return
        val app = context.applicationContext
        val baseDir = app.getExternalFilesDir(null) ?: app.filesDir
        recorder = LogRecorder(File(baseDir, LOG_DIR)) { message ->
            _recording.value = false
            recordingRequested = false
            addError(message)
        }
        scope.launch {
            while (isActive) {
                delay(LOG_PUBLISH_MS)
                publishLog()
            }
        }
        scope.launch { refreshSessions() }
        scope.launch {
            adaptiveAtst.status.collect { status ->
                val connected = _state.value is ConnectionState.Connected
                _adapterInfo.value = _adapterInfo.value.copy(
                    atstMs = if (connected) status.appliedMs else null,
                )
            }
        }
    }

    /** Подключается к Bluetooth-устройству, создаёт клиент ELM327 и выполняет инициализацию. */
    @SuppressLint("MissingPermission")
    suspend fun connect(context: Context, device: BluetoothDevice, automatic: Boolean = false): Result<Unit> =
        connectionMutex.withLock {
            if (!handoff.allow(automatic)) {
                return@withLock Result.failure(IOException("ELM327 зарезервирован для программы-исключения"))
            }
            val connected = _state.value as? ConnectionState.Connected
            if (connected != null && (automatic || connected.address == device.address)) {
                return@withLock Result.success(Unit)
            }
            if (automatic && ConnectionPolicy.reconnectNotBefore > System.currentTimeMillis()) {
                return@withLock Result.failure(IOException("Автоподключение отложено"))
            }
            try {
                val result = connectLocked(context, device, automatic)
                if (automatic) handoff.completed(result.isSuccess)
                handoff.pause()?.let { _state.value = it }
                result
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { disconnectLocked() }
                throw cancelled
            }
        }

    @SuppressLint("MissingPermission")
    private suspend fun connectLocked(context: Context, device: BluetoothDevice, automatic: Boolean): Result<Unit> {
        val previous = (_state.value as? ConnectionState.Failed)?.message
        if (transport != null) disconnectLocked()
        val progress = ConnectionState.Connecting("Подключение Bluetooth", attempts.begin(), previous)
        _state.value = progress
        val source = if (automatic) "авто" else "вручную"
        addInfo("Подключение к ${device.address}, $source, попытка №${progress.attempt}")

        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return fail("Bluetooth недоступен")

        val candidate = BluetoothSppTransport(adapter)
        transport = candidate
        if (handoff.pause() != null) {
            transport = null
            return Result.failure(IOException("Подключение остановлено для программы-исключения"))
        }
        val result = candidate.connect(device)
        if (result.isFailure) {
            transport = null
            if (candidate.handedOff) return Result.failure(IOException("ELM327 освобождён для программы-исключения"))
            val message = result.exceptionOrNull()?.message ?: "Не удалось подключиться"
            return fail(message)
        }

        val prefs = context.applicationContext.getSharedPreferences("multi_pid", Context.MODE_PRIVATE)
        val multi = MultiPidState.attach(device.address, prefs.getString("last_adapter", null), ::addInfo) {
            prefs.edit().putString("last_adapter", it).apply()
        }
        addInfo("Multi-PID при подключении: 01=${multi.mode01} 21=${multi.mode21} 22=${multi.mode22}")
        client = Elm327Client(
            transport = candidate,
            onLog = { event -> logEvent(event) },
            adaptiveAtst = adaptiveAtst,
            onTransportLost = {
                scope.launch {
                    connectionMutex.withLock {
                        if (transport === candidate && handoff.pause() == null) {
                            disconnectLocked(client?.channelLossReason ?: "Потеря связи с ELM327")
                        }
                    }
                }
            },
        )

        val name = runCatching { device.name }.getOrNull().orEmpty().ifBlank { "ELM327" }

        return initializeLocked(progress, ConnectionState.Connected(name, device.address)).map { Unit }
    }

    /** Повторно инициализирует ELM327 и обновляет информацию об адаптере. */
    suspend fun initialize(): Result<AdapterInfo> = connectionMutex.withLock {
        val connected = _state.value as? ConnectionState.Connected
            ?: return@withLock Result.failure(IllegalStateException("Нет подключения"))
        try {
            initializeLocked(ConnectionState.Connecting("Инициализация ELM327", 1), connected)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { disconnectLocked() }
            throw cancelled
        }
    }

    private suspend fun initializeLocked(
        progress: ConnectionState.Connecting,
        connected: ConnectionState.Connected,
    ): Result<AdapterInfo> {
        val current = client ?: return Result.failure(IllegalStateException("Нет подключения"))
        _state.value = progress.copy(stage = "Инициализация ELM327")
        addInfo("Инициализация ELM327, connection=${current.connectionId}")

        return catchingCancellation {
            val info = current.initialize()
            if (current.isChannelLost()) throw IOException(current.channelLossReason)
            _state.value = progress.copy(stage = "Проверка связи с ECM")
            val verified = current.verifyEcm(info)
            if (handoff.pause() != null) throw IOException("Подключение прервано для программы-исключения")
            verified
        }
            .onSuccess { info ->
                _adapterInfo.value = info.copy(
                    atstMs = adaptiveAtst.status.value.appliedMs,
                )
                addInfo(
                    if (info.firmware.isBlank()) {
                        "Адаптер не ответил на ATI"
                    } else {
                        "Адаптер: ${info.firmware}"
                    },
                )
                if (_recording.value) {
                    recorder?.appendComment("# adapter=${info.firmware} | protocol=${info.protocol}")
                }
                attempts.ready()
                _state.value = connected.copy(session = current.connectionId)
                addInfo("Соединение установлено, ECM готов, connection=${current.connectionId}")
            }
            .onFailure { error ->
                disconnectLocked(current.channelLossReason ?: error.message ?: "Ошибка инициализации ELM327")
            }
    }

    /** Закрывает транспорт, сбрасывает состояние соединения и информацию об адаптере. */
    suspend fun disconnect(reason: String? = null) = connectionMutex.withLock { disconnectLocked(reason) }

    private suspend fun disconnectLocked(reason: String? = null) {
        val pause = handoff.pause()
        if (pause != null) {
            attempts.reset()
            _state.value = pause
        } else if (reason == null) {
            attempts.reset()
            _state.value = ConnectionState.Disconnected
        } else {
            _state.value = attempts.failed(reason)
            addError("Разрыв соединения: $reason")
        }
        client?.finishSession()?.let { addInfo("Итог соединения: $it") }
        val wasConnected = transport != null
        catchingCancellation { transport?.disconnect() }
        transport = null
        client = null
        adaptiveAtst.onDisconnected()
        _adapterInfo.value = AdapterInfo()
        if (wasConnected) {
            addInfo("Отключено")
        }
    }

    /** Запускает отключение в фоновой корутине без ожидания результата. */
    fun disconnectAsync() {
        scope.launch { disconnect() }
    }

    /** Читает и декодирует стандартный PID Mode 01, возвращая null при отсутствии данных или соединения. */
    suspend fun readPid(pid: Int): PidReading? {
        val current = readyClient ?: return null
        val data = catchingCancellation { current.queryMode01(pid) }.getOrNull() ?: return null
        return PidReading(
            pid = pid,
            name = PidRegistry.displayName(pid),
            value = PidRegistry.decode(pid, data),
            unit = PidRegistry.displayUnit(pid),
            rawHex = Elm327Parser.bytesToHex(data),
        )
    }

    /** Возвращает список поддерживаемых адаптером PID и логирует их количество. */
    suspend fun readSupportedPids(): List<Int> {
        val current = readyClient ?: return emptyList()
        val pids = catchingCancellation { current.readSupportedPids() }
            .getOrDefault(emptyList())
        addInfo("Поддерживаемые PID: ${pids.size}")
        return pids
    }

    /** Читает Mode 21/22 по определению PID; null, если нет соединения или ответа. */
    suspend fun readMode22(
        definition: Mode22PidDefinition,
        probe: Boolean = false,
    ): Mode22Result? {
        val current = readyClient ?: return null
        return catchingCancellation {
            current.readMode22(definition, probe = probe).getOrNull()
        }.getOrNull()
    }

    /** Читает логические запросы одиночным или multi-PID обменом. */
    suspend fun readMulti(requests: List<ObdRequest>): List<ObdResponse> {
        if (requests.isEmpty()) return emptyList()
        val current = readyClient ?: return requests.map { ObdResponse(it, null) }
        val result = catchingCancellation { current.queryMulti(requests) }.getOrNull()
        return result?.takeIf { current === readyClient } ?: requests.map { ObdResponse(it, null) }
    }

    /** Отправляет произвольный hex-запрос Mode 21/22 и возвращает разобранный результат. */
    suspend fun probeRequest(input: String): Result<Mode22Result> {
        val current = readyClient ?: return Result.failure(IllegalStateException("Нет подключения"))
        manualDiagnostics = true
        return try {
            current.probeRequest(input)
        } finally {
            manualDiagnostics = false
        }
    }

    /** Отправляет произвольную строковую команду адаптеру и возвращает его ответ. */
    suspend fun sendRaw(command: String): Result<String> {
        val current = readyClient ?: return Result.failure(IllegalStateException("Нет подключения"))
        manualDiagnostics = true
        return try {
            current.sendRaw(command)
        } finally {
            manualDiagnostics = false
        }
    }

    /** Очищает буфер журнала; запись в файл при этом продолжается. */
    fun clearLog() {
        synchronized(logLock) {
            logBuffer.clear()
            logDirty = false
        }
        _log.value = emptyList()
        addInfo("Буфер очищен")
    }

    /**
     * Включает или выключает запись журнала в файл; включение всегда создаёт новую сессию.
     *
     * @param enabled требуемое состояние записи.
     * @param automatic true — вызов из автозаписи первых минут, не отменяющий таймер.
     */
    @Synchronized
    fun setRecording(enabled: Boolean, automatic: Boolean = false) {
        if (!automatic) {
            autoRecordingActive = false
            autoRecordJob?.cancel()
            autoRecordJob = null
        }
        if (enabled == recordingRequested) return
        val logRecorder = recorder
        if (logRecorder == null) {
            addError("Запись недоступна: нет каталога логов")
            return
        }

        recordingRequested = enabled
        if (enabled) {
            scope.launch {
                val result = logRecorder.startSession(
                    now = System.currentTimeMillis(),
                    version = BuildConfig.VERSION_NAME,
                    header = headerLines(),
                )
                if (!recordingRequested) {
                    runCatching { logRecorder.stopSession() }
                    refreshSessions()
                    return@launch
                }
                result
                    .onSuccess { sessionId ->
                        _recording.value = true
                        addInfo("Запись лога включена: $sessionId")
                        refreshSessions()
                    }
                    .onFailure { error ->
                        recordingRequested = false
                        addError("Не удалось включить запись: ${error.message ?: "ошибка"}")
                    }
            }
        } else {
            addInfo("Запись лога выключена")
            _recording.value = false
            scope.launch {
                logRecorder.stopSession()
                refreshSessions()
            }
        }
    }

    /**
     * Запускает автоматическую запись лога на первые минуты после старта процесса.
     * Если пользователь сам включил запись раньше, автозапись не вмешивается.
     *
     * @param durationMs длительность автозаписи.
     */
    @Synchronized
    fun startAutoRecording(durationMs: Long = AUTO_RECORD_DURATION_MS) {
        if (autoRecordingActive || recordingRequested) return
        autoRecordingActive = true
        setRecording(true, automatic = true)
        autoRecordJob?.cancel()
        autoRecordJob = scope.launch {
            delay(durationMs)
            if (autoRecordingActive) {
                autoRecordingActive = false
                setRecording(false, automatic = true)
            }
        }
    }

    /** Перечитывает список сохранённых сессий журнала. */
    fun refreshSessions() {
        val logRecorder = recorder ?: return
        _logSessions.value = logRecorder.sessions()
    }

    /** Выгружает буфер журнала в CSV-файл и возвращает файл или null при ошибке. */
    fun exportLogCsv(context: Context): File? {
        val entries = currentEntries()
        if (entries.isEmpty()) return null

        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(baseDir, LOG_DIR).apply { mkdirs() }
        val stamp = CombinedLogFormatter.sessionStamp(System.currentTimeMillis())
        val file = File(dir, "kia-monitor-$stamp.csv")

        return runCatching {
            file.bufferedWriter(Charsets.UTF_8).use { writer ->
                writer.write(CombinedLogFormatter.csvHeader())
                writer.write("\n")
                entries.forEach { entry ->
                    writer.write(CombinedLogFormatter.csvRow(entry))
                    writer.write("\n")
                }
            }
            file
        }.getOrNull()
    }

    /**
     * Готовит intent «Поделиться» для выбранной сессии или текущего буфера.
     *
     * @param sessionId идентификатор сессии из [logSessions]; null — текущий буфер.
     * @return intent с файлом через FileProvider или null при ошибке.
     */
    suspend fun buildShareIntent(context: Context, sessionId: String?): Intent? {
        val logRecorder = recorder ?: return null
        val entries = currentEntries()

        val file = if (sessionId == null) {
            if (entries.isEmpty()) return null
            logRecorder.exportBuffer(
                CombinedLogFormatter.formatSession(entries, bufferHeader()),
            ).getOrNull()
        } else {
            val session = logRecorder.sessions().firstOrNull { it.id == sessionId } ?: return null
            logRecorder.combine(session).getOrNull()
        } ?: return null

        val uri = runCatching {
            FileProvider.getUriForFile(
                context,
                context.packageName + FILE_PROVIDER_SUFFIX,
                file,
            )
        }.getOrNull() ?: return null

        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /** Преобразует событие клиента ELM327 в запись журнала. */
    private fun logEvent(event: LogEvent) {
        appendEntry(
            newEntry(
                direction = event.direction,
                text = event.text,
                durationMs = event.durationMs,
                description = event.description,
                status = event.status,
                service = event.service,
                pids = event.pids,
                ecu = event.ecu,
                readKind = event.readKind,
            ),
        )
    }

    /** Добавляет информационное событие в журнал. */
    fun addInfo(text: String) {
        if (text.isBlank()) return
        appendEntry(newEntry(LogEntry.Direction.INFO, text))
    }

    /** Добавляет событие ошибки в журнал. */
    fun addError(text: String) {
        if (text.isBlank()) return
        appendEntry(newEntry(LogEntry.Direction.ERROR, text))
    }

    /** Добавляет паузу между блоками опроса с запланированной длительностью. */
    fun addPause(durationMs: Long, mode: PollMode) {
        appendEntry(
            newEntry(
                direction = LogEntry.Direction.PAUSE,
                text = mode.name,
                durationMs = durationMs,
            ),
        )
    }

    private fun newEntry(
        direction: LogEntry.Direction,
        text: String,
        durationMs: Long? = null,
        description: String = "",
        status: LogStatus? = null,
        service: Int? = null,
        pids: List<Int> = emptyList(),
        ecu: String = "",
        readKind: LogEntry.ReadKind? = null,
    ): LogEntry = LogEntry(
        timestamp = System.currentTimeMillis(),
        direction = direction,
        text = text,
        elapsedMs = SystemClock.elapsedRealtime() - sessionStartElapsed,
        durationMs = durationMs,
        description = description,
        status = status,
        service = service,
        pids = pids,
        ecu = ecu,
        readKind = readKind,
        mode = pollMode,
        id = nextLogId.getAndIncrement(),
    )

    private fun appendEntry(entry: LogEntry) {
        synchronized(logLock) {
            logBuffer += entry
            while (logBuffer.size > MAX_LOG_ENTRIES) {
                logBuffer.removeFirst()
            }
            logDirty = true
        }
        if (_recording.value) recorder?.append(entry)
    }

    private fun publishLog() {
        val snapshot = synchronized(logLock) {
            if (!logDirty) return
            logDirty = false
            logBuffer.toList()
        }
        _log.value = snapshot
    }

    private fun currentEntries(): List<LogEntry> = synchronized(logLock) { logBuffer.toList() }

    private fun headerLines(): List<String> {
        val info = _adapterInfo.value
        val settings = SettingsRepository.settings.value
        val lines = mutableListOf<String>()
        val multi = MultiPidState.status.value
        lines += "# poll net=${PollScheduler.NETWORK_INTERVAL_MS}ms " +
            "battery=${PollScheduler.BATTERY_INTERVAL_MS}ms " +
            "regen=${PollScheduler.REGEN_INTERVAL_MS}ms | " +
            "multiPid=${if (settings.multiPid) "on" else "off"} " +
            "mode01=${multi.mode01} mode21=${multi.mode21} mode22=${multi.mode22}"
        val adapter = listOfNotNull(
            info.firmware.takeIf { it.isNotBlank() }?.let { "adapter=$it" },
            info.protocol.takeIf { it.isNotBlank() }?.let { "protocol=$it" },
            info.voltage?.let { "voltage=${"%.1f".format(Locale.US, it)}V" },
        )
        if (adapter.isNotEmpty()) {
            lines += "# " + adapter.joinToString(" | ")
        }
        return lines
    }

    private fun bufferHeader(): List<String> = listOf(
        "# ${CombinedLogFormatter.FORMAT_HEADER} | KIA Monitor ${BuildConfig.VERSION_NAME} | " +
            CombinedLogFormatter.formatDateTime(System.currentTimeMillis()),
        "# buffer export",
    ) + headerLines()

    /** Выполняет блок, пробрасывая CancellationException и превращая прочие исключения в Result.failure. */
    private suspend fun <T> catchingCancellation(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }

    /** Переводит состояние в Failed, пишет ошибку в журнал и возвращает failure. */
    private fun fail(message: String): Result<Unit> {
        _state.value = attempts.failed(message)
        addError(message)
        return Result.failure(IllegalStateException(message))
    }
}
