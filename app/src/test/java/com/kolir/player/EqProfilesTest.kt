// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EqProfilesTest {

    private val default = ProEqSettings.flat()
    private val club = ProEqSettings.PRESETS.first { it.first == "CLUB 128" }.second
    private val bass = ProEqSettings.PRESETS.first { it.first == "DEEP BASS" }.second

    @Test
    fun manualOverrideWinsOverDeviceProfile() {
        val r = EqProfileResolver(mapOf("bt:AAA" to club), default)
            .resolve("bt:AAA", manualOverride = bass)
        assertEquals(EqSource.MANUAL, r.source)
        assertNull(r.profileKey)
        assertEquals(bass.sanitized(), r.settings)
    }

    @Test
    fun deviceProfileUsedWhenNoManualOverride() {
        val r = EqProfileResolver(mapOf("bt:AAA" to club), default)
            .resolve("bt:AAA", manualOverride = null)
        assertEquals(EqSource.DEVICE_PROFILE, r.source)
        assertEquals("bt:AAA", r.profileKey)
        assertEquals(club.sanitized(), r.settings)
    }

    @Test
    fun defaultUsedForUnknownOrMissingDevice() {
        val resolver = EqProfileResolver(mapOf("bt:AAA" to club), default)
        val unknown = resolver.resolve("wired:BBB", manualOverride = null)
        assertEquals(EqSource.DEFAULT, unknown.source)
        assertEquals(default.sanitized(), unknown.settings)
        val none = resolver.resolve(null, manualOverride = null)
        assertEquals(EqSource.DEFAULT, none.source)
        assertNull(none.profileKey)
    }

    @Test
    fun withDeviceProfileReturnsNewResolverAndKeepsOriginal() {
        val base = EqProfileResolver(emptyMap(), default)
        val changed = base.withDeviceProfile("bt:CCC", club)
        assertEquals(EqSource.DEFAULT, base.resolve("bt:CCC", null).source)
        assertEquals(EqSource.DEVICE_PROFILE, changed.resolve("bt:CCC", null).source)
    }

    @Test
    fun withoutDeviceProfileRemovesOnlyThatProfile() {
        val resolver = EqProfileResolver(mapOf("a" to club, "b" to bass), default)
            .withoutDeviceProfile("a")
        assertEquals(EqSource.DEFAULT, resolver.resolve("a", null).source)
        assertEquals(EqSource.DEVICE_PROFILE, resolver.resolve("b", null).source)
    }

    @Test
    fun manualOverrideIsNotStoredAsDeviceProfile() {
        val r = EqProfileResolver(emptyMap(), default).resolve("bt:DDD", manualOverride = club)
        assertEquals(EqSource.MANUAL, r.source)
        val afterClear = EqProfileResolver(emptyMap(), default).resolve("bt:DDD", manualOverride = null)
        assertEquals(EqSource.DEFAULT, afterClear.source)
    }

    @Test
    fun codecRoundTripKeepsProfiles() {
        val profiles = linkedMapOf("bt:AAA" to club, "wired:BBB" to bass)
        val decoded = EqProfileCodec.decode(EqProfileCodec.encode(profiles))
        // JSON не гарантирует порядок ключей, поэтому сравниваем без порядка
        assertEquals(profiles.keys, decoded.keys)
        assertEquals(club.sanitized(), decoded["bt:AAA"])
        assertEquals(bass.sanitized(), decoded["wired:BBB"])
    }

    @Test
    fun codecSkipsBrokenEntriesAndHandlesGarbage() {
        val raw = """{"good":${club.toJson()},"broken":{"bands":"нет"}}"""
        val decoded = EqProfileCodec.decode(raw)
        assertEquals(setOf("good"), decoded.keys)
        assertTrue(EqProfileCodec.decode("не json").isEmpty())
        assertTrue(EqProfileCodec.decode(null).isEmpty())
        assertTrue(EqProfileCodec.decode("   ").isEmpty())
    }
}
