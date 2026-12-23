// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Очередь отчётов о сбоях эфира. Собирает их только с согласия пользователя: без согласия очередь пуста.
 * В отчёте хост станции, вид сбоя, длительность и сеть; ни ссылок, ни названий, ни почты.
 * Без Android: проверяется юнит-тестами. Вызывать из главного потока.
 */
class PlaybackReports(private val capacity: Int = 300) {

    enum class Kind { STALL, ERROR, ENDED, WATCHDOG, RECOVERED, GIVE_UP }
    enum class Outcome { SENT, DROPPED, RETRY_LATER }

    data class Report(
        val id: String,
        val timeMs: Long,
        val kind: Kind,
        val host: String,
        val durationMs: Long,
        val code: String,
        val network: String
    )

    /** installId — случайный номер установки, он не связан ни с человеком, ни с телефоном. */
    data class Device(val installId: String, val appVersion: String, val model: String, val sdk: Int)

    companion object {
        const val BATCH = 50
        private const val URL_PATH = "/functions/v1/playback-report"
        private const val MAX_DURATION_MS = 24 * 3_600_000L

        /** Блокирующая отправка, только из фонового потока. null — сервер недоступен. */
        fun post(body: String, baseUrl: String = KolabRadio.BASE_URL): Int? {
            val conn = runCatching { URL(baseUrl + URL_PATH).openConnection() as HttpURLConnection }.getOrNull() ?: return null
            return try {
                conn.requestMethod = "POST"
                conn.connectTimeout = 10_000
                conn.readTimeout = 15_000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("apikey", KolabRadio.PUBLISHABLE_KEY)
                conn.outputStream.use { it.write(body.toByteArray()) }
                conn.responseCode
            } catch (e: java.io.IOException) {
                null
            } finally {
                conn.disconnect()
            }
        }
    }

    private val queue = ArrayList<Report>()

    val size: Int get() = queue.size

    var enabled: Boolean = false
        set(value) {
            field = value
            if (!value) queue.clear()
        }

    fun add(timeMs: Long, kind: Kind, url: String, durationMs: Long, code: String, network: String) {
        if (!enabled) return
        queue.add(
            Report(
                UUID.randomUUID().toString(), timeMs, kind, PlaybackLog.hostOf(url).take(200),
                durationMs.coerceIn(0L, MAX_DURATION_MS), code.take(80), network.take(40)
            )
        )
        if (queue.size > capacity) queue.subList(0, queue.size - capacity).clear()
    }

    fun batch(): List<Report> = queue.take(BATCH)

    fun payload(device: Device, reports: List<Report>): String {
        val events = JSONArray()
        reports.forEach {
            events.put(
                JSONObject()
                    .put("id", it.id)
                    .put("happened_at", KolabRadio.formatIso(it.timeMs))
                    .put("kind", it.kind.name.lowercase())
                    .put("host", it.host)
                    .put("duration_ms", it.durationMs)
                    .put("code", it.code)
                    .put("network", it.network)
            )
        }
        return JSONObject()
            .put("install_id", device.installId)
            .put("app_version", device.appVersion.take(20))
            .put("device_model", device.model.take(80))
            .put("android_sdk", device.sdk)
            .put("events", events)
            .toString()
    }

    /** httpCode = null, если сервер недоступен. Отвергнутую пачку не повторяем: она не станет верной. */
    fun onResponse(sent: List<Report>, httpCode: Int?): Outcome {
        val outcome = when (httpCode) {
            in 200..299 -> Outcome.SENT
            400, 413 -> Outcome.DROPPED
            else -> Outcome.RETRY_LATER
        }
        if (outcome != Outcome.RETRY_LATER) {
            val ids = sent.mapTo(HashSet()) { it.id }
            queue.removeAll { it.id in ids }
        }
        return outcome
    }

    fun toJson(): String {
        val arr = JSONArray()
        queue.forEach {
            arr.put(
                JSONObject().put("i", it.id).put("t", it.timeMs).put("k", it.kind.name).put("h", it.host)
                    .put("d", it.durationMs).put("c", it.code).put("n", it.network)
            )
        }
        return arr.toString()
    }

    fun restore(json: String?) {
        if (!enabled || json.isNullOrBlank()) return
        runCatching {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val kind = runCatching { Kind.valueOf(o.optString("k")) }.getOrNull() ?: continue
                queue.add(
                    Report(
                        o.getString("i"), o.optLong("t"), kind, o.optString("h"),
                        o.optLong("d"), o.optString("c"), o.optString("n")
                    )
                )
            }
        }
    }
}
