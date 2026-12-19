package com.prnv.agent.core

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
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
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.roundToInt

class PrnvWindows : AccessibilityService() {
    companion object {
        var instance: PrnvWindows? = null
            private set
    }

    override fun onServiceConnected() {
        instance = this
        // Restore widget state if Android killed the previous process before a session ended.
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

    // The non-interactive pill outlives the foreground session.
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

    // Some editors offer an Android input connection without exposing a view tree.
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
        data class Ok(val base64Jpeg: String, val width: Int, val height: Int) : ScreenshotOutcome()
        data class Error(val message: String) : ScreenshotOutcome()
    }

    /** Captures the current screen via AccessibilityService.takeScreenshot, max 720px wide, JPEG quality 70. */
    suspend fun captureScreenshotBase64(maxWidth: Int = 720, quality: Int = 70): ScreenshotOutcome =
        suspendCancellableCoroutine { cont ->
            if (!isScreenUnlocked()) {
                cont.resume(ScreenshotOutcome.Error("Screen is locked. Unlock your phone and try again."))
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
                                            val scaled = if (sw.width > maxWidth) {
                                                val scale = maxWidth.toFloat() / sw.width
                                                val newH = (sw.height * scale).roundToInt().coerceAtLeast(1)
                                                Bitmap.createScaledBitmap(sw, maxWidth, newH, true)
                                            } else sw
                                            try {
                                                val out = ByteArrayOutputStream()
                                                if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                                                    ScreenshotOutcome.Error("Could not JPEG-encode screenshot.")
                                                } else {
                                                    val encoded = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                                                    ScreenshotOutcome.Ok(encoded, scaled.width, scaled.height)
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
                            if (cont.isActive) cont.resume(outcome)
                        }

                        override fun onFailure(errorCode: Int) {
                            val reason = when (errorCode) {
                                ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "internal screenshot error"
                                ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "missing screenshot permission in Accessibility"
                                ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "screenshot rate limited"
                                ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY -> "invalid display"
                                ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "invalid window"
                                else -> "error code $errorCode"
                            }
                            if (cont.isActive) cont.resume(ScreenshotOutcome.Error("Screenshot failed ($reason)."))
                        }
                    }
                )
            } catch (e: RuntimeException) {
                if (cont.isActive) cont.resume(ScreenshotOutcome.Error("Screenshot failed: ${e.javaClass.simpleName}"))
            }
        }

    data class NodeSnapshot(
        val text: String,
        val desc: String,
        val className: String,
        val bounds: Rect,
        val clickable: Boolean,
        val editable: Boolean,
        val sensitive: Boolean
    ) {
        fun label(): String = text.ifBlank { desc }
    }

    data class TreeSnapshot(
        val currentPackage: String,
        val summaryJson: String,
        val screenTextHint: String,
        val nodes: List<NodeSnapshot>
    ) {
        fun findNodeAt(xPx: Int, yPx: Int): NodeSnapshot? {
            return nodes
                .filter { it.bounds.contains(xPx, yPx) && (it.clickable || it.label().isNotBlank() || it.editable) }
                .minByOrNull { (it.bounds.width().toLong() * it.bounds.height().toLong()).coerceAtLeast(1L) }
        }
    }

    /** Collects up to [maxNodes] visible nodes for Gemini context, redacting sensitive/password values. */
    fun dumpTreeSummary(maxNodes: Int = 120): TreeSnapshot {
        val root = rootInActiveWindow ?: return TreeSnapshot("", "[]", "", emptyList())
        val currentPkg = root.packageName?.toString().orEmpty()
        val array = JSONArray()
        val snapshots = mutableListOf<NodeSnapshot>()
        val textHintBuilder = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        val rect = Rect()

        while (queue.isNotEmpty() && snapshots.size < maxNodes) {
            val node = queue.removeFirst()
            val childCount = node.childCount
            for (i in 0 until childCount) {
                node.getChild(i)?.let(queue::addLast)
            }
            if (!node.isVisibleToUser) continue
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val sensitive = AgentSafety.isSensitiveNode(node)
            val rawText = if (sensitive) "" else node.text?.toString().orEmpty().trim().take(120)
            val rawDesc = node.contentDescription?.toString().orEmpty().trim().take(120)
            val clickable = node.isClickable
            val editable = node.isEditable
            val cls = node.className?.toString().orEmpty().substringAfterLast('.')

            if (rawText.isEmpty() && rawDesc.isEmpty() && !clickable && !editable && !sensitive) continue

            val copyBounds = Rect(rect)
            snapshots.add(
                NodeSnapshot(
                    text = rawText,
                    desc = rawDesc,
                    className = cls,
                    bounds = copyBounds,
                    clickable = clickable,
                    editable = editable,
                    sensitive = sensitive
                )
            )
            if (textHintBuilder.length < 1500) {
                if (rawText.isNotEmpty()) textHintBuilder.append(rawText).append(' ')
                if (rawDesc.isNotEmpty()) textHintBuilder.append(rawDesc).append(' ')
            }

            val obj = JSONObject()
                .put("c", cls)
                .put("b", JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom))
            if (sensitive) {
                obj.put("sensitive", true)
            } else if (rawText.isNotEmpty()) {
                obj.put("t", rawText)
            }
            if (rawDesc.isNotEmpty()) obj.put("d", rawDesc)
            if (clickable) obj.put("click", true)
            if (editable) obj.put("edit", true)
            array.put(obj)
        }

        val summary = JSONObject()
            .put("package", currentPkg)
            .put("nodes", array)
            .toString()

        return TreeSnapshot(
            currentPackage = currentPkg,
            summaryJson = summary,
            screenTextHint = textHintBuilder.toString(),
            nodes = snapshots
        )
    }
}

// Match specific panel contents because System UI also owns confirmation dialogs.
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
