/*
 * Общие модели OBD-слоя: состояние подключения, информация об адаптере,
 * записи лога, чтения PID и результаты кадров/значений Mode 22.
 */
package com.kiamonitor.app.obd

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data class Connected(
        val deviceName: String,
        val address: String,
    ) : ConnectionState
    data class Failed(val message: String) : ConnectionState
}

data class AdapterInfo(
    val firmware: String = "",
    val protocol: String = "",
    val protocolNumber: String = "",
    val voltage: Double? = null,
)

data class LogEntry(
    val timestamp: Long,
    val direction: Direction,
    val text: String,
) {
    enum class Direction { TX, RX, INFO, ERROR }
}

data class PidReading(
    val pid: Int,
    val name: String,
    val value: Double?,
    val unit: String,
    val rawHex: String,
    val timestamp: Long = System.currentTimeMillis(),
)

data class Mode22Frame(
    val header: String,
    val payload: ByteArray,
    val rawHex: String,
)

data class Mode22Result(
    val command: String,
    val supported: Boolean,
    val frames: List<Mode22Frame>,
    val rawResponse: String,
    val values: List<Mode22Value> = emptyList(),
    val title: String = "",
    val note: String = "",
)

/** Логический запрос одного PID для одиночного или multi-PID обмена. */
data class ObdRequest(
    val service: Int,
    val pid: Int,
    val ecu: ObdEcu,
    val mode22Definition: Mode22PidDefinition? = null,
)

/** Ответ на логический запрос; data == null означает отсутствие данных. */
data class ObdResponse(
    val request: ObdRequest,
    val data: ByteArray?,
)
