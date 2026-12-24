// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.eq

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.kolir.player.EqDeviceWatcher
import com.kolir.player.EqProfileCodec
import com.kolir.player.EqProfileResolver
import com.kolir.player.EqSource
import com.kolir.player.KolirEqAudioProcessor
import com.kolir.player.ProEqDsp
import com.kolir.player.ProEqSettings

/**
 * KOLIR EQ: файлы с телефона, эквалайзер из общего ядра, пресеты, профили по устройствам
 * и диагностика. Тот же стиль, что у плеера KOLIR.
 */
@OptIn(UnstableApi::class)
class EqActivity : Activity() {

    companion object {
        private const val PREFS = "kolir_eq_prefs"
        private const val KEY_PROFILES = "device_profiles"
        private const val KEY_MANUAL = "manual_settings"
        private const val REQ_OPEN = 7101
        private const val BG = "#0A0B10"
        private const val CARD = "#141724"
        private const val CARD_STROKE = "#222A42"
        private const val CYAN = "#00F0FF"
        private const val PINK = "#FF2A85"
        private const val TEXT = "#C8D2EC"
        private const val MUTED = "#8A94B0"
        private const val PILL = "#1B2033"
        private const val PILL_STROKE = "#2D3654"
    }

    private val dsp = ProEqDsp()
    private val defaultEq: ProEqSettings = ProEqSettings.PRESETS.first { it.first == "CLUB 128" }.second
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val density by lazy { resources.displayMetrics.density }

    private var profiles: Map<String, ProEqSettings> = emptyMap()
    private var manual: ProEqSettings? = null
    private var deviceKey: String? = null
    private var current: ProEqSettings = defaultEq

    private lateinit var player: ExoPlayer
    private lateinit var watcher: EqDeviceWatcher
    private lateinit var diag: TextView
    private lateinit var nowText: TextView
    private lateinit var playBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profiles = EqProfileCodec.decode(prefs.getString(KEY_PROFILES, null))
        manual = ProEqSettings.fromJson(prefs.getString(KEY_MANUAL, null))

        player = ExoPlayer.Builder(this, renderersFactory()).build()
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playBtn.text = if (isPlaying) "ПАУЗА" else "ИГРАТЬ"
            }
        })

        setContentView(buildUi())
        applyResolution()

        // Сначала UI и плеер, потом наблюдение: первое сообщение о устройстве приходит сразу
        watcher = EqDeviceWatcher(this) { key ->
            deviceKey = key
            applyResolution()
        }
        watcher.start()
    }

    override fun onDestroy() {
        if (::watcher.isInitialized) watcher.stop()
        if (::player.isInitialized) player.release()
        super.onDestroy()
    }

    private fun renderersFactory() = object : DefaultRenderersFactory(this@EqActivity) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean
        ): AudioSink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioProcessors(arrayOf(KolirEqAudioProcessor(dsp)))
            .build()
    }

    // ==================== ВЫБОР НАСТРОЕК ====================

    private fun resolver() = EqProfileResolver(profiles, defaultEq)

    /** Применяет настройки по приоритету: ручной выбор, профиль устройства, по умолчанию. */
    private fun applyResolution() {
        val res = resolver().resolve(deviceKey, manual)
        current = res.settings
        dsp.setSettings(res.settings)
        if (::diag.isInitialized) {
            diag.text = "Источник: ${sourceLabel(res.source)}\n" +
                "Устройство: ${deviceKey ?: "не определено"}\n" +
                "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
        }
    }

    private fun sourceLabel(source: EqSource): String = when (source) {
        EqSource.MANUAL -> "ручной выбор"
        EqSource.DEVICE_PROFILE -> "профиль устройства"
        EqSource.DEFAULT -> "по умолчанию"
    }

    private fun choosePreset(settings: ProEqSettings) {
        manual = settings
        prefs.edit().putString(KEY_MANUAL, settings.toJson()).apply()
        applyResolution()
    }

    private fun saveForDevice() {
        val key = deviceKey
        if (key == null) {
            Toast.makeText(this, "Устройство не определено: профиль не сохранён", Toast.LENGTH_SHORT).show()
            return
        }
        profiles = profiles + (key to current.copy(bypass = false, autoLayerDb = List(ProEqSettings.AUTO_LAYER_FREQS.size) { 0f }))
        manual = null
        prefs.edit()
            .putString(KEY_PROFILES, EqProfileCodec.encode(profiles))
            .remove(KEY_MANUAL)
            .apply()
        applyResolution()
        Toast.makeText(this, "Профиль сохранён для устройства", Toast.LENGTH_SHORT).show()
    }

    private fun resetToProfile() {
        manual = null
        prefs.edit().remove(KEY_MANUAL).apply()
        applyResolution()
    }

    // ==================== ФАЙЛЫ И ВОСПРОИЗВЕДЕНИЕ ====================

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("audio/*")
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_OPEN)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == REQ_OPEN && resultCode == RESULT_OK && uri != null) {
            player.setMediaItem(MediaItem.fromUri(uri))
            player.prepare()
            player.play()
            nowText.text = uri.lastPathSegment ?: "файл"
        }
    }

    private fun togglePlay() {
        if (player.isPlaying) {
            player.pause()
        } else {
            if (player.mediaItemCount == 0) pickFile() else player.play()
        }
    }

    // ==================== ИНТЕРФЕЙС ====================

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(BG))
            setPadding(dp(16), dp(20), dp(16), dp(20))
        }

        root.addView(TextView(this).apply {
            text = "KOLIR EQ"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(CYAN))
        })

        nowText = TextView(this).apply {
            text = "Файл не выбран"
            textSize = 13f
            setTextColor(Color.parseColor(TEXT))
            setPadding(0, dp(4), 0, dp(12))
        }
        root.addView(nowText)

        val transport = row()
        transport.addView(btn("ОТКРЫТЬ ФАЙЛ") { pickFile() })
        playBtn = btn("ИГРАТЬ") { togglePlay() }
        transport.addView(playBtn)
        root.addView(transport)

        root.addView(section("ПРЕСЕТЫ"))
        val presetScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ProEqSettings.PRESETS.forEach { (name, settings) ->
            presetRow.addView(btn(name) { choosePreset(settings) })
        }
        presetScroll.addView(presetRow)
        root.addView(presetScroll)

        val profileRow = row()
        profileRow.addView(btn("В ПРОФИЛЬ УСТРОЙСТВА") { saveForDevice() })
        profileRow.addView(btn("СБРОСИТЬ К ПРОФИЛЮ") { resetToProfile() })
        root.addView(profileRow)

        root.addView(section("ДИАГНОСТИКА"))
        diag = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor(MUTED))
            background = card(CARD, CARD_STROKE, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(diag)

        return ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(BG))
            addView(root)
        }
    }

    private fun section(title: String) = TextView(this).apply {
        text = title
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor(MUTED))
        setPadding(0, dp(14), 0, dp(6))
    }

    private fun row() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun btn(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor(TEXT))
        background = card(PILL, PILL_STROKE, 10)
        setPadding(dp(10), 0, dp(10), 0)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply {
            rightMargin = dp(6)
        }
        setOnClickListener { onClick() }
    }

    private fun card(fill: String, stroke: String, radiusDp: Int) = GradientDrawable().apply {
        setColor(Color.parseColor(fill))
        setStroke(dp(1), Color.parseColor(stroke))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun dp(v: Int): Int = (v * density).toInt()
}
