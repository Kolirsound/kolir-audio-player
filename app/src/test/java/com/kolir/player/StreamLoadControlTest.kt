// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import androidx.media3.common.C
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.media3.common.MediaItem as ExoMediaItem

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StreamLoadControlTest {

    private fun starts(
        c: StreamLoadControl, bufferedSec: Double, stream: Boolean = true, rebuffering: Boolean = false, liveOffsetSec: Int? = null
    ): Boolean {
        val item = ExoMediaItem.Builder().setUri("http://x/y").setTag(MediaItem(1, "", "", "http://x/y", 0, stream)).build()
        c.onPrepared(PlayerId.UNSET)
        val timeline = SinglePeriodTimeline(C.TIME_UNSET, false, true, false, null, item)
        return c.shouldStartPlayback(
            LoadControl.Parameters(
                PlayerId.UNSET, timeline, MediaPeriodId(timeline.getUidOfPeriod(0)), 0L,
                (bufferedSec * 1_000_000).toLong(), 1f, true, rebuffering,
                liveOffsetSec?.let { it * 1_000_000L } ?: C.TIME_UNSET, C.TIME_UNSET
            )
        )
    }

    @Test
    fun streamWaitsForTheReserveAndFilesDoNot() {
        val c = StreamLoadControl().apply { mode = BufferMode.S30 }
        assertFalse(starts(c, 29.0))
        assertTrue(starts(c, 30.0))
        assertTrue(starts(c, 3.0, stream = false))
    }

    @Test
    fun normalModeStartsAsBefore() {
        val c = StreamLoadControl()
        assertFalse(starts(c, 2.0))
        assertTrue(starts(c, 2.5))
        assertFalse(starts(c, 4.0, rebuffering = true))
    }

    @Test
    fun soundReturnsSoonerAfterADrop() {
        val c = StreamLoadControl().apply { mode = BufferMode.S60 }
        assertTrue(starts(c, 10.0, rebuffering = true))
        c.recovering = true
        assertTrue(starts(c, 10.0))
        assertFalse(starts(c, 9.0))
    }

    @Test
    fun hlsWindowShorterThanTheReserveStillPlays() {
        val c = StreamLoadControl().apply { mode = BufferMode.S60 }
        assertTrue(starts(c, 9.0, liveOffsetSec = 18))
    }
}
