package com.kolir.player

import android.content.ContentUris
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * Источники для библиотеки и радио:
 * - треки устройства (MediaStore),
 * - локальные файлы, открытые через системный выбор,
 * - онлайн-потоки, которые хранятся в SharedPreferences как JSON.
 */
class MediaRepository(context: Context) {

    companion object {
        private const val TAG = "KolirLibrary"
        private const val PREFS_NAME = "kolir_library_prefs"
        private const val KEY_STREAMS = "streams_json"
        private const val STREAM_ARTIST = "Онлайн-поток"
        private const val LOCAL_ARTIST = "Файл на устройстве"
        private const val UNKNOWN_ARTIST = "Неизвестный исполнитель"
        private const val KEY_PLAYLISTS = "playlists_json"
        private val ALBUM_ART_URI: Uri = Uri.parse("content://media/external/audio/albumart")
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ==================== ОНЛАЙН-ПОТОКИ ====================

    fun loadStreams(): List<MediaItem> {
        val raw = prefs.getString(KEY_STREAMS, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                streamItem(o.getLong("id"), o.getString("title"), o.getString("url"), o.optString("art", "").ifBlank { null })
            }
        } catch (e: Throwable) {
            // Повреждённый JSON не должен ронять приложение: просто начинаем с пустого списка
            Log.w(TAG, "loadStreams: повреждённые данные потоков", e)
            emptyList()
        }
    }

    fun addStream(title: String, url: String, artUrl: String? = null): List<MediaItem> {
        val existing = loadStreams()
        if (existing.any { it.uriString == url }) return existing
        val name = title.ifBlank { Uri.parse(url).host ?: "Поток" }
        val updated = existing + streamItem(System.currentTimeMillis(), name, url, artUrl)
        saveStreams(updated)
        return updated
    }

    fun removeStream(id: Long): List<MediaItem> {
        val updated = loadStreams().filter { it.id != id }
        saveStreams(updated)
        return updated
    }

