package com.prnv.agent.core

import kotlin.math.abs

/**
 * Pure URL validation, pre-loop URL intent detection, safe URL redaction for logs,
 * and per-task loop detection guard (no Android dependencies so unit tests run directly).
 */
internal object UrlHelper {
    data class ValidationResult(
        val valid: Boolean,
        val reason: String = "",
        val schemeHint: String = ""
    )

    sealed class PreLoopUrlIntent {
        data class OpenAndFinish(val url: String) : PreLoopUrlIntent()
        data class OpenAndContinue(val url: String) : PreLoopUrlIntent()
    }

    private val urlInTextRegex = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val anySchemeRegex = Regex("""^([A-Za-z][A-Za-z0-9+.\-]*):""")
    private val httpPrefixRegex = Regex("""^https?://([^/?#\s]+)""", RegexOption.IGNORE_CASE)

    // Matches non-open intents or explicit refusals in command text AFTER the URL is masked out.
    private val refuseOpenRegex = Regex(
        pattern = """\b(don'?t\s+(?:open|visit|go\s+to|launch|load)|do\s+not\s+(?:open|visit|go\s+to|launch|load)|not\s+open|never\s+(?:open|visit|go\s+to)|without\s+opening|mat\s+khol\w*|nahi\s+khol\w*|nahin\s+khol\w*|bina\s+khole|mat\s+jao|not\s+to\s+open)\b""",
        option = RegexOption.IGNORE_CASE
    )
    private val nonOpenOnlyVerbRegex = Regex(
        pattern = """\b(send|bhej|bhejo|pathao|share|copy|paste|forward|save|bookmark|download|explain|discuss|summarize|review|analyze|translate|what\s+is|tell\s+me\s+about|write|type|likho|likh|reply|message|msg|dm|email|whatsapp|telegram|sms|note|remember|store|is\s+this|check\s+if)\b""",
        option = RegexOption.IGNORE_CASE
    )

    private val openOnlyLeadingRegex = Regex(
        pattern = """^(?:please\s+|pls\s+|kindly\s+)?(?:open|visit|go\s+to|goto|browse\s+to|load|kholo|khol\s+do|khol|khul|jao|ja)\s+<URL>(?:\s+(?:please|pls|in\s+chrome|in\s+browser|on\s+chrome|browser\s+mein|chrome\s+mein))?\s*[.!?]*$""",
        option = RegexOption.IGNORE_CASE
    )
    private val openOnlyTrailingRegex = Regex(
        pattern = """^(?:please\s+|pls\s+)?<URL>\s+(?:ko\s+|pe\s+|par\s+)?(?:open|visit|open\s+karo|open\s+kardo|open\s+kar\s+do|kholo|khol\s+do|khol\s+dena|khol|khul|jao|par\s+jao|pe\s+jao)\s*(?:please|pls|in\s+chrome|in\s+browser|on\s+chrome)?\s*[.!?]*$""",
        option = RegexOption.IGNORE_CASE
    )
    private val openContinueLeadingRegex = Regex(
        pattern = """^(?:please\s+|pls\s+|kindly\s+)?(?:open|visit|go\s+to|goto|browse\s+to|load|kholo|khol\s+do|khol|khul|jao|ja)\s+<URL>(?:[\s,]+.+)$""",
        option = RegexOption.IGNORE_CASE
    )
    private val openContinueTrailingRegex = Regex(
        pattern = """^(?:please\s+|pls\s+)?<URL>\s+(?:ko\s+|pe\s+|par\s+)?(?:kholo|khol\s+do|open\s+karo|open\s+kardo|open\s+kar\s+do)(?:[\s,]+.+)$""",
        option = RegexOption.IGNORE_CASE
    )
    private val knownBrowsers = setOf(
        AgentConstants.CHROME_PACKAGE,
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "org.mozilla.fenix",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.sec.android.app.sbrowser",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.duckduckgo.mobile.android",
        "com.vivaldi.browser",
        "org.chromium.chrome",
        "com.kiwibrowser.browser"
    )

