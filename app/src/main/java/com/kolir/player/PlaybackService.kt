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
import androidx.media3.exoplayer.DefaultRenderersFactory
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

        /** Сколько раз подряд пытаемся переподключить оборвавшийся онлайн-поток. */
        const val MAX_STREAM_RECONNECTS = 5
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
            if (isPlaying) {
                isReconnecting = false
                reconnectAttempts = 0
                mainHandler.postDelayed(periodicSave, SAVE_INTERVAL_MS)
            } else {
                saveQueue()
            }
        }

        override fun onMediaItemTransition(mediaItem: ExoMediaItem?, reason: Int) {
            // Переход на другой элемент отменяет переподключение к предыдущему потоку
            cancelReconnect()
            saveQueue()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            // У живого потока «конец» означает обрыв соединения
            if (playbackState == Player.STATE_ENDED && currentItem?.isStream == true) {
                scheduleStreamReconnect()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            val item = currentItem
            Log.w(TAG, "Ошибка воспроизведения: ${error.errorCodeName}", error)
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

        player = ExoPlayer.Builder(this, renderersFactory)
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
        player.addListener(playerListener)

        mediaSession = MediaSession.Builder(this, player).build()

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
        player.removeMediaItem(index)
        saveQueue()
    }

    fun playQueueIndex(index: Int) {
        if (index !in 0 until player.mediaItemCount) return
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
        player.seekTo(positionMs.coerceAtLeast(0).toLong())
    }

    fun playNext() {
        if (player.mediaItemCount == 0) return
        cancelReconnect()
        player.seekToNextMediaItem()
        resume()
    }

    fun playPrevious() {
        if (player.mediaItemCount == 0) return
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