    private fun saveStreams(items: List<MediaItem>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(
                JSONObject()
                    .put("id", item.id)
                    .put("title", item.title)
                    .put("url", item.uriString)
                    .apply { item.artUriString?.let { put("art", it) } }
            )
        }
        prefs.edit().putString(KEY_STREAMS, arr.toString()).apply()
    }

    private fun streamItem(id: Long, title: String, url: String, artUrl: String? = null) = MediaItem(
        id = id,
        title = title,
        artist = STREAM_ARTIST,
        uriString = url,
        durationMs = 0,
        isStream = true,
        artUriString = artUrl
    )

    // ==================== ПЛЕЙЛИСТЫ ====================

    fun loadPlaylists(): Playlists = Playlists.fromJson(prefs.getString(KEY_PLAYLISTS, null))

    fun savePlaylists(playlists: Playlists) {
        prefs.edit().putString(KEY_PLAYLISTS, playlists.toJson()).apply()
    }

    // ==================== ТРЕКИ УСТРОЙСТВА ====================

    /**
     * Возвращает треки из MediaStore. Требует READ_MEDIA_AUDIO (Android 13+)
     * или READ_EXTERNAL_STORAGE; без разрешения возвращает пустой список.
     */
    fun scanDeviceTracks(): List<MediaItem> {
        val result = mutableListOf<MediaItem>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.ALBUM_ID
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC"

        try {
            appContext.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                sortOrder
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val albumCol = c.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)

                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val artist = c.getString(artistCol)
                        ?.takeIf { it.isNotBlank() && it != "<unknown>" }
                        ?: UNKNOWN_ARTIST
                    result += MediaItem(
                        id = id,
                        title = c.getString(titleCol)?.takeIf { it.isNotBlank() } ?: "Без названия",
                        artist = artist,
                        uriString = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id).toString(),
                        durationMs = c.getLong(durCol).toInt(),
                        isStream = false,
                        artUriString = c.getLong(albumCol).takeIf { it > 0 }?.let {
                            ContentUris.withAppendedId(ALBUM_ART_URI, it).toString()
                        }
                    )
                }
            }
        } catch (_: SecurityException) {
            // Нет разрешения на чтение музыки: список остаётся пустым
        }
        return result
    }

    fun filterItems(items: List<MediaItem>, query: String): List<MediaItem> {
        val q = query.trim()
        if (q.isEmpty()) return items
        return items.filter {
            it.title.contains(q, ignoreCase = true) || it.artist.contains(q, ignoreCase = true)
        }
    }

    // ==================== ЛОКАЛЬНЫЕ ФАЙЛЫ ====================

    /** Создаёт элемент для файла, выбранного через системный пикер (ACTION_OPEN_DOCUMENT). */
    fun createLocalItemFromUri(uri: Uri): MediaItem {
        val displayName = queryDisplayName(uri)
        val title = displayName?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
            ?: "Локальный файл"
        return MediaItem(
            id = uri.toString().hashCode().toLong(),
            title = title,
            artist = LOCAL_ARTIST,
            uriString = uri.toString(),
            durationMs = readDurationMs(uri),
            isStream = false
        )
    }

    /** Имя открытого файла (для content:// из «Поделиться» или «Открыть с помощью»). */
    fun displayName(uri: Uri): String? =
        if (uri.scheme == "file") uri.lastPathSegment else queryDisplayName(uri)

    /** Текст файла плейлиста, не больше [PlaylistFile.MAX_BYTES]. null, если файл не читается. */
    fun readText(uri: Uri): String? = try {
        appContext.contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(PlaylistFile.MAX_BYTES)
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r < 0) break
                n += r
            }
            String(buf, 0, n, Charsets.UTF_8)
        }
    } catch (e: Throwable) {
        Log.w(TAG, "readText: плейлист не читается", e)
        null
    }

    /**
     * Треки устройства по именам файлов: так находятся строки плейлиста вида «koliada-k01.mp3»,
     * когда папку плейлиста узнать нельзя. Нужен доступ к музыке; без него карта пустая.
     */
    fun findByFileNames(names: Collection<String>): Map<String, MediaItem> {
        val wanted = names.filter { it.isNotBlank() }.distinct()
        if (wanted.isEmpty()) return emptyMap()
        val found = HashMap<String, MediaItem>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME, MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.ALBUM_ID
        )
        try {
            wanted.chunked(200).forEach { chunk ->
                val selection = "${MediaStore.Audio.Media.DISPLAY_NAME} IN (${chunk.joinToString(",") { "?" }})"
                appContext.contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, projection, selection, chunk.toTypedArray(), null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val name = c.getString(1) ?: continue
                        if (found.containsKey(name)) continue
                        found[name] = MediaItem(
                            id = id,
                            title = c.getString(2)?.takeIf { it.isNotBlank() } ?: name.substringBeforeLast('.'),
                            artist = c.getString(3)?.takeIf { it.isNotBlank() && it != "<unknown>" } ?: UNKNOWN_ARTIST,
                            uriString = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id).toString(),
                            durationMs = c.getLong(4).toInt(),
                            isStream = false,
                            artUriString = c.getLong(5).takeIf { it > 0 }?.let { ContentUris.withAppendedId(ALBUM_ART_URI, it).toString() }
                        )
                    }
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "findByFileNames: нет доступа к музыке", e)
        }
        return found
    }

    /** Строка плейлиста со ссылкой: поток с заголовком из плейлиста. */
    fun remoteItem(url: String, title: String?): MediaItem =
        streamItem(url.hashCode().toLong(), title ?: url.substringAfter("://").substringBefore('/'), url)

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            appContext.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        } catch (e: Throwable) {
            Log.w(TAG, "queryDisplayName: нет имени файла", e)
            null
        }
    }

    private fun readDurationMs(uri: Uri): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(appContext, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
        } catch (e: Throwable) {
            Log.w(TAG, "readDurationMs: не удалось прочитать длительность", e)
            0
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
                // Освобождение ресурса: сбой безвреден
            }
        }
    }
}
