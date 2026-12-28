package com.prnv.agent.core

/**
 * Pure Update 2 decision logic for "One Step, One Screenshot".
 * Zero Android dependencies so unit tests run directly on the JVM.
 */
internal object ScreenshotPolicy {
    enum class ScreenshotReason {
        NONE,
        SPARSE_TREE,
        MODEL_REQUESTED,
        UPDATE1_DIRECTIVE,
        TERMINAL_UNREADABLE
    }

    data class ScreenshotInput(
        val treeHash: Int,
        val isSparse: Boolean,
        val inTerminal: Boolean,
        val terminalReadable: Boolean,
        val modelRequestedScreenshot: Boolean,
        val forceScreenshotNext: Boolean,
        val imagedTreeHashes: Set<Int>
    )

    data class ScreenshotDecision(
        val shouldCapture: Boolean,
        val reason: ScreenshotReason,
        val suppressedDuplicate: Boolean = false
    )

    enum class UnchangedScreenAction {
        PROCEED_CALL_AI,
        WAIT_LOCALLY_FIRST,
        CALL_AI_NO_EFFECT,
        STOP_STUCK
    }

    data class UnchangedScreenInput(
        val treeUnchanged: Boolean,
        val hadActionLastStep: Boolean,
        val lastActionWasWait: Boolean,
        val hasLoopDirective: Boolean,
        val hasUserReply: Boolean,
        val needsScreenshotAllowed: Boolean,
        val localWaitCount: Int,
        val maxLocalWaits: Int,
        val alreadyNotifiedUnchangedHash: Int?,
        val currentTreeHash: Int
    )

    enum class ErrorCategory {
        QUOTA_OR_RATE_LIMIT,
        BAD_REQUEST_OR_PAYLOAD,
        CONTENT_BLOCKED,
        BAD_RESPONSE,
        TIMEOUT_OR_SERVER,
        INVALID_KEY_OR_MODEL,
        NO_NETWORK,
        OTHER
    }

    enum class FallbackAction {
        RETRY_OR_FALLBACK,
        FALLBACK_ONCE_WITH_IMAGE,
        STOP_NO_FALLBACK
    }

    // Extra-key toolbar labels commonly shown by Termux when the terminal buffer itself is unreadable.
    private val terminalToolbarTokens = setOf(
        "esc", "tab", "ctrl", "alt", "home", "end", "pgup", "pgdn",
        "up", "down", "left", "right", "ins", "del", "bksp",
        "keyboard", "paste", "drawer", "new session", "toggle soft keyboard",
        "-", "/", "|", "\\", ":", "~", "$"
    )

    /**
     * Returns true only when the accessibility tree in a terminal contains readable output text
     * (beyond short extra-keys toolbar buttons).
     */
    fun isTerminalOutputReadable(
        nodeTexts: List<String>,
        isSparse: Boolean,
        minChars: Int = AgentConstants.TERMINAL_MIN_READABLE_CHARS
    ): Boolean {
        if (isSparse) return false
        var totalUsefulChars = 0
        var hasLongLine = false
        for (raw in nodeTexts) {
            val clean = raw.trim()
            if (clean.isEmpty()) continue
            val lower = clean.lowercase()
            if (lower in terminalToolbarTokens) continue
            totalUsefulChars += clean.length
            if (clean.length >= 12) hasLongLine = true
        }
        return hasLongLine || totalUsefulChars >= minChars
    }

    /**
     * Text-first screenshot decision. Never attaches an image solely because treeUnchanged is true.
     * Suppresses duplicate requests for screens whose image has already been sent in this task.
     */
    fun decideScreenshot(input: ScreenshotInput): ScreenshotDecision {
        val alreadyImaged = input.treeHash in input.imagedTreeHashes

        if (input.forceScreenshotNext) {
            return if (alreadyImaged) {
                ScreenshotDecision(false, ScreenshotReason.NONE, suppressedDuplicate = true)
            } else {
                ScreenshotDecision(true, ScreenshotReason.UPDATE1_DIRECTIVE)
            }
        }
        if (input.modelRequestedScreenshot) {
            return if (alreadyImaged) {
                ScreenshotDecision(false, ScreenshotReason.NONE, suppressedDuplicate = true)
            } else {
                ScreenshotDecision(true, ScreenshotReason.MODEL_REQUESTED)
            }
        }
        if (input.isSparse) {
            return if (alreadyImaged) {
                ScreenshotDecision(false, ScreenshotReason.NONE, suppressedDuplicate = true)
            } else {
                ScreenshotDecision(true, ScreenshotReason.SPARSE_TREE)
            }
        }
        if (input.inTerminal && !input.terminalReadable) {
            return if (alreadyImaged) {
                ScreenshotDecision(false, ScreenshotReason.NONE, suppressedDuplicate = true)
            } else {
                ScreenshotDecision(true, ScreenshotReason.TERMINAL_UNREADABLE)
            }
        }
        return ScreenshotDecision(false, ScreenshotReason.NONE)
    }

