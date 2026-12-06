package com.kiamonitor.app.obd

object ConnectionPolicy {

    private const val MANUAL_RECONNECT_DELAY_MS = 10 * 60_000L

    @Volatile
    private var reconnectNotBeforeMs: Long = 0L

    val reconnectNotBefore: Long
        get() = reconnectNotBeforeMs

    fun allowReconnectNow() {
        reconnectNotBeforeMs = 0L
    }

    fun delayReconnectAfterManualDisconnect() {
        reconnectNotBeforeMs = System.currentTimeMillis() + MANUAL_RECONNECT_DELAY_MS
    }
}
