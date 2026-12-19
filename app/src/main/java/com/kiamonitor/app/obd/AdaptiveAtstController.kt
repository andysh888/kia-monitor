/*
 * Автомат адаптивного таймаута ELM327.
 * Собирает статистику физических диагностических транзакций, проводит baseline/trial,
 * откатывается при ошибках и публикует фактически установленную и подтверждённую ступень.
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
    UNEXPECTED_SERVICE,
    UNEXPECTED_PID,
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
    val appliedMs: Int? = null,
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

    private var state = AtstState.DISABLED
    private var confirmedIndex = 0
    private var confirmedKnown = false
    private var appliedIndex = 0
    private var appliedKnown = false
    private var trialIndex = -1
    private var trialApplied = false
    private var pendingStep: AtstStep? = null

    private var baselineSuccess = 0
    private var trialSuccess = 0
    private var trialAttempts = 0
    private var trialStartedAt = 0L

    private val coverage = mutableMapOf<AtstTransactionKind, Int>()
    private val coverageKeys = mutableMapOf<String, Int>()
    private val knownGood = mutableSetOf<String>()
    private val knownGoodKinds = mutableMapOf<String, AtstTransactionKind>()
    private val usedMultiServices = mutableSetOf<Int>()
    private val baselineWindow = ArrayDeque<Boolean>()
    private val trialWindow = ArrayDeque<Boolean>()
    private var consecutiveErrors = 0
    private val trialSameRequestErrors = mutableMapOf<String, Int>()
    private var baselineOtherKeys: Set<String> = emptySet()
    private var recheckAtConfirmed = false

    private var safetyBlocked = false
    private var safetyReason = ""
    private var temporarySafetyAbort = false
    private var safetyResumeAt = 0L
    private var safetyResumeCount = 0
    private var criticalRetryKey: String? = null
    private var multiRetryRequested = false
    private var lastMultiEnabled = multiEnabled()

    /** Сбрасывает эксперимент и начинает baseline с ATST32 после нового подключения. */
    @Synchronized
    fun onConnected() {
        resetCounters()
        confirmedIndex = 0
        confirmedKnown = false
        appliedIndex = 0
        appliedKnown = false
        trialIndex = -1
        trialApplied = false
        baselineSuccess = 0
        safetyResumeCount = 0
        temporarySafetyAbort = false
        safetyResumeAt = 0L
        recheckAtConfirmed = false
        lastMultiEnabled = multiEnabled()
        if (!enabled) {
            state = AtstState.DISABLED
            pendingStep = AdaptiveAtstConfig.STEPS.first()
            publish("fixed 200 ms requested")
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
        appliedIndex = 0
        appliedKnown = false
        trialIndex = -1
        trialApplied = false
        pendingStep = null
        baselineSuccess = 0
        safetyResumeCount = 0
        temporarySafetyAbort = false
        safetyResumeAt = 0L
        recheckAtConfirmed = false
        publish("disconnected")
    }

    /** Возвращает ступень, которую нужно отправить командой ATST, и снимает её из очереди. */
    @Synchronized
    fun takePendingStep(): AtstStep? {
        val step = pendingStep ?: return null
        pendingStep = null
        return step
    }

    /** Фактически применённая ступень ATST; null, если состояние адаптера неизвестно. */
    @Synchronized
    fun appliedMs(): Int? = if (appliedKnown) {
        AdaptiveAtstConfig.STEPS[appliedIndex].nominalMs
    } else {
        null
    }

    /** Учитывает результат команды ATST: applied меняется только после явного OK. */
    @Synchronized
    fun onAtstCommandResult(step: AtstStep, success: Boolean) {
        if (!success) {
            val restore = appliedKnown && confirmedKnown
            appliedKnown = false
            trialApplied = false
            state = AtstState.SUSPENDED
            pendingStep = if (restore) AdaptiveAtstConfig.STEPS[confirmedIndex] else null
            publish("ATST ${step.nominalMs} ms rejected -> applied unknown")
            return
        }

        appliedIndex = step.index
        appliedKnown = true
        if (step.index == 0 && (!enabled || state == AtstState.BASELINE)) {
            confirmedIndex = 0
            confirmedKnown = true
            if (!enabled) state = AtstState.STABLE
        }
        if (state == AtstState.TRIAL && step.index == trialIndex) {
            trialApplied = true
            trialStartedAt = clockMs()
            trialSuccess = 0
            trialAttempts = 0
            coverage.clear()
            coverageKeys.clear()
            trialWindow.clear()
            trialSameRequestErrors.clear()
            consecutiveErrors = 0
        }
        publish("ATST ${step.nominalMs} ms applied")
    }

    /** Учитывает одиночную физическую диагностическую транзакцию. */
    @Synchronized
    fun onTransaction(transaction: AtstTransaction) {
        if (!enabled || transaction.kind == AtstTransactionKind.IGNORED) return
        if (state == AtstState.DISABLED) return

        if (handleMultiSettingChange()) return
        if (!isParticipating(transaction)) return

        if (transaction.success && transaction.fullResponse) {
            knownGood += transaction.key
            knownGoodKinds[transaction.key] = transaction.kind
        }
        transaction.service?.let { service ->
            if (transaction.multi) usedMultiServices += service
        }

        when (state) {
            AtstState.BASELINE -> onBaseline(transaction)
            AtstState.TRIAL -> if (trialApplied) onTrial(transaction)
            AtstState.STABLE, AtstState.SUSPENDED -> onStable(transaction)
            AtstState.ROLLBACK -> onStable(transaction)
            AtstState.DISABLED -> Unit
        }
    }

    /** Учитывает multi-транзакцию и при неполном ответе в trial требует retry на stable. */
    @Synchronized
    fun onMultiTransaction(transaction: AtstTransaction) {
        if (state == AtstState.TRIAL && trialApplied &&
            (!transaction.success || !transaction.fullResponse)
        ) {
            onTransaction(transaction)
            rollbackToConfirmed(
                reason = "multi incomplete -> retry on stable",
                suspend = true,
                temporary = false,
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

    /** Забирает флаг повтора только для конкретного критического запроса. */
    @Synchronized
    fun consumeCriticalRetry(key: String): Boolean {
        val retry = criticalRetryKey == key
        criticalRetryKey = null
        return retry
    }

    /**
     * Обновляет контекст безопасности.
     *
     * В достоверном NORMAL без подозрения низкая скорость не блокирует trial;
     * при устаревшем/неизвестном состоянии DPF, прожиге, ручной диагностике
     * и переподключении испытания запрещены.
     */
    @Synchronized
    fun updateSafetyContext(
        regenActive: Boolean,
        regenSuspected: Boolean,
        approachOrStop: Boolean,
        manualDiagnostics: Boolean,
        reconnecting: Boolean,
        normalReliable: Boolean,
    ) {
        if (!enabled) return
        val reasons = buildList {
            if (regenActive) add("regen")
            if (regenSuspected) add("suspected")
            if (manualDiagnostics) add("manual")
            if (reconnecting) add("reconnect")
            if (!normalReliable) {
                add(if (approachOrStop) "stale_dpf/speed" else "stale_dpf")
            }
        }
        val blocked = reasons.isNotEmpty()
        val reason = reasons.joinToString("+")
        val previousBlocked = safetyBlocked
        val previousReason = safetyReason
        safetyBlocked = blocked
        safetyReason = reason
        if (blocked != previousBlocked || reason != previousReason) {
            if (blocked) {
                onLog("ATST: safety block ($reason)")
            } else {
                onLog("ATST: safety clear")
            }
        }

        if (blocked && state == AtstState.TRIAL) {
            rollbackToConfirmed(
                reason = "unsafe: $reason -> trial aborted",
                suspend = true,
                temporary = true,
            )
        }

        if (state == AtstState.TRIAL && trialApplied && trialStartedAt > 0L &&
            clockMs() - trialStartedAt >= AdaptiveAtstConfig.TRIAL_MAX_ACTIVE_MS
        ) {
            rollbackToConfirmed("trial timeout", suspend = true, temporary = false)
        }

        if (!blocked &&
            state == AtstState.SUSPENDED &&
            temporarySafetyAbort &&
            safetyResumeCount < AdaptiveAtstConfig.MAX_SAFETY_RESUMES &&
            clockMs() >= safetyResumeAt
        ) {
            safetyResumeCount++
            temporarySafetyAbort = false
            safetyResumeAt = 0L
            onLog("ATST: resume trial after safety pause ($safetyResumeCount)")
            startTrialAt(confirmedIndex + 1)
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

    /** true, когда ступень испытания фактически применена и идёт сбор статистики. */
    @Synchronized
    fun isTrialActive(): Boolean = state == AtstState.TRIAL && trialApplied

    private fun handleMultiSettingChange(): Boolean {
        val currentMulti = multiEnabled()
        if (currentMulti == lastMultiEnabled) return false
        lastMultiEnabled = currentMulti
        clearBaselineAndCoverage()
        when (state) {
            AtstState.TRIAL, AtstState.SUSPENDED, AtstState.STABLE, AtstState.ROLLBACK -> {
                trialApplied = false
                trialIndex = -1
                recheckAtConfirmed = true
                state = AtstState.BASELINE
                pendingStep = AdaptiveAtstConfig.STEPS[confirmedIndex]
                publish("multi setting changed -> recheck at confirmed step")
            }

            AtstState.BASELINE -> {
                recheckAtConfirmed = false
                pendingStep = null
                publish("multi setting changed -> baseline recollect")
            }

            AtstState.DISABLED -> Unit
        }
        return true
    }

    private fun clearBaselineAndCoverage() {
        baselineSuccess = 0
        baselineWindow.clear()
        knownGood.clear()
        knownGoodKinds.clear()
        usedMultiServices.clear()
        coverage.clear()
        coverageKeys.clear()
        baselineOtherKeys = emptySet()
        trialSameRequestErrors.clear()
        trialWindow.clear()
        consecutiveErrors = 0
    }

    private fun onBaseline(transaction: AtstTransaction) {
        val qualified = isQualified(transaction)
        baselineWindow.addLast(qualified)
        while (baselineWindow.size > AdaptiveAtstConfig.ERROR_WINDOW) {
            baselineWindow.removeFirst()
        }
        consecutiveErrors = if (qualified) {
            consecutiveErrors + 1
        } else {
            0
        }

        if (qualified) {
            if (consecutiveErrors >= AdaptiveAtstConfig.MAX_CONSECUTIVE_ERRORS ||
                baselineWindow.count { it } >= AdaptiveAtstConfig.MAX_ERRORS_IN_WINDOW
            ) {
                state = AtstState.SUSPENDED
                temporarySafetyAbort = false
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
            if (recheckAtConfirmed) {
                recheckAtConfirmed = false
                startTrialAt(confirmedIndex)
            } else {
                startTrialAt(confirmedIndex + 1)
            }
        }
    }

    private fun onTrial(transaction: AtstTransaction) {
        trialAttempts++
        if (transaction.critical && isQualified(transaction)) {
            confirmedIndex = 0
            criticalRetryKey = transaction.key
            rollbackToConfirmed("critical ${transaction.kind} -> 200 ms", suspend = true, temporary = false)
            return
        }
        val elapsed = if (trialStartedAt > 0L) clockMs() - trialStartedAt else 0L
        if (elapsed >= AdaptiveAtstConfig.TRIAL_MAX_ACTIVE_MS) {
            rollbackToConfirmed("trial time limit", suspend = true, temporary = false)
            return
        }

        val qualified = isQualified(transaction)
        trialWindow.addLast(qualified)
        while (trialWindow.size > AdaptiveAtstConfig.ERROR_WINDOW) {
            trialWindow.removeFirst()
        }
        consecutiveErrors = if (qualified) {
            consecutiveErrors + 1
        } else {
            0
        }

        if (qualified) {
            trialSuccess = 0
            coverage.clear()
            coverageKeys.clear()
            val sameRequestErrors = (trialSameRequestErrors[transaction.key] ?: 0) + 1
            trialSameRequestErrors[transaction.key] = sameRequestErrors

            val rollback = consecutiveErrors >= AdaptiveAtstConfig.MAX_CONSECUTIVE_ERRORS ||
                trialWindow.count { it } >= AdaptiveAtstConfig.MAX_ERRORS_IN_WINDOW ||
                sameRequestErrors >= AdaptiveAtstConfig.MAX_SAME_REQUEST_ERRORS ||
                trialAttempts >= AdaptiveAtstConfig.TRIAL_MAX_ATTEMPTS

            if (rollback) {
                rollbackToConfirmed(
                    reason = "trial error threshold -> rollback",
                    suspend = true,
                    temporary = false,
                )
            }
            return
        }

        if (!transaction.success || !transaction.fullResponse) return

        trialSuccess++
        coverage[transaction.kind] = (coverage[transaction.kind] ?: 0) + 1
        coverageKeys[transaction.key] = (coverageKeys[transaction.key] ?: 0) + 1

        if (trialSuccess >= AdaptiveAtstConfig.TRIAL_SUCCESS && coverageComplete()) {
            confirmedIndex = trialIndex
            confirmedKnown = true
            trialApplied = false
            trialIndex = -1
            state = AtstState.STABLE
            pendingStep = null
            publish("step ${AdaptiveAtstConfig.STEPS[confirmedIndex].nominalMs} ms stable")
            if (confirmedIndex < AdaptiveAtstConfig.STEPS.lastIndex) {
                startTrialAt(confirmedIndex + 1)
            }
            return
        }

        if (trialAttempts >= AdaptiveAtstConfig.TRIAL_MAX_ATTEMPTS) {
            rollbackToConfirmed("trial attempt limit", suspend = true, temporary = false)
        }
    }

    private fun onStable(transaction: AtstTransaction) {
        if (transaction.success && transaction.fullResponse) {
            consecutiveErrors = 0
            return
        }
        if (!isQualified(transaction)) return

        consecutiveErrors++
        if (transaction.critical) {
            if (confirmedIndex > 0) {
                confirmedIndex = 0
                pendingStep = AdaptiveAtstConfig.STEPS[0]
                criticalRetryKey = transaction.key
                temporarySafetyAbort = false
                state = AtstState.SUSPENDED
                publish("critical -> rollback to 200 ms")
            } else {
                pendingStep = null
                criticalRetryKey = null
                temporarySafetyAbort = false
                state = AtstState.SUSPENDED
                publish("critical at 200 ms -> recovery policy")
            }
            return
        }

        if (consecutiveErrors >= AdaptiveAtstConfig.MAX_CONSECUTIVE_ERRORS) {
            if (confirmedIndex > 0) {
                confirmedIndex--
                pendingStep = AdaptiveAtstConfig.STEPS[confirmedIndex]
                temporarySafetyAbort = false
                state = AtstState.SUSPENDED
                publish("stable degradation -> ${AdaptiveAtstConfig.STEPS[confirmedIndex].nominalMs} ms")
            } else {
                pendingStep = null
                temporarySafetyAbort = false
                state = AtstState.SUSPENDED
                publish("unstable at 200 ms -> recovery policy")
            }
        }
    }

    private fun startTrialAt(index: Int) {
        if (index > AdaptiveAtstConfig.STEPS.lastIndex) {
            state = AtstState.STABLE
            trialApplied = false
            trialIndex = -1
            pendingStep = null
            publish("all ATST steps stable")
            return
        }
        trialIndex = index
        trialApplied = false
        trialSuccess = 0
        trialAttempts = 0
        trialStartedAt = 0L
        coverage.clear()
        coverageKeys.clear()
        trialSameRequestErrors.clear()
        trialWindow.clear()
        consecutiveErrors = 0
        baselineOtherKeys = knownGoodKinds
            .filterValues { it == AtstTransactionKind.OTHER }
            .keys
            .toSet()
        criticalRetryKey = null
        multiRetryRequested = false
        state = AtstState.TRIAL
        pendingStep = AdaptiveAtstConfig.STEPS[index]
        publish("trial requested ${AdaptiveAtstConfig.STEPS[index].nominalMs} ms")
    }

    private fun rollbackToConfirmed(reason: String, suspend: Boolean, temporary: Boolean) {
        state = if (suspend) AtstState.SUSPENDED else AtstState.STABLE
        trialApplied = false
        trialIndex = -1
        pendingStep = AdaptiveAtstConfig.STEPS[confirmedIndex]
        trialSuccess = 0
        trialAttempts = 0
        coverage.clear()
        coverageKeys.clear()
        trialWindow.clear()
        trialSameRequestErrors.clear()
        consecutiveErrors = 0
        temporarySafetyAbort = temporary
        safetyResumeAt = if (temporary) {
            clockMs() + AdaptiveAtstConfig.SAFETY_RESUME_COOLDOWN_MS
        } else {
            0L
        }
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
        if (knownGoodKinds.values.any { it == AtstTransactionKind.TCM } &&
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
        return baselineOtherKeys.all { key -> (coverageKeys[key] ?: 0) >= 1 }
    }

    private fun isParticipating(transaction: AtstTransaction): Boolean =
        (transaction.success && transaction.fullResponse) || isQualified(transaction)

    private fun isQualified(transaction: AtstTransaction): Boolean {
        if (transaction.success && transaction.fullResponse) return false
        val known = transaction.key in knownGood
        return when (transaction.error) {
            AtstError.NONE -> !transaction.success && known
            AtstError.NO_DATA -> known || transaction.critical
            AtstError.UNKNOWN -> true
            AtstError.NO_RESPONSE,
            AtstError.HOST_TIMEOUT,
            AtstError.INCOMPLETE_ISOTP,
            AtstError.LOST_PROMPT,
            AtstError.UNEXPECTED_ECU,
            AtstError.UNEXPECTED_SERVICE,
            AtstError.UNEXPECTED_PID,
            AtstError.INCOMPLETE_DATA,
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
        coverageKeys.clear()
        knownGood.clear()
        knownGoodKinds.clear()
        usedMultiServices.clear()
        baselineWindow.clear()
        trialWindow.clear()
        trialSameRequestErrors.clear()
        baselineOtherKeys = emptySet()
        consecutiveErrors = 0
        safetyBlocked = false
        safetyReason = ""
        temporarySafetyAbort = false
        safetyResumeAt = 0L
        criticalRetryKey = null
        multiRetryRequested = false
    }

    private fun publish(event: String) {
        val confirmed = if (state == AtstState.DISABLED || !confirmedKnown) {
            null
        } else {
            AdaptiveAtstConfig.STEPS[confirmedIndex].nominalMs
        }
        val applied = if (appliedKnown) {
            AdaptiveAtstConfig.STEPS[appliedIndex].nominalMs
        } else {
            null
        }
        _status.value = AdaptiveAtstStatus(
            enabled = enabled,
            state = state,
            confirmedMs = confirmed,
            appliedMs = applied,
            activeMs = applied,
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
            "ATST: $event (state=$state applied=$applied confirmed=$confirmed " +
                "base=$baselineSuccess trial=$trialSuccess" +
                if (coverageText.isNotEmpty()) " cov=[$coverageText])" else ")",
        )
    }
}
