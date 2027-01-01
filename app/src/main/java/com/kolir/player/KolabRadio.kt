// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Эфир из расписания KOLAB (таблица radio_shows в облаке OnePlatform). */
data class KolabShow(
    val id: String,
    val title: String,
    val description: String,
    val startsAtMs: Long,
    val endsAtMs: Long,
    val streamUrl: String?,
    val status: String,
    val host: String
) {
    fun isOnAir(nowMs: Long): Boolean = when (status) {
        "ended" -> false
        "live" -> true
        else -> nowMs in startsAtMs until endsAtMs
    }

    fun toMediaItem(): MediaItem? = streamUrl?.takeIf { it.startsWith("https://") }?.let {
        MediaItem(
            id = id.hashCode().toLong(),
            title = title,
            artist = "Радио KOLAB • $host",
            uriString = it,
            durationMs = 0,
            isStream = true
        )
    }
}

/** Публичный сет резидента. Звук лежит в хранилище audio, ссылку на него подписываем перед игрой. */
data class KolabSet(
    val id: String,
    val title: String,
    val description: String,
    val audioPath: String,
    val owner: String
)

/**
 * Читает радио KOLAB из Supabase проекта OnePlatform: расписание эфиров и публичные сеты резидентов.
 * Ключ публикуемый (только чтение того, что открыто всем по правилам RLS), секретов в приложении нет.
 * Сетевые вызовы блокирующие: вызывать только из фонового потока.
 */
