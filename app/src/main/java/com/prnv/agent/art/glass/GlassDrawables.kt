package com.prnv.agent.art.glass

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.StateSet
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * Reusable cached shaders and zero-allocation Drawables for Liquid Glass surfaces,
 * fields, pills, toggles, and dark translucent overlays.
 */
internal object GlassDrawables {
    @Volatile
    private var cachedGrainShader: BitmapShader? = null

    private fun dpF(context: Context, dp: Float): Float = dp * context.resources.displayMetrics.density

    private fun withAlpha(color: Int, alphaFraction: Float): Int {
        val a = (alphaFraction.coerceIn(0f, 1f) * 255f).roundToInt()
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    /** Generates a tiny monochrome noise tile once and caches its BitmapShader across the process. */
    fun grainShader(): BitmapShader {
        cachedGrainShader?.let { return it }
        synchronized(this) {
            cachedGrainShader?.let { return it }
            val size = GlassConfig.GRAIN_TILE_PX
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(size * size)
            val rng = Random(0x4A15AA) // deterministic seed so grain is stable across launches
            for (i in pixels.indices) {
                val bright = if (rng.nextBoolean()) 255 else 0
                val a = rng.nextInt(4, 11) // ~1.5% - 4.3% alpha subtle grain
                pixels[i] = Color.argb(a, bright, bright, bright)
            }
            bitmap.setPixels(pixels, 0, size, 0, 0, size, size)
            return BitmapShader(bitmap, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).also {
                cachedGrainShader = it
            }
        }
    }

    fun card(
        context: Context,
        cornerRadiusDp: Float = GlassConfig.RADIUS_CARD_DP,
        tintColor: Int = Color.TRANSPARENT,
        tintAlpha: Float = 0f,
        accentBorderColor: Int? = null,
        drawShadow: Boolean = true
    ): GlassSurfaceDrawable {
        val dense = GlassCapabilities.useDenseFallback(context)
        return GlassSurfaceDrawable(
            radiusPx = dpF(context, cornerRadiusDp),
            strokePx = dpF(context, GlassConfig.BORDER_WIDTH_DP).coerceAtLeast(1f),
            scrimColor = withAlpha(
                if (dense) GlassConfig.FALLBACK_SCRIM_COLOR else GlassConfig.CARD_SCRIM_COLOR,
                if (dense) GlassConfig.FALLBACK_SCRIM_ALPHA else GlassConfig.CARD_SCRIM_ALPHA
            ),
            fillColor = withAlpha(
                Color.WHITE,
                if (dense) GlassConfig.FALLBACK_WHITE_ALPHA else GlassConfig.CARD_WHITE_ALPHA
            ),
            tintColor = if (tintAlpha > 0f) withAlpha(tintColor, tintAlpha) else Color.TRANSPARENT,
            accentBorderColor = accentBorderColor,
            isFocused = false,
            drawShadow = drawShadow,
            shadowPx = dpF(context, 4f)
        )
    }

    fun fieldBackground(context: Context, cornerRadiusDp: Float = GlassConfig.RADIUS_FIELD_DP): StateListDrawable {
        val dense = GlassCapabilities.useDenseFallback(context)
        val radiusPx = dpF(context, cornerRadiusDp)
        val strokePx = dpF(context, GlassConfig.BORDER_WIDTH_DP).coerceAtLeast(1f)
        val scrim = withAlpha(
            if (dense) GlassConfig.FALLBACK_SCRIM_COLOR else GlassConfig.CARD_SCRIM_COLOR,
            if (dense) GlassConfig.FALLBACK_SCRIM_ALPHA else GlassConfig.FIELD_SCRIM_ALPHA
        )
        val normal = GlassSurfaceDrawable(
            radiusPx = radiusPx,
            strokePx = strokePx,
            scrimColor = scrim,
            fillColor = withAlpha(
                Color.WHITE,
                if (dense) GlassConfig.FALLBACK_WHITE_ALPHA else GlassConfig.FIELD_WHITE_ALPHA
            ),
            tintColor = Color.TRANSPARENT,
            accentBorderColor = null,
            isFocused = false,
            drawShadow = false,
            shadowPx = 0f
        )
        val focused = GlassSurfaceDrawable(
            radiusPx = radiusPx,
            strokePx = strokePx * 1.25f,
            scrimColor = scrim,
            fillColor = withAlpha(Color.WHITE, GlassConfig.FIELD_FOCUSED_WHITE_ALPHA),
            tintColor = withAlpha(GlassConfig.BLOB_BLUE, 0.10f),
            accentBorderColor = null,
            isFocused = true,
            drawShadow = false,
            shadowPx = 0f
        )
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(StateSet.WILD_CARD, normal)
        }
    }

