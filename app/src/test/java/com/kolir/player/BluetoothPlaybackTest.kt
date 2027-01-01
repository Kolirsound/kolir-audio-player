// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Looper
import android.view.KeyEvent
import androidx.media3.exoplayer.ExoPlayer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

/** Плеер целиком и Bluetooth-наушники: обрыв связи, возвращение, кнопка на наушниках, нехватка звука. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BluetoothPlaybackTest {

    private lateinit var controller: ServiceController<PlaybackService>
    private val service get() = controller.get()
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val audio get() = shadowOf(app.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
    private val buds = headphones("JBL Tune")

    @Before
    fun setUp() {
        audio.setOutputDevices(listOf(buds))
        controller = Robolectric.buildService(PlaybackService::class.java).create()
    }

    @After
    fun tearDown() {
        controller.destroy()
    }

    private fun headphones(name: String): AudioDeviceInfo {
        val device = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()
        ReflectionHelpers.setField(ReflectionHelpers.getField<Any>(device, "mPort"), "mName", name)
        return device
    }

    /** Robolectric зовёт подписчиков прямо из теста, а Media3 ждёт свой поток: сообщаем только нашему наблюдателю. */
    private fun outputs(vararg devices: AudioDeviceInfo) {
        audio.setOutputDevices(devices.toList())
        ReflectionHelpers.getField<Set<AudioDeviceCallback>>(audio, "audioDeviceCallbacks")
            .filter { it.javaClass.name.startsWith("com.kolir") }
            .forEach { it.onAudioDevicesAdded(devices) }
    }

    /** Минута тишины, 8 кГц моно 16 бит. */
    private fun file(): MediaItem {
        val size = 8000 * 2 * 60
        val b = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray())
        b.putInt(16).putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(size)
        val uri = Uri.fromFile(File(app.cacheDir, "test.wav").apply { writeBytes(b.array()) })
        return MediaItem(7, "Тест", "KOLIR", uri.toString(), 60_000, isStream = false)
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done()) {
            assertTrue("не дождались: $what\n${service.playbackLogText()}", System.nanoTime() < deadline)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(5)
        }
    }

    private fun pass(time: Duration) = shadowOf(Looper.getMainLooper()).idleFor(time)

    private fun play() {
        service.playSingle(file())
        waitFor("музыка") { service.isPlaying() }
    }

    /** Связь пропала: система просит замолчать и убирает наушники из списка. */
    private fun loseConnection() {
        // Подписка ExoPlayer появляется в другом потоке: повторяем событие, пока её нет
        waitFor("пауза") {
            app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            !service.isPlaying()
        }
        outputs()
        pass(Duration.ofSeconds(12))
        assertFalse(service.isPlaying())
    }

    private fun reconnect() = outputs(buds)

    @Test
    fun musicContinuesWhenHeadphonesComeBack() {
        play()
        loseConnection()
        reconnect()
        waitFor("продолжение") { service.isPlaying() }
        assertTrue(service.playbackLogText(), service.playbackLogText().contains(PlaybackLog.Kind.BT_BACK.label))
    }

    @Test
    fun pausePressedWhileWaitingWins() {
        play()
        loseConnection()
        service.pause()
        reconnect()
        pass(Duration.ofSeconds(10))
        assertFalse(service.isPlaying())
        assertFalse(service.isPreparing)
    }

    @Test
    fun continuingCanBeSwitchedOffAndIsRemembered() {
        service.soundGuard.resumeEnabled = false
        play()
        loseConnection()
        reconnect()
        pass(Duration.ofSeconds(10))
        assertFalse(service.isPlaying())
        controller.destroy()
        controller = Robolectric.buildService(PlaybackService::class.java).create()
        assertFalse(service.soundGuard.resumeEnabled)
    }

    /** Пока наушников не было, включили музыку в другом приложении: не перебиваем её. */
    @Test
    fun anotherAppIsNotInterrupted() {
        play()
        loseConnection()
        audio.setIsMusicActive(true)
        reconnect()
        pass(Duration.ofSeconds(10))
        assertFalse(service.isPlaying())
    }

    /** Телефон не успел подать звук: это видно в журнале, и запас растёт. */
    @Test
    fun soundDropoutIsWrittenDownAndReserveGrows() {
        play()
        pass(Duration.ofSeconds(5))
        val before = service.soundGuard.reserveMs
        val player = ReflectionHelpers.getField<ExoPlayer>(service, "player")
        player.analyticsCollector.onAudioUnderrun(96_000, 500, 900)
        waitFor("запись в журнале") { service.playbackLogText().contains(PlaybackLog.Kind.DROPOUT.label) }
        assertTrue(service.soundGuard.reserveMs > before)
        assertTrue(service.playbackLogSummary(), service.playbackLogSummary().contains("Телефон не успевал"))
    }

    private fun press(code: Int) {
        val press = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(app.packageName)
            .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, code))
        app.sendBroadcast(press)
        pass(Duration.ofMillis(50))
    }

    /** Плеер закрыт, на наушниках нажали Play: играет сохранённая очередь. */
    @Test
    fun playButtonOnHeadphonesStartsClosedPlayer() {
        play()
        service.pause()
        pass(Duration.ofSeconds(1))
        controller.destroy()
        while (shadowOf(app).nextStartedService != null) Unit

        press(KeyEvent.KEYCODE_MEDIA_PLAY)
        val started = shadowOf(app).nextStartedService
        assertNotNull("сервис не запущен", started)
        assertEquals(PlaybackService::class.java.name, started.component?.className)

        controller = Robolectric.buildService(PlaybackService::class.java, started).create().startCommand(0, 1)
        waitFor("музыка с кнопки") { service.isPlaying() }
        assertEquals("Тест", service.currentItem?.title)
    }

    /** Играть нечего: сервис не запускаем, иначе Android закрыл бы приложение с ошибкой. */
    @Test
    fun playButtonWithEmptyQueueDoesNothing() {
        controller.destroy()
        while (shadowOf(app).nextStartedService != null) Unit
        press(KeyEvent.KEYCODE_MEDIA_PLAY)
        assertNull(shadowOf(app).nextStartedService)
        controller = Robolectric.buildService(PlaybackService::class.java).create()
    }

    /** Держал ли плеер Wi-Fi на полной мощности: тогда пауза его отпустит. ExoPlayer делает это в своём потоке. */
    private fun pauseReleasesWifi(): Boolean {
        val wifi = shadowOf(app.getSystemService(Context.WIFI_SERVICE) as WifiManager)
        Thread.sleep(200)
        val playing = wifi.activeLockCount
        service.pause()
        Thread.sleep(200)
        return wifi.activeLockCount < playing
    }

    /** Файлу с телефона сеть не нужна, а радио без Wi-Fi замолчало бы с погашенным экраном. */
    @Test
    fun wifiStaysAwakeForRadioButNotForFiles() {
        play()
        assertFalse(pauseReleasesWifi())
        ServerSocket(0).use { silent ->
            val url = "http://127.0.0.1:${silent.localPort}/live"
            service.playSingle(MediaItem(8, "Радио", "", url, 0, isStream = true))
            waitFor("подключение к радио") { service.isPreparing }
            assertTrue(pauseReleasesWifi())
        }
    }
}
