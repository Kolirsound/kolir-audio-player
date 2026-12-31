// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Ссылка на онлайн-поток из текста «Поделиться» или из другого приложения. Разбор без Android. */
object StreamLink {

    private const val MAX_PLAYLIST_BYTES = 64 * 1024
    private const val TIMEOUT_MS = 8000
    private val URL_IN_TEXT = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

    /** Страницы сервисов: это не поток, открыть их плеером нельзя. */
    private val PAGES = listOf(
        "youtube.com", "youtu.be", "spotify.com", "music.apple.com", "deezer.com", "soundcloud.com", "tidal.com"
    )

    fun extract(text: String?): String? =
        text?.let { URL_IN_TEXT.find(it)?.value?.trimEnd('.', ',', ';', ')', '!', '?') }

    private fun host(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore('?').substringAfterLast('@')
            .substringBefore(':').lowercase(Locale.ROOT)

    fun isServicePage(url: String): Boolean {
        val h = host(url)
        return PAGES.any { h == it || h.endsWith(".$it") }
    }

    /** Имя для списка потоков: заголовок из «Поделиться» или адрес сайта. */
    fun titleFor(url: String, subject: String?): String =
        subject?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("http") }?.take(80) ?: host(url)

    /** .m3u и .pls: это текст со ссылкой на поток, а не сам поток. HLS (.m3u8) плеер открывает сам. */
    fun isPlaylistFile(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return path.endsWith(".m3u") || path.endsWith(".pls")
    }

    /** Первый поток из текста .m3u или .pls. null, если ссылок нет или это на самом деле HLS. */
    fun firstStream(playlist: String): String? {
        if (playlist.contains("#EXT-X-")) return null
        return playlist.lineSequence().map { it.trim() }
            .filterNot { it.startsWith("#") }
            .map { if (it.startsWith("File", ignoreCase = true)) it.substringAfter('=').trim() else it }
            .firstOrNull { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    /** Адрес самого потока. Обращается к сети только для .m3u и .pls, вызывать не из главного потока. */
    fun resolve(url: String): String {
        if (!isPlaylistFile(url)) return url
        return runCatching {
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = TIMEOUT_MS
            c.readTimeout = TIMEOUT_MS
            try {
                val buf = ByteArray(MAX_PLAYLIST_BYTES)
                var n = 0
                c.inputStream.use { input ->
                    while (n < buf.size) {
                        val r = input.read(buf, n, buf.size - n)
                        if (r < 0) break
                        n += r
                    }
                }
                firstStream(String(buf, 0, n, Charsets.UTF_8))
            } finally {
                c.disconnect()
            }
        }.getOrNull() ?: url
    }
}
