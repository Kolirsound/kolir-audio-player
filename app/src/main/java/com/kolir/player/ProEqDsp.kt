// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Лимитер пиков с упреждением (look-ahead), связанный по каналам.
 * Сигнал задерживается на окно упреждения, поэтому усиление успевает снизиться до прихода пика.
 * Финальное ограничение по потолку гарантирует, что выход никогда не превысит [ceiling].
 */
class LookaheadLimiter(sampleRate: Int, private val channels: Int, lookaheadMs: Float = 2f) {

    private val lookahead = max(1, (sampleRate * lookaheadMs / 1000f).toInt())
    private val size = lookahead + 1
    private val delay = Array(channels) { FloatArray(size) }
    private var writePos = 0

    // Монотонная очередь для скользящего минимума требуемого усиления
    private val dqValue = FloatArray(size + 1)
    private val dqIndex = LongArray(size + 1)
    private var dqHead = 0
    private var dqTail = 0
    private var sampleIndex = 0L

    private var gain = 1f
    private val attackCoef = (1.0 - exp(-4.6 / lookahead)).toFloat()
    private var releaseCoef = 0f
    private val rate = sampleRate

    var ceiling = 0.891f // −1 dBFS
    var enabled = true

    /** Минимальное усиление в последнем блоке (для индикатора gain reduction). */
    var minGainInBlock = 1f
        private set

    init {
        setReleaseMs(80f)
    }

    val latencyFrames: Int
        get() = lookahead

    fun setReleaseMs(ms: Float) {
        releaseCoef = (1.0 - exp(-1.0 / (rate * ms.coerceAtLeast(1f) / 1000.0))).toFloat()
    }

    fun reset() {
        delay.forEach { it.fill(0f) }
        writePos = 0
        dqHead = 0
        dqTail = 0
        sampleIndex = 0L
        gain = 1f
    }

    private fun dqSize() = (dqTail - dqHead + dqValue.size) % dqValue.size

    /** Обрабатывает [frames] кадров interleaved-буфера на месте. */
    fun process(buf: FloatArray, frames: Int) {
        val cap = dqValue.size
        var blockMin = 1f
        val ceil = ceiling
        for (f in 0 until frames) {
            val base = f * channels
            var peak = 0f
            for (ch in 0 until channels) {
                val x = buf[base + ch]
                val a = abs(x)
                if (a > peak) peak = a
            }
            val required = if (enabled && peak > ceil) ceil / peak else 1f

            // Скользящий минимум за окно упреждения
            while (dqSize() > 0) {
                val last = (dqTail - 1 + cap) % cap
                if (dqValue[last] >= required) dqTail = last else break
            }
            dqValue[dqTail] = required
            dqIndex[dqTail] = sampleIndex
            dqTail = (dqTail + 1) % cap
            while (dqIndex[dqHead] <= sampleIndex - size) dqHead = (dqHead + 1) % cap
            val target = dqValue[dqHead]

            gain += (target - gain) * (if (target < gain) attackCoef else releaseCoef)
            if (gain < blockMin) blockMin = gain

            // Задержка: выходной сэмпл — тот, что пришёл lookahead кадров назад
            val readPos = (writePos + 1) % size
            for (ch in 0 until channels) {
                val line = delay[ch]
                line[writePos] = buf[base + ch]
                var y = line[readPos] * gain
                val limit = if (enabled) ceil else 1f
                if (y > limit) y = limit else if (y < -limit) y = -limit
                buf[base + ch] = y
            }
            writePos = readPos
            sampleIndex++
        }
        minGainInBlock = blockMin
    }
}

/**
 * Обработка профессионального эквалайзера: предусиление → 10 полос + слой AI → лимитер.
 * Все изменения настроек применяются плавно (≈25 мс), поэтому крутить EQ в эфире можно без щелчков.
 * Класс не знает об Android и проверяется юнит-тестами на синтетических сигналах.
 */
class ProEqDsp {

    companion object {
        private const val BLOCK = 32
        private const val SMOOTH_MS = 25.0
        /** Число слотов выводится из размеров массивов, а не литералом: иначе при смене полос это молча разойдётся. */
        private val SLOTS = ProEqSettings.BAND_COUNT + ProEqSettings.AUTO_LAYER_FREQS.size
    }

    private class Slot {
        var type = FilterType.PEAK
        var freq = 1000.0
        var gain = 0.0
        var q = 1.0
        var targetFreq = 1000.0
        var targetGain = 0.0
        var targetQ = 1.0
        var coefs = BiquadCoefficients.IDENTITY
        var dirty = true
        var states: Array<BiquadState> = emptyArray()
        /** Полоса ничего не делает и уже пришла к нейтральному положению: её можно пропустить. */
        var idle = true
    }

