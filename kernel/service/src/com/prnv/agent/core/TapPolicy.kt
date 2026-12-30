package com.prnv.agent.core

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure Update 3 decision, verification, retry, safety-policy, and Chrome desktop coordinate logic.
 * Zero Android dependencies so all unit tests run directly on the JVM.
 */
internal object TapPolicy {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
        val height: Int get() = bottom - top
        val centerX: Int get() = left + width / 2
        val centerY: Int get() = top + height / 2
        val area: Long get() = if (width > 0 && height > 0) width.toLong() * height.toLong() else 0L
        fun isValid(): Boolean = width > 0 && height > 0
        fun contains(x: Int, y: Int): Boolean = x >= left && x < right && y >= top && y < bottom
        fun intersect(other: Box): Box? {
            val l = max(left, other.left)
            val t = max(top, other.top)
            val r = min(right, other.right)
            val b = min(bottom, other.bottom)
            return if (r > l && b > t) Box(l, t, r, b) else null
        }
        fun toCompactString(): String = "[$left,$top-$right,$bottom]"
    }

    data class Pt(val x: Int, val y: Int)

    data class ScreenFrame(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val screenshotWidth: Int = 0,
        val screenshotHeight: Int = 0,
        val density: Float = 1f
    ) {
        val width: Int get() = (right - left).coerceAtLeast(1)
        val height: Int get() = (bottom - top).coerceAtLeast(1)
        fun bounds(): Box = Box(left, top, right, bottom)
    }

    enum class VerifyResult(val logToken: String) {
        CHANGED("yes"),
        LOADING("loading"),
        UNCHANGED("no"),
        UNVERIFIABLE("unverified")
    }

    data class NodeInfo(
        val index: Int = -1,
        val text: String = "",
        val desc: String = "",
        val viewId: String = "",
        val className: String = "",
        val bounds: Box = Box(0, 0, 0, 0),
        val clickable: Boolean = false,
        val enabled: Boolean = true,
        val visible: Boolean = true,
        val editable: Boolean = false,
        val checked: Boolean = false,
        val selected: Boolean = false,
        val focused: Boolean = false,
        val expanded: Boolean = false,
        val stateDescription: String = "",
        val windowId: Int = -1,
        val scrollable: Boolean = false,
        val isProgress: Boolean = false
    ) {
        fun label(): String = text.ifBlank { desc }
        fun isToggleable(): Boolean = checked || selected || expanded ||
            className.contains("Switch", ignoreCase = true) ||
            className.contains("CheckBox", ignoreCase = true) ||
            className.contains("RadioButton", ignoreCase = true) ||
            className.contains("ToggleButton", ignoreCase = true)
    }

    data class VerifySnapshot(
        val pkg: String,
        val windowId: Int = -1,
        val urlBarHash: Int = 0,
        val keyboardVisible: Boolean = false,
        val dialogVisible: Boolean = false,
        val nodes: List<NodeInfo> = emptyList(),
        val hasWebView: Boolean = false,
        val isSparse: Boolean = false
    )

    sealed class TargetValidation {
        data class Valid(val node: NodeInfo) : TargetValidation()
        data class Rejected(val reason: String, val safeDetail: String = reason) : TargetValidation()
    }

    private val clockRegex = Regex("""^\d{1,2}:\d{2}(?::\d{2})?(?:\s*[AaPp][Mm])?$""")
    private val dateNoiseRegex = Regex("""^(?:Mon|Tue|Wed|Thu|Fri|Sat|Sun),?\s+[A-Za-z]{3,9}\s+\d{1,2}$""")
    private val batteryNoiseRegex = Regex("""^\d{1,3}%\s*(?:battery|charging)?$""", RegexOption.IGNORE_CASE)
    private val adIdOrTextRegex = Regex(
        """\b(ad_view|ad_banner|ad_container|admob|adsense|doubleclick|sponsored|advertisement|promoted)\b""",
        RegexOption.IGNORE_CASE
    )
    private val loadingTextRegex = Regex(
        """\b(loading|please\s+wait|generating|typing|thinking|connecting|buffering|sending|refreshing|fetching|processing|working\s+on\s+it|one\s+moment)\b""",
        RegexOption.IGNORE_CASE
    )
    private val stopGeneratingRegex = Regex(
        """^(?:stop|stop\s+generating|stop\s+loading|stop\s+responding|cancel\s+generation)$""",
        RegexOption.IGNORE_CASE
    )
    private val sideEffectTermsRegex = Regex(
        """\b(send|post|submit|delete|remove|erase|wipe|confirm|add|add\s+to\s+cart|toggle|buy|pay|subscribe|purchase|place\s+order|order\s+now|checkout|transfer|reply|publish|upload|uninstall|clear\s+data|free\s+trial|start\s+trial)\b""",
        RegexOption.IGNORE_CASE
    )
    private val emailRegex = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
    private val longDigitsRegex = Regex("""\b\d{4,}\b""")

    /** Returns true for clock, date, battery, ads, or empty animation-only nodes that must not count as tap success. */
    fun isNoiseNode(node: NodeInfo): Boolean {
        val idLower = node.viewId.lowercase()
        val label = node.label().trim()
        if (idLower.contains("clock") || idLower.contains("battery") || idLower.contains("signal") ||
            idLower.contains("status_bar") || idLower.contains("notification_icon")
        ) return true
        if (adIdOrTextRegex.containsMatchIn(node.viewId) ||
            (label.equals("Ad", ignoreCase = true) || label.equals("Sponsored", ignoreCase = true) ||
                label.equals("Advertisement", ignoreCase = true))
        ) return true
        if (label.isNotEmpty() && (clockRegex.matches(label) || dateNoiseRegex.matches(label) || batteryNoiseRegex.matches(label))) {
            return true
        }
        if (label.isEmpty() && !node.clickable && !node.editable && !node.checked && !node.selected &&
            !node.focused && !node.expanded && node.stateDescription.isBlank() && !node.isProgress
        ) return true
        return false
    }

    /** Computes a deterministic list of meaningful (non-noise) node signatures for local verification. */
    private fun meaningfulContentDigest(snapshot: VerifySnapshot): Pair<Int, Int> {
        val sb = StringBuilder()
        var totalChars = 0
        for (n in snapshot.nodes) {
            if (isNoiseNode(n)) continue
            val lbl = n.label().trim()
            totalChars += lbl.length
            // Intentionally excludes raw pixel bounds jitter so animations/sticky shifts aren't false positives.
            sb.append(n.className).append('|')
                .append(lbl).append('|')
                .append(n.viewId).append('|')
                .append(n.stateDescription).append('|')
                .append(if (n.enabled) 'E' else 'e')
                .append(if (n.checked) 'C' else 'c')
                .append(if (n.selected) 'S' else 's')
                .append(if (n.focused) 'F' else 'f')
                .append(if (n.expanded) 'X' else 'x')
                .append(';')
        }
        return sb.toString().hashCode() to totalChars
    }

    /** Detects loading/progress/typing/generating states or growing non-noise text content. */
    fun detectLoading(before: VerifySnapshot, after: VerifySnapshot): Boolean {
        for (n in after.nodes) {
            if (isNoiseNode(n)) continue
            if (n.isProgress || n.className.contains("ProgressBar", ignoreCase = true)) return true
            val lbl = n.label().trim()
            if (lbl.isNotEmpty() && loadingTextRegex.containsMatchIn(lbl)) {
                val existedBefore = before.nodes.any { it.label().trim().equals(lbl, ignoreCase = true) }
                if (!existedBefore || n.className.contains("Progress", ignoreCase = true)) return true
                // Still show loading if a "typing"/"generating"/"loading" status is present even across polls.
                if (lbl.contains("generating", ignoreCase = true) ||
                    lbl.contains("typing", ignoreCase = true) ||
                    lbl.contains("loading", ignoreCase = true) ||
                    lbl.contains("thinking", ignoreCase = true)
                ) return true
            }
            if (n.clickable && lbl.isNotEmpty() && stopGeneratingRegex.matches(lbl)) {
                return true
            }
        }
        val (beforeHash, beforeLen) = meaningfulContentDigest(before)
        val (afterHash, afterLen) = meaningfulContentDigest(after)
        // Growing non-noise text strongly suggests streaming reply or progressive page load.
        if (afterHash != beforeHash && afterLen >= beforeLen + 12 && before.pkg == after.pkg) {
            // Only treat as LOADING if the text delta isn't a full screen/URL swap.
            if (before.urlBarHash == after.urlBarHash && before.windowId == after.windowId &&
                !after.dialogVisible && after.nodes.size >= before.nodes.size - 2
            ) {
                val beforeIds = before.nodes.mapTo(mutableSetOf()) { it.viewId + ":" + it.className }
                val afterHasStreamingMarker = after.nodes.any { n ->
                    n.isProgress || loadingTextRegex.containsMatchIn(n.label()) ||
                        (n.clickable && stopGeneratingRegex.matches(n.label().trim()))
                }
                if (afterHasStreamingMarker && beforeIds.isNotEmpty()) return true
            }
        }
        return false
    }

    /**
     * Classifies whether a tap had a real effect using only local accessibility tree snapshots.
     * Ignores clock, notification, battery, ad, and pure animation jitter.
     */
    fun classifyTapEffect(
        before: VerifySnapshot,
        after: VerifySnapshot,
        targetBefore: NodeInfo? = null,
        targetAfter: NodeInfo? = null
    ): VerifyResult {
        if (after.pkg.isBlank() || (before.isSparse && after.isSparse && after.nodes.isEmpty())) {
            return VerifyResult.UNVERIFIABLE
        }
        if (after.isSparse && !after.hasWebView && before.nodes.size >= 4 && after.pkg == before.pkg) {
            return VerifyResult.UNVERIFIABLE
        }
        if (before.isSparse && after.isSparse && before.pkg == after.pkg &&
            before.windowId == after.windowId && before.urlBarHash == after.urlBarHash
        ) {
            return VerifyResult.UNVERIFIABLE
        }

        // Prioritize loading indicators over static unchanged checks.
        if (detectLoading(before, after)) {
            return VerifyResult.LOADING
        }

        // Real effect checks: package, window, dialog, URL bar, keyboard.
        if (after.pkg != before.pkg) return VerifyResult.CHANGED
        if (before.windowId != -1 && after.windowId != -1 && after.windowId != before.windowId) {
            return VerifyResult.CHANGED
        }
        if (after.dialogVisible != before.dialogVisible) return VerifyResult.CHANGED
        if (before.urlBarHash != 0 && after.urlBarHash != 0 && after.urlBarHash != before.urlBarHash) {
            return VerifyResult.CHANGED
        }
        if (after.keyboardVisible != before.keyboardVisible) return VerifyResult.CHANGED

        // Target state changes (checked, selected, focused, expanded, enabled, stateDescription).
        if (targetBefore != null && targetAfter != null) {
            if (targetAfter.checked != targetBefore.checked ||
                targetAfter.selected != targetBefore.selected ||
                targetAfter.focused != targetBefore.focused ||
                targetAfter.expanded != targetBefore.expanded ||
                targetAfter.enabled != targetBefore.enabled ||
                targetAfter.stateDescription != targetBefore.stateDescription
            ) {
                return VerifyResult.CHANGED
            }
        }

        // Noise-filtered content digest (text/state/structure, ignoring clock/ads/animations).
        val (beforeDigest, _) = meaningfulContentDigest(before)
        val (afterDigest, _) = meaningfulContentDigest(after)
        if (afterDigest != beforeDigest) return VerifyResult.CHANGED

        return VerifyResult.UNCHANGED
    }

    /** Returns the visible intersection of [bounds] with [screenBounds], or null if off-screen. */
    fun visibleIntersection(bounds: Box, screenBounds: Box): Box? = bounds.intersect(screenBounds)

    /**
     * Converts 0..1000 screenshot-relative coordinates to physical screen pixels EXACTLY ONCE.
     * Accounts for resized screenshot dimensions (e.g., 1024px cap) and multi-window/offset frame bounds.
     */
    fun screenshotNormToScreenPx(normX: Int, normY: Int, frame: ScreenFrame): Pt {
        val cx = normX.coerceIn(0, 1000)
        val cy = normY.coerceIn(0, 1000)
        val maxScreenX = (frame.right - 1).coerceAtLeast(frame.left)
        val maxScreenY = (frame.bottom - 1).coerceAtLeast(frame.top)

        val px = if (frame.screenshotWidth > 1 && frame.screenshotHeight > 1) {
            val imgX = (cx / 1000f) * (frame.screenshotWidth - 1)
            val scaleX = frame.width.toFloat() / frame.screenshotWidth.toFloat()
            (frame.left + (imgX + 0.5f) * scaleX).roundToInt()
        } else {
            (frame.left + (cx / 1000f) * (frame.width - 1).coerceAtLeast(1)).roundToInt()
        }
        val py = if (frame.screenshotHeight > 1 && frame.screenshotWidth > 1) {
            val imgY = (cy / 1000f) * (frame.screenshotHeight - 1)
            val scaleY = frame.height.toFloat() / frame.screenshotHeight.toFloat()
            (frame.top + (imgY + 0.5f) * scaleY).roundToInt()
        } else {
            (frame.top + (cy / 1000f) * (frame.height - 1).coerceAtLeast(1)).roundToInt()
        }
        return Pt(px.coerceIn(frame.left, maxScreenX), py.coerceIn(frame.top, maxScreenY))
    }

    /** Returns true when element width or height is below [minTargetDp] dp. */
    fun isSmallElement(
        bounds: Box,
        density: Float,
        minTargetDp: Float = AgentConstants.TAP_MIN_TARGET_DP
    ): Boolean {
        if (!bounds.isValid()) return true
        val safeDensity = if (density > 0f) density else 1f
        val widthDp = bounds.width / safeDensity
        val heightDp = bounds.height / safeDensity
        return widthDp < minTargetDp || heightDp < minTargetDp
    }

    /** Returns true when the element is completely off-screen or less than 35% of its area is visible. */
    fun isMostlyOffScreen(bounds: Box, screenBounds: Box): Boolean {
        if (!bounds.isValid()) return true
        val vis = visibleIntersection(bounds, screenBounds) ?: return true
        return vis.area * 100L < bounds.area * 35L
    }

    fun canAttemptZoom(
        attemptsUsed: Int,
        maxAttempts: Int = AgentConstants.TAP_MAX_ZOOM_ATTEMPTS,
        supportsZoom: Boolean = true
    ): Boolean = supportsZoom && attemptsUsed < maxAttempts

    /** Computes two-finger pinch-out start/end coordinates strictly inside [screenBounds]. */
    fun buildPinchZoomOut(
        screenBounds: Box,
        spreadFraction: Float = 0.22f
    ): Pair<Pair<Pt, Pt>, Pair<Pt, Pt>>? {
        if (screenBounds.width < 120 || screenBounds.height < 120) return null
        val cx = screenBounds.centerX
        val cy = screenBounds.centerY
        val halfSpanStart = (min(screenBounds.width, screenBounds.height) * 0.08f).roundToInt().coerceAtLeast(24)
        val halfSpanEnd = (min(screenBounds.width, screenBounds.height) * spreadFraction).roundToInt()
            .coerceAtLeast(halfSpanStart + 40)
            .coerceAtMost(min(screenBounds.width, screenBounds.height) / 3)
        val f1Start = Pt((cx - halfSpanStart).coerceIn(screenBounds.left + 8, screenBounds.right - 9), cy)
        val f1End = Pt((cx - halfSpanEnd).coerceIn(screenBounds.left + 8, screenBounds.right - 9), cy)
        val f2Start = Pt((cx + halfSpanStart).coerceIn(screenBounds.left + 8, screenBounds.right - 9), cy)
        val f2End = Pt((cx + halfSpanEnd).coerceIn(screenBounds.left + 8, screenBounds.right - 9), cy)
        return (f1Start to f1End) to (f2Start to f2End)
    }

    /**
     * Picks a tap point inside the visible portion of [bounds] that is not covered by [obstacles].
     * - When [avoidPoint] is null (attempt 1): prefers exact center of the visible slice.
     * - When [avoidPoint] is non-null (retry): chooses a DIFFERENT uncovered point inside the same bounds.
     */
    fun pickTapPoint(
        bounds: Box,
        visibleScreen: Box,
        obstacles: List<Box> = emptyList(),
        avoidPoint: Pt? = null,
        retryOffsetFraction: Float = AgentConstants.TAP_RETRY_OFFSET_FRACTION
    ): Pt? {
        val vis = visibleIntersection(bounds, visibleScreen) ?: return null
        val candidates = buildInteriorCandidates(vis, retryOffsetFraction)
        val uncovered = candidates.filter { pt -> obstacles.none { it.contains(pt.x, pt.y) } }
        val pool = if (uncovered.isNotEmpty()) uncovered else candidates

        if (avoidPoint == null) {
            val center = Pt(vis.centerX, vis.centerY)
            return if (obstacles.none { it.contains(center.x, center.y) }) center
            else pool.minByOrNull { hypot((it.x - center.x).toDouble(), (it.y - center.y).toDouble()) } ?: center
        }

        val different = pool.filter { it.x != avoidPoint.x || it.y != avoidPoint.y }
        if (different.isNotEmpty()) {
            return different.maxByOrNull { hypot((it.x - avoidPoint.x).toDouble(), (it.y - avoidPoint.y).toDouble()) }
        }
        // Fallback for 1px elements where no distinct interior coordinate exists.
        return pool.firstOrNull() ?: Pt(vis.centerX, vis.centerY)
    }

    private fun buildInteriorCandidates(vis: Box, offsetFraction: Float): List<Pt> {
        val pts = LinkedHashSet<Pt>()
        val cx = vis.centerX
        val cy = vis.centerY
        val dx = (vis.width * offsetFraction).roundToInt().coerceAtLeast(if (vis.width >= 3) 1 else 0)
        val dy = (vis.height * offsetFraction).roundToInt().coerceAtLeast(if (vis.height >= 3) 1 else 0)
        val minX = vis.left
        val maxX = (vis.right - 1).coerceAtLeast(vis.left)
        val minY = vis.top
        val maxY = (vis.bottom - 1).coerceAtLeast(vis.top)

        fun addClamped(x: Int, y: Int) {
            pts.add(Pt(x.coerceIn(minX, maxX), y.coerceIn(minY, maxY)))
        }

        addClamped(cx, cy)
        addClamped(cx - dx, cy)
        addClamped(cx + dx, cy)
        addClamped(cx, cy - dy)
        addClamped(cx, cy + dy)
        addClamped(cx - dx, cy - dy)
        addClamped(cx + dx, cy - dy)
        addClamped(cx - dx, cy + dy)
        addClamped(cx + dx, cy + dy)
        return pts.toList()
    }

    /** True for actions/targets that could repeat a side effect if retried. */
    fun isSideEffectTarget(
        label: String,
        desc: String = "",
        viewId: String = "",
        actionType: String = "tap",
        isToggleable: Boolean = false
    ): Boolean {
        if (actionType == "send" || isToggleable) return true
        val combined = "$label $desc $viewId"
        return sideEffectTermsRegex.containsMatchIn(combined)
    }

    /** Strictly allows at most 1 retry, ONLY on UNCHANGED non-side-effect taps. */
    fun decideRetry(
        result: VerifyResult,
        isSideEffect: Boolean,
        retryCount: Int,
        maxRetries: Int = AgentConstants.TAP_MAX_RETRIES
    ): Boolean = result == VerifyResult.UNCHANGED && !isSideEffect && retryCount < maxRetries

    /** True when [node] is a bare WebView container with no meaningful text or content description. */
    fun isGenericWebViewNode(node: NodeInfo): Boolean {
        if (!node.className.contains("WebView", ignoreCase = true)) return false
        return node.label().trim().isEmpty()
    }

    /**
     * Validates that a target still exists, is visible and enabled, matches expected label/role/position,
     * and is not ambiguous in [liveNodes] before tapping or retrying.
     */
    fun validateTargetBeforeTap(
        expected: NodeInfo?,
        liveNodes: List<NodeInfo>,
        actionIndex: Int,
        fallbackCoord: Pt? = null,
        hasWebView: Boolean = false
    ): TargetValidation {
        if (expected == null) {
            if (actionIndex >= 0) {
                return TargetValidation.Rejected("missing_node", "Target #$actionIndex is missing from the screen.")
            }
            if (fallbackCoord != null) {
                val allUnderPoint = liveNodes
                    .filter { it.visible && it.bounds.contains(fallbackCoord.x, fallbackCoord.y) && (it.clickable || it.label().isNotBlank() || it.editable) }
                val underPoint = allUnderPoint.filterNot { isGenericWebViewNode(it) }
                if (underPoint.isEmpty()) {
                    return when {
                        allUnderPoint.isNotEmpty() ->
                            TargetValidation.Rejected(
                                "generic_webview",
                                "Only a generic WebView element was found with no meaningful text, description, or clickable target."
                            )
                        hasWebView ->
                            TargetValidation.Rejected("missing_from_tree", "Target element is missing from the accessibility tree.")
                        else ->
                            TargetValidation.Rejected("missing_target", "No accessible element found at tap point.")
                    }
                }
                val smallestArea = underPoint.minOf { it.bounds.area.coerceAtLeast(1L) }
                val smallest = underPoint.filter { it.bounds.area.coerceAtLeast(1L) == smallestArea }
                if (smallest.size > 1 && smallest.map { it.label() }.distinct().size > 1) {
                    return TargetValidation.Rejected("ambiguous_target", "Multiple overlapping elements match this point.")
                }
                val picked = smallest.first()
                if (!picked.enabled) return TargetValidation.Rejected("disabled", "Target element is disabled.")
                return TargetValidation.Valid(picked)
            }
            return TargetValidation.Rejected("missing_target", "No target specified.")
        }

        if (isGenericWebViewNode(expected)) {
            return TargetValidation.Rejected(
                "generic_webview",
                "Refused to tap a generic WebView element with no meaningful text, description, or clickable target."
            )
        }
        if (!expected.visible) return TargetValidation.Rejected("not_visible", "Target element is not visible.")
        if (!expected.enabled) return TargetValidation.Rejected("disabled", "Target element is disabled.")

        // Re-locate in liveNodes by identity, label, role, and proximity.
        val expLabel = expected.label().trim()
        val matches = liveNodes.filter { candidate ->
            if (!candidate.visible) return@filter false
            val sameViewId = expected.viewId.isNotBlank() && candidate.viewId == expected.viewId
            val sameLabel = expLabel.isNotEmpty() && candidate.label().trim().equals(expLabel, ignoreCase = true)
            val sameRole = expected.className.isBlank() || candidate.className == expected.className
            val nearEnough = if (expected.bounds.isValid() && candidate.bounds.isValid()) {
                abs(candidate.bounds.centerX - expected.bounds.centerX) <= 120 &&
                    abs(candidate.bounds.centerY - expected.bounds.centerY) <= 120
            } else true

            when {
                sameViewId && sameLabel && sameRole && nearEnough -> true
                sameLabel && sameRole && nearEnough -> true
                expLabel.isEmpty() && expected.index >= 0 && candidate.index == expected.index && sameRole -> true
                else -> false
            }
        }

        if (matches.isEmpty()) {
            // Check whether the node disappeared vs its label/role changed.
            val sameIndex = if (expected.index >= 0) liveNodes.firstOrNull { it.index == expected.index } else null
            if (sameIndex != null) {
                if (!sameIndex.label().trim().equals(expLabel, ignoreCase = true)) {
                    return TargetValidation.Rejected("label_mismatch", "Element label changed before tap.")
                }
                if (expected.className.isNotBlank() && sameIndex.className != expected.className) {
                    return TargetValidation.Rejected("role_mismatch", "Element role changed before tap.")
                }
                if (expected.bounds.isValid() && sameIndex.bounds.isValid()) {
                    return TargetValidation.Rejected("position_shifted", "Element moved significantly before tap.")
                }
            }
            return TargetValidation.Rejected("missing_node", "Target element is no longer on screen.")
        }

        // If multiple matches exist, pick only if one is uniquely closest to expected bounds.
        val chosen = if (matches.size == 1) {
            matches[0]
        } else {
            val ranked = matches.sortedBy {
                hypot(
                    (it.bounds.centerX - expected.bounds.centerX).toDouble(),
                    (it.bounds.centerY - expected.bounds.centerY).toDouble()
                )
            }
            val d0 = hypot(
                (ranked[0].bounds.centerX - expected.bounds.centerX).toDouble(),
                (ranked[0].bounds.centerY - expected.bounds.centerY).toDouble()
            )
            val d1 = hypot(
                (ranked[1].bounds.centerX - expected.bounds.centerX).toDouble(),
                (ranked[1].bounds.centerY - expected.bounds.centerY).toDouble()
            )
            if (abs(d0 - d1) <= 12.0 && ranked[0].bounds != ranked[1].bounds) {
                return TargetValidation.Rejected("ambiguous_target", "Multiple matching elements found; refusing blind tap.")
            }
            ranked[0]
        }

        if (isGenericWebViewNode(chosen)) {
            return TargetValidation.Rejected(
                "generic_webview",
                "Only a generic WebView element was found with no meaningful text, description, or clickable target."
            )
        }
        if (!chosen.visible) return TargetValidation.Rejected("not_visible", "Target element is not visible.")
        if (!chosen.enabled) return TargetValidation.Rejected("disabled", "Target element is disabled.")
        return TargetValidation.Valid(chosen)
    }

    /** Aborts remaining batch actions after any failed, blocked, unverified, or loading-timeout tap. */
    fun shouldAbortBatchAfterTap(result: String, verifyResult: VerifyResult?): Boolean {
        if (verifyResult != null && verifyResult != VerifyResult.CHANGED) return true
        return result.startsWith("tap_failed") ||
            result.startsWith("tap_unchanged") ||
            result.startsWith("tap_unverified") ||
            result.startsWith("tap_loading_timeout") ||
            result.startsWith("tap_blocked") ||
            result.startsWith("target_not_found") ||
            result.startsWith("target_unverified") ||
            result.startsWith("safety_blocked")
    }

    /** Redacts URLs, emails, and 4+ digit numbers from labels before logging and truncates safely. */
    fun redactLabelForLog(raw: String, maxChars: Int = AgentConstants.TAP_LOG_LABEL_MAX_CHARS): String {
        if (raw.isBlank()) return ""
        val redacted = UrlHelper.redactUrlsInText(raw)
            .replace(emailRegex, "[email]")
            .replace(longDigitsRegex, "***")
            .replace(Regex("""\s+"""), " ")
            .trim()
        return redacted.take(maxChars)
    }

    /** Unique key to block an element on the current screen for the remainder of the task after failed retry. */
    fun elementBlockKey(windowId: Int, pkg: String, node: NodeInfo): String =
        "$windowId|$pkg|${node.className}|${node.viewId}|${redactLabelForLog(node.label(), 32)}|${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}"
}
