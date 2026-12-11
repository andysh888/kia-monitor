/*
 * Политика переподключения к адаптеру: хранит момент, раньше которого
 * автоматическое переподключение запрещено после ручного отключения.
 */
package com.kiamonitor.app.obd

object ConnectionPolicy {

    private const val MANUAL_RECONNECT_DELAY_MS = 10 * 60_000L

    @Volatile
    private var reconnectNotBeforeMs: Long = 0L

    val reconnectNotBefore: Long
        get() = reconnectNotBeforeMs

    /** Разрешает переподключение немедленно, сбрасывая задержку. */
    fun allowReconnectNow() {
        reconnectNotBeforeMs = 0L
    }

    /** Откладывает переподключение на фиксированный интервал после ручного отключения. */
    fun delayReconnectAfterManualDisconnect() {
        reconnectNotBeforeMs = System.currentTimeMillis() + MANUAL_RECONNECT_DELAY_MS
    }
}
