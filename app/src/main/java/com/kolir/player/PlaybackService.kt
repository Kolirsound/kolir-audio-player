package com.kolir.player

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.common.MediaItem as ExoMediaItem

/**
 * Фоновое воспроизведение на Media3/ExoPlayer.
 *
 * ExoPlayer сам берёт аудиофокус, ставит паузу при отключении наушников, играет без пауз между треками
 * (gapless) и понимает HLS. Media3 сам ведёт MediaSession, шторку и foreground-режим.
 * Наш MediaItem лежит в tag каждого элемента ExoPlayer, поэтому очередь не нужно дублировать.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    companion object {
        private const val TAG = "KolirPlayback"
        private const val PREFS_NAME = "kolir_playback_prefs"
        private const val KEY_QUEUE = "queue_snapshot"
        private const val SAVE_INTERVAL_MS = 15_000L
        private const val KEY_CROSSFADE = "crossfade_sec"
        private const val KEY_LOG = "playback_log"
        private const val LOG_SAVE_DELAY_MS = 2_000L
        private const val CROSSFADE_TICK_MS = 50L
        /** Если второй плеер не заиграл за это время, переход делаем обычным, без кроссфейда. */
        private const val TAIL_START_TIMEOUT_MS = 1_500L

        /**
         * Сколько раз подряд пытаемся переподключить оборвавшийся онлайн-поток.
         * Паузы 1, 2, 4, 8, потом по 15 с: 45 попыток — это около 10 минут плохой сети
         * (раньше было 5 попыток, около 30 с, после чего радио замолкало насовсем).
         */
        const val MAX_STREAM_RECONNECTS = 45

        private const val RECONNECT_LOCK_TAG = "KolirPlayer:reconnect"
        /** Дольше не держим телефон без сна: сеть, которой нет 15 минут, садит батарею впустую. */
        private const val RECONNECT_LOCK_MS = 15 * 60_000L
        private const val WATCHDOG_TICK_MS = 1_000L

        private const val KEY_BUFFER = "stream_buffer_sec"
        private const val KEY_REPORTS_ON = "reports_enabled"
        private const val KEY_REPORTS_QUEUE = "reports_queue"
        private const val KEY_INSTALL_ID = "reports_install_id"
        private const val REPORTS_SEND_DELAY_MS = 30_000L
        private const val REPORTS_RETRY_MS = 15 * 60_000L

        /** Есть ли что играть, если плеер запустили кнопкой на наушниках. */
        fun hasSavedQueue(context: Context): Boolean =
            QueueSnapshot.fromJson(context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_QUEUE, null)) != null
    }

    interface Listener {
        fun onPlaybackStateChanged()
        fun onPlaybackError(message: String)
    }

    inner class LocalBinder : Binder() {
        fun getService(): PlaybackService = this@PlaybackService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    lateinit var dspEngine: AudioDspEngine
        private set
    private var eqDeviceWatcher: EqDeviceWatcher? = null

    /** Запас звука и продолжение после обрыва Bluetooth. */
    lateinit var soundGuard: SoundGuard
        private set

    private lateinit var player: ExoPlayer
    private var mediaSession: MediaSession? = null
    private var listener: Listener? = null

    var isReconnecting: Boolean = false
        private set
    private var reconnectAttempts: Int = 0
    /** Сколько файлов подряд не открылось: после полного круга по очереди останавливаемся. */
    private var failedFilesInRow = 0
    private var pendingReconnect: Runnable? = null

    // ==================== ЗАПАС ПОТОКА ====================

    private val loadControl = StreamLoadControl()

    val bufferMode: BufferMode
        get() = loadControl.mode

    /** Новый запас действует со следующего запуска станции: уже играющий эфир не прерываем. */
    fun setBufferMode(mode: BufferMode) {
        loadControl.mode = mode
        prefs().edit().putInt(KEY_BUFFER, mode.seconds).apply()
    }

    /** Сколько миллисекунд звука уже скачано вперёд; null, если играет не поток. */
    fun streamReserveMs(): Long? =
        if (currentItem?.isStream == true && player.playbackState != Player.STATE_IDLE) player.totalBufferedDuration else null

    // ==================== ЗАЩИТА ОТ СНА ====================
    // ExoPlayer отпускает свои блокировки, как только поток оборвался, и таймер переподключения
    // на спящем телефоне не срабатывает. Поэтому на время переподключения держим собственные.

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val locksTimeout = Runnable { releaseReconnectLocks() }
    private var reconnectLocksTaken = false

    private fun takeReconnectLocks() {
        // Один раз на обрыв: каждая новая попытка не должна продлевать 15 минут
        if (reconnectLocksTaken) return
        reconnectLocksTaken = true
        wakeLock?.acquire(RECONNECT_LOCK_MS)
        runCatching { wifiLock?.acquire() }.onFailure { Log.w(TAG, "Wi-Fi lock недоступен", it) }
        mainHandler.postDelayed(locksTimeout, RECONNECT_LOCK_MS)
    }

    private fun releaseReconnectLocks() {
        mainHandler.removeCallbacks(locksTimeout)
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
    }

    /** Обрыв закончился: звук вернулся, пользователь остановил радио или попытки исчерпаны. */
    private fun endReconnect() {
        isReconnecting = false
        reconnectAttempts = 0
        reconnectLocksTaken = false
        loadControl.recovering = false
        releaseReconnectLocks()
    }

    // ==================== СТОРОЖ ПОТОКА ====================

    private val watchdog = StreamWatchdog()
    private var lastNetwork: android.net.Network? = null

    private val watchdogTick = object : Runnable {
        override fun run() {
            if (!shouldWatch()) return
            checkStream()
            mainHandler.postDelayed(this, WATCHDOG_TICK_MS)
        }
    }

    private fun shouldWatch() = player.playWhenReady && currentItem?.isStream == true

    private fun scheduleWatchdog() {
        mainHandler.removeCallbacks(watchdogTick)
        if (shouldWatch()) mainHandler.postDelayed(watchdogTick, WATCHDOG_TICK_MS)
    }

    private fun checkStream() {
        val item = currentItem ?: return
        val state = player.playbackState
        val verdict = watchdog.check(
            StreamWatchdog.Sample(
                nowMs = android.os.SystemClock.elapsedRealtime(),
                watching = pendingReconnect == null && (state == Player.STATE_BUFFERING || state == Player.STATE_READY),
                buffering = state == Player.STATE_BUFFERING,
                playing = player.isPlaying,
                positionMs = player.currentPosition,
                bufferedMs = player.bufferedPosition,
                segmented = isHls(item)
            )
        )
        val why = when (verdict) {
            StreamWatchdog.Verdict.OK -> return
            StreamWatchdog.Verdict.NO_DATA -> "данные не приходят"
            StreamWatchdog.Verdict.FROZEN -> "звук застыл"
            StreamWatchdog.Verdict.NETWORK_CHANGED -> "сеть сменилась, старое соединение молчит"
        }
        logEvent(PlaybackLog.Kind.WATCHDOG, "$why • ${phoneLabel()}")
        report(PlaybackReports.Kind.WATCHDOG, code = verdict.name)
        markOutage()
        wasReady = false
        itemStartedAt = now()
        // prepare() действует только из IDLE, поэтому зависшее соединение сначала закрываем
        player.stop()
        scheduleStreamReconnect()
    }

    // ==================== ОТЧЁТЫ О СБОЯХ ====================

    private val reports = PlaybackReports()
    private val reportsExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var reportsSending = false
    private var reportsRetryAt = 0L
    /** Когда звук пропал; 0 — звук идёт. */
    private var outageStartedAt = 0L
    private val reportsFlush = Runnable { sendReports() }

    val reportsEnabled: Boolean
        get() = reports.enabled

    val pendingReports: Int
        get() = reports.size

    /** Согласие на отчёты. При отказе стираем и очередь, и номер установки. */
    fun setReportsEnabled(enabled: Boolean) {
        reports.enabled = enabled
        val edit = prefs().edit().putBoolean(KEY_REPORTS_ON, enabled)
        if (enabled) {
            if (prefs().getString(KEY_INSTALL_ID, null) == null) edit.putString(KEY_INSTALL_ID, java.util.UUID.randomUUID().toString())
        } else {
            mainHandler.removeCallbacks(reportsFlush)
            edit.remove(KEY_INSTALL_ID).remove(KEY_REPORTS_QUEUE)
        }
        edit.apply()
    }

    private fun markOutage() {
        if (outageStartedAt == 0L) outageStartedAt = now()
    }

    private fun report(kind: PlaybackReports.Kind, durationMs: Long = 0L, code: String = "") {
        val item = currentItem ?: return
        if (!reports.enabled || !item.isStream) return
        reports.add(now(), kind, item.uriString, durationMs, code, networkLabel())
        saveReports()
        mainHandler.removeCallbacks(reportsFlush)
        mainHandler.postDelayed(reportsFlush, REPORTS_SEND_DELAY_MS)
    }

    private fun saveReports() {
        if (reports.enabled) prefs().edit().putString(KEY_REPORTS_QUEUE, reports.toJson()).apply()
    }

    private fun sendReports() {
        val installId = prefs().getString(KEY_INSTALL_ID, null) ?: return
        val batch = reports.batch()
        if (!reports.enabled || reportsSending || batch.isEmpty()) return
        if (android.os.SystemClock.elapsedRealtime() < reportsRetryAt) return
        reportsSending = true
        val body = reports.payload(
            PlaybackReports.Device(installId, appVersion(), "${Build.MANUFACTURER} ${Build.MODEL}", Build.VERSION.SDK_INT), batch
        )
        reportsExecutor.execute {
            val code = PlaybackReports.post(body)
            mainHandler.post {
                reportsSending = false
                when (reports.onResponse(batch, code)) {
                    PlaybackReports.Outcome.RETRY_LATER ->
                        reportsRetryAt = android.os.SystemClock.elapsedRealtime() + REPORTS_RETRY_MS
                    else -> reportsRetryAt = 0L
                }
                saveReports()
                // Сервис мог закрыться, пока шёл запрос: остаток уйдёт при следующем запуске
                if (reports.size > 0 && !reportsExecutor.isShutdown) {
                    val waitMs = if (reportsRetryAt == 0L) REPORTS_SEND_DELAY_MS else REPORTS_RETRY_MS
                    mainHandler.removeCallbacks(reportsFlush)
                    mainHandler.postDelayed(reportsFlush, waitMs)
                }
            }
        }
    }

    private fun appVersion(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"

    private fun prefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Экран, батарея и запас звука в момент сбоя. */
    private fun phoneLabel(): String {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return listOf(
            networkLabel(),
            "запас ${PlaybackLog.formatDuration(player.totalBufferedDuration.coerceAtLeast(0L))}",
            BackgroundGuide.logContext(pm.isInteractive, isBatteryExempt(), pm.isPowerSaveMode)
        ).joinToString(" • ")
    }

    fun isBatteryExempt(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)

    // ==================== КРОССФЕЙД ====================
    // «Хвост» уходящего трека доигрывает отдельный плеер без аудиофокуса и без MediaSession,
    // а основной плеер (его видят шторка, гарнитура и Auto) уже играет следующий трек.

    private var tailPlayer: ExoPlayer? = null
    private var tailKey: String? = null
    private var fadeStartedAt = 0L
    private var fading = false
    private var tailRequestedAt = 0L

    /** Длина кроссфейда в секундах; 0 — выключен. */
    var crossfadeSec: Int = Crossfade.DEFAULT_SEC
        private set

    fun setCrossfadeSec(sec: Int) {
        crossfadeSec = Crossfade.clampSec(sec)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putInt(KEY_CROSSFADE, crossfadeSec).apply()
        if (crossfadeSec == 0) cancelCrossfade()
        scheduleCrossfadeTick()
    }

    val isCrossfading: Boolean
        get() = fading

    private val crossfadeTick = object : Runnable {
        override fun run() {
            onCrossfadeTick()
            if (fading || (player.isPlaying && crossfadeSec > 0)) {
                mainHandler.postDelayed(this, CROSSFADE_TICK_MS)
            }
        }
    }

    private fun scheduleCrossfadeTick() {
        mainHandler.removeCallbacks(crossfadeTick)
        if (fading || (player.isPlaying && crossfadeSec > 0)) mainHandler.postDelayed(crossfadeTick, CROSSFADE_TICK_MS)
    }

    private fun nextItem(): MediaItem? {
        val idx = player.nextMediaItemIndex
        if (idx == C.INDEX_UNSET) return null
        return player.getMediaItemAt(idx).localConfiguration?.tag as? MediaItem
    }

    private fun onCrossfadeTick() {
        if (fading) {
            val p = Crossfade.progress(android.os.SystemClock.elapsedRealtime() - fadeStartedAt, crossfadeSec * 1000L)
            player.volume = Crossfade.fadeIn(p)
            tailPlayer?.volume = Crossfade.fadeOut(p)
            if (p >= 1f) finishCrossfade()
            return
        }
        val cfMs = crossfadeSec * 1000L
        val item = currentItem ?: return
        val dur = player.duration
        if (dur == C.TIME_UNSET || dur <= 0) return
        val next = nextItem()
        val ok = Crossfade.eligible(
            cfMs, dur, item.isStream, next?.isStream ?: true,
            hasNext = next != null, repeatOne = player.repeatMode == Player.REPEAT_MODE_ONE
        )
        if (!ok) {
            releaseTail()
            return
        }
        val pos = player.currentPosition
        val tail = tailPlayer
        if (tail == null || tailKey != item.key) {
            if (Crossfade.shouldArm(pos, dur, cfMs)) armTail(item, Crossfade.startAtMs(dur, cfMs))
            return
        }
        if (!Crossfade.shouldStart(pos, dur, cfMs)) return
        if (!tail.playWhenReady) {
            // Второй плеер начинает с той же точки, пока неслышно; переход начнётся, когда он заиграет
            tail.volume = 0f
            tail.seekTo(player.currentPosition)
            tail.playWhenReady = true
            tailRequestedAt = android.os.SystemClock.elapsedRealtime()
            return
        }
        if (tail.isPlaying) {
            startFade()
        } else if (android.os.SystemClock.elapsedRealtime() - tailRequestedAt > TAIL_START_TIMEOUT_MS) {
            Log.w(TAG, "Кроссфейд пропущен: второй плеер не успел запуститься")
            releaseTail()
        }
    }

    /** Заранее открывает уходящий трек во втором плеере и ставит его на точку перехода. */
    private fun armTail(item: MediaItem, atMs: Long) {
        releaseTail()
        // Хвост звучит через свою копию эквалайзера с теми же настройками
        val dsp = ProEqDsp().apply { setSettings(dspEngine.settings) }
        val tail = ExoPlayer.Builder(this, soundGuard.renderersFactory(this, KolirEqAudioProcessor(dsp)))
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                /* handleAudioFocus= */ false
            )
            .build()
        tail.setMediaItem(toExoItem(item), atMs)
        tail.playWhenReady = false
        tail.prepare()
        tailPlayer = tail
        tailKey = item.key
    }

    private fun startFade() {
        fading = true
        fadeStartedAt = android.os.SystemClock.elapsedRealtime()
        tailPlayer?.volume = 1f
        player.volume = 0f
        crossfadeAdvancing = true
        player.seekToNextMediaItem()
        crossfadeAdvancing = false
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    private fun finishCrossfade() {
        fading = false
        player.volume = 1f
        releaseTail()
    }

    /** Любое действие пользователя (пауза, перемотка, другой трек) обрывает переход. */
    private fun cancelCrossfade() {
        if (fading) player.volume = 1f
        fading = false
        releaseTail()
    }

    private fun releaseTail() {
        tailPlayer?.let {
            it.stop()
            it.release()
        }
        tailPlayer = null
        tailKey = null
    }

    private var crossfadeAdvancing = false

    // ==================== ЖУРНАЛ ЭФИРА ====================

    private lateinit var playbackLog: PlaybackLog
    private var stallStartedAt = 0L
    private var itemStartedAt = 0L
    private var wasReady = false
    private val logSave = Runnable { saveLog() }

    private fun now() = System.currentTimeMillis()

    /** Сеть вернулась (например, Wi-Fi ↔ мобильная): не ждём паузу, переподключаем поток сразу. */
    private val networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: android.net.Network) {
            mainHandler.post {
                val changed = lastNetwork != null && lastNetwork != network
                lastNetwork = network
                val task = pendingReconnect
                if (task == null || !isReconnecting) {
                    if (changed && shouldWatch()) {
                        logEvent(PlaybackLog.Kind.INFO, "сеть сменилась: ${networkLabel()}")
                        watchdog.onNetworkChanged(android.os.SystemClock.elapsedRealtime())
                    }
                    return@post
                }
                logEvent(PlaybackLog.Kind.INFO, "сеть появилась (${networkLabel()}), переподключаем сразу")
                mainHandler.removeCallbacks(task)
                task.run()
            }
        }
    }

    /** Тип сети на момент события: обрывы часто совпадают с переходом Wi-Fi ↔ мобильная сеть. */
    @Suppress("DEPRECATION")
    private fun networkLabel(): String = runCatching {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val info = cm.activeNetworkInfo
        when {
            info == null || !info.isConnected -> "нет сети"
            info.type == android.net.ConnectivityManager.TYPE_WIFI -> "Wi-Fi"
            info.type == android.net.ConnectivityManager.TYPE_MOBILE -> "моб. сеть ${info.subtypeName}".trim()
            else -> info.typeName
        }
    }.getOrDefault("сеть ?")

    private fun logEvent(kind: PlaybackLog.Kind, detail: String = "", item: MediaItem? = currentItem) {
        if (!::playbackLog.isInitialized) return
        playbackLog.add(now(), kind, item?.title ?: "—", detail)
        mainHandler.removeCallbacks(logSave)
        mainHandler.postDelayed(logSave, LOG_SAVE_DELAY_MS)
    }

    private fun saveLog() {
        if (!::playbackLog.isInitialized) return
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_LOG, playbackLog.toJson()).apply()
    }

    fun playbackLogText(): String = if (::playbackLog.isInitialized) playbackLog.toText() else ""

    fun playbackLogSummary(): String {
        if (!::playbackLog.isInitialized) return ""
        fun count(vararg kinds: PlaybackLog.Kind) = playbackLog.countSince(now(), 3_600_000L, *kinds)
        val stalls = count(PlaybackLog.Kind.STALL)
        val errors = count(PlaybackLog.Kind.ERROR, PlaybackLog.Kind.GIVE_UP)
        val reconnects = count(PlaybackLog.Kind.RECONNECT)
        val diagnosis = SoundDiagnosis.text(
            stalls, count(PlaybackLog.Kind.DROPOUT), count(PlaybackLog.Kind.BT_LOST),
            headphones = soundGuard.headphones.takeIf { errors + reconnects == 0 && count(PlaybackLog.Kind.READY) > 0 }
        )
        return listOf(
            "За час: буферизаций $stalls, ошибок $errors, переподключений $reconnects. Сейчас: ${networkLabel()}.", diagnosis
        ).filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    private fun onSoundEvent(event: SoundGuard.Event, detail: String) {
        val kind = when (event) {
            SoundGuard.Event.DROPOUT -> PlaybackLog.Kind.DROPOUT
            SoundGuard.Event.LOST -> PlaybackLog.Kind.BT_LOST
            SoundGuard.Event.RETURNED -> PlaybackLog.Kind.BT_BACK
        }
        logEvent(kind, "$detail • ${phoneLabel()}")
    }

    fun clearPlaybackLog() {
        if (!::playbackLog.isInitialized) return
        playbackLog.clear()
        saveLog()
    }

    private val periodicSave = object : Runnable {
        override fun run() {
            saveQueue()
            if (player.isPlaying) mainHandler.postDelayed(this, SAVE_INTERVAL_MS)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(p: Player, events: Player.Events) {
            notifyListener()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            ExternalEqService.setOwnPlaying(isPlaying)
            mainHandler.removeCallbacks(periodicSave)
            if (!isPlaying && fading && player.playbackState != Player.STATE_BUFFERING) cancelCrossfade()
            scheduleCrossfadeTick()
            if (isPlaying) {
                failedFilesInRow = 0
                endReconnect()
                mainHandler.postDelayed(periodicSave, SAVE_INTERVAL_MS)
            } else {
                saveQueue()
            }
        }

        override fun onMediaItemTransition(mediaItem: ExoMediaItem?, reason: Int) {
            val item = mediaItem?.localConfiguration?.tag as? MediaItem
            if (item != null) {
                // Файлу с телефона сеть не нужна: не держим Wi-Fi на полной мощности рядом с Bluetooth
                val online = item.isStream || item.uriString.startsWith("http")
                player.setWakeMode(if (online) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
                val why = when (reason) {
                    Player.MEDIA_ITEM_TRANSITION_REASON_AUTO -> "автопереход"
                    Player.MEDIA_ITEM_TRANSITION_REASON_SEEK -> "выбор"
                    Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT -> "повтор"
                    else -> "новая очередь"
                }
                val src = if (item.isStream) PlaybackLog.hostOf(item.uriString) else "файл"
                logEvent(PlaybackLog.Kind.PLAY, "$src • $why • ${networkLabel()}", item)
                itemStartedAt = now()
                wasReady = false
                stallStartedAt = 0L
                outageStartedAt = 0L
            }
            watchdog.reset()
            scheduleWatchdog()
            // Переход на другой элемент отменяет переподключение к предыдущему потоку
            cancelReconnect()
            // Ручной переход во время кроссфейда обрывает его; автопереход самого кроссфейда — нет
            val ownStep = crossfadeAdvancing ||
                (fading && android.os.SystemClock.elapsedRealtime() - fadeStartedAt < 300L)
            if (!ownStep && (fading || tailPlayer != null)) cancelCrossfade()
            saveQueue()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            scheduleWatchdog()
            if (playWhenReady) {
                setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_AFTER_STOP_OR_ERROR)
                return
            }
            // Пауза не от пользователя — главный подозреваемый, когда «радио само выключилось»
            val why = when (reason) {
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "забрал звук: звонок или другое приложение"
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "отключились наушники или Bluetooth"
                Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "пауза с гарнитуры, часов или шторки"
                Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "конец элемента"
                else -> "пауза"
            }
            logEvent(PlaybackLog.Kind.PAUSE, why)
            // Иначе отложенная попытка включила бы радио вопреки паузе
            cancelReconnect()
            stallStartedAt = 0L
            outageStartedAt = 0L
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            // На слух это такой же провал, как обрыв Bluetooth
            if (playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS) {
                logEvent(PlaybackLog.Kind.INFO, "звук на время забрало другое приложение или звонок")
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> if (wasReady && player.playWhenReady && stallStartedAt == 0L) {
                    stallStartedAt = now()
                    logEvent(PlaybackLog.Kind.STALL, "поток прервался, буферизация • ${phoneLabel()}")
                    markOutage()
                }
                Player.STATE_READY -> {
                    if (!wasReady) {
                        wasReady = true
                        logEvent(PlaybackLog.Kind.READY, "старт за ${PlaybackLog.formatDuration(now() - itemStartedAt)}")
                    } else if (stallStartedAt != 0L) {
                        report(PlaybackReports.Kind.STALL, now() - stallStartedAt)
                        outageStartedAt = 0L
                        logEvent(PlaybackLog.Kind.RESUME, "звук вернулся через ${PlaybackLog.formatDuration(now() - stallStartedAt)}")
                    }
                    if (outageStartedAt != 0L) report(PlaybackReports.Kind.RECOVERED, now() - outageStartedAt)
                    outageStartedAt = 0L
                    stallStartedAt = 0L
                }
                Player.STATE_ENDED -> if (currentItem?.isStream == true) {
                    logEvent(PlaybackLog.Kind.ENDED, "сервер закрыл поток • ${phoneLabel()}")
                    report(PlaybackReports.Kind.ENDED)
                    markOutage()
                    wasReady = false
                    itemStartedAt = now()
                }
            }
            // У живого потока «конец» означает обрыв соединения
            if (playbackState == Player.STATE_ENDED && currentItem?.isStream == true) {
                scheduleStreamReconnect()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val item = currentItem
            Log.w(TAG, "Ошибка воспроизведения: ${error.errorCodeName}", error)
            val cause = error.cause?.let { it.javaClass.simpleName + (it.message?.let { m -> ": " + m.take(80) } ?: "") } ?: ""
            logEvent(PlaybackLog.Kind.ERROR, listOf(error.errorCodeName, cause, phoneLabel()).filter { it.isNotBlank() }.joinToString(" • "))
            report(PlaybackReports.Kind.ERROR, code = error.errorCodeName)
            markOutage()
            wasReady = false
            stallStartedAt = 0L
            itemStartedAt = now()
            // Ошибка пришла уже после паузы: ничего не включаем, PLAY подключит заново
            if (!player.playWhenReady) {
                outageStartedAt = 0L
                notifyListener()
                return
            }
            if (item?.isStream == true && scheduleStreamReconnect()) {
                notifyListener()
                return
            }
            notifyError("Ошибка воспроизведения: ${error.errorCodeName}")
            // Битый файл не должен останавливать всю очередь: переходим к следующему треку.
            // При повторе «следующий» есть всегда, поэтому без счётчика удалённые файлы перебирались бы вечно.
            if (item == null || item.isStream) return
            failedFilesInRow++
            if (failedFilesInRow < player.mediaItemCount && player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            } else {
                failedFilesInRow = 0
                player.pause()
            }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            dspEngine.attachToSession(audioSessionId)
        }
    }

    override fun onCreate() {
        super.onCreate()
        dspEngine = AudioDspEngine(this)
        soundGuard = SoundGuard(this, ::onSoundEvent)
        dspEngine.onEdited = { soundGuard.onEqualizerTouched() }
        eqDeviceWatcher = EqDeviceWatcher(this) {
            dspEngine.setActiveDevice(it)
            soundGuard.onDevice(it)
        }.also { it.start() }
        playbackLog = PlaybackLog.fromJson(getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_LOG, null))

        loadControl.mode = BufferMode.fromSeconds(prefs().getInt(KEY_BUFFER, 0))
        reports.enabled = prefs().getBoolean(KEY_REPORTS_ON, false)
        reports.restore(prefs().getString(KEY_REPORTS_QUEUE, null))
        if (reports.size > 0) mainHandler.postDelayed(reportsFlush, REPORTS_SEND_DELAY_MS)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, RECONNECT_LOCK_TAG)
            .apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION")
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, RECONNECT_LOCK_TAG)
            ?.apply { setReferenceCounted(false) }

        // Сеть для потоков: разрешаем переход http ↔ https при редиректе (многие станции так делают,
        // а по умолчанию ExoPlayer такой редирект считает ошибкой), даём мобильной сети больше времени
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setUserAgent("KOLIR-Player/1.5 (Android)")
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)

        // Профессиональный эквалайзер KOLIR встроен в звуковой тракт ExoPlayer
        player = ExoPlayer.Builder(this, soundGuard.renderersFactory(this, KolirEqAudioProcessor(dspEngine.dsp)))
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus= */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        player.repeatMode = Player.REPEAT_MODE_ALL
        crossfadeSec = Crossfade.clampSec(
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_CROSSFADE, Crossfade.DEFAULT_SEC)
        )
        player.addListener(playerListener)
        soundGuard.attach(player)

        // Media3 добавляет сессию сам, только когда подключается внешний контроллер (гарнитура, Auto).
        // Наш Activity подключается напрямую, поэтому без addSession не было бы ни шторки, ни foreground.
        // Нажатие на шторку возвращает в плеер.
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        mediaSession = MediaSession.Builder(this, player).setSessionActivity(openApp).build().also { addSession(it) }
        runCatching {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager)
                .registerDefaultNetworkCallback(networkCallback)
        }.onFailure { Log.w(TAG, "Не удалось подписаться на смену сети", it) }

        // ExoPlayer создаёт аудиосессию сразу, поэтому эффекты можно подключить до первого трека
        dspEngine.attachToSession(player.audioSessionId)
        restoreQueue()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    // Activity подключается локально, а системные контроллеры (шторка, гарнитура, Auto) — через Media3
    override fun onBind(intent: Intent?): IBinder? {
        // Наш Activity привязывается без action; MediaSessionService и MediaBrowserService приходят с action
        return if (intent?.action == null) binder else super.onBind(intent)
    }

    /** Media3 считает оборвавшийся поток остановленным; пока идёт переподключение, foreground нужен. */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        super.onUpdateNotification(session, startInForegroundRequired || isReconnecting)
    }

    /** Смахнули приложение: радио, которое ждёт сеть, продолжает работать так же, как играющее. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        if (shouldWatch() && (isReconnecting || player.playbackState == Player.STATE_BUFFERING)) return
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        ExternalEqService.setOwnPlaying(false)
        saveQueue()
        cancelReconnect()
        mainHandler.removeCallbacks(watchdogTick)
        mainHandler.removeCallbacks(reportsFlush)
        reportsExecutor.shutdown()
        mainHandler.removeCallbacks(periodicSave)
        mainHandler.removeCallbacks(crossfadeTick)
        mainHandler.removeCallbacks(logSave)
        saveLog()
        runCatching {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager)
                .unregisterNetworkCallback(networkCallback)
        }
        releaseTail()
        eqDeviceWatcher?.stop()
        eqDeviceWatcher = null
        soundGuard.release()
        dspEngine.releaseEffects()
        mediaSession?.run {
            player.removeListener(playerListener)
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }

    fun setListener(l: Listener?) {
        listener = l
    }

    // ==================== СОСТОЯНИЕ ДЛЯ UI ====================

    val currentItem: MediaItem?
        get() = player.currentMediaItem?.localConfiguration?.tag as? MediaItem

    val currentIndex: Int
        get() = player.currentMediaItemIndex

    val isPreparing: Boolean
        get() = player.playbackState == Player.STATE_BUFFERING && player.playWhenReady

    val shuffleEnabled: Boolean
        get() = player.shuffleModeEnabled

    val repeatMode: Int
        get() = player.repeatMode

    fun queueItems(): List<MediaItem> =
        (0 until player.mediaItemCount).mapNotNull { player.getMediaItemAt(it).localConfiguration?.tag as? MediaItem }

    fun isPlaying(): Boolean = player.isPlaying

    fun getCurrentPosition(): Int = player.currentPosition.coerceAtLeast(0L).toInt()

    fun getDuration(): Int {
        val item = currentItem ?: return 0
        if (item.isStream) return 0
        val dur = player.duration
        return if (dur != C.TIME_UNSET && dur > 0) dur.toInt() else item.durationMs
    }

    // ==================== УПРАВЛЕНИЕ ====================

    fun playQueue(items: List<MediaItem>, startIndex: Int) {
        if (items.isEmpty()) return
        cancelCrossfade()
        cancelReconnect()
        val start = startIndex.coerceIn(0, items.lastIndex)
        player.setMediaItems(items.map(::toExoItem), start, 0L)
        player.prepare()
        player.play()
    }

    fun playSingle(item: MediaItem) = playQueue(listOf(item), 0)

    /** Ставит трек сразу после текущего; если очередь пуста — запускает его. */
    fun playNextInQueue(item: MediaItem) {
        if (player.mediaItemCount == 0) {
            playSingle(item)
            return
        }
        player.addMediaItem(player.currentMediaItemIndex + 1, toExoItem(item))
        saveQueue()
    }

    fun addToQueue(item: MediaItem) {
        if (player.mediaItemCount == 0) {
            playSingle(item)
            return
        }
        player.addMediaItem(toExoItem(item))
        saveQueue()
    }

    fun removeFromQueue(index: Int) {
        if (index !in 0 until player.mediaItemCount) return
        // Очередь изменилась: заготовленный хвост мог относиться к другому соседу
        if (!fading) releaseTail()
        player.removeMediaItem(index)
        saveQueue()
    }

    fun playQueueIndex(index: Int) {
        if (index !in 0 until player.mediaItemCount) return
        cancelCrossfade()
        cancelReconnect()
        player.seekTo(index, 0L)
        resume()
    }

    fun togglePlayPause() {
        if (isReconnecting) {
            // Пауза во время переподключения: прекращаем попытки
            cancelReconnect()
            player.pause()
            notifyListener()
            return
        }
        // Во время загрузки звука ещё нет, но кнопка должна её остановить
        if (player.isPlaying || isPreparing) pause() else resume()
    }

    fun pause() {
        cancelCrossfade()
        player.pause()
    }

    fun resume() {
        if (player.mediaItemCount == 0) return
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(player.currentMediaItemIndex, 0L)
        player.play()
    }

    fun seekTo(positionMs: Int) {
        if (currentItem?.isStream == true) return
        cancelCrossfade()
        player.seekTo(positionMs.coerceAtLeast(0).toLong())
    }

    fun playNext() {
        if (player.mediaItemCount == 0) return
        cancelCrossfade()
        cancelReconnect()
        player.seekToNextMediaItem()
        resume()
    }

    fun playPrevious() {
        if (player.mediaItemCount == 0) return
        cancelCrossfade()
        cancelReconnect()
        val item = currentItem
        if (item != null && !item.isStream && player.currentPosition > 3500) {
            player.seekTo(0L)
            return
        }
        player.seekToPreviousMediaItem()
        resume()
    }

    fun toggleShuffle() {
        player.shuffleModeEnabled = !player.shuffleModeEnabled
        saveQueue()
    }

    /** Повтор: вся очередь → один трек → без повтора. */
    fun cycleRepeatMode() {
        player.repeatMode = when (player.repeatMode) {
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_OFF
            else -> Player.REPEAT_MODE_ALL
        }
        saveQueue()
    }

    fun stopPlaybackAndForeground() {
        cancelCrossfade()
        cancelReconnect()
        saveQueue()
        player.pause()
        player.stop()
        // Media3 держит шторку и foreground ещё 10 минут после остановки; кнопка «Стоп» убирает их сразу
        setShowNotificationForIdlePlayer(SHOW_NOTIFICATION_FOR_IDLE_PLAYER_NEVER)
        notifyListener()
        pauseAllPlayersAndStopSelf()
    }

    // ==================== ВНУТРЕННЕЕ ====================

    private fun toExoItem(item: MediaItem): ExoMediaItem {
        val metadata = MediaMetadata.Builder()
            .setTitle(item.title)
            .setArtist(item.artist)
            .setArtworkUri(item.artUri)
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .build()
        val builder = ExoMediaItem.Builder()
            .setUri(item.uriString)
            .setMediaId(item.key)
            .setTag(item)
            .setMediaMetadata(metadata)
        if (isHls(item)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        return builder.build()
    }

    private fun isHls(item: MediaItem) = item.isStream && item.uriString.contains(".m3u8", ignoreCase = true)

    /**
     * Планирует повторное подключение к оборвавшемуся потоку с нарастающей задержкой.
     * Возвращает false, если попытки исчерпаны.
     */
    private fun scheduleStreamReconnect(): Boolean {
        val key = currentItem?.key ?: return false
        if (reconnectAttempts >= MAX_STREAM_RECONNECTS) {
            endReconnect()
            report(PlaybackReports.Kind.GIVE_UP, if (outageStartedAt == 0L) 0L else now() - outageStartedAt)
            notifyError("Поток недоступен: попытки переподключения исчерпаны")
            logEvent(PlaybackLog.Kind.GIVE_UP, "$MAX_STREAM_RECONNECTS попыток (~10 мин) без звука • ${networkLabel()}")
            return false
        }
        val delayMs = SpectrumMath.reconnectDelayMs(reconnectAttempts)
        reconnectAttempts++
        isReconnecting = true
        loadControl.recovering = true
        takeReconnectLocks()
        pendingReconnect?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            pendingReconnect = null
            if (isReconnecting && currentItem?.key == key) {
                // Для живого потока начинаем с «живой» точки, а не с места обрыва
                watchdog.reset()
                player.seekToDefaultPosition()
                player.prepare()
                player.play()
            }
        }
        pendingReconnect = task
        mainHandler.postDelayed(task, delayMs)
        Log.i(TAG, "Переподключение потока через $delayMs мс (попытка $reconnectAttempts)")
        logEvent(PlaybackLog.Kind.RECONNECT, "попытка $reconnectAttempts из $MAX_STREAM_RECONNECTS через ${PlaybackLog.formatDuration(delayMs)}")
        return true
    }

    private fun cancelReconnect() {
        pendingReconnect?.let { mainHandler.removeCallbacks(it) }
        pendingReconnect = null
        endReconnect()
    }

    private fun saveQueue() {
        if (!::player.isInitialized) return
        val items = queueItems()
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (items.isEmpty()) {
            prefs.edit().remove(KEY_QUEUE).apply()
            return
        }
        val snapshot = QueueSnapshot.trimmed(
            items,
            player.currentMediaItemIndex,
            player.currentPosition.coerceAtLeast(0L),
            player.shuffleModeEnabled,
            player.repeatMode
        )
        prefs.edit().putString(KEY_QUEUE, snapshot.toJson()).apply()
    }

    /** Восстанавливает очередь и позицию без автозапуска: играть начнём по нажатию PLAY. */
    private fun restoreQueue() {
        val raw = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_QUEUE, null)
        val snapshot = QueueSnapshot.fromJson(raw) ?: return
        try {
            player.setMediaItems(snapshot.items.map(::toExoItem), snapshot.index, snapshot.positionMs)
            player.shuffleModeEnabled = snapshot.shuffle
            player.repeatMode = snapshot.repeatMode
            // prepare() не вызываем: поток не должен качаться в фоне, пока его не попросили играть
        } catch (e: Throwable) {
            Log.w(TAG, "restoreQueue: не удалось восстановить очередь", e)
        }
    }

    private fun notifyListener() {
        mainHandler.post { listener?.onPlaybackStateChanged() }
    }

    private fun notifyError(message: String) {
        mainHandler.post { listener?.onPlaybackError(message) }
    }
}
