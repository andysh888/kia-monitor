package com.kiamonitor.app.obd

/**
 * Подтверждение начала регенерации.
 *
 * В сетевом режиме нужно несколько последовательных подтверждений по ED03.
 * На батарее после первого совпадения выполняется отдельная двухшаговая проверка,
 * чтобы не включать быстрый режим из-за одного выброса.
 */
class RegenStartDetector(
    private val requiredConfirmations: Int = DEFAULT_CONFIRMATIONS,
    private val maxDistanceKm: Double = DEFAULT_MAX_DISTANCE_KM,
) {

    enum class Decision { NONE, START, NEEDS_ECONOMY_CHECK }

    data class Sample(val egt2C: Double?, val distanceKm: Double?)

    private var confirmations = 0
    private var lastDistanceKm: Double? = null
    private var economyCheckPending = false

    fun onReading(egt2C: Double?, distanceKm: Double?, mode: PollMode): Decision {
        val previousDistance = lastDistanceKm
        if (distanceKm != null) lastDistanceKm = distanceKm

        if (!startCondition(egt2C, distanceKm, previousDistance) || !distanceAllowed(distanceKm)) {
            confirmations = 0
            economyCheckPending = false
            return Decision.NONE
        }

        return when (mode) {
            PollMode.NORMAL_NETWORK -> {
                confirmations++
                if (confirmations >= requiredConfirmations) {
                    confirmations = 0
                    Decision.START
                } else {
                    Decision.NONE
                }
            }

            PollMode.NORMAL_BATTERY -> {
                if (economyCheckPending) {
                    Decision.NONE
                } else {
                    economyCheckPending = true
                    Decision.NEEDS_ECONOMY_CHECK
                }
            }

            PollMode.REGEN -> Decision.NONE
        }
    }

    /** Проверяет два внеочередных чтения ED03 с интервалом 1 с. */
    fun confirmEconomy(first: Sample, second: Sample): Boolean {
        economyCheckPending = false
        val previous = lastDistanceKm
        val firstOk = distanceAllowed(first.distanceKm) &&
            startCondition(first.egt2C, first.distanceKm, previous)
        val secondOk = distanceAllowed(second.distanceKm) &&
            startCondition(second.egt2C, second.distanceKm, first.distanceKm ?: previous)

        second.distanceKm?.let { lastDistanceKm = it }
        val confirmed = firstOk && secondOk
        if (confirmed) confirmations = 0
        return confirmed
    }

    fun reset() {
        confirmations = 0
        lastDistanceKm = null
        economyCheckPending = false
    }

    private fun startCondition(
        egt2C: Double?,
        distanceKm: Double?,
        previousDistanceKm: Double?,
    ): Boolean {
        val byTemperature = egt2C != null && egt2C > START_EGT_C
        val byDistance = distanceKm != null &&
            previousDistanceKm != null &&
            distanceKm < previousDistanceKm - DISTANCE_DROP_KM
        return byTemperature || byDistance
    }

    private fun distanceAllowed(distanceKm: Double?): Boolean =
        distanceKm != null && distanceKm <= maxDistanceKm

    private companion object {
        const val START_EGT_C = 450.0
        const val DISTANCE_DROP_KM = 0.01
        const val DEFAULT_CONFIRMATIONS = 4
        const val DEFAULT_MAX_DISTANCE_KM = 2000.0
    }
}
