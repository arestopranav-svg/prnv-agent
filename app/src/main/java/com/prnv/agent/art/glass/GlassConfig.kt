package com.prnv.agent.art.glass

/**
 * Single source of truth for all Liquid Glass visual tokens, alphas, corner radii,
 * blur limits, blob motion timings, and feature flags.
 */
internal object GlassConfig {
    // Master toggle for real cross-window / RenderEffect blur on supported devices.
    const val REAL_BLUR_ENABLED = true
    const val BLUR_RADIUS_DP = 24f

    // Base & background radial-gradient blobs (slightly desaturated dark premium palette).
    const val BASE_BG = 0xFF05060A.toInt()
    const val BLOB_BLUE = 0xFF3B6EF5.toInt()
    const val BLOB_PINK = 0xFFD4559A.toInt()
    const val BLOB_VIOLET = 0xFF7B4FD6.toInt()

    const val BLOB_BLUE_ALPHA = 0.36f
    const val BLOB_PINK_ALPHA = 0.34f
    const val BLOB_VIOLET_ALPHA = 0.30f

    // Slow drifting loop periods (seconds -> milliseconds).
    const val BLOB_PERIOD_BLUE_MS = 20_000L
    const val BLOB_PERIOD_PINK_MS = 31_000L
    const val BLOB_PERIOD_VIOLET_MS = 43_000L
    // LCM-independent master clock period for smooth continuous phase angles.
    const val BLOB_CLOCK_MS = 60_000L

    // Corner radii (dp).
    const val RADIUS_CARD_DP = 28f
    const val RADIUS_FIELD_DP = 20f
    const val RADIUS_BANNER_DP = 20f
    const val RADIUS_PILL_DP = 100f
    const val RADIUS_DIALOG_DP = 28f
    const val RADIUS_MENU_DP = 20f
    const val RADIUS_OVERLAY_PANEL_DP = 22f
    const val RADIUS_OVERLAY_CONFIRM_DP = 24f

    // Frosted glass surface fill + inner dark scrim (guarantees >= 4.5:1 text contrast on worst-case blob overlap).
    const val CARD_WHITE_ALPHA = 0.10f
    const val CARD_SCRIM_COLOR = 0xFF0A0C12.toInt()
    const val CARD_SCRIM_ALPHA = 0.44f

    const val FIELD_WHITE_ALPHA = 0.10f
    const val FIELD_SCRIM_ALPHA = 0.44f
    const val FIELD_FOCUSED_WHITE_ALPHA = 0.14f

    // Denser translucent fallback when blur is unavailable / low-RAM / power saver.
    const val FALLBACK_WHITE_ALPHA = 0.13f
    const val FALLBACK_SCRIM_COLOR = 0xFF080A10.toInt()
    const val FALLBACK_SCRIM_ALPHA = 0.52f

    // Subtle procedural grain overlay (cached 128x128 BitmapShader).
    const val GRAIN_ALPHA = 0.03f
    const val GRAIN_TILE_PX = 128

    // Directional 1dp edge light border alphas.
    const val BORDER_WIDTH_DP = 1f
    const val BORDER_TOP_LEFT_ALPHA = 0.64f
    const val BORDER_MID_ALPHA = 0.10f
    const val BORDER_BOTTOM_RIGHT_ALPHA = 0.22f
    const val BORDER_FOCUSED_TOP_LEFT_ALPHA = 0.85f
    const val BORDER_FOCUSED_MID_ALPHA = 0.28f
    const val BORDER_FOCUSED_BOTTOM_RIGHT_ALPHA = 0.42f
    const val TOP_HIGHLIGHT_ALPHA = 0.26f

    // Soft outer shadow below glass surfaces.
    const val SHADOW_ALPHA = 0.32f

    // Tinted glass pill button colours (colour lives inside the frosted glass).
    const val PILL_START_TINT = 0xFF2F76E8.toInt()
    const val PILL_START_ALPHA = 0.44f
    const val PILL_MIC_TINT = 0xFFC84488.toInt()
    const val PILL_MIC_ALPHA = 0.46f
    const val PILL_STOP_TINT = 0xFFC43048.toInt()
    const val PILL_STOP_ALPHA = 0.54f
    const val PILL_PRIMARY_LIGHT_ALPHA = 0.22f
    const val PILL_SECONDARY_ALPHA = 0.12f
    const val PILL_CHIP_UNSELECTED_ALPHA = 0.10f
    const val PILL_CHIP_SELECTED_TINT = 0xFF3A7BE8.toInt()
    const val PILL_CHIP_SELECTED_ALPHA = 0.52f
    const val PILL_CONFIRM_YES_TINT = 0xFF267E44.toInt()
    const val PILL_CONFIRM_YES_ALPHA = 0.58f
    const val PILL_CONFIRM_NO_ALPHA = 0.16f

    // Press motion & single shine sweep (only on press; zero endless shimmer).
    const val PRESS_SCALE = 0.96f
    const val PRESS_DOWN_MS = 80L
    const val PRESS_UP_MS = 220L
    const val SHINE_SWEEP_MS = 300L
    const val SHINE_ALPHA = 0.36f

    // Text colours (always dark theme regardless of system light/dark mode).
    const val TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    const val TEXT_SECONDARY = 0xB8FFFFFF.toInt() // 72% white
    const val TEXT_HINT = 0x99FFFFFF.toInt() // 60% white for >= 4.5:1 over worst-case blob overlap

    // Status & accent colours re-tinted for dark glass.
    const val ACCENT_BLUE = 0xFFA6CCFF.toInt()
    const val ACCENT_PINK = 0xFFF4A8D0.toInt()
    const val STATUS_ERROR = 0xFFFF9FA8.toInt()
    const val STATUS_WARNING = 0xFFFFD294.toInt()
    const val STATUS_SUCCESS = 0xFF8CE6B0.toInt()
    const val ERROR_TINT = 0xFF8E2432.toInt()
    const val WARNING_TINT = 0xFF946422.toInt()
    const val VOICE_TINT = 0xFF2855A6.toInt()
    const val VOICE_BAR_COLOR = 0xFFA6CCFF.toInt()

    // Switch glass track & bead thumb colours.
    const val SWITCH_TRACK_OFF_ALPHA = 0.14f
    const val SWITCH_ON_START = 0xFFD4559A.toInt() // soft pink
    const val SWITCH_ON_END = 0xFF3B6EF5.toInt() // soft blue
    const val SWITCH_ON_ALPHA = 0.72f

    // Separate-window overlay & dialog glass (dark translucent; readable over pure white apps).
    const val DIALOG_FILL = 0xE00E1018.toInt() // ~88% when blurred
    const val DIALOG_FILL_FALLBACK = 0xF00E1018.toInt() // ~94% fallback
    const val OVERLAY_FILL = 0xE60C0E16.toInt() // ~90% dark glass
    const val OVERLAY_CONFIRM_FILL = 0xEB0C0E16.toInt() // ~92% dark glass
    const val OVERLAY_BUBBLE_FILL = 0xEB0C0E16.toInt() // ~92% dark glass
    const val OVERLAY_BORDER_COLOR = 0x55FFFFFF
    const val OVERLAY_CONFIRM_BORDER_COLOR = 0x99FFD294.toInt()
}
