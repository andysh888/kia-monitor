/*
 * Состояние доступности multi-PID по сервисам OBD (Mode 01/21/22).
 * Хранит результат первых трёх попыток multi-обмена до перезапуска приложения,
 * чтобы при нерабочей комбинации PID не тратить время на повторные таймауты.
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

/**
 * Глобальное состояние multi-PID. Живёт до перезапуска процесса приложения,
 * поэтому статус «недоступен» сохраняется между переподключениями к ELM.
 */
object MultiPidState {

    private const val FAILURES_TO_DISABLE = 3

    private val failures = mutableMapOf<Int, Int>()
    private val _status = MutableStateFlow(MultiPidStatus())
    val status = _status.asStateFlow()

    /** Можно ли пробовать multi-PID для сервиса; неизвестный статус разрешает попытку. */
    @Synchronized
    fun canAttempt(service: Int): Boolean =
        _status.value.forService(service) != MultiPidCapability.UNAVAILABLE

    /** Учитывает результат multi-запроса и после трёх ошибок отключает режим для сервиса. */
    @Synchronized
    fun record(service: Int, success: Boolean) {
        if (success) {
            failures[service] = 0
            update(service, MultiPidCapability.AVAILABLE)
            return
        }

        val count = (failures[service] ?: 0) + 1
        failures[service] = count
        if (count >= FAILURES_TO_DISABLE) {
            update(service, MultiPidCapability.UNAVAILABLE)
        }
    }

    private fun update(service: Int, capability: MultiPidCapability) {
        val current = _status.value
        _status.value = when (service) {
            0x01 -> current.copy(mode01 = capability)
            0x21 -> current.copy(mode21 = capability)
            0x22 -> current.copy(mode22 = capability)
            else -> current
        }
    }
}
