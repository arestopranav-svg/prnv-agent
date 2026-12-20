package com.prnv.agent.art.glass

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.view.WindowManager

/**
 * Runtime hardware and system-setting checks governing blur and ambient motion fallbacks.
 */
internal object GlassCapabilities {
    fun isPowerSaveMode(context: Context): Boolean {
        val pm = context.getSystemService(PowerManager::class.java)
        return pm?.isPowerSaveMode == true
    }

    fun isLowRamDevice(context: Context): Boolean {
        val am = context.getSystemService(ActivityManager::class.java)
        return am?.isLowRamDevice == true
    }

    fun areAnimatorsEnabled(): Boolean = ValueAnimator.areAnimatorsEnabled()

    fun isCrossWindowBlurEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val wm = context.getSystemService(WindowManager::class.java) ?: return false
        return runCatching { wm.isCrossWindowBlurEnabled }.getOrDefault(false)
    }

    /** True only when real cross-window blur is safe, enabled, and supported on this device. */
    fun canUseRealWindowBlur(context: Context): Boolean {
        if (!GlassConfig.REAL_BLUR_ENABLED) return false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        if (isPowerSaveMode(context)) return false
        if (isLowRamDevice(context)) return false
        return isCrossWindowBlurEnabled(context)
    }

    /** True when slow ambient blob drift should animate instead of drawing static. */
    fun canAnimateBlobs(context: Context): Boolean {
        if (isPowerSaveMode(context)) return false
        if (isLowRamDevice(context)) return false
        if (!areAnimatorsEnabled()) return false
        return true
    }

    /** True when translucent fallback alpha should be boosted for legibility. */
    fun useDenseFallback(context: Context): Boolean {
        if (!GlassConfig.REAL_BLUR_ENABLED) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        if (isPowerSaveMode(context)) return true
        if (isLowRamDevice(context)) return true
        return false
    }
}
