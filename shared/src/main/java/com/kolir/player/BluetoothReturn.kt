// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

/**
 * Решает, когда продолжить музыку после обрыва Bluetooth. Android при обрыве ставит её на паузу,
 * а когда наушники возвращаются, сам не включает. Ждём те же наушники и недолго:
 * спустя час музыка не должна заиграть сама. Чистая логика, без Android.
 */
class BluetoothReturn {

    companion object {
        const val WAIT_MS = 5 * 60_000L
        /** После возвращения Android ещё переводит звук на наушники. */
        const val SETTLE_MS = 1_000L
        /** Система убирает пропавшие наушники из списка примерно через секунду после паузы. */
        const val STILL_HERE_MS = 3_000L
        /** Пауза может прийти чуть позже исчезновения наушников. */
        private const val JUST_LEFT_MS = 10_000L
    }

    private var current: String? = null
    private var since = 0L
    private var previous: String? = null
    private var leftAt = 0L

    /** Кого ждём; null — никого. */
    var awaited: String? = null
        private set
    private var lostAt = 0L

    val waiting: Boolean
        get() = awaited != null

    /** Куда идёт звук: имя Bluetooth-устройства или null, если это не Bluetooth. */
    fun onOutput(nowMs: Long, bluetooth: String?) {
        if (bluetooth == current) return
        current?.let {
            previous = it
            leftAt = nowMs
        }
        current = bluetooth
        since = nowMs
    }

    /** Система остановила музыку из-за пропавшего выхода. true — это были Bluetooth-наушники, ждём их. */
    fun onLost(nowMs: Long): Boolean {
        awaited = current ?: previous?.takeIf { nowMs - leftAt <= JUST_LEFT_MS }
        lostAt = nowMs
        return waiting
    }

    /** Через сколько миллисекунд продолжать. null — наушников нет или их уже не ждём. */
    fun resumeIn(nowMs: Long): Long? {
        val name = awaited ?: return null
        if (current != name) return null
        // Вернулись они после паузы или так и не пропадали из списка
        val (from, hold) = if (since > lostAt) since to SETTLE_MS else lostAt to STILL_HERE_MS
        if (from - lostAt > WAIT_MS) {
            cancel()
            return null
        }
        return (from + hold - nowMs).coerceAtLeast(0L)
    }

    fun cancel() {
        awaited = null
    }
}
