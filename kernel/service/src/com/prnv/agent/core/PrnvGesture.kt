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

/** Converts 0-1000 screenshot-relative coordinates to real pixels and dispatches gestures. */
internal class PrnvGesture(
    private val ax: PrnvWindows,
    private val screen: Rect,
    private val overlay: PrnvOverlays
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

    suspend fun tapNormalized(normX: Int, normY: Int): Boolean {
        val (px, py) = toScreenPixels(normX, normY)
        overlay.point(px.toFloat(), py.toFloat(), press = true)
        val path = Path().apply { moveTo(px.toFloat(), py.toFloat()) }
        return dispatch(StrokeDescription(path, 0, TAP_DURATION_MS))
    }

    suspend fun swipeNormalized(normX1: Int, normY1: Int, normX2: Int, normY2: Int): Boolean {
        val (x1, y1) = toScreenPixels(normX1, normY1)
        val (x2, y2) = toScreenPixels(normX2, normY2)
        if (x1 == x2 && y1 == y2) return false
        overlay.point(x1.toFloat(), y1.toFloat(), press = true)
        overlay.point(x2.toFloat(), y2.toFloat(), press = false, travelMs = SWIPE_DURATION_MS)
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
            Log.w(TAG, "Touch dispatch failed", e)
            false
        }
        if (!accepted && cont.isActive) cont.resume(false)
    }

    private companion object {
        const val TAG = "PRNVAgent"
        const val TAP_DURATION_MS = 45L
        const val SWIPE_DURATION_MS = 260L
    }
}
