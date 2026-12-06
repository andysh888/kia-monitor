package com.kiamonitor.app.obd

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ObdController {

    private const val MAX_LOG_ENTRIES = 500

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state = _state.asStateFlow()

    private val _adapterInfo = MutableStateFlow(AdapterInfo())
    val adapterInfo = _adapterInfo.asStateFlow()

    private val _log = MutableStateFlow<List<LogEntry>>(emptyList())
    val log = _log.asStateFlow()

    private var transport: BluetoothSppTransport? = null
    private var client: Elm327Client? = null

    @SuppressLint("MissingPermission")
    suspend fun connect(context: Context, device: BluetoothDevice): Result<Unit> {
        disconnect()
        _state.value = ConnectionState.Connecting
        addLog(LogEntry.Direction.INFO, "Подключение к ${device.address}")

        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return fail("Bluetooth недоступен")

        val candidate = BluetoothSppTransport(adapter)
        val result = candidate.connect(device)
        if (result.isFailure) {
            val message = result.exceptionOrNull()?.message ?: "Не удалось подключиться"
            _state.value = ConnectionState.Failed(message)
            addLog(LogEntry.Direction.ERROR, message)
            return result
        }

        transport = candidate
        client = Elm327Client(candidate) { direction, text -> addLog(direction, text) }

        val name = runCatching { device.name }.getOrNull().orEmpty().ifBlank { "ELM327" }

        initialize()

        _state.value = ConnectionState.Connected(name, device.address)
        addLog(LogEntry.Direction.INFO, "Соединение установлено")

        return Result.success(Unit)
    }

    suspend fun initialize(): Result<AdapterInfo> {
        val current = client ?: return Result.failure(IllegalStateException("Нет подключения"))
        addLog(LogEntry.Direction.INFO, "Инициализация ELM327")

        return catchingCancellation { current.initialize() }
            .onSuccess { info ->
                _adapterInfo.value = info
                addLog(
                    LogEntry.Direction.INFO,
                    if (info.firmware.isBlank()) {
                        "Адаптер не ответил на ATI"
                    } else {
                        "Адаптер: ${info.firmware}"
                    },
                )
            }
            .onFailure { error ->
                addLog(
                    LogEntry.Direction.ERROR,
                    "Инициализация: ${error.message ?: error.javaClass.simpleName}",
                )
            }
    }

    suspend fun disconnect() {
        val wasConnected = transport != null
        runCatching { transport?.disconnect() }
        transport = null
        client = null
        _state.value = ConnectionState.Disconnected
        _adapterInfo.value = AdapterInfo()
        if (wasConnected) {
            addLog(LogEntry.Direction.INFO, "Отключено")
        }
    }

    fun disconnectAsync() {
        scope.launch { disconnect() }
    }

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

    suspend fun readSupportedPids(): List<Int> {
        val current = client ?: return emptyList()
        val pids = catchingCancellation { current.readSupportedPids() }
            .getOrDefault(emptyList())
        addLog(LogEntry.Direction.INFO, "Поддерживаемые PID: ${pids.size}")
        return pids
    }

    suspend fun readMode22(definition: Mode22PidDefinition): Mode22Result? {
        val current = client ?: return null
        return catchingCancellation { current.readMode22(definition).getOrNull() }.getOrNull()
    }

    suspend fun probeRequest(input: String): Result<Mode22Result> {
        val current = client ?: return Result.failure(IllegalStateException("Нет подключения"))
        return current.probeRequest(input)
    }

    suspend fun sendRaw(command: String): Result<String> {
        val current = client ?: return Result.failure(IllegalStateException("Нет подключения"))
        return current.sendRaw(command)
    }

    fun clearLog() {
        _log.value = emptyList()
    }

    fun exportLogCsv(context: Context): File? {
        val entries = _log.value
        if (entries.isEmpty()) return null

        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(baseDir, "logs").apply { mkdirs() }
        val timestamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "kia-monitor-$timestamp.csv")
        val isoTime = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US)

        file.bufferedWriter(Charsets.UTF_8).use { writer ->
            writer.write("timestamp,time,direction,text\n")
            for (entry in entries) {
                val csvText = entry.text
                    .replace("\r", "")
                    .replace("\n", "\\n")
                    .replace("\"", "\"\"")
                writer.write("${entry.timestamp},${isoTime.format(Date(entry.timestamp))},${entry.direction},\"$csvText\"\n")
            }
        }

        return file
    }

    private fun addLog(direction: LogEntry.Direction, text: String) {
        if (text.isBlank()) return
        val entry = LogEntry(System.currentTimeMillis(), direction, text)
        _log.update { (it + entry).takeLast(MAX_LOG_ENTRIES) }
    }

    private suspend fun <T> catchingCancellation(block: suspend () -> T): Result<T> =
        try {
            Result.success(block())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Result.failure(error)
        }

    private fun fail(message: String): Result<Unit> {
        _state.value = ConnectionState.Failed(message)
        addLog(LogEntry.Direction.ERROR, message)
        return Result.failure(IllegalStateException(message))
    }
}
