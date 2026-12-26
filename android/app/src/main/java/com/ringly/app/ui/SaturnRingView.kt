package com.ringly.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/**
 * Saturn Superwallpaper-inspired hero ring visual rendered strictly in emerald -> jade teal ->
 * glacial cyan-blue gradients with generous margins so zero rings or text ever clip or collide.
 */
class SaturnRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    var batteryPercent: Int = 0
        set(value) {
            field = value.coerceIn(0, 100)
            invalidate()
        }

    var connected: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var listening: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val planetPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val planetRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val ringBackOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ringBackInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ringFrontOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ringFrontInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#132A27")
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#ECFDF8")
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#7DD3FC")
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.14f
    }

    private val arcRect = RectF()
    private val outerOrbitRect = RectF()
    private val innerOrbitRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w / 2f
        val cy = h / 2f
        // Bounded carefully so neither the outer telemetry ring nor the tilted Saturn bands ever clip.
        val outerR = minOf(w * 0.28f, h * 0.36f)
        val planetR = outerR * 0.63f

        // Ambient Saturn Superwallpaper emerald-teal-blue nebula glow
        val glowInner = when {
            listening -> Color.parseColor("#5538BDF8")
            connected -> Color.parseColor("#3D22D37A")
            else -> Color.parseColor("#22334E4A")
        }
        val glowMid = when {
            listening -> Color.parseColor("#2822D37A")
            connected -> Color.parseColor("#2214B8A6")
            else -> Color.TRANSPARENT
        }
        glowPaint.shader = RadialGradient(
            cx, cy, outerR * 1.48f,
            intArrayOf(glowInner, glowMid, Color.TRANSPARENT),
            floatArrayOf(0.18f, 0.58f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, outerR * 1.48f, glowPaint)

        // Outer circular battery telemetry track & live emerald -> teal -> sky-blue sweep
        val stroke = outerR * 0.082f
        trackPaint.strokeWidth = stroke
        arcPaint.strokeWidth = stroke
        arcRect.set(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
        canvas.drawArc(arcRect, 0f, 360f, false, trackPaint)

        val sweep = if (connected && batteryPercent > 0) 360f * (batteryPercent / 100f) else 0f
        if (sweep > 0f) {
            arcPaint.shader = LinearGradient(
                cx - outerR, cy - outerR, cx + outerR, cy + outerR,
                intArrayOf(
                    Color.parseColor("#22D37A"),
                    Color.parseColor("#14B8A6"),
                    Color.parseColor("#38BDF8"),
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
            canvas.drawArc(arcRect, -90f, sweep, false, arcPaint)
        }

        // Tilted concentric Saturn rings (back half behind planet sphere)
        val rxOuter = outerR * 1.36f
        val ryOuter = outerR * 0.28f
        val rxInner = outerR * 1.18f
        val ryInner = outerR * 0.21f
        outerOrbitRect.set(cx - rxOuter, cy - ryOuter, cx + rxOuter, cy + ryOuter)
        innerOrbitRect.set(cx - rxInner, cy - ryInner, cx + rxInner, cy + ryInner)

        canvas.save()
        canvas.rotate(-21f, cx, cy)
        ringBackOuterPaint.strokeWidth = outerR * 0.085f
        ringBackOuterPaint.color = Color.parseColor("#4438BDF8")
        canvas.drawArc(outerOrbitRect, 180f, 180f, false, ringBackOuterPaint)

        ringBackInnerPaint.strokeWidth = outerR * 0.045f
        ringBackInnerPaint.color = Color.parseColor("#4022D37A")
        canvas.drawArc(innerOrbitRect, 180f, 180f, false, ringBackInnerPaint)
        canvas.restore()

        // Saturn planet orb (deep pine-slate to glacial aqua-lit rim)
        planetPaint.shader = RadialGradient(
            cx - planetR * 0.35f, cy - planetR * 0.35f, planetR * 1.48f,
            intArrayOf(
                Color.parseColor("#2A5E5A"),
                Color.parseColor("#11292A"),
                Color.parseColor("#061010"),
            ),
            floatArrayOf(0f, 0.54f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawCircle(cx, cy, planetR, planetPaint)

        planetRimPaint.strokeWidth = outerR * 0.022f
        planetRimPaint.color = if (listening) Color.parseColor("#8838BDF8") else Color.parseColor("#442DD4BF")
        canvas.drawCircle(cx, cy, planetR - planetRimPaint.strokeWidth, planetRimPaint)

        // Centered battery text positioned cleanly in upper hemisphere (never colliding with front band)
        textPaint.textSize = planetR * 0.50f
        val label = when {
            listening -> "MIC"
            connected && batteryPercent > 0 -> "$batteryPercent%"
            connected -> "ON"
            else -> "OFF"
        }
        canvas.drawText(label, cx, cy - planetR * 0.04f, textPaint)

        // Front half of Saturn multi-band emerald -> teal -> glacial blue ring
        canvas.save()
        canvas.rotate(-21f, cx, cy)
        ringFrontOuterPaint.strokeWidth = outerR * 0.092f
        ringFrontOuterPaint.shader = LinearGradient(
            cx - rxOuter, cy, cx + rxOuter, cy,
            intArrayOf(
                Color.parseColor("#22D37A"),
                Color.parseColor("#2DD4BF"),
                Color.parseColor("#38BDF8"),
                Color.parseColor("#93C5FD"),
            ),
            floatArrayOf(0f, 0.38f, 0.74f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawArc(outerOrbitRect, 0f, 180f, false, ringFrontOuterPaint)

        ringFrontInnerPaint.strokeWidth = outerR * 0.036f
        ringFrontInnerPaint.color = Color.parseColor("#99CCFBF1")
        canvas.drawArc(innerOrbitRect, 6f, 168f, false, ringFrontInnerPaint)
        canvas.restore()
    }
}
