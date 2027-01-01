// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Тип фильтра полосы эквалайзера. */
enum class FilterType(val label: String) {
    PEAK("BELL"),
    LOW_SHELF("LOW SHELF"),
    HIGH_SHELF("HIGH SHELF"),
    LOW_CUT("LOW CUT"),
    HIGH_CUT("HIGH CUT");

    /** У срезов нет усиления: они только убирают частоты ниже/выше среза. */
    val hasGain: Boolean
        get() = this == PEAK || this == LOW_SHELF || this == HIGH_SHELF
}

/**
 * Коэффициенты биквадратного фильтра (формулы RBJ Audio EQ Cookbook), нормированные на a0.
 * Передаточная функция: H(z) = (b0 + b1·z⁻¹ + b2·z⁻²) / (1 + a1·z⁻¹ + a2·z⁻²).
 */
data class BiquadCoefficients(
    val b0: Double,
    val b1: Double,
    val b2: Double,
    val a1: Double,
    val a2: Double
) {
    companion object {
        val IDENTITY = BiquadCoefficients(1.0, 0.0, 0.0, 0.0, 0.0)

        fun design(type: FilterType, freqHz: Double, gainDb: Double, q: Double, sampleRate: Double): BiquadCoefficients {
            // Частота не может быть выше ~0.49·Fs: иначе фильтр становится неустойчивым
            val f = freqHz.coerceIn(10.0, sampleRate * 0.49)
            val qq = q.coerceIn(0.1, 24.0)
            val w0 = 2.0 * PI * f / sampleRate
            val cosW = cos(w0)
            val sinW = sin(w0)
            val alpha = sinW / (2.0 * qq)
            val a = 10.0.pow(gainDb / 40.0)

            val b0: Double
            val b1: Double
            val b2: Double
            val a0: Double
            val a1: Double
            val a2: Double
            when (type) {
                FilterType.PEAK -> {
                    b0 = 1 + alpha * a
                    b1 = -2 * cosW
                    b2 = 1 - alpha * a
                    a0 = 1 + alpha / a
                    a1 = -2 * cosW
                    a2 = 1 - alpha / a
                }
                FilterType.LOW_SHELF -> {
                    val s = 2 * sqrt(a) * alpha
                    b0 = a * ((a + 1) - (a - 1) * cosW + s)
                    b1 = 2 * a * ((a - 1) - (a + 1) * cosW)
                    b2 = a * ((a + 1) - (a - 1) * cosW - s)
                    a0 = (a + 1) + (a - 1) * cosW + s
                    a1 = -2 * ((a - 1) + (a + 1) * cosW)
                    a2 = (a + 1) + (a - 1) * cosW - s
                }
                FilterType.HIGH_SHELF -> {
                    val s = 2 * sqrt(a) * alpha
                    b0 = a * ((a + 1) + (a - 1) * cosW + s)
                    b1 = -2 * a * ((a - 1) + (a + 1) * cosW)
                    b2 = a * ((a + 1) + (a - 1) * cosW - s)
                    a0 = (a + 1) - (a - 1) * cosW + s
                    a1 = 2 * ((a - 1) - (a + 1) * cosW)
                    a2 = (a + 1) - (a - 1) * cosW - s
                }
                FilterType.LOW_CUT -> {
                    b0 = (1 + cosW) / 2
                    b1 = -(1 + cosW)
                    b2 = (1 + cosW) / 2
                    a0 = 1 + alpha
                    a1 = -2 * cosW
                    a2 = 1 - alpha
                }
                FilterType.HIGH_CUT -> {
                    b0 = (1 - cosW) / 2
                    b1 = 1 - cosW
                    b2 = (1 - cosW) / 2
                    a0 = 1 + alpha
                    a1 = -2 * cosW
                    a2 = 1 - alpha
                }
            }
            return BiquadCoefficients(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
        }
    }

    /** АЧХ фильтра в дБ на частоте [freqHz] — для кривой на экране и для авто-компенсации громкости. */
    fun magnitudeDb(freqHz: Double, sampleRate: Double): Double {
        val w = 2.0 * PI * freqHz / sampleRate
        val c1 = cos(w)
        val s1 = sin(w)
        val c2 = cos(2 * w)
        val s2 = sin(2 * w)
        val numRe = b0 + b1 * c1 + b2 * c2
        val numIm = -(b1 * s1 + b2 * s2)
        val denRe = 1 + a1 * c1 + a2 * c2
        val denIm = -(a1 * s1 + a2 * s2)
        val num = numRe * numRe + numIm * numIm
        val den = denRe * denRe + denIm * denIm
        if (den <= 0.0 || num <= 0.0) return -120.0
        return 10.0 * log10(num / den)
    }
}

/** Состояние одного фильтра для одного канала (транспонированная прямая форма II, двойная точность). */
class BiquadState {
    private var z1 = 0.0
    private var z2 = 0.0

    /**
     * Фильтрует первые [n] отсчётов [line] на месте. Коэффициенты и память фильтра лежат в локальных
     * переменных, поэтому в цикле нет ни одного вызова: на слабом телефоне это в разы дешевле.
     */
    fun process(line: DoubleArray, n: Int, c: BiquadCoefficients) {
        val b0 = c.b0
        val b1 = c.b1
        val b2 = c.b2
        val a1 = c.a1
        val a2 = c.a2
        var s1 = z1
        var s2 = z2
        for (i in 0 until n) {
            val x = line[i]
            val y = b0 * x + s1
            s1 = b1 * x - a1 * y + s2
            s2 = b2 * x - a2 * y
            line[i] = y
        }
        z1 = s1
        z2 = s2
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }

    /** Защита от денормалов и «застрявших» NaN после резких изменений. */
    fun sanitize() {
        if (!z1.isFinite() || !z2.isFinite()) reset()
        if (kotlin.math.abs(z1) < 1e-20) z1 = 0.0
        if (kotlin.math.abs(z2) < 1e-20) z2 = 0.0
    }
}
