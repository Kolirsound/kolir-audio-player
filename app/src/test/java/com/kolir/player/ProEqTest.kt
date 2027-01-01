// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class ProEqTest {

    private val fs = 48000.0

    @Test
    fun peakFilterHitsGainAtCenterOnly() {
        val c = BiquadCoefficients.design(FilterType.PEAK, 1000.0, 6.0, 1.0, fs)
        assertEquals(6.0, c.magnitudeDb(1000.0, fs), 0.05)
        assertEquals(0.0, c.magnitudeDb(40.0, fs), 0.2)
        assertEquals(0.0, c.magnitudeDb(18000.0, fs), 0.3)
    }

    @Test
    fun shelvesAndCutsHaveExpectedShape() {
        val low = BiquadCoefficients.design(FilterType.LOW_SHELF, 100.0, 6.0, 0.71, fs)
        assertEquals(6.0, low.magnitudeDb(20.0, fs), 0.3)
        assertEquals(0.0, low.magnitudeDb(5000.0, fs), 0.1)
        val high = BiquadCoefficients.design(FilterType.HIGH_SHELF, 8000.0, -6.0, 0.71, fs)
        assertEquals(-6.0, high.magnitudeDb(20000.0, fs), 0.6)
        assertEquals(0.0, high.magnitudeDb(200.0, fs), 0.1)
        val cut = BiquadCoefficients.design(FilterType.LOW_CUT, 100.0, 0.0, 0.7071, fs)
        assertEquals(-3.0, cut.magnitudeDb(100.0, fs), 0.1)
        assertTrue(cut.magnitudeDb(20.0, fs) < -25.0)
        assertEquals(0.0, cut.magnitudeDb(2000.0, fs), 0.05)
        val hcut = BiquadCoefficients.design(FilterType.HIGH_CUT, 5000.0, 0.0, 0.7071, fs)
        assertEquals(-3.0, hcut.magnitudeDb(5000.0, fs), 0.1)
        assertTrue(hcut.magnitudeDb(20000.0, fs) < -20.0)
    }

    @Test
    fun responseAndAutoGain() {
        val s = ProEqSettings.flat().withBand(5, EqBand(FilterType.PEAK, 1000f, 6f, 1f))
        assertEquals(6f, s.responseDb(1000f), 0.05f)
        assertEquals(-6f, s.autoGainDb(), 0.15f)
        assertEquals(0f, s.copy(autoGain = false).autoGainDb(), 0f)
        assertEquals(0f, ProEqSettings.flat().autoGainDb(), 0.001f)
    }

    @Test
    fun settingsJsonRoundTripAndClamp() {
        val s = ProEqSettings.PRESETS.first { it.first == "TECHNO PUNCH" }.second.copy(preampDb = -2.5f, ceilingDb = -0.5f)
        val back = ProEqSettings.fromJson(s.toJson())
        assertNotNull(back)
        assertEquals(s.bands, back!!.bands)
        assertEquals(-2.5f, back.preampDb, 0.0001f)
        val wild = ProEqSettings.flat().withBand(3, EqBand(FilterType.PEAK, 99999f, 99f, 0f))
        assertEquals(ProEqSettings.MAX_FREQ_HZ, wild.bands[3].freqHz, 0f)
        assertEquals(ProEqSettings.MAX_GAIN_DB, wild.bands[3].gainDb, 0f)
        assertEquals(ProEqSettings.MIN_Q, wild.bands[3].q, 0f)
        assertEquals(null, ProEqSettings.fromJson("nope"))
    }

    @Test
    fun presetsAreSafe() {
        ProEqSettings.PRESETS.forEach { (name, p) ->
            assertEquals(name, ProEqSettings.BAND_COUNT, p.bands.size)
            p.bands.forEach { assertTrue(name, abs(it.gainDb) <= 12f) }
        }
    }

    // ---------- обработка сигнала ----------

    private fun sine(freq: Double, amp: Double, frames: Int, channels: Int = 2, phase0: Int = 0): FloatArray {
        val buf = FloatArray(frames * channels)
        for (f in 0 until frames) {
            val v = (amp * sin(2 * PI * freq * (f + phase0) / fs)).toFloat()
            for (ch in 0 until channels) buf[f * channels + ch] = v
        }
        return buf
    }

    private fun rmsDb(buf: FloatArray, from: Int = 0): Double {
        var sum = 0.0
        for (i in from until buf.size) sum += buf[i].toDouble() * buf[i]
        return 10 * log10(sum / (buf.size - from))
    }

    /** Прогоняет [seconds] секунд синуса блоками по 512 кадров, возвращает последний блок. */
    private fun run(dsp: ProEqDsp, freq: Double, amp: Double, blocks: Int): FloatArray {
        var last = FloatArray(0)
        for (b in 0 until blocks) {
            val buf = sine(freq, amp, 512, phase0 = b * 512)
            dsp.process(buf, 512)
            last = buf
        }
        return last
    }

    @Test
    fun dspAppliesBandGainAfterSmoothing() {
        val dsp = ProEqDsp()
        dsp.configure(48000, 2)
        val reference = rmsDb(sine(1000.0, 0.25, 512))
        dsp.setSettings(
            ProEqSettings.flat().copy(autoGain = false)
                .withBand(5, EqBand(FilterType.PEAK, 1000f, 6f, 1f))
        )
        val out = run(dsp, 1000.0, 0.25, 40)
        assertEquals(6.0, rmsDb(out) - reference, 0.25)
    }

    /** Полосы считаются блоками ради слабых телефонов. Звук обязан остаться таким же, как при счёте по одному отсчёту. */
    @Test
    fun blocksSoundTheSameAsSampleBySample() {
        val frames = 5000
        val settings = ProEqSettings.flat().copy(
            bands = ProEqSettings.defaultBands().mapIndexed { i, b -> b.copy(enabled = true, gainDb = if (i % 2 == 0) 4f else -3f) },
            autoLayerDb = List(ProEqSettings.AUTO_LAYER_FREQS.size) { 1.5f },
            preampDb = -9f, autoGain = false, limiterEnabled = false
        )
        val random = java.util.Random(1)
        val input = FloatArray(frames * 2) { random.nextFloat() - 0.5f }

        val filters = settings.activeFilters(fs)
        assertEquals("работают все полосы", ProEqSettings.BAND_COUNT + 5, filters.size)
        val expected = FloatArray(input.size)
        for (ch in 0 until 2) {
            val memory = Array(filters.size) { DoubleArray(2) }
            for (f in 0 until frames) {
                var v = input[f * 2 + ch] * 10.0.pow(-9 / 20.0)
                filters.forEachIndexed { i, c ->
                    val y = c.b0 * v + memory[i][0]
                    memory[i][0] = c.b1 * v - c.a1 * y + memory[i][1]
                    memory[i][1] = c.b2 * v - c.a2 * y
                    v = y
                }
                expected[f * 2 + ch] = v.toFloat()
            }
        }

        for (chunk in listOf(1, 31, frames)) {
            val dsp = ProEqDsp().apply { setSettings(settings); configure(48000, 2) }
            val out = ArrayList<Float>()
            input.asList().chunked(chunk * 2).forEach { part ->
                val buf = part.toFloatArray()
                dsp.process(buf, buf.size / 2)
                out += buf.asList()
            }
            // Выключенный лимитер всё равно задерживает звук на своё упреждение
            val late = dsp.latencyFrames * 2
            for (i in 0 until input.size - late) assertEquals("куски по $chunk, отсчёт $i", expected[i], out[i + late], 1e-6f)
        }
    }

    @Test
    fun bypassReturnsOriginalLevel() {
        val dsp = ProEqDsp()
        dsp.configure(48000, 2)
        val reference = rmsDb(sine(1000.0, 0.25, 512))
        dsp.setSettings(
            ProEqSettings.flat().copy(autoGain = false, bypass = true)
                .withBand(5, EqBand(FilterType.PEAK, 1000f, 9f, 1f))
        )
        val out = run(dsp, 1000.0, 0.25, 40)
        assertEquals(0.0, rmsDb(out) - reference, 0.1)
    }

    @Test
    fun limiterNeverExceedsCeiling() {
        val dsp = ProEqDsp()
        dsp.configure(48000, 2)
        dsp.setSettings(ProEqSettings.flat().copy(preampDb = 12f, autoGain = false, ceilingDb = -1f))
        var maxOut = 0f
        for (b in 0 until 60) {
            val buf = sine(80.0, 0.95, 512, phase0 = b * 512)
            dsp.process(buf, 512)
            buf.forEach { if (abs(it) > maxOut) maxOut = abs(it) }
        }
        assertTrue("пик $maxOut", maxOut <= 0.8913f + 1e-4f)
        assertTrue(dsp.gainReductionDb < -6f)
    }

    @Test
    fun liveChangesAreSmoothAndFinite() {
        val dsp = ProEqDsp()
        dsp.configure(48000, 2)
        dsp.setSettings(ProEqSettings.flat().copy(autoGain = false, limiterEnabled = false))
        run(dsp, 200.0, 0.3, 10)
        // Резкий скачок на +12 дБ и смена типа фильтра посреди воспроизведения
        dsp.setSettings(
            ProEqSettings.flat().copy(autoGain = false, limiterEnabled = false)
                .withBand(2, EqBand(FilterType.PEAK, 200f, 12f, 2f))
                .withBand(1, EqBand(FilterType.HIGH_SHELF, 60f, -6f, 0.71f))
        )
        var prev = 0f
        var maxJump = 0f
        for (b in 0 until 20) {
            val buf = sine(200.0, 0.3, 512, phase0 = (10 + b) * 512)
            dsp.process(buf, 512)
            for (f in 0 until 512) {
                val v = buf[f * 2]
                assertTrue(v.isFinite())
                if (b > 0 || f > 0) maxJump = maxOf(maxJump, abs(v - prev))
                prev = v
            }
        }
        // Синус 200 Гц с амплитудой ~1.2 меняется не больше чем на ~0.03 за сэмпл; щелчок дал бы скачок
        assertTrue("скачок $maxJump", maxJump < 0.12f)
    }

    @Test
    fun limiterLatencyIsAboutTwoMs() {
        val dsp = ProEqDsp()
        dsp.configure(48000, 2)
        assertEquals(96, dsp.latencyFrames)
    }

    @Test
    fun audioProcessorHandles16BitPcm() {
        val dsp = ProEqDsp()
        val proc = KolirEqAudioProcessor(dsp)
        proc.configure(AudioProcessor.AudioFormat(48000, 2, C.ENCODING_PCM_16BIT))
        proc.flush()
        dsp.setSettings(ProEqSettings.flat().copy(autoGain = false, preampDb = -6f))
        var outRms = 0.0
        val inRms = sqrt(0.5) * 0.5
        for (b in 0 until 30) {
            val src = sine(1000.0, 0.5, 512, phase0 = b * 512)
            val input = ByteBuffer.allocateDirect(src.size * 2).order(ByteOrder.nativeOrder())
            src.forEach { input.putShort((it * 32767).toInt().toShort()) }
            input.flip()
            proc.queueInput(input)
            val out = proc.output
            var sum = 0.0
            val n = out.remaining() / 2
            while (out.hasRemaining()) {
                val v = out.getShort() / 32768.0
                sum += v * v
            }
            outRms = sqrt(sum / n)
        }
        assertEquals(-6.0, 20 * log10(outRms / inRms), 0.3)
    }

    @Test
    fun soundCodeCarriesSettingsAiAndPresetForTheStudio() {
        val club = ProEqSettings.PRESETS.first { it.first == "CLUB 128" }.second
        val code = club.soundCode("CLUB 128", listOf(1.234f, -0.5f, 0f, 9f, 2f))
        val o = org.json.JSONObject(code)
        assertEquals("CLUB 128", o.getString("preset"))
        val ai = o.getJSONArray("ai")
        assertEquals(5, ai.length())
        assertEquals(1.23, ai.getDouble(0), 1e-9)
        assertEquals(6.0, ai.getDouble(3), 1e-9)
        assertEquals("LOW_SHELF", o.getJSONArray("bands").getJSONObject(1).getString("type"))
        val back = ProEqSettings.fromJson(code)
        assertNotNull(back)
        assertTrue(back!!.sameCurveAs(club))
    }
}
