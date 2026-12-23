// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultAllocator

/** Не даёт онлайн-потоку зазвучать, пока не накоплен запас [mode]. Файлы стартуют как обычно. */
@OptIn(UnstableApi::class)
class StreamLoadControl(
    private val allocator: DefaultAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
) : DefaultLoadControl(
    allocator,
    /* minBufferMs= */ BufferMode.MAX_BUFFER_MS,
    /* maxBufferMs= */ BufferMode.MAX_BUFFER_MS,
    /* bufferForPlaybackMs= */ 2_500,
    /* bufferForPlaybackAfterRebufferMs= */ 5_000,
    /* targetBufferBytes= */ TARGET_BYTES,
    /* prioritizeTimeOverSizeThresholds= */ false,
    /* backBufferDurationMs= */ 0,
    /* retainBackBufferFromKeyframe= */ false
) {
    // Пишет главный поток, читает поток воспроизведения
    @Volatile
    var mode: BufferMode = BufferMode.NORMAL

    /** Поток возвращается после обрыва: полный запас не ждём. */
    @Volatile
    var recovering: Boolean = false

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        if (!super.shouldStartPlayback(parameters)) return false
        val requiredMs = mode.startMs(isStream(parameters), recovering || parameters.rebuffering) ?: return true
        // Поток без сжатия упрётся в предел памяти раньше, чем во время: тогда играем с тем, что есть
        if (allocator.totalBytesAllocated >= TARGET_BYTES) return true
        val liveOffsetUs = parameters.targetLiveOffsetUs.takeIf { it != C.TIME_UNSET }
        return parameters.bufferedDurationUs >= BufferMode.capToLiveOffset(Util.msToUs(requiredMs), liveOffsetUs)
    }

    private fun isStream(p: LoadControl.Parameters): Boolean {
        if (p.timeline.isEmpty) return false
        val index = p.timeline.getPeriodByUid(p.mediaPeriodId.periodUid, Timeline.Period()).windowIndex
        val item = p.timeline.getWindow(index, Timeline.Window()).mediaItem.localConfiguration?.tag as? MediaItem
        return item?.isStream == true
    }

    private companion object {
        const val TARGET_BYTES = 24 * 1024 * 1024
    }
}
