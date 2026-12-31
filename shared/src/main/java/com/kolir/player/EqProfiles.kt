// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.json.JSONObject

/** Откуда взяты активные настройки EQ: ручной выбор, профиль устройства или значение по умолчанию. */
enum class EqSource { MANUAL, DEVICE_PROFILE, DEFAULT }

/** Результат выбора: какие настройки применить и почему. Нужен для экрана диагностики. */
data class EqResolution(
    val settings: ProEqSettings,
    val source: EqSource,
    val profileKey: String?
)

/**
 * Чистая логика выбора настроек EQ. Без Android-зависимостей, поэтому тестируется на JVM.
 *
 * Приоритет: ручной выбор пользователя > профиль устройства > настройки по умолчанию.
 * Ручной выбор не сохраняется в профили устройств: он действует, пока пользователь его не сбросит.
 */
class EqProfileResolver(
    private val deviceProfiles: Map<String, ProEqSettings>,
    private val defaultSettings: ProEqSettings
) {
    fun resolve(deviceKey: String?, manualOverride: ProEqSettings?): EqResolution {
        if (manualOverride != null) {
            return EqResolution(manualOverride.sanitized(), EqSource.MANUAL, null)
        }
        if (deviceKey != null) {
            val profile = deviceProfiles[deviceKey]
            if (profile != null) {
                return EqResolution(profile.sanitized(), EqSource.DEVICE_PROFILE, deviceKey)
            }
        }
        return EqResolution(defaultSettings.sanitized(), EqSource.DEFAULT, null)
    }

    /** Новый набор профилей с заданным профилем устройства. Исходный объект не меняется. */
    fun withDeviceProfile(deviceKey: String, settings: ProEqSettings): EqProfileResolver =
        EqProfileResolver(deviceProfiles + (deviceKey to settings.sanitized()), defaultSettings)

    /** Новый набор профилей без профиля устройства. */
    fun withoutDeviceProfile(deviceKey: String): EqProfileResolver =
        EqProfileResolver(deviceProfiles - deviceKey, defaultSettings)
}

/** Имя первого пресета с такой же кривой или [fallback], если настройки ни с чем не совпадают. */
fun presetNameFor(settings: ProEqSettings, presets: List<Pair<String, ProEqSettings>>, fallback: String): String =
    presets.firstOrNull { settings.sameCurveAs(it.second) }?.first ?: fallback

/** Хранение профилей устройств в виде одной JSON-строки. Повреждённые записи пропускаются. */
object EqProfileCodec {

    fun encode(profiles: Map<String, ProEqSettings>): String {
        val o = JSONObject()
        profiles.forEach { (key, settings) -> o.put(key, JSONObject(settings.toJson())) }
        return o.toString()
    }

    fun decode(raw: String?): Map<String, ProEqSettings> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            val o = JSONObject(raw)
            val out = LinkedHashMap<String, ProEqSettings>()
            for (key in o.keys()) {
                ProEqSettings.fromJson(o.optJSONObject(key)?.toString())?.let { out[key] = it }
            }
            out
        } catch (_: Throwable) {
            emptyMap()
        }
    }
}
