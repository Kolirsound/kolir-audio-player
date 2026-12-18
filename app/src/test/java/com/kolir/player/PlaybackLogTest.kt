// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

class PlaybackLogTest {

    private val utc = SimpleDateFormat("HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }

    @Test
    fun keepsOnlyLatestEntries() {
        val log = PlaybackLog(capacity = 3)
        for (i in 1..5) log.add(i * 1000L, PlaybackLog.Kind.STALL, "R$i")
        assertEquals(listOf("R3", "R4", "R5"), log.all().map { it.title })
    }

    @Test
    fun roundTripsThroughJsonAndSkipsJunk() {
        val log = PlaybackLog()
        log.add(1000, PlaybackLog.Kind.PLAY, "Radio", "host • Wi-Fi")
        log.add(2000, PlaybackLog.Kind.ERROR, "Radio", "ERROR_CODE_IO_NETWORK_CONNECTION_FAILED")
        val back = PlaybackLog.fromJson(log.toJson())
        assertEquals(log.all(), back.all())
        assertEquals(0, PlaybackLog.fromJson("not json").size)
        assertEquals(1, PlaybackLog.fromJson("""[{"t":1,"k":"NOPE"},{"t":2,"k":"PAUSE","n":"x","d":""}]""").size)
        assertEquals(0, PlaybackLog.fromJson(null).size)
    }

    @Test
    fun textIsNewestFirst() {
        val log = PlaybackLog()
        assertTrue(log.toText(utc).startsWith("Журнал пуст"))
        log.add(0, PlaybackLog.Kind.PLAY, "Deep FM", "deep.fm • Wi-Fi")
        log.add(65_000, PlaybackLog.Kind.STALL, "Deep FM")
        assertEquals(
            "00:01:05  БУФЕР  Deep FM\n00:00:00  СТАРТ  Deep FM — deep.fm • Wi-Fi",
            log.toText(utc)
        )
    }

    @Test
    fun countsRecentProblems() {
        val log = PlaybackLog()
        log.add(1_000, PlaybackLog.Kind.STALL, "a")
        log.add(50_000, PlaybackLog.Kind.STALL, "a")
        log.add(55_000, PlaybackLog.Kind.ERROR, "a")
        log.add(56_000, PlaybackLog.Kind.RECONNECT, "a")
        assertEquals(1, log.countSince(60_000, 20_000, PlaybackLog.Kind.STALL))
        assertEquals(2, log.countSince(60_000, 20_000, PlaybackLog.Kind.ERROR, PlaybackLog.Kind.RECONNECT))
    }

    @Test
    fun hostHidesPathAndTokens() {
        assertEquals("stream.example.com:8000", PlaybackLog.hostOf("https://stream.example.com:8000/live.mp3?token=secret"))
        assertEquals("p.supabase.co", PlaybackLog.hostOf("https://p.supabase.co/storage/v1/object/sign/audio/x?token=t"))
        assertEquals("h", PlaybackLog.hostOf("http://user:pw@h/x"))
    }

    @Test
    fun formatsDurations() {
        assertEquals("450 мс", PlaybackLog.formatDuration(450))
        assertEquals("2.5 с", PlaybackLog.formatDuration(2500))
        assertEquals("2 мин 5 с", PlaybackLog.formatDuration(125_000))
    }
}
