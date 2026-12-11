package com.kiamonitor.app.obd

enum class PollMode { NORMAL_NETWORK, NORMAL_BATTERY, REGEN }

data class PollBlock(val parameters: List<PollParameter>)

/** Формирует последовательность блоков опроса и интервалы между ними. */
object PollScheduler {

    const val NETWORK_INTERVAL_MS = 500L
    const val BATTERY_INTERVAL_MS = 10_000L
    const val REGEN_INTERVAL_MS = 250L

    private var highCursor = 0
    private var lowCursor = 0
    private var regenCursor = 0

    fun nextBlock(mode: PollMode): PollBlock = when (mode) {
        PollMode.REGEN -> {
            val (next, cursor) = take(PollRegistry.regenOther, 1, regenCursor)
            regenCursor = cursor
            PollBlock(listOf(PollRegistry.selector) + next)
        }

        PollMode.NORMAL_NETWORK, PollMode.NORMAL_BATTERY -> {
            val (high, highNext) = take(PollRegistry.normalHigh, 3, highCursor)
            val (low, lowNext) = take(PollRegistry.normalLow, 2, lowCursor)
            highCursor = highNext
            lowCursor = lowNext
            PollBlock(high + low)
        }
    }

    fun intervalMs(mode: PollMode): Long = when (mode) {
        PollMode.NORMAL_NETWORK -> NETWORK_INTERVAL_MS
        PollMode.NORMAL_BATTERY -> BATTERY_INTERVAL_MS
        PollMode.REGEN -> REGEN_INTERVAL_MS
    }

    fun reset() {
        highCursor = 0
        lowCursor = 0
        regenCursor = 0
    }

    private fun take(
        parameters: List<PollParameter>,
        count: Int,
        start: Int,
    ): Pair<List<PollParameter>, Int> {
        if (parameters.isEmpty()) return emptyList<PollParameter>() to 0
        val size = minOf(count, parameters.size)
        val result = (0 until size).map { index ->
            parameters[(start + index) % parameters.size]
        }
        return result.distinctBy { it.id } to (start + size) % parameters.size
    }
}
