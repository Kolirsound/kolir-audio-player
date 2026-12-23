// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import com.kolir.player.PlaybackReports.Outcome
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackReportsTest {

    private val device = PlaybackReports.Device("11111111-1111-4111-8111-111111111111", "1.5", "Pixel 8", 34)

    private fun reports(enabled: Boolean = true) = PlaybackReports().apply { this.enabled = enabled }

    private fun PlaybackReports.addStall(t: Long = 1_000) =
        add(t, PlaybackReports.Kind.STALL, "https://user:pw@radio.example.com:8000/live?token=secret", 2_500, "", "Wi-Fi")

    @Test
    fun nothingIsCollectedWithoutConsent() {
        val r = reports(enabled = false)
        r.addStall()
        assertEquals(0, r.size)
    }

    @Test
    fun withdrawingConsentErasesUnsentReports() {
        val r = reports()
        r.addStall()
        r.enabled = false
        assertEquals(0, r.size)
    }

    @Test
    fun payloadHasHostButNoLinkOrToken() {
        val r = reports()
        r.addStall()
        val json = r.payload(device, r.batch())
        val e = JSONObject(json).getJSONArray("events").getJSONObject(0)
        assertEquals("radio.example.com:8000", e.getString("host"))
        assertEquals("stall", e.getString("kind"))
        assertEquals(2_500, e.getInt("duration_ms"))
        assertEquals("1970-01-01T00:00:01Z", e.getString("happened_at"))
        assertFalse(json.contains("secret") || json.contains("pw") || json.contains("/live"))
        assertEquals(device.installId, JSONObject(json).getString("install_id"))
    }

    @Test
    fun batchIsLimitedAndQueueDropsTheOldest() {
        val r = PlaybackReports(capacity = 60).apply { enabled = true }
        repeat(70) { r.addStall(it * 1000L) }
        assertEquals(60, r.size)
        assertEquals(PlaybackReports.BATCH, r.batch().size)
        assertEquals(10_000L, r.batch().first().timeMs)
    }

    @Test
    fun acceptedBatchLeavesTheQueueAndNewEventsStay() {
        val r = reports()
        r.addStall(1_000)
        val sent = r.batch()
        r.addStall(2_000)
        assertEquals(Outcome.SENT, r.onResponse(sent, 200))
        assertEquals(listOf(2_000L), r.batch().map { it.timeMs })
    }

    @Test
    fun failuresKeepReportsButBrokenBatchIsDropped() {
        val r = reports()
        r.addStall()
        listOf(null, 404, 429, 500).forEach { assertEquals(Outcome.RETRY_LATER, r.onResponse(r.batch(), it)) }
        assertEquals(1, r.size)
        assertEquals(Outcome.DROPPED, r.onResponse(r.batch(), 400))
        assertEquals(0, r.size)
    }

    @Test
    fun queueSurvivesRestartWithTheSameIds() {
        val r = reports()
        r.addStall()
        val copy = reports().apply { restore(r.toJson()) }
        assertEquals(r.batch(), copy.batch())
        assertTrue(reports().apply { restore("не json") }.batch().isEmpty())
        // Согласие отозвано: старая очередь не поднимается
        assertEquals(0, reports(enabled = false).apply { restore(r.toJson()) }.size)
    }
}
