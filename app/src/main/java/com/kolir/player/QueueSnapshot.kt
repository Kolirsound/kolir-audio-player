// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.json.JSONArray
import org.json.JSONObject

/** Снимок очереди для восстановления после перезапуска приложения. */
data class QueueSnapshot(
    val items: List<MediaItem>,
    val index: Int,
    val positionMs: Long,
    val shuffle: Boolean,
    val repeatMode: Int
) {
    companion object {
        /** Сколько элементов очереди храним: длинные сканы библиотеки не раздувают настройки. */
        const val MAX_ITEMS = 2000

        fun fromJson(raw: String?): QueueSnapshot? {
            if (raw.isNullOrBlank()) return null
            return try {
                val o = JSONObject(raw)
                val items = MediaItemCodec.listFromJson(o.optJSONArray("items") ?: JSONArray())
                if (items.isEmpty()) return null
                QueueSnapshot(
                    items = items,
                    index = o.optInt("index", 0).coerceIn(0, items.lastIndex),
                    positionMs = o.optLong("pos", 0L).coerceAtLeast(0L),
                    shuffle = o.optBoolean("shuffle", false),
                    repeatMode = o.optInt("repeat", 2).coerceIn(0, 2)
                )
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Обрезает очередь до MAX_ITEMS так, чтобы текущий трек остался внутри окна.
         */
        fun trimmed(items: List<MediaItem>, index: Int, positionMs: Long, shuffle: Boolean, repeatMode: Int): QueueSnapshot {
            if (items.size <= MAX_ITEMS) {
                return QueueSnapshot(items, index.coerceIn(0, maxOf(0, items.lastIndex)), positionMs, shuffle, repeatMode)
            }
            val start = (index - MAX_ITEMS / 2).coerceIn(0, items.size - MAX_ITEMS)
            return QueueSnapshot(items.subList(start, start + MAX_ITEMS).toList(), index - start, positionMs, shuffle, repeatMode)
        }
    }

    /** Потоки начинаются с «живого» места, поэтому позицию для них не храним. */
    fun toJson(): String = JSONObject()
        .put("items", MediaItemCodec.listToJson(items))
        .put("index", index)
        .put("pos", if (items.getOrNull(index)?.isStream == true) 0L else positionMs)
        .put("shuffle", shuffle)
        .put("repeat", repeatMode)
        .toString()
}
