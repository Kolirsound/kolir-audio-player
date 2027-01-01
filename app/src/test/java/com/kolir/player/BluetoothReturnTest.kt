// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothReturnTest {

    private val buds = "JBL Tune"
    private val settle = BluetoothReturn.SETTLE_MS

    private fun connected() = BluetoothReturn().apply { onOutput(0, buds) }

    /** Ждём секунду после возвращения: за это время Android переводит звук на наушники. */
    @Test
    fun musicContinuesShortlyAfterTheSameHeadphonesComeBack() {
        val r = connected()
        assertTrue(r.onLost(1_000))
        r.onOutput(2_000, null)
        assertNull(r.resumeIn(5_000))
        r.onOutput(14_000, buds)
        assertEquals(settle, r.resumeIn(14_000))
        assertEquals(0L, r.resumeIn(14_000 + settle))
    }

    /** Android ставит музыку на паузу раньше, чем убирает наушники из списка: это ещё не возвращение. */
    @Test
    fun headphonesStillListedRightAfterThePauseAreNotAReturn() {
        val r = connected()
        r.onLost(1_000)
        assertTrue(r.resumeIn(2_000)!! > 0)
        r.onOutput(2_100, null)
        assertNull(r.resumeIn(10_000))
        r.onOutput(20_000, buds)
        assertEquals(0L, r.resumeIn(20_000 + settle))
    }

    /** Связь мигнула: музыка встала, а из списка наушники так и не пропали. */
    @Test
    fun shortFlapIsEnoughToContinue() {
        val r = connected()
        r.onLost(1_000)
        assertEquals(0L, r.resumeIn(1_000 + BluetoothReturn.STILL_HERE_MS))
    }

    /** Связь скачет: отсчёт начинается заново от последнего возвращения. */
    @Test
    fun unstableLinkRestartsTheCountdown() {
        val r = connected()
        r.onLost(1_000)
        r.onOutput(2_000, null)
        r.onOutput(5_000, buds)
        r.onOutput(5_400, null)
        assertNull(r.resumeIn(6_500))
        r.onOutput(7_000, buds)
        assertEquals(settle, r.resumeIn(7_000))
    }

    @Test
    fun pauseMayArriveAfterTheHeadphonesAreGone() {
        val r = connected()
        r.onOutput(1_000, null)
        assertTrue(r.onLost(1_400))
        r.onOutput(9_000, buds)
        assertEquals(0L, r.resumeIn(9_000 + settle))
    }

    /** Выдернули провод: сама музыка потом не включается, даже если позже подключили Bluetooth. */
    @Test
    fun unpluggedWireIsNotWaitedFor() {
        val r = BluetoothReturn()
        assertFalse(r.onLost(1_000))
        r.onOutput(5_000, buds)
        assertNull(r.resumeIn(20_000))

        val longAgo = connected().apply { onOutput(1_000, null) }
        assertFalse(longAgo.onLost(60_000))
        longAgo.onOutput(70_000, buds)
        assertNull(longAgo.resumeIn(90_000))
    }

    @Test
    fun otherHeadphonesDoNotStartTheMusic() {
        val r = connected()
        r.onLost(1_000)
        r.onOutput(2_000, "Колонка")
        assertNull(r.resumeIn(9_000))
        r.onOutput(12_000, buds)
        assertEquals("свои вернулись", 0L, r.resumeIn(12_000 + settle))
    }

    @Test
    fun waitingEndsAfterFiveMinutes() {
        val r = connected()
        r.onLost(1_000)
        r.onOutput(2_000, null)
        val late = 1_000 + BluetoothReturn.WAIT_MS + 1
        r.onOutput(late, buds)
        assertNull(r.resumeIn(late + settle))
        assertFalse(r.waiting)
    }

    @Test
    fun anythingTheUserDoesCancelsWaiting() {
        val r = connected()
        r.onLost(1_000)
        r.onOutput(2_000, null)
        r.cancel()
        r.onOutput(9_000, buds)
        assertNull(r.resumeIn(20_000))
    }
}
