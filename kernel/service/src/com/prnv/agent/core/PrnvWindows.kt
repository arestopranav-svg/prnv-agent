package com.prnv.agent.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.PersistableBundle
import android.os.PowerManager
import android.text.InputType
import android.util.Base64
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import com.prnv.agent.MainActivity
import com.prnv.agent.StartWidget
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt

class PrnvWindows : AccessibilityService() {
    companion object {
        var instance: PrnvWindows? = null
            private set

        private val sendLabelRegex = Regex(
            pattern = """^(send|send\s+message|send\s+sms|send\s+chat|reply|bhej|bhejo|bhejein|bhej\s+do|भेज|भेजो|भेजें)$""",
            option = RegexOption.IGNORE_CASE
        )
        private val sendContainsRegex = Regex(
            pattern = """\b(send\s+message|send\s+sms|bhej\s*do|bhejo)\b""",
            option = RegexOption.IGNORE_CASE
        )
        private val sendIdRegex = Regex(
            pattern = """(^|[:_/\-.])(send|send_btn|btn_send|send_button|send_message|action_send|msg_send|fab_send)($|[:_/\-.])""",
            option = RegexOption.IGNORE_CASE
        )
    }

    override fun onServiceConnected() {
        instance = this
        StartWidget.refresh(this)
        MainActivity.update()
    }

    override fun onUnbind(intent: Intent): Boolean {
        dismissEndAlert()
        binding = null
        instance = null
        PrnvForeground.active?.end()
        MainActivity.update()
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        PrnvForeground.active?.end()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val active = PrnvForeground.active ?: return
        if (event.eventType == AccessibilityEvent.TYPE_TOUCH_INTERACTION_START) active.onUserTouch()
    }

    private var endAlert: View? = null

    internal fun dismissEndAlert() {
        val banner = endAlert ?: return
        endAlert = null
        if (banner.parent != null) getSystemService(WindowManager::class.java)?.removeViewImmediate(banner)
    }

    internal fun keepEndPill(pill: View, durationMs: Long) {
        dismissEndAlert()
        endAlert = pill
        pill.postDelayed({ if (endAlert === pill) dismissEndAlert() }, durationMs)
    }

    class Binding(val window: Int, val app: String) {
        fun matches(id: Int, pkg: String?, type: Int) =
            window == id && app.isNotBlank() && app == pkg &&
                type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT && !PrnvEditor.sensitive(type)
    }

    private var binding: Binding? = null

    internal fun clearBinding() {
        binding = null
    }

    override fun onCreateInputMethod() = object : InputMethod(this) {
        override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
            super.onStartInput(attribute, restarting)
            if (PrnvForeground.active == null) return
            val window = windows.firstOrNull { it.isFocused }
            binding = if (window != null && window.isActive && attribute.packageName != null)
                Binding(window.id, attribute.packageName) else null
        }

