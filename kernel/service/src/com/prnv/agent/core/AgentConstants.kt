package com.prnv.agent.core

/** Central named constants for PRNV Agent Phase 3 reliability, rate limits, and UI limits. */
internal object AgentConstants {
    const val OWN_PACKAGE = "com.prnv.agent"
    const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
    const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
    const val GROQ_CHAT_URL = "https://api.groq.com/openai/v1/chat/completions"
    const val DEFAULT_GROQ_MODEL = "qwen/qwen3.8-27b"
    const val OPENROUTER_CHAT_URL = "https://openrouter.ai/api/v1/chat/completions"
    const val DEFAULT_OPENROUTER_MODEL = "nvidia/nemotron-3.5-super-vl:free"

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
    const val TAP_VERIFY_SETTLE_MS = 120L
    const val TAP_LOADING_POLL_INTERVAL_MS = 250L
    const val TAP_LOADING_POLL_MAX_MS = 8_000L
    const val TAP_MAX_RETRIES = 1
    const val TAP_MIN_TARGET_DP = 28f
    const val TAP_MAX_ZOOM_ATTEMPTS = 2
    const val TAP_MAX_SCROLL_INTO_VIEW = 2
    const val TAP_RETRY_OFFSET_FRACTION = 0.28f
    const val TAP_PINCH_DURATION_MS = 320L
    const val TAP_ZOOM_SETTLE_MS = 350L
    const val TAP_LOG_LABEL_MAX_CHARS = 36
    const val APP_OPEN_POLL_INTERVAL_MS = 200L
    const val APP_OPEN_POLL_MAX_MS = 3_000L
    const val SEND_POLL_INTERVAL_MS = 150L
    const val SEND_POLL_MAX_MS = 900L
    const val WAIT_MIN_SECONDS = 1
    const val WAIT_MAX_SECONDS = 60
    const val CONFIRM_TIMEOUT_MS = 60_000L
    const val CHROME_PACKAGE = "com.android.chrome"
    const val LOOP_MAX_SAME_ACTION = 2
    const val LOOP_MAX_BLOCKED_ATTEMPTS = 3
    const val LOOP_TAP_PROXIMITY_PX = 24
    const val LOOP_SWIPE_BUCKET = 40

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
    const val UNCHANGED_LOCAL_WAIT_MS = 450L
    const val UNCHANGED_MAX_LOCAL_WAITS = 2
    const val TERMINAL_MIN_READABLE_CHARS = 24

    // Terminal packages (use terminal_type clipboard paste instead of editable typing).
    val TERMINAL_PACKAGES = setOf("com.termux")
    const val TERMUX_HOME_PATH = "/data/data/com.termux/files/home"
    const val TERMINAL_PASTE_SETTLE_MS = 350L
    const val TERMINAL_OUTPUT_SETTLE_MS = 650L
    const val TERMINAL_LONG_PRESS_MS = 650L

    // Voice, session, queue, and wake-word limits.
    const val MAX_COMMAND_QUEUE = 3
    const val MAX_SESSION_CONTEXT_ITEMS = 5
    const val SESSION_IDLE_TIMEOUT_MS = 30_000L
    const val ASK_USER_TIMEOUT_MS = 30_000L
    const val CONFIRM_VOICE_TIMEOUT_MS = 20_000L
    const val WAKE_COMMAND_TIMEOUT_MS = 5_000L
    const val LOCKED_QUEUE_TIMEOUT_MS = 60_000L
    const val WAKE_COOLDOWN_MS = 3_000L
    const val TTS_POST_SPEECH_GUARD_MS = 500L
    const val SPEECH_SILENCE_HINT_MS = 1_800L
    const val MAX_UNCLEAR_SPEECH_FAILURES = 3
    const val SPEECH_RETRY_BACKOFF_MIN_MS = 700L
    const val SPEECH_RETRY_BACKOFF_MAX_MS = 6_000L

    // Wake word VAD sensitivity thresholds (RMS normalized 0..1).
    const val WAKE_VAD_LOW = 0.14f
    const val WAKE_VAD_MEDIUM = 0.09f
    const val WAKE_VAD_HIGH = 0.055f

    // Memory & report limits.
    const val MAX_FINDINGS = 8
    const val MAX_FINDING_CHARS = 180
    const val MAX_FINDINGS_TOTAL_CHARS = 1_600
    const val MAX_HISTORY_ITEMS = 20
    const val SHORT_REPORT_MIN_CHARS = 90

    // Task checklist & session memory limits (Update 4).
    const val SESSION_SCHEMA_VERSION = 1
    const val CHECKLIST_MAX_STEPS = 12
    const val CHECKLIST_MAX_TITLE_CHARS = 72
    const val CHECKLIST_MAX_NOTE_CHARS = 120
    const val SESSION_MAX_SAVED = 3
    const val SESSION_CONTEXT_MAX_CHARS = 1_200
    const val SESSION_MAX_BLOCKED_KEYS = 40
    const val SESSION_MAX_LOOP_ENTRIES = 80
    const val CHECKLIST_MAX_REJECTED_ACTIONS = 3
    const val SESSION_SCREEN_SUMMARY_MAX_CHARS = 180

    // Update 4.1 safety & splash limits.
    const val PAYMENT_PAGE_MIN_WEAK_SIGNALS = 2
    const val SPLASH_TOTAL_MS = 1_320L

    // Update 5 Multi-Key API Vault & rotation limits.
    const val VAULT_GEMINI_SLOTS = 6
    const val VAULT_GROQ_SLOTS = 3
    const val VAULT_OPENROUTER_SLOTS = 3
    const val VAULT_COOLDOWN_RATE_LIMIT_MS = 60_000L
    const val VAULT_COOLDOWN_DAILY_MS = 3_600_000L
    const val VAULT_COOLDOWN_MAX_MS = 3_600_000L
    const val VAULT_TIMEOUT_RETRIES_PER_SLOT = 1
    const val VAULT_MAX_ATTEMPTS_PER_STEP = 14
    const val VAULT_TEST_MAX_TOKENS = 4

    // Edge bubble & overlay dimensions.
    const val EDGE_BUBBLE_DP = 38
    const val ANNOUNCEMENT_MS = 2_400L

    // Safe log tag (never log API keys, transcripts, or screen contents).
    const val LOG_TAG = "PRNVAgent"
}
