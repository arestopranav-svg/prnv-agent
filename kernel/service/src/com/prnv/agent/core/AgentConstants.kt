package com.prnv.agent.core

/** Central named constants for PRNV Agent Phase 3 reliability, rate limits, and UI limits. */
internal object AgentConstants {
    const val OWN_PACKAGE = "com.prnv.agent"
    const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
    const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"

    // API gate & retry policy (free tier: 15 RPM -> enforce 14/60s + 4.5s gap).
    const val MIN_CALL_GAP_MS = 4_500L
    const val WINDOW_DURATION_MS = 60_000L
    const val MAX_CALLS_PER_WINDOW = 14
    const val MAX_API_RETRIES = 3
    const val RETRY_MARGIN_MS = 1_000L
    val BACKOFF_429_MS = longArrayOf(15_000L, 30_000L, 60_000L)
    val BACKOFF_TRANSIENT_MS = longArrayOf(2_000L, 5_000L, 10_000L)

    const val CONNECT_TIMEOUT_MS = 15_000
    const val READ_TIMEOUT_MS = 35_000

    // Agent loop & action execution limits.
    const val MAX_STEPS = 30
    const val MAX_BATCH_SIZE = 6
    const val BATCH_ACTION_SETTLE_MS = 120L
    const val START_SETTLE_MS = 250L
    const val TAP_TREE_POLL_INTERVAL_MS = 150L
    const val TAP_TREE_POLL_MAX_MS = 1_500L
    const val APP_OPEN_POLL_INTERVAL_MS = 200L
    const val APP_OPEN_POLL_MAX_MS = 3_000L
    const val SEND_POLL_INTERVAL_MS = 150L
    const val SEND_POLL_MAX_MS = 900L
    const val WAIT_MIN_SECONDS = 1
    const val WAIT_MAX_SECONDS = 60
    const val CONFIRM_TIMEOUT_MS = 60_000L

    // Swipe safe area (0-1000 relative coordinates) to avoid Android system gesture bars.
    const val SWIPE_SAFE_MIN_X = 100
    const val SWIPE_SAFE_MAX_X = 900
    const val SWIPE_SAFE_MIN_Y = 150
    const val SWIPE_SAFE_MAX_Y = 850

    // Screen capture & accessibility tree caps.
    const val MAX_TREE_NODES = 150
    const val MAX_NODE_TEXT_CHARS = 80
    const val SPARSE_TREE_NODE_THRESHOLD = 4
    const val SCREENSHOT_MAX_DIM = 1024
    const val SCREENSHOT_QUALITY = 70
    const val SCREENSHOT_THROTTLE_RETRY_MS = 600L
    const val SCREENSHOT_MAX_LOCAL_RETRIES = 4
    const val OVERLAY_HIDE_SETTLE_MS = 50L

    // Memory & report limits.
    const val MAX_FINDINGS = 24
    const val MAX_FINDING_CHARS = 180
    const val MAX_FINDINGS_TOTAL_CHARS = 2_400
    const val MAX_HISTORY_ITEMS = 20
    const val SHORT_REPORT_MIN_CHARS = 90

    // Edge bubble & overlay dimensions.
    const val EDGE_BUBBLE_DP = 38
    const val ANNOUNCEMENT_MS = 2_400L

    // Safe log tag (never log API keys or screen contents).
    const val LOG_TAG = "PRNVAgent"
}
