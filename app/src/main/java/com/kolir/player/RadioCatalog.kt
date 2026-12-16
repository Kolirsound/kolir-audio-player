// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.util.Log
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Станция из открытого каталога Radio Browser (radio-browser.info). */
data class RadioStation(
    val uuid: String,
    val name: String,
    val streamUrl: String,
    val country: String,
    val tags: String,
    val codec: String,
    val bitrate: Int,
    val faviconUrl: String?
) {
    val subtitle: String
        get() = listOf(
            country,
            tags.split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(3).joinToString(", "),
            if (bitrate > 0) "$codec $bitrate kbps".trim() else codec
        ).filter { it.isNotBlank() }.joinToString(" • ")

    fun toMediaItem(): MediaItem = MediaItem(
        id = uuid.hashCode().toLong(),
        title = name,
        artist = subtitle.ifBlank { "Онлайн-радио" },
        uriString = streamUrl,
        durationMs = 0,
        isStream = true,
        artUriString = faviconUrl
    )
}

/**
 * Поиск станций в каталоге Radio Browser. Сетевые вызовы блокирующие: вызывать только из фонового потока.
 */
class RadioCatalog(
    private val mirrors: List<String> = DEFAULT_MIRRORS,
    private val fetch: (String) -> String = ::httpGet
) {
    companion object {
        private const val TAG = "KolirRadio"
        const val PAGE_SIZE = 50
        val DEFAULT_MIRRORS = listOf(
            "https://de1.api.radio-browser.info",
            "https://de2.api.radio-browser.info",
            "https://fi1.api.radio-browser.info",
            "https://nl1.api.radio-browser.info",
            "https://at1.api.radio-browser.info"
        )

        /** Разбор ответа API; станции без рабочей ссылки и дубли отбрасываются. */
        fun parseStations(json: String): List<RadioStation> {
            val arr = JSONArray(json)
            val out = ArrayList<RadioStation>(arr.length())
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url_resolved", "").ifBlank { o.optString("url", "") }.trim()
                if (!url.startsWith("http://") && !url.startsWith("https://")) continue
                val uuid = o.optString("stationuuid", url)
                if (!seen.add(uuid)) continue
                val favicon = o.optString("favicon", "").trim()
                out += RadioStation(
                    uuid = uuid,
                    name = o.optString("name", "").trim().ifBlank { "Без названия" },
                    streamUrl = url,
                    country = o.optString("country", "").trim(),
                    tags = o.optString("tags", "").trim(),
                    codec = o.optString("codec", "").trim(),
                    bitrate = o.optInt("bitrate", 0),
                    faviconUrl = favicon.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                )
            }
            return out
        }

        fun searchPath(query: String): String {
            val q = query.trim()
            val common = "limit=$PAGE_SIZE&hidebroken=true&order=clickcount&reverse=true"
            return if (q.isEmpty()) {
                "/json/stations/search?$common"
            } else {
                "/json/stations/search?name=${URLEncoder.encode(q, "UTF-8")}&$common"
            }
        }

        fun tagPath(tag: String): String =
            "/json/stations/bytag/${URLEncoder.encode(tag.trim(), "UTF-8").replace("+", "%20")}" +
                "?limit=$PAGE_SIZE&hidebroken=true&order=clickcount&reverse=true"

        private fun httpGet(url: String): String {
            val conn = URL(url).openConnection() as HttpURLConnection
            return try {
                conn.connectTimeout = 7000
                conn.readTimeout = 10000
                conn.setRequestProperty("User-Agent", "KOLIRPlayer/1.2")
                conn.setRequestProperty("Accept", "application/json")
                if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
        }
    }

    fun search(query: String): List<RadioStation> = request(searchPath(query))

    fun byTag(tag: String): List<RadioStation> = request(tagPath(tag))

    /** Пробует зеркала по очереди: каталог держится на добровольных серверах. */
    private fun request(path: String): List<RadioStation> {
        var last: Throwable? = null
        for (base in mirrors) {
            try {
                return parseStations(fetch(base + path))
            } catch (e: Throwable) {
                Log.w(TAG, "Зеркало $base недоступно", e)
                last = e
            }
        }
        throw IllegalStateException("Каталог радио недоступен", last)
    }
}
