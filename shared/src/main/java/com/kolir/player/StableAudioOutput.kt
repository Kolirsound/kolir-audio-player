// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.content.Context
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.lang.ref.WeakReference

/**
 * Звуковые дорожки ExoPlayer с запасом из [SoundReserve].
 *
 * Media3 выбирает буфер один раз, при создании дорожки: 250–750 мс по тому выходу, который был тогда.
 * Здесь дорожка создаётся с местом под самый большой запас, а рабочий размер можно менять на ходу,
 * не прерывая звук: когда подключили наушники или телефон начал не успевать.
 */
@OptIn(UnstableApi::class)
class StableAudioOutput(
    private val reserve: SoundReserve,
    private val create: (AudioTrackConfig, AudioAttributes, Int, Context?) -> AudioTrack =
        DefaultAudioSink.AudioTrackProvider.DEFAULT::getAudioTrack,
    private val resize: (AudioTrack, Int) -> Unit = { track, frames -> track.setBufferSizeInFrames(frames) }
) : DefaultAudioSink.AudioTrackBufferSizeProvider, DefaultAudioSink.AudioTrackProvider {

    companion object {
        /** На слабых телефонах у приложения около 1 МБ на все дорожки: должны поместиться две (кроссфейд). */
        const val MAX_BYTES = 400_000
        /** Если телефон не дал большой буфер, просим поменьше. */
        private val FALLBACK_MS = listOf(500, 250)
        /** Android включает звук, когда рабочий буфер заполнен: сначала он короткий, чтобы PLAY срабатывал сразу. */
        const val GROW_AFTER_MS = 1_000L
    }

    private val tracks = ArrayList<WeakReference<AudioTrack>>()
    private val handler = Handler(Looper.getMainLooper())
    private val grow = Runnable { apply() }

    @Volatile
    private var quick = false

    override fun getBufferSizeInBytes(
        minBufferSizeInBytes: Int,
        encoding: Int,
        outputMode: Int,
        pcmFrameSize: Int,
        sampleRate: Int,
        bitrate: Int,
        maxAudioTrackPlaybackSpeed: Double
    ): Int {
        val usual = DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT.getBufferSizeInBytes(
            minBufferSizeInBytes, encoding, outputMode, pcmFrameSize, sampleRate, bitrate, maxAudioTrackPlaybackSpeed
        )
        if (outputMode != DefaultAudioSink.OUTPUT_MODE_PCM) return usual
        val room = minOf(bytes(SoundReserve.MAX_MS, sampleRate, pcmFrameSize), MAX_BYTES)
        return maxOf(usual, room / pcmFrameSize * pcmFrameSize)
    }

    override fun getAudioTrack(
        config: AudioTrackConfig,
        attributes: AudioAttributes,
        audioSessionId: Int,
        context: Context?
    ): AudioTrack {
        if (!Util.isEncodingLinearPcm(config.encoding) || config.offload || config.tunneling) {
            return create(config, attributes, audioSessionId, context)
        }
        val track = open(config, attributes, audioSessionId, context)
        fit(track, reserve.targetMs(quick = true))
        synchronized(tracks) { tracks += WeakReference(track) }
        handler.removeCallbacks(grow)
        handler.postDelayed(grow, GROW_AFTER_MS)
        return track
    }

    private fun open(config: AudioTrackConfig, attributes: AudioAttributes, session: Int, context: Context?): AudioTrack {
        val frame = Util.getPcmFrameSize(config.encoding, Integer.bitCount(config.channelConfig))
        val smaller = FALLBACK_MS.map { bytes(it, config.sampleRate, frame) }.filter { it < config.bufferSize }
        for (size in listOf(config.bufferSize) + smaller) {
            val track = runCatching { create(config.withBuffer(size), attributes, session, context) }.getOrNull()
            if (track?.state == AudioTrack.STATE_INITIALIZED) return track
            track?.release()
        }
        // Не вышло и с маленьким буфером: ошибку разберёт сам Media3
        return create(config, attributes, session, context)
    }

    /** Подгоняет уже играющие дорожки под нужный сейчас запас. */
    fun apply(quick: Boolean = this.quick) {
        this.quick = quick
        synchronized(tracks) {
            tracks.removeAll { it.get()?.state != AudioTrack.STATE_INITIALIZED }
            tracks.forEach { ref -> ref.get()?.let { fit(it, reserve.targetMs(quick)) } }
        }
    }

    private fun fit(track: AudioTrack, ms: Int) {
        val frames = (track.sampleRate.toLong() * ms / 1000).toInt()
        // Плеер закрывает дорожки в другом потоке и мог успеть раньше нас
        runCatching { resize(track, frames) }
    }

    private fun bytes(ms: Int, sampleRate: Int, frame: Int) = (sampleRate.toLong() * ms / 1000 * frame).toInt()

    private fun AudioTrackConfig.withBuffer(bytes: Int) =
        AudioTrackConfig(encoding, sampleRate, channelConfig, tunneling, offload, bytes)
}
