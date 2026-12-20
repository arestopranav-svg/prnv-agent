package com.prnv.agent.core

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.roundToInt

/**
 * Compact Android View that renders the existing VoiceBars springs from real microphone levels
 * or VoiceSpectrum FFT bands. Never fabricates motion when silent.
 */
internal class VoiceBarsView(context: Context) : View(context) {
    private val bars = VoiceBars()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff459dff.toInt()
        style = Paint.Style.FILL
    }
    private val rect = RectF()
    private var animating = false
    private val bandBuffer = DoubleArray(VoiceSpectrum.BANDS)

    private val frameTick = Runnable {
        val now = SystemClock.uptimeMillis()
        val keepGoing = bars.advance(now)
        invalidate()
        if (keepGoing && isAttachedToWindow) {
            postOnAnimation(nextTick)
        } else {
            animating = false
        }
    }
    private val nextTick: Runnable = frameTick

    fun setBarColor(color: Int) {
        paint.color = color
        invalidate()
    }

    /** Updates bars from real FFT bands (VoiceSpectrum). */
    fun setBands(bands: DoubleArray) {
        val now = SystemClock.uptimeMillis()
        val start = bars.level(bands, now)
        if (start && !animating && isAttachedToWindow) {
            animating = true
            postOnAnimation(frameTick)
        }
        invalidate()
    }

    /** Updates bars from normalized SpeechRecognizer RMS level (0..1). */
    fun setScalarLevel(level: Float) {
        val clamped = level.coerceIn(0f, 1f).toDouble()
        // Mild arch weighting keeps the five bars visually cohesive while driven solely by real RMS.
        bandBuffer[0] = (clamped * 0.62).coerceIn(0.0, 1.0)
        bandBuffer[1] = (clamped * 0.85).coerceIn(0.0, 1.0)
        bandBuffer[2] = clamped
        bandBuffer[3] = (clamped * 0.82).coerceIn(0.0, 1.0)
        bandBuffer[4] = (clamped * 0.58).coerceIn(0.0, 1.0)
        setBands(bandBuffer)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val count = bars.heights.size
        if (count == 0 || width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        val gap = (3f * density).roundToInt().toFloat()
        val barWidth = ((width - gap * (count - 1)) / count).coerceAtLeast(2f)
        val minBarH = (3f * density).coerceAtMost(height.toFloat())
        val radius = barWidth / 2f
        val centerY = height / 2f

        for (i in 0 until count) {
            val h = (minBarH + bars.heights[i].coerceIn(0f, 1f) * (height - minBarH)).coerceAtMost(height.toFloat())
            val left = i * (barWidth + gap)
            rect.set(left, centerY - h / 2f, left + barWidth, centerY + h / 2f)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameTick)
        animating = false
        super.onDetachedFromWindow()
    }
}
