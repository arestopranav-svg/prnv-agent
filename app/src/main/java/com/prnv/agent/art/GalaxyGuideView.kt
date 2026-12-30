package com.prnv.agent.art

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.View
import android.view.animation.LinearInterpolator
import androidx.core.graphics.withSave
import com.prnv.agent.AccessGuide
import com.prnv.agent.R

/** A non-interactive example. The caption below it also describes the entire path. */
internal class GalaxyGuideView @JvmOverloads constructor(
    context: Context, guide: AccessGuide = AccessGuide.current()
) : View(context) {
    private val recent = guide == AccessGuide.GALAXY_RECENT
    private val shortcuts = recent || guide == AccessGuide.GALAXY_16
    private val fullBleed = guide == AccessGuide.GALAXY_13 || guide == AccessGuide.GALAXY_14
    private val inset = if (fullBleed) 0f else 10f
    private val iconX = when (guide) {
        AccessGuide.GALAXY_13 -> 34f
        AccessGuide.GALAXY_14 -> 36f
        else -> 42f
    }
    private val icons = GalaxyMenuIcons(guide)
    private val neighbor = context.getString(
        if (shortcuts) R.string.galaxy_accessibility_shortcuts else R.string.galaxy_advanced
    )
    private val interaction = context.getString(R.string.galaxy_interaction)
    private val about = context.getString(R.string.galaxy_about)
    private val count = context.getString(R.string.galaxy_example_count)
    private val off = context.getString(R.string.galaxy_off)
    private val heading = context.getString(R.string.galaxy_accessibility)
    private val app = context.getString(R.string.app_name)
    private val privacy = context.getString(R.string.galaxy_privacy)
    private val notifications = context.getString(R.string.galaxy_notifications)
    private val permissions = context.getString(R.string.galaxy_permissions)
    private val installedStatus = context.getString(R.string.galaxy_installed)
    private val bounds = Path().apply { addRoundRect(0f, 0f, 360f, 246f, 24f, 24f, Path.Direction.CW) }
    private val metrics = Paint.FontMetrics()
    private val night = resources.configuration.isNightModeActive
    private val surface = if (night) Color.BLACK else when (guide) {
        AccessGuide.GALAXY_13 -> 0xfff6f6f6.toInt()
        AccessGuide.GALAXY_14 -> 0xfff7f6f9.toInt()
        AccessGuide.GALAXY_RECENT -> 0xfff3f3f5.toInt()
        else -> 0xfff1f1f3.toInt()
    }
    private val card = if (night) 0xff18181b.toInt() else 0xfffdfcff.toInt()
    private val text = if (night) Color.WHITE else 0xff010103.toInt()
    private val secondary = if (night) 0xffb5b5ba.toInt() else 0xff66666c.toInt()
    private val blue = if (night) 0xff78b6ff.toInt() else 0xff1263dc.toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val icon = requireNotNull(context.getDrawable(R.mipmap.ic_launcher))
    private val service = context.getString(R.string.controls_name)
    private val shortcut = context.getString(R.string.galaxy_shortcut, service)
    private val installed = context.getString(R.string.galaxy_installed_apps)
    private val info = context.getString(R.string.galaxy_app_info)
    private val allow = context.getString(R.string.galaxy_allow_restricted)
    private val warningOnly = context.getString(R.string.galaxy_warning_only)
    // Two conditional App info frames, then the three Accessibility frames.
    private val animation = ValueAnimator.ofFloat(0f, 5f).apply {
        duration = 10_000L
        interpolator = LinearInterpolator()
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { invalidate() }
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        updateAnimation(isVisible)
    }

    override fun onDetachedFromWindow() {
        animation.cancel()
        super.onDetachedFromWindow()
    }

    private fun updateAnimation(visible: Boolean) {
        animation.cancel()
        if (visible && ValueAnimator.areAnimatorsEnabled()) {
            animation.start()
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val progress = if (animation.isRunning) animation.animatedValue as Float else 2.55f
        drawFrame(canvas, progress)
    }

    internal fun drawFrame(canvas: Canvas, progress: Float) = canvas.withSave {
        val w = this@GalaxyGuideView.width
        val h = this@GalaxyGuideView.height
        val scale = minOf(w / 360f, h / 276f, context.dp(400) / 360f)
        val frame = progress.toInt().coerceIn(0, 4)
        val phase = progress - frame
        val appInfo = frame < 2
        val step = if (appInfo) frame else frame - 2
        val steps = if (appInfo) 2 else 3
        translate((w - 360f * scale) / 2, (h - 276f * scale) / 2)
        scale(scale, scale)
        withSave {
            clipPath(bounds)
            drawColor(surface)
            if (appInfo) drawInfo(step, phase) else drawAccess(step, phase)
        }
        // The caption sits on Joyride's black background in both system themes.
        val caption = 0xffb5b5ba.toInt()
        label(if (appInfo) warningOnly else heading, 26f, 264f, 13f, caption)
        for (i in 0 until steps) {
            paint.color = if (i == step) 0xff78b6ff.toInt() else caption
            drawCircle(334f - (steps - 1 - i) * 15f, 264f, 3f, paint)
        }
    }

    // The lower section of Accessibility, normalized to a 360-unit viewport.
    private fun Canvas.drawList(phase: Float) {
        header(heading, menu = true, search = !shortcuts)
        val row = if (recent) 52f else 56f
        val targetH = if (recent) 64f else 69.333f
        val titleX = iconX + 30f
        val top = if (recent) 50f else 44f
        val split = top + row
        val bottom = split + targetH
        val center = (split + bottom) / 2
        val scroll = (1f - phase / .36f).coerceIn(0f, 1f)
        withSave {
            clipRect(0f, top, 360f, 246f)
            translate(0f, (row + 20f) * scroll * scroll * (3f - 2f * scroll))
            group(top - row - 20f, top - 20f)
            val prev = top - row / 2 - 20f
            withSave { translate(iconX, prev); icons.interaction(this) }
            label(interaction, titleX, prev)
            group(top, bottom)
            withSave {
                translate(iconX, top + row / 2)
                if (shortcuts) icons.shortcuts(this) else icons.advanced(this)
            }
            label(neighbor, titleX, top + row / 2)
            divider(titleX, split)
            withSave { translate(iconX, center); icons.installed(this) }
            label(installed, titleX, center - 8f)
            label(count, titleX, center + 12f, 13f, blue)
            group(bottom + 20f, bottom + 20f + row)
            val last = bottom + 20f + row / 2
            withSave { translate(iconX, last); icons.about(this) }
            label(about, titleX, last)
            if (scroll == 0f) {
                highlight(inset + 3f, split + 1f, 357f - inset, bottom - 2f, 320f, center, phase)
            }
        }
    }

    private fun Canvas.drawAccess(step: Int, phase: Float) {
        when (step) {
            0 -> drawList(phase)
            1 -> {
                header(installed)
                group(54f, 124f)
                label(service, 26f, 79f)
                label(off, 26f, 100f, 14f, secondary)
                highlight(inset + 3f, 56f, 357f - inset, 122f, 320f, 89f, phase)
            }
            else -> {
                header(service)
                group(54f, 112f)
                label(off, 26f, 83f)
                toggle(83f)
                if (shortcuts) {
                    group(128f, 246f)
                    label(shortcut, 26f, 161f, 15f)
                    divider(26f, 194f)
                    label(info, 26f, 220f)
                    box(295f, 152f, 296f, 170f, 0f, dividerColor)
                    toggle(161f)
                }
                highlight(296f, 62f, 340f, 104f, 318f, 83f, phase)
            }
        }
    }

    private fun Canvas.drawInfo(step: Int, phase: Float) {
        header(info, menu = step == 0)
        icon.setBounds(26, 76, 52, 102)
        icon.draw(this)
        label(app, 68f, 81f)
        label(installedStatus, 68f, 101f, 13f, secondary)
        if (shortcuts) {
            label(privacy, 26f, 139f, 13f, secondary, bold = true)
            group(152f, 257f)
            label(notifications, 26f, 179f)
            divider(26f, 205f)
            label(permissions, 26f, 230f)
        }
        if (step == 0) {
            highlight(308f, 6f, 344f, 42f, 326f, 24f, phase)
        } else {
            paint.typeface = Typeface.SANS_SERIF
            paint.textSize = 15f
            val size = 15f * minOf(1f, 151f / paint.measureText(allow))
            paint.textSize = size
            val left = 346f - paint.measureText(allow) - 54f
            box(left, 2f, 346f, 46f, 22f, if (night) 0xff353539.toInt() else Color.WHITE)
            label(allow, left + 14f, 24f, size)
            highlight(left, 2f, 346f, 46f, 328f, 24f, phase)
        }
    }

    private val dividerColor = if (night) 0xff323236.toInt() else 0xffe5e5e9.toInt()

    private fun Canvas.divider(x: Float, y: Float) {
        box(x, y - .5f, 334f, y + .5f, 0f, dividerColor)
    }

    private fun Canvas.group(top: Float, bottom: Float) {
        box(inset, top, 360f - inset, bottom, 27f, card)
    }

    private fun Canvas.header(title: String, menu: Boolean = false, search: Boolean = false) {
        val x = if (fullBleed) 31f else 35f
        paint.color = text
        paint.strokeWidth = 1.6f
        paint.strokeCap = Paint.Cap.ROUND
        drawLine(x + 4f, 16f, x - 4f, 24f, paint)
        drawLine(x - 4f, 24f, x + 4f, 32f, paint)
        val titleSize = if (title == info) 18f else 20f
        label(title, x + 25f, 24f, titleSize, bold = true)
        if (search) {
            paint.style = Paint.Style.STROKE
            drawCircle(281f, 22f, 6.8f, paint)
            drawLine(286f, 27f, 292f, 33f, paint)
            paint.style = Paint.Style.FILL
        }
        if (menu) for (i in -1..1) drawCircle(326f, 24f + 6.5f * i, 1.55f, paint)
    }

    private fun Canvas.label(value: String, x: Float, cy: Float, size: Float = 17f,
                             color: Int = text, bold: Boolean = false) {
        paint.color = color
        paint.typeface = if (bold) Typeface.create(Typeface.SANS_SERIF, 700, false) else Typeface.SANS_SERIF
        paint.textSize = size
        paint.getFontMetrics(metrics)
        drawText(value, x, cy - (metrics.ascent + metrics.descent) / 2, paint)
    }

    private fun Canvas.toggle(cy: Float) {
        box(304f, cy - 8f, 332f, cy + 8f, 8f, if (night) 0xff616167.toInt() else 0xffa0a0a2.toInt())
        paint.color = Color.WHITE
        drawCircle(312f, cy, 6.6f, paint)
    }

    private fun Canvas.box(l: Float, t: Float, r: Float, b: Float, radius: Float, color: Int) {
        paint.color = color
        drawRoundRect(l, t, r, b, radius, radius, paint)
    }

    private fun Canvas.highlight(l: Float, t: Float, r: Float, b: Float, cx: Float, cy: Float, phase: Float) {
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        box(l, t, r, b, if (r - l > 280f) 13f else 21f, blue)
        val pulse = ((phase - .36f) / .6f).coerceIn(0f, 1f)
        paint.alpha = ((1 - pulse) * 220).toInt()
        drawCircle(cx, cy, 8f + pulse * 12f, paint)
        paint.style = Paint.Style.FILL
        paint.alpha = ((1 - pulse) * 64).toInt()
        drawCircle(cx, cy, 8f + pulse * 12f, paint)
        paint.alpha = 255
    }
}
