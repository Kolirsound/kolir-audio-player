// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

/**
 * Сколько готового звука держать впереди. Если телефон занят и не успел подать новый кусок,
 * звук не прерывается, пока не кончился запас. Чистая логика, без Android.
 *
 * Bluetooth получает больше: он забирает звук крупными порциями. Каждый настоящий обрыв
 * добавляет ступень, поэтому слабый телефон сам приходит к запасу, с которым играет ровно.
 */
class SoundReserve(level: Int = 0) {

    enum class Dropout { IGNORED, COUNTED, GREW }

    companion object {
        private val STEPS_MS = intArrayOf(500, 1_000, 1_500, 2_000)
        const val MAX_MS = 2_000
        /** Тишина сразу после старта, перемотки или смены выхода — не обрыв. */
        const val SETTLE_MS = 2_000L
        /** Одна заминка телефона даёт несколько провалов подряд: считаем их за один. */
        private const val SAME_STALL_MS = 3_000L
    }

    @Volatile
    var level: Int = level.coerceIn(0, STEPS_MS.lastIndex)
        private set

    @Volatile
    var bluetooth = false

    private var quietUntilMs = Long.MIN_VALUE

    /** [quick] — пока крутят эквалайзер: правка слышна только после уже готового звука. */
    fun targetMs(quick: Boolean = false): Int = when {
        quick -> STEPS_MS.first()
        else -> STEPS_MS[(level + if (bluetooth) 1 else 0).coerceAtMost(STEPS_MS.lastIndex)]
    }

    /** Звук законно прервался: старт, перемотка, другой трек, другой выход, ожидание сети. */
    fun disturbed(nowMs: Long) {
        quietUntilMs = maxOf(quietUntilMs, nowMs + SETTLE_MS)
    }

    fun dropout(nowMs: Long): Dropout {
        if (nowMs <= quietUntilMs) return Dropout.IGNORED
        quietUntilMs = nowMs + SAME_STALL_MS
        if (targetMs() == MAX_MS) return Dropout.COUNTED
        level++
        return Dropout.GREW
    }
}
