package com.prnv.agent.art.glass

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Dedicated background layer behind HOME and ACCESS screens.
 * Draws a deep black base (#05060A) plus three soft desaturated radial-gradient blobs
 * drifting slowly on independent paths with zero per-frame allocations and zero relayout
 * of sibling/foreground content. Pauses automatically when hidden, power saver is on,
 * animation scale is 0, or the device is low-RAM.
 */
internal class LiquidBackgroundView(context: Context) : View(context) {
    private val bluePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pinkPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val violetPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val blueShader = buildBlobShader(GlassConfig.BLOB_BLUE, GlassConfig.BLOB_BLUE_ALPHA)
    private val pinkShader = buildBlobShader(GlassConfig.BLOB_PINK, GlassConfig.BLOB_PINK_ALPHA)
    private val violetShader = buildBlobShader(GlassConfig.BLOB_VIOLET, GlassConfig.BLOB_VIOLET_ALPHA)

    private val blueMatrix = Matrix()
    private val pinkMatrix = Matrix()
    private val violetMatrix = Matrix()

    private var active = false
    private var accumulatedMs = 0L
    private var lastTickMs = 0L

    private val driver = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = GlassConfig.BLOB_CLOCK_MS
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            val now = SystemClock.uptimeMillis()
            if (lastTickMs > 0L) {
                accumulatedMs += (now - lastTickMs).coerceAtLeast(0L)
            }
            lastTickMs = now
            invalidate()
        }
    }

    init {
        bluePaint.shader = blueShader
        pinkPaint.shader = pinkShader
        violetPaint.shader = violetShader
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
    }

    /** Controls whether the background should actively drift when visible. */
    fun setActive(enabled: Boolean) {
        if (active == enabled) return
        active = enabled
        updateMotionState()
    }

    private fun updateMotionState() {
        val shouldRun = active &&
            isAttachedToWindow &&
            visibility == VISIBLE &&
            windowVisibility == VISIBLE &&
            GlassCapabilities.canAnimateBlobs(context)
        if (shouldRun) {
            if (!driver.isStarted) {
                lastTickMs = SystemClock.uptimeMillis()
                driver.start()
            }
        } else {
            if (driver.isStarted) {
                driver.cancel()
            }
            lastTickMs = 0L
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateMotionState()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateMotionState()
    }

    override fun onDetachedFromWindow() {
        driver.cancel()
        lastTickMs = 0L
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(GlassConfig.BASE_BG)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val baseSize = minOf(w, h)
        val t = accumulatedMs.toDouble()
        val twoPi = 2.0 * PI

        // Blue blob: slow upper-right <-> center-right drift (~20 s period)
        val aBlue = twoPi * (t / GlassConfig.BLOB_PERIOD_BLUE_MS.toDouble())
        val bx = w * (0.76f + 0.16f * sin(aBlue).toFloat())
        val by = h * (0.22f + 0.12f * cos(aBlue * 0.7).toFloat())
        val br = baseSize * 0.85f
        drawBlob(canvas, blueShader, blueMatrix, bluePaint, bx, by, br)

        // Pink blob: slow lower-left <-> mid-left drift (~31 s period)
        val aPink = twoPi * (t / GlassConfig.BLOB_PERIOD_PINK_MS.toDouble())
        val px = w * (0.22f + 0.16f * cos(aPink).toFloat())
        val py = h * (0.58f + 0.16f * sin(aPink * 0.85).toFloat())
        val pr = baseSize * 0.80f
        drawBlob(canvas, pinkShader, pinkMatrix, pinkPaint, px, py, pr)

        // Violet blob: gentle lower-right <-> center drift (~43 s period)
        val aViolet = twoPi * (t / GlassConfig.BLOB_PERIOD_VIOLET_MS.toDouble())
        val vx = w * (0.62f + 0.18f * cos(aViolet * 0.9 + 1.1).toFloat())
        val vy = h * (0.80f + 0.12f * sin(aViolet + 0.5).toFloat())
        val vr = baseSize * 0.72f
        drawBlob(canvas, violetShader, violetMatrix, violetPaint, vx, vy, vr)
    }

    private fun drawBlob(
        canvas: Canvas,
        shader: RadialGradient,
        matrix: Matrix,
        paint: Paint,
        cx: Float,
        cy: Float,
        radius: Float
    ) {
        matrix.setScale(radius, radius)
        matrix.postTranslate(cx, cy)
        shader.setLocalMatrix(matrix)
        canvas.drawCircle(cx, cy, radius, paint)
    }

    private fun buildBlobShader(color: Int, peakAlpha: Float): RadialGradient {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        val aPeak = (peakAlpha.coerceIn(0f, 1f) * 255f).roundToInt()
        val aMid = (peakAlpha.coerceIn(0f, 1f) * 0.42f * 255f).roundToInt()
        return RadialGradient(
            0f, 0f, 1f,
            intArrayOf(
                Color.argb(aPeak, r, g, b),
                Color.argb(aMid, r, g, b),
                Color.argb(0, r, g, b)
            ),
            floatArrayOf(0f, 0.48f, 1f),
            Shader.TileMode.CLAMP
        )
    }
}
