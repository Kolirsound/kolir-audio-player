// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Следит за выходами звука и сообщает ключ активного устройства для профилей EQ.
 * Не использует микрофон и не требует разрешений: только список выходов и события их изменения.
 */
class EqDeviceWatcher(context: Context, private val onActiveDeviceChanged: (String?) -> Unit) {

    private val audioManager = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private var lastKey: String? = null
    private var started = false

    private val callback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = onDevicesChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = onDevicesChanged()
    }

    private val delayedRefresh = Runnable { refresh() }

    private fun onDevicesChanged() {
        refresh()
        // Система переводит звук на новое устройство не мгновенно: проверяем ещё раз
        handler.removeCallbacks(delayedRefresh)
        handler.postDelayed(delayedRefresh, ROUTE_SETTLE_MS)
    }

    /** Запускает наблюдение и сразу сообщает текущее устройство. */
    fun start() {
        if (started) return
        started = true
        audioManager.registerAudioDeviceCallback(callback, handler)
        refresh()
    }

    fun stop() {
        if (!started) return
        started = false
        audioManager.unregisterAudioDeviceCallback(callback)
        handler.removeCallbacks(delayedRefresh)
    }

    private fun refresh() {
        val key = routedKey() ?: EqDeviceKey.chooseActive(describe(audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).asList()))
        if (key != lastKey) {
            lastKey = key
            onActiveDeviceChanged(key)
        }
    }

    /** Куда система на самом деле выводит музыку (Android 13+): важно, когда выходов подключено несколько. */
    private fun routedKey(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val music = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        return runCatching { EqDeviceKey.chooseActive(describe(audioManager.getAudioDevicesForAttributes(music))) }.getOrNull()
    }

    private fun describe(devices: List<AudioDeviceInfo>) = devices.map { it.type to it.productName?.toString() }

    private companion object {
        const val ROUTE_SETTLE_MS = 700L
    }
}