    /** Снимок для аудиопотока: настройки уже с бюджетом слоя и поправка предусиления. */
    private class Pending(val settings: ProEqSettings, val autoDb: Float)

    @Volatile
    private var pending: Pending? = Pending(ProEqSettings.flat(), 0f)
    private var applied: ProEqSettings = ProEqSettings.flat()

    /** Авто-компенсация, которую уже применили. Меняется только в [setSettings]. */
    @Volatile
    private var committedAutoDb = 0f

    /** Компенсация ещё не дошла до цели: вызывающему стоит повторить [setSettings]. */
    @Volatile
    var autoCompSettling = false
        private set

    /** Текущая авто-компенсация предусиления в дБ (для тестов и индикации). */
    val autoCompDb: Float
        get() = committedAutoDb

    @Volatile
    private var sampleRate = 48000
    private var channels = 2
    private val slots = Array(SLOTS) { Slot() }
    private var limiter = LookaheadLimiter(sampleRate, channels)

    private var preampLin = 1.0
    private var targetPreampLin = 1.0
    private var wet = 1.0
    private var targetWet = 1.0
    private var smoothK = 0.0
    private var dry = FloatArray(0)

    @Volatile var inputPeakDb = -120f
        private set
    @Volatile var outputPeakDb = -120f
        private set
    @Volatile var gainReductionDb = 0f
        private set

    init {
        configure(48000, 2)
    }

    /**
     * Новые настройки. Вызывается с UI и из AI-кадра, не из аудиопотока. Здесь же:
     * бюджет слоя AI (вклад не выше порога по итоговой кривой) и ограничение компенсации
     * предусиления: не больше 1 дБ за вызов, и не двигаем её при разнице меньше 0.2 дБ.
     * Компенсация считается по цели (настройки), а не по мгновенному состоянию, поэтому не «дышит».
     */
    @Synchronized
    fun setSettings(settings: ProEqSettings) {
        val rate = sampleRate.toDouble()
        val budgeted = settings.sanitized().withLayerBudget(ProEqSettings.MAX_LAYER_BOOST_DB, rate)
        val goal = budgeted.autoGainDb(rate)
        val diff = goal - committedAutoDb
        if (abs(diff) >= 0.2f) committedAutoDb += diff.coerceIn(-1f, 1f)
        autoCompSettling = abs(goal - committedAutoDb) >= 0.2f
        pending = Pending(budgeted, committedAutoDb)
    }

    fun configure(rate: Int, channelCount: Int) {
        sampleRate = rate
        channels = channelCount
        smoothK = 1.0 - exp(-BLOCK / (SMOOTH_MS / 1000.0 * rate))
        slots.forEach { s ->
            s.states = Array(channelCount) { BiquadState() }
            s.dirty = true
        }
        limiter = LookaheadLimiter(rate, channelCount)
        // Новый формат: сразу встаём в целевое положение без плавного перехода
        val p = pending
        pending = null
        applyTargets(p?.settings ?: applied, p?.autoDb ?: committedAutoDb, snap = true)
    }

    fun reset() {
        slots.forEach { s -> s.states.forEach { it.reset() } }
        limiter.reset()
    }

    val latencyFrames: Int
        get() = limiter.latencyFrames

    /** Выставляет цели слотов; вызывается из [setSettings]-снимка, без аллокаций. */
    private fun applyTargets(s: ProEqSettings, autoDb: Float, snap: Boolean) {
        applied = s
        val nyquistSafe = sampleRate * 0.45
        for (i in 0 until SLOTS) {
            val slot = slots[i]
            val type: FilterType
            var f: Double
            var g: Double
            var q: Double
            if (i < ProEqSettings.BAND_COUNT) {
                val b = s.bands[i]
                type = b.type
                f = b.freqHz.toDouble()
                q = b.q.toDouble()
                g = if (b.enabled) b.gainDb.toDouble() else 0.0
                // Выключенный срез уезжает за край диапазона — так он исчезает плавно
                if (!b.enabled && type == FilterType.LOW_CUT) f = 10.0
                if (!b.enabled && type == FilterType.HIGH_CUT) f = nyquistSafe
            } else {
                val k = i - ProEqSettings.BAND_COUNT
                type = FilterType.PEAK
                f = ProEqSettings.AUTO_LAYER_FREQS[k].toDouble()
                q = ProEqSettings.AUTO_LAYER_Q.toDouble()
                g = s.autoLayerDb.getOrElse(k) { 0f }.toDouble()
            }
            f = f.coerceIn(10.0, nyquistSafe)
            if (slot.type != type) {
                // Смена типа фильтра: начинаем с нейтрального положения нового типа
                slot.type = type
                slot.gain = 0.0
                slot.freq = when (type) {
                    FilterType.LOW_CUT -> 10.0
                    FilterType.HIGH_CUT -> nyquistSafe
                    else -> f
                }
                slot.q = q
                slot.states.forEach { it.reset() }
            }
            slot.targetFreq = f
            slot.targetGain = g
            slot.targetQ = q
            if (snap) {
                slot.freq = f
                slot.gain = g
                slot.q = q
            }
            slot.dirty = true
        }
        targetPreampLin = 10.0.pow((s.preampDb + autoDb) / 20.0)
        targetWet = if (s.bypass) 0.0 else 1.0
        if (snap) {
            preampLin = targetPreampLin
            wet = targetWet
        }
        limiter.enabled = s.limiterEnabled && !s.bypass
        limiter.ceiling = 10.0.pow(s.ceilingDb / 20.0).toFloat()
        limiter.setReleaseMs(s.releaseMs)
    }

