// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistFileTest {

    @Test
    fun parsesExtendedM3uWithTitlesAndDurations() {
        val text = "\uFEFF#EXTM3U\n#PLAYLIST:S1 · A7\n#EXTINF:98,KOLAB - Святвечір (інтро)\nkoliada-k01.mp3\n\n#EXTINF:230,KOLAB - Перша зірка\r\nkoliada-k02.mp3\r\nhttps://radio.example/live\n"
        val e = PlaylistFile.parse(text)
        assertEquals(3, e.size)
        assertEquals(PlaylistFile.Entry("koliada-k01.mp3", "KOLAB - Святвечір (інтро)", 98), e[0])
        assertEquals(230, e[1].durationSec)
        assertEquals(PlaylistFile.Entry("https://radio.example/live", null, 0), e[2])
    }

    @Test
    fun parsesPlainM3uAndNegativeDurations() {
        val e = PlaylistFile.parse("#EXTINF:-1,Радио\nhttp://a/b\nmusic/song.flac\n")
        assertEquals(listOf("http://a/b", "music/song.flac"), e.map { it.location })
        assertEquals(0, e[0].durationSec)
        assertNull(e[1].title)
    }

    @Test
    fun parsesPlsInNumberOrder() {
        val text = "[playlist]\nFile2=b.mp3\nTitle2=Two\nFile1=a.mp3\nTitle1=One\nLength1=61\nNumberOfEntries=2\nVersion=2\n"
        val e = PlaylistFile.parse(text)
        assertEquals(listOf("a.mp3", "b.mp3"), e.map { it.location })
        assertEquals(PlaylistFile.Entry("a.mp3", "One", 61), e[0])
    }

    @Test
    fun recognisesPlaylistsAndHls() {
        assertTrue(PlaylistFile.isPlaylistName("Koliada.M3U"))
        assertTrue(PlaylistFile.isPlaylistName("x.pls?dl=1"))
        assertFalse(PlaylistFile.isPlaylistName("song.mp3"))
        assertTrue(PlaylistFile.isPlaylistMime("audio/x-mpegurl"))
        assertTrue(PlaylistFile.isPlaylistMime("audio/x-scpls; charset=utf-8"))
        assertFalse(PlaylistFile.isPlaylistMime("audio/mpeg"))
        assertTrue(PlaylistFile.isHls("#EXTM3U\n#EXT-X-VERSION:3\nseg1.ts"))
        assertFalse(PlaylistFile.isHls("#EXTM3U\n#EXTINF:1,a\na.mp3"))
    }

    @Test
    fun resolvesPathsNextToThePlaylist() {
        assertEquals("/sdcard/Download/a.mp3", PlaylistFile.resolvePath("/sdcard/Download/list.m3u", "a.mp3"))
        assertEquals("/sdcard/Music/a.mp3", PlaylistFile.resolvePath("/sdcard/Download/list.m3u", "../Music/./a.mp3"))
        assertEquals("/storage/x.mp3", PlaylistFile.resolvePath(null, "file:///storage/x.mp3"))
        assertEquals("/sdcard/Download/sub/b.mp3", PlaylistFile.resolvePath("/sdcard/Download/list.m3u", "sub\\b.mp3"))
        assertNull(PlaylistFile.resolvePath(null, "a.mp3"))
        assertNull(PlaylistFile.resolvePath("/x/list.m3u", "https://a/b.mp3"))
    }

    @Test
    fun fileNameForLookupInTheLibrary() {
        assertEquals("koliada-k01.mp3", PlaylistFile.fileName("koliada-k01.mp3"))
        assertEquals("Перша зірка.mp3", PlaylistFile.fileName("C:\\Music\\%D0%9F%D0%B5%D1%80%D1%88%D0%B0%20%D0%B7%D1%96%D1%80%D0%BA%D0%B0.mp3"))
        assertEquals("a+b.mp3", PlaylistFile.fileName("/x/a+b.mp3"))
        assertEquals("Koliada", PlaylistFile.displayName("Koliada.m3u"))
        assertEquals("Открытый плейлист", PlaylistFile.displayName(null))
    }

    @Test
    fun upsertCreatesThenReplacesAPlaylist() {
        fun item(n: Int) = MediaItem(n.toLong(), "t$n", "a", "content://media/$n", 0, false)
        val p1 = Playlists.empty().upsert("file:1", "Коляда", listOf(item(1), item(2), item(1)))
        assertEquals(listOf("content://media/1", "content://media/2"), p1.byId("file:1")!!.items.map { it.key })
        val p2 = p1.upsert("file:1", "Коляда", listOf(item(3)))
        assertEquals(2, p2.all.size)
        assertEquals(listOf("content://media/3"), p2.byId("file:1")!!.items.map { it.key })
        assertEquals(p2, p2.upsert(Playlists.FAVORITES_ID, "x", listOf(item(9))))
    }
}
