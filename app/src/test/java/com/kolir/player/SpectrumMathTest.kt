// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpectrumMathTest {

    // 1024 байта FFT = 512 бинов; 44.1 кГц приходит из Visualizer как 44 100 000 мГц
    private val rateMilliHz = 44_100_000
    private val bins = 512

    private fun fftWithPeakAt(bin: Int, amp: Int = 100): ByteArray {
        val fft = ByteArray(bins * 2)
        fft[2 * bin] = amp.toByte()
        return fft
    }

    @Test
    fun binWidthUsesMilliHertz() {
        assertEquals(43.07f, SpectrumMath.binWidthHz(rateMilliHz, bins), 0.01f)
    }

    @Test
    fun bandEnergiesSeparateLowAndHigh() {
        val edges = SpectrumMath.edgesFromCenters(SpectrumMath.NOMINAL_CENTERS_HZ)
        val n = edges.size - 1
        // Бин 1 ≈ 43 Гц — суб-полоса (граница с соседом ≈ 85 Гц); бин 300 ≈ 12.9 кГц — верхняя полоса
        val low = SpectrumMath.bandEnergies(fftWithPeakAt(1), rateMilliHz, edges)
        val high = SpectrumMath.bandEnergies(fftWithPeakAt(300), rateMilliHz, edges)
        assertTrue(low[0] > 0f)
        for (i in 1 until n) assertEquals(0f, low[i], 0f)
        assertTrue(high[n - 1] > 0f)
        for (i in 0 until n - 1) assertEquals(0f, high[i], 0f)
    }

    @Test
    fun edgesAreGeometricMidpoints() {
        val e = SpectrumMath.edgesFromCenters(floatArrayOf(100f, 400f))
        assertEquals(20f, e[0], 0f)
        assertEquals(200f, e[1], 0.01f)
        assertEquals(20000f, e[2], 0f)
    }

    @Test
    fun logBarEdgesAreIncreasingAndSpanRange() {
        val e = SpectrumMath.logBarEdges(24)
        assertEquals(25, e.size)
        assertEquals(SpectrumMath.SPECTRUM_MIN_HZ, e.first(), 0.01f)
        assertEquals(SpectrumMath.SPECTRUM_MAX_HZ, e.last(), 1f)
        for (i in 1 until e.size) assertTrue(e[i] > e[i - 1])
    }

    @Test
    fun spectrumBarsSpreadAcrossLowAndHighBars() {
        val low = SpectrumMath.spectrumBars(fftWithPeakAt(2), rateMilliHz, 24)
        val high = SpectrumMath.spectrumBars(fftWithPeakAt(300), rateMilliHz, 24)
        val lowIdx = low.indices.maxByOrNull { low[it] }!!
        val highIdx = high.indices.maxByOrNull { high[it] }!!
        assertTrue("низкая частота в левой части: $lowIdx", lowIdx < 8)
        assertTrue("высокая частота в правой части: $highIdx", highIdx > 18)
        low.forEach { assertTrue(it in 0f..1f) }
    }

    @Test
    fun interpolateGainForTenBandDevice() {
        val centers = SpectrumMath.NOMINAL_CENTERS_HZ
        // По одному значению на каждый центр: 60 Гц = +6, 10 кГц = −6, между ними ноль
        val gains = FloatArray(centers.size) { 0f }.also { it[0] = 6f; it[centers.size - 1] = -6f }
        assertEquals(6f, SpectrumMath.interpolateGainDb(31f, centers, gains), 0f)
        assertEquals(-6f, SpectrumMath.interpolateGainDb(16000f, centers, gains), 0f)
        assertEquals(0f, SpectrumMath.interpolateGainDb(910f, centers, gains), 0.001f)
        val mid = SpectrumMath.interpolateGainDb(85f, centers, gains)
        assertTrue(mid in 0f..6f)
    }

    @Test
    fun reconnectDelayGrowsAndIsCapped() {
        assertEquals(1000L, SpectrumMath.reconnectDelayMs(0))
        assertEquals(2000L, SpectrumMath.reconnectDelayMs(1))
        assertEquals(4000L, SpectrumMath.reconnectDelayMs(2))
        assertEquals(15_000L, SpectrumMath.reconnectDelayMs(8))
    }
}
