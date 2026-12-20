/*
 * Основная модель представления экрана.
 * Хранит UiState и связывает UI с OBD-контроллером, движком мониторинга, репозиториями
 * настроек и истории: подписывается на состояние подключения, снимки параметров, настройки
 * и питание, управляет Bluetooth-устройствами, разрешениями, вкладками, логом и сервисом.
 */
package com.kiamonitor.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.Application
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.kiamonitor.app.data.ColdStart
import com.kiamonitor.app.data.HistoryDatabase
import com.kiamonitor.app.data.RegenEvent
import com.kiamonitor.app.data.SamplePoint
import com.kiamonitor.app.obd.AdapterInfo
import com.kiamonitor.app.obd.ConnectionPolicy
import com.kiamonitor.app.obd.ConnectionState
import com.kiamonitor.app.obd.LogEntry
import com.kiamonitor.app.obd.LogSession
import com.kiamonitor.app.obd.Mode22Registry
import com.kiamonitor.app.obd.Mode22Result
import com.kiamonitor.app.obd.Mode22Value
import com.kiamonitor.app.obd.MonitorEngine
import com.kiamonitor.app.obd.MonitorRepository
import com.kiamonitor.app.obd.MultiPidState
import com.kiamonitor.app.obd.MultiPidStatus
import com.kiamonitor.app.obd.ObdController
import com.kiamonitor.app.obd.PidReading
import com.kiamonitor.app.service.MonitorService
import com.kiamonitor.app.settings.OverlayAnchor
import com.kiamonitor.app.settings.OverlaySettings
import com.kiamonitor.app.settings.OverlaySide
import com.kiamonitor.app.settings.PowerState
import com.kiamonitor.app.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

data class BtDevice(
    val name: String,
    val address: String,
)

data class InstalledApp(
    val packageName: String,
    val label: String,
)

