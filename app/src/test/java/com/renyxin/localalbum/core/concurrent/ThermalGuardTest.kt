package com.renyxin.localalbum.core.concurrent

import android.os.PowerManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalGuardTest {

    @Test
    fun `normal thermal level proceeds with no cooldown`() {
        val decision = ThermalGuard.evaluate(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            mode = AnalysisSchedulingMode.BALANCED,
        )
        assertEquals(ThermalAction.NORMAL, decision.action)
        assertEquals(0L, decision.cooldownDelayMs)
        assertEquals(4, ThermalGuard.adjustConcurrency(4, PowerManager.THERMAL_STATUS_NONE))
    }

    @Test
    fun `light thermal level throttles concurrency and adds mild cooldown`() {
        val decision = ThermalGuard.evaluate(
            thermalStatus = PowerManager.THERMAL_STATUS_LIGHT,
            mode = AnalysisSchedulingMode.BALANCED,
        )
        assertEquals(ThermalAction.THROTTLE, decision.action)
        assertEquals(ThermalGuard.LIGHT_COOLDOWN_MS, decision.cooldownDelayMs)
        assertEquals(2, ThermalGuard.adjustConcurrency(4, PowerManager.THERMAL_STATUS_LIGHT))
    }

    @Test
    fun `moderate thermal level forces single concurrency and mode-specific cooldown sleep`() {
        val balanced = ThermalGuard.evaluate(PowerManager.THERMAL_STATUS_MODERATE, AnalysisSchedulingMode.BALANCED)
        val stability = ThermalGuard.evaluate(PowerManager.THERMAL_STATUS_MODERATE, AnalysisSchedulingMode.STABILITY)
        val performance = ThermalGuard.evaluate(PowerManager.THERMAL_STATUS_MODERATE, AnalysisSchedulingMode.PERFORMANCE)

        assertEquals(ThermalAction.COOLDOWN_SLEEP, balanced.action)
        assertEquals(ThermalAction.COOLDOWN_SLEEP, stability.action)
        assertEquals(ThermalAction.COOLDOWN_SLEEP, performance.action)
        assertTrue(performance.cooldownDelayMs < balanced.cooldownDelayMs)
        assertTrue(balanced.cooldownDelayMs < stability.cooldownDelayMs)
        assertEquals(1, ThermalGuard.adjustConcurrency(4, PowerManager.THERMAL_STATUS_MODERATE))
    }

    @Test
    fun `severe and critical thermal levels always pause regardless of mode`() {
        for (mode in AnalysisSchedulingMode.entries) {
            val severe = ThermalGuard.evaluate(PowerManager.THERMAL_STATUS_SEVERE, mode)
            assertEquals("Mode $mode must pause on SEVERE", ThermalAction.PAUSE_AND_DEFER, severe.action)
            assertEquals(ThermalGuard.SEVERE_DEFER_SECONDS, severe.deferSeconds)

            val critical = ThermalGuard.evaluate(PowerManager.THERMAL_STATUS_CRITICAL, mode)
            assertEquals("Mode $mode must pause on CRITICAL", ThermalAction.PAUSE_AND_DEFER, critical.action)
            assertEquals(ThermalGuard.CRITICAL_DEFER_SECONDS, critical.deferSeconds)
        }
    }

    @Test
    fun `checkAndApplyBeforeWave sleeps on moderate and throws ThermalThrottlePauseException on severe`() = runBlocking {
        val origProvider = ThermalGuard.statusProvider
        val origSleeper = ThermalGuard.sleeper
        try {
            val slept = mutableListOf<Long>()
            ThermalGuard.sleeper = { ms -> slept += ms }

            ThermalGuard.statusProvider = { PowerManager.THERMAL_STATUS_MODERATE }
            val decision = ThermalGuard.checkAndApplyBeforeWave(AnalysisSchedulingMode.BALANCED)
            assertEquals(ThermalAction.COOLDOWN_SLEEP, decision.action)
            assertEquals(listOf(ThermalGuard.MODERATE_COOLDOWN_BALANCED_MS), slept)

            ThermalGuard.statusProvider = { PowerManager.THERMAL_STATUS_SEVERE }
            var paused = false
            try {
                ThermalGuard.checkAndApplyBeforeWave(AnalysisSchedulingMode.BALANCED)
            } catch (ex: ThermalThrottlePauseException) {
                paused = true
                assertEquals(PowerManager.THERMAL_STATUS_SEVERE, ex.thermalStatus)
                assertEquals(ThermalGuard.SEVERE_DEFER_SECONDS, ex.cooldownSeconds)
            }
            assertTrue("Expected ThermalThrottlePauseException on SEVERE", paused)
        } finally {
            ThermalGuard.statusProvider = origProvider
            ThermalGuard.sleeper = origSleeper
        }
    }
}
