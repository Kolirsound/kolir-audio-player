package com.kolir.player

import android.net.Uri

/**
 * Элемент очереди: трек из MediaStore, локальный файл или онлайн-поток.
 * durationMs = 0, если длительность неизвестна (например, для потоков).
 * Ссылки хранятся строками, чтобы модель и её сериализацию можно было проверять юнит-тестами без Android.
 */
data class MediaItem(
    val id: Long,
    val title: String,
    val artist: String,
    val uriString: String,
    val durationMs: Int,
    val isStream: Boolean,
    /** Обложка: content://…/albumart/<id> для треков устройства или логотип станции для радио. */
    val artUriString: String? = null
) {
    val uri: Uri
        get() = Uri.parse(uriString)

    val artUri: Uri?
        get() = artUriString?.let { Uri.parse(it) }

    /** Ключ для избранного и плейлистов: один и тот же трек узнаётся по ссылке. */
    val key: String
        get() = uriString
}
