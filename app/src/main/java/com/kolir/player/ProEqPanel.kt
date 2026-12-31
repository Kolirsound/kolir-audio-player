// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Панель профессионального эквалайзера: кривая с узлами, редактор полосы, предусиление,
 * лимитер, A/B, AI Smart EQ, пресеты и индикаторы уровня. Все изменения слышны сразу.
 */
class ProEqPanel(
    private val activity: Activity,
    private val engine: () -> AudioDspEngine?,
    private val onNeedVisualizerPermission: () -> Unit
) {
    private val density = activity.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private var updating = false
    private var selected = 2

    val root: LinearLayout
    private lateinit var curveView: EqCurveView
    private lateinit var meterView: LevelMeterView
    private lateinit var bypassBtn: Button
    private lateinit var bandRow: LinearLayout
    private val bandChips = mutableListOf<Button>()
    private lateinit var bandTitle: TextView
    private lateinit var typeBtn: Button
    private lateinit var onBtn: Button
    private lateinit var freqBar: SeekBar
    private lateinit var freqVal: TextView
    private lateinit var gainBar: SeekBar
    private lateinit var gainVal: TextView
    private lateinit var qBar: SeekBar
    private lateinit var qVal: TextView
    private lateinit var preampBar: SeekBar
    private lateinit var preampVal: TextView
    private lateinit var autoGainSwitch: Switch
    private lateinit var limiterSwitch: Switch
    private lateinit var ceilingBar: SeekBar
    private lateinit var ceilingVal: TextView
    private lateinit var releaseBar: SeekBar
    private lateinit var releaseVal: TextView
    private lateinit var aiSwitch: Switch
    private lateinit var aiInfo: TextView
    private lateinit var presetRow: LinearLayout
    private var presetSignature = ""
    private lateinit var profileInfo: TextView
    private lateinit var saveProfileBtn: Button
    private lateinit var resetProfileBtn: Button
    private lateinit var autoProfileHint: TextView
    private lateinit var autoProfileBtn: Button
    private var captureStatus: TextView? = null
    private var externalSwitch: Switch? = null
    private var externalAllSwitch: Switch? = null
    private var externalStatus: TextView? = null

    private val meterTick = object : Runnable {
        override fun run() {
            engine()?.dsp?.let { meterView.update(it.inputPeakDb, it.outputPeakDb, it.gainReductionDb) }
            updateCaptureStatus()
            updateExternal()
            handler.postDelayed(this, 33L)
        }
    }

    init {
        root = build()
    }

    fun start() {
        handler.removeCallbacks(meterTick)
        handler.post(meterTick)
    }

    fun stop() {
        handler.removeCallbacks(meterTick)
    }

    fun onSpectrum(bars: FloatArray) = curveView.updateSpectrum(bars)

    // ==================== ПОСТРОЕНИЕ ====================

    private fun build(): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = card("#141724", "#222A42", 16)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(activity).apply {
            text = "KOLIR PRO EQ"
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF2A85"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        bypassBtn = smallButton("A/B") {
            val e = engine() ?: return@smallButton
            e.setBypass(!e.settings.bypass)
        }.apply { contentDescription = "Сравнить с исходным звуком (bypass)" }
        header.addView(bypassBtn)
        header.addView(smallButton("СБРОС") { confirmReset() })
        card.addView(header)

        curveView = EqCurveView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(230)).apply {
                topMargin = dp(8)
            }
            background = card("#0B0D16", "#1E2740", 12)
            contentDescription = "Кривая эквалайзера. Тяните узлы полос пальцем"
            onBandSelected = { select(it) }
            onBandDragged = { i, f, g ->
                val e = engine()
                if (e != null) {
                    val b = e.settings.bands[i]
                    e.updateBand(i, b.copy(freqHz = f, gainDb = g, enabled = true))
                }
            }
            setOnLongClickListener { onNeedVisualizerPermission(); true }
        }
        card.addView(curveView)

        meterView = LevelMeterView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(40)).apply {
                topMargin = dp(8)
            }
        }
        card.addView(meterView)

        // Наверху, чтобы включать без долгой прокрутки
        buildExternal(card)

        // Выбор полосы
        val bandScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        bandRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in 0 until ProEqSettings.BAND_COUNT) {
            val chip = Button(activity).apply {
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                isAllCaps = false
                setPadding(dp(8), 0, dp(8), 0)
                minWidth = dp(54)
                minimumWidth = dp(54)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                    rightMargin = dp(5)
                }
                setOnClickListener { select(i) }
            }
            bandChips += chip
            bandRow.addView(chip)
        }
        bandScroll.addView(bandRow)
        card.addView(bandScroll)

        // Редактор выбранной полосы
        val editor = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(6))
            background = card("#0E111C", "#273152", 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val editorHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bandTitle = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        typeBtn = smallButton("BELL") { cycleType() }
        onBtn = smallButton("ON") { toggleBand() }
        editorHeader.addView(bandTitle)
        editorHeader.addView(typeBtn)
        editorHeader.addView(onBtn)
        editor.addView(editorHeader)

        freqVal = valueLabel()
        freqBar = slider(1000) { p -> editBand { it.copy(freqHz = posToFreq(p), enabled = true) } }
        editor.addView(row("ЧАСТОТА", freqVal))
        editor.addView(freqBar)

        gainVal = valueLabel()
        gainBar = slider(360) { p -> editBand { it.copy(gainDb = (p - 180) / 10f, enabled = true) } }
        editor.addView(row("УСИЛЕНИЕ", gainVal))
        editor.addView(gainBar)

        qVal = valueLabel()
        qBar = slider(1000) { p -> editBand { it.copy(q = posToQ(p)) } }
        editor.addView(row("ДОБРОТНОСТЬ (Q)", qVal))
        editor.addView(qBar)
        card.addView(editor)

        // Выход: предусиление и лимитер
        val output = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(6))
            background = card("#0E111C", "#273152", 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        preampVal = valueLabel()
        preampBar = slider(300) { p -> editGlobal { it.copy(preampDb = (p - 180) / 10f) } }
        output.addView(row("ПРЕДУСИЛЕНИЕ", preampVal))
        output.addView(preampBar)

        autoGainSwitch = switch("Авто-компенсация громкости") { c -> editGlobal { it.copy(autoGain = c) } }
        output.addView(autoGainSwitch)
        limiterSwitch = switch("Лимитер с упреждением (защита от перегруза)") { c ->
            editGlobal { it.copy(limiterEnabled = c) }
        }
        output.addView(limiterSwitch)

        ceilingVal = valueLabel()
        ceilingBar = slider(60) { p -> editGlobal { it.copy(ceilingDb = (p - 60) / 10f) } }
        output.addView(row("ПОТОЛОК", ceilingVal))
        output.addView(ceilingBar)

        releaseVal = valueLabel()
        releaseBar = slider(490) { p -> editGlobal { it.copy(releaseMs = 10f + p) } }
        output.addView(row("ВОССТАНОВЛЕНИЕ (RELEASE)", releaseVal))
        output.addView(releaseBar)
        card.addView(output)

        // AI Smart EQ поверх ручной настройки
        aiSwitch = switch("AI Smart EQ (автобаланс поверх ручного EQ)") { c ->
            engine()?.setAiEqEnabled(c)
            if (c) onNeedVisualizerPermission()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        card.addView(aiSwitch)
        aiInfo = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#7FE9FF"))
            setPadding(dp(2), 0, 0, dp(4))
        }
        card.addView(aiInfo)

        // Профиль и диагностика
        profileInfo = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(dp(2), dp(8), 0, dp(4))
        }
        card.addView(profileInfo)
        val profileRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        saveProfileBtn = smallButton("В ПРОФИЛЬ УСТРОЙСТВА") {
            if (engine()?.saveAsDeviceProfile() == false) {
                Toast.makeText(activity, "Устройство не определено: профиль не сохранён", Toast.LENGTH_SHORT).show()
            }
            sync()
        }
        resetProfileBtn = smallButton("СБРОСИТЬ К ПРОФИЛЮ") {
            engine()?.resetManualOverride()
            sync()
        }
        profileRow.addView(saveProfileBtn)
        profileRow.addView(resetProfileBtn)
        card.addView(profileRow)

        autoProfileHint = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#FFB454"))
            setPadding(dp(2), dp(6), 0, dp(4))
        }
        card.addView(autoProfileHint)
        autoProfileBtn = smallButton("ВКЛЮЧИТЬ АВТОПРОФИЛЬ") {
            if (engine()?.enableAutoProfiles() == false) {
                Toast.makeText(activity, "Устройство не определено", Toast.LENGTH_SHORT).show()
            }
            sync()
        }
        card.addView(autoProfileBtn)

        // Пресеты
        val presetHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(6))
        }
        presetHeader.addView(TextView(activity).apply {
            text = "ПРЕСЕТЫ"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#8A94B0"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        presetHeader.addView(smallButton("КОД ЗВУКА") { shareSoundCode() })
        presetHeader.addView(smallButton("+ СОХРАНИТЬ") { promptSavePreset() })
        card.addView(presetHeader)
        val presetScroll = HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false }
        presetRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        presetScroll.addView(presetRow)
        card.addView(presetScroll)

        // Захват звука работает только с Android 10 и только по согласию пользователя
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) buildExperiments(card)

        return card
    }

    /** EQ для YouTube Music, Spotify и других приложений: обрабатывает сам Android, второго звука нет. */
    private fun buildExternal(card: LinearLayout) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = card("#0E111C", "#273152", 12)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        box.addView(TextView(activity).apply {
            text = "ЗВУК ДРУГИХ ПРИЛОЖЕНИЙ"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#8A94B0"))
        })
        if (ExternalEqService.supported) {
            externalSwitch = switch("Эквалайзер для других приложений") { on -> startExternal(on, false) }
            externalAllSwitch = switch("Весь звук телефона") { all -> startExternal(true, all) }
            box.addView(externalSwitch)
            box.addView(externalAllSwitch)
        }
        externalStatus = TextView(activity).apply {
            text = if (ExternalEqService.supported) "" else "Нужен Android 9 или новее"
            textSize = 11f
            setTextColor(Color.parseColor("#C8D2EC"))
        }
        box.addView(externalStatus)
        if (ExternalEqService.supported) {
            box.addView(TextView(activity).apply {
                text = "Действует та же кривая и кнопка A/B. Если приложение не появилось в строке выше, " +
                    "включите «Весь звук телефона». Другие эквалайзеры на это время выключите."
                textSize = 11f
                setTextColor(Color.parseColor("#8A94B0"))
                setPadding(0, dp(4), 0, 0)
            })
        }
        card.addView(box)
    }

    private fun startExternal(on: Boolean, all: Boolean) {
        if (on) {
            engine()?.savePreferences()
            val intent = ExternalEqService.intent(activity, all)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) activity.startForegroundService(intent)
            else activity.startService(intent)
        } else {
            activity.stopService(Intent(activity, ExternalEqService::class.java))
        }
    }

    private fun updateExternal() {
        val main = externalSwitch ?: return
        val all = externalAllSwitch ?: return
        val on = ExternalEqService.running
        val wasUpdating = updating
        updating = true
        if (main.isChecked != on) main.isChecked = on
        if (all.isChecked != ExternalEqService.allSound) all.isChecked = ExternalEqService.allSound
        all.visibility = if (on) View.VISIBLE else View.GONE
        updating = wasUpdating
        val text = "Состояние: ${ExternalEqService.status}"
        externalStatus?.let { if (it.text.toString() != text) it.text = text }
    }

    private fun buildExperiments(card: LinearLayout) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val toggle = smallButton("ЭКСПЕРИМЕНТЫ ▸") {}
        toggle.setOnClickListener {
            val open = box.visibility != View.VISIBLE
            box.visibility = if (open) View.VISIBLE else View.GONE
            toggle.text = if (open) "ЭКСПЕРИМЕНТЫ ▾" else "ЭКСПЕРИМЕНТЫ ▸"
        }
        (toggle.layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        card.addView(toggle)

        box.addView(TextView(activity).apply {
            text = "Захват звука других приложений через запись. Android не даёт заглушить оригинал, " +
                "поэтому звук слышен дважды. Для обычного прослушивания включите переключатель выше."
            textSize = 11f
            setTextColor(Color.parseColor("#8A94B0"))
            setPadding(dp(2), dp(8), 0, dp(4))
        })
        captureStatus = TextView(activity).apply {
            textSize = 11f
            setTextColor(Color.parseColor("#C8D2EC"))
            setPadding(dp(2), 0, 0, dp(6))
        }
        box.addView(captureStatus)
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(smallButton("НАЧАТЬ ЗАХВАТ") {
            activity.startActivity(Intent(activity, CaptureEqActivity::class.java))
        })
        row.addView(smallButton("ОСТАНОВИТЬ") {
            if (CaptureEqService.running) {
                activity.startService(
                    Intent(activity, CaptureEqService::class.java).setAction(CaptureEqService.ACTION_STOP)
                )
            }
        })
        box.addView(row)
        card.addView(box)
    }

    private fun updateCaptureStatus() {
        val text = "Захват: ${CaptureEqService.status}"
        captureStatus?.let { if (it.text.toString() != text) it.text = text }
    }

    // ==================== СИНХРОНИЗАЦИЯ С ДВИЖКОМ ====================

    fun sync() {
        val e = engine() ?: return
        updating = true
        try {
            val s = e.settings
            curveView.settings = s
            curveView.selectedBand = selected

            bypassBtn.text = if (s.bypass) "B: ИСХОДНИК" else "A: EQ"
            styleToggle(bypassBtn, s.bypass, "#FF2A85")

            s.bands.forEachIndexed { i, b ->
                val chip = bandChips[i]
                chip.text = "${i + 1}\n${formatFreq(b.freqHz)}"
                val active = i == selected
                chip.setTextColor(Color.parseColor(if (active) "#0A0B10" else if (b.enabled) "#C8D2EC" else "#5D6886"))
                chip.background = if (active) pill("#00F0FF", "#00F0FF", 10) else pill("#1B2033", "#2D3654", 10)
            }

            val b = s.bands[selected]
            bandTitle.text = "Полоса ${selected + 1}"
            typeBtn.text = b.type.label
            onBtn.text = if (b.enabled) "ВКЛ" else "ВЫКЛ"
            styleToggle(onBtn, b.enabled, "#22E39A")
            freqBar.progress = freqToPos(b.freqHz)
            freqVal.text = formatFreq(b.freqHz) + "Гц"
            gainBar.progress = ((b.gainDb * 10).roundToInt() + 180).coerceIn(0, 360)
            gainBar.isEnabled = b.type.hasGain
            gainVal.text = if (b.type.hasGain) formatDb(b.gainDb) else "—"
            qBar.progress = qToPos(b.q)
            qVal.text = String.format(Locale.US, "%.2f", b.q)

            preampBar.progress = ((s.preampDb * 10).roundToInt() + 180).coerceIn(0, 300)
            val auto = s.autoGainDb()
            preampVal.text = if (s.autoGain && auto < -0.05f) {
                "${formatDb(s.preampDb)} (авто ${formatDb(auto)})"
            } else {
                formatDb(s.preampDb)
            }
            autoGainSwitch.isChecked = s.autoGain
            limiterSwitch.isChecked = s.limiterEnabled
            ceilingBar.progress = ((s.ceilingDb * 10).roundToInt() + 60).coerceIn(0, 60)
            ceilingBar.isEnabled = s.limiterEnabled
            ceilingVal.text = String.format(Locale.US, "%.1f dBFS", s.ceilingDb)
            releaseBar.progress = (s.releaseMs - 10f).roundToInt().coerceIn(0, 490)
            releaseBar.isEnabled = s.limiterEnabled
            releaseVal.text = "${s.releaseMs.roundToInt()} мс"

            aiSwitch.isChecked = e.aiEqEnabled
            aiInfo.text = if (e.aiEqEnabled) {
                val c = e.aiCorrections()
                val names = listOf("Суб", "Бас", "Сер", "Прс", "Верх")
                if (!e.hasVisualizer) "Нужен доступ к анализу звука: долгое нажатие на кривую"
                else names.indices.joinToString("  ") { "${names[it]} ${formatDb(c[it])}" }
            } else {
                ""
            }

            profileInfo.text = diagnosticsText(e)
            saveProfileBtn.isEnabled = e.activeDeviceKey != null
            resetProfileBtn.isEnabled = e.manualOverride && e.hasDeviceProfile
            val manualVisibility = if (e.manualOverride) View.VISIBLE else View.GONE
            autoProfileHint.visibility = manualVisibility
            autoProfileBtn.visibility = manualVisibility
            autoProfileHint.text = if (e.hasDeviceProfile) {
                "Автопрофиль выключен: настройки изменены вручную. Включите, чтобы вернуть профиль этого устройства."
            } else {
                "Автопрофиль выключен: настройки изменены вручную. Включите, чтобы сохранить их для этого устройства " +
                    "и переключать EQ при смене наушников."
            }

            rebuildPresets(e)
        } finally {
            updating = false
        }
    }

    /** Диагностика: что сейчас применено и почему. Без системного захвата чужого звука. */
    private fun diagnosticsText(e: AudioDspEngine): String {
        val source = when (e.eqSource) {
            EqSource.MANUAL -> "ручной выбор"
            EqSource.DEVICE_PROFILE -> "профиль устройства"
            EqSource.DEFAULT -> "настройки по умолчанию"
        }
        val device = e.activeDeviceKey ?: "не определено"
        return "Источник: $source\n" +
            "Устройство: $device\n" +
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · обработка: KOLIR PRO EQ внутри плеера"
    }

    private fun rebuildPresets(e: AudioDspEngine) {
        val names = e.presetNames()
        val signature = names.joinToString("|") + "#" + e.activePresetName
        if (signature == presetSignature) return
        presetSignature = signature
        presetRow.removeAllViews()
        for (name in names) {
            val active = name == e.activePresetName
            presetRow.addView(Button(activity).apply {
                text = name
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), 0, dp(12), 0)
                setTextColor(Color.parseColor(if (active) "#0A0B10" else "#C8D2EC"))
                background = if (active) pill("#00F0FF", "#00F0FF", 12)
                else pill("#1B2033", if (e.isUserPreset(name)) "#FF2A85" else "#2D3654", 12)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                    rightMargin = dp(6)
                }
                setOnClickListener { engine()?.applyPreset(name) }
                if (e.isUserPreset(name)) {
                    setOnLongClickListener {
                        AlertDialog.Builder(activity)
                            .setTitle("Удалить пресет «$name»?")
                            .setPositiveButton("Удалить") { _, _ -> engine()?.deleteUserPreset(name) }
                            .setNegativeButton("Отмена", null)
                            .show()
                        true
                    }
                }
            })
        }
    }

    // ==================== ДЕЙСТВИЯ ====================

    private fun select(i: Int) {
        selected = i.coerceIn(0, ProEqSettings.BAND_COUNT - 1)
        sync()
    }

    private fun editBand(f: (EqBand) -> EqBand) {
        if (updating) return
        val e = engine() ?: return
        e.updateBand(selected, f(e.settings.bands[selected]))
    }

    private fun editGlobal(f: (ProEqSettings) -> ProEqSettings) {
        if (updating) return
        val e = engine() ?: return
        e.updateSettings(f(e.settings))
    }

    private fun cycleType() {
        editBand { b ->
            val types = FilterType.values()
            val next = types[(b.type.ordinal + 1) % types.size]
            val q = if (next == FilterType.PEAK) 1.0f else 0.71f
            b.copy(type = next, q = q, enabled = true)
        }
    }

    private fun toggleBand() = editBand { it.copy(enabled = !it.enabled) }

    private fun confirmReset() {
        AlertDialog.Builder(activity)
            .setTitle("Сбросить эквалайзер?")
            .setItems(arrayOf("Сбросить полосу ${selected + 1}", "Сбросить всё (FLAT)")) { _, which ->
                val e = engine() ?: return@setItems
                if (which == 0) {
                    e.updateBand(selected, ProEqSettings.defaultBands()[selected])
                } else {
                    e.applyPreset("FLAT")
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun promptSavePreset() {
        val input = EditText(activity).apply {
            hint = "Например: KOLIR LIVE"
            isSingleLine = true
        }
        val frame = FrameLayout(activity).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            addView(input)
        }
        AlertDialog.Builder(activity)
            .setTitle("Сохранить пресет")
            .setView(frame)
            .setPositiveButton("Сохранить") { _, _ ->
                val ok = engine()?.saveUserPreset(input.text.toString()) == true
                if (!ok) Toast.makeText(activity, "Введите новое имя пресета", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    /** Копирует код звука и открывает «Поделиться»: в студии KOLAB его вставляют в «Звук плеера KOLIR». */
    private fun shareSoundCode() {
        val code = engine()?.soundCode() ?: return
        val text = "KOLIR PRO EQ: код звука для студии KOLAB\n$code"
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("KOLIR sound code", code))
        Toast.makeText(activity, "Код звука скопирован", Toast.LENGTH_SHORT).show()
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            activity.startActivity(Intent.createChooser(send, "Код звука KOLIR"))
        } catch (_: Throwable) {
            // Нет приложений для отправки: код уже в буфере обмена
        }
    }

    // ==================== ШКАЛЫ ====================

    private val lnFMin = ln(ProEqSettings.MIN_FREQ_HZ)
    private val lnFMax = ln(ProEqSettings.MAX_FREQ_HZ)
    private val lnQMin = ln(ProEqSettings.MIN_Q)
    private val lnQMax = ln(ProEqSettings.MAX_Q)

    private fun posToFreq(p: Int) = exp(lnFMin + (lnFMax - lnFMin) * p / 1000f)
    private fun freqToPos(f: Float) = ((ln(f) - lnFMin) / (lnFMax - lnFMin) * 1000f).roundToInt().coerceIn(0, 1000)
    private fun posToQ(p: Int) = exp(lnQMin + (lnQMax - lnQMin) * p / 1000f)
    private fun qToPos(q: Float) = ((ln(q) - lnQMin) / (lnQMax - lnQMin) * 1000f).roundToInt().coerceIn(0, 1000)

    private fun formatFreq(f: Float): String =
        if (f >= 1000f) String.format(Locale.US, if (f >= 10000f) "%.0fk" else "%.1fk", f / 1000f)
        else f.roundToInt().toString()

    private fun formatDb(db: Float): String = String.format(Locale.US, "%s%.1f dB", if (db > 0.05f) "+" else "", db)

    // ==================== ЭЛЕМЕНТЫ UI ====================

    private fun dp(v: Int): Int = (v * density).roundToInt()

    private fun card(fill: String, stroke: String, r: Int) = GradientDrawable().apply {
        setColor(Color.parseColor(fill))
        setStroke(dp(1), Color.parseColor(stroke))
        cornerRadius = dp(r).toFloat()
    }

    private fun pill(fill: String, stroke: String, r: Int) = card(fill, stroke, r)

    private fun styleToggle(btn: Button, on: Boolean, color: String) {
        btn.setTextColor(Color.parseColor(if (on) "#0A0B10" else "#C8D2EC"))
        btn.background = if (on) pill(color, color, 10) else pill("#1B2033", "#2D3654", 10)
    }

    private fun smallButton(label: String, onClick: () -> Unit) = Button(activity).apply {
        text = label
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor("#C8D2EC"))
        background = pill("#1B2033", "#2D3654", 10)
        setPadding(dp(10), 0, dp(10), 0)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply {
            leftMargin = dp(6)
        }
        setOnClickListener { onClick() }
    }

    private fun valueLabel() = TextView(activity).apply {
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(Color.parseColor("#00F0FF"))
    }

    private fun row(title: String, value: TextView): View = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(6), 0, 0)
        addView(TextView(activity).apply {
            text = title
            textSize = 11f
            setTextColor(Color.parseColor("#B5C0DC"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        addView(value)
    }

    private fun slider(max: Int, onChange: (Int) -> Unit) = SeekBar(activity).apply {
        this.max = max
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && !updating) onChange(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun switch(label: String, onChange: (Boolean) -> Unit) = Switch(activity).apply {
        text = label
        textSize = 13f
        setTextColor(Color.WHITE)
        setPadding(0, dp(6), 0, dp(6))
        setOnCheckedChangeListener { _, checked -> if (!updating) onChange(checked) }
    }
}