    fun overlayPanel(
        context: Context,
        cornerRadiusDp: Float,
        fillColor: Int,
        borderColor: Int = GlassConfig.OVERLAY_BORDER_COLOR
    ): Drawable = GradientDrawable().apply {
        cornerRadius = dpF(context, cornerRadiusDp)
        setColor(fillColor)
        setStroke(dpF(context, 1f).roundToInt().coerceAtLeast(1), borderColor)
    }

    fun overlayOval(
        context: Context,
        fillColor: Int,
        borderColor: Int = GlassConfig.OVERLAY_BORDER_COLOR
    ): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(fillColor)
        setStroke(dpF(context, 1f).roundToInt().coerceAtLeast(1), borderColor)
    }

    fun overlayPillButton(
        context: Context,
        tintColor: Int,
        tintAlpha: Float
    ): Drawable = GradientDrawable().apply {
        cornerRadius = dpF(context, GlassConfig.RADIUS_PILL_DP)
        setColor(withAlpha(tintColor, tintAlpha))
        setStroke(dpF(context, 1f).roundToInt().coerceAtLeast(1), 0x4DFFFFFF)
    }

    /** Glass pill switch track: frosted translucent when off, soft pink-to-blue gradient when on. */
    fun switchTrack(context: Context): StateListDrawable {
        val trackW = dpF(context, 48f).roundToInt()
        val trackH = dpF(context, 28f).roundToInt()
        val radius = dpF(context, 14f)
        val stroke = dpF(context, 1f).roundToInt().coerceAtLeast(1)

        val off = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setSize(trackW, trackH)
            setColor(withAlpha(Color.WHITE, GlassConfig.SWITCH_TRACK_OFF_ALPHA))
            setStroke(stroke, 0x40FFFFFF)
        }
        val on = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(
                withAlpha(GlassConfig.SWITCH_ON_START, GlassConfig.SWITCH_ON_ALPHA),
                withAlpha(GlassConfig.SWITCH_ON_END, GlassConfig.SWITCH_ON_ALPHA)
            )
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setSize(trackW, trackH)
            setStroke(stroke, 0x73FFFFFF)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_checked), on)
            addState(StateSet.WILD_CARD, off)
        }
    }

    /** Frosted glass bead thumb with soft specular inner highlight. */
    fun switchThumb(context: Context): Drawable = SwitchThumbDrawable(dpF(context, 22f))

    private class SwitchThumbDrawable(private val diameterPx: Float) : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = (diameterPx * 0.045f).coerceAtLeast(1f)
            color = 0xAAFFFFFF.toInt()
        }
        private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x66FFFFFF
        }

        override fun getIntrinsicWidth(): Int = diameterPx.roundToInt()
        override fun getIntrinsicHeight(): Int = diameterPx.roundToInt()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = (minOf(b.width(), b.height()) * 0.5f) - rimPaint.strokeWidth
            if (r <= 0f) return
            fillPaint.color = 0xEBFFFFFF.toInt()
            canvas.drawCircle(cx, cy, r, fillPaint)
            canvas.drawCircle(cx, cy, r, rimPaint)
            canvas.drawCircle(cx - r * 0.25f, cy - r * 0.28f, r * 0.26f, highlightPaint)
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * Multi-layer frosted glass surface: subtle shadow + dark contrast scrim + translucent fill +
     * optional colour tint + cached 3% grain + top inner highlight + 1dp directional edge light.
     */
    class GlassSurfaceDrawable(
        private val radiusPx: Float,
        private val strokePx: Float,
        private val scrimColor: Int,
        private val fillColor: Int,
        private val tintColor: Int,
        private val accentBorderColor: Int?,
        private val isFocused: Boolean,
        private val drawShadow: Boolean,
        private val shadowPx: Float
    ) : Drawable() {
        private val rect = RectF()
        private val strokeRect = RectF()
        private val shadowRect = RectF()

        private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = scrimColor
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = fillColor
        }
        private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = tintColor
        }
        private val grainPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = grainShader()
        }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = withAlpha(Color.BLACK, GlassConfig.SHADOW_ALPHA * 0.45f)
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
        private val focusGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx * 3f
            color = withAlpha(GlassConfig.BLOB_BLUE, 0.22f)
        }

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            val half = strokePx * 0.5f
            rect.set(
                bounds.left.toFloat(),
                bounds.top.toFloat(),
                bounds.right.toFloat(),
                bounds.bottom.toFloat()
            )
            strokeRect.set(
                rect.left + half,
                rect.top + half,
                rect.right - half,
                rect.bottom - half
            )
            if (drawShadow) {
                shadowRect.set(
                    rect.left + shadowPx * 0.35f,
                    rect.top + shadowPx * 0.6f,
                    rect.right - shadowPx * 0.35f,
                    rect.bottom + shadowPx * 0.45f
                )
            }

            if (rect.width() <= 0f || rect.height() <= 0f) return

            val baseEdge = accentBorderColor ?: Color.WHITE
            val tlAlpha = if (isFocused) GlassConfig.BORDER_FOCUSED_TOP_LEFT_ALPHA else GlassConfig.BORDER_TOP_LEFT_ALPHA
            val midAlpha = if (isFocused) GlassConfig.BORDER_FOCUSED_MID_ALPHA else GlassConfig.BORDER_MID_ALPHA
            val brAlpha = if (isFocused) GlassConfig.BORDER_FOCUSED_BOTTOM_RIGHT_ALPHA else GlassConfig.BORDER_BOTTOM_RIGHT_ALPHA

            borderPaint.shader = LinearGradient(
                strokeRect.left, strokeRect.top,
                strokeRect.right, strokeRect.bottom,
                intArrayOf(
                    withAlpha(baseEdge, tlAlpha),
                    withAlpha(baseEdge, midAlpha),
                    withAlpha(baseEdge, brAlpha)
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )

            val inset = minOf(radiusPx * 0.72f, rect.width() * 0.25f)
            val hiStart = rect.left + inset
            val hiEnd = rect.right - inset
            if (hiEnd > hiStart) {
                topHighlightPaint.shader = LinearGradient(
                    hiStart, rect.top + strokePx,
                    hiEnd, rect.top + strokePx,
                    intArrayOf(
                        Color.TRANSPARENT,
                        withAlpha(Color.WHITE, GlassConfig.TOP_HIGHLIGHT_ALPHA),
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP
                )
            } else {
                topHighlightPaint.shader = null
            }
        }

        override fun draw(canvas: Canvas) {
            if (rect.width() <= 0f || rect.height() <= 0f) return
            val r = minOf(radiusPx, minOf(rect.width(), rect.height()) * 0.5f)
            if (drawShadow) {
                canvas.drawRoundRect(shadowRect, r, r, shadowPaint)
            }
            if (isFocused) {
                canvas.drawRoundRect(strokeRect, r, r, focusGlowPaint)
            }
            canvas.drawRoundRect(rect, r, r, scrimPaint)
            canvas.drawRoundRect(rect, r, r, fillPaint)
            if (Color.alpha(tintColor) > 0) {
                canvas.drawRoundRect(rect, r, r, tintPaint)
            }
            canvas.drawRoundRect(rect, r, r, grainPaint)
            if (topHighlightPaint.shader != null) {
                val inset = minOf(radiusPx * 0.72f, rect.width() * 0.25f)
                val y = rect.top + strokePx * 1.1f
                canvas.drawLine(rect.left + inset, y, rect.right - inset, y, topHighlightPaint)
            }
            canvas.drawRoundRect(strokeRect, r, r, borderPaint)
        }

        override fun setAlpha(alpha: Int) {
            scrimPaint.alpha = (Color.alpha(scrimColor) * alpha) / 255
            fillPaint.alpha = (Color.alpha(fillColor) * alpha) / 255
            tintPaint.alpha = (Color.alpha(tintColor) * alpha) / 255
            borderPaint.alpha = alpha
            topHighlightPaint.alpha = alpha
            grainPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            tintPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
