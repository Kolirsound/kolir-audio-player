// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.util.UnstableApi
import com.google.common.collect.ImmutableList
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** Эквалайзер в той же цепочке, в которой его вызывает ExoPlayer. */
@OptIn(UnstableApi::class)
class KolirEqAudioProcessorTest {

    private val stereo = AudioFormat(48000, 2, C.ENCODING_PCM_FLOAT)
    private val mono = AudioFormat(44100, 1, C.ENCODING_PCM_FLOAT)
    private val pipeline = AudioProcessingPipeline(
        ImmutableList.of(KolirEqAudioProcessor(ProEqDsp().apply { setSettings(ProEqSettings.flat()) }))
    )

    private fun tone(samples: Int) = FloatArray(samples) { (0.5 * sin(2 * PI * 0.013 * it + 1.0)).toFloat() }

    private fun drain(out: MutableList<Float>) {
        while (true) {
            val b = pipeline.output
            if (!b.hasRemaining()) return
            while (b.hasRemaining()) out += b.getFloat()
        }
    }

    private fun play(samples: FloatArray, chunk: Int, beforeEnd: () -> Unit = {}): List<Float> {
        val out = ArrayList<Float>()
        samples.asList().chunked(chunk).forEach { part ->
            val input = ByteBuffer.allocateDirect(part.size * 4).order(ByteOrder.nativeOrder())
            part.forEach { input.putFloat(it) }
            input.flip()
            while (input.hasRemaining()) {
                pipeline.queueInput(input)
                drain(out)
            }
        }
        beforeEnd()
        pipeline.queueEndOfStream()
        while (!pipeline.isEnded) drain(out)
        return out
    }

    private fun assertSame(expected: FloatArray, actual: List<Float>) {
        assertEquals("число сэмплов", expected.size, actual.size)
        expected.forEachIndexed { i, v -> assertEquals("сэмпл $i", v, actual[i], 1e-4f) }
    }

    /** Лимитер задерживает звук на 2 мс: конец трека не должен теряться, а начало — заменяться тишиной. */
    @Test
    fun trackKeepsItsLastMillisecondsAndStartsWithoutSilence() {
        pipeline.configure(stereo)
        pipeline.flush()
        val track = tone(48000 / 5 * 2)
        assertSame(track, play(track, chunk = 1024))
    }

    @Test
    fun trackShorterThanLimiterDelayIsNotLost() {
        pipeline.configure(stereo)
        pipeline.flush()
        val track = tone(60)
        assertSame(track, play(track, chunk = 20))
    }

    /** ExoPlayer сообщает формат следующего трека раньше, чем доиграл хвост текущего. */
    @Test
    fun nextTrackFormatDoesNotCutTheCurrentOne() {
        pipeline.configure(stereo)
        pipeline.flush()
        val first = tone(9600)
        assertSame(first, play(first, chunk = 1024) { pipeline.configure(mono) })
        pipeline.flush()
        val second = tone(4410)
        assertSame(second, play(second, chunk = 512))
    }

    @Test
    fun seekStartsCleanFromTheNewPlace() {
        pipeline.configure(stereo)
        pipeline.flush()
        val input = ByteBuffer.allocateDirect(4096).order(ByteOrder.nativeOrder())
        tone(1024).forEach { input.putFloat(it) }
        input.flip()
        pipeline.queueInput(input)
        pipeline.flush()
        val track = tone(4800)
        assertSame(track, play(track, chunk = 1024))
    }
}
