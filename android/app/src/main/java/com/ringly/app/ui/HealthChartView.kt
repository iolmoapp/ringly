package com.ringly.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor

/**
 * LoraFit-style chronological graphical bar chart in the Saturn emerald -> teal -> sky-blue theme:
 *  - RANGE: vertical Min-to-Max gradient bars with luminous Avg dot (Heart Rate, SpO2, Skin Temp)
 *  - STEPS: daily step columns with value labels
 *  - SLEEP: stacked Deep / Light / REM / Awake nightly columns
 */
class HealthChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    data class RangeBar(
        val label: String,
        val min: Double,
        val max: Double,
        val avg: Double,
    )

    data class ColumnBar(
        val label: String,
        val value: Double,
        val displayValue: String,
    )

    data class SleepBar(
        val label: String,
        val deepMin: Int,
        val lightMin: Int,
        val remMin: Int,
        val awakeMin: Int,
    )

    private enum class Mode { RANGE, COLUMN, SLEEP }

    private var mode = Mode.RANGE
    private var rangeBars: List<RangeBar> = emptyList()
    private var columnBars: List<ColumnBar> = emptyList()
    private var sleepBars: List<SleepBar> = emptyList()
    private var unitSuffix: String = ""
    private var decimals: Int = 0

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#18342F")
        strokeWidth = 2f
    }
    private val axisTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7FA9A0")
        textSize = 28f
    }
    private val valueTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ECFDF8")
        textSize = 26f
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#22D37A")
    }
    private val dotStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#050C0B")
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7FA9A0")
        textSize = 34f
        textAlign = Paint.Align.CENTER
    }
    private val rect = RectF()

    fun setRangeData(bars: List<RangeBar>, unit: String, decimalPlaces: Int = 0) {
        mode = Mode.RANGE
        rangeBars = bars
        unitSuffix = unit
        decimals = decimalPlaces
        invalidate()
    }

    fun setColumnData(bars: List<ColumnBar>) {
        mode = Mode.COLUMN
        columnBars = bars
        invalidate()
    }

    fun setSleepData(bars: List<SleepBar>) {
        mode = Mode.SLEEP
        sleepBars = bars
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val d = resources.displayMetrics.density
        axisTextPaint.textSize = 10.5f * d
        valueTextPaint.textSize = 10f * d
        emptyPaint.textSize = 13f * d
        gridPaint.strokeWidth = 1f * d

        val padLeft = 40f * d
        val padRight = 14f * d
        val padTop = 22f * d
        val padBottom = 28f * d
        val chartW = (w - padLeft - padRight).coerceAtLeast(1f)
        val chartH = (h - padTop - padBottom).coerceAtLeast(1f)

        when (mode) {
            Mode.RANGE -> drawRangeChart(canvas, padLeft, padTop, chartW, chartH, d)
            Mode.COLUMN -> drawColumnChart(canvas, padLeft, padTop, chartW, chartH, d)
            Mode.SLEEP -> drawSleepChart(canvas, padLeft, padTop, chartW, chartH, d)
        }
    }

    private fun drawRangeChart(canvas: Canvas, left: Float, top: Float, chartW: Float, chartH: Float, d: Float) {
        if (rangeBars.isEmpty()) {
            canvas.drawText("No measurements recorded yet", width / 2f, height / 2f, emptyPaint)
            return
        }
        val rawMin = rangeBars.minOf { it.min }
        val rawMax = rangeBars.maxOf { it.max }
        val pad = if (decimals > 0) 0.6 else 6.0
        val yMax = if (unitSuffix == "%") ceil(rawMax + pad).coerceAtMost(100.0) else ceil(rawMax + pad)
        val yMin = if (unitSuffix == "%") {
            floor(rawMin - pad).coerceAtLeast(0.0).coerceAtMost(yMax - 4.0)
        } else {
            floor(rawMin - pad)
        }
        val span = (yMax - yMin).coerceAtLeast(1.0)

        drawHorizontalGrid(canvas, left, top, chartW, chartH, yMin, yMax, d)

        val count = rangeBars.size
        val slotW = chartW / count.coerceAtLeast(1)
        val barW = (slotW * 0.44f).coerceIn(7f * d, 18f * d)
        val labelStep = if (count > 8) 2 else 1

        rangeBars.forEachIndexed { idx, b ->
            val cx = left + slotW * idx + slotW / 2f
            val yTop = top + chartH * (1f - ((b.max - yMin) / span).toFloat())
            val yBot = top + chartH * (1f - ((b.min - yMin) / span).toFloat())
            val yAvg = top + chartH * (1f - ((b.avg - yMin) / span).toFloat())

            val actualTop = minOf(yTop, yBot - 6f * d)
            val actualBot = maxOf(yBot, actualTop + 6f * d)

            barPaint.shader = LinearGradient(
                cx, actualTop, cx, actualBot,
                intArrayOf(Color.parseColor("#38BDF8"), Color.parseColor("#14B8A6"), Color.parseColor("#22D37A")),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP,
            )
            rect.set(cx - barW / 2f, actualTop, cx + barW / 2f, actualBot)
            canvas.drawRoundRect(rect, barW / 2f, barW / 2f, barPaint)

            // Luminous average marker dot
            val dotR = (barW * 0.46f).coerceIn(4f * d, 6.5f * d)
            canvas.drawCircle(cx, yAvg, dotR + 1.5f * d, dotStrokePaint)
            canvas.drawCircle(cx, yAvg, dotR, dotPaint)

            if (count <= 7 || idx == count - 1) {
                val topTxt = if (decimals > 0) "%.1f".format(b.avg) else "${b.avg.toInt()}"
                canvas.drawText(topTxt, cx, actualTop - 5f * d, valueTextPaint)
            }
            if (idx % labelStep == 0 || idx == count - 1) {
                axisTextPaint.textAlign = Paint.Align.CENTER
                canvas.drawText(b.label, cx, top + chartH + 18f * d, axisTextPaint)
            }
        }
    }

    private fun drawColumnChart(canvas: Canvas, left: Float, top: Float, chartW: Float, chartH: Float, d: Float) {
        if (columnBars.isEmpty()) {
            canvas.drawText("No step records yet", width / 2f, height / 2f, emptyPaint)
            return
        }
        val yMax = (columnBars.maxOf { it.value } * 1.15).coerceAtLeast(1000.0)
        drawHorizontalGrid(canvas, left, top, chartW, chartH, 0.0, yMax, d)

        val count = columnBars.size
        val slotW = chartW / count
        val barW = (slotW * 0.52f).coerceIn(10f * d, 26f * d)

        columnBars.forEachIndexed { idx, b ->
            val cx = left + slotW * idx + slotW / 2f
            val hFrac = (b.value / yMax).toFloat().coerceIn(0.04f, 1f)
            val yTop = top + chartH * (1f - hFrac)
            val yBot = top + chartH

            barPaint.shader = LinearGradient(
                cx, yTop, cx, yBot,
                intArrayOf(Color.parseColor("#38BDF8"), Color.parseColor("#22D37A")),
                null,
                Shader.TileMode.CLAMP,
            )
            rect.set(cx - barW / 2f, yTop, cx + barW / 2f, yBot)
            canvas.drawRoundRect(rect, 6f * d, 6f * d, barPaint)
            canvas.drawText(b.displayValue, cx, yTop - 5f * d, valueTextPaint)

            axisTextPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(b.label, cx, top + chartH + 18f * d, axisTextPaint)
        }
    }

    private fun drawSleepChart(canvas: Canvas, left: Float, top: Float, chartW: Float, chartH: Float, d: Float) {
        if (sleepBars.isEmpty()) {
            canvas.drawText("No sleep sessions synced yet", width / 2f, height / 2f, emptyPaint)
            return
        }
        val maxMin = sleepBars.maxOf { (it.deepMin + it.lightMin + it.remMin + it.awakeMin).coerceAtLeast(60) }
            .toDouble() * 1.15
        drawHorizontalGrid(canvas, left, top, chartW, chartH, 0.0, maxMin / 60.0, d, suffix = "h")

        val count = sleepBars.size
        val slotW = chartW / count
        val barW = (slotW * 0.50f).coerceIn(12f * d, 28f * d)
        barPaint.shader = null

        sleepBars.forEachIndexed { idx, b ->
            val cx = left + slotW * idx + slotW / 2f
            var cursorY = top + chartH

            fun drawSeg(mins: Int, colorHex: String) {
                if (mins <= 0) return
                val segH = (mins / maxMin).toFloat() * chartH
                barPaint.color = Color.parseColor(colorHex)
                rect.set(cx - barW / 2f, cursorY - segH, cx + barW / 2f, cursorY)
                canvas.drawRoundRect(rect, 4f * d, 4f * d, barPaint)
                cursorY -= segH + 1.5f * d
            }

            drawSeg(b.deepMin, "#0D9488")
            drawSeg(b.lightMin, "#22D37A")
            drawSeg(b.remMin, "#38BDF8")
            drawSeg(b.awakeMin, "#64748B")

            val total = b.deepMin + b.lightMin + b.remMin
            val lbl = "${total / 60}h${if (total % 60 > 0) "${total % 60}m" else ""}"
            canvas.drawText(lbl, cx, cursorY - 4f * d, valueTextPaint)

            axisTextPaint.textAlign = Paint.Align.CENTER
            canvas.drawText(b.label, cx, top + chartH + 18f * d, axisTextPaint)
        }
    }

    private fun drawHorizontalGrid(
        canvas: Canvas,
        left: Float,
        top: Float,
        chartW: Float,
        chartH: Float,
        yMin: Double,
        yMax: Double,
        d: Float,
        suffix: String = "",
    ) {
        val steps = 3
        axisTextPaint.textAlign = Paint.Align.RIGHT
        for (i in 0..steps) {
            val frac = i / steps.toFloat()
            val y = top + chartH * (1f - frac)
            canvas.drawLine(left, y, left + chartW, y, gridPaint)
            val v = yMin + (yMax - yMin) * frac
            val lbl = if (decimals > 0) "%.1f%s".format(v, suffix) else "${v.toInt()}$suffix"
            canvas.drawText(lbl, left - 6f * d, y + 3.5f * d, axisTextPaint)
        }
    }
}
