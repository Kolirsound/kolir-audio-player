// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.annotation.TargetApi
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.audiofx.AudioEffect
import android.media.audiofx.DynamicsProcessing
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log

/**
 * Эквалайзер для звука других приложений без захвата и без второго звука. Кривая KOLIR PRO EQ
 * передаётся системному эффекту DynamicsProcessing (Android 9+), и его обрабатывает сам Android
 * прямо в аудиосессии чужого приложения.
 *
 * Сессию приложение объявляет само (ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION). Для тех, кто не объявляет,
 * есть режим всего звука (сессия 0): Android считает его устаревшим, и на части телефонов он не работает.
 *
 * Собственный звук плеера сюда не попадает: у него своя обработка ([KolirEqAudioProcessor]).
 */
class ExternalEqService : Service() {

    companion object {
        const val ACTION_START = "com.kolir.player.externaleq.START"
        const val ACTION_STOP = "com.kolir.player.externaleq.STOP"
        const val EXTRA_ALL_SOUND = "all_sound"
        private const val TAG = "KolirExternalEq"
        private const val CHANNEL_ID = "kolir_external_eq"
        private const val NOTIF_ID = 4301
        private const val CHANNELS = 2
        private const val PRIORITY = 1000
        private const val UPDATE_MS = 60L
        /** Окно анализа: чем оно длиннее, тем точнее бас. Звук отстаёт примерно на это же время. */
        private const val FRAME_MS = 40f

        private val main = Handler(Looper.getMainLooper())
        private var instance: ExternalEqService? = null
        private var ownPlaying = false
        private var bypass = false

        val supported: Boolean
            get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

        val running: Boolean
            get() = instance != null

        val allSound: Boolean
            get() = instance?.sessions?.allSound == true

        /** Состояние для панели. */
        val status: String
            get() = instance?.statusText() ?: "выключен"

        fun intent(context: Context, allSound: Boolean): Intent =
            Intent(context, ExternalEqService::class.java).setAction(ACTION_START).putExtra(EXTRA_ALL_SOUND, allSound)

        /** Плеер сообщает, играет ли он сам: иначе в режиме всего звука его EQ применился бы дважды. */
        fun setOwnPlaying(playing: Boolean) {
            ownPlaying = playing
            instance?.let {
                it.sessions.ownPlaying = playing
                it.syncEffects()
            }
        }

        /** Кнопка A/B действует и на чужой звук. */
        fun setBypass(value: Boolean) {
            if (bypass == value) return
            bypass = value
            instance?.scheduleUpdate()
        }
    }

