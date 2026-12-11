package com.kiamonitor.app.obd

/** Накопительное среднее: avg = (avg * count + value) / (count + 1). */
class RunningAverage {

    var average: Double? = null
        private set

    var count: Int = 0
        private set

    fun add(value: Double) {
        val current = average
        average = if (current == null || count == 0) {
            value
        } else {
            (current * count + value) / (count + 1)
        }
        count++
    }

    fun reset() {
        average = null
        count = 0
    }
}
