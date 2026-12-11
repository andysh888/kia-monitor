/*
 * Отслеживание состояния питания устройства.
 * Содержит синглтон PowerState, который публикует StateFlow признака подключения
 * к зарядке и обновляет его по системным broadcast-событиям.
 */
package com.kiamonitor.app.settings

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

object PowerState {

    private val _plugged = MutableStateFlow(false)
    val plugged = _plugged.asStateFlow()

    private var receiver: BroadcastReceiver? = null

    /** Инициализирует приёмник событий питания и однократно считывает текущее состояние зарядки. */
    fun init(context: Context) {
        if (receiver != null) return
        val app = context.applicationContext
        refresh(app)

        val listener = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_POWER_CONNECTED -> _plugged.value = true
                    Intent.ACTION_POWER_DISCONNECTED -> _plugged.value = false
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_POWER_CONNECTED).apply {
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(app, listener, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        if (registered) receiver = listener
    }

    /** Перечитывает текущее состояние зарядки у BatteryManager и обновляет флаг plugged. */
    fun refresh(context: Context) {
        val manager = context.getSystemService(BatteryManager::class.java) ?: return
        _plugged.value = runCatching { manager.isCharging }.getOrDefault(false)
    }
}
