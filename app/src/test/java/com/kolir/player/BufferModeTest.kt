// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BufferModeTest {

    @Test
    fun filesAndNormalModeKeepTheFastStart() {
        assertNull(BufferMode.S60.startMs(isStream = false, recovering = false))
        assertNull(BufferMode.NORMAL.startMs(isStream = true, recovering = false))
    }

    @Test
    fun streamStartsOnlyWithTheChosenReserve() {
        assertEquals(15_000L, BufferMode.S15.startMs(isStream = true, recovering = false))
        assertEquals(30_000L, BufferMode.S30.startMs(isStream = true, recovering = false))
        assertEquals(60_000L, BufferMode.S60.startMs(isStream = true, recovering = false))
    }

    @Test
    fun afterADropSoundReturnsWithoutWaitingForTheFullReserve() {
        assertEquals(10_000L, BufferMode.S15.startMs(isStream = true, recovering = true))
        assertEquals(10_000L, BufferMode.S60.startMs(isStream = true, recovering = true))
        assertNull(BufferMode.NORMAL.startMs(isStream = true, recovering = true))
    }

    @Test
    fun everyModeFitsBelowTheBufferLimit() {
        // Иначе плеер перестанет качать раньше, чем накопит запас, и не заиграет никогда
        BufferMode.entries.forEach { assert(it.seconds * 1000 + 10_000 <= BufferMode.MAX_BUFFER_MS) }
    }

    @Test
    fun liveOffsetOfTheStationLimitsTheReserve() {
        assertEquals(9_000_000L, BufferMode.capToLiveOffset(60_000_000L, 18_000_000L))
        assertEquals(60_000_000L, BufferMode.capToLiveOffset(60_000_000L, null))
    }

    @Test
    fun unknownStoredValueFallsBackToNormal() {
        assertEquals(BufferMode.S30, BufferMode.fromSeconds(30))
        assertEquals(BufferMode.NORMAL, BufferMode.fromSeconds(7))
    }

    @Test
    fun labelShowsTheRealReserve() {
        assertEquals("ЗАПАС ОБЫЧНЫЙ", BufferMode.NORMAL.label(null))
        assertEquals("ЗАПАС 60 с • ЕСТЬ 42 с", BufferMode.S60.label(42_900))
        assertEquals("ЗАПАС ОБЫЧНЫЙ • ЕСТЬ 0 с", BufferMode.NORMAL.label(-5))
    }
}
