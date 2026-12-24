package com.kolir.player

import android.content.Context
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.util.Locale
import kotlin.math.min

/**
 * Звуковой движок KOLIR: профессиональный эквалайзер (своя обработка внутри ExoPlayer),
 * пресеты, спектр и AI Smart EQ.
 *
 * Системные эффекты Android (Equalizer, BassBoost) больше не используются: их число полос и качество
 * зависят от телефона. Вся обработка идёт в [ProEqDsp]: одинаково на любом устройстве, плавно в эфире.
 */
class AudioDspEngine(context: Context) {

    companion object {
        private const val TAG = "KolirDsp"
        private const val PREFS_NAME = "kolir_pro_eq_prefs"
        private const val KEY_SETTINGS = "settings"
        private const val KEY_PRESET = "preset"
        private const val KEY_AI = "ai_eq"
        private const val KEY_USER_PRESETS = "user_presets"
        const val SPECTRUM_BARS = 24
        const val CUSTOM = "CUSTOM"
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Обработка, которую PlaybackService встраивает в ExoPlayer. */
    val dsp = ProEqDsp()

    var settings: ProEqSettings = ProEqSettings.flat()
        private set
    var activePresetName: String = "FLAT"
        private set
    var aiEqEnabled: Boolean = false
        private set

    private var userPresets: MutableMap<String, ProEqSettings> = linkedMapOf()

    private var visualizer: Visualizer? = null
    private var currentSessionId: Int = 0

    private val aiBandsDb = FloatArray(ProEqSettings.AUTO_LAYER_FREQS.size)
    private val smoothEnergy = FloatArray(ProEqSettings.AUTO_LAYER_FREQS.size)
    private val bandEdgesHz = SpectrumMath.edgesFromCenters(ProEqSettings.AUTO_LAYER_FREQS)
    private var lastAiApplyTime = 0L
    private var lastSaveTime = 0L
    private val deferredSave = Runnable { savePreferences() }

    /** Доля выученных поправок, уже введённых в слой после включения AI: 0 → 1 за несколько применений. */
    private var aiFade = 1f
    private val settleAgain = Runnable { pushSettings() }

    var onSpectrumUpdated: ((FloatArray) -> Unit)? = null
    var onStateChanged: (() -> Unit)? = null

    init {
        loadPreferences()
        dsp.setSettings(settings)
    }

    // ==================== ЭКВАЛАЙЗЕР ====================

    /**
     * Новое состояние эквалайзера из UI. Звук меняется сразу и плавно; сохранение на диск
     * откладывается, чтобы перетаскивание полосы не писало настройки 60 раз в секунду.
     */
    fun updateSettings(next: ProEqSettings, presetName: String = CUSTOM) {
        settings = next.sanitized().copy(autoLayerDb = currentLayer())
        activePresetName = presetName
        pushSettings()
        scheduleSave()
        notifyStateChanged()
    }

    fun updateBand(index: Int, band: EqBand) = updateSettings(settings.withBand(index, band))

    fun setBypass(bypass: Boolean) {
        settings = settings.copy(bypass = bypass)
        pushSettings()
        notifyStateChanged()
    }

    /**
     * Отправляет настройки в DSP. Если компенсация предусиления ещё не дошла до цели
     * (по 1 дБ за вызов), повторяем через 50 мс, пока она не сойдётся.
     */
    private fun pushSettings() {
        mainHandler.removeCallbacks(settleAgain)
        dsp.setSettings(settings)
        if (dsp.autoCompSettling) mainHandler.postDelayed(settleAgain, 50L)
    }

    /** Слой AI, который реально звучит: выученные поправки, умноженные на долю нарастания. */
    private fun currentLayer(): List<Float> =
        if (aiEqEnabled) aiBandsDb.map { it * aiFade } else zeroLayer()

    fun presetNames(): List<String> = ProEqSettings.PRESETS.map { it.first } + userPresets.keys

    fun isUserPreset(name: String): Boolean = userPresets.containsKey(name)

    fun applyPreset(name: String) {
        val preset = ProEqSettings.PRESETS.firstOrNull { it.first == name }?.second ?: userPresets[name] ?: return
        // Пресет меняет кривую, но не трогает настройки выхода (лимитер, потолок) и режим A/B
        updateSettings(
            preset.copy(
                limiterEnabled = settings.limiterEnabled,
                ceilingDb = settings.ceilingDb,
                releaseMs = settings.releaseMs,
                bypass = settings.bypass
            ),
            name
        )
    }

    fun saveUserPreset(name: String): Boolean {
        val clean = name.trim().uppercase(Locale.ROOT)
        if (clean.isEmpty() || clean == CUSTOM || ProEqSettings.PRESETS.any { it.first == clean }) return false
        userPresets[clean] = settings.copy(bypass = false, autoLayerDb = zeroLayer())
        activePresetName = clean
        savePreferences()
        notifyStateChanged()
        return true
    }

    fun deleteUserPreset(name: String) {
        if (userPresets.remove(name) != null) {
            if (activePresetName == name) activePresetName = CUSTOM
            savePreferences()
            notifyStateChanged()
        }
    }

    // ==================== AI SMART EQ ====================

    /**
     * Включение AI. Выученные поправки не обнуляются: слой начинается с нуля и нарастает
     * до них за несколько применений, поэтому входа со скачком громкости нет.
     * Анализ (EMA энергии) начинается заново, это состояние анализа, а не настройка.
     */
    fun setAiEqEnabled(enabled: Boolean) {
        aiEqEnabled = enabled
        if (enabled) {
            smoothEnergy.fill(0f)
            aiFade = 0f
        }
        settings = settings.copy(autoLayerDb = currentLayer())
        pushSettings()
        savePreferences()
        notifyStateChanged()
    }

    fun aiCorrections(): FloatArray = aiBandsDb.copyOf()

    /** Код текущего звука (полосы, предусиление, лимитер, AI-поправки) для студии KOLAB. */
    fun soundCode(): String = settings.soundCode(
        activePresetName,
        if (aiEqEnabled && !settings.bypass) currentLayer() else zeroLayer()
    )

    // ==================== СПЕКТР ====================

    fun attachToSession(sessionId: Int) {
        releaseEffects()
        if (sessionId == 0) return
        currentSessionId = sessionId
        attachVisualizer(sessionId)
        notifyStateChanged()
    }

    val hasVisualizer: Boolean
        get() = visualizer != null

    fun refreshVisualizerPermission() {
        if (visualizer == null && currentSessionId != 0) attachVisualizer(currentSessionId)
    }

    fun releaseEffects() {
        currentSessionId = 0
        // Ошибки освобождения безвредны (ресурс мог уже быть освобождён системой), поэтому не логируем
        try { visualizer?.enabled = false } catch (_: Throwable) {}
        try { visualizer?.release() } catch (_: Throwable) {}
        visualizer = null
    }

    fun getStatusSummary(): String {
        val parts = mutableListOf<String>()
        parts += if (settings.bypass) "EQ: BYPASS (A/B)" else "EQ: $activePresetName"
        if (aiEqEnabled) parts += "AI EQ"
        val gr = dsp.gainReductionDb
        parts += when {
            !settings.limiterEnabled -> "Лимитер: выкл"
            gr < -0.3f -> String.format(Locale.US, "Лимитер: %.1f dB", gr)
            else -> String.format(Locale.US, "Лимитер: %.1f dBFS", settings.ceilingDb)
        }
        return parts.joinToString("  •  ")
    }

    // Visualizer требует разрешение RECORD_AUDIO (без него конструктор бросает исключение),
    // хотя звук с микрофона не пишется: анализируется только выход плеера.
    private fun attachVisualizer(sessionId: Int) {
        try {
            val sizeRange = Visualizer.getCaptureSizeRange()
            val captureSize = min(1024, sizeRange[1])
            val vis = Visualizer(sessionId).apply {
                this.captureSize = captureSize
                setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (fft != null) processFftFrame(fft, samplingRate)
                    }
                }, Visualizer.getMaxCaptureRate() / 2, false, true)
                enabled = true
            }
            visualizer = vis
        } catch (e: Throwable) {
            Log.w(TAG, "Visualizer unavailable", e)
            visualizer = null
        }
    }

    // Вызывается из фонового потока Visualizer. samplingRate приходит в миллигерцах.
    private fun processFftFrame(fft: ByteArray, samplingRate: Int) {
        if (fft.size / 2 < 32) return
        val visualBars = SpectrumMath.spectrumBars(fft, samplingRate, SPECTRUM_BARS)
        val frameEnergy = SpectrumMath.bandEnergies(fft, samplingRate, bandEdgesHz)
        mainHandler.post { onFftFrameOnMainThread(visualBars, frameEnergy) }
    }

    private fun onFftFrameOnMainThread(visualBars: FloatArray, frameEnergy: FloatArray) {
        onSpectrumUpdated?.invoke(visualBars)
        if (!aiEqEnabled || settings.bypass) return

        if (frameEnergy.sum() < 0.35f) return
        val emaAlpha = 0.045f
        for (i in smoothEnergy.indices) {
            smoothEnergy[i] = if (smoothEnergy[i] == 0f) frameEnergy[i]
            else smoothEnergy[i] * (1f - emaAlpha) + frameEnergy[i] * emaAlpha
        }

        val now = System.currentTimeMillis()
        if (now - lastAiApplyTime < 350L) return
        lastAiApplyTime = now

        // Нарастание после включения: каждое применение вводит ещё пятую часть выученных поправок
        if (aiFade < 1f) {
            aiFade = min(1f, aiFade + 0.2f)
            settings = settings.copy(autoLayerDb = currentLayer())
            pushSettings()
            notifyStateChanged()
        }

        val avg = smoothEnergy.sum() / smoothEnergy.size
        if (avg < 0.05f) return
        // Целевой тональный баланс клубного звука: немного больше низа и верха, ровная середина.
        // Восемь значений на центрах AUTO_LAYER_FREQS: 60, 120, 250, 500, 1k, 2.5k, 5k, 10k Гц.
        // Получены из прежних пяти (0.62, 0.56, 0.5, 0.53, 0.58) интерполяцией по логарифму частоты.
        val targetProfile = floatArrayOf(0.62f, 0.59f, 0.56f, 0.53f, 0.50f, 0.52f, 0.54f, 0.57f)
        var changed = false
        for (i in aiBandsDb.indices) {
            val relative = (smoothEnergy[i] / avg) * 0.55f
            val desired = ((targetProfile[i] - relative) * 12f).coerceIn(-6f, 6f)
            val delta = (desired - aiBandsDb[i]).coerceIn(-0.3f, 0.3f)
            if (kotlin.math.abs(delta) > 0.01f) changed = true
            aiBandsDb[i] = (aiBandsDb[i] + delta).coerceIn(-6f, 6f)
        }
        if (changed) {
            settings = settings.copy(autoLayerDb = currentLayer())
            pushSettings()
            notifyStateChanged()
        }
    }

    // ==================== НАСТРОЙКИ ====================

    private fun zeroLayer() = List(ProEqSettings.AUTO_LAYER_FREQS.size) { 0f }

    private fun notifyStateChanged() {
        mainHandler.post { onStateChanged?.invoke() }
    }

    private fun scheduleSave() {
        mainHandler.removeCallbacks(deferredSave)
        val now = System.currentTimeMillis()
        if (now - lastSaveTime > 2000L) savePreferences() else mainHandler.postDelayed(deferredSave, 500L)
    }

    fun savePreferences() {
        lastSaveTime = System.currentTimeMillis()
        val presets = JSONObject()
        userPresets.forEach { (name, s) -> presets.put(name, s.toJson()) }
        prefs.edit()
            .putString(KEY_SETTINGS, settings.toJson())
            .putString(KEY_PRESET, activePresetName)
            .putBoolean(KEY_AI, aiEqEnabled)
            .putString(KEY_USER_PRESETS, presets.toString())
            .apply()
    }

    private fun loadPreferences() {
        settings = ProEqSettings.fromJson(prefs.getString(KEY_SETTINGS, null))
            ?: ProEqSettings.PRESETS.first { it.first == "CLUB 128" }.second
        activePresetName = prefs.getString(KEY_PRESET, null) ?: "CLUB 128"
        aiEqEnabled = prefs.getBoolean(KEY_AI, false)
        try {
            val o = JSONObject(prefs.getString(KEY_USER_PRESETS, null) ?: "{}")
            o.keys().forEach { name ->
                ProEqSettings.fromJson(o.optString(name))?.let { userPresets[name] = it }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "loadPreferences: повреждённые пользовательские пресеты", e)
        }
    }
}
