// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KolabRadioTest {

    private val showsJson = """
        [
          {"id":"a","title":"Deep night","description":"","starts_at":"2026-12-17T20:00:00+00:00",
           "ends_at":"2026-12-17T22:00:00+00:00","stream_url":"https://live.example/kolab","status":"scheduled",
           "host":{"display_name":"Kolir"}},
          {"id":"b","title":"Morning","description":"x","starts_at":"2026-12-18T08:00:00.123+00:00",
           "ends_at":"2026-12-18T09:00:00Z","stream_url":null,"status":"scheduled","host":null},
          {"id":"c","title":"Live now","starts_at":"2026-12-19T08:00:00+00:00",
           "ends_at":"2026-12-19T09:00:00+00:00","stream_url":"http://insecure","status":"live"},
          {"title":"no id"}
        ]
    """.trimIndent()

    @Test
    fun parsesTimes() {
        assertEquals(1_797_537_600_000L, KolabRadio.parseTime("2026-12-17T20:00:00+00:00"))
        assertEquals(1_797_537_600_000L, KolabRadio.parseTime("2026-12-17T20:00:00Z"))
        assertEquals(1_797_537_600_000L, KolabRadio.parseTime("2026-12-17T22:00:00.456+02:00"))
        assertEquals(1_797_537_600_000L, KolabRadio.parseTime("2026-12-17 20:00:00+00"))
        assertEquals(0L, KolabRadio.parseTime(""))
        assertEquals("2026-12-17T20:00:00Z", KolabRadio.formatIso(1_797_537_600_000L))
    }

    @Test
    fun parsesShowsAndSchedule() {
        val shows = KolabRadio.parseShows(showsJson)
        assertEquals(3, shows.size)
        assertEquals("Kolir", shows[0].host)
        assertEquals("KOLAB", shows[1].host)
        assertNull(shows[1].streamUrl)

        val during = KolabRadio.parseTime("2026-12-17T21:00:00Z")
        assertEquals(listOf("a", "c"), KolabRadio.onAir(shows, during).map { it.id })
        assertEquals(listOf("b"), KolabRadio.upcoming(shows, during).map { it.id })

        val item = shows[0].toMediaItem()!!
        assertTrue(item.isStream)
        assertEquals("https://live.example/kolab", item.uriString)
        // Только https: страница не должна играть открытый http-поток
        assertNull(shows[2].toMediaItem())
        assertNull(shows[1].toMediaItem())
    }

    @Test
    fun parsesSets() {
        val sets = KolabRadio.parseSets(
            """[{"id":"s1","title":"Set 1","audio_path":"u1/sets/a b.mp3","owner":{"display_name":"DJ"}},
                {"id":"s2","title":"Bad","audio_path":null}]"""
        )
        assertEquals(1, sets.size)
        assertEquals("DJ", sets[0].owner)
        assertEquals("u1/sets/a%20b.mp3", KolabRadio.encodePath(sets[0].audioPath))
    }

    @Test
    fun signsAudioWithApiKeyHeaderOnly() {
        var seen: Triple<String, String, Map<String, String>>? = null
        var sentBody: String? = null
        val api = KolabRadio("https://p.supabase.co", "sb_publishable_x") { m, u, h, b ->
            seen = Triple(m, u, h)
            sentBody = b
            """{"signedURL":"/object/sign/audio/u1/a.mp3?token=t"}"""
        }
        val url = api.signedAudioUrl("u1/a.mp3")
        assertEquals("https://p.supabase.co/storage/v1/object/sign/audio/u1/a.mp3?token=t", url)
        assertEquals("POST", seen!!.first)
        assertEquals("https://p.supabase.co/storage/v1/object/sign/audio/u1/a.mp3", seen!!.second)
        assertEquals("sb_publishable_x", seen!!.third["apikey"])
        assertNull(seen!!.third["Authorization"])
        assertTrue(sentBody!!.contains("expiresIn"))
    }

    @Test
    fun buildsRestUrls() {
        val u = KolabRadio.showsUrl("https://p.supabase.co/", "2026-12-17T20:00:00Z")
        assertTrue(u.startsWith("https://p.supabase.co/rest/v1/radio_shows?select="))
        assertTrue(u.contains("ends_at=gte.2026-12-17T20%3A00%3A00Z"))
        assertTrue(KolabRadio.setsUrl("https://p.supabase.co").contains("is_public=eq.true"))
        assertEquals(
            "https://p.supabase.co/storage/v1/object/sign/audio/x?token=1",
            KolabRadio.parseSignedUrl("https://p.supabase.co", """{"signedURL":"/storage/v1/object/sign/audio/x?token=1"}""")
        )
    }
}
