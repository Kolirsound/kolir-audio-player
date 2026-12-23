package com.kolir.player

import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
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

    private lateinit var player: ExoPlayer
    private var mediaSession: MediaSession? = null
    private var listener: Listener? = null

    var isReconnecting: Boolean = false
        private set
    private var reconnectAttempts: Int = 0
    private var pendingReconnect: Runnable? = null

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
        val factory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(KolirEqAudioProcessor(dsp)))
                .build()
        }
        val tail = ExoPlayer.Builder(this, factory)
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
                val task = pendingReconnect ?: return@post
                if (!isReconnecting) return@post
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
        val hour = 3_600_000L
        val stalls = playbackLog.countSince(now(), hour, PlaybackLog.Kind.STALL)
        val errors = playbackLog.countSince(now(), hour, PlaybackLog.Kind.ERROR, PlaybackLog.Kind.GIVE_UP)
        val reconnects = playbackLog.countSince(now(), hour, PlaybackLog.Kind.RECONNECT)
        return "За час: буферизаций $stalls, ошибок $errors, переподключений $reconnects. Сейчас: ${networkLabel()}."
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
            mainHandler.removeCallbacks(periodicSave)
            if (!isPlaying && fading && player.playbackState != Player.STATE_BUFFERING) cancelCrossfade()
            scheduleCrossfadeTick()
            if (isPlaying) {
                isReconnecting = false
                reconnectAttempts = 0
                mainHandler.postDelayed(periodicSave, SAVE_INTERVAL_MS)
            } else {
                saveQueue()
            }
        }

        override fun onMediaItemTransition(mediaItem: ExoMediaItem?, reason: Int) {
            val item = mediaItem?.localConfiguration?.tag as? MediaItem
            if (item != null) {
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
            }
            // Переход на другой элемент отменяет переподключение к предыдущему потоку
            cancelReconnect()
            // Ручной переход во время кроссфейда обрывает его; автопереход самого кроссфейда — нет
            val ownStep = crossfadeAdvancing ||
                (fading && android.os.SystemClock.elapsedRealtime() - fadeStartedAt < 300L)
            if (!ownStep && (fading || tailPlayer != null)) cancelCrossfade()
            saveQueue()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) return
            // Пауза не от пользователя — главный подозреваемый, когда «радио само выключилось»
            val why = when (reason) {
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS -> "забрал звук: звонок или другое приложение"
                Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY -> "отключились наушники или Bluetooth"
                Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE -> "пауза с гарнитуры, часов или шторки"
                Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM -> "конец элемента"
                else -> "пауза"
            }
            logEvent(PlaybackLog.Kind.PAUSE, why)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_BUFFERING -> if (wasReady && player.playWhenReady && stallStartedAt == 0L) {
                    stallStartedAt = now()
                    logEvent(PlaybackLog.Kind.STALL, "поток прервался, буферизация • ${networkLabel()}")
                }
                Player.STATE_READY -> {
                    if (!wasReady) {
                        wasReady = true
                        logEvent(PlaybackLog.Kind.READY, "старт за ${PlaybackLog.formatDuration(now() - itemStartedAt)}")
                    } else if (stallStartedAt != 0L) {
                        logEvent(PlaybackLog.Kind.RESUME, "звук вернулся через ${PlaybackLog.formatDuration(now() - stallStartedAt)}")
                    }
                    stallStartedAt = 0L
                }
                Player.STATE_ENDED -> if (currentItem?.isStream == true) {
                    logEvent(PlaybackLog.Kind.ENDED, "сервер закрыл поток • ${networkLabel()}")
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
            logEvent(PlaybackLog.Kind.ERROR, listOf(error.errorCodeName, cause, networkLabel()).filter { it.isNotBlank() }.joinToString(" • "))
            wasReady = false
            stallStartedAt = 0L
            itemStartedAt = now()
            if (item?.isStream == true && scheduleStreamReconnect()) {
                notifyListener()
                return
            }
            notifyError("Ошибка воспроизведения: ${error.errorCodeName}")
            // Битый файл не должен останавливать всю очередь: переходим к следующему треку
            if (item != null && !item.isStream && player.hasNextMediaItem()) {
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            dspEngine.attachToSession(audioSessionId)
        }
    }

    override fun onCreate() {
        super.onCreate()
        dspEngine = AudioDspEngine(this)
        playbackLog = PlaybackLog.fromJson(getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_LOG, null))

        // Профессиональный эквалайзер KOLIR встроен в звуковой тракт ExoPlayer
        val eqProcessor = KolirEqAudioProcessor(dspEngine.dsp)
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(eqProcessor))
                .build()
        }

        // Сеть для потоков: разрешаем переход http ↔ https при редиректе (многие станции так делают,
        // а по умолчанию ExoPlayer такой редирект считает ошибкой), даём мобильной сети больше времени
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
            .setUserAgent("KOLIR-Player/1.4 (Android)")
        val dataSourceFactory = DefaultDataSource.Factory(this, httpFactory)

        player = ExoPlayer.Builder(this, renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus= */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player.repeatMode = Player.REPEAT_MODE_ALL
        crossfadeSec = Crossfade.clampSec(
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_CROSSFADE, Crossfade.DEFAULT_SEC)
        )
        player.addListener(playerListener)

        mediaSession = MediaSession.Builder(this, player).build()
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

    override fun onDestroy() {
        saveQueue()
        cancelReconnect()
        mainHandler.removeCallbacks(periodicSave)
        mainHandler.removeCallbacks(crossfadeTick)
        mainHandler.removeCallbacks(logSave)
        saveLog()
        runCatching {
            (getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager)
                .unregisterNetworkCallback(networkCallback)
        }
        releaseTail()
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
        if (player.isPlaying) pause() else resume()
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
        // stop() переводит плеер в IDLE: Media3 убирает шторку и снимает foreground
        player.stop()
        notifyListener()
        stopSelf()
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
        if (item.isStream && item.uriString.contains(".m3u8", ignoreCase = true)) {
            builder.setMimeType(MimeTypes.APPLICATION_M3U8)
        }
        return builder.build()
    }

    /**
     * Планирует повторное подключение к оборвавшемуся потоку с нарастающей задержкой.
     * Возвращает false, если попытки исчерпаны.
     */
    private fun scheduleStreamReconnect(): Boolean {
        val key = currentItem?.key ?: return false
        if (reconnectAttempts >= MAX_STREAM_RECONNECTS) {
            isReconnecting = false
            reconnectAttempts = 0
            notifyError("Поток недоступен: попытки переподключения исчерпаны")
            logEvent(PlaybackLog.Kind.GIVE_UP, "$MAX_STREAM_RECONNECTS попыток (~10 мин) без звука • ${networkLabel()}")
            return false
        }
        val delayMs = SpectrumMath.reconnectDelayMs(reconnectAttempts)
        reconnectAttempts++
        isReconnecting = true
        pendingReconnect?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            pendingReconnect = null
            if (isReconnecting && currentItem?.key == key) {
                // Для живого потока начинаем с «живой» точки, а не с места обрыва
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
        isReconnecting = false
        reconnectAttempts = 0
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
