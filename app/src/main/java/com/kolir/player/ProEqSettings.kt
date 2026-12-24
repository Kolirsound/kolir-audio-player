// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/** Одна полоса параметрического эквалайзера. */
data class EqBand(
    val type: FilterType,
    val freqHz: Float,
    val gainDb: Float,
    val q: Float,
    val enabled: Boolean = true
) {
    val isActive: Boolean
        get() = enabled && (!type.hasGain || kotlin.math.abs(gainDb) > 0.01f)

    fun coefficients(sampleRate: Double): BiquadCoefficients =
        if (!isActive) BiquadCoefficients.IDENTITY
        else BiquadCoefficients.design(type, freqHz.toDouble(), gainDb.toDouble(), q.toDouble(), sampleRate)
}

/**
 * Полное состояние профессионального эквалайзера KOLIR. Неизменяемое: UI создаёт новый снимок,
 * аудиопоток подхватывает его и плавно переходит к новым значениям.
 */
data class ProEqSettings(
    val bands: List<EqBand>,
    val preampDb: Float = 0f,
    val autoGain: Boolean = true,
    val limiterEnabled: Boolean = true,
    val ceilingDb: Float = -1.0f,
    val releaseMs: Float = 80f,
    val bypass: Boolean = false,
    /** Слой AI Smart EQ: поправки на номинальных частотах [AUTO_LAYER_FREQS] поверх пользовательских полос. */
    val autoLayerDb: List<Float> = List(AUTO_LAYER_FREQS.size) { 0f }
) {
    companion object {
        const val BAND_COUNT = 10
        const val MIN_GAIN_DB = -18f
        const val MAX_GAIN_DB = 18f
        const val MIN_FREQ_HZ = 20f
        const val MAX_FREQ_HZ = 20000f
        const val MIN_Q = 0.1f
        const val MAX_Q = 12f
        const val MIN_PREAMP_DB = -18f
        const val MAX_PREAMP_DB = 12f
        const val MIN_CEILING_DB = -6f
        const val MAX_CEILING_DB = 0f
        /**
         * Центры слоя AI совпадают с ручной сеткой полос (120–10 кГц), а не выбраны произвольно:
         * иначе поправки накладываются на соседние полосы и горбы складываются.
         * Единый источник истины: им пользуются SpectrumMath, DSP, панель и студийный код.
         */
        val AUTO_LAYER_FREQS = floatArrayOf(60f, 120f, 250f, 500f, 1000f, 2500f, 5000f, 10000f)

        /**
         * Добротность слоя: соседние центры отстоят примерно на октаву. Для полосы шириной N октав
         * Q = 2^(N/2) / (2^N − 1); при N = 1 это √2 ≈ 1.41. Так соседние колокола смыкаются на −3 дБ.
         */
        const val AUTO_LAYER_Q = 1.41f

        /** Сколько дБ может добавить слой AI к итоговой кривой ни в одной точке частотной сетки. */
        const val MAX_LAYER_BOOST_DB = 6f
        private const val BUDGET_POINTS = 160
        private const val BUDGET_ITERATIONS = 12

        /** Раскладка по умолчанию: срезы по краям, шельфы, 6 колоколов посередине. */
        fun defaultBands(): List<EqBand> = listOf(
            EqBand(FilterType.LOW_CUT, 25f, 0f, 0.71f, enabled = false),
            EqBand(FilterType.LOW_SHELF, 60f, 0f, 0.71f),
            EqBand(FilterType.PEAK, 120f, 0f, 1.0f),
            EqBand(FilterType.PEAK, 250f, 0f, 1.0f),
            EqBand(FilterType.PEAK, 500f, 0f, 1.0f),
            EqBand(FilterType.PEAK, 1000f, 0f, 1.0f),
            EqBand(FilterType.PEAK, 2500f, 0f, 1.0f),
            EqBand(FilterType.PEAK, 5000f, 0f, 1.0f),
            EqBand(FilterType.HIGH_SHELF, 10000f, 0f, 0.71f),
            EqBand(FilterType.HIGH_CUT, 20000f, 0f, 0.71f, enabled = false)
        )

        fun flat() = ProEqSettings(defaultBands())

        /** Готовые пресеты KOLIR: значения — усиление полос 2–9 (шельфы и колокола). */
        val PRESETS: List<Pair<String, ProEqSettings>> = listOf(
            "FLAT" to flat(),
            "CLUB 128" to fromGains(floatArrayOf(5f, 2.5f, 0f, -1.5f, -1f, 1.5f, 2.5f, 3.5f)),
            "DEEP BASS" to fromGains(floatArrayOf(7f, 4f, 1f, -2f, -1f, 0.5f, 1f, 2f), lowCutHz = 28f),
            "ETHNO VOCAL" to fromGains(floatArrayOf(2f, 0.5f, -1f, 1f, 3f, 3.5f, 2f, 2.5f)),
            "NIGHT DRIVE" to fromGains(floatArrayOf(4.5f, 2f, 0f, -1f, 0f, 1f, 2f, 3f)),
            "TECHNO PUNCH" to fromGains(floatArrayOf(4f, 3.5f, -1f, -2.5f, 0f, 2f, 1.5f, 2f), lowCutHz = 30f),
            "VOCAL CLARITY" to fromGains(floatArrayOf(-1f, -1.5f, -2f, 0f, 2.5f, 4f, 3f, 1.5f)),
            "LOUDNESS" to fromGains(floatArrayOf(6f, 3f, 0f, -2f, -1.5f, 0f, 2f, 5f)),
            "PHONE SPEAKER" to fromGains(floatArrayOf(-4f, 3f, 2f, 0f, 1f, 1.5f, 0f, 1f), lowCutHz = 90f)
        )

        private fun fromGains(g: FloatArray, lowCutHz: Float? = null): ProEqSettings {
            val bands = defaultBands().toMutableList()
            for (i in 1..8) bands[i] = bands[i].copy(gainDb = g[i - 1])
            if (lowCutHz != null) bands[0] = bands[0].copy(freqHz = lowCutHz, enabled = true)
            return ProEqSettings(bands)
        }

        fun fromJson(raw: String?): ProEqSettings? {
            if (raw.isNullOrBlank()) return null
            return try {
                val o = JSONObject(raw)
                val arr = o.getJSONArray("bands")
                val defaults = defaultBands()
                val bands = List(BAND_COUNT) { i ->
                    val b = arr.optJSONObject(i)
                    if (b == null) defaults[i] else EqBand(
                        type = runCatching { FilterType.valueOf(b.getString("type")) }.getOrDefault(defaults[i].type),
                        freqHz = b.optDouble("f", defaults[i].freqHz.toDouble()).toFloat(),
                        gainDb = b.optDouble("g", 0.0).toFloat(),
                        q = b.optDouble("q", defaults[i].q.toDouble()).toFloat(),
                        enabled = b.optBoolean("on", true)
                    )
                }
                ProEqSettings(
                    bands = bands,
                    preampDb = o.optDouble("preamp", 0.0).toFloat(),
                    autoGain = o.optBoolean("autoGain", true),
                    limiterEnabled = o.optBoolean("limiter", true),
                    ceilingDb = o.optDouble("ceiling", -1.0).toFloat(),
                    releaseMs = o.optDouble("release", 80.0).toFloat(),
                    bypass = false
                ).sanitized()
            } catch (_: Throwable) {
                null
            }
        }

        /** Логарифмическая сетка частот для кривой и поиска пика. */
        fun logGrid(points: Int, minHz: Float = MIN_FREQ_HZ, maxHz: Float = MAX_FREQ_HZ): FloatArray {
            val lnMin = ln(minHz)
            val lnMax = ln(maxHz)
            return FloatArray(points) { i -> exp(lnMin + (lnMax - lnMin) * i / (points - 1)) }
        }
    }

    /** Все значения в допустимых пределах (защита от повреждённых настроек и неудачных жестов). */
    fun sanitized(): ProEqSettings = copy(
        bands = bands.map {
            it.copy(
                freqHz = it.freqHz.coerceIn(MIN_FREQ_HZ, MAX_FREQ_HZ),
                gainDb = it.gainDb.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB),
                q = it.q.coerceIn(MIN_Q, MAX_Q)
            )
        },
        preampDb = preampDb.coerceIn(MIN_PREAMP_DB, MAX_PREAMP_DB),
        ceilingDb = ceilingDb.coerceIn(MIN_CEILING_DB, MAX_CEILING_DB),
        releaseMs = releaseMs.coerceIn(10f, 1000f),
        autoLayerDb = autoLayerDb.map { it.coerceIn(-6f, 6f) }
    )

    fun withBand(index: Int, band: EqBand): ProEqSettings {
        if (index !in bands.indices) return this
        return copy(bands = bands.toMutableList().apply { this[index] = band }).sanitized()
    }

    /** Все активные фильтры, включая слой AI, — в порядке обработки. */
    fun activeFilters(sampleRate: Double): List<BiquadCoefficients> {
        val out = ArrayList<BiquadCoefficients>()
        bands.filter { it.isActive }.forEach { out += it.coefficients(sampleRate) }
        autoLayerDb.forEachIndexed { i, g ->
            if (kotlin.math.abs(g) > 0.01f) {
                out += BiquadCoefficients.design(
                    FilterType.PEAK, AUTO_LAYER_FREQS[i].toDouble(), g.toDouble(), AUTO_LAYER_Q.toDouble(), sampleRate
                )
            }
        }
        return out
    }

    /** Суммарная АЧХ полос (без предусиления) в дБ на частоте [freqHz]. */
    fun responseDb(freqHz: Float, sampleRate: Double = 48000.0): Float {
        var sum = 0.0
        for (c in activeFilters(sampleRate)) sum += c.magnitudeDb(freqHz.toDouble(), sampleRate)
        return sum.toFloat()
    }

    /** Кривая на сетке частот: один расчёт коэффициентов на всю сетку. */
    fun responseCurve(freqs: FloatArray, sampleRate: Double = 48000.0): FloatArray {
        val filters = activeFilters(sampleRate)
        return FloatArray(freqs.size) { i ->
            var sum = 0.0
            for (c in filters) sum += c.magnitudeDb(freqs[i].toDouble(), sampleRate)
            sum.toFloat()
        }
    }

    /**
     * Авто-компенсация громкости: понижаем на пик подъёма АЧХ в звуковом диапазоне,
     * чтобы подъёмы EQ не перегружали сигнал и сравнение A/B было честным по громкости.
     */
    fun autoGainDb(sampleRate: Double = 48000.0): Float {
        if (!autoGain) return 0f
        val curve = responseCurve(logGrid(160, 25f, 18000f), sampleRate)
        val peak = curve.maxOrNull() ?: 0f
        return -max(0f, peak)
    }

    /**
     * Бюджет слоя AI: вклад слоя (разница итоговой кривой и кривой без слоя) не выше [maxBoostDb]
     * ни в одной точке сетки. Если превышает, все поправки слоя умножаются на один масштаб,
     * который находится бисекцией, поэтому форма слоя сохраняется. Считается не в горячем пути сэмплов.
     */
    fun withLayerBudget(maxBoostDb: Float = MAX_LAYER_BOOST_DB, sampleRate: Double = 48000.0): ProEqSettings {
        val grid = logGrid(BUDGET_POINTS, 20f, 20000f)
        val base = copy(autoLayerDb = List(AUTO_LAYER_FREQS.size) { 0f }).responseCurve(grid, sampleRate)
        fun scaled(k: Float): ProEqSettings = copy(autoLayerDb = autoLayerDb.map { it * k })
        fun layerBoost(s: ProEqSettings): Float {
            val withLayer = s.responseCurve(grid, sampleRate)
            var m = 0f
            for (i in grid.indices) m = max(m, withLayer[i] - base[i])
            return m
        }
        if (layerBoost(this) <= maxBoostDb) return this
        var lo = 0f
        var hi = 1f
        repeat(BUDGET_ITERATIONS) {
            val mid = (lo + hi) / 2f
            if (layerBoost(scaled(mid)) <= maxBoostDb) lo = mid else hi = mid
        }
        return scaled(lo)
    }

    /** Итоговое предусиление: ручное плюс авто-компенсация. */
    fun effectivePreampDb(sampleRate: Double = 48000.0): Float = preampDb + autoGainDb(sampleRate)

    fun toJson(): String {
        val arr = JSONArray()
        bands.forEach {
            arr.put(
                JSONObject()
                    .put("type", it.type.name)
                    .put("f", it.freqHz.toDouble())
                    .put("g", it.gainDb.toDouble())
                    .put("q", it.q.toDouble())
                    .put("on", it.enabled)
            )
        }
        return JSONObject()
            .put("bands", arr)
            .put("preamp", preampDb.toDouble())
            .put("autoGain", autoGain)
            .put("limiter", limiterEnabled)
            .put("ceiling", ceilingDb.toDouble())
            .put("release", releaseMs.toDouble())
            .toString()
    }

    /**
     * «Код звука» для студии KOLAB: настройки в формате toJson плюс поправки AI Smart EQ и имя пресета.
     * Студия читает его и записывает трек ровно с таким звуком, как в плеере.
     */
    fun soundCode(presetName: String, aiDb: List<Float>): String {
        val ai = JSONArray()
        for (i in AUTO_LAYER_FREQS.indices) ai.put((aiDb.getOrElse(i) { 0f }.coerceIn(-6f, 6f) * 100f).roundToInt() / 100.0)
        return JSONObject(toJson()).put("ai", ai).put("preset", presetName).toString()
    }

    /** Совпадают ли пользовательские полосы с пресетом (слой AI и bypass не учитываются). */
    fun sameCurveAs(other: ProEqSettings): Boolean = bands == other.bands && preampDb == other.preampDb
}
