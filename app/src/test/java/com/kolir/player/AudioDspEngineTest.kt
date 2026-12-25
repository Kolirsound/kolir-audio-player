// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Выбор профиля, источник и имя пресета, которые видны на панели. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AudioDspEngineTest {

    private fun engine() = AudioDspEngine(RuntimeEnvironment.getApplication())
    private fun preset(name: String) = ProEqSettings.PRESETS.first { it.first == name }.second

    @Test
    fun manualChangeIsShownAsManual() {
        val e = engine()
        e.setActiveDevice("speaker")
        assertEquals(EqSource.DEFAULT, e.eqSource)
        e.applyPreset("DEEP BASS")
        assertEquals(EqSource.MANUAL, e.eqSource)
    }

    @Test
    fun profileSwitchShowsThePresetOfTheNewDevice() {
        val e = engine()
        e.setActiveDevice("bt:A")
        e.applyPreset("DEEP BASS")
        assertTrue(e.saveAsDeviceProfile())
        assertEquals("DEEP BASS", e.activePresetName)
        e.setActiveDevice("speaker")
        assertEquals("CLUB 128", e.activePresetName)
        assertTrue(e.settings.sameCurveAs(preset("CLUB 128")))
        e.setActiveDevice("bt:A")
        assertEquals("DEEP BASS", e.activePresetName)
        assertEquals(EqSource.DEVICE_PROFILE, e.eqSource)
    }

    @Test
    fun ownCurveInProfileIsShownAsCustom() {
        val e = engine()
        e.setActiveDevice("bt:A")
        e.updateBand(3, e.settings.bands[3].copy(gainDb = 7f))
        e.saveAsDeviceProfile()
        e.setActiveDevice("speaker")
        e.setActiveDevice("bt:A")
        assertEquals(AudioDspEngine.CUSTOM, e.activePresetName)
    }

    /** Обновление со старой версии: звук не меняется ни при включении автопрофиля, ни на другом устройстве. */
    @Test
    fun enablingAutoProfilesAfterUpdateKeepsTheSound() {
        RuntimeEnvironment.getApplication().getSharedPreferences("kolir_pro_eq_prefs", Context.MODE_PRIVATE)
            .edit().putString("settings", preset("NIGHT DRIVE").toJson()).commit()
        val e = engine()
        e.setActiveDevice("speaker")
        assertEquals(EqSource.MANUAL, e.eqSource)
        assertTrue(e.enableAutoProfiles())
        assertFalse(e.manualOverride)
        e.setActiveDevice("bt:A")
        assertEquals("NIGHT DRIVE", e.activePresetName)
        assertEquals("NIGHT DRIVE", engine().also { it.setActiveDevice("bt:B") }.activePresetName)
    }

    @Test
    fun enablingAutoProfilesReturnsAnExistingProfile() {
        val e = engine()
        e.setActiveDevice("bt:A")
        e.applyPreset("DEEP BASS")
        e.saveAsDeviceProfile()
        e.applyPreset("FLAT")
        assertTrue(e.enableAutoProfiles())
        assertEquals("DEEP BASS", e.activePresetName)
    }

    @Test
    fun autoProfilesNeedAKnownDevice() {
        assertFalse(engine().enableAutoProfiles())
    }
}
