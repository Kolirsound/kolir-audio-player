// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EqDeviceKeyTest {

    @Test
    fun wiredAndBluetoothGetPrefixedKeysFromName() {
        assertEquals("wired:Sennheiser HD 600", EqDeviceKey.keyFor(EqDeviceKey.TYPE_WIRED_HEADPHONES, " Sennheiser HD 600 "))
        assertEquals("wired:Headset", EqDeviceKey.keyFor(EqDeviceKey.TYPE_WIRED_HEADSET, "Headset"))
        assertEquals("bt:AirPods", EqDeviceKey.keyFor(EqDeviceKey.TYPE_BLUETOOTH_A2DP, "AirPods"))
        assertEquals("bt:AirPods", EqDeviceKey.keyFor(EqDeviceKey.TYPE_BLUETOOTH_SCO, "AirPods"))
        assertEquals("usb:DAC", EqDeviceKey.keyFor(EqDeviceKey.TYPE_USB_HEADSET, "DAC"))
    }

    @Test
    fun speakerHasFixedKeyAndUnknownTypesAreIgnored() {
        assertEquals(EqDeviceKey.SPEAKER_KEY, EqDeviceKey.keyFor(EqDeviceKey.TYPE_BUILTIN_SPEAKER, "Phone"))
        assertNull(EqDeviceKey.keyFor(99, "HDMI"))
    }

    @Test
    fun blankOrMissingNameBecomesUnknown() {
        assertEquals("bt:unknown", EqDeviceKey.keyFor(EqDeviceKey.TYPE_BLUETOOTH_A2DP, null))
        assertEquals("wired:unknown", EqDeviceKey.keyFor(EqDeviceKey.TYPE_WIRED_HEADSET, "   "))
    }

    @Test
    fun headphonesWinOverSpeaker() {
        val outputs = listOf(
            EqDeviceKey.TYPE_BUILTIN_SPEAKER to "Phone",
            EqDeviceKey.TYPE_BLUETOOTH_A2DP to "AirPods"
        )
        assertEquals("bt:AirPods", EqDeviceKey.chooseActive(outputs))
    }

    @Test
    fun speakerUsedWhenNoHeadphones() {
        assertEquals(
            EqDeviceKey.SPEAKER_KEY,
            EqDeviceKey.chooseActive(listOf(EqDeviceKey.TYPE_BUILTIN_SPEAKER to "Phone", 99 to "HDMI"))
        )
    }

    @Test
    fun nullWhenNothingSupported() {
        assertNull(EqDeviceKey.chooseActive(emptyList()))
        assertNull(EqDeviceKey.chooseActive(listOf(99 to "HDMI")))
    }

    @Test
    fun firstHeadphonesWins() {
        val outputs = listOf(
            EqDeviceKey.TYPE_WIRED_HEADPHONES to "Wired",
            EqDeviceKey.TYPE_BLUETOOTH_A2DP to "AirPods"
        )
        assertEquals("wired:Wired", EqDeviceKey.chooseActive(outputs))
    }

    @Test
    fun externalDacHdmiAndBleSpeakerGetTheirOwnProfile() {
        assertEquals("usb:FiiO K3", EqDeviceKey.chooseActive(listOf(2 to "Phone", 11 to "FiiO K3")))
        assertEquals("hdmi:TV", EqDeviceKey.chooseActive(listOf(2 to "Phone", 9 to "TV")))
        assertEquals("bt:JBL", EqDeviceKey.chooseActive(listOf(2 to "Phone", 27 to "JBL")))
    }
}
