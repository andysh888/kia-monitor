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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

object ObdController {

    private const val MAX_LOG_ENTRIES = 2000
    private const val LOG_PUBLISH_MS = 250L
    private const val AUTO_RECORD_DURATION_MS = 5 * 60_000L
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

    private var transport: BluetoothSppTransport? = null
    private var client: Elm327Client? = null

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
                    atstMs = if (connected) status.confirmedMs else null,
                )
            }
        }
    }

    /** Подключается к Bluetooth-устройству, создаёт клиент ELM327 и выполняет инициализацию. */
    @SuppressLint("MissingPermission")
    suspend fun connect(context: Context, device: BluetoothDevice): Result<Unit> {
        disconnect()
        _state.value = ConnectionState.Connecting
        addInfo("Подключение к ${device.address}")

        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return fail("Bluetooth недоступен")

        val candidate = BluetoothSppTransport(adapter)
        val result = candidate.connect(device)
        if (result.isFailure) {
            val message = result.exceptionOrNull()?.message ?: "Не удалось подключиться"
            _state.value = ConnectionState.Failed(message)
            addError(message)
            return result
        }

        transport = candidate
        client = Elm327Client(
            transport = candidate,
            onLog = { event -> logEvent(event) },
            adaptiveAtst = adaptiveAtst,
        )

        val name = runCatching { device.name }.getOrNull().orEmpty().ifBlank { "ELM327" }

        initialize()

        _state.value = ConnectionState.Connected(name, device.address)
        addInfo("Соединение установлено")

        return Result.success(Unit)
    }

    /** Повторно инициализирует ELM327 и обновляет информацию об адаптере. */
    suspend fun initialize(): Result<AdapterInfo> {
        val current = client ?: return Result.failure(IllegalStateException("Нет подключения"))
        addInfo("Инициализация ELM327")

        return catchingCancellation { current.initialize() }
            .onSuccess { info ->
                _adapterInfo.value = info.copy(
                    atstMs = adaptiveAtst.status.value.confirmedMs,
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
            }
            .onFailure { error ->
                addError("Инициализация: ${error.message ?: error.javaClass.simpleName}")
            }
    }

    /** Закрывает транспорт, сбрасывает состояние соединения и информацию об адаптере. */
    suspend fun disconnect() {
        val wasConnected = transport != null
        runCatching { transport?.disconnect() }
        transport = null
        client = null
        adaptiveAtst.onDisconnected()
        _state.value = ConnectionState.Disconnected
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
        val current = client ?: return null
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
        val current = client ?: return emptyList()
        val pids = catchingCancellation { current.readSupportedPids() }
            .getOrDefault(emptyList())
        addInfo("Поддерживаемые PID: ${pids.size}")
        return pids
    }

    /** Читает Mode 21/22 по определению PID; null, если нет соединения или ответа. */
    suspend fun readMode22(definition: Mode22PidDefinition): Mode22Result? {
        val current = client ?: return null
        return catchingCancellation { current.readMode22(definition).getOrNull() }.getOrNull()
    }

    /** Читает логические запросы одиночным или multi-PID обменом. */
    suspend fun readMulti(requests: List<ObdRequest>): List<ObdResponse> {
        if (requests.isEmpty()) return emptyList()
        val current = client ?: return requests.map { ObdResponse(it, null) }
        return catchingCancellation { current.queryMulti(requests) }
            .getOrDefault(requests.map { ObdResponse(it, null) })
    }

    /** Отправляет произвольный hex-запрос Mode 21/22 и возвращает разобранный результат. */
    suspend fun probeRequest(input: String): Result<Mode22Result> {
        val current = client ?: return Result.failure(IllegalStateException("Нет подключения"))
        manualDiagnostics = true
        return try {
            current.probeRequest(input)
        } finally {
            manualDiagnostics = false
        }
    }

    /** Отправляет произвольную строковую команду адаптеру и возвращает его ответ. */
    suspend fun sendRaw(command: String): Result<String> {
        val current = client ?: return Result.failure(IllegalStateException("Нет подключения"))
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
        _state.value = ConnectionState.Failed(message)
        addError(message)
        return Result.failure(IllegalStateException(message))
    }
}
