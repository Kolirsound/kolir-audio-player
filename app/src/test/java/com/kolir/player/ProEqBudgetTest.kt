// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ProEqBudgetTest {

    private val fs = 48000.0
    private val grid = ProEqSettings.logGrid(160, 20f, 20000f)

    /** Вклад слоя AI в итоговую кривую: максимум по сетке разницы «с слоем» и «без слоя». */
    private fun layerBoost(s: ProEqSettings): Float {
        val withLayer = s.responseCurve(grid, fs)
        val without = s.copy(autoLayerDb = List(ProEqSettings.AUTO_LAYER_FREQS.size) { 0f }).responseCurve(grid, fs)
        var m = 0f
        for (i in grid.indices) m = maxOf(m, withLayer[i] - without[i])
        return m
    }

    private fun club(): ProEqSettings = ProEqSettings.PRESETS.first { it.first == "CLUB 128" }.second

    @Test
    fun layerBoostIsCappedOnClubPlusAi() {
        val loud = club().copy(autoLayerDb = List(ProEqSettings.AUTO_LAYER_FREQS.size) { 6f })
        assertTrue("без бюджета вклад слоя должен превышать порог", layerBoost(loud) > ProEqSettings.MAX_LAYER_BOOST_DB)

        val budgeted = loud.withLayerBudget(ProEqSettings.MAX_LAYER_BOOST_DB, fs)
        assertTrue("вклад слоя не выше порога, а было ${layerBoost(budgeted)}", layerBoost(budgeted) <= ProEqSettings.MAX_LAYER_BOOST_DB + 0.05f)
    }

    @Test
    fun layerCentersFollowManualGrid() {
        val manual = ProEqSettings.defaultBands().map { it.freqHz }
        val f = ProEqSettings.AUTO_LAYER_FREQS
        for (i in 1 until f.size) assertTrue("центры должны возрастать", f[i] > f[i - 1])
        for (c in f) assertTrue("центр $c Гц должен совпадать с ручной полосой", manual.contains(c))
    }

    @Test
    fun smallLayerIsLeftUntouched() {
        val small = club().copy(autoLayerDb = listOf(1f, 0f, 0f, 0f, 0f))
        assertEquals(small.autoLayerDb, small.withLayerBudget(ProEqSettings.MAX_LAYER_BOOST_DB, fs).autoLayerDb)
    }

    @Test
    fun budgetKeepsLayerShape() {
        val loud = club().copy(autoLayerDb = listOf(6f, 3f, 0f, -2f, 4f))
        val b = loud.withLayerBudget(ProEqSettings.MAX_LAYER_BOOST_DB, fs).autoLayerDb
        // Пропорциональное уменьшение: соотношения значений сохраняются
        val k = b[0] / 6f
        for (i in loud.autoLayerDb.indices) assertEquals(loud.autoLayerDb[i] * k, b[i], 0.02f)
    }

    @Test
    fun compensationMovesAtMostOneDbPerCall() {
        val dsp = ProEqDsp()
        val strong = ProEqSettings.flat().withBand(5, EqBand(FilterType.PEAK, 1000f, 18f, 1f))
        dsp.setSettings(strong)
        assertTrue("за один вызов предусиление не больше 1 дБ, а стало ${dsp.autoCompDb}", abs(dsp.autoCompDb) <= 1.0001f)
        assertTrue("компенсация ещё не дошла до цели", dsp.autoCompSettling)
    }

    @Test
    fun compensationConvergesToTargetAndStaysPut() {
        val dsp = ProEqDsp()
        val strong = ProEqSettings.flat().withBand(5, EqBand(FilterType.PEAK, 1000f, 18f, 1f))
        var calls = 0
        do {
            dsp.setSettings(strong)
            calls++
        } while (dsp.autoCompSettling && calls < 40)
        assertFalse("должна сойтись за разумное число вызовов", dsp.autoCompSettling)
        assertEquals(strong.autoGainDb(fs), dsp.autoCompDb, 0.2f)

        // Дрожание меньше 0.2 дБ не должно двигать предусиление
        val before = dsp.autoCompDb
        dsp.setSettings(strong)
        assertEquals(before, dsp.autoCompDb, 0f)
    }
}
