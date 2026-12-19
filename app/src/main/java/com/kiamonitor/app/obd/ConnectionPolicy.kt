/*
 * Политика переподключения к адаптеру: хранит момент, раньше которого
 * автоматическое переподключение запрещено после ручного отключения.
 */
package com.kiamonitor.app.obd

internal class ConnectionAttempts(private val now: () -> Long) {
    private var connectedAt: Long? = null
    private var attempt = 0

    fun begin(): Int = ++attempt

    fun ready() {
        connectedAt = now()
    }

    fun failed(reason: String): ConnectionState.Failed {
        if (connectedAt?.let { now() - it >= 10_000L } == true) attempt = 1
        connectedAt = null
        return ConnectionState.Failed(reason, attempt.coerceAtLeast(1))
    }

    fun reset() {
        connectedAt = null
        attempt = 0
    }
}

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