class KolabRadio(
    private val baseUrl: String = BASE_URL,
    private val apiKey: String = PUBLISHABLE_KEY,
    private val http: (method: String, url: String, headers: Map<String, String>, body: String?) -> String = { m, u, h, b -> httpCall(m, u, h, b) }
) {
    companion object {
        const val BASE_URL = "https://qmrvaeqiqruwawuryazt.supabase.co"
        const val PUBLISHABLE_KEY = "sb_publishable_i4Ux6qWIZjll6Vb6rwvCcA_4LYjT9Hs"

        /** Подписанная ссылка на сет живёт неделю, чтобы сохранённая очередь не протухала сразу. */
        const val SIGNED_URL_TTL_SEC = 7 * 24 * 3600

        /**
         * Время из Postgres: «2026-12-17T12:00:00+00:00», иногда с долями секунды или «Z».
         * java.time нет на Android 7, поэтому разбираем через SimpleDateFormat (шаблон X есть с API 24).
         */
        fun parseTime(iso: String): Long {
            if (iso.isBlank()) return 0L
            var t = iso.trim().replace(' ', 'T').replace(Regex("\\.\\d+"), "")
            t = when {
                t.endsWith("Z") -> t.dropLast(1) + "+00:00"
                Regex("[+-]\\d{2}:\\d{2}$").containsMatchIn(t) -> t
                Regex("[+-]\\d{4}$").containsMatchIn(t) -> t.dropLast(2) + ":" + t.takeLast(2)
                Regex("T.*[+-]\\d{2}$").containsMatchIn(t) -> "$t:00"
                else -> "$t+00:00"
            }
            val withZone = t
            return runCatching {
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).parse(withZone)!!.time
            }.getOrDefault(0L)
        }

        fun formatIso(ms: Long): String =
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(java.util.Date(ms))

        private fun hostName(o: JSONObject, key: String): String {
            val h = o.optJSONObject(key) ?: return "KOLAB"
            return h.str("display_name").ifBlank { "KOLAB" }
        }

        /** Android отдаёт null из JSON как строку «null», поэтому optString напрямую не вызываем. */
        internal fun JSONObject.str(key: String): String = if (isNull(key)) "" else optString(key)

        fun parseShows(json: String): List<KolabShow> {
            val arr = JSONArray(json)
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.str("id")
                if (id.isEmpty()) return@mapNotNull null
                KolabShow(
                    id = id,
                    title = o.str("title").ifBlank { "Эфир KOLAB" },
                    description = o.str("description"),
                    startsAtMs = parseTime(o.str("starts_at")),
                    endsAtMs = parseTime(o.str("ends_at")),
                    streamUrl = o.str("stream_url").ifBlank { null },
                    status = o.str("status").ifBlank { "scheduled" },
                    host = hostName(o, "host")
                )
            }
        }

        fun parseSets(json: String): List<KolabSet> {
            val arr = JSONArray(json)
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val path = o.str("audio_path")
                val id = o.str("id")
                if (path.isEmpty() || id.isEmpty()) return@mapNotNull null
                KolabSet(
                    id = id,
                    title = o.str("title").ifBlank { "Сет" },
                    description = o.str("description"),
                    audioPath = path,
                    owner = hostName(o, "owner")
                )
            }
        }

        fun onAir(shows: List<KolabShow>, nowMs: Long): List<KolabShow> =
            shows.filter { it.isOnAir(nowMs) }.sortedBy { it.startsAtMs }

        fun upcoming(shows: List<KolabShow>, nowMs: Long, limit: Int = 10): List<KolabShow> =
            shows.filter { it.status != "ended" && !it.isOnAir(nowMs) && it.startsAtMs > nowMs }
                .sortedBy { it.startsAtMs }
                .take(limit)

        /** Путь в хранилище кодируется по сегментам: слэши остаются, пробелы и кириллица экранируются. */
        fun encodePath(path: String): String =
            path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }

        /** Ответ /storage/v1/object/sign: относительная ссылка signedURL превращается в полную. */
        fun parseSignedUrl(baseUrl: String, json: String): String {
            val o = JSONObject(json)
            val rel = o.optString("signedURL").ifBlank { o.optString("signedUrl") }
            require(rel.isNotBlank()) { "нет signedURL в ответе" }
            if (rel.startsWith("http")) return rel
            val path = if (rel.startsWith("/storage/v1")) rel else "/storage/v1" + (if (rel.startsWith("/")) rel else "/$rel")
            return baseUrl.trimEnd('/') + path
        }

        fun showsUrl(baseUrl: String, fromIso: String): String =
            baseUrl.trimEnd('/') + "/rest/v1/radio_shows" +
                "?select=id,title,description,starts_at,ends_at,stream_url,status,host:profiles(display_name)" +
                "&ends_at=gte.${URLEncoder.encode(fromIso, "UTF-8")}&order=starts_at.asc&limit=100"

        fun setsUrl(baseUrl: String): String =
            baseUrl.trimEnd('/') + "/rest/v1/sets" +
                "?select=id,title,description,audio_path,owner:profiles(display_name)" +
                "&is_public=eq.true&audio_path=not.is.null&order=created_at.desc&limit=100"

        fun httpCall(method: String, url: String, headers: Map<String, String>, body: String?): String {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("User-Agent", "KOLIR-Player/1.3")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
            }
            try {
                if (body != null) conn.outputStream.use { it.write(body.toByteArray()) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
                if (code !in 200..299) throw IllegalStateException("HTTP $code: ${text.take(200)}")
                return text
            } finally {
                conn.disconnect()
            }
        }
    }

    // Новые ключи Supabase не JWT: их передают только в заголовке apikey
    private val headers: Map<String, String>
        get() = mapOf("apikey" to apiKey, "Accept" to "application/json")

    fun shows(nowMs: Long = System.currentTimeMillis()): List<KolabShow> =
        parseShows(http("GET", showsUrl(baseUrl, formatIso(nowMs)), headers, null))

    fun sets(): List<KolabSet> = parseSets(http("GET", setsUrl(baseUrl), headers, null))

    fun signedAudioUrl(path: String): String {
        val url = baseUrl.trimEnd('/') + "/storage/v1/object/sign/audio/" + encodePath(path)
        return parseSignedUrl(baseUrl, http("POST", url, headers, "{\"expiresIn\":$SIGNED_URL_TTL_SEC}"))
    }

    /** Сет как элемент очереди; ссылка уже подписана. */
    fun setToMediaItem(set: KolabSet): MediaItem = MediaItem(
        id = set.id.hashCode().toLong(),
        title = set.title,
        artist = "Сет KOLAB • ${set.owner}",
        uriString = signedAudioUrl(set.audioPath),
        durationMs = 0,
        isStream = false
    )
}
