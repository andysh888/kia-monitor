package com.kiamonitor.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.kiamonitor.app.settings.SettingsRepository

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return

        SettingsRepository.init(context)
        if (
            SettingsRepository.settings.value.autoStartBackground &&
            !SettingsRepository.deviceAddress.isNullOrBlank()
        ) {
            runCatching {
                MonitorService.start(
                    context,
                    showOverlay = SettingsRepository.settings.value.enabled,
                )
            }
        }
    }
}
