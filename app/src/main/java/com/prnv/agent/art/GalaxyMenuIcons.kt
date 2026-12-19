package com.prnv.agent.art

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.withSave
import com.prnv.agent.AccessGuide

/** Illustrations in a 28-unit grid with the origin at the center of each badge. */
internal class GalaxyMenuIcons(guide: AccessGuide) {
    private val pink = guide == AccessGuide.GALAXY_13
    private val magnifier = guide == AccessGuide.GALAXY_16
    private val roundedSquare = pink || guide == AccessGuide.GALAXY_14
    private val blue = if (roundedSquare) 0xff1e79f9.toInt() else 0xff397aff.toInt()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val badge = Path().apply {
        if (roundedSquare) {
            moveTo(0f, -14f)
            cubicTo(10f, -14f, 14f, -10f, 14f, 0f)
            cubicTo(14f, 10f, 10f, 14f, 0f, 14f)
            cubicTo(-10f, 14f, -14f, 10f, -14f, 0f)
            cubicTo(-14f, -10f, -10f, -14f, 0f, -14f)
            close()
        } else addCircle(0f, 0f, 14f, Path.Direction.CW)
    }
    private val arrow = Path().apply {
        moveTo(0f, -5f); lineTo(0f, 2f)
        moveTo(-3.5f, -1.5f); lineTo(0f, 2f); lineTo(3.5f, -1.5f)
        moveTo(-3.5f, 4.5f); lineTo(3.5f, 4.5f)
    }
    private val house = Path().apply {
        moveTo(-6.7f, -2f)
        quadTo(-6.7f, -3f, -5.8f, -3.7f)
        lineTo(-1.1f, -7.6f)
        quadTo(0f, -8.5f, 1.1f, -7.6f)
        lineTo(5.8f, -3.7f)
        quadTo(6.7f, -3f, 6.7f, -2f)
        lineTo(6.7f, 4.7f)
        quadTo(6.7f, 6.3f, 5f, 6.3f)
        lineTo(-5f, 6.3f)
        quadTo(-6.7f, 6.3f, -6.7f, 4.7f)
        close()
    }

    private fun fill(color: Int) = paint.apply { style = Paint.Style.FILL; this.color = color }
    private fun stroke(color: Int, size: Float) = paint.apply {
        style = Paint.Style.STROKE
        strokeWidth = size
        this.color = color
    }

    fun installed(c: Canvas) = with(c) {
        val tint = if (pink) 0xffe27281.toInt() else blue
        drawPath(badge, fill(tint))
        drawRoundRect(-7.2f, -7.2f, 7.2f, 7.2f, 1.8f, 1.8f, fill(Color.WHITE))
        drawPath(arrow, stroke(tint, 1.35f))
    }

    fun shortcuts(c: Canvas) = with(c) {
        drawPath(badge, fill(blue))
        drawPath(house, fill(Color.WHITE))
        plus(0f, 0f, 3.1f, blue)
    }

    fun advanced(c: Canvas) = with(c) {
        val tint = if (pink) 0xfffa8e0c.toInt() else blue
        drawPath(badge, fill(tint))
        withSave {
            translate(-3f, -.4f)
            drawCircle(0f, 0f, 5.1f, fill(Color.WHITE))
            repeat(6) {
                drawRoundRect(-1.5f, -6.5f, 1.5f, -4f, .65f, .65f, paint)
                rotate(60f)
            }
            drawCircle(0f, 0f, 2.4f, fill(tint))
        }
        plus(6.2f, 3.8f, 2.5f, Color.WHITE)
    }

    fun about(c: Canvas) = with(c) {
        val tint = if (pink) 0xff808080.toInt() else 0xff6868a3.toInt()
        drawPath(badge, fill(tint))
        if (magnifier) {
            drawCircle(-1.3f, -1.3f, 6.3f, fill(Color.WHITE))
            drawLine(2.5f, 2.5f, 7f, 7f, stroke(Color.WHITE, 1.35f))
            plus(-1.3f, -1.3f, 2.6f, tint)
        } else {
            drawCircle(0f, 0f, if (roundedSquare) 8.3f else 7.5f, fill(Color.WHITE))
            drawCircle(0f, -3.8f, .95f, fill(tint))
            drawLine(-1.2f, -.6f, .4f, -.6f, stroke(tint, 1.35f))
            drawLine(.4f, -.6f, .4f, 4.1f, paint)
        }
    }

    fun interaction(c: Canvas) = with(c) {
        drawPath(badge, fill(if (pink) 0xff2dab9c.toInt() else 0xffed5881.toInt()))
        drawArc(-6f, -8f, 1.8f, -.2f, 138f, 222f, false, stroke(Color.WHITE, 1.4f))
        drawRoundRect(-2.4f, .3f, 5.6f, 7.4f, 3f, 3f, fill(Color.WHITE))
        drawLine(-4.4f, 2.8f, -1.2f, 6f, stroke(Color.WHITE, 2.2f))
        drawLine(-1.7f, -4f, -1.7f, 4f, paint)
        for (i in 0..2) drawLine(.5f + 2f*i, .4f + i*.35f, .5f + 2f*i, 3.5f, paint)
    }

    private fun Canvas.plus(x: Float, y: Float, size: Float, tint: Int) {
        drawLine(x - size, y, x + size, y, stroke(tint, 1.1f))
        drawLine(x, y - size, x, y + size, paint)
    }
}
