package com.kiamonitor.app.obd

import org.junit.Assert.assertTrue
import org.junit.Test

class AtstMetricsTest {
    @Test
    fun totalsIncludeFailuresAndExpiredRttSamples() {
        val metrics = AtstMetrics(42)
        metrics.record("21A0", 200, 1500, AtstError.HOST_TIMEOUT)
        for (ms in 1L..2L) metrics.record("21A0", 200, ms, AtstError.NONE)
        assertTrue(metrics.summary().contains("med=1.5ms p95=2ms"))
        for (ms in 3L..210L) metrics.record("21A0", 200, ms, AtstError.NONE)
        assertTrue(
            metrics.summary().contains(
                "connection=42 200ms|21A0 total=211 valid=210 err=1 n=200 med=110.5ms p95=200ms HOST_TIMEOUT=1",
            ),
        )
    }
}
