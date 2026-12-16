// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryModelsTest {

    private fun track(n: Int, stream: Boolean = false) = MediaItem(
        id = n.toLong(),
        title = "Track $n",
        artist = "Artist",
        uriString = if (stream) "https://radio.example/$n" else "content://media/external/audio/media/$n",
        durationMs = 180_000,
        isStream = stream,
        artUriString = if (n % 2 == 0) "content://media/external/audio/albumart/$n" else null
    )

    @Test
    fun codecRoundTripKeepsAllFields() {
        val items = listOf(track(1), track(2), track(3, stream = true))
        val back = MediaItemCodec.listFromJson(MediaItemCodec.listToJson(items))
        assertEquals(items, back)
    }

    @Test
    fun codecSkipsBrokenEntries() {
        val arr = org.json.JSONArray("""[{"title":"no uri"}, 5, {"uri":"content://x","title":"ok"}]""")
        val back = MediaItemCodec.listFromJson(arr)
        assertEquals(1, back.size)
        assertEquals("ok", back[0].title)
    }

    @Test
    fun favoritesAlwaysFirstAndToggle() {
        var p = Playlists.empty()
        assertEquals(Playlists.FAVORITES_ID, p.all.first().id)
        p = p.toggleFavorite(track(1))
        assertTrue(p.isFavorite(track(1)))
        p = p.toggleFavorite(track(1))
        assertFalse(p.isFavorite(track(1)))
    }

    @Test
    fun playlistsAddMoveRemoveAndNoDuplicates() {
        var p = Playlists.empty().create("a", "  Warm up  ")
        assertEquals("Warm up", p.byId("a")!!.name)
        p = p.addItem("a", track(1)).addItem("a", track(2)).addItem("a", track(1))
        assertEquals(listOf(1L, 2L), p.byId("a")!!.items.map { it.id })
        p = p.move("a", 1, 0)
        assertEquals(listOf(2L, 1L), p.byId("a")!!.items.map { it.id })
        p = p.move("a", 0, 5) // за пределами — без изменений
        assertEquals(listOf(2L, 1L), p.byId("a")!!.items.map { it.id })
        p = p.removeItem("a", track(2).key)
        assertEquals(listOf(1L), p.byId("a")!!.items.map { it.id })
    }

    @Test
    fun favoritesCannotBeDeletedOrRenamed() {
        val p = Playlists.empty().delete(Playlists.FAVORITES_ID).rename(Playlists.FAVORITES_ID, "X")
        assertEquals(Playlists.FAVORITES_NAME, p.favorites.name)
    }

    @Test
    fun playlistsJsonRoundTripAndRecovery() {
        val p = Playlists.empty().create("a", "Set").addItem("a", track(4)).toggleFavorite(track(5))
        val back = Playlists.fromJson(p.toJson())
        assertEquals(p, back)
        // Повреждённые данные не роняют приложение
        assertEquals(Playlists.empty(), Playlists.fromJson("{broken"))
        // Если «Избранное» потерялось, оно восстанавливается первым
        val noFav = Playlists.fromJson("""[{"id":"x","name":"X","items":[]}]""")
        assertEquals(listOf(Playlists.FAVORITES_ID, "x"), noFav.all.map { it.id })
    }

    @Test
    fun queueSnapshotRoundTripAndStreamPosition() {
        val snap = QueueSnapshot(listOf(track(1), track(2)), 1, 42_000L, true, 1)
        assertEquals(snap, QueueSnapshot.fromJson(snap.toJson()))
        val streamSnap = QueueSnapshot(listOf(track(3, stream = true)), 0, 99_000L, false, 2)
        assertEquals(0L, QueueSnapshot.fromJson(streamSnap.toJson())!!.positionMs)
        assertNull(QueueSnapshot.fromJson("""{"items":[]}"""))
        assertNull(QueueSnapshot.fromJson("garbage"))
    }

    @Test
    fun queueSnapshotTrimKeepsCurrentTrack() {
        val items = (0 until 5000).map { track(it) }
        val snap = QueueSnapshot.trimmed(items, 4900, 0L, false, 2)
        assertEquals(QueueSnapshot.MAX_ITEMS, snap.items.size)
        assertEquals(items[4900], snap.items[snap.index])
    }
}
