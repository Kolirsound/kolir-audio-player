// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundDiagnosisTest {

    @Test
    fun namesEachCauseThatHappened() {
        val text = SoundDiagnosis.text(stalls = 2, dropouts = 1, losses = 5, headphones = "JBL")
        assertTrue(text, text.contains("интернет") && text.contains("2 раза"))
        assertTrue(text, text.contains("Телефон не успевал") && text.contains("1 раз"))
        assertTrue(text, text.contains("теряли связь") && text.contains("5 раз"))
    }

    /** Плеер отдавал звук без перерывов, а в наушниках заикается: значит, дело в самой связи. */
    @Test
    fun cleanLogWithHeadphonesPointsAtTheLink() {
        val text = SoundDiagnosis.text(0, 0, 0, "JBL")
        assertTrue(text, text.contains("JBL") && text.contains("без перерывов"))
        assertTrue(text, text.contains("кодек"))
    }

    @Test
    fun nothingToSayWithoutHeadphones() {
        assertEquals("", SoundDiagnosis.text(0, 0, 0, null))
        assertFalse(SoundDiagnosis.text(1, 0, 0, null).contains("кодек"))
    }

    @Test
    fun countsReadNaturally() {
        assertEquals("1 раз", SoundDiagnosis.times(1))
        assertEquals("3 раза", SoundDiagnosis.times(3))
        assertEquals("11 раз", SoundDiagnosis.times(11))
        assertEquals("22 раза", SoundDiagnosis.times(22))
        assertEquals("25 раз", SoundDiagnosis.times(25))
    }
}
