// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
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
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refresh()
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
    }

    private fun refresh() {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .map { it.type to it.productName?.toString() }
        val key = EqDeviceKey.chooseActive(outputs)
        if (key != lastKey) {
            lastKey = key
            onActiveDeviceChanged(key)
        }
    }
}
