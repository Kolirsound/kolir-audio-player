// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import com.kolir.player.SoundReserve.Dropout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundReserveTest {

    @Test
    fun bluetoothGetsABiggerReserveThanSpeaker() {
        val r = SoundReserve()
        assertEquals(500, r.targetMs())
        r.bluetooth = true
        assertEquals(1_000, r.targetMs())
        r.bluetooth = false
        assertEquals(500, r.targetMs())
    }

    @Test
    fun growsWhenThePhoneDoesNotKeepUpAndStopsAtTheTop() {
        val r = SoundReserve().apply { bluetooth = true }
        assertEquals(Dropout.GREW, r.dropout(10_000))
        assertEquals(1_500, r.targetMs())
        assertEquals(Dropout.GREW, r.dropout(20_000))
        assertEquals(SoundReserve.MAX_MS, r.targetMs())
        assertEquals("расти дальше некуда, но обрыв был", Dropout.COUNTED, r.dropout(30_000))
        assertEquals(SoundReserve.MAX_MS, r.targetMs())
    }

    /** Одна заминка телефона даёт несколько провалов подряд: это один обрыв и один шаг запаса. */
    @Test
    fun oneStallIsOneDropout() {
        val r = SoundReserve()
        assertEquals(Dropout.GREW, r.dropout(10_000))
        assertEquals(Dropout.IGNORED, r.dropout(10_400))
        assertEquals(Dropout.IGNORED, r.dropout(11_500))
        assertEquals(1_000, r.targetMs())
    }

    /** Тишина после старта, перемотки, смены выхода или нехватки интернета — не вина телефона. */
    @Test
    fun gapsAfterSeekOrBufferingDoNotCount() {
        val r = SoundReserve()
        r.disturbed(10_000)
        assertEquals(Dropout.IGNORED, r.dropout(10_900))
        assertEquals(500, r.targetMs())
        assertEquals(Dropout.GREW, r.dropout(10_000 + SoundReserve.SETTLE_MS + 1))
    }

    /** Пока крутят эквалайзер, запас короткий: иначе правку слышно с опозданием на пару секунд. */
    @Test
    fun equalizerStaysQuickWhileItIsTouched() {
        val r = SoundReserve(level = 3).apply { bluetooth = true }
        assertEquals(SoundReserve.MAX_MS, r.targetMs())
        assertEquals(500, r.targetMs(quick = true))
    }

    @Test
    fun rememberedLevelIsRestoredSafely() {
        assertEquals(1_500, SoundReserve(level = 2).targetMs())
        assertEquals(500, SoundReserve(level = -4).targetMs())
        assertTrue(SoundReserve(level = 99).targetMs() == SoundReserve.MAX_MS)
    }
}
