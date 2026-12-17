// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrossfadeTest {

    @Test
    fun equalPowerCurvesKeepLoudness() {
        for (i in 0..20) {
            val p = i / 20f
            val a = Crossfade.fadeIn(p)
            val b = Crossfade.fadeOut(p)
            assertEquals(1f, a * a + b * b, 1e-4f)
        }
        assertEquals(0f, Crossfade.fadeIn(0f), 1e-6f)
        assertEquals(1f, Crossfade.fadeIn(1f), 1e-6f)
        assertEquals(1f, Crossfade.fadeOut(0f), 1e-6f)
        assertEquals(0f, Crossfade.fadeOut(1f), 1e-6f)
        assertEquals(1f, Crossfade.fadeIn(2f), 1e-6f)
        assertEquals(0f, Crossfade.fadeIn(-1f), 1e-6f)
    }

    @Test
    fun progressIsClamped() {
        assertEquals(0.5f, Crossfade.progress(3000, 6000), 1e-6f)
        assertEquals(1f, Crossfade.progress(9000, 6000), 1e-6f)
        assertEquals(1f, Crossfade.progress(10, 0), 1e-6f)
    }

    @Test
    fun eligibility() {
        assertTrue(Crossfade.eligible(6000, 200_000, false, false, true, false))
        assertFalse(Crossfade.eligible(0, 200_000, false, false, true, false))
        assertFalse(Crossfade.eligible(6000, 200_000, true, false, true, false))
        assertFalse(Crossfade.eligible(6000, 200_000, false, true, true, false))
        assertFalse(Crossfade.eligible(6000, 200_000, false, false, false, false))
        assertFalse(Crossfade.eligible(6000, 200_000, false, false, true, true))
        // Короткий трек: 2 × 6 с + 5 с = 17 с минимум
        assertFalse(Crossfade.eligible(6000, 16_999, false, false, true, false))
        assertTrue(Crossfade.eligible(6000, 17_000, false, false, true, false))
    }

    @Test
    fun timing() {
        assertEquals(194_000L, Crossfade.startAtMs(200_000, 6000))
        assertFalse(Crossfade.shouldArm(189_999, 200_000, 6000))
        assertTrue(Crossfade.shouldArm(190_000, 200_000, 6000))
        assertFalse(Crossfade.shouldStart(193_999, 200_000, 6000))
        assertTrue(Crossfade.shouldStart(194_000, 200_000, 6000))
    }

    @Test
    fun clampAndLabel() {
        assertEquals(0, Crossfade.clampSec(-3))
        assertEquals(12, Crossfade.clampSec(40))
        assertEquals("КРОССФЕЙД: ВЫКЛ", Crossfade.label(0))
        assertEquals("КРОССФЕЙД: 6 с", Crossfade.label(6))
    }
}