data class UiState(
    val tab: Int = 0,
    val permissionsGranted: Boolean = false,
    val bluetoothEnabled: Boolean = false,
    val devices: List<BtDevice> = emptyList(),
    val isDiscovering: Boolean = false,
    val isBusy: Boolean = false,
    val connection: ConnectionState = ConnectionState.Disconnected,
    val adapterInfo: AdapterInfo = AdapterInfo(),
    val supportedPids: List<Int> = emptyList(),
    val readings: Map<Int, PidReading> = emptyMap(),
    val mode22: Map<String, Mode22Value> = emptyMap(),
    val mode22UpdatedAt: Long? = null,
    val isLive: Boolean = false,
    val mode22Input: String = "22ED03",
    val mode22Result: String? = null,
    val terminalInput: String = "",
    val log: List<LogEntry> = emptyList(),
    val logRecording: Boolean = false,
    val logSessions: List<LogSession> = emptyList(),
    val message: String? = null,
    val settings: OverlaySettings = OverlaySettings(),
    val pluggedIn: Boolean = false,
    val multiPidStatus: MultiPidStatus = MultiPidStatus(),
    val overlayPermission: Boolean = false,
    val notificationPermission: Boolean = false,
    val batteryOptimizationIgnored: Boolean = false,
    val savedDeviceAddress: String? = null,
    val isStale: Boolean = true,
    val installedApps: List<InstalledApp> = emptyList(),
    val usageAccessGranted: Boolean = false,
    val regenActive: Boolean = false,
    val regenProgressPercent: Double? = null,
    val regenRemainingSeconds: Long? = null,
    val maxDpSinceRegenHpa: Double? = null,
    val regenReferenceDistanceKm: Double? = null,
    val sootSamples: List<SamplePoint> = emptyList(),
    val coldStarts: List<ColdStart> = emptyList(),
    val regenEvents: List<RegenEvent> = emptyList(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val _ui = MutableStateFlow(UiState())
    val ui = _ui.asStateFlow()

    private var discoveryReceiver: BroadcastReceiver? = null

    init {
        viewModelScope.launch {
            ObdController.state.collect { state ->
                _ui.update { it.copy(connection = state) }
                if (state is ConnectionState.Connected) {
                    _ui.update { it.copy(isStale = false) }
                    MonitorEngine.start()
                } else {
                    _ui.update { it.copy(isStale = true) }
                }
            }
        }
        viewModelScope.launch {
            ObdController.adapterInfo.collect { info ->
                _ui.update { it.copy(adapterInfo = info) }
            }
        }
        viewModelScope.launch {
            ObdController.log.collect { entries ->
                _ui.update { it.copy(log = entries) }
            }
        }
        viewModelScope.launch {
            ObdController.recording.collect { recording ->
                _ui.update { it.copy(logRecording = recording) }
            }
        }
        viewModelScope.launch {
            ObdController.logSessions.collect { sessions ->
                _ui.update { it.copy(logSessions = sessions) }
            }
        }
        viewModelScope.launch {
            MonitorRepository.snapshot.collect { snapshot ->
                _ui.update {
                    it.copy(
                        readings = snapshot.readings,
                        mode22 = snapshot.mode22,
                        isLive = snapshot.isLive,
                        mode22UpdatedAt = snapshot.updatedAt,
                        regenActive = snapshot.regenActive,
                        regenProgressPercent = snapshot.regenProgressPercent,
                        regenRemainingSeconds = snapshot.regenRemainingSeconds,
                        maxDpSinceRegenHpa = snapshot.maxDpSinceRegenHpa,
                        regenReferenceDistanceKm = snapshot.regenReferenceDistanceKm,
                    )
                }
            }
        }
        viewModelScope.launch {
            SettingsRepository.settings.collect { settings ->
                _ui.update { it.copy(settings = settings) }
            }
        }
        viewModelScope.launch {
            PowerState.plugged.collect { plugged ->
                _ui.update { it.copy(pluggedIn = plugged) }
            }
        }
        viewModelScope.launch {
            MultiPidState.status.collect { status ->
                _ui.update { it.copy(multiPidStatus = status) }
            }
        }
        viewModelScope.launch {
            var staleForMs = 0L
            while (true) {
                delay(5_000L)
                val state = _ui.value.connection
                val updatedAt = MonitorRepository.snapshot.value.updatedAt
                val fresh = updatedAt != null &&
                    System.currentTimeMillis() - updatedAt < MonitorRepository.DATA_TIMEOUT_MS
                _ui.update {
                    it.copy(isStale = state !is ConnectionState.Connected || !fresh)
                }

                if (state is ConnectionState.Connected && !fresh) {
                    staleForMs += 5_000L
                    if (staleForMs >= MonitorRepository.DATA_TIMEOUT_MS) {
                        staleForMs = 0L
                        recoverFromDataTimeout()
                    }
                } else {
                    staleForMs = 0L
                }
            }
        }
        refreshDevices()
        refreshPermissions()
        refreshSavedDevice()
        loadInstalledApps()
        loadLastKnownValues()
        if (SettingsRepository.deviceAddress == null) {
            _ui.update { it.copy(tab = 3) }
        }
    }

    /** Загружает последние сохранённые значения из истории, пока нет подключения. */
    private fun loadLastKnownValues() {
        viewModelScope.launch(Dispatchers.IO) {
            if (ObdController.state.value is ConnectionState.Connected) return@launch

            val last = HistoryDatabase.lastSample() ?: return@launch
            val values = buildList {
                last.sootG?.let { add(Mode22Value("soot_mass", "Масса сажи", it, "g")) }
                last.dpHpa?.let { add(Mode22Value("dpf_dp", "ΔP DPF", it, "hPa")) }
                last.distanceSinceRegenKm?.let {
                    add(Mode22Value("distance_since_regen", "Пробег после регенерации", it, "km"))
                }
                last.egt1C?.let { add(Mode22Value("egt1", "EGT 1", it, "°C")) }
                last.egt2C?.let { add(Mode22Value("egt2", "EGT 2", it, "°C")) }
                last.coolantC?.let { add(Mode22Value("coolant_temp", "Охлаждающая жидкость", it, "°C")) }
                last.oilC?.let { add(Mode22Value("oil_temp", "Температура масла", it, "°C")) }
                last.atfC?.let { add(Mode22Value("atf_temp", "Температура ATF", it, "°C")) }
                last.batteryCurrentA?.let { add(Mode22Value("battery_current", "Ток АКБ AMS", it, "A")) }
                last.batteryVoltageV?.let { add(Mode22Value("battery_voltage", "Напряжение АКБ AMS", it, "V")) }
                last.batterySoc?.let { add(Mode22Value("battery_soc", "SOC", it, "%")) }
                last.batterySoh?.let { add(Mode22Value("battery_soh", "SOH", it, "%")) }
                last.regenCounter?.let {
                    add(
                        Mode22Value(
                            key = "regen_counter",
                            name = "Режим",
                            value = it.toDouble(),
                            display = it.toString(),
                        ),
                    )
                }
            }

            MonitorRepository.mergeMode22(values)
            val maxDp = HistoryDatabase.maxDpSince(HistoryDatabase.lastRegenStartTs() ?: 0L)
                ?: last.dpHpa
            MonitorRepository.update {
                it.copy(
                    maxDpSinceRegenHpa = maxDp,
                    updatedAt = last.ts,
                )
            }
            _ui.update { it.copy(isStale = true) }
        }
    }

    /**
     * Переключает активную вкладку и при необходимости подгружает историю.
     *
     * @param index индекс вкладки.
     */
    fun selectTab(index: Int) {
        _ui.update { it.copy(tab = index) }
        if (index == 1 || index == 2) {
            loadHistory()
        }
        if (index == 4) {
            refreshLogSessions()
        }
    }

    /** Загружает из базы выборки сажи, холодных пусков и событий прожига. */
    fun loadHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            val samples = HistoryDatabase.samples()
            val coldStarts = HistoryDatabase.coldStarts()
            val regenEvents = HistoryDatabase.regenEvents()
            _ui.update {
                it.copy(
                    sootSamples = samples,
                    coldStarts = coldStarts,
                    regenEvents = regenEvents,
                )
            }
        }
    }

    /**
     * Возвращает набор разрешений Bluetooth, необходимых для текущей версии Android.
     *
     * @return массив запрашиваемых разрешений.
     */
    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_SCAN,
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            )
        }

    /** Перечитывает статусы разрешений: overlay, уведомления, батарея, статистика использования. */
    fun refreshPermissions() {
        val context = getApplication<Application>()
        val overlay = Settings.canDrawOverlays(context)
        val notifications = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
        val powerManager = context.getSystemService(PowerManager::class.java)
        val battery = powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        val appOps = context.getSystemService(AppOpsManager::class.java)
        val usageAccess = appOps?.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(),
            context.packageName,
        ) == AppOpsManager.MODE_ALLOWED

        _ui.update {
            it.copy(
                overlayPermission = overlay,
                notificationPermission = notifications,
                batteryOptimizationIgnored = battery,
                usageAccessGranted = usageAccess,
            )
        }
    }

    /** Обновляет сохранённый MAC-адрес адаптера в состоянии UI. */
    fun refreshSavedDevice() {
        _ui.update { it.copy(savedDeviceAddress = SettingsRepository.deviceAddress) }
    }

    /** Загружает список установленных приложений для выбора исключений. */
    fun loadInstalledApps() {
        viewModelScope.launch(Dispatchers.IO) {
            val context = getApplication<Application>()
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = runCatching {
                pm.queryIntentActivities(intent, 0)
                    .map { it.activityInfo.applicationInfo }
                    .filter { it.packageName != context.packageName }
                    .distinctBy { it.packageName }
                    .map { InstalledApp(it.packageName, pm.getApplicationLabel(it).toString()) }
                    .sortedBy { it.label.lowercase(Locale.getDefault()) }
            }.getOrDefault(emptyList())
            _ui.update { it.copy(installedApps = apps) }
        }
    }

    /**
     * Сохраняет набор пакетов-исключений, при открытии которых мониторинг приостанавливается.
     *
     * @param packages набор имён пакетов.
     */
    fun setExcludedPackages(packages: Set<String>) {
        SettingsRepository.update { it.copy(excludedPackages = packages) }
        if (packages.isNotEmpty() && _ui.value.connection is ConnectionState.Connected) {
            ensureConflictWatcher()
        }
    }

    private fun ensureConflictWatcher() {
        if (!MonitorService.isRunning && SettingsRepository.settings.value.excludedPackages.isNotEmpty()) {
            MonitorService.start(getApplication(), showOverlay = false)
        }
    }

    /** Обновляет состояние Bluetooth и список сопряжённых устройств. */
    @SuppressLint("MissingPermission")
    fun refreshDevices() {
        val granted = hasPermissions()
        val adapter = bluetoothAdapter()
        val enabled = runCatching { adapter?.isEnabled == true }.getOrDefault(false)

        if (!granted) {
            _ui.update {
                it.copy(
                    permissionsGranted = false,
                    bluetoothEnabled = enabled,
                )
            }
            return
        }

        val bonded = if (enabled) {
            runCatching {
                adapter?.bondedDevices
                    ?.map { BtDevice(it.name.orEmpty().ifBlank { "Без имени" }, it.address) }
                    .orEmpty()
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        _ui.update { state ->
            val merged = (state.devices + bonded)
                .associateBy { it.address }
                .values
                .sortedBy { it.name.lowercase(Locale.getDefault()) }
            state.copy(
                permissionsGranted = true,
                bluetoothEnabled = enabled,
                devices = merged,
            )
        }
    }

    /** Запускает поиск новых Bluetooth-устройств и регистрирует приёмник результатов. */
    @SuppressLint("MissingPermission")
    fun startDiscovery() {
        if (!hasPermissions()) {
            _ui.update { it.copy(message = "Сначала разрешите доступ к Bluetooth") }
            return
        }
        val adapter = bluetoothAdapter()
        if (adapter == null || !adapter.isEnabled) {
            _ui.update { it.copy(message = "Bluetooth выключен") }
            return
        }

        registerDiscoveryReceiver()
        val started = runCatching {
            adapter.cancelDiscovery()
            adapter.startDiscovery()
        }.getOrDefault(false)

        _ui.update {
            it.copy(
                isDiscovering = started,
                message = if (started) null else "Не удалось начать поиск устройств",
            )
        }
    }

    /**
     * Подключается к адаптеру по адресу и сохраняет его при успехе.
     *
     * @param address MAC-адрес Bluetooth-устройства.
     */
    fun connect(address: String) {
        if (!hasPermissions()) {
            _ui.update { it.copy(message = "Сначала разрешите доступ к Bluetooth") }
            return
        }

        viewModelScope.launch {
            _ui.update { it.copy(isBusy = true, message = null) }
            val adapter = bluetoothAdapter()
            val device = runCatching { adapter?.getRemoteDevice(address) }.getOrNull()

            if (device == null) {
                _ui.update {
                    it.copy(
                        isBusy = false,
                        message = "Не удалось найти устройство $address",
                    )
                }
                return@launch
            }

            ObdController.handoff.left()
            ConnectionPolicy.allowReconnectNow()
            val result = ObdController.connect(getApplication(), device)
            val info = ObdController.adapterInfo.value
            if (result.isSuccess) {
                SettingsRepository.deviceAddress = address
                ensureConflictWatcher()
            }
            _ui.update {
                it.copy(
                    isBusy = false,
                    savedDeviceAddress = SettingsRepository.deviceAddress,
                    message = when {
                        result.isFailure ->
                            "Ошибка подключения: ${result.exceptionOrNull()?.message}"
                        info.firmware.isBlank() ->
                            "Адаптер подключён, но не ответил. Проверьте зажигание и адаптер."
                        else -> null
                    },
                )
            }
        }
    }

    /** Отключает адаптер, останавливает мониторинг и перезапускает фоновый сервис при необходимости. */
    fun disconnect() {
        ConnectionPolicy.delayReconnectAfterManualDisconnect()
        MonitorEngine.stop()
        viewModelScope.launch {
            ObdController.disconnect()
            _ui.update {
                it.copy(
                    isStale = true,
                    supportedPids = emptyList(),
                    adapterInfo = AdapterInfo(),
                )
            }
        }
        val context = getApplication<Application>()
        if (!MonitorService.isRunning && SettingsRepository.deviceAddress != null) {
            MonitorService.start(context, showOverlay = false)
        }
    }

    /** Перезапускает подключение после длительного отсутствия свежих данных. */
    private fun recoverFromDataTimeout() {
        if (MonitorService.isRunning) return
        val context = getApplication<Application>()
        ConnectionPolicy.allowReconnectNow()
        MonitorEngine.stop()
        viewModelScope.launch {
            ObdController.disconnect("Истекло время ожидания данных ECU")
            _ui.update {
                it.copy(
                    isStale = true,
                    supportedPids = emptyList(),
                    adapterInfo = AdapterInfo(),
                )
            }
        }
        if (SettingsRepository.deviceAddress != null) {
            MonitorService.start(context, showOverlay = false)
        }
    }

    /** Заново инициализирует ELM327, временно останавливая мониторинг. */
    fun initialize() {
        viewModelScope.launch {
            val wasRunning = MonitorEngine.isRunning
            if (wasRunning) {
                MonitorEngine.stop()
            }
            _ui.update { it.copy(isBusy = true, message = null) }
            val result = ObdController.initialize()
            val info = result.getOrNull()
            _ui.update {
                it.copy(
                    isBusy = false,
                    message = result.exceptionOrNull()?.message ?: if (info?.firmware.isNullOrBlank()) {
                        "Адаптер не ответил на ATI. Проверьте зажигание."
                    } else {
                        null
                    },
                )
            }
            if (wasRunning && _ui.value.connection is ConnectionState.Connected) {
                MonitorEngine.start()
            }
        }
    }

    /** Запрашивает у адаптера список поддерживаемых PID Mode 01. */
    fun readSupportedPids() {
        if (_ui.value.connection !is ConnectionState.Connected) {
            _ui.update { it.copy(message = "Нет подключения") }
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(isBusy = true, message = null) }
            val pids = ObdController.readSupportedPids()
            _ui.update {
                it.copy(
                    isBusy = false,
                    supportedPids = pids,
                    message = if (pids.isEmpty()) "Адаптер не вернул список PID" else null,
                )
            }
            if (pids.isNotEmpty()) {
                refreshKeyReadings()
            }
        }
    }

    /** Выполняет разовый опрос ключевых параметров, если не идёт живой мониторинг. */
    fun refreshKeyReadings() {
        if (_ui.value.connection !is ConnectionState.Connected) return
        if (_ui.value.isLive) return

        viewModelScope.launch {
            _ui.update { it.copy(isBusy = true, message = null) }
            MonitorEngine.refreshOnce()
            _ui.update { it.copy(isBusy = false) }
        }
    }

    /**
     * Включает или выключает живой режим мониторинга.
     *
     * @param enabled требуется ли запустить мониторинг.
     */
    fun setLive(enabled: Boolean) {
        if (enabled) {
            if (_ui.value.connection !is ConnectionState.Connected) {
                _ui.update { it.copy(message = "Нет подключения") }
                return
            }
            MonitorEngine.start()
        } else {
            if (MonitorService.isRunning) {
                MonitorService.stop(getApplication())
            }
            MonitorEngine.stop()
        }
    }

    /** Возобновляет мониторинг, если адаптер подключён. */
    fun ensureMonitoring() {
        if (_ui.value.connection is ConnectionState.Connected) {
            MonitorEngine.start()
        }
    }

    /** Отправляет введённый запрос Mode 22/21 и отображает расшифрованный ответ. */
    fun probeMode22() {
        if (_ui.value.connection !is ConnectionState.Connected) {
            _ui.update { it.copy(message = "Нет подключения") }
            return
        }

        val input = _ui.value.mode22Input.trim().replace(" ", "").uppercase(Locale.US)
        if (Mode22Registry.parseRequest(input) == null) {
            _ui.update {
                it.copy(message = "Введите 4 или 6 hex-символов, например 22ED03 или 21A0")
            }
            return
        }

        viewModelScope.launch {
            _ui.update { it.copy(isBusy = true, mode22Result = "Запрос $input…") }
            val result = ObdController.probeRequest(input)
            val text = result.fold(
                onSuccess = { formatMode22(it) },
                onFailure = { "Ошибка: ${it.message}" },
            )
            result.getOrNull()?.values
                ?.takeIf { it.isNotEmpty() }
                ?.let(MonitorRepository::mergeMode22)
            _ui.update { it.copy(isBusy = false, mode22Result = text) }
        }
    }

    /** Отправляет введённую в терминал команду адаптеру. */
    fun sendTerminal() {
        val command = _ui.value.terminalInput.trim()
        if (command.isEmpty()) return
        if (_ui.value.connection !is ConnectionState.Connected) {
            _ui.update { it.copy(message = "Нет подключения") }
            return
        }

        _ui.update { it.copy(terminalInput = "") }
        viewModelScope.launch {
            val result = ObdController.sendRaw(command)
            if (result.isFailure) {
                _ui.update {
                    it.copy(message = "Ошибка: ${result.exceptionOrNull()?.message}")
                }
            }
        }
    }

    /**
     * Обновляет текст в поле терминала.
     *
     * @param value новый текст команды.
     */
    fun setTerminalInput(value: String) {
        _ui.update { it.copy(terminalInput = value) }
    }

    /**
     * Обновляет текст в поле запроса Mode 22.
     *
     * @param value новый текст запроса.
     */
    fun setMode22Input(value: String) {
        _ui.update { it.copy(mode22Input = value) }
    }

    /**
     * Меняет сторону экрана для плавающего индикатора.
     *
     * @param side выбранная сторона.
     */
    fun setOverlaySide(side: OverlaySide) {
        SettingsRepository.update { it.copy(side = side) }
    }

    /**
     * Меняет вертикальную привязку плавающего индикатора.
     *
     * @param anchor выбранная привязка.
     */
    fun setOverlayAnchor(anchor: OverlayAnchor) {
        SettingsRepository.update { it.copy(anchor = anchor) }
    }

    /**
     * Задаёт отступ индикатора от края экрана.
     *
     * @param offsetPx отступ в пикселях.
     */
    fun setOverlayOffset(offsetPx: Int) {
        SettingsRepository.update { it.copy(offsetPx = offsetPx) }
    }

    /**
     * Включает или выключает показ плавающего индикатора.
     *
     * @param enabled новое состояние.
     */
    fun setOverlayEnabled(enabled: Boolean) {
        SettingsRepository.update { it.copy(enabled = enabled) }
    }

    /**
     * Задаёт индекс байта положения селектора АКПП в ответе TCM.
     *
     * @param index индекс байта.
     */
    fun setGearByteIndex(index: Int) {
        SettingsRepository.update { it.copy(gearByteIndex = index) }
    }

    /**
     * Включает или выключает режим без экономии аккумулятора.
     *
     * @param enabled новое состояние.
     */
    fun setNoBatterySaving(enabled: Boolean) {
        SettingsRepository.update { it.copy(noBatterySaving = enabled) }
    }

    /**
     * Включает или выключает учёт состояния питания при опросе.
     *
     * @param enabled новое состояние.
     */
    fun setPowerAwareEconomy(enabled: Boolean) {
        SettingsRepository.update { it.copy(powerAwareEconomy = enabled) }
    }

    fun retestMultiPid() {
        viewModelScope.launch { ObdController.retestMulti() }
    }

    fun setMultiPid(enabled: Boolean) {
        SettingsRepository.update { it.copy(multiPid = enabled) }
    }

    /**
     * Задаёт порог температуры холодного пуска.
     *
     * @param value порог в градусах Цельсия.
     */
    fun setColdStartThreshold(value: Int) {
        SettingsRepository.update { it.copy(coldStartThresholdC = value) }
    }

    /**
     * Включает или выключает автоматический показ индикатора при начале прожига.
     *
     * @param enabled новое состояние.
     */
    fun setAutoShowOnRegen(enabled: Boolean) {
        SettingsRepository.update { it.copy(autoShowOnRegen = enabled) }
    }

    /**
     * Включает или выключает уведомление о начале прожига.
     *
     * @param enabled новое состояние.
     */
    fun setRegenStartNotification(enabled: Boolean) {
        SettingsRepository.update { it.copy(regenStartNotification = enabled) }
    }

    /**
     * Включает или выключает показ прогноза прожига.
     *
     * @param enabled новое состояние.
     */
    fun setRegenForecast(enabled: Boolean) {
        SettingsRepository.update { it.copy(regenForecast = enabled) }
    }

    /**
     * Включает или выключает автозапуск мониторинга после загрузки.
     *
     * @param enabled новое состояние.
     */
    fun setAutoStartBackground(enabled: Boolean) {
        SettingsRepository.update { it.copy(autoStartBackground = enabled) }
    }

    /**
     * Сохраняет MAC-адрес выбранного адаптера.
     *
     * @param address адрес устройства.
     */
    fun saveDeviceAddress(address: String) {
        SettingsRepository.deviceAddress = address
        _ui.update { it.copy(savedDeviceAddress = address) }
    }

    /** Очищает журнал обмена с адаптером. */
    fun clearLog() {
        ObdController.clearLog()
    }

    /** Включает или выключает запись журнала в файл; включение создаёт новую сессию. */
    fun setLogRecording(enabled: Boolean) {
        ObdController.setRecording(enabled)
    }

    /** Перечитывает список сохранённых сессий журнала. */
    fun refreshLogSessions() {
        viewModelScope.launch(Dispatchers.IO) { ObdController.refreshSessions() }
    }

    /** Экспортирует текущий буфер журнала в CSV-файл и сообщает результат. */
    fun exportLogCsv() {
        viewModelScope.launch(Dispatchers.IO) {
            val file = ObdController.exportLogCsv(getApplication())
            _ui.update {
                it.copy(message = if (file != null) "CSV: ${file.name}" else "Журнал пуст")
            }
        }
    }

    /**
     * Готовит и открывает системное окно «Поделиться» для сессии или текущего буфера.
     *
     * @param sessionId идентификатор сессии; null — текущий буфер.
     */
    fun shareLog(sessionId: String?) {
        viewModelScope.launch(Dispatchers.IO) {
            val intent = ObdController.buildShareIntent(getApplication(), sessionId)
            if (intent == null) {
                _ui.update { it.copy(message = "Не удалось подготовить лог") }
                return@launch
            }
            runCatching {
                getApplication<Application>().startActivity(
                    Intent.createChooser(intent, "Поделиться логом")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }.onFailure {
                _ui.update { it.copy(message = "Нет приложения для отправки") }
            }
        }
    }

    /** Сбрасывает текущее сообщение для snackbar. */
    fun clearMessage() {
        _ui.update { it.copy(message = null) }
    }

    /** Останавливает сервис и мониторинг и асинхронно отключает адаптер. */
    fun shutdown() {
        MonitorService.stop(getApplication())
        MonitorEngine.stop()
        ObdController.disconnectAsync()
    }

    /** Проверяет, выданы ли все необходимые разрешения Bluetooth. */
    private fun hasPermissions(): Boolean =
        requiredPermissions().all { permission ->
            ContextCompat.checkSelfPermission(
                getApplication(),
                permission,
            ) == PackageManager.PERMISSION_GRANTED
        }

    /** Возвращает системный Bluetooth-адаптер. */
    private fun bluetoothAdapter(): BluetoothAdapter? =
        getApplication<Application>()
            .getSystemService(BluetoothManager::class.java)
            ?.adapter

    /** Регистрирует приёмник результатов Bluetooth-поиска, если он ещё не создан. */
    private fun registerDiscoveryReceiver() {
        if (discoveryReceiver != null) return

        val receiver = object : BroadcastReceiver() {
            /**
             * Обрабатывает события поиска: найденное устройство добавляет в список,
             * завершение поиска снимает флаг поиска.
             */
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    BluetoothDevice.ACTION_FOUND -> {
                        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(
                                BluetoothDevice.EXTRA_DEVICE,
                                BluetoothDevice::class.java,
                            )
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                        }
                        if (device != null) {
                            addDiscovered(device)
                        }
                    }

                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                        _ui.update { it.copy(isDiscovering = false) }
                    }
                }
            }
        }

        discoveryReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
        }
        ContextCompat.registerReceiver(
            getApplication(),
            receiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    /**
     * Добавляет найденное устройство в список, если его ещё нет.
     *
     * @param device найденное Bluetooth-устройство.
     */
    @SuppressLint("MissingPermission")
    private fun addDiscovered(device: BluetoothDevice) {
        val name = runCatching { device.name }.getOrNull().orEmpty().ifBlank { "Без имени" }
        val item = BtDevice(name, device.address)
        _ui.update { state ->
            if (state.devices.any { it.address == item.address }) {
                state
            } else {
                state.copy(devices = (state.devices + item).sortedBy { it.name.lowercase(Locale.getDefault()) })
            }
        }
    }

    /**
     * Формирует читаемый текст результата запроса Mode 22/21.
     *
     * @param result результат запроса.
     * @return многострочное описание значений, ЭБУ и сырого ответа.
     */
    private fun formatMode22(result: Mode22Result): String = buildString {
        append("Команда: ${result.command}")
        if (result.title.isNotBlank()) append(" — ${result.title}")
        append("\n")

        if (!result.supported) {
            append("Нет ответа или PID не поддерживается.\n")
            append("Ответ: ${result.rawResponse.ifBlank { "—" }}")
            return@buildString
        }

        if (result.values.isNotEmpty()) {
            append("\n")
            for (value in result.values) {
                append(value.name)
                append(": ")
                append(value.display ?: value.value?.let(::formatMode22Number) ?: "—")
                if (value.unit.isNotBlank()) append(" ${value.unit}")
                append("\n")
            }
        }

        append("\nЭБУ: ")
        append(result.frames.joinToString { it.header })
        append("\n")
        for (frame in result.frames) {
            append("${frame.header}: ${frame.rawHex}\n")
        }
        if (result.note.isNotBlank()) {
            append("\n${result.note}\n")
        }
        if (result.rawResponse.isNotBlank()) {
            append("\nСырой ответ:\n${result.rawResponse}")
        }
    }

    /**
     * Форматирует число Mode 22 с нужным количеством знаков.
     *
     * @param value значение для форматирования.
     * @return строка с округлённым числом.
     */
    private fun formatMode22Number(value: Double): String {
        val format = if (kotlin.math.abs(value) >= 100.0) "%.0f" else "%.2f"
        return format.format(Locale.getDefault(), value)
    }

    /** Освобождает ресурсы при уничтожении модели: снимает приёмник и останавливает мониторинг. */
    @SuppressLint("MissingPermission")
    override fun onCleared() {
        discoveryReceiver?.let { receiver ->
            runCatching { getApplication<Application>().unregisterReceiver(receiver) }
        }
        discoveryReceiver = null
        runCatching { bluetoothAdapter()?.cancelDiscovery() }

        if (!MonitorService.isRunning) {
            MonitorEngine.stop()
            ObdController.disconnectAsync()
        }
        super.onCleared()
    }
}
