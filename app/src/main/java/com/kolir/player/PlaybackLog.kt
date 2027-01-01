// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журнал эфира: что играло, когда поток оборвался, сколько длилась буферизация, как прошло переподключение.
 * Хранит последние [capacity] событий; переживает перезапуск приложения (JSON в настройках),
 * чтобы обрыв можно было разобрать и после того, как плеер закрыли. Без Android: проверяется юнит-тестами.
 */
class PlaybackLog(private val capacity: Int = DEFAULT_CAPACITY) {

    enum class Kind(val label: String) {
        PLAY("СТАРТ"),
        READY("ИГРАЕТ"),
        STALL("БУФЕР"),
        RESUME("ВОССТ."),
        ERROR("ОШИБКА"),
        RECONNECT("ПЕРЕПОДКЛ."),
        GIVE_UP("СДАЛСЯ"),
        ENDED("КОНЕЦ"),
        PAUSE("ПАУЗА"),
        WATCHDOG("СТОРОЖ"),
        /** Телефон не успел подать звук: слышно как заикание. */
        DROPOUT("ЗАИКАНИЕ"),
        BT_LOST("BT ПРОПАЛ"),
        BT_BACK("BT ВЕРН."),
        INFO("ИНФО")
    }

    data class Entry(val timeMs: Long, val kind: Kind, val title: String, val detail: String)

    companion object {
        const val DEFAULT_CAPACITY = 300

        /** Хост ссылки без пути и токенов: в журнале не должно быть подписанных ссылок. */
        fun hostOf(url: String): String {
            val noScheme = url.substringAfter("://", url)
            return noScheme.substringBefore('/').substringBefore('?').substringAfter('@')
        }

        fun fromJson(json: String?, capacity: Int = DEFAULT_CAPACITY): PlaybackLog {
            val log = PlaybackLog(capacity)
            if (json.isNullOrBlank()) return log
            runCatching {
                val arr = JSONArray(json)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val kind = runCatching { Kind.valueOf(o.optString("k")) }.getOrNull() ?: continue
                    log.entries.add(Entry(o.optLong("t"), kind, o.optString("n"), o.optString("d")))
                }
                log.trim()
            }
            return log
        }

        fun formatDuration(ms: Long): String = when {
            ms < 1000 -> "$ms мс"
            ms < 60_000 -> String.format(Locale.US, "%.1f с", ms / 1000.0)
            else -> "${ms / 60_000} мин ${(ms % 60_000) / 1000} с"
        }
    }

    private val entries = ArrayList<Entry>()

    val size: Int get() = entries.size

    fun all(): List<Entry> = entries.toList()

    fun add(timeMs: Long, kind: Kind, title: String, detail: String = "") {
        entries.add(Entry(timeMs, kind, title.take(120), detail.take(300)))
        trim()
    }

    fun clear() = entries.clear()

    private fun trim() {
        if (entries.size > capacity) entries.subList(0, entries.size - capacity).clear()
    }

    /** Сколько обрывов и ошибок за последние [windowMs] — для строки-сводки. */
    fun countSince(nowMs: Long, windowMs: Long, vararg kinds: Kind): Int =
        entries.count { it.timeMs >= nowMs - windowMs && it.kind in kinds }

    fun toJson(): String {
        val arr = JSONArray()
        entries.forEach {
            arr.put(JSONObject().put("t", it.timeMs).put("k", it.kind.name).put("n", it.title).put("d", it.detail))
        }
        return arr.toString()
    }

    /** Текст для экрана и для «Поделиться»: новые события сверху. */
    fun toText(fmt: SimpleDateFormat = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)): String {
        if (entries.isEmpty()) return "Журнал пуст: событий эфира пока не было."
        return entries.asReversed().joinToString("\n") { e ->
            val tail = if (e.detail.isBlank()) "" else " — ${e.detail}"
            "${fmt.format(Date(e.timeMs))}  ${e.kind.label}  ${e.title}$tail"
        }
    }
}
