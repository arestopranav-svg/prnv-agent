package com.prnv.agent.art.glass

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.Gravity
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.Button
import kotlin.math.roundToInt

/**
 * Liquid Glass pill button with internal frosted colour tint, directional 1dp edge light,
 * top inner specular highlight, press scale (0.96 -> spring back), and a single ~300 ms
 * shine sweep triggered only on press. Ripple-free while preserving accessibility,
 * focus states, disabled legibility, and exact tap targets.
 */
internal class GlassPillButton(
    context: Context,
    label: String,
    tintColor: Int,
    tintAlpha: Float,
    private val cornerRadiusDp: Float = GlassConfig.RADIUS_PILL_DP,
    private val onTap: () -> Unit
) : Button(context) {
    private val density = context.resources.displayMetrics.density
    private val strokePx = (GlassConfig.BORDER_WIDTH_DP * density).coerceAtLeast(1f)
    private val radiusPx = cornerRadiusDp * density

    private val rect = RectF()
    private val strokeRect = RectF()
    private val clipPath = Path()
    private val shineMatrix = Matrix()

    private var currentTintColor = tintColor
    private var currentTintAlpha = tintAlpha
    private var isButtonPressed = false
    private var isButtonFocused = false
    private var shineProgress = -1f

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = withAlpha(GlassConfig.CARD_SCRIM_COLOR, 0.36f)
    }
    private val baseGlassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = withAlpha(Color.WHITE, 0.08f)
    }
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = withAlpha(currentTintColor, currentTintAlpha)
    }
    private val grainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = GlassDrawables.grainShader()
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
    }
    private val topHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokePx
        strokeCap = Paint.Cap.ROUND
    }
    private val shinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private var shineShader: LinearGradient? = null

    private val shineAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = GlassConfig.SHINE_SWEEP_MS
        interpolator = DecelerateInterpolator()
        addUpdateListener {
            shineProgress = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        text = label
        isAllCaps = false
        textSize = 16f
        letterSpacing = 0f
        includeFontPadding = false
        gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        minimumHeight = (52f * density).roundToInt()
        setPadding(
            (16f * density).roundToInt(),
            (12f * density).roundToInt(),
            (16f * density).roundToInt(),
            (12f * density).roundToInt()
        )
        setTextColor(GlassConfig.TEXT_PRIMARY)
        filterTouchesWhenObscured = true
        stateListAnimator = null
        background = null
        foreground = null
        setWillNotDraw(false)
        setOnClickListener { onTap() }
    }

    /** Updates internal glass tint cleanly (used by selectable chip pills). */
    fun setGlassTint(tintColor: Int, tintAlpha: Float, textColor: Int = GlassConfig.TEXT_PRIMARY) {
        currentTintColor = tintColor
        currentTintAlpha = tintAlpha
        tintPaint.color = withAlpha(tintColor, tintAlpha)
        setTextColor(textColor)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val half = strokePx * 0.5f
        rect.set(0f, 0f, w.toFloat(), h.toFloat())
        strokeRect.set(half, half, w - half, h - half)
        val r = minOf(radiusPx, minOf(w, h) * 0.5f)
        clipPath.reset()
        clipPath.addRoundRect(rect, r, r, Path.Direction.CW)

        rebuildBorderShader()

        val inset = minOf(r * 0.65f, w * 0.2f)
        if (w - inset > inset) {
            topHighlightPaint.shader = LinearGradient(
                inset, strokePx, w - inset, strokePx,
                intArrayOf(
                    Color.TRANSPARENT,
                    withAlpha(Color.WHITE, 0.34f),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        } else {
            topHighlightPaint.shader = null
        }

        val bandWidth = maxOf(w * 0.42f, 40f * density)
        shineShader = LinearGradient(
            0f, 0f, bandWidth, h * 0.35f,
            intArrayOf(
                Color.TRANSPARENT,
                withAlpha(Color.WHITE, GlassConfig.SHINE_ALPHA),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        shinePaint.shader = shineShader
    }

    private fun rebuildBorderShader() {
        if (strokeRect.width() <= 0f || strokeRect.height() <= 0f) return
        val tl = if (isButtonFocused) GlassConfig.BORDER_FOCUSED_TOP_LEFT_ALPHA else GlassConfig.BORDER_TOP_LEFT_ALPHA
        val mid = if (isButtonFocused) GlassConfig.BORDER_FOCUSED_MID_ALPHA else GlassConfig.BORDER_MID_ALPHA
        val br = if (isButtonFocused) GlassConfig.BORDER_FOCUSED_BOTTOM_RIGHT_ALPHA else GlassConfig.BORDER_BOTTOM_RIGHT_ALPHA
        borderPaint.shader = LinearGradient(
            strokeRect.left, strokeRect.top,
            strokeRect.right, strokeRect.bottom,
            intArrayOf(
                withAlpha(Color.WHITE, tl),
                withAlpha(Color.WHITE, mid),
                withAlpha(Color.WHITE, br)
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        val focusedNow = drawableState.contains(android.R.attr.state_focused)
        if (focusedNow != isButtonFocused) {
            isButtonFocused = focusedNow
            rebuildBorderShader()
            invalidate()
        }
    }

    override fun setPressed(pressed: Boolean) {
        val changed = pressed != isButtonPressed
        super.setPressed(pressed)
        isButtonPressed = pressed
        if (!changed) return

        if (GlassCapabilities.areAnimatorsEnabled()) {
            val scale = if (pressed) GlassConfig.PRESS_SCALE else 1f
            animate()
                .scaleX(scale)
                .scaleY(scale)
                .setInterpolator(if (pressed) DecelerateInterpolator() else OvershootInterpolator(1.6f))
                .setDuration(if (pressed) GlassConfig.PRESS_DOWN_MS else GlassConfig.PRESS_UP_MS)
                .start()
            if (pressed) {
                shineAnimator.cancel()
                shineAnimator.start()
            }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (rect.width() > 0f && rect.height() > 0f) {
            val r = minOf(radiusPx, minOf(rect.width(), rect.height()) * 0.5f)
            canvas.drawRoundRect(rect, r, r, scrimPaint)
            canvas.drawRoundRect(rect, r, r, baseGlassPaint)
            tintPaint.color = withAlpha(
                currentTintColor,
                if (isButtonPressed) (currentTintAlpha + 0.10f).coerceAtMost(0.85f) else currentTintAlpha
            )
            canvas.drawRoundRect(rect, r, r, tintPaint)
            canvas.drawRoundRect(rect, r, r, grainPaint)

            // Single shine sweep strictly on press, clipped inside the pill shape.
            val shader = shineShader
            if (shader != null && shineProgress in 0f..0.999f) {
                val save = canvas.save()
                canvas.clipPath(clipPath)
                val travel = rect.width() + rect.height() * 0.8f
                val dx = -rect.width() * 0.45f + shineProgress * travel
                shineMatrix.setTranslate(dx, 0f)
                shader.setLocalMatrix(shineMatrix)
                canvas.drawRect(rect, shinePaint)
                canvas.restoreToCount(save)
            }

            if (topHighlightPaint.shader != null) {
                val inset = minOf(r * 0.65f, rect.width() * 0.2f)
                val y = rect.top + strokePx * 1.1f
                canvas.drawLine(rect.left + inset, y, rect.right - inset, y, topHighlightPaint)
            }
            canvas.drawRoundRect(strokeRect, r, r, borderPaint)
        }
        super.onDraw(canvas)
    }

    override fun onDetachedFromWindow() {
        shineAnimator.cancel()
        animate().cancel()
        super.onDetachedFromWindow()
    }

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }
}
