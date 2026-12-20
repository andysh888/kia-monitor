/*
 * Общие модели OBD-слоя: состояние подключения, информация об адаптере,
 * записи лога, чтения PID и результаты кадров/значений Mode 22.
 */
package com.kiamonitor.app.obd

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data class Paused(val app: String, val seconds: Int? = null) : ConnectionState {
        val description: String
            get() = if (seconds == null) {
                "Мониторинг приостановлен · активна программа: $app"
            } else {
                "Ожидание освобождения адаптера · автоподключение через $seconds с"
            }
    }
    data class Connecting(val stage: String, val attempt: Int, val previous: String? = null) : ConnectionState {
        val description: String
            get() = "$stage · попытка №$attempt" + (previous?.let { "\nПричина: $it" } ?: "")
    }
    data class Connected(
        val deviceName: String,
        val address: String,
        val session: Long = 0L,
    ) : ConnectionState
    data class Failed(
        val message: String,
        val attempt: Int = 1,
        val retrySeconds: Int? = null,
    ) : ConnectionState {
        val description: String
            get() = retrySeconds?.let { "Повтор №${attempt + 1} через $it с · $message" } ?: message
    }
}

data class AdapterInfo(
    val firmware: String = "",
    val protocol: String = "",
    val protocolNumber: String = "",
    val voltage: Double? = null,
    val atstMs: Int? = null,
)

/** Статус обмена, попадающий в TXT-мету и колонку status в CSV. */
enum class LogStatus(val wire: String) {
    OK("ok"),
    NO_DATA("no_data"),
    NO_RESPONSE("no_response"),
    TIMEOUT("timeout"),
    BUFFER_FULL("buffer_full"),
    ERROR("error"),
    PARTIAL("partial"),
}

/** Одна запись комбинированного журнала: команда, ответ, пауза, информационное событие или ошибка. */
data class LogEntry(
    val timestamp: Long,
    val direction: Direction,
    val text: String,
    val elapsedMs: Long = 0L,
    val durationMs: Long? = null,
    val description: String = "",
    val status: LogStatus? = null,
    val service: Int? = null,
    val pids: List<Int> = emptyList(),
    val ecu: String = "",
    val readKind: ReadKind? = null,
    val mode: PollMode? = null,
    val id: Long = 0L,
) {
    enum class Direction { TX, RX, PAUSE, INFO, ERROR }

    /** Тип чтения: AT-команда, одиночный PID, multi-PID или произвольный запрос. */
    enum class ReadKind(val wire: String) {
        AT("at"),
        SINGLE("single"),
        MULTI("multi"),
        RAW("raw"),
    }
}

/** Событие обмена, которое клиент ELM327 передаёт контроллеру; метки времени ставит ObdController. */
data class LogEvent(
    val direction: LogEntry.Direction,
    val text: String,
    val durationMs: Long? = null,
    val description: String = "",
    val status: LogStatus? = null,
    val service: Int? = null,
    val pids: List<Int> = emptyList(),
    val ecu: String = "",
    val readKind: LogEntry.ReadKind? = null,
)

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