        override fun onFinishInput() {
            super.onFinishInput()
            binding = null
        }
    }

    data class Target(
        val id: Int,
        val app: String,
        val keyboard: Int?,
        val editor: AccessibilityNodeInfo?,
        val input: Binding? = null
    )

    fun isScreenUnlocked(): Boolean {
        val keyguard = getSystemService(KeyguardManager::class.java) ?: return false
        val power = getSystemService(PowerManager::class.java) ?: return false
        return !keyguard.isKeyguardLocked && power.isInteractive
    }

    fun target(): Target? {
        if (instance !== this || !isScreenUnlocked()) return null
        val all = windows
        val focused = all.firstOrNull { it.isFocused } ?: return null
        if (focused.displayId != 0) return null
        if (binding?.window != focused.id) binding = null
        val root = focused.root
        if (focused.type != AccessibilityWindowInfo.TYPE_APPLICATION && root == null) return null
        val input = if (root == null) {
            val bound = binding ?: return null
            val ime = inputMethod ?: return null
            val info = ime.currentInputEditorInfo ?: return null
            if (!focused.isActive || !ime.currentInputStarted || ime.currentInputConnection == null ||
                !bound.matches(focused.id, info.packageName, info.inputType)
            ) return null
            bound
        } else null
        val pkg = root?.packageName?.toString() ?: input?.app ?: return null
        if (pkg == packageName || !navigationAllowed(focused.type, pkg, root)) return null
        val field = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (field != null && AgentSafety.isSensitiveNode(field)) return null
        return Target(
            focused.id,
            pkg,
            all.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }?.id,
            field?.takeIf { it.isEditable },
            input
        )
    }

    sealed class ScreenshotOutcome {
        data class Ok(
            val base64Jpeg: String,
            val width: Int,
            val height: Int,
            val isMostlyBlack: Boolean,
            val sizeBytes: Int = 0
        ) : ScreenshotOutcome()
        data class Error(val message: String) : ScreenshotOutcome()
    }

    /**
     * Captures the screen via AccessibilityService.takeScreenshot, scaled so the longest side
     * is <= maxDim (1024px), JPEG quality 70. Retries locally on INTERVAL_TIME_SHORT throttling.
     */
    suspend fun captureScreenshotBase64(
        maxDim: Int = AgentConstants.SCREENSHOT_MAX_DIM,
        quality: Int = AgentConstants.SCREENSHOT_QUALITY
    ): ScreenshotOutcome {
        var throttleRetries = 0
        while (true) {
            val (outcome, throttled) = takeSingleScreenshot(maxDim, quality)
            if (throttled && throttleRetries < AgentConstants.SCREENSHOT_MAX_LOCAL_RETRIES) {
                throttleRetries++
                delay(AgentConstants.SCREENSHOT_THROTTLE_RETRY_MS)
                continue
            }
            return outcome
        }
    }

    private suspend fun takeSingleScreenshot(
        maxDim: Int,
        quality: Int
    ): Pair<ScreenshotOutcome, Boolean> = suspendCancellableCoroutine { cont ->
        if (com.prnv.agent.core.audit.BridgePrivacyGuard.isBridgeSetupVisible()) {
            cont.resume(ScreenshotOutcome.Error("Screenshots are blocked while the Linux Bridge setup screen is open.") to false)
            return@suspendCancellableCoroutine
        }
        if (!isScreenUnlocked()) {
            cont.resume(ScreenshotOutcome.Error("Screen is locked. Unlock your phone and try again.") to false)
            return@suspendCancellableCoroutine
        }
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        if (!cont.isActive) {
                            screenshot.hardwareBuffer.close()
                            return
                        }
                        val outcome = try {
                            screenshot.hardwareBuffer.use { buffer ->
                                val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                    ?: return@use ScreenshotOutcome.Error("Could not decode screenshot buffer.")
                                try {
                                    val sw = hw.copy(Bitmap.Config.ARGB_8888, false)
                                        ?: return@use ScreenshotOutcome.Error("Could not copy screenshot bitmap.")
                                    try {
                                        val longest = max(sw.width, sw.height)
                                        val scaled = if (longest > maxDim) {
                                            val scale = maxDim.toFloat() / longest
                                            val newW = (sw.width * scale).roundToInt().coerceAtLeast(1)
                                            val newH = (sw.height * scale).roundToInt().coerceAtLeast(1)
                                            Bitmap.createScaledBitmap(sw, newW, newH, true)
                                        } else sw
                                        try {
                                            val mostlyBlack = isBitmapMostlyBlack(scaled)
                                            val out = ByteArrayOutputStream()
                                            if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                                                ScreenshotOutcome.Error("Could not JPEG-encode screenshot.")
                                            } else {
                                                val jpegBytes = out.toByteArray()
                                                val encoded = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
                                                ScreenshotOutcome.Ok(encoded, scaled.width, scaled.height, mostlyBlack, jpegBytes.size)
                                            }
                                        } finally {
                                            if (scaled !== sw) scaled.recycle()
                                        }
                                    } finally {
                                        sw.recycle()
                                    }
                                } finally {
                                    hw.recycle()
                                }
                            }
                        } catch (e: RuntimeException) {
                            ScreenshotOutcome.Error("Screenshot processing failed: ${e.javaClass.simpleName}")
                        }
                        if (cont.isActive) cont.resume(outcome to false)
                    }

                    override fun onFailure(errorCode: Int) {
                        val throttled = errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT
                        val reason = when (errorCode) {
                            ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "internal screenshot error"
                            ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "missing screenshot permission in Accessibility"
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "screenshot rate limited"
                            ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "invalid display"
                            ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "invalid window"
                            else -> "error code $errorCode"
                        }
                        if (cont.isActive) {
                            cont.resume(ScreenshotOutcome.Error("Screenshot failed ($reason).") to throttled)
                        }
                    }
                }
            )
        } catch (e: RuntimeException) {
            if (cont.isActive) {
                cont.resume(ScreenshotOutcome.Error("Screenshot failed: ${e.javaClass.simpleName}") to false)
            }
        }
    }

    private fun isBitmapMostlyBlack(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        val samples = 10
        var total = 0
        var dark = 0
        for (ix in 1 until samples) {
            for (iy in 1 until samples) {
                val px = bitmap.getPixel((w * ix) / samples, (h * iy) / samples)
                val lum = Color.red(px) + Color.green(px) + Color.blue(px)
                total++
                if (lum <= 12) dark++
            }
        }
        return total > 0 && dark >= (total * 98) / 100
    }

    data class NodeSnapshot(
        val index: Int,
        val text: String,
        val desc: String,
        val viewId: String,
        val className: String,
        val bounds: Rect,
        val clickable: Boolean,
        val editable: Boolean,
        val checked: Boolean,
        val sensitive: Boolean,
        val node: AccessibilityNodeInfo?,
        val enabled: Boolean = true,
        val visible: Boolean = true,
        val selected: Boolean = false,
        val focused: Boolean = false,
        val expanded: Boolean = false,
        val stateDescription: String = "",
        val windowId: Int = -1,
        val scrollable: Boolean = false,
        val isProgress: Boolean = false
    ) {
        val centerX: Int get() = bounds.centerX()
        val centerY: Int get() = bounds.centerY()
        fun label(): String = text.ifBlank { desc }
        internal fun toNodeInfo(): TapPolicy.NodeInfo = TapPolicy.NodeInfo(
            index = index,
            text = text,
            desc = desc,
            viewId = viewId,
            className = className,
            bounds = TapPolicy.Box(bounds.left, bounds.top, bounds.right, bounds.bottom),
            clickable = clickable,
            enabled = enabled,
            visible = visible,
            editable = editable,
            checked = checked,
            selected = selected,
            focused = focused,
            expanded = expanded,
            stateDescription = stateDescription,
            windowId = windowId,
            scrollable = scrollable,
            isProgress = isProgress
        )
    }

    data class TreeSnapshot(
        val currentPackage: String,
        val summaryJson: String,
        val screenTextHint: String,
        val nodes: List<NodeSnapshot>,
        val treeHash: Int,
        val isSparse: Boolean,
        val windowId: Int = -1,
        val urlBarHash: Int = 0,
        val keyboardVisible: Boolean = false,
        val dialogVisible: Boolean = false,
        val hasWebView: Boolean = false,
        val contentBounds: Rect = Rect(),
        val density: Float = 1f
    ) {
        internal fun toVerifySnapshot(): TapPolicy.VerifySnapshot = TapPolicy.VerifySnapshot(
            pkg = currentPackage,
            windowId = windowId,
            urlBarHash = urlBarHash,
            keyboardVisible = keyboardVisible,
            dialogVisible = dialogVisible,
            nodes = nodes.map { it.toNodeInfo() },
            hasWebView = hasWebView,
            isSparse = isSparse
        )
        fun findNodeByIndex(index: Int): NodeSnapshot? = nodes.firstOrNull { it.index == index }

        fun findNodeAt(xPx: Int, yPx: Int): NodeSnapshot? {
            return nodes
                .filter { it.bounds.contains(xPx, yPx) && (it.clickable || it.label().isNotBlank() || it.editable) }
                .minByOrNull { (it.bounds.width().toLong() * it.bounds.height().toLong()).coerceAtLeast(1L) }
        }

        /**
         * Collects readable labels (text + contentDescription) for safety checks on a target node or tap point:
         * the target node itself, non-huge overlapping nodes containing (xPx, yPx), immediate descendants,
         * and up to 4 clickable ancestor nodes (matching clickNode traversal).
         */
        fun collectSafetyLabelsAt(
            target: NodeSnapshot?,
            xPx: Int,
            yPx: Int,
            screenArea: Long
        ): String {
            val parts = LinkedHashSet<String>()
            fun addLabel(value: CharSequence?) {
                val clean = value?.toString()?.trim().orEmpty()
                if (clean.isNotEmpty()) parts.add(clean)
            }
            fun collectSubtreeLabels(raw: AccessibilityNodeInfo?, maxVisits: Int = 12) {
                if (raw == null) return
                val q = ArrayDeque<AccessibilityNodeInfo>()
                q.add(raw)
                var visited = 0
                while (q.isNotEmpty() && visited < maxVisits) {
                    val n = q.removeFirst()
                    visited++
                    addLabel(n.text)
                    addLabel(n.contentDescription)
                    for (i in 0 until n.childCount) {
                        n.getChild(i)?.let(q::addLast)
                    }
                }
            }
            if (target != null) {
                addLabel(target.text)
                addLabel(target.desc)
                target.node?.let { raw ->
                    runCatching {
                        collectSubtreeLabels(raw)
                        var parent = raw.parent
                        var depth = 0
                        while (parent != null && depth < 4) {
                            addLabel(parent.text)
                            addLabel(parent.contentDescription)
                            if (parent.isClickable) collectSubtreeLabels(parent, maxVisits = 8)
                            parent = parent.parent
                            depth++
                        }
                    }
                }
            }
            if (xPx >= 0 && yPx >= 0) {
                val maxContainerArea = if (screenArea > 0L) screenArea / 4L else Long.MAX_VALUE
                for (n in nodes) {
                    if (!n.bounds.contains(xPx, yPx)) continue
                    val area = n.bounds.width().toLong() * n.bounds.height().toLong()
                    if (area <= maxContainerArea || n === target) {
                        addLabel(n.text)
                        addLabel(n.desc)
                    }
                }
            }
            return parts.joinToString(" ")
        }
    }

    private fun activeAppRoot(): AccessibilityNodeInfo? {
        val activeRoot = rootInActiveWindow
        if (activeRoot != null && activeRoot.packageName?.toString() != AgentConstants.OWN_PACKAGE) {
            return activeRoot
        }
        // Fallback: inspect interactive windows excluding our own package/overlay.
        val candidates = windows.filter {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                it.root?.packageName?.toString() != AgentConstants.OWN_PACKAGE
        }
        return candidates.firstOrNull { it.isActive }?.root
            ?: candidates.firstOrNull { it.isFocused }?.root
            ?: candidates.firstOrNull()?.root
    }

    fun currentForegroundPackage(): String = activeAppRoot()?.packageName?.toString().orEmpty()

    /**
     * Collects a compact text accessibility tree (max 150 nodes, 80 chars/text), skipping com.prnv.agent.
     * Password fields emit "[password field]" instead of content.
     */
    fun dumpTreeSummary(
        maxNodes: Int = AgentConstants.MAX_TREE_NODES,
        maxChars: Int = AgentConstants.MAX_NODE_TEXT_CHARS
    ): TreeSnapshot {
        val root = activeAppRoot()
            ?: return TreeSnapshot("", "{\"pkg\":\"\",\"nodes\":[]}", "", emptyList(), 0, isSparse = true)
        val currentPkg = root.packageName?.toString().orEmpty()
        val array = JSONArray()
        val snapshots = mutableListOf<NodeSnapshot>()
        val textHintBuilder = StringBuilder()
        val hashBuilder = StringBuilder(currentPkg).append('|')
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rect = Rect()
        var nextIndex = 0
        var meaningfulCount = 0
        var hasWebView = false

        val rootBounds = Rect()
        root.getBoundsInScreen(rootBounds)
        val rootWindowId = root.windowId
        val rootCls = root.className?.toString().orEmpty()
        var dialogVisible = rootCls.contains("Dialog", ignoreCase = true) ||
            rootCls.contains("Popup", ignoreCase = true) ||
            windows.any { w ->
                w.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    w.id == rootWindowId &&
                    (w.title?.toString()?.contains("dialog", ignoreCase = true) == true)
            }
        var urlBarHash = 0
        val keyboardVisible = isKeyboardVisible()
        val density = resources.displayMetrics.density

        while (queue.isNotEmpty() && snapshots.size < maxNodes) {
            val node = queue.removeFirst()
            if (node.packageName?.toString() == AgentConstants.OWN_PACKAGE) continue
            val childCount = node.childCount
            for (i in 0 until childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
            if (!node.isVisibleToUser) continue
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val cls = node.className?.toString().orEmpty().substringAfterLast('.')
            if (cls.contains("WebView", ignoreCase = true)) hasWebView = true
            if (cls.contains("Dialog", ignoreCase = true) || cls.contains("AlertDialog", ignoreCase = true)) {
                dialogVisible = true
            }

            val isPassword = node.isPassword || PrnvEditor.sensitive(node.inputType)
            val sensitive = isPassword || AgentSafety.isSensitiveNode(node)
            val rawText = if (isPassword) "[password field]"
            else if (sensitive) "[sensitive field]"
            else node.text?.toString().orEmpty().trim().take(maxChars)
            val rawDesc = node.contentDescription?.toString().orEmpty().trim().take(maxChars)
            val viewId = node.viewIdResourceName?.substringAfterLast('/').orEmpty().take(50)
            if (urlBarHash == 0 && !sensitive &&
                (viewId.equals("url_bar", true) || viewId.equals("location_bar", true) ||
                    viewId.contains("url_bar", true)) &&
                !node.text.isNullOrBlank()
            ) {
                // Hash the full URL bar text locally so verification detects navigation without ever logging URLs.
                urlBarHash = node.text.toString().hashCode()
            }
            val clickable = node.isClickable
            val editable = node.isEditable
            val checked = node.isCheckable && node.isChecked
            val enabled = node.isEnabled
            val selected = node.isSelected
            val focused = node.isFocused
            val expanded = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_COLLAPSE }
            val stateDesc = node.stateDescription?.toString().orEmpty().trim().take(40)
            val scrollable = node.isScrollable
            val isProgress = cls.contains("ProgressBar", ignoreCase = true) ||
                cls.contains("Progress", ignoreCase = true) ||
                (node.rangeInfo != null && !cls.contains("SeekBar", ignoreCase = true) && !cls.contains("RatingBar", ignoreCase = true))

            if (rawText.isEmpty() && rawDesc.isEmpty() && !clickable && !editable && !checked && !sensitive && !isProgress) {
                continue
            }

            if (rawText.isNotEmpty() || rawDesc.isNotEmpty() || editable || checked) meaningfulCount++

            val idx = nextIndex++
            val copyBounds = Rect(rect)
            snapshots.add(
                NodeSnapshot(
                    index = idx,
                    text = rawText,
                    desc = rawDesc,
                    viewId = viewId,
                    className = cls,
                    bounds = copyBounds,
                    clickable = clickable,
                    editable = editable,
                    checked = checked,
                    sensitive = sensitive,
                    node = node,
                    enabled = enabled,
                    visible = true,
                    selected = selected,
                    focused = focused,
                    expanded = expanded,
                    stateDescription = stateDesc,
                    windowId = node.windowId,
                    scrollable = scrollable,
                    isProgress = isProgress
                )
            )
            if (textHintBuilder.length < 1500 && !sensitive) {
                if (rawText.isNotEmpty()) textHintBuilder.append(rawText).append(' ')
                if (rawDesc.isNotEmpty()) textHintBuilder.append(rawDesc).append(' ')
            }
            hashBuilder
                .append(cls).append(':')
                .append(rawText).append(':')
                .append(rawDesc).append(':')
                .append(viewId).append(':')
                .append(if (clickable) 1 else 0)
                .append(if (editable) 1 else 0)
                .append(if (checked) 1 else 0)
                .append(copyBounds.centerX()).append(',').append(copyBounds.centerY())
                .append(';')

            val obj = JSONObject()
                .put("i", idx)
                .put("c", cls)
                .put("cx", copyBounds.centerX())
                .put("cy", copyBounds.centerY())
            if (rawText.isNotEmpty()) obj.put("t", rawText)
            if (rawDesc.isNotEmpty()) obj.put("d", rawDesc)
            if (viewId.isNotEmpty()) obj.put("id", viewId)
            if (clickable) obj.put("click", true)
            if (editable) obj.put("edit", true)
            if (checked) obj.put("chk", true)
            array.put(obj)
        }

        val summary = JSONObject()
            .put("pkg", currentPkg)
            .put("nodes", array)
            .toString()

        val isSparse = snapshots.size < AgentConstants.SPARSE_TREE_NODE_THRESHOLD ||
            meaningfulCount < 2 ||
            (hasWebView && meaningfulCount < 6)

        return TreeSnapshot(
            currentPackage = currentPkg,
            summaryJson = summary,
            screenTextHint = textHintBuilder.toString(),
            nodes = snapshots,
            treeHash = hashBuilder.toString().hashCode(),
            isSparse = isSparse,
            windowId = rootWindowId,
            urlBarHash = urlBarHash,
            keyboardVisible = keyboardVisible,
            dialogVisible = dialogVisible,
            hasWebView = hasWebView,
            contentBounds = rootBounds,
            density = density
        )
    }

    /** Returns true when the refreshed node or an immediate clickable ancestor advertises ACTION_CLICK. */
    fun supportsActionClick(snapshot: NodeSnapshot): Boolean {
        val raw = snapshot.node ?: return false
        if (!runCatching { raw.refresh() }.getOrDefault(false)) return false
        if (!raw.isVisibleToUser || !raw.isEnabled) return false
        var current: AccessibilityNodeInfo? = raw
        var depth = 0
        while (current != null && depth <= 4) {
            if (current.isClickable && current.isEnabled && current.isVisibleToUser) return true
            if (current.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK } && current.isEnabled) return true
            current = current.parent
            depth++
        }
        return false
    }

    /** Attempts to bring an off-screen or clipped node into view via ACTION_SHOW_ON_SCREEN or ancestor scroll. */
    fun scrollNodeIntoView(snapshot: NodeSnapshot): Boolean {
        val raw = snapshot.node ?: return false
        if (!runCatching { raw.refresh() }.getOrDefault(false)) return false
        if (raw.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SHOW_ON_SCREEN.id)) {
            return true
        }
        var current: AccessibilityNodeInfo? = raw.parent
        var depth = 0
        while (current != null && depth <= 6) {
            if (current.isScrollable) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true
                if (current.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)) return true
            }
            current = current.parent
            depth++
        }
        return false
    }

    /** Clicks the given node or walks up to a clickable parent using ACTION_CLICK. */
    fun clickNode(snapshot: NodeSnapshot, onBlocked: (String) -> Unit = {}): Boolean {
        val raw = snapshot.node ?: return false
        if (!runCatching { raw.refresh() }.getOrDefault(false)) return false
        if (!raw.isVisibleToUser || !raw.isEnabled) return false
        val selfLabel = listOfNotNull(raw.text?.toString(), raw.contentDescription?.toString()).joinToString(" ")
        if (AgentSafety.isHardBlockedLabel(selfLabel)) {
            onBlocked(selfLabel.take(80))
            return false
        }
        var current: AccessibilityNodeInfo? = raw
        var depth = 0
        while (current != null && depth <= 4) {
            if (current.isClickable && current.isEnabled && current.isVisibleToUser) {
                val parentLabel = listOfNotNull(current.text?.toString(), current.contentDescription?.toString()).joinToString(" ")
                if (AgentSafety.isHardBlockedLabel(parentLabel)) {
                    onBlocked(parentLabel.take(80))
                    return false
                }
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            current = current.parent
            depth++
        }
        return raw.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /**
     * One fast check for an app icon or label on the current/home window (never opens app drawer).
     * Returns a clickable NodeSnapshot if found immediately, otherwise null.
     */
    fun findAppIconNode(label: String, targetPackage: String): NodeSnapshot? {
        val normLabel = AppLauncherCache.normalize(label)
        val normPkg = targetPackage.trim().lowercase()
        if (normLabel.isEmpty() && normPkg.isEmpty()) return null

        val candidateRoots = mutableListOf<AccessibilityNodeInfo>()
        activeAppRoot()?.let { candidateRoots.add(it) }
        for (win in windows) {
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = win.root ?: continue
            val pkg = root.packageName?.toString().orEmpty()
            if (pkg == AgentConstants.OWN_PACKAGE) continue
            if (candidateRoots.none { it === root }) {
                candidateRoots.add(root)
            }
        }

        val rect = Rect()
        var best: NodeSnapshot? = null
        var bestScore = 0
        for (root in candidateRoots) {
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 160) {
                val node = queue.removeFirst()
                visited++
                if (node.packageName?.toString() == AgentConstants.OWN_PACKAGE) continue
                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let(queue::addLast)
                }
                if (!node.isVisibleToUser || !node.isEnabled || node.isEditable) continue
                val text = node.text?.toString().orEmpty().trim()
                val desc = node.contentDescription?.toString().orEmpty().trim()
                if (text.isEmpty() && desc.isEmpty()) continue

                val nText = AppLauncherCache.normalize(text)
                val nDesc = AppLauncherCache.normalize(desc)
                val score = when {
                    normLabel.isNotEmpty() && (nText == normLabel || nDesc == normLabel) -> 100
                    normLabel.isNotEmpty() && (nDesc.startsWith("$normLabel ") || nText.startsWith("$normLabel ")) -> 85
                    normLabel.length >= 3 && (nDesc.contains(normLabel) || nText.contains(normLabel)) -> 70
                    else -> 0
                }
                if (score <= bestScore) continue
                // Ensure the node or an immediate parent is clickable like a launcher icon.
                val hasClickableTarget = node.isClickable ||
                    node.parent?.isClickable == true ||
                    node.parent?.parent?.isClickable == true
                if (!hasClickableTarget) continue

                node.getBoundsInScreen(rect)
                if (rect.width() <= 0 || rect.height() <= 0) continue

                bestScore = score
                best = NodeSnapshot(
                    index = -1,
                    text = text,
                    desc = desc,
                    viewId = node.viewIdResourceName.orEmpty(),
                    className = node.className?.toString().orEmpty().substringAfterLast('.'),
                    bounds = Rect(rect),
                    clickable = node.isClickable,
                    editable = false,
                    checked = node.isChecked,
                    sensitive = false,
                    node = node
                )
                if (bestScore >= 100) return best
            }
        }
        return best
    }

    /** Finds and clicks the Send button in the current non-agent window via ACTION_CLICK. */
    fun clickSendButton(onBlocked: (String) -> Unit = {}): Boolean {
        val root = activeAppRoot() ?: return false
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        var visited = 0

        while (queue.isNotEmpty() && visited < 220) {
            val node = queue.removeFirst()
            visited++
            if (node.packageName?.toString() == AgentConstants.OWN_PACKAGE) continue
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
            if (!node.isVisibleToUser || !node.isEnabled) continue
            val text = node.text?.toString().orEmpty().trim()
            val desc = node.contentDescription?.toString().orEmpty().trim()
            val viewId = node.viewIdResourceName.orEmpty()

            val score = when {
                sendLabelRegex.matches(text) || sendLabelRegex.matches(desc) -> 100
                sendIdRegex.containsMatchIn(viewId) && (node.isClickable || node.parent?.isClickable == true) -> 90
                sendContainsRegex.containsMatchIn(text) || sendContainsRegex.containsMatchIn(desc) -> 80
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                best = node
            }
        }

        val target = best ?: return false
        val targetLabel = listOfNotNull(target.text?.toString(), target.contentDescription?.toString()).joinToString(" ")
        if (AgentSafety.isHardBlockedLabel(targetLabel)) {
            onBlocked(targetLabel.take(80))
            return false
        }
        var current: AccessibilityNodeInfo? = target
        var depth = 0
        while (current != null && depth <= 4) {
            if (current.isClickable && current.isEnabled) {
                val parentLabel = listOfNotNull(current.text?.toString(), current.contentDescription?.toString()).joinToString(" ")
                if (AgentSafety.isHardBlockedLabel(parentLabel)) {
                    onBlocked(parentLabel.take(80))
                    return false
                }
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            current = current.parent
            depth++
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    /** Returns the visible text inside the focused editable input field, or null if none / password. */
    fun readFocusedInputText(): String? {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        if (!runCatching { node.refresh() }.getOrDefault(false)) return null
        if (!node.isEditable || node.isPassword || PrnvEditor.sensitive(node.inputType)) return null
        return if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
    }

    /** Attempts to submit the focused input via IME enter / send action. */
    fun triggerImeEnter(): Boolean {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node != null && runCatching { node.refresh() }.getOrDefault(false) && node.isEditable) {
            if (node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                return true
            }
        }
        val ime = inputMethod ?: return false
        val connection = (if (ime.currentInputStarted) ime.currentInputConnection else null) ?: return false
        connection.performEditorAction(EditorInfo.IME_ACTION_SEND)
        return true
    }

    /** Marks clipboard clip as sensitive on API 33+ so Android suppresses the floating preview. */
    fun setSensitiveClipboard(text: String) {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        val clip = ClipData.newPlainText("prnv_term", text)
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        runCatching { cm.setPrimaryClip(clip) }
    }

    fun clearClipboard() {
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        runCatching { cm.clearPrimaryClip() }
    }

    /** Attempts ACTION_PASTE only if the focused or terminal node explicitly advertises it. */
    fun tryActionPasteOnTerminal(): Boolean {
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let(candidates::add)
        activeAppRoot()?.let { root ->
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 80) {
                val n = queue.removeFirst()
                visited++
                if (n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }) {
                    candidates.add(n)
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let(queue::addLast)
            }
        }
        for (node in candidates) {
            if (!runCatching { node.refresh() }.getOrDefault(false)) continue
            val supportsPaste = node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_PASTE }
            if (supportsPaste && node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                return true
            }
        }
        return false
    }

    /** Searches ALL interactive windows (popups live in separate windows) for a "Paste" button. */
    fun findPasteNodeAcrossAllWindows(): NodeSnapshot? {
        val rect = Rect()
        val pasteRegex = Regex("""^(paste|paste\s+text|paste\s+here)$""", RegexOption.IGNORE_CASE)
        for (win in windows) {
            val root = win.root ?: continue
            if (root.packageName?.toString() == AgentConstants.OWN_PACKAGE) continue
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 120) {
                val node = queue.removeFirst()
                visited++
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
                if (!node.isVisibleToUser || !node.isEnabled) continue
                val t = node.text?.toString().orEmpty().trim()
                val d = node.contentDescription?.toString().orEmpty().trim()
                if (pasteRegex.matches(t) || pasteRegex.matches(d)) {
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0) {
                        return NodeSnapshot(
                            index = -1,
                            text = t,
                            desc = d,
                            viewId = node.viewIdResourceName.orEmpty(),
                            className = node.className?.toString().orEmpty().substringAfterLast('.'),
                            bounds = Rect(rect),
                            clickable = node.isClickable,
                            editable = false,
                            checked = false,
                            sensitive = false,
                            node = node
                        )
                    }
                }
            }
        }
        return null
    }

    /** Searches the IME window for an Enter / Return / Go / Done key node. */
    fun findKeyboardEnterNode(): NodeSnapshot? {
        val rect = Rect()
        val enterRegex = Regex("""^(enter|return|go|done|newline|line\s*break)$""", RegexOption.IGNORE_CASE)
        for (win in windows) {
            if (win.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue
            val root = win.root ?: continue
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            var visited = 0
            while (queue.isNotEmpty() && visited < 140) {
                val node = queue.removeFirst()
                visited++
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::addLast)
                if (!node.isVisibleToUser || !node.isEnabled) continue
                val t = node.text?.toString().orEmpty().trim()
                val d = node.contentDescription?.toString().orEmpty().trim()
                if (enterRegex.matches(t) || enterRegex.matches(d)) {
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 0 && rect.height() > 0) {
                        return NodeSnapshot(
                            index = -1,
                            text = t,
                            desc = d,
                            viewId = node.viewIdResourceName.orEmpty(),
                            className = node.className?.toString().orEmpty().substringAfterLast('.'),
                            bounds = Rect(rect),
                            clickable = node.isClickable,
                            editable = false,
                            checked = false,
                            sensitive = false,
                            node = node
                        )
                    }
                }
            }
        }
        return null
    }

    fun isKeyboardVisible(): Boolean =
        windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root != null }

    fun getTerminalAreaCenter(fallbackScreen: Rect): Pair<Int, Int> {
        val root = activeAppRoot()
        if (root != null) {
            val rect = Rect()
            root.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                return rect.centerX() to (rect.top + (rect.height() * 0.35f).roundToInt())
            }
        }
        return fallbackScreen.centerX() to (fallbackScreen.top + (fallbackScreen.height() * 0.35f).roundToInt())
    }
}

private val systemPanelIds = listOf(
    "notification_stack_scroller", "qs_panel", "quick_settings_panel",
    "volume_panel_expand_view_contents"
)

private fun AccessibilityNodeInfo.isNavigationPanel(): Boolean {
    if (systemPanelIds.any { findAccessibilityNodeInfosByViewId("com.android.systemui:id/$it").isNotEmpty() })
        return true

    val pending = ArrayDeque<AccessibilityNodeInfo>()
    pending.add(this)
    var remaining = 24
    while (pending.isNotEmpty()) {
        val node = pending.removeFirst()
        if (node.viewIdResourceName == "com.android.systemui:id/VolumePanel") return true
        for (i in 0 until minOf(node.childCount, remaining)) {
            remaining--
            node.getChild(i)?.let(pending::addLast)
        }
    }
    return false
}

internal fun navigationAllowed(type: Int, pkg: String, root: AccessibilityNodeInfo?): Boolean {
    if (type != AccessibilityWindowInfo.TYPE_APPLICATION && type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
    return when (pkg) {
        "com.android.systemui" -> root?.isNavigationPanel() == true
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller" -> false
        else -> type == AccessibilityWindowInfo.TYPE_APPLICATION
    }
}
