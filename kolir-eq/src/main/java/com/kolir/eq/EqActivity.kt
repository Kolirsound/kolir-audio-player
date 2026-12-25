// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.eq

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.kolir.player.EqSource
import com.kolir.player.ProEqSettings
import com.kolir.player.presetNameFor

/**
 * KOLIR EQ: файлы с телефона, эквалайзер из общего ядра, пресеты, профили по устройствам
 * и диагностика. Тот же стиль, что у плеера KOLIR.
 */
class EqActivity : Activity() {

    companion object {
        private const val REQ_OPEN = 7101
        private const val REQ_NOTIFICATIONS = 7102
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

    private val density by lazy { resources.displayMetrics.density }

    private var service: EqPlaybackService? = null
    private var bound = false
    /** Файл выбран раньше, чем подключился сервис. */
    private var pendingUri: Uri? = null

    private lateinit var diag: TextView
    private lateinit var nowText: TextView
    private lateinit var playBtn: Button

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as EqPlaybackService.LocalBinder).service
            service = s
            s.onChanged = { sync() }
            s.onError = { Toast.makeText(this@EqActivity, it, Toast.LENGTH_LONG).show() }
            pendingUri?.let { s.open(it) }
            pendingUri = null
            sync()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        bound = bindService(Intent(this, EqPlaybackService::class.java), connection, Context.BIND_AUTO_CREATE)
        // Без разрешения музыка играет, но не видно уведомления с кнопками
        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
    }

    override fun onDestroy() {
        service?.onChanged = null
        service?.onError = null
        service = null
        if (bound) unbindService(connection)
        bound = false
        super.onDestroy()
    }

    private fun sync() {
        val s = service ?: return
        playBtn.text = if (s.playRequested) "ПАУЗА" else "ИГРАТЬ"
        nowText.text = s.fileName ?: "Файл не выбран"
        val res = s.resolution
        diag.text = "Источник: ${sourceLabel(res.source)}\n" +
            "Пресет: ${presetNameFor(res.settings, ProEqSettings.PRESETS, "свой")}\n" +
            "Устройство: ${s.deviceKey ?: "не определено"}\n" +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"
    }

    private fun sourceLabel(source: EqSource): String = when (source) {
        EqSource.MANUAL -> "ручной выбор"
        EqSource.DEVICE_PROFILE -> "профиль устройства"
        EqSource.DEFAULT -> "по умолчанию"
    }

    private fun saveForDevice() {
        val s = service ?: return
        val text = if (s.saveForDevice()) "Профиль сохранён для устройства"
        else "Устройство не определено: профиль не сохранён"
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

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
        if (requestCode != REQ_OPEN || resultCode != RESULT_OK || uri == null) return
        // Доступ к файлу сохраняется, чтобы открыть его и после перезапуска
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val s = service
        if (s == null) pendingUri = uri else s.open(uri)
    }

    private fun togglePlay() {
        val s = service ?: return
        if (s.hasFile) s.togglePlay() else pickFile()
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
            presetRow.addView(btn(name) { service?.choosePreset(settings) })
        }
        presetScroll.addView(presetRow)
        root.addView(presetScroll)

        val profileRow = row()
        profileRow.addView(btn("В ПРОФИЛЬ УСТРОЙСТВА") { saveForDevice() })
        profileRow.addView(btn("СБРОСИТЬ К ПРОФИЛЮ") { service?.resetToProfile() })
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
