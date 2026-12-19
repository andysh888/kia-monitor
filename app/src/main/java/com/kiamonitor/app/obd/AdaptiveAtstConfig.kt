/*
 * Конфигурация адаптивного таймаута ELM327 (ATST).
 * Содержит ступени ATST, пороги baseline/trial и параметры защиты мониторинга.
 */
package com.kiamonitor.app.obd

/** Одна подтверждённая ступень ATST: hex-код для ELM327 и номинальное время. */
data class AtstStep(
    val index: Int,
    val code: String,
    val nominalMs: Int,
)

/** Единая конфигурация экспериментального адаптивного ATST. */
object AdaptiveAtstConfig {

    const val ENABLED = false

    val STEPS: List<AtstStep> = listOf(
        AtstStep(0, "32", 200),
        AtstStep(1, "28", 160),
        AtstStep(2, "20", 128),
        AtstStep(3, "19", 100),
        AtstStep(4, "14", 80),
    )

    const val BASELINE_SUCCESS = 60

    const val TRIAL_SUCCESS = 50

    const val MAX_CONSECUTIVE_ERRORS = 5

    const val MAX_ERRORS_IN_WINDOW = 3

    const val ERROR_WINDOW = 50

    const val MAX_SAME_REQUEST_ERRORS = 2

    const val TRIAL_MAX_ATTEMPTS = 100

    const val TRIAL_MAX_ACTIVE_MS = 10 * 60 * 1_000L

    const val ED03_MIN_TRIAL = 5

    const val TCM_MIN_TRIAL = 5

    const val EOF1_MIN_TRIAL = 3

    const val MODE01_MIN_TRIAL = 5

    const val MULTI01_MIN_TRIAL = 3

    const val OTHER_MIN_TRIAL = 1

    const val SAFETY_RESUME_COOLDOWN_MS = 30_000L

    const val MAX_SAFETY_RESUMES = 2
}
