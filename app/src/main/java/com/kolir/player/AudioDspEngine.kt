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
        const val PREFS_NAME = "kolir_pro_eq_prefs"
        const val KEY_SETTINGS = "settings"
        private const val KEY_DEVICE_PROFILES = "device_profiles"
        private const val KEY_MANUAL = "manual_override"
        private const val KEY_DEFAULT = "default_settings"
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

    /** Профили по устройствам и откуда сейчас взяты настройки (для диагностики). */
    private var deviceProfiles: Map<String, ProEqSettings> = linkedMapOf()
    private var defaultEq: ProEqSettings = ProEqSettings.PRESETS.first { it.first == "CLUB 128" }.second
    private var resolver = EqProfileResolver(deviceProfiles, defaultEq)

    /** Ключ текущего устройства; null, пока система не сообщила выход. */
    var activeDeviceKey: String? = null
        private set
    var eqSource: EqSource = EqSource.DEFAULT
        private set

    /** true, если пользователь сам менял EQ: тогда профиль устройства не перезаписывает его выбор. */
    var manualOverride: Boolean = false
        private set

    private var visualizer: Visualizer? = null
    private var currentSessionId: Int = 0

    private val aiBandsDb = FloatArray(ProEqSettings.AUTO_LAYER_FREQS.size)
    private val smoothEnergy = FloatArray(ProEqSettings.AUTO_LAYER_FREQS.size)
    private val bandEdgesHz = SpectrumMath.edgesFromCenters(ProEqSettings.AUTO_LAYER_FREQS)
    private var lastAiApplyTime = 0L
    private var lastSaveTime = 0L
    private val deferredSave = Runnable { savePreferences() }

    var onSpectrumUpdated: ((FloatArray) -> Unit)? = null
    var onStateChanged: (() -> Unit)? = null
    /** Пользователь меняет звук прямо сейчас и ждёт, что услышит это сразу. */
    var onEdited: (() -> Unit)? = null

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
        manualOverride = true
        eqSource = EqSource.MANUAL
        applySettings(next, presetName)
        onEdited?.invoke()
        scheduleSave()
    }

    private fun applySettings(next: ProEqSettings, presetName: String) {
        settings = next.sanitized().copy(autoLayerDb = if (aiEqEnabled) aiBandsDb.toList() else zeroLayer())
        activePresetName = presetName
        dsp.setSettings(settings)
        notifyStateChanged()
    }

    /**
     * Сообщает движку, какое устройство сейчас выводит звук. Если пользователь вручную не менял EQ,
     * применяется профиль этого устройства (или настройки по умолчанию, если профиля нет).
     * При null ничего не меняется: текущие настройки остаются как есть.
     */
    fun setActiveDevice(deviceKey: String?) {
        if (deviceKey == null || deviceKey == activeDeviceKey) return
        activeDeviceKey = deviceKey
        applyResolution()
        notifyStateChanged()
    }

    /** Сбрасывает ручной выбор: снова действует профиль текущего устройства. */
    fun resetManualOverride() {
        manualOverride = false
        applyResolution()
        scheduleSave()
    }

    val hasDeviceProfile: Boolean
        get() = deviceProfiles.containsKey(activeDeviceKey)

    /**
     * Включает автоматическое переключение, не меняя текущий звук. Если у устройства ещё нет профиля,
     * им становятся текущие настройки. При самом первом включении они же действуют для остальных устройств:
     * до этого момента пользователь слышал их везде.
     */
    fun enableAutoProfiles(): Boolean {
        if (activeDeviceKey == null) return false
        if (hasDeviceProfile) {
            resetManualOverride()
            return true
        }
        if (deviceProfiles.isEmpty() && !prefs.contains(KEY_DEFAULT)) {
            defaultEq = settings.copy(bypass = false, autoLayerDb = zeroLayer())
            prefs.edit().putString(KEY_DEFAULT, defaultEq.toJson()).apply()
        }
        return saveAsDeviceProfile()
    }

    /** Сохраняет текущие настройки как профиль активного устройства. Возвращает false, если устройство не задано. */
    fun saveAsDeviceProfile(): Boolean {
        val key = activeDeviceKey ?: return false
        deviceProfiles = deviceProfiles + (key to settings.copy(bypass = false, autoLayerDb = zeroLayer()))
        resolver = EqProfileResolver(deviceProfiles, defaultEq)
        manualOverride = false
        applyResolution()
        scheduleSave()
        return true
    }

    /** Удаляет профиль активного устройства. */
    fun removeDeviceProfile(): Boolean {
        val key = activeDeviceKey ?: return false
        if (!deviceProfiles.containsKey(key)) return false
        deviceProfiles = deviceProfiles - key
        resolver = EqProfileResolver(deviceProfiles, defaultEq)
        applyResolution()
        scheduleSave()
        return true
    }

    private fun applyResolution() {
        // Без устройства профили не применяются: текущие настройки пользователя не трогаем
        val key = activeDeviceKey ?: return
        val res = resolver.resolve(key, if (manualOverride) settings else null)
        eqSource = res.source
        if (res.source != EqSource.MANUAL) {
            val name = presetNameFor(res.settings, ProEqSettings.PRESETS + userPresets.toList(), CUSTOM)
            applySettings(res.settings.copy(bypass = settings.bypass), name)
        }
    }

    fun updateBand(index: Int, band: EqBand) = updateSettings(settings.withBand(index, band))

    fun setBypass(bypass: Boolean) {
        ExternalEqService.setBypass(bypass)
        settings = settings.copy(bypass = bypass)
        dsp.setSettings(settings)
        onEdited?.invoke()
        notifyStateChanged()
    }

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

    fun setAiEqEnabled(enabled: Boolean) {
        aiEqEnabled = enabled
        aiBandsDb.fill(0f)
        smoothEnergy.fill(0f)
        settings = settings.copy(autoLayerDb = zeroLayer())
        dsp.setSettings(settings)
        savePreferences()
        notifyStateChanged()
    }

    fun aiCorrections(): FloatArray = aiBandsDb.copyOf()

    /** Код текущего звука (полосы, предусиление, лимитер, AI-поправки) для студии KOLAB. */
    fun soundCode(): String = settings.soundCode(
        activePresetName,
        if (aiEqEnabled && !settings.bypass) aiBandsDb.toList() else zeroLayer()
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

        val avg = smoothEnergy.sum() / smoothEnergy.size
        if (avg < 0.05f) return
        // Целевой тональный баланс клубного звука: немного больше низа и верха, ровная середина
        val targetProfile = floatArrayOf(0.62f, 0.56f, 0.5f, 0.53f, 0.58f)
        var changed = false
        for (i in aiBandsDb.indices) {
            val relative = (smoothEnergy[i] / avg) * 0.55f
            val desired = ((targetProfile[i] - relative) * 12f).coerceIn(-6f, 6f)
            val delta = (desired - aiBandsDb[i]).coerceIn(-0.3f, 0.3f)
            if (kotlin.math.abs(delta) > 0.01f) changed = true
            aiBandsDb[i] = (aiBandsDb[i] + delta).coerceIn(-6f, 6f)
        }
        if (changed) {
            settings = settings.copy(autoLayerDb = aiBandsDb.toList())
            dsp.setSettings(settings)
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
            .putString(KEY_DEVICE_PROFILES, EqProfileCodec.encode(deviceProfiles))
            .putBoolean(KEY_MANUAL, manualOverride)
            .apply()
    }

    private fun loadPreferences() {
        settings = ProEqSettings.fromJson(prefs.getString(KEY_SETTINGS, null))
            ?: ProEqSettings.PRESETS.first { it.first == "CLUB 128" }.second
        activePresetName = prefs.getString(KEY_PRESET, null) ?: "CLUB 128"
        aiEqEnabled = prefs.getBoolean(KEY_AI, false)
        // Старые версии не знали про ручной выбор: если настройки уже сохранены, считаем их ручными,
        // чтобы профиль устройства не перезаписал их при запуске
        manualOverride = prefs.getBoolean(KEY_MANUAL, prefs.contains(KEY_SETTINGS))
        eqSource = if (manualOverride) EqSource.MANUAL else EqSource.DEFAULT
        ProEqSettings.fromJson(prefs.getString(KEY_DEFAULT, null))?.let { defaultEq = it }
        deviceProfiles = EqProfileCodec.decode(prefs.getString(KEY_DEVICE_PROFILES, null))
        resolver = EqProfileResolver(deviceProfiles, defaultEq)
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
