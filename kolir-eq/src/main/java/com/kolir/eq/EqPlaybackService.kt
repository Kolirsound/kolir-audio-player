// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.eq

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.kolir.player.EqDeviceWatcher
import com.kolir.player.EqProfileCodec
import com.kolir.player.EqProfileResolver
import com.kolir.player.EqResolution
import com.kolir.player.KolirEqAudioProcessor
import com.kolir.player.ProEqDsp
import com.kolir.player.ProEqSettings

/**
 * Плеер и эквалайзер KOLIR EQ. Живут в сервисе, а не в экране, поэтому музыка не обрывается
 * при повороте и играет с погашенным экраном. ExoPlayer сам уступает звук звонкам
 * и ставит паузу при отключении наушников.
 */
@OptIn(UnstableApi::class)
class EqPlaybackService : MediaSessionService() {

    companion object {
        private const val PREFS = "kolir_eq_prefs"
        private const val KEY_PROFILES = "device_profiles"
        private const val KEY_MANUAL = "manual_settings"
        private const val KEY_URI = "last_uri"
        private const val KEY_POSITION = "last_position"
    }

    inner class LocalBinder : Binder() {
        val service: EqPlaybackService get() = this@EqPlaybackService
    }

    private val binder = LocalBinder()
    private val dsp = ProEqDsp()
    private val defaultEq: ProEqSettings = ProEqSettings.PRESETS.first { it.first == "CLUB 128" }.second
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private var profiles: Map<String, ProEqSettings> = emptyMap()
    private var manual: ProEqSettings? = null

    private lateinit var player: ExoPlayer
    private lateinit var watcher: EqDeviceWatcher
    private var session: MediaSession? = null

    /** Экран подписывается, пока открыт. */
    var onChanged: (() -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    var deviceKey: String? = null
        private set
    lateinit var resolution: EqResolution
        private set

    /** Нажата «Игра»: true и во время загрузки файла. */
    val playRequested: Boolean
        get() = player.playWhenReady && player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE

    val hasFile: Boolean
        get() = player.mediaItemCount > 0

    val fileName: String?
        get() = player.currentMediaItem?.mediaMetadata?.title?.toString()

    override fun onCreate() {
        super.onCreate()
        profiles = EqProfileCodec.decode(prefs.getString(KEY_PROFILES, null))
        manual = ProEqSettings.fromJson(prefs.getString(KEY_MANUAL, null))

        player = ExoPlayer.Builder(this, renderersFactory())
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                /* handleAudioFocus= */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                onChanged?.invoke()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) savePosition()
            }

            override fun onPlayerError(error: PlaybackException) {
                onError?.invoke("Файл не играет: ${error.errorCodeName}")
            }
        })

        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, EqActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        // Экран подключается напрямую, без контроллера Media3, поэтому сессию добавляем сами:
        // иначе не будет ни уведомления, ни работы в фоне
        session = MediaSession.Builder(this, player).setSessionActivity(openApp).build().also { addSession(it) }

        restoreFile()
        applyResolution()
        watcher = EqDeviceWatcher(this) { key ->
            deviceKey = key
            applyResolution()
        }
        watcher.start()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onBind(intent: Intent?): IBinder? =
        if (intent?.action == null) binder else super.onBind(intent)

    override fun onDestroy() {
        savePosition()
        watcher.stop()
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    private fun renderersFactory() = object : DefaultRenderersFactory(this) {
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

    // ==================== ФАЙЛ ====================

    fun open(uri: Uri) {
        player.setMediaItem(itemFor(uri))
        player.prepare()
        player.play()
        prefs.edit().putString(KEY_URI, uri.toString()).putLong(KEY_POSITION, 0L).apply()
    }

    fun togglePlay() {
        if (playRequested) {
            player.pause()
            return
        }
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
        player.play()
    }

    private fun itemFor(uri: Uri): MediaItem = MediaItem.Builder()
        .setUri(uri)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(displayName(uri)).build())
        .build()

    private fun displayName(uri: Uri): String {
        val name = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull()
        return name ?: uri.lastPathSegment ?: "файл"
    }

    /** Возвращает последний файл на то же место, но не запускает его сам. */
    private fun restoreFile() {
        val uri = prefs.getString(KEY_URI, null)?.let(Uri::parse) ?: return
        player.setMediaItem(itemFor(uri), prefs.getLong(KEY_POSITION, 0L))
    }

    private fun savePosition() {
        if (hasFile) prefs.edit().putLong(KEY_POSITION, player.currentPosition.coerceAtLeast(0L)).apply()
    }

    // ==================== ВЫБОР НАСТРОЕК ====================

    /** Применяет настройки по приоритету: ручной выбор, профиль устройства, по умолчанию. */
    private fun applyResolution() {
        resolution = EqProfileResolver(profiles, defaultEq).resolve(deviceKey, manual)
        dsp.setSettings(resolution.settings)
        onChanged?.invoke()
    }

    fun choosePreset(settings: ProEqSettings) {
        manual = settings
        prefs.edit().putString(KEY_MANUAL, settings.toJson()).apply()
        applyResolution()
    }

    /** Возвращает false, если устройство вывода не определено. */
    fun saveForDevice(): Boolean {
        val key = deviceKey ?: return false
        val clean = resolution.settings.copy(
            bypass = false,
            autoLayerDb = List(ProEqSettings.AUTO_LAYER_FREQS.size) { 0f }
        )
        profiles = profiles + (key to clean)
        manual = null
        prefs.edit()
            .putString(KEY_PROFILES, EqProfileCodec.encode(profiles))
            .remove(KEY_MANUAL)
            .apply()
        applyResolution()
        return true
    }

    fun resetToProfile() {
        manual = null
        prefs.edit().remove(KEY_MANUAL).apply()
        applyResolution()
    }
}
