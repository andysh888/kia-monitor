/*
 * Автомат адаптивного таймаута ELM327.
 * Собирает статистику физических диагностических транзакций, проводит baseline/trial,
 * откатывается при ошибках и публикует подтверждённую ступень для UI.
 */
package com.kiamonitor.app.obd

import android.os.SystemClock
import com.kiamonitor.app.settings.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Состояние эксперимента с ATST. */
enum class AtstState { DISABLED, BASELINE, TRIAL, ROLLBACK, STABLE, SUSPENDED }

/** Тип физической диагностической транзакции для покрытия trial. */
enum class AtstTransactionKind {
    ED03,
    TCM,
    EOF1,
    MODE01_SHORT,
    MULTI01,
    OTHER,
    IGNORED,
}

/** Классификация ошибки для решения о квалифицированном сбое ATST. */
enum class AtstError {
    NONE,
    NO_RESPONSE,
    HOST_TIMEOUT,
    INCOMPLETE_ISOTP,
    LOST_PROMPT,
    UNEXPECTED_ECU,
    INCOMPLETE_DATA,
    NO_DATA,
    NRC,
    UNSUPPORTED,
    COMMAND_ERROR,
    BLUETOOTH,
    CANCELLED,
    UNKNOWN,
}

/** Описание одной физической диагностической транзакции. */
data class AtstTransaction(
    val key: String,
    val kind: AtstTransactionKind,
    val success: Boolean,
    val error: AtstError = AtstError.NONE,
    val multi: Boolean = false,
    val critical: Boolean = false,
    val fullResponse: Boolean = true,
    val service: Int? = null,
)

/** Публикуемое состояние оптимизатора для UI и лога. */
data class AdaptiveAtstStatus(
    val enabled: Boolean = AdaptiveAtstConfig.ENABLED,
    val state: AtstState = AtstState.DISABLED,
    val confirmedMs: Int? = null,
    val activeMs: Int? = null,
    val trialMs: Int? = null,
    val baselineSuccess: Int = 0,
    val trialSuccess: Int = 0,
    val lastEvent: String = "",
)

/**
 * Контроллер адаптивного ATST.
 *
 * Не отправляет команды адаптеру: он лишь формирует следующую ступень и принимает
 * результат ATST-команды. Отправкой занимается Elm327Client под общим Mutex.
 */
