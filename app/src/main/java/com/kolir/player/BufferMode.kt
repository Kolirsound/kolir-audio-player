// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

/**
 * Запас звука для онлайн-радио. Эфир приходит со скоростью воспроизведения, поэтому запас можно
 * накопить только до старта: чем он больше, тем дольше станция включается и тем длиннее обрыв,
 * который не будет слышен. На файлы не влияет.
 */
enum class BufferMode(val seconds: Int) {
    NORMAL(0), S15(15), S30(30), S60(60);

    /** Сколько накопить перед звуком; null — обычный быстрый старт. */
    fun startMs(isStream: Boolean, recovering: Boolean): Long? {
        if (!isStream || this == NORMAL) return null
        // После обрыва важнее быстро вернуть звук, чем снова ждать полный запас
        val sec = if (recovering) minOf(seconds, RECOVERY_SEC) else seconds
        return sec * 1000L
    }

    /** Подпись кнопки: режим и запас, который есть на самом деле. */
    fun label(reserveMs: Long?): String {
        val mode = if (this == NORMAL) "ЗАПАС ОБЫЧНЫЙ" else "ЗАПАС $seconds с"
        return if (reserveMs == null) mode else "$mode • ЕСТЬ ${reserveMs.coerceAtLeast(0) / 1000} с"
    }

    companion object {
        /** Предел буфера: с запасом больше самого длинного режима. */
        const val MAX_BUFFER_MS = 75_000
        private const val RECOVERY_SEC = 10

        fun fromSeconds(sec: Int): BufferMode = entries.firstOrNull { it.seconds == sec } ?: NORMAL

        /** HLS-станция отдаёт только своё окно: ждать больше половины отставания от эфира нельзя. */
        fun capToLiveOffset(requiredUs: Long, liveOffsetUs: Long?): Long =
            if (liveOffsetUs == null) requiredUs else minOf(requiredUs, liveOffsetUs / 2)
    }
}
