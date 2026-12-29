package com.prnv.agent.art

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Camera
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import com.prnv.agent.core.AgentConstants
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Top-bar OLENTU wordmark with a subtle, low-battery living animation:
 * gentle vertical float, soft diagonal shine sweep, and slight 3D tilt easing back to flat.
 * Pauses automatically when the app is in background or the agent is running a task.
 * Fixed measured bounds ensure surrounding layout controls never shift.
 */
internal class OlentuWordmarkView(context: Context) : View(context) {
    private val word = "OLENTU"
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = 0xFFF5F5F7.toInt()
        textSize = 16.5f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        letterSpacing = 0.08f
    }
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = 0x44000000
        textSize = paint.textSize
        typeface = paint.typeface
        letterSpacing = paint.letterSpacing
    }
    private val camera = Camera()
    private val camMatrix = Matrix()
    private val shineMatrix = Matrix()
    private var shineShader: LinearGradient? = null

    private var phase = 0f
    private var livingPaused = false
    private var hiddenForSplash = false
    private var textWidth = 0f
    private var textHeight = 0f
    private var baselineOffset = 0f
    private val padX = context.dp(4).toFloat()
    private val padY = context.dp(3).toFloat()

    private val animator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 5_600L
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    init {
        isAccessibilityHeading = true
        contentDescription = word
        val fm = paint.fontMetrics
        textWidth = paint.measureText(word)
        textHeight = fm.descent - fm.ascent
        baselineOffset = -fm.ascent
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun getRenderedTextSizePx(): Float = paint.textSize

    fun setHiddenForSplash(hidden: Boolean) {
        hiddenForSplash = hidden
        alpha = if (hidden) 0f else 1f
        if (hidden) stopAnimator() else syncAnimatorState()
    }

    fun setLivingPaused(paused: Boolean) {
        if (livingPaused == paused) return
        livingPaused = paused
        if (paused) {
            stopAnimator()
            phase = 0f
            invalidate()
        } else {
            syncAnimatorState()
        }
    }

    private fun stopAnimator() {
        if (animator.isStarted) animator.cancel()
    }

    private fun syncAnimatorState() {
        val shouldRun = !livingPaused &&
            !hiddenForSplash &&
            isAttachedToWindow &&
            isShown &&
            ValueAnimator.areAnimatorsEnabled()
        if (shouldRun) {
            if (!animator.isStarted) animator.start()
        } else {
            stopAnimator()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        syncAnimatorState()
    }

    override fun onDetachedFromWindow() {
        stopAnimator()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) syncAnimatorState() else stopAnimator()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0) {
            val band = (textWidth * 0.55f).coerceAtLeast(context.dp(40).toFloat())
            shineShader = LinearGradient(
                0f, 0f, band, h.toFloat(),
                intArrayOf(
                    0xFFF5F5F7.toInt(),
                    0xFFFFFFFF.toInt(),
                    0xFFA8D0FF.toInt(),
                    0xFFF5F5F7.toInt()
                ),
                floatArrayOf(0f, 0.35f, 0.65f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = (textWidth + padX * 2f).roundToInt()
        val desiredH = (textHeight + padY * 2f).roundToInt()
        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        val drawX = padX
        val drawY = padY + baselineOffset

        if (livingPaused || hiddenForSplash || !ValueAnimator.areAnimatorsEnabled()) {
            paint.shader = null
            canvas.drawText(word, drawX, drawY, paint)
            return
        }

        val angle = phase * (Math.PI * 2.0)
        val floatY = (sin(angle) * context.dp(1)).toFloat()
        val tiltX = (sin(angle) * 2.4).toFloat()
        val tiltY = (cos(angle) * 3.2).toFloat()

        // Gentle diagonal shine sweep during first half of each cycle.
        val sweepWindowStart = 0.12f
        val sweepWindowEnd = 0.46f
        val shader = shineShader
        if (shader != null && phase in sweepWindowStart..sweepWindowEnd) {
            val t = (phase - sweepWindowStart) / (sweepWindowEnd - sweepWindowStart)
            val span = textWidth + context.dp(70)
            shineMatrix.setTranslate(drawX - context.dp(40) + span * t, 0f)
            shader.setLocalMatrix(shineMatrix)
            paint.shader = shader
        } else {
            paint.shader = null
        }

        val cx = drawX + textWidth * 0.5f
        val cy = padY + textHeight * 0.5f
        canvas.save()
        canvas.translate(0f, floatY)
        camera.save()
        camera.setLocation(0f, 0f, -12f)
        camera.rotateX(tiltX)
        camera.rotateY(tiltY)
        camera.getMatrix(camMatrix)
        camera.restore()
        camMatrix.preTranslate(-cx, -cy)
        camMatrix.postTranslate(cx, cy)
        canvas.concat(camMatrix)

        canvas.drawText(word, drawX, drawY + context.dp(1).coerceAtLeast(1), shadowPaint)
        canvas.drawText(word, drawX, drawY, paint)
        canvas.restore()
    }
}

/**
 * Cold-start Netflix-style OLENTU splash (< 1.4s total, skippable by tap, never delays agent start):
 * 1) Large 3D letter "O" appears centered with layered shadow, tilt, and light sweep.
 * 2) Letters "L E N T U" slide and fade in sequentially beside "O".
 * 3) Whole "OLENTU" word settles from 3D to flat 2D, scales down, and glides to the top bar position.
 */
internal class OlentuSplashOverlay(
    context: Context,
    private val wordmarkProvider: () -> OlentuWordmarkView?,
    private val onFinished: () -> Unit
) : FrameLayout(context) {
    private val letters = arrayOf("O", "L", "E", "N", "T", "U")
    private val backdropColor = 0xFF0A0A0D.toInt()
    private val decel = DecelerateInterpolator(1.7f)

    private var progress = 0f
    private var finished = false
    private var started = false
    private var anim: ValueAnimator? = null
    private val myLoc = IntArray(2)
    private val targetLoc = IntArray(2)

    private val splashCanvas = object : View(context) {
        private val camera = Camera()
        private val camMatrix = Matrix()
        private val shineMatrix = Matrix()
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = 0xFFF5F5F7.toInt()
            typeface = Typeface.create(Typeface.SANS_SERIF, 700, false)
            letterSpacing = 0.06f
        }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = 0x66000000
            typeface = textPaint.typeface
            letterSpacing = textPaint.letterSpacing
        }
        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = 0x3360A5FF
            typeface = textPaint.typeface
            letterSpacing = textPaint.letterSpacing
        }

        override fun onDraw(canvas: Canvas) {
            if (width <= 0 || height <= 0) return
            val baseBgAlpha = when {
                progress < 0.68f -> 1f
                else -> (1f - ((progress - 0.68f) / 0.32f)).coerceIn(0f, 1f)
            }
            canvas.drawColor(Color.argb((baseBgAlpha * 255).roundToInt(), Color.red(backdropColor), Color.green(backdropColor), Color.blue(backdropColor)))

            val heroSize = (minOf(width, height) * 0.145f).coerceIn(
                context.dp(42).toFloat(),
                context.dp(82).toFloat()
            )
            textPaint.textSize = heroSize
            shadowPaint.textSize = heroSize
            glowPaint.textSize = heroSize

            val fm = textPaint.fontMetrics
            val textH = fm.descent - fm.ascent
            val baselineDelta = (textH * 0.5f) - fm.descent
            val tracking = heroSize * 0.08f
            val widths = FloatArray(letters.size) { textPaint.measureText(letters[it]) }
            val totalW = widths.sum() + tracking * (letters.size - 1)

            // Center position of assembled word vs lone 'O'.
            val wordLeftCenter = (width - totalW) * 0.5f
            val oShiftT = easeSegment(progress, 0.22f, 0.56f)
            val centerY = height * 0.48f

            // Phase 3 target glide toward top-bar wordmark position.
            val flyT = easeSegment(progress, 0.64f, 0.99f)
            val wm = wordmarkProvider()
            var targetCenterX = width * 0.28f
            var targetCenterY = context.dp(46).toFloat()
            var targetScale = 0.32f
            if (wm != null && wm.width > 0 && wm.height > 0 && wm.isAttachedToWindow) {
                getLocationInWindow(myLoc)
                wm.getLocationInWindow(targetLoc)
                targetCenterX = (targetLoc[0] - myLoc[0]) + wm.width * 0.5f
                targetCenterY = (targetLoc[1] - myLoc[1]) + wm.height * 0.5f
                targetScale = (wm.getRenderedTextSizePx() / heroSize).coerceIn(0.18f, 0.6f)
            }

            // Soft 3D tilt settling cleanly to flat 2D.
            val settleT = easeSegment(progress, 0.58f, 0.92f)
            val rotX = lerp(-13f, 0f, settleT)
            val rotY = lerp(22f, 0f, settleT)
            val scale = lerp(1f, targetScale, flyT)
            val groupCenterX = lerp(width * 0.5f, targetCenterX, flyT)
            val groupCenterY = lerp(centerY, targetCenterY, flyT)

            // Specular light sweep across the hero 'O' and assembled word.
            val sweepT = easeSegment(progress, 0.06f, 0.58f)
            val shader = LinearGradient(
                0f, 0f, heroSize * 1.4f, heroSize,
                intArrayOf(
                    0xFFF5F5F7.toInt(),
                    0xFFFFFFFF.toInt(),
                    0xFFB4D6FF.toInt(),
                    0xFFF5F5F7.toInt()
                ),
                floatArrayOf(0f, 0.35f, 0.62f, 1f),
                Shader.TileMode.CLAMP
            )
            shineMatrix.setTranslate(wordLeftCenter - heroSize + (totalW + heroSize * 2f) * sweepT, centerY - heroSize)
            shader.setLocalMatrix(shineMatrix)

            canvas.save()
            // Apply camera 3D transform around current group center.
            camera.save()
            camera.setLocation(0f, 0f, -14f)
            camera.rotateX(rotX)
            camera.rotateY(rotY)
            camera.getMatrix(camMatrix)
            camera.restore()
            camMatrix.preTranslate(-width * 0.5f, -centerY)
            camMatrix.postScale(scale, scale, width * 0.5f, centerY)
            camMatrix.postTranslate(groupCenterX - width * 0.5f, groupCenterY - centerY)
            canvas.concat(camMatrix)

            val wordAlpha = when {
                progress < 0.90f -> 1f
                else -> (1f - ((progress - 0.90f) / 0.10f)).coerceIn(0f, 1f)
            }

            // Draw each letter: 'O' starts large centered then slides to slot 0; L-E-N-T-U assemble sequentially.
            var cursorX = wordLeftCenter
            val loneOLeft = (width - widths[0]) * 0.5f
            for (i in letters.indices) {
                val letter = letters[i]
                val drawX: Float
                val drawY: Float
                val alphaFrac: Float
                val letterScale: Float

                if (i == 0) {
                    val introT = easeSegment(progress, 0.0f, 0.24f)
                    drawX = lerp(loneOLeft, cursorX, oShiftT)
                    drawY = centerY + baselineDelta + lerp(context.dp(6).toFloat(), 0f, introT)
                    alphaFrac = introT * wordAlpha
                    letterScale = lerp(1.38f, 1f, oShiftT)
                } else {
                    val start = 0.24f + (i - 1) * 0.068f
                    val end = start + 0.16f
                    val t = easeSegment(progress, start, end)
                    drawX = cursorX + lerp(context.dp(14).toFloat(), 0f, t)
                    drawY = centerY + baselineDelta + lerp(context.dp(6).toFloat(), 0f, t)
                    alphaFrac = t * wordAlpha
                    letterScale = 1f
                }

                if (alphaFrac > 0.01f) {
                    val a = (alphaFrac * 255f).roundToInt().coerceIn(0, 255)
                    canvas.save()
                    if (letterScale != 1f) {
                        val lcx = drawX + widths[i] * 0.5f
                        canvas.scale(letterScale, letterScale, lcx, centerY)
                    }
                    // Layered soft 3D shadow + subtle rim depth.
                    val depthOffset = lerp(context.dp(4).toFloat(), 0f, settleT)
                    if (depthOffset > 0.5f) {
                        shadowPaint.alpha = (a * 0.45f).roundToInt()
                        canvas.drawText(letter, drawX - depthOffset * 0.5f, drawY + depthOffset, shadowPaint)
                        glowPaint.alpha = (a * 0.28f).roundToInt()
                        canvas.drawText(letter, drawX + depthOffset * 0.35f, drawY - depthOffset * 0.2f, glowPaint)
                    }
                    textPaint.shader = if (progress < 0.72f) shader else null
                    textPaint.alpha = a
                    canvas.drawText(letter, drawX, drawY, textPaint)
                    canvas.restore()
                }
                cursorX += widths[i] + tracking
            }
            canvas.restore()
        }

        private fun easeSegment(p: Float, start: Float, end: Float): Float {
            if (p <= start) return 0f
            if (p >= end) return 1f
            val raw = (p - start) / (end - start)
            return decel.getInterpolation(raw)
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
    }

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(splashCanvas, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        setOnClickListener { skip() }
    }

    fun startIfNeeded() {
        if (started || finished) return
        started = true
        if (!ValueAnimator.areAnimatorsEnabled()) {
            finishNow()
            return
        }
        wordmarkProvider()?.setHiddenForSplash(true)
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = AgentConstants.SPLASH_TOTAL_MS
            addUpdateListener {
                progress = it.animatedValue as Float
                if (progress > 0.86f) {
                    val wm = wordmarkProvider()
                    if (wm != null && wm.alpha < 1f) {
                        wm.alpha = ((progress - 0.86f) / 0.14f).coerceIn(0f, 1f)
                    }
                }
                splashCanvas.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    finishNow()
                }
            })
            start()
        }
    }

    fun skip() {
        if (finished) return
        anim?.cancel()
        anim = null
        wordmarkProvider()?.setHiddenForSplash(false)
        animate().alpha(0f).setDuration(120L).withEndAction { finishNow() }.start()
    }

    private fun finishNow() {
        if (finished) return
        finished = true
        anim?.cancel()
        anim = null
        wordmarkProvider()?.setHiddenForSplash(false)
        onFinished()
    }

    override fun onDetachedFromWindow() {
        anim?.cancel()
        anim = null
        if (!finished) {
            finished = true
            wordmarkProvider()?.setHiddenForSplash(false)
        }
        super.onDetachedFromWindow()
    }
}
