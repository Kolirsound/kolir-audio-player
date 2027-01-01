// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaButtonReceiver

/**
 * Кнопка Play на наушниках, когда плеер закрыт: запускает сохранённую очередь с того же места.
 * Пока плеер работает, кнопки принимает его медиасессия, и сюда они не доходят.
 */
@OptIn(UnstableApi::class)
class HeadsetButtonReceiver : MediaButtonReceiver() {

    /** Играть нечего — не запускаем: пустой фоновый сервис Android закрыл бы с ошибкой. */
    override fun shouldStartForegroundService(context: Context, intent: Intent): Boolean =
        PlaybackService.hasSavedQueue(context)
}
