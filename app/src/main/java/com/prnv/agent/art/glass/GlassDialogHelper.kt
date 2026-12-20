package com.prnv.agent.art.glass

import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Applies API 31+ cross-window background blur to AlertDialogs when enabled by the system,
 * falling back cleanly to a denser dark translucent glass panel otherwise.
 */
internal object GlassDialogHelper {
    fun applyGlass(dialog: AlertDialog, context: Context) {
        val window = dialog.window ?: return
        val useBlur = GlassCapabilities.canUseRealWindowBlur(context)
        val fill = if (useBlur) GlassConfig.DIALOG_FILL else GlassConfig.DIALOG_FILL_FALLBACK
        window.setBackgroundDrawable(
            GlassDrawables.overlayPanel(
                context = context,
                cornerRadiusDp = GlassConfig.RADIUS_DIALOG_DP,
                fillColor = fill,
                borderColor = GlassConfig.OVERLAY_BORDER_COLOR
            )
        )
        if (useBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val blurPx = (GlassConfig.BLUR_RADIUS_DP * context.resources.displayMetrics.density).roundToInt()
            runCatching {
                window.setBackgroundBlurRadius(blurPx)
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.apply {
                    blurBehindRadius = (blurPx * 0.65f).roundToInt()
                    dimAmount = 0.42f
                }
            }
        }
        // Keep text and action labels crisp white / ice blue on dark glass regardless of system mode.
        val titleId = context.resources.getIdentifier("alertTitle", "id", "android")
        if (titleId != 0) {
            dialog.findViewById<TextView>(titleId)?.setTextColor(GlassConfig.TEXT_PRIMARY)
        }
        dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(GlassConfig.TEXT_SECONDARY)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(GlassConfig.ACCENT_BLUE)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(GlassConfig.TEXT_SECONDARY)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(GlassConfig.ACCENT_PINK)
    }
}
