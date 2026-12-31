// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.json.JSONArray
import org.json.JSONObject

data class Playlist(
    val id: String,
    val name: String,
    val items: List<MediaItem>
) {
    val isFavorites: Boolean
        get() = id == Playlists.FAVORITES_ID
}

/**
 * Неизменяемая коллекция плейлистов. «Избранное» есть всегда и идёт первым.
 * Все операции возвращают новую коллекцию, поэтому их легко проверять тестами.
 */
data class Playlists(val all: List<Playlist>) {

    companion object {
        const val FAVORITES_ID = "favorites"
        const val FAVORITES_NAME = "Избранное"

        fun empty() = Playlists(listOf(Playlist(FAVORITES_ID, FAVORITES_NAME, emptyList())))

        fun fromJson(raw: String?): Playlists {
            if (raw.isNullOrBlank()) return empty()
            return try {
                val arr = JSONArray(raw)
                val lists = ArrayList<Playlist>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "")
                    if (id.isBlank()) continue
                    lists += Playlist(
                        id = id,
                        name = o.optString("name", "Плейлист"),
                        items = MediaItemCodec.listFromJson(o.optJSONArray("items") ?: JSONArray())
                    )
                }
                Playlists(lists).normalized()
            } catch (_: Throwable) {
                empty()
            }
        }
    }

    val favorites: Playlist
        get() = all.first { it.isFavorites }

    fun isFavorite(item: MediaItem): Boolean = favorites.items.any { it.key == item.key }

    fun toggleFavorite(item: MediaItem): Playlists =
        if (isFavorite(item)) removeItem(FAVORITES_ID, item.key) else addItem(FAVORITES_ID, item)

    fun create(id: String, name: String): Playlists {
        val clean = name.trim().ifBlank { "Плейлист ${all.size}" }
        return copy(all = all + Playlist(id, clean, emptyList()))
    }

    /** Плейлист из открытого файла: создаётся или заменяется целиком, повторы убираются. */
    fun upsert(id: String, name: String, items: List<MediaItem>): Playlists {
        if (id == FAVORITES_ID) return this
        val clean = name.trim().ifBlank { "Плейлист ${all.size}" }
        val list = Playlist(id, clean, items.distinctBy { it.key })
        return if (byId(id) == null) copy(all = all + list) else map(id) { list }
    }

    fun rename(id: String, name: String): Playlists {
        if (id == FAVORITES_ID || name.isBlank()) return this
        return map(id) { it.copy(name = name.trim()) }
    }

    fun delete(id: String): Playlists {
        if (id == FAVORITES_ID) return this
        return copy(all = all.filter { it.id != id })
    }

    /** Добавляет трек в конец; повторно один и тот же трек не добавляется. */
    fun addItem(id: String, item: MediaItem): Playlists = map(id) { p ->
        if (p.items.any { it.key == item.key }) p else p.copy(items = p.items + item)
    }

    fun removeItem(id: String, key: String): Playlists = map(id) { p ->
        p.copy(items = p.items.filter { it.key != key })
    }

    fun move(id: String, from: Int, to: Int): Playlists = map(id) { p ->
        if (from !in p.items.indices || to !in p.items.indices) p
        else p.copy(items = p.items.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun byId(id: String): Playlist? = all.firstOrNull { it.id == id }

    fun toJson(): String {
        val arr = JSONArray()
        all.forEach { p ->
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("items", MediaItemCodec.listToJson(p.items))
            )
        }
        return arr.toString()
    }

    private fun map(id: String, f: (Playlist) -> Playlist): Playlists =
        copy(all = all.map { if (it.id == id) f(it) else it })

    private fun normalized(): Playlists {
        val fav = all.firstOrNull { it.isFavorites }
            ?: Playlist(FAVORITES_ID, FAVORITES_NAME, emptyList())
        val rest = all.filter { !it.isFavorites }.distinctBy { it.id }
        return Playlists(listOf(fav.copy(name = FAVORITES_NAME)) + rest)
    }
}
