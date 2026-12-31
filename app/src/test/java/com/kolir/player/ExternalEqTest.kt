// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ExternalEqTest {

    private fun gainAt(plan: SystemEqPlan, hz: Float): Float =
        plan.gainsDb[plan.cutoffsHz.indexOfFirst { it >= hz }]

    @Test
    fun cutoffsGrowAndCoverTheWholeRange() {
        val c = SystemEqPlan.CUTOFFS_HZ
        assertEquals(SystemEqPlan.BANDS, c.size)
        for (i in 1 until c.size) assertTrue("полоса $i", c[i] > c[i - 1])
        assertTrue(c.last() >= 20000f)
    }

    @Test
    fun systemBandsFollowKolirCurveForEveryPreset() {
        for ((name, s) in ProEqSettings.PRESETS) {
            val plan = SystemEqPlan.from(s)
            for (hz in floatArrayOf(60f, 120f, 250f, 1000f, 2500f, 8000f, 16000f)) {
                // Полоса шириной 24 Гц и больше: на крутом срезе внизу ступенька доходит до 2 дБ
                val want = s.responseDb(hz)
                assertTrue("$name $hz Гц: ${gainAt(plan, hz)} вместо $want", abs(gainAt(plan, hz) - want) < 2f)
            }
            assertEquals(name, s.effectivePreampDb(), plan.inputGainDb, 0.01f)
        }
    }

    @Test
    fun bypassTurnsEffectOffAndAiLayerIsIgnored() {
        assertFalse(SystemEqPlan.from(ProEqSettings.flat().copy(bypass = true)).enabled)
        val plan = SystemEqPlan.from(ProEqSettings.flat().copy(autoLayerDb = List(5) { 6f }))
        assertTrue(plan.gainsDb.all { abs(it) < 0.01f })
        assertEquals(0f, plan.inputGainDb, 0.01f)
    }

    @Test
    fun sessionsOfOtherAppsAreTrackedAndOwnIsIgnored() {
        val s = ExternalSessions("com.kolir.player")
        assertFalse(s.open(11, "com.kolir.player"))
        assertFalse(s.open(0, "com.other"))
        assertFalse(s.open(-3, "com.other"))
        assertTrue(s.open(12, "com.other"))
        assertFalse(s.open(12, "com.other"))
        assertTrue(s.open(13, null))
        assertEquals(setOf(12, 13), s.targets())
        assertEquals(listOf("com.other"), s.packages())
        assertTrue(s.close(12))
        assertFalse(s.close(12))
        assertEquals(setOf(13), s.targets())
    }

    @Test
    fun allSoundUsesOnlyGlobalSessionAndYieldsToOwnPlayer() {
        val s = ExternalSessions("com.kolir.player")
        s.open(12, "com.other")
        s.allSound = true
        assertEquals(setOf(0), s.targets())
        s.ownPlaying = true
        assertTrue(s.targets().isEmpty())
        s.allSound = false
        assertEquals(setOf(12), s.targets())
    }
}
