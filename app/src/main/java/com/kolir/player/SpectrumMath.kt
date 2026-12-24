// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Чистая математика спектра и эквалайзера без Android API, чтобы её можно было проверять юнит-тестами.
 *
 * Формат FFT Visualizer: fft[0] — DC, fft[1] — Найквист, далее пары (re, im) для бинов 1..n/2-1.
 * Частота дискретизации в колбэке Visualizer приходит в МИЛЛИгерцах.
 */
object SpectrumMath {

    /** Номинальные центры полос AI-слоя (Гц). Единый источник: [ProEqSettings.AUTO_LAYER_FREQS]. */
    val NOMINAL_CENTERS_HZ: FloatArray
        get() = ProEqSettings.AUTO_LAYER_FREQS

    const val SPECTRUM_MIN_HZ = 30f
    const val SPECTRUM_MAX_HZ = 16000f

    /** Ширина одного бина в Гц. [samplingRateMilliHz] — значение из Visualizer (мГц). */
    fun binWidthHz(samplingRateMilliHz: Int, bins: Int): Float {
        if (bins <= 0) return 0f
        return samplingRateMilliHz / 1000f / 2f / bins
    }

    fun magnitude(fft: ByteArray, bin: Int): Float {
        return hypot(fft[2 * bin].toFloat(), fft[2 * bin + 1].toFloat())
    }

    /** Средняя амплитуда в полуинтервале частот [fromHz, toHz). Бин 0 (DC) не учитывается. */
    fun bandAverage(fft: ByteArray, binHz: Float, fromHz: Float, toHz: Float): Float {
        val bins = fft.size / 2
        if (bins < 2 || binHz <= 0f) return 0f
        val from = max(1, ceil(fromHz / binHz).toInt()).coerceAtMost(bins - 1)
        val to = min(bins, max(from + 1, ceil(toHz / binHz).toInt()))
        var sum = 0f
        for (k in from until to) sum += magnitude(fft, k)
        return sum / max(1, to - from)
    }

    /** Логарифмически разнесённые границы баров визуализатора (count + 1 значений). */
    fun logBarEdges(count: Int, minHz: Float = SPECTRUM_MIN_HZ, maxHz: Float = SPECTRUM_MAX_HZ): FloatArray {
        val ratio = maxHz / minHz
        return FloatArray(count + 1) { i -> minHz * ratio.pow(i.toFloat() / count) }
    }

    /** Нормированные 0..1 высоты баров для визуализатора. */
    fun spectrumBars(fft: ByteArray, samplingRateMilliHz: Int, count: Int): FloatArray {
        val bins = fft.size / 2
        val binHz = binWidthHz(samplingRateMilliHz, bins)
        val edges = logBarEdges(count, maxHz = min(SPECTRUM_MAX_HZ, binHz * bins))
        return FloatArray(count) { i ->
            val avg = bandAverage(fft, binHz, edges[i], edges[i + 1])
            (ln(1f + avg) / 4.8f).coerceIn(0f, 1f)
        }
    }

    /** Энергия по полосам AI-слоя; [edgesHz] — число полос + 1 границ (сейчас 8 полос, 9 границ). */
    fun bandEnergies(fft: ByteArray, samplingRateMilliHz: Int, edgesHz: FloatArray): FloatArray {
        val bins = fft.size / 2
        val binHz = binWidthHz(samplingRateMilliHz, bins)
        return FloatArray(edgesHz.size - 1) { z ->
            val avg = bandAverage(fft, binHz, edgesHz[z], edgesHz[z + 1])
            (ln(1f + avg) / 4.5f).coerceIn(0f, 1f)
        }
    }

    /** Границы полос — геометрические середины между соседними центрами. */
    fun edgesFromCenters(centersHz: FloatArray, lowHz: Float = 20f, highHz: Float = 20000f): FloatArray {
        val n = centersHz.size
        val edges = FloatArray(n + 1)
        edges[0] = lowHz
        edges[n] = highHz
        for (i in 1 until n) edges[i] = sqrt(centersHz[i - 1] * centersHz[i])
        return edges
    }

    /**
     * Усиление (дБ) для полосы устройства с центром [freqHz], интерполированное по логарифму частоты
     * между 5 полосами KOLIR. Нужно, когда у устройства не 5 полос (например, 3, 6 или 10).
     */
    fun interpolateGainDb(freqHz: Float, centersHz: FloatArray, gainsDb: FloatArray): Float {
        val n = min(centersHz.size, gainsDb.size)
        if (n == 0) return 0f
        if (freqHz <= centersHz[0]) return gainsDb[0]
        if (freqHz >= centersHz[n - 1]) return gainsDb[n - 1]
        for (i in 0 until n - 1) {
            val a = centersHz[i]
            val b = centersHz[i + 1]
            if (freqHz in a..b) {
                val t = (ln(freqHz) - ln(a)) / (ln(b) - ln(a))
                return gainsDb[i] + (gainsDb[i + 1] - gainsDb[i]) * t
            }
        }
        return gainsDb[n - 1]
    }

    /** Задержка перед повторным подключением потока: 1 с, 2 с, 4 с … не больше 15 с. */
    fun reconnectDelayMs(attempt: Int): Long {
        val a = attempt.coerceAtLeast(0).coerceAtMost(10)
        return min(15_000L, (1000.0 * exp(a * ln(2.0))).toLong())
    }
}
