// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.audio.AudioSink.AudioTrackConfig
import androidx.media3.exoplayer.audio.DefaultAudioSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StableAudioOutputTest {

    private val reserve = SoundReserve()
    private val resized = ArrayList<Int>()
    private val created = ArrayList<Int>()
    private var refuseAbove = Int.MAX_VALUE

    private val output = StableAudioOutput(
        reserve,
        create = { config, attributes, session, context ->
            created += config.bufferSize
            if (config.bufferSize > refuseAbove) throw UnsupportedOperationException("мало памяти")
            DefaultAudioSink.AudioTrackProvider.DEFAULT.getAudioTrack(config, attributes, session, context)
        },
        resize = { _, frames -> resized += frames }
    )

    private fun size(rate: Int, encoding: Int = C.ENCODING_PCM_16BIT, frame: Int = 4, min: Int = 8_000, mode: Int = DefaultAudioSink.OUTPUT_MODE_PCM) =
        output.getBufferSizeInBytes(min, encoding, mode, frame, rate, 128_000, 1.0)

    private fun track(rate: Int = 48_000): AudioTrack = output.getAudioTrack(
        AudioTrackConfig(C.ENCODING_PCM_16BIT, rate, AudioFormat.CHANNEL_OUT_STEREO, false, false, size(rate)),
        AudioAttributes.DEFAULT, 1, null
    )

    /** Места хватает на самый большой запас, но оно не съедает всю звуковую память слабого телефона. */
    @Test
    fun trackHasRoomForTheBiggestReserve() {
        assertEquals(2 * 44_100 * 4, size(44_100))
        assertEquals(2 * 48_000 * 4, size(48_000))
        val hiRes = size(96_000, C.ENCODING_PCM_FLOAT, frame = 8)
        assertTrue(hiRes <= StableAudioOutput.MAX_BYTES)
        assertEquals("целое число кадров", 0, hiRes % 8)
    }

    /** Сжатый звук наружу (HDMI и подобное) идёт по правилам Media3. */
    @Test
    fun encodedOutputIsLeftAlone() {
        val ours = size(48_000, C.ENCODING_AC3, frame = 1, mode = DefaultAudioSink.OUTPUT_MODE_PASSTHROUGH)
        val theirs = DefaultAudioSink.AudioTrackBufferSizeProvider.DEFAULT
            .getBufferSizeInBytes(8_000, C.ENCODING_AC3, DefaultAudioSink.OUTPUT_MODE_PASSTHROUGH, 1, 48_000, 128_000, 1.0)
        assertEquals(theirs, ours)
    }

    /** Наушники подключили посреди песни: запас вырастает у того звука, который уже играет. */
    @Test
    fun playingTrackGetsMoreWhenHeadphonesConnect() {
        val playing = track()
        assertEquals(listOf(24_000), resized)
        reserve.bluetooth = true
        output.apply()
        assertEquals(listOf(24_000, 48_000), resized)
        output.apply(quick = true)
        assertEquals(24_000, resized.last())
        assertEquals(AudioTrack.STATE_INITIALIZED, playing.state)
    }

    /** Android включает звук, когда рабочий буфер полон: сначала он короткий, иначе PLAY срабатывал бы с задержкой. */
    @Test
    fun soundStartsQuicklyAndReserveGrowsLater() {
        reserve.bluetooth = true
        track()
        assertEquals(listOf(24_000), resized)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(StableAudioOutput.GROW_AFTER_MS))
        assertEquals(listOf(24_000, 48_000), resized)
    }

    /** Телефон не дал большой буфер: играем с обычным, а не останавливаемся с ошибкой. */
    @Test
    fun smallPhoneStillPlays() {
        refuseAbove = 200_000
        assertEquals(AudioTrack.STATE_INITIALIZED, track().state)
        assertEquals(2, created.size)
        assertTrue(created.last() <= 200_000)
    }

    @Test
    fun releasedTrackIsForgotten() {
        track().release()
        resized.clear()
        output.apply()
        assertEquals(emptyList<Int>(), resized)
    }
}
