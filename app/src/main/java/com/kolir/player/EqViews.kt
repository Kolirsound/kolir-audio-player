// Copyright (c) 2026 KOLAB. All rights reserved.
package com.kolir.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Перевод частоты и усиления в координаты экрана и обратно (логарифмическая ось частот). */
object EqAxis {
    const val DISPLAY_DB = 18f
    private val lnMin = ln(ProEqSettings.MIN_FREQ_HZ)
    private val lnMax = ln(ProEqSettings.MAX_FREQ_HZ)

    fun freqToX(f: Float, left: Float, width: Float): Float =
        left + width * ((ln(f.coerceIn(ProEqSettings.MIN_FREQ_HZ, ProEqSettings.MAX_FREQ_HZ)) - lnMin) / (lnMax - lnMin))

    fun xToFreq(x: Float, left: Float, width: Float): Float {
        val t = ((x - left) / width).coerceIn(0f, 1f)
        return exp(lnMin + (lnMax - lnMin) * t)
    }

    fun dbToY(db: Float, top: Float, height: Float): Float =
        top + height * (0.5f - db.coerceIn(-DISPLAY_DB, DISPLAY_DB) / (2 * DISPLAY_DB))

    fun yToDb(y: Float, top: Float, height: Float): Float =
        ((0.5f - (y - top) / height) * 2 * DISPLAY_DB).coerceIn(-DISPLAY_DB, DISPLAY_DB)
}

/**
 * Кривая АЧХ эквалайзера с узлами полос и спектром под ней.
 * Узел можно тянуть пальцем: по горизонтали — частота, по вертикали — усиление.
 */
class EqCurveView(context: Context) : View(context) {

    var settings: ProEqSettings = ProEqSettings.flat()
        set(value) {
            field = value
            curveDirty = true
            invalidate()
        }
    var selectedBand: Int = 2
        set(value) {
            field = value
            invalidate()
        }

