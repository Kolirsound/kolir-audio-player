package com.kolir.player

import android.net.Uri

/**
 * Элемент очереди: трек из MediaStore, локальный файл или онлайн-поток.
 * durationMs = 0, если длительность неизвестна (например, для потоков).
 */
data class MediaItem(
    val id: Long,
    val title: String,
    val artist: String,
    val uri: Uri,
    val durationMs: Int,
    val isStream: Boolean
)
