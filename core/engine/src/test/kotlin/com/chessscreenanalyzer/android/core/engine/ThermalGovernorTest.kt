package com.chessscreenanalyzer.android.core.engine

import com.chessscreenanalyzer.android.core.model.ChessConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThermalGovernorTest {

    @Test
    fun `dynamic defaults scale safely from cpu core count without hardcoded devices`() {
        assertEquals(1, ThermalGovernor.defaultThreads(1))
        assertEquals(1, ThermalGovernor.defaultThreads(2))
        assertEquals(1, ThermalGovernor.defaultThreads(4))
        assertEquals(2, ThermalGovernor.defaultThreads(8))
        assertEquals(2, ThermalGovernor.defaultThreads(16))

        assertEquals(2, ThermalGovernor.maxAllowedThreads(1))
        assertEquals(2, ThermalGovernor.maxAllowedThreads(4))
        assertEquals(4, ThermalGovernor.maxAllowedThreads(8))
        assertEquals(4, ThermalGovernor.maxAllowedThreads(12))

        val gov8 = ThermalGovernor(context = null, availableCores = 8)
        val cfg = gov8.defaultConfig()
        assertEquals(2, cfg.threads)
        assertEquals(64, cfg.hashMb)
        assertEquals(800L, cfg.analysisTimeMs)
        assertEquals(16, cfg.analysisDepth)
    }

    @Test
    fun `thermal status maps android codes and enforces moderate severe and critical budgets`() {
        val gov = ThermalGovernor(context = null, availableCores = 8)
        val baseCfg = ChessConfig(
            threads = 4,
            hashMb = 64,
            analysisTimeMs = 1200L,
            analysisDepth = 18,
        )

        // NONE / LIGHT -> full configured budget (within core cap)
        gov.updateThermalCode(0)
        val noneBudget = gov.budgetFor(baseCfg)
        assertEquals(ThermalLevel.NONE, noneBudget.level)
        assertEquals(4, noneBudget.threads)
        assertEquals(1200L, noneBudget.analysisTimeMs)
        assertEquals(18, noneBudget.maxDepth)
        assertFalse(noneBudget.shouldPause)
        assertNull(noneBudget.warning)

        gov.updateThermalCode(1)
        val lightBudget = gov.budgetFor(baseCfg)
        assertEquals(ThermalLevel.LIGHT, lightBudget.level)
        assertEquals(4, lightBudget.threads)
        assertFalse(lightBudget.shouldPause)

        // MODERATE -> Threads=min(2, cfg), 600ms
        gov.updateThermalCode(2)
        val modBudget = gov.budgetFor(baseCfg)
        assertEquals(ThermalLevel.MODERATE, modBudget.level)
        assertEquals(2, modBudget.threads)
        assertEquals(600L, modBudget.analysisTimeMs)
        assertEquals(18, modBudget.maxDepth)
        assertFalse(modBudget.shouldPause)
        assertNotNull(modBudget.warning)

        // SEVERE -> Threads=1, depth<=12, 400ms
        gov.updateThermalCode(3)
        val sevBudget = gov.budgetFor(baseCfg)
        assertEquals(ThermalLevel.SEVERE, sevBudget.level)
        assertEquals(1, sevBudget.threads)
        assertEquals(400L, sevBudget.analysisTimeMs)
        assertEquals(12, sevBudget.maxDepth)
        assertFalse(sevBudget.shouldPause)
        assertNotNull(sevBudget.warning)

        // CRITICAL -> pause/throttle warning
        gov.updateThermalCode(4)
        val critBudget = gov.budgetFor(baseCfg)
        assertEquals(ThermalLevel.CRITICAL, critBudget.level)
        assertEquals(1, critBudget.threads)
        assertEquals(400L, critBudget.analysisTimeMs)
        assertEquals(12, critBudget.maxDepth)
        assertTrue(critBudget.shouldPause)
        assertNotNull(critBudget.warning)
        assertNotNull(gov.lastWarning.value)

        // EMERGENCY / SHUTDOWN -> same pause + hard throttle
        gov.updateThermalCode(5)
        assertEquals(ThermalLevel.EMERGENCY, gov.thermalLevel.value)
        assertTrue(gov.budgetFor(baseCfg).shouldPause)

        gov.updateThermalCode(6)
        assertEquals(ThermalLevel.SHUTDOWN, gov.thermalLevel.value)
        assertTrue(gov.budgetFor(baseCfg).shouldPause)
    }

    @Test
    fun `thermal governor respects lower configured limits without inflating them`() {
        val gov = ThermalGovernor(context = null, availableCores = 8)
        val lowCfg = ChessConfig(threads = 1, analysisTimeMs = 250L, analysisDepth = 8)

        gov.updateThermalLevel(ThermalLevel.MODERATE)
        val mod = gov.budgetFor(lowCfg)
        assertEquals(1, mod.threads)
        assertEquals(250L, mod.analysisTimeMs)

        gov.updateThermalLevel(ThermalLevel.SEVERE)
        val sev = gov.budgetFor(lowCfg)
        assertEquals(1, sev.threads)
        assertEquals(250L, sev.analysisTimeMs)
        assertEquals(8, sev.maxDepth)
    }
}
