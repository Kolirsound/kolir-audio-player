// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import com.kolir.player.StreamWatchdog.Sample
import com.kolir.player.StreamWatchdog.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

class StreamWatchdogTest {

    private fun playing(t: Long, pos: Long, buf: Long) =
        Sample(t, watching = true, buffering = false, playing = true, positionMs = pos, bufferedMs = buf, segmented = false)

    private fun buffering(t: Long, buf: Long, segmented: Boolean = false) =
        Sample(t, watching = true, buffering = true, playing = false, positionMs = 1_000, bufferedMs = buf, segmented = segmented)

    /** Первая секунда, на которой сторож сработал, либо null. */
    private fun firstAlarm(w: StreamWatchdog, seconds: IntRange, sample: (Long) -> Sample): Pair<Int, Verdict>? {
        for (s in seconds) {
            val v = w.check(sample(s * 1000L))
            if (v != Verdict.OK) return s to v
        }
        return null
    }

    @Test
    fun healthyPlaybackNeverAlarms() {
        val w = StreamWatchdog()
        assertEquals(null, firstAlarm(w, 0..600) { playing(it, it, it + 20_000) })
    }

    @Test
    fun bufferingWithoutDataAlarmsAfterTwelveSeconds() {
        val w = StreamWatchdog()
        w.check(playing(0, 1_000, 5_000))
        assertEquals(13 to Verdict.NO_DATA, firstAlarm(w, 1..60) { buffering(it, 5_000) })
    }

    @Test
    fun slowButGrowingBufferIsNotAnAlarm() {
        // Запас 60 с копится минуту: сторож не должен принять это за зависание
        val w = StreamWatchdog()
        w.check(playing(0, 1_000, 5_000))
        assertEquals(null, firstAlarm(w, 1..60) { buffering(it, 5_000 + it) })
    }

    @Test
    fun firstConnectionGetsMoreTime() {
        val w = StreamWatchdog()
        assertEquals(25 to Verdict.NO_DATA, firstAlarm(w, 0..60) { buffering(it, 0) })
    }

    @Test
    fun segmentedStreamsWaitLongerBetweenPortions() {
        val w = StreamWatchdog()
        w.check(playing(0, 1_000, 5_000).copy(segmented = true))
        assertEquals(21 to Verdict.NO_DATA, firstAlarm(w, 1..60) { buffering(it, 5_000, segmented = true) })
    }

    @Test
    fun frozenPositionWhilePlayingAlarms() {
        val w = StreamWatchdog()
        assertEquals(12 to Verdict.FROZEN, firstAlarm(w, 0..60) { playing(it, 7_000, 30_000 + it) })
    }

    @Test
    fun networkChangeReconnectsAsSoonAsBufferRunsDry() {
        val w = StreamWatchdog()
        w.check(playing(0, 0, 10_000))
        w.onNetworkChanged(500)
        // Пока играет запас, не трогаем: звук ещё идёт
        assertEquals(null, firstAlarm(w, 1..9) { playing(it, it, 10_000) })
        assertEquals(12 to Verdict.NETWORK_CHANGED, firstAlarm(w, 10..60) { buffering(it, 10_000) })
    }

    @Test
    fun networkChangeIsForgottenWhenDataKeepsFlowing() {
        val w = StreamWatchdog()
        w.check(playing(0, 0, 10_000))
        w.onNetworkChanged(500)
        assertEquals(null, firstAlarm(w, 1..10) { playing(it, it, 10_000 + it) })
        // Обрыв намного позже смены сети ждёт обычные 12 секунд
        assertEquals(23 to Verdict.NO_DATA, firstAlarm(w, 11..60) { buffering(it, 21_000) })
    }

    @Test
    fun pauseStopsTheClock() {
        val w = StreamWatchdog()
        w.check(playing(0, 1_000, 5_000))
        w.check(buffering(1_000, 5_000))
        w.check(buffering(5_000, 5_000).copy(watching = false))
        assertEquals(Verdict.OK, w.check(buffering(60_000, 5_000)))
    }

    @Test
    fun resetStartsANewCountdown() {
        val w = StreamWatchdog()
        w.check(playing(0, 1_000, 5_000))
        w.check(buffering(1_000, 5_000))
        w.reset()
        assertEquals(Verdict.OK, w.check(buffering(14_000, 5_000)))
    }
}
