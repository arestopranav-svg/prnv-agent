package com.prnv.agent.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/** Converts 0-1000 screenshot-relative coordinates or exact pixel centers and dispatches gestures. */
internal class PrnvGesture(
    private val ax: PrnvWindows,
    private val screen: Rect
) {
    private val main = Handler(Looper.getMainLooper())

    fun toScreenPixels(normX: Int, normY: Int): Pair<Int, Int> {
        val clampedX = normX.coerceIn(0, 1000)
        val clampedY = normY.coerceIn(0, 1000)
        val px = (screen.left + (clampedX / 1000f) * (screen.width() - 1).coerceAtLeast(1))
            .roundToInt().coerceIn(screen.left, (screen.right - 1).coerceAtLeast(screen.left))
        val py = (screen.top + (clampedY / 1000f) * (screen.height() - 1).coerceAtLeast(1))
            .roundToInt().coerceIn(screen.top, (screen.bottom - 1).coerceAtLeast(screen.top))
        return px to py
    }

    suspend fun tapPixels(px: Int, py: Int): Boolean {
        val cx = px.coerceIn(screen.left, (screen.right - 1).coerceAtLeast(screen.left))
        val cy = py.coerceIn(screen.top, (screen.bottom - 1).coerceAtLeast(screen.top))
        val path = Path().apply { moveTo(cx.toFloat(), cy.toFloat()) }
        return dispatch(StrokeDescription(path, 0, TAP_DURATION_MS))
    }

    suspend fun longPressPixels(px: Int, py: Int, durationMs: Long = AgentConstants.TERMINAL_LONG_PRESS_MS): Boolean {
        val cx = px.coerceIn(screen.left, (screen.right - 1).coerceAtLeast(screen.left))
        val cy = py.coerceIn(screen.top, (screen.bottom - 1).coerceAtLeast(screen.top))
        val path = Path().apply { moveTo(cx.toFloat(), cy.toFloat()) }
        return dispatch(StrokeDescription(path, 0, durationMs))
    }

    suspend fun tapNormalized(normX: Int, normY: Int): Boolean {
        val (px, py) = toScreenPixels(normX, normY)
        return tapPixels(px, py)
    }

    fun clampSwipeCoordX(normX: Int): Int =
        normX.coerceIn(AgentConstants.SWIPE_SAFE_MIN_X, AgentConstants.SWIPE_SAFE_MAX_X)

    fun clampSwipeCoordY(normY: Int): Int =
        normY.coerceIn(AgentConstants.SWIPE_SAFE_MIN_Y, AgentConstants.SWIPE_SAFE_MAX_Y)

    suspend fun swipeNormalized(normX1: Int, normY1: Int, normX2: Int, normY2: Int): Boolean {
        val sx1 = clampSwipeCoordX(normX1)
        val sy1 = clampSwipeCoordY(normY1)
        val sx2 = clampSwipeCoordX(normX2)
        val sy2 = clampSwipeCoordY(normY2)
        val (x1, y1) = toScreenPixels(sx1, sy1)
        val (x2, y2) = toScreenPixels(sx2, sy2)
        if (x1 == x2 && y1 == y2) return false
        if (sx1 != normX1 || sy1 != normY1 || sx2 != normX2 || sy2 != normY2) {
            Log.i(AgentConstants.LOG_TAG, "swipe_clamped safe_zone")
        }
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        return dispatch(StrokeDescription(path, 0, SWIPE_DURATION_MS))
    }

    private suspend fun dispatch(stroke: StrokeDescription): Boolean = suspendCancellableCoroutine { cont ->
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription) {
                if (cont.isActive) cont.resume(true)
            }

            override fun onCancelled(description: GestureDescription) {
                if (cont.isActive) cont.resume(false)
            }
        }
        val accepted = try {
            ax.dispatchGesture(gesture, callback, main)
        } catch (e: RuntimeException) {
            Log.w(AgentConstants.LOG_TAG, "Touch dispatch failed", e)
            false
        }
        if (!accepted && cont.isActive) cont.resume(false)
    }

    private companion object {
        const val TAP_DURATION_MS = 45L
        const val SWIPE_DURATION_MS = 260L
    }
}
