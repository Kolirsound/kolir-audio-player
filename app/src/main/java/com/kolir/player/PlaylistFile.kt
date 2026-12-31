// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import java.net.URLDecoder
import java.util.Locale

/**
 * Файлы плейлистов .m3u, .m3u8 и .pls, открытые из «Загрузок», мессенджера или файлового менеджера.
 * Разбор без Android: какие строки есть в плейлисте и как их искать на устройстве.
 */
object PlaylistFile {

    /** Строка плейлиста: ссылка, абсолютный путь или имя файла рядом с плейлистом. */
    data class Entry(val location: String, val title: String?, val durationSec: Int)

    /** Больше этого плейлист не читается: защита от огромного файла, открытого по ошибке. */
    const val MAX_BYTES = 1024 * 1024

    private val PLAYLIST_MIMES = setOf(
        "audio/x-mpegurl", "audio/mpegurl", "application/x-mpegurl", "application/vnd.apple.mpegurl",
        "audio/x-scpls", "application/pls+xml", "audio/scpls"
    )

    fun isPlaylistName(name: String?): Boolean {
        val n = name?.substringBefore('?')?.substringBefore('#')?.lowercase(Locale.ROOT) ?: return false
        return n.endsWith(".m3u") || n.endsWith(".m3u8") || n.endsWith(".pls")
    }

    fun isPlaylistMime(mime: String?): Boolean = mime?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim() in PLAYLIST_MIMES

    /** HLS (.m3u8 с #EXT-X-) это сам поток: его играет ExoPlayer, а не разбор строк. */
    fun isHls(text: String): Boolean = text.contains("#EXT-X-")

    fun parse(raw: String): List<Entry> {
        val text = raw.removePrefix("\uFEFF")
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val isPls = lines.firstOrNull()?.equals("[playlist]", ignoreCase = true) == true ||
            lines.any { it.matches(Regex("(?i)^File\\d+=.*")) }
        return if (isPls) parsePls(lines) else parseM3u(lines)
    }

    private fun parseM3u(lines: List<String>): List<Entry> {
        val out = ArrayList<Entry>()
        var title: String? = null
        var duration = 0
        for (line in lines) {
            when {
                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    val body = line.substringAfter(':')
                    duration = body.substringBefore(',').trim().substringBefore(' ').toDoubleOrNull()?.toInt()?.coerceAtLeast(0) ?: 0
                    title = body.substringAfter(',', "").trim().ifEmpty { null }
                }
                line.startsWith("#") -> Unit
                else -> {
                    out += Entry(line, title, duration)
                    title = null
                    duration = 0
                }
            }
        }
        return out
    }

    private fun parsePls(lines: List<String>): List<Entry> {
        val files = sortedMapOf<Int, String>()
        val titles = HashMap<Int, String>()
        val lengths = HashMap<Int, Int>()
        val re = Regex("(?i)^(File|Title|Length)(\\d+)=(.*)$")
        for (line in lines) {
            val m = re.find(line) ?: continue
            val n = m.groupValues[2].toInt()
            val v = m.groupValues[3].trim()
            when (m.groupValues[1].lowercase(Locale.ROOT)) {
                "file" -> files[n] = v
                "title" -> titles[n] = v
                "length" -> lengths[n] = v.toIntOrNull()?.coerceAtLeast(0) ?: 0
            }
        }
        return files.map { (n, loc) -> Entry(loc, titles[n]?.ifEmpty { null }, lengths[n] ?: 0) }
    }

    fun isRemote(location: String): Boolean =
        location.startsWith("http://", ignoreCase = true) || location.startsWith("https://", ignoreCase = true)

    /** Имя файла из строки плейлиста: по нему трек ищется среди музыки устройства. */
    fun fileName(location: String): String {
        val path = location.substringBefore('?').substringBefore('#').replace('\\', '/')
        val last = path.substringAfterLast('/')
        return runCatching { URLDecoder.decode(last.replace("+", "%2B"), "UTF-8") }.getOrDefault(last)
    }

    /**
     * Путь к файлу для строки плейлиста, если плейлист сам лежит по известному пути (file://).
     * null для ссылок и когда папку плейлиста узнать нельзя (content://).
     */
    fun resolvePath(playlistPath: String?, location: String): String? {
        if (isRemote(location)) return null
        val loc = location.removePrefix("file://").replace('\\', '/')
        if (loc.startsWith("/")) return loc
        val dir = playlistPath?.replace('\\', '/')?.substringBeforeLast('/', "")?.takeIf { it.isNotEmpty() } ?: return null
        return normalize("$dir/$loc")
    }

    private fun normalize(path: String): String {
        val parts = ArrayList<String>()
        for (p in path.split('/')) {
            when (p) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts += p
            }
        }
        return "/" + parts.joinToString("/")
    }

    /** Название для списка «Плейлисты»: имя файла без расширения. */
    fun displayName(fileName: String?): String =
        fileName?.substringBeforeLast('.')?.trim()?.takeIf { it.isNotEmpty() }?.take(60) ?: "Открытый плейлист"
}
