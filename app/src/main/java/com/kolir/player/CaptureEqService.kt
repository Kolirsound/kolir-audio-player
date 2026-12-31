// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.util.Log

/**
 * ЭКСПЕРИМЕНТ (Фаза 2). Захват звука других приложений через AudioPlaybackCapture,
 * обработка KOLIR PRO EQ и вывод копии. Оригинал других приложений продолжает играть:
 * заменить его нельзя, поэтому звук слышен дважды. Нужен для замеров, а не как готовая функция.
 *
 * Ограничения, которые соблюдаются:
 *  - пользователь подтверждает захват системным диалогом MediaProjection;
 *  - приложения, запретившие захват (allowAudioPlaybackCapture=false), система не отдаёт;
 *  - собственный звук KOLIR исключается по UID, чтобы не было петли обратной связи;
 *  - микрофон не используется.
 * Работает только на Android 10+ (API 29).
 */
class CaptureEqService : Service() {

    companion object {
        const val ACTION_START = "com.kolir.player.capture.START"
        const val ACTION_STOP = "com.kolir.player.capture.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val TAG = "KolirCapture"
        private const val CHANNEL_ID = "kolir_capture_eq"
        private const val NOTIF_ID = 4201
        private const val RATE = 48000
        private const val CHANNELS = 2
        private const val FRAMES = 480
        private const val PREFS_NAME = "kolir_pro_eq_prefs"
        private const val KEY_SETTINGS = "settings"

        private const val STOPPED = "остановлен"

        /** Состояние для панели: идёт ли захват и краткий текст для диагностики. */
        @Volatile var running = false
            private set
        @Volatile var status = STOPPED
            private set
    }

    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var worker: Thread? = null
    private val dsp = ProEqDsp()
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture(STOPPED)
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            status = "нужен Android 10 или новее"
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForegroundCompat()
        } catch (e: Throwable) {
            Log.w(TAG, "Foreground не разрешён", e)
            stopCapture("не запущен: система не разрешила фоновую работу")
            return START_NOT_STICKY
        }
        val code = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val data = intent?.getParcelableExtraCompat(EXTRA_DATA)
        if (code == 0 || data == null) {
            stopCapture("не запущен: нет согласия на захват")
            return START_NOT_STICKY
        }
        startCapture(code, data)
        return START_NOT_STICKY
    }

    private fun startCapture(code: Int, data: Intent) {
        if (running) return
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(code, data) ?: throw IllegalStateException("MediaProjection недоступен")
            projection = mp
            // Android 14: обязателен callback, иначе захват не остановится при отзыве доступа
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    Log.i(TAG, "Доступ к захвату отозван пользователем")
                    if (running) stopCapture("остановлен: доступ к захвату отозван")
                }
            }, Handler(Looper.getMainLooper()))

            val config = AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .excludeUid(Process.myUid())
                .build()

            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val inMin = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
            val rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(inMin, FRAMES * CHANNELS * 4 * 4))
                .build()
            record = rec

            val outFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val outMin = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
            val tr = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(outFormat)
                .setBufferSizeInBytes(maxOf(outMin, FRAMES * CHANNELS * 4 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = tr

            val settings = ProEqSettings.fromJson(
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_SETTINGS, null)
            ) ?: ProEqSettings.flat()
            dsp.setSettings(settings)
            dsp.configure(RATE, CHANNELS)

            running = true
            status = "захват работает: оригинал тоже слышен"
            rec.startRecording()
            tr.play()
            worker = Thread({ loop(rec, tr) }, "kolir-capture-eq").apply { start() }
        } catch (e: Throwable) {
            Log.w(TAG, "Захват не запущен", e)
            stopCapture("не запущен: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun loop(rec: AudioRecord, tr: AudioTrack) {
        val buf = FloatArray(FRAMES * CHANNELS)
        while (running) {
            val n = rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
            if (n <= 0) {
                if (n < 0) {
                    Log.w(TAG, "Ошибка чтения AudioRecord: $n")
                    Handler(Looper.getMainLooper()).post { if (running) stopCapture("остановлен: ошибка чтения звука ($n)") }
                    break
                }
                continue
            }
            dsp.process(buf, n / CHANNELS)
            tr.write(buf, 0, n, AudioTrack.WRITE_BLOCKING)
        }
    }

    /** [reason] остаётся на панели, поэтому повторная остановка (onStop, onDestroy) его не затирает. */
    private fun stopCapture(reason: String) {
        if (stopping) return
        stopping = true
        running = false
        status = reason
        runCatching { worker?.join(500) }
        worker = null
        runCatching { record?.stop() }
        runCatching { record?.release() }
        record = null
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
        stopping = false
    }

    override fun onDestroy() {
        if (running) stopCapture(STOPPED)
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Захват звука (эксперимент)", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("KOLIR EQ: захват звука (эксперимент)")
            .setContentText("Оригинал звука других приложений тоже играет")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.getParcelableExtraCompat(name: String): Intent? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(name, Intent::class.java)
        else getParcelableExtra(name) as? Intent
}
