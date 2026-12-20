package com.prnv.agent.core

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
import android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
import android.widget.FrameLayout
import android.widget.TextView
import com.prnv.agent.R
import com.prnv.agent.art.glass.GlassConfig
import org.json.JSONObject
import kotlin.math.roundToInt

/** Non-touchable cursor, ink and announcement layer; hidden before screenshots and gestures. */
internal class PrnvOverlays(private val ax: PrnvWindows, announcementMs: Long) : AutoCloseable {
    private val wm = ax.getSystemService(WindowManager::class.java)!!
    private fun dp(v: Int) = (v * ax.resources.displayMetrics.density).roundToInt()
    private fun layout(w: Int, h: Int, flags: Int) = WindowManager.LayoutParams(
        w, h, TYPE_ACCESSIBILITY_OVERLAY,
        FLAG_NOT_FOCUSABLE or FLAG_LAYOUT_IN_SCREEN or flags,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private val topInset = wm.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(
        WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout()
    ).top
    private val banner = PrnvAnnouncement(ax, announcementMs)
    private val ink = PrnvInk(ax)
    private val pointer = PrnvPointer(ax)
    private val layerParams = layout(MATCH_PARENT, MATCH_PARENT, FLAG_NOT_TOUCHABLE or FLAG_KEEP_SCREEN_ON)
    private var hiddenForCapture = false
    private val layer = FrameLayout(ax).apply {
        clipChildren = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        addView(ink, MATCH_PARENT, MATCH_PARENT)
        addView(pointer, MATCH_PARENT, MATCH_PARENT)
        addView(
            banner,
            FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { setMargins(dp(16), topInset + dp(8), dp(16), dp(48)) }
        )
    }

    init {
        pointer.connecting()
        wm.addView(layer, layerParams)
    }

    fun connected(voice: Boolean) {
        if (voice) pointer.greet() else pointer.finishConnecting()
    }

    fun dismissGreeting() = pointer.dismissGreeting()

    fun announce(value: String) = banner.show(value).also { if (it) pointer.dismissGreeting() }

    fun draw(params: JSONObject, width: Int, height: Int): Boolean {
        if (!layer.isAttachedToWindow) return false
        if (params.optBoolean("clear")) {
            ink.clear()
            banner.dismiss()
            return true
        }
        return ink.add(params, width, height).also { if (it) pointer.dismissGreeting() }
    }

    fun point(x: Float, y: Float, press: Boolean, travelMs: Long = 100) {
        pointer.point(x, y, press, travelMs)
    }

    fun targetChanged(available: Boolean) {
        ink.clear()
        pointer.targetChanged(available)
        banner.dismiss()
    }

    fun setHiddenForCapture(hidden: Boolean) {
        if (hiddenForCapture == hidden || layer.parent == null) return
        hiddenForCapture = hidden
        layer.animate().cancel()
        layer.visibility = if (hidden) View.GONE else View.VISIBLE
        layerParams.alpha = if (hidden) 0f else 1f
        runCatching { wm.updateViewLayout(layer, layerParams) }
    }

    fun showEndPill(message: String): Boolean {
        if (PrnvWindows.instance !== ax || layer.parent == null ||
            ax.getSystemService(android.app.KeyguardManager::class.java)!!.isKeyguardLocked ||
            !ax.getSystemService(android.os.PowerManager::class.java)!!.isInteractive
        ) return false
        close()
        val icon = ax.getDrawable(R.drawable.cursor)!!.apply { setBounds(0, 0, dp(18), dp(18)) }
        val notice = TextView(ax).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            background = GradientDrawable().apply {
                setColor(GlassConfig.OVERLAY_FILL)
                cornerRadius = dp(32).toFloat()
                setStroke(maxOf(1, dp(1)), GlassConfig.OVERLAY_BORDER_COLOR)
            }
            text = message.take(120)
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(Color.WHITE)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setCompoundDrawables(icon, null, null, null)
            compoundDrawablePadding = dp(7)
            setPadding(dp(17), dp(8), dp(17), dp(8))
            minimumHeight = dp(36)
        }
        wm.addView(
            notice,
            layout(WRAP_CONTENT, WRAP_CONTENT, FLAG_NOT_TOUCHABLE).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = topInset + dp(6)
                title = "PRNV Agent session end"
            }
        )
        ax.keepEndPill(notice, 4_000L)
        return true
    }

    override fun close() {
        targetChanged(false)
        if (layer.parent != null) runCatching { wm.removeViewImmediate(layer) }
    }
}