    private fun isNeutral(slot: Slot): Boolean = when (slot.type) {
        FilterType.LOW_CUT -> slot.freq <= 10.5 && slot.targetFreq <= 10.5
        FilterType.HIGH_CUT -> slot.freq >= sampleRate * 0.449 && slot.targetFreq >= sampleRate * 0.449
        else -> abs(slot.gain) < 0.005 && abs(slot.targetGain) < 0.005
    }

    private fun stepSmoothing(slot: Slot) {
        val k = smoothK
        val df = ln(slot.targetFreq) - ln(slot.freq)
        val dq = ln(slot.targetQ) - ln(slot.q)
        val dg = slot.targetGain - slot.gain
        var changed = false
        if (abs(df) > 1e-4) { slot.freq *= exp(df * k); changed = true } else slot.freq = slot.targetFreq
        if (abs(dq) > 1e-4) { slot.q *= exp(dq * k); changed = true } else slot.q = slot.targetQ
        if (abs(dg) > 1e-3) { slot.gain += dg * k; changed = true } else slot.gain = slot.targetGain
        if (changed || slot.dirty) {
            slot.coefs = BiquadCoefficients.design(slot.type, slot.freq, slot.gain, slot.q, sampleRate.toDouble())
            slot.dirty = changed
        }
        val nowIdle = isNeutral(slot)
        // Полоса ушла в нейтраль: очищаем память фильтра, чтобы при включении не было «хвоста»
        if (nowIdle && !slot.idle) slot.states.forEach { it.reset() }
        slot.idle = nowIdle
    }

    /** Обрабатывает [frames] кадров interleaved float-буфера на месте. */
    fun process(buf: FloatArray, frames: Int) {
        pending?.let {
            pending = null
            applyTargets(it.settings, it.autoDb, snap = false)
        }
        val n = frames * channels
        if (dry.size < n) dry = FloatArray(n)
        var inPeak = 0f
        for (i in 0 until n) {
            val a = abs(buf[i])
            if (a > inPeak) inPeak = a
            dry[i] = buf[i]
        }

        var start = 0
        while (start < frames) {
            val len = min(BLOCK, frames - start)
            for (slot in slots) stepSmoothing(slot)
            val dp = targetPreampLin - preampLin
            val pStep = if (abs(dp) > 1e-6) dp * smoothK / len else 0.0
            val dw = targetWet - wet
            val wStep = if (abs(dw) > 1e-6) dw * smoothK * 2.0 / len else 0.0
            for (f in start until start + len) {
                preampLin += pStep
                wet = (wet + wStep).coerceIn(0.0, 1.0)
                val base = f * channels
                for (ch in 0 until channels) {
                    val x = dry[base + ch].toDouble()
                    var y = x * preampLin
                    for (slot in slots) {
                        if (!slot.idle) y = slot.states[ch].process(y, slot.coefs)
                    }
                    buf[base + ch] = (y * wet + x * (1.0 - wet)).toFloat()
                }
            }
            if (abs(targetWet - wet) < 1e-3) wet = targetWet
            if (abs(targetPreampLin - preampLin) < 1e-5) preampLin = targetPreampLin
            start += len
        }
        for (slot in slots) slot.states.forEach { it.sanitize() }

        limiter.process(buf, frames)

        var outPeak = 0f
        for (i in 0 until n) {
            val a = abs(buf[i])
            if (a > outPeak) outPeak = a
        }
        inputPeakDb = toDb(inPeak)
        outputPeakDb = toDb(outPeak)
        gainReductionDb = toDb(limiter.minGainInBlock)
    }

    private fun toDb(lin: Float): Float = if (lin <= 1e-6f) -120f else (20.0 * log10(lin.toDouble())).toFloat()
}