    /** Перетаскивание узла: индекс полосы, новая частота, новое усиление. */
    var onBandDragged: ((Int, Float, Float) -> Unit)? = null
    var onBandSelected: ((Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val spectrum = FloatArray(AudioDspEngine.SPECTRUM_BARS)
    private val grid = ProEqSettings.logGrid(220)
    private var curve = FloatArray(grid.size)
    private var curveDirty = true
    private var dragging = -1

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1C2338")
        strokeWidth = density
    }
    private val zeroPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#34405F")
        strokeWidth = density * 1.2f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#5D6886")
        textSize = 9f * density
    }
    private val spectrumPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3324D6FF")
        style = Paint.Style.FILL
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00F0FF")
        strokeWidth = 2.4f * density
        style = Paint.Style.STROKE
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2200F0FF")
        style = Paint.Style.FILL
    }
    private val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val nodeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0A0B10")
        textSize = 9f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val bypassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF2A85")
        textSize = 12f * density
        isFakeBoldText = true
        textAlign = Paint.Align.RIGHT
    }
    private val path = Path()
    private val rect = RectF()

    private val padL get() = 26f * density
    private val padR get() = 8f * density
    private val padT get() = 8f * density
    private val padB get() = 16f * density

    fun updateSpectrum(bars: FloatArray) {
        for (i in spectrum.indices) {
            val t = bars.getOrElse(i) { 0f }
            spectrum[i] = if (t > spectrum[i]) spectrum[i] * 0.5f + t * 0.5f else spectrum[i] * 0.85f + t * 0.15f
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = padL
        val top = padT
        val w = width - padL - padR
        val h = height - padT - padB
        if (w <= 0 || h <= 0) return

        // Сетка частот и уровней
        for (f in floatArrayOf(20f, 50f, 100f, 200f, 500f, 1000f, 2000f, 5000f, 10000f, 20000f)) {
            val x = EqAxis.freqToX(f, left, w)
            canvas.drawLine(x, top, x, top + h, gridPaint)
            val label = if (f >= 1000) "${(f / 1000).toInt()}k" else f.toInt().toString()
            canvas.drawText(label, x - labelPaint.measureText(label) / 2, height - 3f * density, labelPaint)
        }
        for (db in -18..18 step 6) {
            val y = EqAxis.dbToY(db.toFloat(), top, h)
            canvas.drawLine(left, y, left + w, y, if (db == 0) zeroPaint else gridPaint)
            val label = if (db > 0) "+$db" else db.toString()
            canvas.drawText(label, 2f * density, y + 3f * density, labelPaint)
        }

        // Спектр звучащей музыки под кривой (24 логарифмических полосы 30 Гц – 16 кГц)
        val edges = SpectrumMath.logBarEdges(spectrum.size)
        for (i in spectrum.indices) {
            val x0 = EqAxis.freqToX(edges[i], left, w)
            val x1 = EqAxis.freqToX(edges[i + 1], left, w)
            val barTop = top + h * (1f - spectrum[i].coerceIn(0f, 1f))
            rect.set(x0 + density, barTop, x1 - density, top + h)
            canvas.drawRect(rect, spectrumPaint)
        }

        // Кривая АЧХ
        if (curveDirty) {
            curve = settings.responseCurve(grid)
            curveDirty = false
        }
        path.reset()
        for (i in grid.indices) {
            val x = EqAxis.freqToX(grid[i], left, w)
            val y = EqAxis.dbToY(curve[i], top, h)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        val zeroY = EqAxis.dbToY(0f, top, h)
        val fill = Path(path).apply {
            lineTo(left + w, zeroY)
            lineTo(left, zeroY)
            close()
        }
        val alpha = if (settings.bypass) 70 else 255
        curvePaint.alpha = alpha
        canvas.drawPath(fill, fillPaint)
        canvas.drawPath(path, curvePaint)

        // Узлы полос
        val r = 9f * density
        settings.bands.forEachIndexed { i, b ->
            val x = EqAxis.freqToX(b.freqHz, left, w)
            val y = EqAxis.dbToY(if (b.type.hasGain) b.gainDb else 0f, top, h)
            nodePaint.color = when {
                i == selectedBand -> Color.parseColor("#FF2A85")
                !b.enabled -> Color.parseColor("#3A4462")
                else -> Color.parseColor("#00F0FF")
            }
            nodePaint.alpha = alpha
            canvas.drawCircle(x, y, if (i == selectedBand) r * 1.2f else r, nodePaint)
            canvas.drawText((i + 1).toString(), x, y + 3.2f * density, nodeTextPaint)
        }

        if (settings.bypass) {
            canvas.drawText("BYPASS", left + w - 4f * density, top + 14f * density, bypassPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val left = padL
        val top = padT
        val w = width - padL - padR
        val h = height - padT - padB
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                var best = -1
                var bestDist = 30f * density
                settings.bands.forEachIndexed { i, b ->
                    val x = EqAxis.freqToX(b.freqHz, left, w)
                    val y = EqAxis.dbToY(if (b.type.hasGain) b.gainDb else 0f, top, h)
                    val d = hypot(event.x - x, event.y - y)
                    if (d < bestDist) {
                        bestDist = d
                        best = i
                    }
                }
                if (best < 0) return false
                dragging = best
                selectedBand = best
                onBandSelected?.invoke(best)
                // Не отдаём жест прокрутке экрана, пока тянем узел
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragging < 0) return false
                val b = settings.bands[dragging]
                val f = EqAxis.xToFreq(min(max(event.x, left), left + w), left, w)
                val g = if (b.type.hasGain) EqAxis.yToDb(event.y, top, h) else b.gainDb
                onBandDragged?.invoke(dragging, f, (g * 10).toInt() / 10f)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}

/** Индикаторы уровня: вход, выход (dBFS) и подавление лимитера. */
class LevelMeterView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private var inDb = -60f
    private var outDb = -60f
    private var grDb = 0f
    private var outHold = -60f
    private var holdTime = 0L

    private val bg = Paint().apply { color = Color.parseColor("#0E111C") }
    private val green = Paint().apply { color = Color.parseColor("#22E39A") }
    private val yellow = Paint().apply { color = Color.parseColor("#FFC940") }
    private val red = Paint().apply { color = Color.parseColor("#FF2A55") }
    private val grPaint = Paint().apply { color = Color.parseColor("#FF2A85") }
    private val holdPaint = Paint().apply { color = Color.WHITE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A94B0")
        textSize = 9f * density
    }
    private val rect = RectF()

    /** Значения в дБ; плавное падение как у аппаратных индикаторов. */
    fun update(inputDb: Float, outputDb: Float, gainReductionDb: Float) {
        inDb = if (inputDb > inDb) inputDb else max(inputDb, inDb - 1.2f)
        outDb = if (outputDb > outDb) outputDb else max(outputDb, outDb - 1.2f)
        grDb = if (gainReductionDb < grDb) gainReductionDb else min(gainReductionDb, grDb + 0.4f)
        val now = System.currentTimeMillis()
        if (outDb >= outHold || now - holdTime > 1500) {
            outHold = outDb
            holdTime = now
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val labelW = 30f * density
        val rowH = (height - 4f * density) / 3f
        drawLevel(canvas, "IN", inDb, null, 0f, labelW, rowH)
        drawLevel(canvas, "OUT", outDb, outHold, rowH + 2f * density, labelW, rowH)
        // Подавление лимитера: справа налево, 0…−12 дБ
        val top = 2 * (rowH + 2f * density)
        canvas.drawText("GR", 0f, top + rowH * 0.8f, text)
        rect.set(labelW, top, width.toFloat(), top + rowH)
        canvas.drawRect(rect, bg)
        val frac = (-grDb / 12f).coerceIn(0f, 1f)
        rect.set(width - (width - labelW) * frac, top, width.toFloat(), top + rowH)
        canvas.drawRect(rect, grPaint)
        canvas.drawText(String.format(java.util.Locale.US, "%.1f", grDb), labelW + 4f * density, top + rowH * 0.8f, text)
    }

    private fun drawLevel(c: Canvas, label: String, db: Float, hold: Float?, top: Float, labelW: Float, rowH: Float) {
        c.drawText(label, 0f, top + rowH * 0.8f, text)
        val w = width - labelW
        rect.set(labelW, top, width.toFloat(), top + rowH)
        c.drawRect(rect, bg)
        // Шкала −48…0 dBFS: зелёный до −12, жёлтый до −3, красный выше
        fun x(d: Float) = labelW + w * ((d + 48f) / 48f).coerceIn(0f, 1f)
        val end = x(db)
        rect.set(labelW, top, min(end, x(-12f)), top + rowH); c.drawRect(rect, green)
        if (end > x(-12f)) { rect.set(x(-12f), top, min(end, x(-3f)), top + rowH); c.drawRect(rect, yellow) }
        if (end > x(-3f)) { rect.set(x(-3f), top, end, top + rowH); c.drawRect(rect, red) }
        if (hold != null && hold > -48f) {
            val hx = x(hold)
            rect.set(hx - density, top, hx + density, top + rowH)
            c.drawRect(rect, holdPaint)
        }
    }
}
