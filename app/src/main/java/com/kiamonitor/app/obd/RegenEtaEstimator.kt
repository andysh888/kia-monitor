/*
 * Оценка времени до завершения регенерации DPF по скорости падения массы
 * сажи: хранит скользящее окно отсчётов, считает минуты до нуля и сброс.
 */
package com.kiamonitor.app.obd

import kotlin.math.roundToInt

object RegenEtaEstimator {

    private const val WINDOW_MS = 10 * 60 * 1000L
    private const val MIN_SPAN_MS = 60 * 1000L

    private val samples = ArrayDeque<Pair<Long, Double>>()

    /** Добавляет отсчёт массы сажи с меткой времени и очищает устаревшие записи. */
    @Synchronized
    fun add(sootMass: Double, now: Long = System.currentTimeMillis()) {
        samples.addLast(now to sootMass)
        prune(now)
    }

    /** Оценивает оставшиеся минуты регенерации по линейному тренду массы сажи или null, если прогноза нет. */
    @Synchronized
    fun etaMinutes(now: Long = System.currentTimeMillis()): Int? {
        prune(now)
        if (samples.size < 2) return null

        val first = samples.first()
        val last = samples.last()
        val spanMs = last.first - first.first
        if (spanMs < MIN_SPAN_MS) return null

        val spanMinutes = spanMs / 60_000.0
        val rate = (last.second - first.second) / spanMinutes
        if (rate >= -0.005) return null

        val eta = last.second / -rate
        if (!eta.isFinite()) return null
        return eta.roundToInt().coerceIn(1, 180)
    }

    /** Очищает накопленные отсчёты. */
    @Synchronized
    fun reset() {
        samples.clear()
    }

    /** Удаляет отсчёты старше окна наблюдения. */
    private fun prune(now: Long) {
        while (samples.isNotEmpty() && now - samples.first().first > WINDOW_MS) {
            samples.removeFirst()
        }
    }
}
