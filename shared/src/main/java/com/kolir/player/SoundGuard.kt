// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink

/**
 * Ровный звук в наушниках, одинаково для плеера и KOLIR EQ:
 * запас готового звука, который растёт от обрывов ([SoundReserve], [StableAudioOutput]),
 * и продолжение музыки, когда Bluetooth пропал и вернулся ([BluetoothReturn]).
 *
 * Все методы вызываются из главного потока.
 */
@OptIn(UnstableApi::class)
class SoundGuard(context: Context, private val onEvent: (Event, String) -> Unit = { _, _ -> }) {

    enum class Event { DROPOUT, LOST, RETURNED }

    private companion object {
        const val PREFS = "kolir_sound_guard"
        const val KEY_LEVEL = "reserve_level"
        const val KEY_RESUME = "resume_after_bluetooth"
        const val BLUETOOTH = "bt:"
        /** Пока пропадала связь, плеер ещё играл в пустоту: возвращаемся немного назад. */
        const val REWIND_MS = 2_000L
        /** Столько после правки эквалайзера держим запас коротким. */
        const val QUICK_MS = 5_000L
        const val LOCK_MS = 10_000L
    }

    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())

    /** Телефон с погашенным экраном засыпает раньше, чем наушники успевают вернуться в строй. */
    private val wakeLock = (app.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KolirPlayer:bluetooth")
        .apply { setReferenceCounted(false) }

    private val reserve = SoundReserve(prefs.getInt(KEY_LEVEL, 0))
    private val output = StableAudioOutput(reserve)
    private val comeback = BluetoothReturn()
    private var player: ExoPlayer? = null

    private val quickEnd = Runnable { output.apply(quick = false) }
    private val comebackCheck = Runnable { continueAfterReturn() }

    /** Bluetooth-наушники или колонка, куда сейчас идёт звук. */
    var headphones: String? = null
        private set

    val reserveMs: Int
        get() = reserve.targetMs()

    /** Продолжать музыку, когда Bluetooth вернулся. */
    var resumeEnabled: Boolean
        get() = prefs.getBoolean(KEY_RESUME, true)
        set(value) {
            prefs.edit().putBoolean(KEY_RESUME, value).apply()
            if (!value) stopWaiting()
        }

    fun renderersFactory(context: Context, processor: AudioProcessor): DefaultRenderersFactory =
        object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(processor))
                .setAudioTrackBufferSizeProvider(output)
                .setAudioTrackProvider(output)
                .build()
        }

    fun attach(player: ExoPlayer) {
        this.player = player
        player.addListener(playerListener)
        player.addAnalyticsListener(underruns)
    }

    fun release() {
        player?.removeListener(playerListener)
        player?.removeAnalyticsListener(underruns)
        player = null
        handler.removeCallbacks(quickEnd)
        stopWaiting()
    }

    /** Ключ выхода из [EqDeviceWatcher]. */
    fun onDevice(key: String?) {
        headphones = key?.takeIf { it.startsWith(BLUETOOTH) }?.removePrefix(BLUETOOTH)
        reserve.disturbed(now())
        reserve.bluetooth = headphones != null
        output.apply()
        comeback.onOutput(now(), headphones)
        scheduleComeback()
    }

    /** Пользователь крутит эквалайзер: правку должно быть слышно быстро. */
    fun onEqualizerTouched() {
        output.apply(quick = true)
        handler.removeCallbacks(quickEnd)
        handler.postDelayed(quickEnd, QUICK_MS)
    }

    private fun stopWaiting() {
        comeback.cancel()
        handler.removeCallbacks(comebackCheck)
        if (wakeLock.isHeld) wakeLock.release()
    }

    private val playerListener = object : Player.Listener {
        override fun onEvents(p: Player, events: Player.Events) {
            if (events.containsAny(
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_MEDIA_ITEM_TRANSITION
                )
            ) reserve.disturbed(now())
        }

        /** Приходит и тогда, когда пауза уже стоит, а её нажал сам пользователь: значит, ждать не нужно. */
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY) onOutputLost()
            else stopWaiting()
        }
    }

    private val underruns = object : AnalyticsListener {
        override fun onAudioUnderrun(
            eventTime: AnalyticsListener.EventTime,
            bufferSize: Int,
            bufferSizeMs: Long,
            elapsedSinceLastFeedMs: Long
        ) {
            if (player?.isPlaying != true) return
            val result = reserve.dropout(now())
            if (result == SoundReserve.Dropout.IGNORED) return
            val grew = result == SoundReserve.Dropout.GREW
            if (grew) {
                prefs.edit().putInt(KEY_LEVEL, reserve.level).apply()
                output.apply()
            }
            onEvent(
                Event.DROPOUT,
                "телефон не подавал звук $elapsedSinceLastFeedMs мс, запас " +
                    (if (grew) "увеличен до " else "уже наибольший, ") + seconds(reserveMs)
            )
        }
    }

    private fun onOutputLost() {
        if (!comeback.onLost(now())) return
        val lost = "связь с «${comeback.awaited}» пропала"
        if (resumeEnabled) {
            onEvent(Event.LOST, "$lost, ждём до 5 минут")
            scheduleComeback()
        } else {
            comeback.cancel()
            onEvent(Event.LOST, lost)
        }
    }

    private fun scheduleComeback() {
        handler.removeCallbacks(comebackCheck)
        val delay = comeback.resumeIn(now()) ?: return
        wakeLock.acquire(LOCK_MS)
        handler.postDelayed(comebackCheck, delay)
    }

    private fun continueAfterReturn() {
        if (comeback.resumeIn(now()) != 0L) return scheduleComeback()
        stopWaiting()
        val p = player ?: return
        if (p.currentMediaItem == null) return
        // Идёт звонок, играет другое приложение или звук ушёл бы в динамик: молчим
        if (audio.mode != AudioManager.MODE_NORMAL || audio.isMusicActive || !musicGoesToBluetooth()) return
        if (p.isCurrentMediaItemSeekable && !p.isCurrentMediaItemLive) {
            p.seekTo((p.currentPosition - REWIND_MS).coerceAtLeast(0L))
        }
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
        onEvent(Event.RETURNED, "связь с «$headphones» вернулась, музыка продолжается")
    }

    /** У гарнитуры может остаться связь только для звонков: для музыки она не подходит. */
    private fun musicGoesToBluetooth() = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        .any { EqDeviceKey.isBluetoothMusic(it.type) }

    private fun now() = SystemClock.elapsedRealtime()

    private fun seconds(ms: Int) = "${ms / 1000},${ms % 1000 / 100} с"
}
