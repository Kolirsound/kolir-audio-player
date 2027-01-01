// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

/**
 * Ключ устройства вывода для профилей EQ. Чистая логика, без Android-зависимостей.
 *
 * Типы — значения AudioDeviceInfo.TYPE_* (зафиксированы здесь, чтобы тесты шли на JVM).
 * Ключ строится из названия устройства, а не из MAC-адреса: так не нужны разрешения Bluetooth,
 * и адреса не попадают в настройки. Минус: два одинаковых по названию наушника разделят профиль.
 */
object EqDeviceKey {

    const val TYPE_BUILTIN_SPEAKER = 2
    const val TYPE_BLUETOOTH_SCO = 7
    const val TYPE_BLUETOOTH_A2DP = 8
    const val TYPE_WIRED_HEADSET = 3
    const val TYPE_WIRED_HEADPHONES = 4
    const val TYPE_LINE_ANALOG = 5
    const val TYPE_LINE_DIGITAL = 6
    const val TYPE_HDMI = 9
    const val TYPE_HDMI_ARC = 10
    /** Внешний USB-ЦАП или звуковая карта. */
    const val TYPE_USB_DEVICE = 11
    const val TYPE_USB_ACCESSORY = 12
    const val TYPE_USB_HEADSET = 22
    const val TYPE_HEARING_AID = 23
    const val TYPE_BLE_HEADSET = 26
    const val TYPE_BLE_SPEAKER = 27
    const val TYPE_HDMI_EARC = 29

    const val SPEAKER_KEY = "speaker"
    private const val UNKNOWN_NAME = "unknown"

    /** Ключ для одного выхода, или null, если тип не поддерживается (Cast, телефонная линия и т.п.). */
    fun keyFor(type: Int, productName: String?): String? {
        val name = productName?.trim()?.takeIf { it.isNotEmpty() } ?: UNKNOWN_NAME
        return when (type) {
            TYPE_BUILTIN_SPEAKER -> SPEAKER_KEY
            TYPE_BLUETOOTH_A2DP, TYPE_BLUETOOTH_SCO, TYPE_HEARING_AID,
            TYPE_BLE_HEADSET, TYPE_BLE_SPEAKER -> "bt:$name"
            TYPE_WIRED_HEADSET, TYPE_WIRED_HEADPHONES -> "wired:$name"
            TYPE_USB_HEADSET, TYPE_USB_DEVICE, TYPE_USB_ACCESSORY -> "usb:$name"
            TYPE_HDMI, TYPE_HDMI_ARC, TYPE_HDMI_EARC -> "hdmi:$name"
            TYPE_LINE_ANALOG, TYPE_LINE_DIGITAL -> "line:$name"
            else -> null
        }
    }

    /** Bluetooth-выход, в который идёт музыка, а не только звонки. */
    fun isBluetoothMusic(type: Int): Boolean =
        type == TYPE_BLUETOOTH_A2DP || type == TYPE_HEARING_AID || type == TYPE_BLE_HEADSET || type == TYPE_BLE_SPEAKER

    /**
     * Выбирает активное устройство из списка выходов. Внешний выход важнее встроенного динамика:
     * если он подключён, профиль берётся от него. Если ничего не подходит, возвращает null.
     */
    fun chooseActive(outputs: List<Pair<Int, String?>>): String? {
        val keys = outputs.mapNotNull { (type, name) -> keyFor(type, name) }
        return keys.firstOrNull { it != SPEAKER_KEY } ?: keys.firstOrNull()
    }
}
