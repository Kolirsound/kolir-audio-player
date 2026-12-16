// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.json.JSONArray
import org.json.JSONObject

/** Сериализация элементов очереди и плейлистов в JSON (SharedPreferences). */
object MediaItemCodec {

    fun toJson(item: MediaItem): JSONObject = JSONObject()
        .put("id", item.id)
        .put("title", item.title)
        .put("artist", item.artist)
        .put("uri", item.uriString)
        .put("dur", item.durationMs)
        .put("stream", item.isStream)
        .apply { item.artUriString?.let { put("art", it) } }

    fun fromJson(o: JSONObject): MediaItem? {
        val uri = o.optString("uri", "")
        if (uri.isBlank()) return null
        return MediaItem(
            id = o.optLong("id", uri.hashCode().toLong()),
            title = o.optString("title", "Без названия"),
            artist = o.optString("artist", ""),
            uriString = uri,
            durationMs = o.optInt("dur", 0),
            isStream = o.optBoolean("stream", false),
            artUriString = if (o.has("art") && !o.isNull("art")) o.optString("art") else null
        )
    }

    fun listToJson(items: List<MediaItem>): JSONArray {
        val arr = JSONArray()
        items.forEach { arr.put(toJson(it)) }
        return arr
    }

    /** Повреждённые элементы пропускаются, а не роняют весь список. */
    fun listFromJson(arr: JSONArray): List<MediaItem> {
        val out = ArrayList<MediaItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            fromJson(o)?.let { out += it }
        }
        return out
    }
}
