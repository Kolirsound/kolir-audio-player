// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

/** Тексты экрана «Работа в фоне»: разные оболочки Android по-своему закрывают плеер при выключенном экране. */
object BackgroundGuide {

    private const val GENERAL =
        "Нажмите «Настройки приложения», откройте «Батарея» и выберите «Без ограничений»."

    fun tip(manufacturer: String): String = when (manufacturer.trim().lowercase()) {
        "xiaomi", "redmi", "poco" ->
            "Xiaomi, Redmi, POCO: включите «Автозапуск», в «Контроль активности» выберите «Нет ограничений», " +
                "в списке недавних приложений закрепите плеер замком."
        "samsung" ->
            "Samsung: «Батарея» → «Не ограничено». Затем в настройках батареи телефона уберите KOLIR Player " +
                "из спящих приложений и приложений в глубоком сне."
        "huawei", "honor" ->
            "Huawei, Honor: «Батарея» → «Запуск приложений», выключите автоматическое управление и разрешите " +
                "автозапуск и работу в фоне."
        "oppo", "realme", "oneplus" ->
            "OPPO, realme, OnePlus: «Использование батареи» → разрешите фоновую активность и автозапуск."
        "vivo", "iqoo" ->
            "vivo: «Батарея» → разрешите высокое потребление в фоне и включите автозапуск."
        else -> GENERAL
    }

    fun status(exempt: Boolean, powerSave: Boolean): String {
        val main = if (exempt) "✓ Батарея не ограничивает плеер." else "! Система может остановить радио при выключенном экране."
        return if (powerSave) "$main\nСейчас включено энергосбережение: оно может мешать радио." else main
    }

    /** Состояние телефона для журнала эфира. */
    fun logContext(screenOn: Boolean, exempt: Boolean, powerSave: Boolean): String = listOfNotNull(
        if (screenOn) "экран вкл" else "экран выкл",
        if (exempt) "батарея: без ограничений" else "батарея: ограничена",
        if (powerSave) "энергосбережение" else null
    ).joinToString(" • ")
}
