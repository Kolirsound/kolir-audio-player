// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Встраивает [ProEqDsp] в звуковой тракт ExoPlayer. Обработка идёт в приложении до AudioTrack,
 * поэтому эквалайзер звучит одинаково на любом телефоне, не зависит от системных эффектов
 * и его хватает на 16-бит и float PCM.
 *
 * Лимитер задерживает звук на [ProEqDsp.latencyFrames]. Эта задержка здесь скрыта: первые пустые кадры
 * отбрасываются, а конец трека дочитывается из лимитера. Поэтому на выходе ровно столько кадров, сколько
 * на входе, и треки без паузы стыкуются без щелчка.
 */
@OptIn(UnstableApi::class)
class KolirEqAudioProcessor(val dsp: ProEqDsp) : BaseAudioProcessor() {

    private var floatBuf = FloatArray(0)
    private var shortBuf = ShortArray(0)

    /** Формат, на который настроен [dsp]: он меняется позже, чем ExoPlayer сообщает о новом. */
    private var dspFormat = AudioProcessor.AudioFormat.NOT_SET
    /** Сколько ещё кадров задержки отбросить с начала. */
    private var skipFrames = 0
    /** Вход закончился, но в лимитере остались последние кадры. */
    private var tailPending = false

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.channelCount !in 1..8) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        // Сам dsp перенастраивается в onFlush: сейчас в нём ещё доигрывает предыдущий трек
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return
        val channels = inputAudioFormat.channelCount
        val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val bytesPerSample = if (isFloat) 4 else 2
        val samples = remaining / bytesPerSample
        val frames = samples / channels
        val usable = frames * channels
        if (floatBuf.size < usable) floatBuf = FloatArray(usable)

        // PCM в тракте ExoPlayer лежит в порядке байт устройства
        val originalOrder = inputBuffer.order()
        inputBuffer.order(ByteOrder.nativeOrder())
        // Весь буфер одним чтением: по одному отсчёту это 96 000 вызовов в секунду
        if (isFloat) {
            inputBuffer.asFloatBuffer().get(floatBuf, 0, usable)
        } else {
            if (shortBuf.size < usable) shortBuf = ShortArray(usable)
            inputBuffer.asShortBuffer().get(shortBuf, 0, usable)
            for (i in 0 until usable) floatBuf[i] = shortBuf[i] / 32768f
        }
        // Хвост неполного кадра (на практике не бывает) просто пропускаем
        inputBuffer.position(inputBuffer.limit())
        inputBuffer.order(originalOrder)

        processAndOutput(frames)
    }

    /** Обрабатывает [frames] кадров из [floatBuf] и отдаёт их, кроме кадров начальной задержки. */
    private fun processAndOutput(frames: Int) {
        dsp.process(floatBuf, frames)
        val skipped = minOf(skipFrames, frames)
        skipFrames -= skipped
        if (skipped == frames) return

        val channels = inputAudioFormat.channelCount
        val isFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val from = skipped * channels
        val count = (frames - skipped) * channels
        val bytes = count * (if (isFloat) 4 else 2)
        val out = replaceOutputBuffer(bytes)
        if (isFloat) {
            out.asFloatBuffer().put(floatBuf, from, count)
        } else {
            if (shortBuf.size < count) shortBuf = ShortArray(count)
            for (i in 0 until count) {
                val v = (floatBuf[from + i] * 32767f).toInt()
                shortBuf[i] = (if (v > 32767) 32767 else if (v < -32768) -32768 else v).toShort()
            }
            out.asShortBuffer().put(shortBuf, 0, count)
        }
        out.position(bytes)
        out.flip()
    }

    override fun onQueueEndOfStream() {
        tailPending = true
    }

    /**
     * Хвост отдаётся здесь, а не в [onQueueEndOfStream]: к этому моменту прежний буфер уже прочитан
     * и его можно занять (так же устроен TrimmingAudioProcessor в Media3).
     */
    override fun getOutput(): ByteBuffer {
        if (tailPending && super.isEnded()) {
            tailPending = false
            val frames = dsp.latencyFrames
            val samples = frames * inputAudioFormat.channelCount
            if (floatBuf.size < samples) floatBuf = FloatArray(samples)
            floatBuf.fill(0f, 0, samples)
            processAndOutput(frames)
        }
        return super.getOutput()
    }

    override fun isEnded(): Boolean = !tailPending && super.isEnded()

    override fun onFlush() {
        // Перемотка или смена трека: память фильтров и задержка лимитера очищаются
        if (inputAudioFormat != dspFormat) {
            dspFormat = inputAudioFormat
            dsp.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        } else {
            dsp.reset()
        }
        skipFrames = dsp.latencyFrames
        tailPending = false
    }

    override fun onReset() {
        dsp.reset()
        dspFormat = AudioProcessor.AudioFormat.NOT_SET
        skipFrames = 0
        tailPending = false
    }
}
