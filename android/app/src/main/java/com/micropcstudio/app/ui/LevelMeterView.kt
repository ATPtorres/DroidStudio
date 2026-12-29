package com.micropcstudio.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.roundToInt

/**
 * Medidor de nivel de entrada estilo vúmetro profesional:
 * 48 segmentos con gradiente verde → lima → ámbar → rojo, marca de pico con retención
 * y marco rojo cuando hay saturación.
 */
class LevelMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val rect = RectF()
    private val peakRect = RectF()

    private var levelDbfs = -120f
    private var peakDbfs = -120f
    private var clipping = false
    private var active = false
    private var heldPeakDbfs = -120f
    private var peakHoldUntil = 0L
    private var clipFlashUntil = 0L

    private val segmentColors = IntArray(SEGMENTS) { i ->
        val f = (i + 0.5f) / SEGMENTS
        when {
            f < 0.55f -> Color.parseColor("#34D399")
            f < 0.75f -> Color.parseColor("#A3E635")
            f < 0.88f -> Color.parseColor("#FBBF24")
            else -> Color.parseColor("#F87171")
        }
    }

    fun update(levelDbfs: Float, peakDbfs: Float, clipping: Boolean, active: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (!active) {
            heldPeakDbfs = -120f
            this.levelDbfs = -120f
            this.peakDbfs = -120f
            this.clipping = false
            this.active = false
            invalidate()
            return
        }
        if (peakDbfs >= heldPeakDbfs || now > peakHoldUntil) {
            heldPeakDbfs = peakDbfs
            peakHoldUntil = now + 800L
        }
        if (clipping) clipFlashUntil = now + 350L
        this.levelDbfs = levelDbfs
        this.peakDbfs = peakDbfs
        this.clipping = clipping
        this.active = true
        invalidate()
    }

    private fun fraction(db: Float): Float = ((db.coerceIn(-60f, 0f) + 60f) / 60f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val gap = 3f * density
        val segW = (w - gap * (SEGMENTS - 1)) / SEGMENTS
        val radius = (h / 2f).coerceAtMost(segW / 2f + 2f * density)
        val litFrac = if (active) fraction(levelDbfs) else 0f
        val lit = (litFrac * SEGMENTS).roundToInt()
        val dimAlpha = if (active) 46 else 26

        for (i in 0 until SEGMENTS) {
            val left = i * (segW + gap)
            rect.set(left, 0f, left + segW, h)
            val color = segmentColors[i]
            paint.style = Paint.Style.FILL
            paint.color = if (i < lit) color else Color.argb(dimAlpha, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawRoundRect(rect, radius, radius, paint)
        }

        // Marca de pico retenida
        val held = if (active) fraction(heldPeakDbfs) else 0f
        if (active && heldPeakDbfs > -60f) {
            val px = (held * w).coerceIn(1.5f * density, w - 1.5f * density)
            val half = 1.4f * density
            peakRect.set(px - half, 0f, px + half, h)
            paint.color = Color.argb(235, 255, 255, 255)
            canvas.drawRoundRect(peakRect, half, half, paint)
        }

        // Marco de saturación
        val now = SystemClock.uptimeMillis()
        if (active && (clipping || now < clipFlashUntil)) {
            strokePaint.color = Color.parseColor("#F87171")
            strokePaint.strokeWidth = 2f * density
            rect.set(1f * density, 1f * density, w - 1f * density, h - 1f * density)
            canvas.drawRoundRect(rect, radius, radius, strokePaint)
        }
    }

    companion object {
        private const val SEGMENTS = 48
    }
}