    /**
     * Validates that [rawUrl] is an http or https URL with a non-empty host and no control chars.
     * Never decodes, encodes, lowercases, trims query params, or rewrites [rawUrl].
     */
    fun validateHttpUrl(rawUrl: String): ValidationResult {
        if (rawUrl.isEmpty()) return ValidationResult(false, "empty_url", "")
        if (rawUrl.any { it.code < 0x20 || it.code == 0x7f }) {
            return ValidationResult(false, "control_chars", extractSchemeHint(rawUrl))
        }
        if (rawUrl.any { it.isWhitespace() }) {
            return ValidationResult(false, "contains_whitespace", extractSchemeHint(rawUrl))
        }
        val scheme = extractSchemeHint(rawUrl)
        if (scheme != "http" && scheme != "https") {
            return ValidationResult(false, "unsupported_scheme", scheme)
        }
        val authorityMatch = httpPrefixRegex.find(rawUrl)
            ?: return ValidationResult(false, "missing_host", scheme)
        val authority = authorityMatch.groupValues[1]
        // Strip optional userinfo only for host validation (never mutates rawUrl).
        val hostPort = authority.substringAfterLast('@')
        val host = if (hostPort.startsWith("[")) {
            hostPort.substringBefore(']').removePrefix("[")
        } else {
            hostPort.substringBefore(':')
        }
        if (host.isBlank() || host.contains('\\')) {
            return ValidationResult(false, "missing_host", scheme)
        }
        return ValidationResult(true, "", scheme)
    }

    /** Returns at most scheme and host for safe logging (never path, query, fragment, or userinfo). */
    fun safeUrlForLog(rawUrl: String): String {
        val scheme = extractSchemeHint(rawUrl)
        if (scheme != "http" && scheme != "https") {
            return if (scheme.isNotEmpty()) "invalid_scheme:$scheme" else "invalid_url"
        }
        val authorityMatch = httpPrefixRegex.find(rawUrl) ?: return "$scheme://"
        val hostPort = authorityMatch.groupValues[1].substringAfterLast('@')
        val host = if (hostPort.startsWith("[")) {
            hostPort.substringBefore(']') + "]"
        } else {
            hostPort.substringBefore(':')
        }
        return if (host.isNotBlank()) "$scheme://$host" else "$scheme://"
    }

    /** Replaces any http/https URL inside free text with scheme://host only. */
    fun redactUrlsInText(raw: String): String {
        if (!raw.contains("://")) return raw
        return urlInTextRegex.replace(raw) { match ->
            val trimmed = stripSurroundingUrlPunctuation(match.value)
            val suffix = match.value.removePrefix(trimmed)
            safeUrlForLog(trimmed) + suffix
        }
    }

    fun isLikelyBrowserPackage(pkg: String): Boolean =
        pkg.lowercase() in knownBrowsers || pkg.contains("browser", ignoreCase = true)

    /**
     * Detects a single http/https URL in [command] before calling the model.
     * Auto-opens ONLY when the intent is clearly to open/visit/go to/kholo it (or just the URL).
     * Returns null if there are multiple URLs, negative intent, or send/copy/discuss intent.
     */
    fun detectPreLoopUrl(command: String): PreLoopUrlIntent? {
        val trimmedCmd = command.trim()
        if (trimmedCmd.isEmpty()) return null

        val matches = urlInTextRegex.findAll(trimmedCmd).toList()
        if (matches.size != 1) return null

        val match = matches[0]
        val extractedUrl = stripSurroundingUrlPunctuation(match.value)
        if (!validateHttpUrl(extractedUrl).valid) return null

        // Build command text with the exact URL span masked as <URL> so URL words never affect intent.
        val urlStart = match.range.first
        val urlEnd = urlStart + extractedUrl.length
        val masked = buildString {
            append(trimmedCmd.substring(0, urlStart))
            append("<URL>")
            append(trimmedCmd.substring(urlEnd))
        }.replace(Regex("""["'`<>\(\[\{]*<URL>["'`>\)\]\}]*"""), " <URL> ")
            .replace(Regex("""\s+"""), " ")
            .trim()

        // Explicit refusal to open always goes to the model.
        if (refuseOpenRegex.containsMatchIn(masked)) return null

        // Check if command is purely the URL (ignoring surrounding punctuation/quotes/brackets).
        val withoutPlaceholder = masked.replace("<URL>", "")
            .replace(Regex("""[\s.,!?;:"'`()\[\]{}<>]+"""), "")
        if (withoutPlaceholder.isEmpty()) {
            return PreLoopUrlIntent.OpenAndFinish(extractedUrl)
        }

        // Exact "open <URL>" / "visit <URL>" / "go to <URL>" / "<URL> kholo".
        if (openOnlyLeadingRegex.matches(masked) || openOnlyTrailingRegex.matches(masked)) {
            return PreLoopUrlIntent.OpenAndFinish(extractedUrl)
        }

        // Leading open + further instructions (e.g., "open https://... and read the price").
        if (openContinueLeadingRegex.matches(masked) || openContinueTrailingRegex.matches(masked)) {
            return PreLoopUrlIntent.OpenAndContinue(extractedUrl)
        }

        // Any send/copy/discuss/question intent without a leading open clause goes to the model.
        if (nonOpenOnlyVerbRegex.containsMatchIn(masked)) return null

        return null
    }

