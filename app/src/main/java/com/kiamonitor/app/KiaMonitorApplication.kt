package com.kiamonitor.app

import android.app.Application
import com.kiamonitor.app.data.HistoryDatabase
import com.kiamonitor.app.settings.SettingsRepository

class KiaMonitorApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SettingsRepository.init(this)
        HistoryDatabase.init(this)
    }
}
