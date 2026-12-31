// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamLinkTest {

    @Test
    fun findsLinkInsideSharedText() {
        assertEquals(
            "https://radio.example/live.mp3?x=1",
            StreamLink.extract("Послухай: https://radio.example/live.mp3?x=1.")
        )
        assertNull(StreamLink.extract("без ссылки"))
        assertNull(StreamLink.extract(null))
    }

    @Test
    fun servicePagesAreNotStreams() {
        assertTrue(StreamLink.isServicePage("https://www.youtube.com/watch?v=1"))
        assertTrue(StreamLink.isServicePage("https://open.spotify.com/track/1"))
        assertFalse(StreamLink.isServicePage("https://notspotify.com/live"))
        assertFalse(StreamLink.isServicePage("https://radio.example/spotify.com"))
    }

    @Test
    fun titleComesFromSubjectOrHost() {
        assertEquals("Kiss FM", StreamLink.titleFor("https://radio.example/live", " Kiss FM "))
        assertEquals("radio.example", StreamLink.titleFor("https://radio.example:8000/live", null))
        assertEquals("radio.example", StreamLink.titleFor("https://radio.example/live", "https://radio.example"))
    }

    @Test
    fun readsPlsAndM3uButLeavesHlsToPlayer() {
        assertTrue(StreamLink.isPlaylistFile("http://r.example/a.PLS?x=1"))
        assertTrue(StreamLink.isPlaylistFile("http://r.example/a.m3u"))
        assertFalse(StreamLink.isPlaylistFile("http://r.example/a.m3u8"))
        assertEquals(
            "http://r.example:8000/s",
            StreamLink.firstStream("[playlist]\r\nNumberOfEntries=1\r\nFile1=http://r.example:8000/s\r\nTitle1=R\r\n")
        )
        assertEquals("https://r.example/s", StreamLink.firstStream("#EXTM3U\n#EXTINF:-1,R\nhttps://r.example/s\n"))
        assertNull(StreamLink.firstStream("#EXTM3U\n#EXT-X-VERSION:3\nhttps://r.example/seg.ts"))
        assertNull(StreamLink.firstStream("пусто"))
    }
}
