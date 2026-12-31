// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Перевод кривой KOLIR PRO EQ в полосы системного эффекта DynamicsProcessing. Нужен только для звука
 * других приложений: туда нельзя встроить [ProEqDsp], а системный эффект можно.
 *
 * Полоса системного эффекта — это верхняя граница и одно усиление на все частоты до неё, поэтому кривая
 * берётся в середине каждой полосы. Лимитер и предусиление переносятся отдельно.
 */
class SystemEqPlan(
    val cutoffsHz: FloatArray,
    val gainsDb: FloatArray,
    val inputGainDb: Float,
    val limiterEnabled: Boolean,
    val ceilingDb: Float,
    val releaseMs: Float,
    val enabled: Boolean
) {
    companion object {
        /** Полосы уже ширины одного отсчёта FFT бесполезны, поэтому внизу шаг не меньше [MIN_STEP_HZ]. */
        const val BANDS = 48
        private const val MIN_STEP_HZ = 24f
        private const val MIN_GAIN_DB = -60f

        val CUTOFFS_HZ: FloatArray = buildCutoffs()

        private fun buildCutoffs(): FloatArray {
            val grid = ProEqSettings.logGrid(BANDS, 30f, ProEqSettings.MAX_FREQ_HZ)
            for (i in 1 until grid.size) grid[i] = max(grid[i], grid[i - 1] + MIN_STEP_HZ)
            // Последняя граница ровно на краю диапазона: после логарифмов она выходит 19999.99
            grid[grid.size - 1] = max(grid.last(), ProEqSettings.MAX_FREQ_HZ)
            return grid
        }

        fun from(settings: ProEqSettings): SystemEqPlan {
            // Слой AI считается по спектру плеера и к чужому звуку не относится
            val s = settings.copy(autoLayerDb = List(ProEqSettings.AUTO_LAYER_FREQS.size) { 0f })
            val centers = FloatArray(BANDS) { i ->
                if (i == 0) CUTOFFS_HZ[0] * 0.75f else sqrt(CUTOFFS_HZ[i - 1] * CUTOFFS_HZ[i])
            }
            val curve = s.responseCurve(centers)
            return SystemEqPlan(
                cutoffsHz = CUTOFFS_HZ,
                gainsDb = FloatArray(BANDS) { max(MIN_GAIN_DB, curve[it]) },
                inputGainDb = s.effectivePreampDb(),
                limiterEnabled = s.limiterEnabled,
                ceilingDb = s.ceilingDb,
                releaseMs = s.releaseMs,
                enabled = !s.bypass
            )
        }
    }
}
