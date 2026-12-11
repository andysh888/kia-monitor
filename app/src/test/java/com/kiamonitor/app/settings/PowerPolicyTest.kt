package com.kiamonitor.app.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerPolicyTest {

    @Test
    fun keepsFastPollingWhenManualOverrideIsEnabled() {
        val settings = OverlaySettings(noBatterySaving = true, powerAwareEconomy = false)

        assertTrue(PowerPolicy.noBatterySaving(settings, plugged = false))
    }

    @Test
    fun usesFastPollingOnPowerWhenPowerAwareIsEnabled() {
        val settings = OverlaySettings(noBatterySaving = false, powerAwareEconomy = true)

        assertTrue(PowerPolicy.noBatterySaving(settings, plugged = true))
    }

    @Test
    fun usesEconomyOnBatteryWhenPowerAwareIsEnabled() {
        val settings = OverlaySettings(noBatterySaving = false, powerAwareEconomy = true)

        assertFalse(PowerPolicy.noBatterySaving(settings, plugged = false))
    }

    @Test
    fun usesEconomyOnPowerWhenPowerAwareIsDisabled() {
        val settings = OverlaySettings(noBatterySaving = false, powerAwareEconomy = false)

        assertFalse(PowerPolicy.noBatterySaving(settings, plugged = true))
    }
}