    /**
     * Strips only trailing sentence punctuation or unmatched closing brackets outside the URL.
     * Never modifies anything inside the URL.
     */
    internal fun stripSurroundingUrlPunctuation(candidate: String): String {
        var end = candidate.length
        while (end > 0) {
            val ch = candidate[end - 1]
            val shouldStrip = when (ch) {
                '.', ',', '!', ':', '"', '\'', '`', '>' -> true
                '?' -> true // Trailing bare '?' in natural text; query params always have content after '?'
                ')' -> countChar(candidate, '(', end) < countChar(candidate, ')', end)
                ']' -> countChar(candidate, '[', end) < countChar(candidate, ']', end)
                '}' -> countChar(candidate, '{', end) < countChar(candidate, '}', end)
                else -> false
            }
            if (shouldStrip) end-- else break
        }
        return candidate.substring(0, end)
    }

    private fun countChar(s: String, target: Char, endExclusive: Int): Int {
        var count = 0
        for (i in 0 until endExclusive) {
            if (s[i] == target) count++
        }
        return count
    }

    private fun extractSchemeHint(rawUrl: String): String {
        val m = anySchemeRegex.find(rawUrl.trimStart()) ?: return ""
        return m.groupValues[1].lowercase().take(24)
    }
}

/**
 * Per-task loop detection guard using (treeHash, actionSignature) counts across the whole task
 * so both consecutive and A-B-A-B loops are caught.
 *
 * - Allows the same action on the same unchanged screen up to 2 times; NEVER allows a 3rd.
 * - Treats taps on the same element OR within [tapProximityPx] of each other as the same action.
 * - Exempts done, ask, ask_user. Does NOT exempt wait.
 * - Triggers stop after [maxBlockedAttempts] blocked attempts in one task.
 */
