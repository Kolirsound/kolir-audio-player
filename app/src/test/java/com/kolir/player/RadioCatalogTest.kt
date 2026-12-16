// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class RadioCatalogTest {

    private val sample = """
        [
          {"stationuuid":"u1","name":" Deep FM ","url":"http://a/1","url_resolved":"https://a/1.mp3",
           "country":"Ukraine","tags":"deep house,house,lounge,chill","codec":"MP3","bitrate":128,"favicon":"https://a/logo.png"},
          {"stationuuid":"u1","name":"Duplicate","url_resolved":"https://a/dup"},
          {"stationuuid":"u2","name":"Broken","url":"","url_resolved":""},
          {"stationuuid":"u3","name":"","url":"http://b/2","url_resolved":"","favicon":"data:xx","bitrate":0,"codec":"AAC"}
        ]
    """.trimIndent()

    @Test
    fun parseFiltersBrokenAndDuplicates() {
        val list = RadioCatalog.parseStations(sample)
        assertEquals(listOf("u1", "u3"), list.map { it.uuid })
        val deep = list[0]
        assertEquals("Deep FM", deep.name)
        assertEquals("https://a/1.mp3", deep.streamUrl)
        assertEquals("Ukraine • deep house, house, lounge • MP3 128 kbps", deep.subtitle)
        val noName = list[1]
        assertEquals("Без названия", noName.name)
        assertEquals("http://b/2", noName.streamUrl)
        assertNull(noName.faviconUrl)
    }

    @Test
    fun stationBecomesStreamItem() {
        val item = RadioCatalog.parseStations(sample)[0].toMediaItem()
        assertTrue(item.isStream)
        assertEquals("https://a/1.mp3", item.uriString)
        assertEquals("https://a/logo.png", item.artUriString)
    }

    @Test
    fun pathsEncodeQuery() {
        assertTrue(RadioCatalog.searchPath("drum & bass").contains("name=drum+%26+bass"))
        assertTrue(RadioCatalog.searchPath("  ").startsWith("/json/stations/search?limit="))
        assertTrue(RadioCatalog.tagPath("deep house").startsWith("/json/stations/bytag/deep%20house?"))
    }

    @Test
    fun fallsBackToNextMirror() {
        val calls = mutableListOf<String>()
        val catalog = RadioCatalog(listOf("https://m1", "https://m2")) { url ->
            calls += url
            if (url.startsWith("https://m1")) error("down") else sample
        }
        assertEquals(2, catalog.search("deep").size)
        assertEquals(2, calls.size)
    }

    @Test
    fun allMirrorsDownThrows() {
        val catalog = RadioCatalog(listOf("https://m1")) { error("down") }
        try {
            catalog.search("x")
            fail("ожидалось исключение")
        } catch (e: IllegalStateException) {
            assertEquals("Каталог радио недоступен", e.message)
        }
    }
}