class AdaptiveAtstController(
    private val enabled: Boolean = AdaptiveAtstConfig.ENABLED,
    private val clockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val multiEnabled: () -> Boolean = { SettingsRepository.settings.value.multiPid },
    private val multiStatus: () -> MultiPidStatus = { MultiPidState.status.value },
    private val onLog: (String) -> Unit = {},
) {

    private val _status = MutableStateFlow(AdaptiveAtstStatus(enabled = enabled))
    val status = _status.asStateFlow()

    private var state = if (enabled) AtstState.DISABLED else AtstState.DISABLED
    private var confirmedIndex = 0
    private var confirmedKnown = false
    private var activeIndex = 0
    private var trialIndex = -1
    private var pendingStep: AtstStep? = null

    private var baselineSuccess = 0
    private var trialSuccess = 0
    private var trialAttempts = 0
    private var trialStartedAt = 0L

    private val coverage = mutableMapOf<AtstTransactionKind, Int>()
    private val knownGood = mutableSetOf<String>()
    private val usedMultiServices = mutableSetOf<Int>()
    private val baselineWindow = ArrayDeque<Boolean>()
    private val trialWindow = ArrayDeque<Boolean>()
    private var consecutiveErrors = 0
    private val trialSameRequestErrors = mutableMapOf<String, Int>()

    private var safetyBlocked = false
    private var criticalRetryRequested = false
    private var multiRetryRequested = false
    private var lastMultiEnabled = multiEnabled()

    /** Сбрасывает эксперимент и начинает baseline с ATST32 после нового подключения. */
    @Synchronized
    fun onConnected() {
        resetCounters()
        confirmedIndex = 0
        confirmedKnown = false
        activeIndex = 0
        trialIndex = -1
        baselineSuccess = 0
        lastMultiEnabled = multiEnabled()
        if (!enabled) {
            state = AtstState.DISABLED
            pendingStep = null
            publish("ATST disabled")
            return
        }
        state = AtstState.BASELINE
        pendingStep = AdaptiveAtstConfig.STEPS.first()
        publish("baseline start")
    }

    /** Полностью сбрасывает состояние при отключении адаптера. */
    @Synchronized
    fun onDisconnected() {
        resetCounters()
        state = AtstState.DISABLED
        confirmedIndex = 0
        confirmedKnown = false
        activeIndex = 0
        trialIndex = -1
        pendingStep = null
        baselineSuccess = 0
        publish("disconnected")
    }

    /** Возвращает ступень, которую нужно отправить командой ATST, и снимает её из очереди. */
    @Synchronized
    fun takePendingStep(): AtstStep? {
        val step = pendingStep ?: return null
        pendingStep = null
        return step
    }

    /** Учитывает результат команды ATST: подтверждённое значение меняется только после OK. */
    @Synchronized
    fun onAtstCommandResult(step: AtstStep, success: Boolean) {
        if (!success) {
            val restore = confirmedKnown && activeIndex != confirmedIndex
            state = AtstState.SUSPENDED
            activeIndex = confirmedIndex
            pendingStep = if (restore) AdaptiveAtstConfig.STEPS[confirmedIndex] else null
            publish("ATST ${step.nominalMs} ms rejected -> suspend")
            return
        }

        activeIndex = step.index
        if (state == AtstState.BASELINE && step.index == 0) {
            confirmedIndex = 0
            confirmedKnown = true
        }
        publish("ATST ${step.nominalMs} ms applied")
    }

    /** Учитывает одиночную физическую диагностическую транзакцию. */
    @Synchronized
    fun onTransaction(transaction: AtstTransaction) {
        if (!enabled || transaction.kind == AtstTransactionKind.IGNORED) return
        if (state == AtstState.DISABLED) return

        val currentMulti = multiEnabled()
        if (currentMulti != lastMultiEnabled) {
            lastMultiEnabled = currentMulti
            when (state) {
                AtstState.TRIAL ->
                    rollbackToConfirmed("multi setting changed -> recheck", suspend = true)

                AtstState.STABLE, AtstState.BASELINE -> {
                    state = AtstState.BASELINE
                    baselineSuccess = 0
                    baselineWindow.clear()
                    coverage.clear()
                    pendingStep = null
                    publish("multi setting changed -> baseline recollect")
                }

                else -> Unit
            }
        }

        transaction.service?.let { service ->
            if (transaction.multi) usedMultiServices += service
        }
        if (transaction.success && transaction.fullResponse) {
            knownGood += transaction.key
        }

        when (state) {
            AtstState.BASELINE -> onBaseline(transaction)
            AtstState.TRIAL -> onTrial(transaction)
            AtstState.STABLE, AtstState.ROLLBACK -> onStable(transaction)
            AtstState.SUSPENDED, AtstState.DISABLED -> Unit
        }
    }

    /** Учитывает multi-транзакцию и при неполном ответе в trial требует retry на stable. */
    @Synchronized
    fun onMultiTransaction(transaction: AtstTransaction) {
        if (state == AtstState.TRIAL && (!transaction.success || !transaction.fullResponse)) {
            onTransaction(transaction)
            rollbackToConfirmed(
                reason = "multi incomplete -> retry on stable",
                suspend = true,
            )
            multiRetryRequested = true
        } else {
            onTransaction(transaction)
        }
    }

    /** Забирает флаг необходимости повторить multi-транзакцию на stable. */
    @Synchronized
    fun consumeMultiRetry(): Boolean {
        val retry = multiRetryRequested
        multiRetryRequested = false
        return retry
    }

    /** Забирает флаг немедленного повтора критического запроса. */
    @Synchronized
    fun consumeCriticalRetry(): Boolean {
        val retry = criticalRetryRequested
        criticalRetryRequested = false
        return retry
    }

    /**
     * Обновляет контекст безопасности. При подозрении/активном прожиге, остановке,
     * ручной диагностике или переподключении trial немедленно прекращается.
     */
    @Synchronized
    fun updateSafetyContext(
        regenActive: Boolean,
        regenSuspected: Boolean,
        approachOrStop: Boolean,
        manualDiagnostics: Boolean,
        reconnecting: Boolean,
    ) {
        safetyBlocked = regenActive || regenSuspected || approachOrStop ||
            manualDiagnostics || reconnecting
        if (safetyBlocked && state == AtstState.TRIAL) {
            rollbackToConfirmed("unsafe context -> trial aborted", suspend = true)
        }
    }

    /** Ручные AT-настройки адаптера требуют нового подключения и сброса эксперимента. */
    @Synchronized
    fun onManualAtSetting(command: String) {
        val normalized = command.uppercase().replace(" ", "")
        if (normalized.startsWith("ATST") ||
            normalized.startsWith("ATAT") ||
            normalized == "ATZ" ||
            normalized.startsWith("ATSP")
        ) {
            onDisconnected()
            onLog("ATST reset: manual AT command $normalized")
        }
    }

    /** true, когда оптимизатор проводит испытание ступени. */
    @Synchronized
    fun isTrialActive(): Boolean = state == AtstState.TRIAL

    private fun onBaseline(transaction: AtstTransaction) {
        val qualified = isQualified(transaction)
        baselineWindow.addLast(qualified)
        while (baselineWindow.size > AdaptiveAtstConfig.ERROR_WINDOW) {
            baselineWindow.removeFirst()
        }
        consecutiveErrors = if (qualified) consecutiveErrors + 1 else 0

        if (qualified) {
            if (consecutiveErrors >= AdaptiveAtstConfig.MAX_CONSECUTIVE_ERRORS ||
                baselineWindow.count { it } >= AdaptiveAtstConfig.MAX_ERRORS_IN_WINDOW
            ) {
                state = AtstState.SUSPENDED
                pendingStep = null
                publish("baseline unstable at ATST32 -> suspend")
            }
            return
        }

        if (transaction.success && transaction.fullResponse) {
            baselineSuccess++
        }
        if (baselineSuccess >= AdaptiveAtstConfig.BASELINE_SUCCESS &&
            multiSettled() &&
            !safetyBlocked
        ) {
            startTrial()
        }
    }

    private fun onTrial(transaction: AtstTransaction) {
        trialAttempts++
        val elapsed = clockMs() - trialStartedAt
        if (trialAttempts >= AdaptiveAtstConfig.TRIAL_MAX_ATTEMPTS ||
            elapsed >= AdaptiveAtstConfig.TRIAL_MAX_ACTIVE_MS
        ) {
            rollbackToConfirmed("trial limit reached", suspend = true)
            return
        }

        val qualified = isQualified(transaction)
        trialWindow.addLast(qualified)
        while (trialWindow.size > AdaptiveAtstConfig.ERROR_WINDOW) {
            trialWindow.removeFirst()
        }
        consecutiveErrors = if (qualified) consecutiveErrors + 1 else 0

        if (qualified) {
            trialSuccess = 0
            coverage.clear()
            val sameRequestErrors = (trialSameRequestErrors[transaction.key] ?: 0) + 1
            trialSameRequestErrors[transaction.key] = sameRequestErrors

            val rollback = transaction.critical ||
                consecutiveErrors >= AdaptiveAtstConfig.MAX_CONSECUTIVE_ERRORS ||
                trialWindow.count { it } >= AdaptiveAtstConfig.MAX_ERRORS_IN_WINDOW ||
                sameRequestErrors >= AdaptiveAtstConfig.MAX_SAME_REQUEST_ERRORS

            if (rollback) {
                criticalRetryRequested = transaction.critical
                rollbackToConfirmed(
                    reason = if (transaction.critical) {
                        "critical ${transaction.kind} error -> rollback"
                    } else {
                        "trial error threshold -> rollback"
                    },
                    suspend = true,
                )
            }
            return
        }

        if (!transaction.success || !transaction.fullResponse) return

        trialSuccess++
        coverage[transaction.kind] = (coverage[transaction.kind] ?: 0) + 1
        trialSameRequestErrors[transaction.key] = 0

        if (trialSuccess >= AdaptiveAtstConfig.TRIAL_SUCCESS && coverageComplete()) {
            confirmedIndex = trialIndex
            confirmedKnown = true
            publish("step ${AdaptiveAtstConfig.STEPS[confirmedIndex].nominalMs} ms stable")
            if (confirmedIndex < AdaptiveAtstConfig.STEPS.lastIndex) {
                startTrialAt(confirmedIndex + 1)
            } else {
                state = AtstState.STABLE
                pendingStep = null
            }
        }
    }

    private fun onStable(transaction: AtstTransaction) {
        if (!isQualified(transaction)) {
            consecutiveErrors = 0
            return
        }

        consecutiveErrors++
        if (transaction.critical || consecutiveErrors >= AdaptiveAtstConfig.MAX_CONSECUTIVE_ERRORS) {
            confirmedIndex = if (transaction.critical) {
                0
            } else {
                (confirmedIndex - 1).coerceAtLeast(0)
            }
            criticalRetryRequested = transaction.critical
            state = AtstState.SUSPENDED
            pendingStep = AdaptiveAtstConfig.STEPS[confirmedIndex]
            publish("stable degradation -> ${AdaptiveAtstConfig.STEPS[confirmedIndex].nominalMs} ms")
        }
    }

    private fun startTrial() {
        startTrialAt(confirmedIndex + 1)
    }

    private fun startTrialAt(index: Int) {
        if (index > AdaptiveAtstConfig.STEPS.lastIndex) {
            state = AtstState.STABLE
            pendingStep = null
            publish("all ATST steps stable")
            return
        }
        trialIndex = index
        activeIndex = index
        trialSuccess = 0
        trialAttempts = 0
        trialStartedAt = clockMs()
        coverage.clear()
        trialSameRequestErrors.clear()
        trialWindow.clear()
        consecutiveErrors = 0
        state = AtstState.TRIAL
        pendingStep = AdaptiveAtstConfig.STEPS[index]
        publish("trial ${AdaptiveAtstConfig.STEPS[index].nominalMs} ms")
    }

    private fun rollbackToConfirmed(reason: String, suspend: Boolean) {
        state = if (suspend) AtstState.SUSPENDED else AtstState.STABLE
        activeIndex = confirmedIndex
        trialIndex = -1
        pendingStep = AdaptiveAtstConfig.STEPS[confirmedIndex]
        trialSuccess = 0
        trialAttempts = 0
        coverage.clear()
        trialWindow.clear()
        trialSameRequestErrors.clear()
        consecutiveErrors = 0
        publish("rollback: $reason")
    }

    private fun multiSettled(): Boolean {
        if (!multiEnabled()) return true
        if (usedMultiServices.isEmpty()) return true
        return usedMultiServices.all { service ->
            multiStatus().forService(service) != MultiPidCapability.UNKNOWN
        }
    }

    private fun coverageComplete(): Boolean {
        if ((coverage[AtstTransactionKind.ED03] ?: 0) < AdaptiveAtstConfig.ED03_MIN_TRIAL) {
            return false
        }
        if (knownGood.any { it.startsWith("21:") || it == "22:01A0" } &&
            (coverage[AtstTransactionKind.TCM] ?: 0) < AdaptiveAtstConfig.TCM_MIN_TRIAL
        ) {
            return false
        }
        if ((coverage[AtstTransactionKind.EOF1] ?: 0) < AdaptiveAtstConfig.EOF1_MIN_TRIAL) {
            return false
        }
        if ((coverage[AtstTransactionKind.MODE01_SHORT] ?: 0) <
            AdaptiveAtstConfig.MODE01_MIN_TRIAL
        ) {
            return false
        }
        if (multiEnabled() &&
            multiStatus().mode01 == MultiPidCapability.AVAILABLE &&
            (coverage[AtstTransactionKind.MULTI01] ?: 0) <
            AdaptiveAtstConfig.MULTI01_MIN_TRIAL
        ) {
            return false
        }
        return (coverage[AtstTransactionKind.OTHER] ?: 0) >=
            AdaptiveAtstConfig.OTHER_MIN_TRIAL
    }

    private fun isQualified(transaction: AtstTransaction): Boolean {
        if (transaction.success && transaction.fullResponse) return false
        val known = transaction.key in knownGood
        return when (transaction.error) {
            AtstError.NONE -> !transaction.success && known
            AtstError.NO_DATA -> known || transaction.critical
            AtstError.NO_RESPONSE,
            AtstError.HOST_TIMEOUT,
            AtstError.INCOMPLETE_ISOTP,
            AtstError.LOST_PROMPT,
            AtstError.UNEXPECTED_ECU,
            AtstError.INCOMPLETE_DATA,
            AtstError.UNKNOWN,
            -> known || transaction.critical

            AtstError.NRC,
            AtstError.UNSUPPORTED,
            AtstError.COMMAND_ERROR,
            AtstError.BLUETOOTH,
            AtstError.CANCELLED,
            -> false
        }
    }

    private fun resetCounters() {
        baselineSuccess = 0
        trialSuccess = 0
        trialAttempts = 0
        trialStartedAt = 0L
        coverage.clear()
        knownGood.clear()
        usedMultiServices.clear()
        baselineWindow.clear()
        trialWindow.clear()
        trialSameRequestErrors.clear()
        consecutiveErrors = 0
        safetyBlocked = false
        criticalRetryRequested = false
        multiRetryRequested = false
    }

    private fun publish(event: String) {
        val confirmed = if (state == AtstState.DISABLED || !confirmedKnown) {
            null
        } else {
            AdaptiveAtstConfig.STEPS[confirmedIndex].nominalMs
        }
        _status.value = AdaptiveAtstStatus(
            enabled = enabled,
            state = state,
            confirmedMs = confirmed,
            activeMs = AdaptiveAtstConfig.STEPS[activeIndex].nominalMs,
            trialMs = if (state == AtstState.TRIAL && trialIndex >= 0) {
                AdaptiveAtstConfig.STEPS[trialIndex].nominalMs
            } else {
                null
            },
            baselineSuccess = baselineSuccess,
            trialSuccess = trialSuccess,
            lastEvent = event,
        )
        val coverageText = coverage.entries.joinToString(",") { "${it.key}=${it.value}" }
        onLog(
            "ATST: $event (state=$state base=$baselineSuccess trial=$trialSuccess" +
                if (coverageText.isNotEmpty()) " cov=[$coverageText])" else ")",
        )
    }
}