internal class AgentLoopGuard(
    private val maxExecutionsPerKey: Int = AgentConstants.LOOP_MAX_SAME_ACTION,
    private val maxBlockedAttempts: Int = AgentConstants.LOOP_MAX_BLOCKED_ATTEMPTS,
    private val tapProximityPx: Int = AgentConstants.LOOP_TAP_PROXIMITY_PX
) {
    sealed class CheckResult {
        data object Allow : CheckResult()
        data class Block(
            val executionCount: Int,
            val totalBlocks: Int,
            val shouldStop: Boolean,
            val safeDescription: String
        ) : CheckResult()
    }

    private data class RecordedEntry(
        val treeHash: Int,
        val signature: String,
        val isTap: Boolean,
        val nodeKey: String?,
        val tapX: Int,
        val tapY: Int,
        val safeDescription: String,
        var count: Int
    )

    private val entries = mutableListOf<RecordedEntry>()
    var totalBlocks: Int = 0
        private set
    private val stuckDescriptions = mutableListOf<String>()

    fun stuckSummary(): String =
        if (stuckDescriptions.isEmpty()) "repeated action on unchanged screen"
        else stuckDescriptions.distinct().joinToString("; ")

    fun exportSnapshot(): LoopGuardSnapshot = LoopGuardSnapshot(
        entries = entries.takeLast(AgentConstants.SESSION_MAX_LOOP_ENTRIES).map {
            LoopEntrySnapshot(
                treeHash = it.treeHash,
                signature = it.signature,
                isTap = it.isTap,
                nodeKey = it.nodeKey,
                tapX = it.tapX,
                tapY = it.tapY,
                safeDescription = it.safeDescription,
                count = it.count
            )
        },
        totalBlocks = totalBlocks,
        stuckDescriptions = stuckDescriptions.distinct().takeLast(10)
    )

    fun restoreSnapshot(snapshot: LoopGuardSnapshot) {
        entries.clear()
        snapshot.entries.takeLast(AgentConstants.SESSION_MAX_LOOP_ENTRIES).forEach { e ->
            entries.add(
                RecordedEntry(
                    treeHash = e.treeHash,
                    signature = e.signature,
                    isTap = e.isTap,
                    nodeKey = e.nodeKey,
                    tapX = e.tapX,
                    tapY = e.tapY,
                    safeDescription = e.safeDescription,
                    count = e.count.coerceAtLeast(1)
                )
            )
        }
        totalBlocks = snapshot.totalBlocks.coerceAtLeast(0)
        stuckDescriptions.clear()
        stuckDescriptions.addAll(snapshot.stuckDescriptions.distinct().takeLast(10))
    }

    fun checkAndRecord(
        treeHash: Int,
        action: GeminiClient.Action,
        targetNode: PrnvWindows.NodeSnapshot?,
        tapPixels: Pair<Int, Int>? = null
    ): CheckResult {
        if (action.type in EXEMPT_ACTIONS) return CheckResult.Allow

        val isTap = action.type == "tap"
        val nodeKey = if (isTap && targetNode != null) buildNodeKey(targetNode) else null
        val tx = tapPixels?.first ?: action.x
        val ty = tapPixels?.second ?: action.y
        val signature = buildSignature(action, nodeKey, tx, ty)
        val safeDesc = buildSafeDescription(action, targetNode)

        val existing = entries.firstOrNull { entry ->
            entry.treeHash == treeHash && matchesEntry(entry, isTap, nodeKey, tx, ty, signature)
        }

        if (existing != null) {
            if (existing.count >= maxExecutionsPerKey) {
                totalBlocks++
                stuckDescriptions.add(safeDesc)
                return CheckResult.Block(
                    executionCount = existing.count,
                    totalBlocks = totalBlocks,
                    shouldStop = totalBlocks >= maxBlockedAttempts,
                    safeDescription = safeDesc
                )
            }
            existing.count++
            return CheckResult.Allow
        }

        entries.add(
            RecordedEntry(
                treeHash = treeHash,
                signature = signature,
                isTap = isTap,
                nodeKey = nodeKey,
                tapX = tx,
                tapY = ty,
                safeDescription = safeDesc,
                count = 1
            )
        )
        return CheckResult.Allow
    }

    private fun matchesEntry(
        entry: RecordedEntry,
        isTap: Boolean,
        nodeKey: String?,
        tapX: Int,
        tapY: Int,
        signature: String
    ): Boolean {
        if (isTap && entry.isTap) {
            if (nodeKey != null && entry.nodeKey != null && nodeKey == entry.nodeKey) return true
            if (abs(entry.tapX - tapX) <= tapProximityPx && abs(entry.tapY - tapY) <= tapProximityPx) {
                return true
            }
            return false
        }
        return entry.signature == signature
    }

    private fun buildNodeKey(node: PrnvWindows.NodeSnapshot): String =
        "${node.className}|${node.viewId}|${node.label().take(40)}|${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}"

    private fun buildSignature(
        action: GeminiClient.Action,
        nodeKey: String?,
        tapX: Int,
        tapY: Int
    ): String {
        return when (action.type) {
            "tap" -> if (nodeKey != null) "tap:node:$nodeKey" else "tap:pt:$tapX,$tapY"
            "swipe" -> {
                val dir = when {
                    abs(action.y - action.y2) >= abs(action.x - action.x2) -> when {
                        action.y > action.y2 -> "UP"
                        action.y < action.y2 -> "DOWN"
                        else -> "NONE"
                    }
                    action.x > action.x2 -> "LEFT"
                    action.x < action.x2 -> "RIGHT"
                    else -> "NONE"
                }
                val b = AgentConstants.LOOP_SWIPE_BUCKET
                "swipe:$dir:${action.x / b},${action.y / b}->${action.x2 / b},${action.y2 / b}"
            }
            "type" -> {
                val norm = action.text.trim()
                "type:${norm.length}:${norm.hashCode()}"
            }
            "terminal_type" -> {
                val norm = action.command.trim()
                "terminal_type:${action.enter}:${norm.length}:${norm.hashCode()}"
            }
            "send" -> {
                if (action.x > 0 || action.y > 0) {
                    val b = AgentConstants.LOOP_TAP_PROXIMITY_PX.coerceAtLeast(1)
                    "send:${tapX / b},${tapY / b}"
                } else {
                    "send"
                }
            }
            "open_app" -> "open_app:${action.pkg.trim().lowercase()}"
            "open_url" -> "open_url:${action.url.length}:${action.url.hashCode()}"
            "wait" -> "wait:${action.waitSeconds}"
            else -> action.type
        }
    }

    private fun buildSafeDescription(
        action: GeminiClient.Action,
        targetNode: PrnvWindows.NodeSnapshot?
    ): String = when (action.type) {
        "tap" -> {
            val label = targetNode?.label()?.take(36).orEmpty()
            if (label.isNotBlank()) "tap(\"$label\")" else "tap(${action.x},${action.y})"
        }
        "swipe" -> {
            val dir = when {
                abs(action.y - action.y2) >= abs(action.x - action.x2) -> if (action.y > action.y2) "up" else "down"
                action.x > action.x2 -> "left"
                else -> "right"
            }
            "swipe($dir)"
        }
        "type" -> "type(${action.text.length} chars)"
        "terminal_type" -> "terminal_type(${action.command.length} chars)"
        "open_app" -> "open_app(${action.pkg.trim()})"
        "open_url" -> "open_url(${UrlHelper.safeUrlForLog(action.url)})"
        "wait" -> "wait(${action.waitSeconds}s)"
        else -> action.type
    }

    companion object {
        val EXEMPT_ACTIONS = setOf("done", "ask", "ask_user")
    }
}
