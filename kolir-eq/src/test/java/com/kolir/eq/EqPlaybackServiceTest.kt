// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.eq

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import com.kolir.player.EqSource
import com.kolir.player.ProEqSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

/** Сервис целиком, с настоящим ExoPlayer и WAV-файлом. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EqPlaybackServiceTest {

    private lateinit var controller: ServiceController<EqPlaybackService>
    private val service get() = controller.get()
    private val app get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        controller = Robolectric.buildService(EqPlaybackService::class.java).create()
    }

    @After
    fun tearDown() {
        controller.destroy()
    }

    /** Минута тишины, 8 кГц моно 16 бит. */
    private fun wav(): Uri {
        val size = 8000 * 2 * 60
        val b = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
        b.putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(size)
        return Uri.fromFile(File(app.cacheDir, "test.wav").apply { writeBytes(b.array()) })
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done()) {
            assertTrue("не дождались: $what", System.nanoTime() < deadline)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(5)
        }
    }

    private fun play() {
        service.onBind(Intent())
        service.open(wav())
        waitFor("уведомление") { shadowOf(service).lastForegroundNotification != null }
    }

    /** Аудиофокус ExoPlayer запрашивает в своём потоке, поэтому запрос может прийти позже уведомления. */
    private fun waitForFocusRequest() = shadowOf(app.getSystemService(Context.AUDIO_SERVICE) as AudioManager).let {
        waitFor("аудиофокус") { it.lastAudioFocusRequest != null }
        it.lastAudioFocusRequest
    }

    @Test
    fun playsInForegroundAndTakesAudioFocus() {
        play()
        assertTrue(service.playRequested)
        waitForFocusRequest()
    }

    @Test
    fun pausesWhenHeadphonesAreUnplugged() {
        play()
        // Подписка на отключение наушников тоже появляется в другом потоке: повторяем событие, пока её нет
        waitFor("пауза") {
            app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            !service.playRequested
        }
    }

    /** Robolectric зовёт подписчиков прямо из теста, а Media3 ждёт свой поток: сообщаем только нашему наблюдателю. */
    private fun outputs(vararg devices: AudioDeviceInfo) {
        val audio = shadowOf(app.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        audio.setOutputDevices(devices.toList())
        ReflectionHelpers.getField<Set<AudioDeviceCallback>>(audio, "audioDeviceCallbacks")
            .filter { it.javaClass.name.startsWith("com.kolir") }
            .forEach { it.onAudioDevicesAdded(devices) }
    }

    @Test
    fun continuesWhenBluetoothComesBack() {
        val buds = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        outputs(buds)
        pausesWhenHeadphonesAreUnplugged()
        outputs()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        assertFalse(service.playRequested)
        outputs(buds)
        waitFor("продолжение") { service.playRequested }
    }

    @Test
    fun pausesWhenAnotherAppTakesTheSound() {
        play()
        waitForFocusRequest().listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        waitFor("пауза") { !service.playRequested }
    }

    @Test
    fun lastFileComesBackPausedAfterRestart() {
        play()
        controller.destroy()
        controller = Robolectric.buildService(EqPlaybackService::class.java).create()
        assertEquals("test.wav", service.fileName)
        assertFalse(service.playRequested)
        service.togglePlay()
        waitFor("игра") { service.playRequested }
    }

    @Test
    fun presetBecomesDeviceProfile() {
        val bass = ProEqSettings.PRESETS.first { it.first == "DEEP BASS" }.second
        assertEquals(EqSource.DEFAULT, service.resolution.source)
        service.choosePreset(bass)
        assertEquals(EqSource.MANUAL, service.resolution.source)
        if (service.deviceKey == null) {
            assertFalse(service.saveForDevice())
        } else {
            assertTrue(service.saveForDevice())
            assertEquals(EqSource.DEVICE_PROFILE, service.resolution.source)
        }
    }
}
