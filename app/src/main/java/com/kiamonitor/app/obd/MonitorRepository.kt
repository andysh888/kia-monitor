/*
 * Хранилище последнего снимка телеметрии в StateFlow: потокобезопасное
 * обновление состояния, слияние значений Mode 22 и флаг живого опроса.
 */
package com.kiamonitor.app.obd

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class MonitorSnapshot(
    val readings: Map<Int, PidReading> = emptyMap(),
    val mode22: Map<String, Mode22Value> = emptyMap(),
    val isLive: Boolean = false,
    val updatedAt: Long? = null,
    val regenActive: Boolean = false,
    val regenStartTs: Long? = null,
    val regenStartDistanceKm: Double? = null,
    val regenProgressPercent: Double? = null,
    val regenRemainingSeconds: Long? = null,
    val maxDpSinceRegenHpa: Double? = null,
    val regenReferenceDistanceKm: Double? = null,
)

object MonitorRepository {

    const val DATA_TIMEOUT_MS = 60_000L

    private val _snapshot = MutableStateFlow(MonitorSnapshot())
    val snapshot = _snapshot.asStateFlow()

    /** Атомарно применяет функцию-преобразование к текущему снимку. */
    fun update(transform: (MonitorSnapshot) -> MonitorSnapshot) {
        _snapshot.update(transform)
    }

    /** Добавляет значения Mode 22 в снимок (только с данными или отображаемым текстом) и обновляет время. */
    fun mergeMode22(values: Collection<Mode22Value>) {
        if (values.isEmpty()) return
        _snapshot.update { state ->
            val merged = state.mode22.toMutableMap()
            values.forEach { value ->
                if (value.value != null || value.display != null) {
                    merged[value.key] = value
                }
            }
            state.copy(
                mode22 = merged,
                updatedAt = System.currentTimeMillis(),
            )
        }
    }

    /** Устанавливает флаг активного живого опроса. */
    fun setLive(live: Boolean) {
        _snapshot.update { it.copy(isLive = live) }
    }

    /** Сбрасывает снимок к начальному пустому состоянию. */
    fun clear() {
        _snapshot.value = MonitorSnapshot()
    }
}
