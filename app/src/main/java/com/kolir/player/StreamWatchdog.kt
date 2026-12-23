// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

/**
 * Сторож онлайн-потока: замечает, что звук встал, раньше сетевого таймаута.
 * Раз в секунду получает снимок плеера; признак жизни — любое изменение позиции или буфера.
 * У HLS позиции считаются от начала окна и могут уменьшаться, поэтому важен сам факт изменения.
 * Без Android: проверяется юнит-тестами.
 */
class StreamWatchdog {

    enum class Verdict { OK, NO_DATA, FROZEN, NETWORK_CHANGED }

    data class Sample(
        val nowMs: Long,
        /** Поток должен играть, и переподключение ещё не запланировано. */
        val watching: Boolean,
        val buffering: Boolean,
        val playing: Boolean,
        val positionMs: Long,
        val bufferedMs: Long,
        /** HLS: данные приходят порциями, паузы между ними длиннее. */
        val segmented: Boolean
    )

    private var everPlayed = false
    private var lastBufferedMs: Long? = null
    private var noDataSince: Long? = null
    private var frozenPositionMs = 0L
    private var frozenSince: Long? = null
    private var networkChangedAt: Long? = null

    /** Начать отсчёт заново: новая станция или новое подключение. */
    fun reset() {
        everPlayed = false
        lastBufferedMs = null
        noDataSince = null
        frozenSince = null
        networkChangedAt = null
    }

    /** Телефон сменил сеть: старое соединение, скорее всего, мертво. */
    fun onNetworkChanged(nowMs: Long) {
        networkChangedAt = nowMs
    }

    fun check(s: Sample): Verdict {
        if (!s.watching) {
            noDataSince = null
            frozenSince = null
            return Verdict.OK
        }
        val gotData = lastBufferedMs != null && lastBufferedMs != s.bufferedMs
        lastBufferedMs = s.bufferedMs
        if (s.playing) everPlayed = true

        // Данные идут и после смены сети: соединение живо
        networkChangedAt?.let { if (gotData && s.nowMs - it > NETWORK_SETTLE_MS) networkChangedAt = null }

        if (s.buffering) {
            val since = noDataSince
            if (since == null || gotData) {
                noDataSince = s.nowMs
            } else {
                val silentMs = s.nowMs - since
                if (networkChangedAt != null && silentMs >= NETWORK_CHANGE_NO_DATA_MS) return Verdict.NETWORK_CHANGED
                val limit = when {
                    !everPlayed -> FIRST_START_NO_DATA_MS
                    s.segmented -> SEGMENTED_NO_DATA_MS
                    else -> NO_DATA_MS
                }
                if (silentMs >= limit) return Verdict.NO_DATA
            }
        } else {
            noDataSince = null
        }

        if (s.playing) {
            val since = frozenSince
            if (since == null || s.positionMs != frozenPositionMs) {
                frozenPositionMs = s.positionMs
                frozenSince = s.nowMs
            } else if (s.nowMs - since >= NO_DATA_MS) {
                return Verdict.FROZEN
            }
        } else {
            frozenSince = null
        }
        return Verdict.OK
    }

    private companion object {
        const val NO_DATA_MS = 12_000L
        const val SEGMENTED_NO_DATA_MS = 20_000L
        /** Первое подключение дольше таймаута соединения (15 с), чтобы не мешать медленной сети. */
        const val FIRST_START_NO_DATA_MS = 25_000L
        const val NETWORK_CHANGE_NO_DATA_MS = 2_000L
        const val NETWORK_SETTLE_MS = 5_000L
    }
}
