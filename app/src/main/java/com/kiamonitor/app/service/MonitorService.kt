/*
 * Foreground-сервис фонового мониторинга DPF.
 * Управляет подключением к OBD-адаптеру, переподключением, оповещениями о прожиге
 * на стоянке, плавающим оверлеем и конфликтами с исключёнными приложениями.
 */
package com.kiamonitor.app.service

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Process
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.kiamonitor.app.MainActivity
import com.kiamonitor.app.R
import com.kiamonitor.app.alert.AlertPlayer
import com.kiamonitor.app.data.HistoryDatabase
import com.kiamonitor.app.obd.ConnectionPolicy
import com.kiamonitor.app.obd.ConnectionState
import com.kiamonitor.app.obd.MonitorEngine
import com.kiamonitor.app.obd.MonitorRepository
import com.kiamonitor.app.obd.MonitorSnapshot
import com.kiamonitor.app.obd.ObdController
import com.kiamonitor.app.overlay.OverlayController
import com.kiamonitor.app.overlay.OverlayPreviewState
import com.kiamonitor.app.settings.OverlaySettings
import com.kiamonitor.app.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class MonitorService : Service() {

    companion object {
        private const val CHANNEL_ID = "monitor"
        private const val ALERT_CHANNEL_ID = "regen_alerts"
        private const val NOTIFICATION_ID = 42
        private const val ALERT_NOTIFICATION_ID = 43
        private const val ALERT_REPEAT_MS = 60_000L
        private const val OVERLAY_PREVIEW_MS = 5_000L
        const val ACTION_START = "com.kiamonitor.app.action.START"
        const val ACTION_STOP = "com.kiamonitor.app.action.STOP"
        const val EXTRA_OVERLAY = "show_overlay"

        @Volatile
        var isRunning: Boolean = false
            private set

        /** Запускает сервис как foreground с параметром видимости оверлея. */
        fun start(context: Context, showOverlay: Boolean = true) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MonitorService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_OVERLAY, showOverlay),
            )
        }

        /** Останавливает сервис. */
        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connectionJob: Job? = null
    private var alertJob: Job? = null
    private var alertRepeatJob: Job? = null
    private var overlayVisibilityJob: Job? = null
    private var conflictJob: Job? = null
    private var overlay: OverlayController? = null
    private var overlayRequested: Boolean? = null
    @Volatile
    private var alertActive = false

    @Volatile
    private var lastAlertAt = 0L

    @Volatile
    private var lastSoundAt = 0L

    @Volatile
    private var wasRegenActive = false

    private val conflictMutex = Mutex()
    private var lastForeground: String? = null
    private var lastEventTime = -1L
    private var lastScan = 0L
    private var watchedPackages = emptySet<String>()
    private var accessMissing = false
    private val appNames = mutableMapOf<String, String>()

    /** Инициализирует зависимости, каналы уведомлений и помечает сервис запущенным. */
    override fun onCreate() {
        super.onCreate()
        SettingsRepository.init(this)
        HistoryDatabase.init(this)
        if (overlayRequested == null) {
            overlayRequested = SettingsRepository.settings.value.enabled
        }
        createNotificationChannel()
        AlertPlayer.init(this)
        isRunning = true
    }

    /** Обрабатывает команды START/STOP, переводит сервис в foreground и запускает мониторинг. */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runCatching { stopForeground(true) }
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent != null && intent.hasExtra(EXTRA_OVERLAY)) {
            overlayRequested = intent.getBooleanExtra(
                EXTRA_OVERLAY,
                overlayRequested ?: SettingsRepository.settings.value.enabled,
            )
        }

        val started = runCatching { startForegroundCompat() }.isSuccess
        if (!started) {
            stopSelf()
            return START_NOT_STICKY
        }
        startMonitoring()
        return START_STICKY
    }

    /** Сервис не поддерживает привязку, поэтому возвращает null. */
    override fun onBind(intent: Intent?): IBinder? = null

    /** Отменяет задачи, останавливает звук, уведомления, оверлей и соединение при уничтожении сервиса. */
    override fun onDestroy() {
        isRunning = false
        connectionJob?.cancel()
        connectionJob = null
        alertJob?.cancel()
        alertJob = null
        alertRepeatJob?.cancel()
        alertRepeatJob = null
        overlayVisibilityJob?.cancel()
        overlayVisibilityJob = null
        conflictJob?.cancel()
        conflictJob = null
        ObdController.handoff.clear("Сервис остановлен: ожидание адаптера отменено")
        AlertPlayer.stop()
        AlertPlayer.release()
        cancelAlertNotification()
        MonitorEngine.stop()
        overlay?.hide()
        overlay = null
        runCatching { stopForeground(true) }
        scope.cancel()
        ObdController.disconnectAsync()
        super.onDestroy()
    }

    /** Запускает движок мониторинга и супервизоры соединения, оповещений, оверлея и конфликтов. */
    private fun startMonitoring() {
        MonitorEngine.start()
        startConflictWatcher()
        startConnectionSupervisor()
        startAlertMonitor()
        startOverlayVisibilityMonitor()
    }

    /** Следит за появлением исключённых приложений на переднем плане и разрывает соединение при конфликте. */
    private fun startConflictWatcher() {
        if (conflictJob?.isActive == true) return

        conflictJob = scope.launch {
            while (isActive) {
                checkExclusions()
                delay(1_000L)
            }
        }
    }

    private suspend fun checkExclusions() = conflictMutex.withLock {
        val excluded = SettingsRepository.settings.value.excludedPackages - packageName
        val missing = excluded.isNotEmpty() && !hasUsageAccess()
        if (missing != accessMissing) {
            ObdController.addInfo(
                if (missing) "Программы-исключения: нет доступа к статистике использования"
                else "Программы-исключения: доступ к статистике больше не блокирует проверку",
            )
            accessMissing = missing
        }
        if (excluded != watchedPackages || missing) {
            if (!excluded.containsAll(watchedPackages) || missing) {
                ObdController.handoff.clear("Настройки программ-исключений изменены")
            }
            watchedPackages = excluded
            lastScan = 0L
            lastEventTime = -1L
            lastForeground = null
        }
        if (excluded.isNotEmpty() && !missing) scanForeground(excluded)
        ObdController.applyHandoff()
    }

    /** Проверяет, выдан ли приложению доступ к статистике использования. */
    private fun hasUsageAccess(): Boolean {
        val appOps = getSystemService(AppOpsManager::class.java) ?: return false
        return appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            packageName,
        ) == AppOpsManager.MODE_ALLOWED
    }

    /** Учитываем и краткие переключения между двумя проверками UsageStats. */
    @Suppress("DEPRECATION")
    private fun scanForeground(excluded: Set<String>) {
        val usage = getSystemService(UsageStatsManager::class.java) ?: return
        val now = System.currentTimeMillis()
        val initial = lastScan == 0L || now < lastScan
        val from = if (initial) now - 3_600_000L else lastScan - 2_000L
        val events = runCatching { usage.queryEvents(from, now) }.getOrNull() ?: return
        if (initial) lastEventTime = -1L
        val watermark = lastEventTime
        val event = UsageEvents.Event()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            UsageEvents.Event.ACTIVITY_RESUMED
        } else {
            UsageEvents.Event.MOVE_TO_FOREGROUND
        }

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType != type || event.timeStamp <= watermark || event.timeStamp < lastEventTime) continue
            lastEventTime = event.timeStamp
            lastForeground = event.packageName
            if (!initial) updateForeground(excluded)
        }
        lastScan = now
        if (initial) updateForeground(excluded)
    }

    @Suppress("DEPRECATION")
    private fun updateForeground(excluded: Set<String>) {
        val foreground = lastForeground ?: return
        if (foreground in excluded) {
            val label = appNames.getOrPut(foreground) {
                runCatching {
                    packageManager.getApplicationInfo(foreground, 0).loadLabel(packageManager).toString()
                }.getOrDefault(foreground)
            }
            ObdController.handoff.entered(label)
        } else {
            ObdController.handoff.left()
        }
    }

    /** Показывает или скрывает оверлей с учётом настроек, авто-показа прожига и временного превью. */
    private fun startOverlayVisibilityMonitor() {
        if (overlayVisibilityJob?.isActive == true) return

        overlayVisibilityJob = scope.launch {
            var lastSettings: OverlaySettings? = null
            var previewUntil = 0L
            var previewForecast = false

            while (isActive) {
                val snapshot = MonitorRepository.snapshot.value
                val settings = SettingsRepository.settings.value
                val now = System.currentTimeMillis()
                val previous = lastSettings

                if (previous != null && previous != settings) {
                    val positionChanged = previous.side != settings.side ||
                        previous.anchor != settings.anchor ||
                        previous.offsetPx != settings.offsetPx
                    val enabledChanged = previous.enabled != settings.enabled
                    val autoShowChanged = previous.autoShowOnRegen != settings.autoShowOnRegen
                    val forecastChanged = previous.regenForecast != settings.regenForecast

                    if (positionChanged || enabledChanged || autoShowChanged || forecastChanged) {
                        previewUntil = now + OVERLAY_PREVIEW_MS
                        previewForecast = forecastChanged && settings.regenForecast
                        if (enabledChanged) {
                            overlayRequested = settings.enabled
                        }
                    }
                }
                lastSettings = settings

                val previewActive = now < previewUntil
                val requested = overlayRequested ?: settings.enabled
                val shouldShow = !OverlayPreviewState.appPreviewActive &&
                    (requested ||
                        (settings.autoShowOnRegen && snapshot.regenActive) ||
                        previewActive)

                withContext(Dispatchers.Main) {
                    if (shouldShow) {
                        if (overlay == null && Settings.canDrawOverlays(this@MonitorService)) {
                            overlay = OverlayController(this@MonitorService, scope).also {
                                it.setPreview(previewActive, previewForecast)
                                it.show()
                            }
                        } else {
                            overlay?.setPreview(previewActive, previewForecast)
                        }
                    } else {
                        overlay?.hide()
                        overlay = null
                    }
                }

                delay(500L)
            }
        }
    }

    /** Оповещает о начале прожига и мгновенно реагирует на перевод селектора в P. */
    private fun startAlertMonitor() {
        if (alertJob?.isActive == true) return

        alertJob = scope.launch {
            MonitorRepository.snapshot.collect { snapshot ->
                evaluateAlert(snapshot)
            }
        }

        alertRepeatJob = scope.launch {
            while (isActive) {
                delay(2_000L)
                if (alertActive &&
                    System.currentTimeMillis() - lastAlertAt >= ALERT_REPEAT_MS
                ) {
                    lastAlertAt = System.currentTimeMillis()
                    playAlertSound()
                    showAlertNotification(MonitorRepository.snapshot.value)
                }
            }
        }
    }

    /** Сравнивает снимок с прошлым состоянием и запускает/останавливает оповещение. */
    private suspend fun evaluateAlert(snapshot: MonitorSnapshot) {
        val updatedAt = snapshot.updatedAt
        val fresh = updatedAt != null &&
            System.currentTimeMillis() - updatedAt < MonitorRepository.DATA_TIMEOUT_MS
        val connected = ObdController.state.value is ConnectionState.Connected
        val gear = snapshot.mode22["gear_position"]?.display
        val active = connected && fresh && snapshot.regenActive && gear == "P"

        if (snapshot.regenActive && !wasRegenActive) {
            if (SettingsRepository.settings.value.regenStartNotification) {
                playAlertSound()
            }
        }
        wasRegenActive = snapshot.regenActive

        if (!active) {
            if (alertActive) {
                alertActive = false
                withContext(Dispatchers.Main) { AlertPlayer.stop() }
                cancelAlertNotification()
            }
            return
        }

        if (!alertActive) {
            alertActive = true
            lastAlertAt = System.currentTimeMillis()
            playAlertSound()
            showAlertNotification(snapshot)
        }
    }

    /** Проигрывает звук, подавляя дублирующий сигнал при почти одновременном старте и P. */
    private suspend fun playAlertSound() {
        val now = System.currentTimeMillis()
        if (now - lastSoundAt < 1_500L) return
        lastSoundAt = now
        withContext(Dispatchers.Main) {
            AlertPlayer.playRegen(this@MonitorService)
        }
    }

    /** Показывает уведомление о необходимости не глушить двигатель во время прожига с прогрессом. */
    private fun showAlertNotification(snapshot: MonitorSnapshot) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val progress = snapshot.regenProgressPercent
        val remaining = snapshot.regenRemainingSeconds

        val text = buildString {
            append("Остановка при идущем прожиге.")
            if (progress != null) {
                append(" Прожиг ${progress.roundToInt()}%")
            }
            append(" • осталось ${formatRemaining(remaining)}")
        }

        val builder = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Остановка при идущем прожиге")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())

        if (progress != null) {
            builder.setProgress(100, progress.roundToInt().coerceIn(0, 100), false)
        }

        runCatching { manager.notify(ALERT_NOTIFICATION_ID, builder.build()) }
    }

    /** Форматирует оставшееся время как M:SS или прочерк при отсутствии данных. */
    private fun formatRemaining(seconds: Long?): String {
        if (seconds == null) return "—"
        val minutes = seconds / 60
        val rest = seconds % 60
        return "%d:%02d".format(minutes, rest)
    }

    /** Убирает уведомление о прожиге. */
    private fun cancelAlertNotification() {
        runCatching {
            getSystemService(NotificationManager::class.java)?.cancel(ALERT_NOTIFICATION_ID)
        }
    }

    /** Поддерживает соединение с адаптером: переподключается по политике и сбрасывает зависшее соединение. */
    @SuppressLint("MissingPermission")
    private fun startConnectionSupervisor() {
        if (connectionJob?.isActive == true) return

        connectionJob = scope.launch {
            var connectedSince = 0L
            var activeSession: ConnectionState.Connected? = null
            while (isActive) {
                if (ObdController.handoff.pause() != null) {
                    connectedSince = 0L
                    delay(1_000L)
                    continue
                }

                val state = ObdController.state.value
                if (state is ConnectionState.Connecting) {
                    delay(500L)
                    continue
                }
                if (state is ConnectionState.Connected) {
                    val now = System.currentTimeMillis()
                    if (connectedSince == 0L || activeSession !== state) connectedSince = now
                    activeSession = state
                    val lastData = maxOf(
                        connectedSince,
                        MonitorRepository.snapshot.value.updatedAt ?: 0L,
                    )
                    if (now - lastData > MonitorRepository.DATA_TIMEOUT_MS) {
                        connectedSince = 0L
                        ObdController.disconnect("Истекло время ожидания данных ECU")
                        ConnectionPolicy.allowReconnectNow()
                        continue
                    }
                    delay(1000L)
                    continue
                }

                connectedSince = 0L
                val wait = ConnectionPolicy.reconnectNotBefore - System.currentTimeMillis()
                if (wait > 0L) {
                    delay(minOf(wait, 30_000L))
                    continue
                }

                val address = SettingsRepository.deviceAddress
                if (address.isNullOrBlank()) {
                    delay(30_000L)
                    continue
                }

                val adapter = getSystemService(BluetoothManager::class.java)?.adapter
                val device = runCatching { adapter?.getRemoteDevice(address) }.getOrNull()
                if (device != null) {
                    if (state is ConnectionState.Failed && !ObdController.awaitRetry(state)) continue
                    checkExclusions()
                    if (ObdController.handoff.pause() != null || SettingsRepository.deviceAddress != address) continue
                    val result = ObdController.connect(applicationContext, device, automatic = true)
                    if (result.isSuccess) {
                        MonitorEngine.start()
                    }
                    continue
                }

                delay(2_000L)
            }
        }
    }

    /** Переводит сервис в foreground с типом connected device на Android Q и выше. */
    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** Собирает постоянное уведомление о фоновом мониторинге с кнопкой остановки. */
    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle("KIA Monitor")
        .setContentText("Фоновый мониторинг DPF")
        .setContentIntent(openAppIntent())
        .setOngoing(true)
        .setSilent(true)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .addAction(0, "Остановить", stopIntent())
        .build()

    /** Создаёт PendingIntent для открытия главного экрана приложения. */
    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Создаёт PendingIntent для остановки сервиса по действию STOP. */
    private fun stopIntent(): PendingIntent = PendingIntent.getService(
        this,
        1,
        Intent(this, MonitorService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Создаёт каналы уведомлений для мониторинга и оповещений о прожиге. */
    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val monitor = NotificationChannel(
            CHANNEL_ID,
            "Мониторинг DPF",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
        }
        val alerts = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Оповещения о прожиге",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            setShowBadge(true)
            setSound(null, null)
            enableVibration(false)
        }
        manager.createNotificationChannels(listOf(monitor, alerts))
    }
}
