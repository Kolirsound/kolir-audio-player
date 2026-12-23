// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundGuideTest {

    @Test
    fun brandsShareTheirShellInstructions() {
        assertTrue(BackgroundGuide.tip("Xiaomi").contains("Автозапуск"))
        assertEquals(BackgroundGuide.tip("Xiaomi"), BackgroundGuide.tip("POCO"))
        assertEquals(BackgroundGuide.tip("HUAWEI"), BackgroundGuide.tip("honor"))
        assertTrue(BackgroundGuide.tip("samsung").contains("спящ"))
    }

    @Test
    fun unknownBrandGetsTheGeneralTip() {
        assertEquals(BackgroundGuide.tip(""), BackgroundGuide.tip("Google"))
        assertTrue(BackgroundGuide.tip("Google").contains("Без ограничений"))
    }

    @Test
    fun statusSaysWhetherActionIsNeeded() {
        assertTrue(BackgroundGuide.status(exempt = true, powerSave = false).startsWith("✓"))
        assertTrue(BackgroundGuide.status(exempt = false, powerSave = false).startsWith("!"))
        assertTrue(BackgroundGuide.status(exempt = true, powerSave = true).contains("энергосбережение"))
    }

    @Test
    fun logContextIsShort() {
        assertEquals("экран выкл • батарея: ограничена", BackgroundGuide.logContext(screenOn = false, exempt = false, powerSave = false))
        assertEquals("экран вкл • батарея: без ограничений • энергосбережение", BackgroundGuide.logContext(screenOn = true, exempt = true, powerSave = true))
    }
}
