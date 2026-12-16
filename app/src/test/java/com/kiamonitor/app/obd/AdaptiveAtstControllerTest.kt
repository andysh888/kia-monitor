package com.kiamonitor.app.obd

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveAtstControllerTest {

    private var now = 1_000L
    private var multiEnabled = false
    private var multiStatus = MultiPidStatus()

    private fun controller(): AdaptiveAtstController = AdaptiveAtstController(
        clockMs = { now },
        multiEnabled = { multiEnabled },
        multiStatus = { multiStatus },
    )

    private fun connectedController(): AdaptiveAtstController {
        val controller = controller()
        controller.onConnected()
        val step = controller.takePendingStep()
        controller.onAtstCommandResult(step!!, true)
        return controller
    }

    private fun success(
        kind: AtstTransactionKind = AtstTransactionKind.OTHER,
        key: String = "22:ED94",
        service: Int = 0x22,
    ) = AtstTransaction(
        key = key,
        kind = kind,
        success = true,
        service = service,
    )

    private fun failure(
        key: String,
        kind: AtstTransactionKind = AtstTransactionKind.OTHER,
        critical: Boolean = false,
    ) = AtstTransaction(
        key = key,
        kind = kind,
        success = false,
        error = AtstError.NO_RESPONSE,
        critical = critical,
        fullResponse = false,
    )

    private fun pumpBaseline(controller: AdaptiveAtstController) {
        repeat(AdaptiveAtstConfig.BASELINE_SUCCESS) {
            controller.onTransaction(success())
        }
    }

    private fun pumpTrialCoverage(controller: AdaptiveAtstController) {
        repeat(AdaptiveAtstConfig.ED03_MIN_TRIAL) {
            controller.onTransaction(success(AtstTransactionKind.ED03, "22:ED03"))
        }
        repeat(AdaptiveAtstConfig.TCM_MIN_TRIAL) {
            controller.onTransaction(success(AtstTransactionKind.TCM, "21:01A0", 0x21))
        }
        repeat(AdaptiveAtstConfig.EOF1_MIN_TRIAL) {
            controller.onTransaction(success(AtstTransactionKind.EOF1, "22:E0F1"))
        }
        repeat(AdaptiveAtstConfig.MODE01_MIN_TRIAL) {
            controller.onTransaction(success(AtstTransactionKind.MODE01_SHORT, "01:000D", 0x01))
        }
        controller.onTransaction(success(AtstTransactionKind.OTHER, "22:ED94"))
        repeat(
            AdaptiveAtstConfig.TRIAL_SUCCESS -
                AdaptiveAtstConfig.ED03_MIN_TRIAL -
                AdaptiveAtstConfig.TCM_MIN_TRIAL -
                AdaptiveAtstConfig.EOF1_MIN_TRIAL -
                AdaptiveAtstConfig.MODE01_MIN_TRIAL -
                AdaptiveAtstConfig.OTHER_MIN_TRIAL,
        ) {
            controller.onTransaction(success(AtstTransactionKind.OTHER, "22:ED94"))
        }
    }

    @Test
    fun startsAtBaselineAndAppliesAtst32() {
        val controller = controller()
        controller.onConnected()

        val step = controller.takePendingStep()
        assertEquals("32", step?.code)
        assertEquals(AtstState.BASELINE, controller.status.value.state)

        controller.onAtstCommandResult(step!!, true)
        assertEquals(200, controller.status.value.confirmedMs)
    }

    @Test
    fun baselineWaitsForMultiCapabilityOfUsedService() {
        multiEnabled = true
        multiStatus = MultiPidStatus(mode22 = MultiPidCapability.UNKNOWN)
        val controller = connectedController()

        repeat(AdaptiveAtstConfig.BASELINE_SUCCESS) {
            controller.onTransaction(
                success(
                    kind = AtstTransactionKind.OTHER,
                    key = "22:ED94",
                    service = 0x22,
                ).copy(multi = true),
            )
        }

        assertEquals(AtstState.BASELINE, controller.status.value.state)
        assertNull(controller.takePendingStep())

        multiStatus = MultiPidStatus(mode22 = MultiPidCapability.AVAILABLE)
        controller.onTransaction(success())

        assertEquals(AtstState.TRIAL, controller.status.value.state)
        assertEquals("28", controller.takePendingStep()?.code)
    }

    @Test
    fun cleanTrialWithCoverageConfirmsStepAndGoesLower() {
        val controller = connectedController()
        pumpBaseline(controller)

        val step = controller.takePendingStep()!!
        assertEquals("28", step.code)
        controller.onAtstCommandResult(step, true)

        pumpTrialCoverage(controller)

        assertEquals(160, controller.status.value.confirmedMs)
        assertEquals(AtstState.TRIAL, controller.status.value.state)
        assertEquals("20", controller.takePendingStep()?.code)
    }

    @Test
    fun trialWithoutRequiredCoverageDoesNotConfirmStep() {
        val controller = connectedController()
        pumpBaseline(controller)

        val step = controller.takePendingStep()!!
        controller.onAtstCommandResult(step, true)

        repeat(AdaptiveAtstConfig.TRIAL_SUCCESS) {
            controller.onTransaction(
                success(AtstTransactionKind.MODE01_SHORT, "01:000D", 0x01),
            )
        }

        assertEquals(200, controller.status.value.confirmedMs)
        assertEquals(AtstState.TRIAL, controller.status.value.state)
        assertNull(controller.takePendingStep())
    }

    @Test
    fun fiveDifferentRequestErrorsRollbackTrial() {
        val controller = connectedController()
        pumpBaseline(controller)

        val step = controller.takePendingStep()!!
        controller.onAtstCommandResult(step, true)

        val keys = listOf("22:ED03", "22:E0F1", "22:ED94", "01:000D", "22:ED02")
        keys.forEach { key ->
            controller.onTransaction(success(key = key))
        }
        keys.forEach { key ->
            controller.onTransaction(failure(key))
        }

        assertEquals(AtstState.SUSPENDED, controller.status.value.state)
        assertEquals(200, controller.status.value.confirmedMs)
        assertEquals("32", controller.takePendingStep()?.code)
    }

    @Test
    fun criticalErrorRollsBackAndRequestsRetry() {
        val controller = connectedController()
        pumpBaseline(controller)

        val step = controller.takePendingStep()!!
        controller.onAtstCommandResult(step, true)

        controller.onTransaction(success(AtstTransactionKind.ED03, "22:ED03"))
        controller.onTransaction(
            failure("22:ED03", AtstTransactionKind.ED03, critical = true),
        )

        assertEquals(AtstState.SUSPENDED, controller.status.value.state)
        assertTrue(controller.consumeCriticalRetry())
        assertEquals("32", controller.takePendingStep()?.code)
    }

    @Test
    fun incompleteMultiInTrialRequestsStableRetry() {
        val controller = connectedController()
        pumpBaseline(controller)

        val step = controller.takePendingStep()!!
        controller.onAtstCommandResult(step, true)

        controller.onMultiTransaction(
            AtstTransaction(
                key = "01:0005|01:000D",
                kind = AtstTransactionKind.MULTI01,
                success = false,
                error = AtstError.INCOMPLETE_DATA,
                multi = true,
                fullResponse = false,
                service = 0x01,
            ),
        )

        assertTrue(controller.consumeMultiRetry())
        assertEquals(AtstState.SUSPENDED, controller.status.value.state)
        assertEquals("32", controller.takePendingStep()?.code)
    }

    @Test
    fun atstCommandFailureSuspendsController() {
        val controller = controller()
        controller.onConnected()
        val step = controller.takePendingStep()!!
        controller.onAtstCommandResult(step, false)

        assertEquals(AtstState.SUSPENDED, controller.status.value.state)
        assertNull(controller.status.value.confirmedMs)
        assertNull(controller.takePendingStep())
    }

    @Test
    fun unsafeContextAbortsTrialAndRestoresConfirmedStep() {
        val controller = connectedController()
        pumpBaseline(controller)

        val step = controller.takePendingStep()!!
        controller.onAtstCommandResult(step, true)

        controller.updateSafetyContext(
            regenActive = true,
            regenSuspected = false,
            approachOrStop = false,
            manualDiagnostics = false,
            reconnecting = false,
        )

        assertEquals(AtstState.SUSPENDED, controller.status.value.state)
        assertEquals("32", controller.takePendingStep()?.code)
        assertFalse(controller.isTrialActive())
    }

    @Test
    fun manualAtSettingResetsState() {
        val controller = connectedController()
        controller.onManualAtSetting("ATST 28")

        assertEquals(AtstState.DISABLED, controller.status.value.state)
        assertNull(controller.status.value.confirmedMs)
        assertNull(controller.takePendingStep())
    }
}
