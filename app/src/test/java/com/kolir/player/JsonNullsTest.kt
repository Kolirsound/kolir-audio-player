// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Пустые поля в ответах серверов. Нужен настоящий org.json из Android: там optString для null
 * возвращает строку «null», а библиотека org.json из обычных тестов — пустую строку.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class JsonNullsTest {

    @Test
    fun hostWithoutNameIsShownAsKolab() {
        val json = """[{"id":"a","title":"T","status":"live","host":{"display_name":null}}]"""
        assertEquals("KOLAB", KolabRadio.parseShows(json).single().host)
    }

    @Test
    fun stationWithNullFieldsIsKept() {
        val json = """[{"stationuuid":"u1","name":null,"url":"http://a/1","url_resolved":null,
            "country":null,"tags":null,"codec":null,"favicon":null}]"""
        val station = RadioCatalog.parseStations(json).single()
        assertEquals("http://a/1", station.streamUrl)
        assertEquals("Без названия", station.name)
        assertEquals("", station.subtitle)
        assertNull(station.faviconUrl)
    }
}
