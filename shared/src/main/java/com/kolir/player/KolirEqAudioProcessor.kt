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
 */
@OptIn(UnstableApi::class)
class KolirEqAudioProcessor(val dsp: ProEqDsp) : BaseAudioProcessor() {

    private var floatBuf = FloatArray(0)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val enc = inputAudioFormat.encoding
        if (enc != C.ENCODING_PCM_16BIT && enc != C.ENCODING_PCM_FLOAT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        if (inputAudioFormat.channelCount !in 1..8) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        dsp.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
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
        if (isFloat) {
            for (i in 0 until usable) floatBuf[i] = inputBuffer.getFloat()
        } else {
            for (i in 0 until usable) floatBuf[i] = inputBuffer.getShort() / 32768f
        }
        // Хвост неполного кадра (на практике не бывает) просто пропускаем
        inputBuffer.position(inputBuffer.limit())
        inputBuffer.order(originalOrder)

        dsp.process(floatBuf, frames)

        val out = replaceOutputBuffer(usable * bytesPerSample)
        if (isFloat) {
            for (i in 0 until usable) out.putFloat(floatBuf[i])
        } else {
            for (i in 0 until usable) {
                val v = (floatBuf[i] * 32767f).toInt().coerceIn(-32768, 32767)
                out.putShort(v.toShort())
            }
        }
        out.flip()
    }

    override fun onFlush() {
        // Перемотка или смена трека: память фильтров и задержка лимитера очищаются
        dsp.reset()
    }

    override fun onReset() {
        dsp.reset()
    }
}
