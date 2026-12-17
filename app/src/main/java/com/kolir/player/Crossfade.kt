// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Математика кроссфейда, без Android, чтобы проверять её юнит-тестами.
 *
 * Схема: когда до конца трека остаётся [durationSec] секунд, «хвост» уходящего трека
 * доигрывает второй плеер, а основной уже переходит к следующему треку. Громкости меняются
 * по равномощной кривой (sin/cos): суммарная громкость в середине перехода не проседает.
 */
object Crossfade {
    const val MAX_SEC = 12
    const val DEFAULT_SEC = 0

    /** Сколько мс до точки перехода заранее готовим второй плеер (открыть файл, перемотать). */
    const val ARM_AHEAD_MS = 4_000L

    /** Трек должен быть заметно длиннее двух переходов, иначе короткие треки «съедаются». */
    const val MIN_EXTRA_MS = 5_000L

    fun clampSec(sec: Int): Int = sec.coerceIn(0, MAX_SEC)

    /** Громкость входящего трека в доле перехода p ∈ [0, 1]. */
    fun fadeIn(p: Float): Float {
        val x = p.coerceIn(0f, 1f)
        return sin(x * PI / 2).toFloat()
    }

    /** Громкость уходящего трека в доле перехода p ∈ [0, 1]. */
    fun fadeOut(p: Float): Float {
        val x = p.coerceIn(0f, 1f)
        return cos(x * PI / 2).toFloat()
    }

    /** Доля пройденного перехода. */
    fun progress(elapsedMs: Long, durationMs: Long): Float =
        if (durationMs <= 0) 1f else (elapsedMs.toFloat() / durationMs).coerceIn(0f, 1f)

    /**
     * Можно ли сделать кроссфейд с этого трека на следующий.
     * Потоки не сводятся: у них нет конца. Повтор одного трека тоже не сводится.
     */
    fun eligible(
        crossfadeMs: Long,
        trackDurationMs: Long,
        currentIsStream: Boolean,
        nextIsStream: Boolean,
        hasNext: Boolean,
        repeatOne: Boolean
    ): Boolean {
        if (crossfadeMs <= 0 || !hasNext || repeatOne) return false
        if (currentIsStream || nextIsStream) return false
        return trackDurationMs >= crossfadeMs * 2 + MIN_EXTRA_MS
    }

    /** Позиция уходящего трека, с которой начинается переход. */
    fun startAtMs(trackDurationMs: Long, crossfadeMs: Long): Long =
        (trackDurationMs - crossfadeMs).coerceAtLeast(0L)

    /** Пора ли заранее готовить второй плеер. */
    fun shouldArm(positionMs: Long, trackDurationMs: Long, crossfadeMs: Long): Boolean =
        positionMs >= startAtMs(trackDurationMs, crossfadeMs) - ARM_AHEAD_MS

    /** Пора ли начинать переход. */
    fun shouldStart(positionMs: Long, trackDurationMs: Long, crossfadeMs: Long): Boolean =
        positionMs >= startAtMs(trackDurationMs, crossfadeMs)

    fun label(sec: Int): String = if (sec <= 0) "КРОССФЕЙД: ВЫКЛ" else "КРОССФЕЙД: $sec с"
}
