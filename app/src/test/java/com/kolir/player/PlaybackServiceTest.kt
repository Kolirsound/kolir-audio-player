// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.net.ServerSocket
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Сервис целиком, с настоящим ExoPlayer и станцией на локальном порту. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackServiceTest {

    private lateinit var controller: ServiceController<PlaybackService>
    private val service get() = controller.get()
    private val sockets = CopyOnWriteArrayList<AutoCloseable>()

    @Before
    fun setUp() {
        controller = Robolectric.buildService(PlaybackService::class.java).create()
    }

    @After
    fun tearDown() {
        controller.destroy()
        sockets.forEach { it.close() }
    }

    private fun station(port: Int) =
        MediaItem(1, "Тест", "Радио", "http://127.0.0.1:$port/live", 0, isStream = true)

    /** Порт, на котором никто не слушает: соединение сразу отвергается. */
    private fun deadPort(): Int = ServerSocket(0).use { it.localPort }

    /** Станция приняла соединение и замолчала. */
    private fun silentPort(): Int {
        val server = ServerSocket(0).also { sockets.add(it) }
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val s = server.accept().also { sockets.add(it) }
                    s.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: audio/mpeg\r\n\r\n".toByteArray())
                        flush()
                    }
                }
            }
        }
        return server.localPort
    }

    /** ExoPlayer работает в своём потоке, поэтому ждём по-настоящему и прокручиваем главный поток. */
    private fun waitFor(what: String, stepMs: Long = 0, done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done()) {
            assertTrue("не дождались: $what\n${service.playbackLogText()}", System.nanoTime() < deadline)
            if (stepMs > 0) shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(stepMs))
            else shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    /** Своя блокировка, а не та, которую держит сам ExoPlayer. */
    private fun reconnectLockHeld(): Boolean =
        ReflectionHelpers.getField<PowerManager.WakeLock>(service, "wakeLock").isHeld

    private fun playDeadStation() {
        service.playSingle(station(deadPort()))
        waitFor("переподключение", stepMs = 100) { service.isReconnecting }
    }

    @Test
    fun phoneIsKeptAwakeWhileReconnecting() {
        playDeadStation()
        assertTrue(reconnectLockHeld())
    }

    @Test
    fun lockIsReleasedAfterFifteenMinutesWithoutSound() {
        playDeadStation()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(16))
        assertFalse(reconnectLockHeld())
    }

    @Test
    fun pauseFromNotificationStopsReconnecting() {
        playDeadStation()
        service.pause()
        waitFor("отмена") { !service.isReconnecting }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertFalse(service.isReconnecting)
        assertFalse(service.isPreparing)
        assertFalse(reconnectLockHeld())
    }

    @Test
    fun silentStationIsReconnectedByWatchdog() {
        service.playSingle(station(silentPort()))
        waitFor("сторож", stepMs = 200) { service.playbackLogText().contains(PlaybackLog.Kind.WATCHDOG.label) }
        assertTrue(service.isReconnecting)
    }

    @Test
    fun swipingTheAppAwayDoesNotStopReconnecting() {
        playDeadStation()
        service.onTaskRemoved(Intent())
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(service.isReconnecting)
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun stopButtonStopsEverything() {
        playDeadStation()
        service.stopPlaybackAndForeground()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(service.isReconnecting)
        assertFalse(reconnectLockHeld())
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun chosenReserveIsRemembered() {
        service.setBufferMode(BufferMode.S30)
        controller.destroy()
        controller = Robolectric.buildService(PlaybackService::class.java).create()
        assertEquals(BufferMode.S30, service.bufferMode)
    }

    @Test
    fun reportsAreOffUntilTheUserAgrees() {
        assertFalse(service.reportsEnabled)
        playDeadStation()
        assertEquals(0, service.pendingReports)
        service.setReportsEnabled(true)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        waitFor("отчёт", stepMs = 200) { service.pendingReports > 0 }
        service.setReportsEnabled(false)
        assertEquals(0, service.pendingReports)
    }

    /**
     * Activity подключается к сервису напрямую, без контроллера Media3. Уведомление и foreground должны
     * появляться и так, иначе Android усыпляет приложение с погашенным экраном.
     */
    @Test
    fun playbackRunsInForegroundWithoutExternalController() {
        service.onBind(Intent())
        service.playSingle(station(silentPort()))
        waitFor("уведомление", stepMs = 100) { shadowOf(service).lastForegroundNotification != null }
    }

    /** То, что видно в верхней шторке телефона: название, кнопки и переход в плеер по нажатию. */
    @Test
    fun notificationShowsTrackAndControls() {
        val stations = listOf("Первая", "Вторая").mapIndexed { i, title ->
            MediaItem(i.toLong(), title, "Радио", "http://127.0.0.1:${silentPort()}/live", 0, isStream = true)
        }
        service.playQueue(stations, 0)
        fun shade() = shadowOf(service).lastForegroundNotification
        fun title() = shade()?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        waitFor("шторка", stepMs = 50) { title() == "Первая" }
        assertEquals("назад, пауза, вперёд", 3, shade().actions.size)
        assertEquals(
            MainActivity::class.java.name,
            shadowOf(shade().contentIntent).savedIntent.component?.className
        )

        // Кнопка «вперёд» из шторки, как её нажимает система
        val next = shadowOf(shade().actions.last().actionIntent).savedIntent
        service.onStartCommand(next, 0, 1)
        waitFor("следующая станция", stepMs = 50) { service.currentItem?.title == "Вторая" }
        val manager = service.getSystemService(NotificationManager::class.java)
        waitFor("новое название в шторке", stepMs = 50) {
            title() == "Вторая" || shadowOf(manager).allNotifications.any {
                it.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == "Вторая"
            }
        }
    }

    /** Пока станция подключается, кнопка должна останавливать её, а не «включать» ещё раз. */
    @Test
    fun buttonStopsStationThatIsStillLoading() {
        service.playSingle(station(silentPort()))
        waitFor("загрузка") { service.isPreparing }
        service.togglePlayPause()
        waitFor("пауза") { !service.isPreparing }
    }

    /** Соединение оборвалось уже после паузы: радио не должно включиться само. */
    @Test
    fun errorAfterPauseDoesNotTurnTheRadioOn() {
        service.playSingle(station(deadPort()))
        service.pause()
        waitFor("ошибка", stepMs = 100) { service.playbackLogText().contains(PlaybackLog.Kind.ERROR.label) }
        assertFalse(service.isReconnecting)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(30))
        assertFalse(service.isPreparing)
        assertFalse(reconnectLockHeld())
    }

    private fun errors() = service.playbackLogText().split(PlaybackLog.Kind.ERROR.label).size - 1

    /** Все файлы удалены, повтор включён: после одного круга плеер останавливается, а не крутит ошибки. */
    @Test
    fun missingFilesAreTriedOnceEach() {
        val files = (1..3).map { MediaItem(it.toLong(), "Файл $it", "", "file:///missing/$it.mp3", 1000, isStream = false) }
        service.playQueue(files, 0)
        waitFor("три ошибки", stepMs = 50) { errors() >= 3 }
        repeat(200) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(5)
        }
        assertEquals(3, errors())
        assertFalse(service.isPreparing)
    }
}