    /**
     * Decides how to handle a screen whose treeHash matches the previous step.
     * - Never replays actions that tap/type/send/open.
     * - Waits locally first (bounded by [maxLocalWaits]) with zero API calls.
     * - Allows at most one text-only AI call when a loop directive exists or after local waits expire.
     * - Stops and reports stuck if nothing new exists after that one call.
     */
    fun decideUnchangedScreen(input: UnchangedScreenInput): UnchangedScreenAction {
        if (!input.treeUnchanged) return UnchangedScreenAction.PROCEED_CALL_AI
        if (input.hasUserReply || input.needsScreenshotAllowed) {
            return UnchangedScreenAction.PROCEED_CALL_AI
        }

        val alreadyNotified = input.alreadyNotifiedUnchangedHash == input.currentTreeHash

        if (input.hasLoopDirective) {
            return if (alreadyNotified) {
                UnchangedScreenAction.STOP_STUCK
            } else {
                UnchangedScreenAction.CALL_AI_NO_EFFECT
            }
        }

        if (alreadyNotified) {
            return UnchangedScreenAction.STOP_STUCK
        }

        if ((input.hadActionLastStep || input.lastActionWasWait) && input.localWaitCount < input.maxLocalWaits) {
            return UnchangedScreenAction.WAIT_LOCALLY_FIRST
        }

        return UnchangedScreenAction.CALL_AI_NO_EFFECT
    }

    /**
     * Never captures a new screenshot for reports. Reuses [lastScreenshot] only when it matches
     * the current screen AND findings/tree text alone are insufficient.
     */
    fun shouldAttachImageForReport(
        findings: List<String>,
        treeIsSparse: Boolean,
        lastScreenshot: String?,
        lastScreenshotTreeHash: Int?,
        currentTreeHash: Int
    ): Boolean {
        if (lastScreenshot.isNullOrBlank()) return false
        if (lastScreenshotTreeHash == null || lastScreenshotTreeHash != currentTreeHash) return false
        if (findings.isNotEmpty() && !treeIsSparse) return false
        return true
    }

    /** Maps GeminiClient.ErrorKind into Update 2 fallback categories. */
    fun categorizeError(kind: GeminiClient.ErrorKind): ErrorCategory = when (kind) {
        GeminiClient.ErrorKind.QUOTA_DAILY,
        GeminiClient.ErrorKind.QUOTA_RATE_LIMIT -> ErrorCategory.QUOTA_OR_RATE_LIMIT
        GeminiClient.ErrorKind.BAD_REQUEST,
        GeminiClient.ErrorKind.PAYLOAD_TOO_LARGE -> ErrorCategory.BAD_REQUEST_OR_PAYLOAD
        GeminiClient.ErrorKind.CONTENT_BLOCKED -> ErrorCategory.CONTENT_BLOCKED
        GeminiClient.ErrorKind.BAD_RESPONSE -> ErrorCategory.BAD_RESPONSE
        GeminiClient.ErrorKind.TIMEOUT,
        GeminiClient.ErrorKind.TRANSIENT_HTTP -> ErrorCategory.TIMEOUT_OR_SERVER
        GeminiClient.ErrorKind.WRONG_KEY,
        GeminiClient.ErrorKind.NO_KEY,
        GeminiClient.ErrorKind.NO_MODEL,
        GeminiClient.ErrorKind.MODEL_NOT_FOUND -> ErrorCategory.INVALID_KEY_OR_MODEL
        GeminiClient.ErrorKind.NO_INTERNET -> ErrorCategory.NO_NETWORK
        GeminiClient.ErrorKind.HTTP_ERROR -> ErrorCategory.OTHER
    }

    /**
     * Provider fallback rules:
     * - Quota/rate limit: retry/fallback as now.
     * - Bad request, oversized payload, content block, parse error, no network: never fan out.
     * - Timeout/server error or invalid key/model: at most 1 fallback carrying the image.
     */
    fun decideFallback(
        category: ErrorCategory,
        hasImage: Boolean,
        fallbacksUsedForCall: Int
    ): FallbackAction = when (category) {
        ErrorCategory.QUOTA_OR_RATE_LIMIT -> FallbackAction.RETRY_OR_FALLBACK
        ErrorCategory.BAD_REQUEST_OR_PAYLOAD,
        ErrorCategory.CONTENT_BLOCKED,
        ErrorCategory.BAD_RESPONSE,
        ErrorCategory.NO_NETWORK,
        ErrorCategory.OTHER -> FallbackAction.STOP_NO_FALLBACK
        ErrorCategory.TIMEOUT_OR_SERVER,
        ErrorCategory.INVALID_KEY_OR_MODEL -> {
            if (fallbacksUsedForCall < 1) {
                FallbackAction.FALLBACK_ONCE_WITH_IMAGE
            } else if (!hasImage && category == ErrorCategory.INVALID_KEY_OR_MODEL) {
                FallbackAction.RETRY_OR_FALLBACK
            } else {
                FallbackAction.STOP_NO_FALLBACK
            }
        }
    }
}