    private val sessions by lazy { ExternalSessions(packageName) }
    private val effects = HashMap<Int, DynamicsProcessing>()
    private val failed = HashSet<Int>()
    private val prefs by lazy { getSharedPreferences(AudioDspEngine.PREFS_NAME, Context.MODE_PRIVATE) }
    private val applyUpdate = Runnable { updateEffects() }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AudioDspEngine.KEY_SETTINGS) scheduleUpdate()
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val session = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, AudioEffect.ERROR_BAD_VALUE)
            val changed = when (intent.action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION ->
                    sessions.open(session, intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME))
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> sessions.close(session)
                else -> false
            }
            if (changed) {
                failed.remove(session)
                syncEffects()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !supported) {
            stopSelf()
            return START_NOT_STICKY
        }
        val first = instance == null
        sessions.allSound = intent?.getBooleanExtra(EXTRA_ALL_SOUND, false) ?: false
        sessions.ownPlaying = ownPlaying
        try {
            startForegroundCompat()
        } catch (e: Throwable) {
            Log.w(TAG, "Foreground не разрешён", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (first) {
            instance = this
            listen()
        }
        failed.clear()
        syncEffects()
        // После нехватки памяти система вернёт службу с тем же режимом
        return START_REDELIVER_INTENT
    }

    private fun listen() {
        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        // Сообщения приходят от чужих приложений, поэтому приёмник открыт наружу
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            runCatching { unregisterReceiver(receiver) }
            prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        }
        main.removeCallbacks(applyUpdate)
        effects.values.forEach { release(it) }
        effects.clear()
        super.onDestroy()
    }

    private fun currentPlan(): SystemEqPlan {
        val s = ProEqSettings.fromJson(prefs.getString(AudioDspEngine.KEY_SETTINGS, null)) ?: ProEqSettings.flat()
        return SystemEqPlan.from(s.copy(bypass = bypass))
    }

    private fun syncEffects() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        val targets = sessions.targets()
        (effects.keys - targets).forEach { id -> effects.remove(id)?.let { release(it) } }
        val missing = targets.filter { it !in effects && it !in failed }
        if (missing.isNotEmpty()) {
            val plan = currentPlan()
            for (id in missing) {
                val fx = create(id, plan)
                if (fx == null) failed += id else effects[id] = fx
            }
        }
        refreshNotification()
    }

    @TargetApi(Build.VERSION_CODES.P)
    private fun create(session: Int, plan: SystemEqPlan): DynamicsProcessing? = try {
        val config = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, CHANNELS,
            true, SystemEqPlan.BANDS,
            false, 0,
            false, 0,
            true
        )
            .setPreferredFrameDuration(FRAME_MS)
            .setInputGainAllChannelsTo(plan.inputGainDb)
            .setPreEqAllChannelsTo(eqStage(plan))
            .setLimiterAllChannelsTo(limiter(plan))
            .build()
        DynamicsProcessing(PRIORITY, session, config).also { it.setEnabled(plan.enabled) }
    } catch (e: Throwable) {
        Log.w(TAG, "Эффект не создан для сессии $session", e)
        null
    }

    @TargetApi(Build.VERSION_CODES.P)
    private fun eqStage(plan: SystemEqPlan) =
        DynamicsProcessing.Eq(true, true, SystemEqPlan.BANDS).also { eq ->
            for (i in 0 until SystemEqPlan.BANDS) {
                eq.setBand(i, DynamicsProcessing.EqBand(true, plan.cutoffsHz[i], plan.gainsDb[i]))
            }
        }

    @TargetApi(Build.VERSION_CODES.P)
    private fun limiter(plan: SystemEqPlan) =
        DynamicsProcessing.Limiter(true, plan.limiterEnabled, 0, 1f, plan.releaseMs, 20f, plan.ceilingDb, 0f)

    private fun scheduleUpdate() {
        main.removeCallbacks(applyUpdate)
        main.postDelayed(applyUpdate, UPDATE_MS)
    }

    private fun updateEffects() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P || effects.isEmpty()) return
        val plan = currentPlan()
        val broken = ArrayList<Int>()
        for ((id, fx) in effects) {
            try {
                fx.setInputGainAllChannelsTo(plan.inputGainDb)
                fx.setPreEqAllChannelsTo(eqStage(plan))
                fx.setLimiterAllChannelsTo(limiter(plan))
                fx.setEnabled(plan.enabled)
            } catch (e: Throwable) {
                Log.w(TAG, "Эффект сессии $id потерян", e)
                broken += id
            }
        }
        if (broken.isNotEmpty()) {
            broken.forEach { id -> effects.remove(id)?.let { release(it) } }
            syncEffects()
        }
    }

    private fun release(fx: AudioEffect) {
        runCatching { fx.release() }
    }

    private fun statusText(): String {
        if (sessions.allSound) {
            return when {
                sessions.ownPlaying -> "сейчас играет KOLIR Player, у него свой EQ"
                effects.isNotEmpty() -> "работает на весь звук телефона"
                else -> "этот телефон не разрешает EQ на весь звук"
            }
        }
        val names = sessions.packages().map { appName(it) }
        return when {
            effects.isNotEmpty() -> "работает: " + names.joinToString().ifEmpty { "приложение без имени" }
            sessions.targets().isNotEmpty() -> "телефон не разрешил EQ для: " + names.joinToString()
            else -> "ждёт музыку. Если она уже играет, поставьте её на паузу и включите снова"
        }
    }

    private fun appName(pkg: String): String = runCatching {
        packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrDefault(pkg)

    // ==================== УВЕДОМЛЕНИЕ ====================

    private fun notification(): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ExternalEqService::class.java).setAction(ACTION_STOP), flags
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return builder
            .setContentTitle("KOLIR EQ для других приложений")
            .setContentText(statusText())
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "Выключить", stop).build())
            .build()
    }

    private fun refreshNotification() {
        if (instance !== this) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notification())
    }

    private fun startForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Эквалайзер для других приложений", NotificationManager.IMPORTANCE_LOW)
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification())
        }
    }
}
