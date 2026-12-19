/*
 * Состояние доступности multi-PID по сервисам OBD (Mode 01/21/22).
 * Запоминает результаты только для последнего подключённого адаптера.
 */
package com.kiamonitor.app.obd

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Итог проверки multi-PID для одного сервиса. */
enum class MultiPidCapability { UNKNOWN, AVAILABLE, UNAVAILABLE }

/** Доступность multi-PID отдельно для Mode 01, Mode 21 и Mode 22. */
data class MultiPidStatus(
    val mode01: MultiPidCapability = MultiPidCapability.UNKNOWN,
    val mode21: MultiPidCapability = MultiPidCapability.UNKNOWN,
    val mode22: MultiPidCapability = MultiPidCapability.UNKNOWN,
) {
    /** Возвращает статус для конкретного сервиса OBD. */
    fun forService(service: Int): MultiPidCapability = when (service) {
        0x01 -> mode01
        0x21 -> mode21
        0x22 -> mode22
        else -> MultiPidCapability.UNKNOWN
    }
}

object MultiPidState : MultiPidTracker()

open class MultiPidTracker {

    private companion object {
        const val FAILURES_TO_DISABLE = 3
    }

    private var adapter: String? = null
    private var save: (String) -> Unit = {}
    private val warmup = mutableMapOf<Int, Int>()
    private var log: (String) -> Unit = {}
    private val failures = mutableMapOf<Int, Int>()
    private val _status = MutableStateFlow(MultiPidStatus())
    val status = _status.asStateFlow()

    @Synchronized
    fun attach(
        address: String,
        stored: String?,
        onLog: (String) -> Unit = {},
        persist: (String) -> Unit,
    ): MultiPidStatus {
        val id = address.uppercase()
        save = persist
        log = onLog
        if (adapter == id) {
            startWarmup()
            return _status.value
        }
        failures.clear()
        val fields = stored?.split('|').orEmpty()
        val restored = if (adapter == null && fields.size == 4 && fields.first() == id) {
            runCatching {
                MultiPidStatus(
                    MultiPidCapability.valueOf(fields[1]),
                    MultiPidCapability.valueOf(fields[2]),
                    MultiPidCapability.valueOf(fields[3]),
                )
            }.getOrNull()
        } else null
        adapter = id
        _status.value = restored ?: MultiPidStatus()
        startWarmup()
        if (restored == null) persistStatus()
        return _status.value
    }

    @Synchronized
    fun reset() {
        failures.clear()
        _status.value = MultiPidStatus()
        startWarmup()
        persistStatus()
    }

    private fun startWarmup() {
        warmup.clear()
        for (service in listOf(0x01, 0x21, 0x22)) {
            val status = _status.value.forService(service)
            if ((failures[service] ?: 0) > 0 || (service == 0x22 && status == MultiPidCapability.UNKNOWN)) {
                warmup[service] = 2
            } else if (status == MultiPidCapability.UNKNOWN) {
                warmup[service] = 1
            }
        }
    }

    @Synchronized
    fun onSingleBlock(service: Int) {
        val remaining = warmup[service] ?: return
        if (remaining > 1) warmup[service] = remaining - 1 else warmup.remove(service)
    }

    @Synchronized
    fun chunks(service: Int, group: List<ObdRequest>, maximum: Int): List<List<ObdRequest>> {
        if (!canAttempt(service) || service in warmup) return group.chunked(1)
        if (adapter != null && _status.value.forService(service) == MultiPidCapability.UNKNOWN && group.size > 2) {
            return listOf(group.take(2)) + group.drop(2).chunked(1)
        }
        return group.chunked(maximum)
    }

    private fun persistStatus() {
        val id = adapter ?: return
        val current = _status.value
        save("$id|${current.mode01}|${current.mode21}|${current.mode22}")
        log("Multi-PID сохранено: 01=${current.mode01} 21=${current.mode21} 22=${current.mode22}")
    }

    /** Можно ли пробовать multi-PID для сервиса; неизвестный статус разрешает попытку. */
    @Synchronized
    fun canAttempt(service: Int): Boolean =
        _status.value.forService(service) != MultiPidCapability.UNAVAILABLE

    /** Учитывает результат multi-запроса и после трёх ошибок отключает режим для сервиса. */
    @Synchronized
    fun record(service: Int, success: Boolean, error: AtstError = AtstError.NONE) {
        if (error == AtstError.UNEXPECTED_ECU || error == AtstError.UNEXPECTED_PID ||
            error == AtstError.UNEXPECTED_SERVICE || error == AtstError.BLUETOOTH ||
            error == AtstError.LOST_PROMPT || error == AtstError.CANCELLED
        ) {
            if (adapter != null) warmup[service] = 2
            log("Multi-PID %02X: результат не учтён ($error)".format(service))
            return
        }
        if (success) {
            failures[service] = 0
            update(service, MultiPidCapability.AVAILABLE)
            return
        }

        val count = (failures[service] ?: 0) + 1
        failures[service] = count
        if (adapter != null) warmup[service] = 2
        log("Multi-PID %02X: неудача $count/$FAILURES_TO_DISABLE ($error)".format(service))
        if (count >= FAILURES_TO_DISABLE) {
            update(service, MultiPidCapability.UNAVAILABLE)
        }
    }

    private fun update(service: Int, capability: MultiPidCapability) {
        val current = _status.value
        if (current.forService(service) == capability) return
        _status.value = when (service) {
            0x01 -> current.copy(mode01 = capability)
            0x21 -> current.copy(mode21 = capability)
            0x22 -> current.copy(mode22 = capability)
            else -> current
        }
        persistStatus()
    }
}
