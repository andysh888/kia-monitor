/*
 * Класс приложения KIA Monitor.
 * Отвечает за инициализацию глобальных синглтонов при старте процесса:
 * настроек, базы истории и состояния питания.
 */
package com.kiamonitor.app

import android.app.Application
import com.kiamonitor.app.data.HistoryDatabase
import com.kiamonitor.app.obd.ObdController
import com.kiamonitor.app.settings.PowerState
import com.kiamonitor.app.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class KiaMonitorApplication : Application() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Инициализирует настройки, базу данных истории и отслеживание питания при создании процесса. */
    override fun onCreate() {
        super.onCreate()
        SettingsRepository.init(this)
        HistoryDatabase.init(this)
        PowerState.init(this)
        ObdController.init(this)
        ObdController.startAutoRecording()
        scope.launch { HistoryDatabase.deleteAnomalousRegenEvents() }
    }
}
