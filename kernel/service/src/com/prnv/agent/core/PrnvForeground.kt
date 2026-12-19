package com.prnv.agent.core

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.prnv.agent.AgentConfig
import com.prnv.agent.MainActivity
import com.prnv.agent.R
import com.prnv.agent.StartWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Runs the Phase 3 agent loop through GeminiGate with edge controls, batching, send verify, and safety confirmations. */
class PrnvForeground : Service() {
    companion object {
        const val ACTION_STOP = "com.prnv.agent.STOP"
        const val EXTRA_COMMAND = "command"
        private const val CHANNEL_ID = "agent_session"
        private const val NOTIFICATION_ID = 1

        private val readTaskRegex = Regex(
            pattern = """\b(find|read|check|show|tell|what|who|how\s+many|list|report|batao|btao|dikhao|dekh|padh|score|result|price|latest|top|name|caption|status)\b""",
            option = RegexOption.IGNORE_CASE
        )

        private val current = MutableStateFlow<PrnvForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }

    private val main = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gate = GeminiGate()
    private var loopJob: Job? = null
    private lateinit var ax: PrnvWindows
    private lateinit var screen: Rect
    private lateinit var config: AgentConfig
    private lateinit var appCache: AppLauncherCache
    private var controls: PrnvOverlays? = null
    private var edgeControls: AgentEdgeControls? = null
    private var gesture: PrnvGesture? = null
    private var ending = false
    private var receiverRegistered = false
    private var lastTypedText = ""

    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            end(getString(R.string.error_screen_locked), showToast = true)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            end(getString(R.string.status_stopped))
            stopSelf()
            return START_NOT_STICKY
        }
        if (active != null) return START_NOT_STICKY

        val access = PrnvWindows.instance
        if (access == null) {
            failEarly(getString(R.string.error_access_off))
            return START_NOT_STICKY
        }
        config = AgentConfig(this)
        val command = intent?.getStringExtra(EXTRA_COMMAND)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: config.lastCommand.trim()
        val apiKey = config.apiKey
        val model = config.model

        when {
            command.isEmpty() -> { failEarly(getString(R.string.error_no_command)); return START_NOT_STICKY }
            apiKey.isEmpty() -> { failEarly(getString(R.string.error_no_key)); return START_NOT_STICKY }
            model.isEmpty() -> { failEarly(getString(R.string.error_no_model)); return START_NOT_STICKY }
            !hasNetwork() -> { failEarly(getString(R.string.error_no_internet)); return START_NOT_STICKY }
            !access.isScreenUnlocked() -> { failEarly(getString(R.string.error_screen_locked)); return START_NOT_STICKY }
        }

        ax = access
        ax.dismissEndAlert()
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.status_starting)), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        current.value = this
        ending = false
        lastTypedText = ""
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        receiverRegistered = true

        try {
            screen = Rect(ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds)
            controls = PrnvOverlays(ax, AgentConstants.ANNOUNCEMENT_MS).also {
                it.connected(voice = false)
                it.targetChanged(true)
            }
            edgeControls = AgentEdgeControls(
                ax = ax,
                initialEdgeSide = config.overlayEdgeSide,
                initialYFraction = config.overlayYFraction,
                onStopRequested = { end(getString(R.string.status_stopped)) },
                onPositionSaved = { side, yFrac ->
                    config.overlayEdgeSide = side
                    config.overlayYFraction = yFrac
                }
            )
            gesture = PrnvGesture(ax, screen)
            appCache = AppLauncherCache(packageManager).also { it.warmUp() }
            MainActivity.update(getString(R.string.status_starting))
            StartWidget.refresh(this)
        } catch (e: RuntimeException) {
            Log.w(AgentConstants.LOG_TAG, "Overlay init error: ${e.javaClass.simpleName}")
            end("Could not start overlay: ${e.javaClass.simpleName}", showToast = true)
            return START_NOT_STICKY
        }

        loopJob = serviceScope.launch {
            runLoop(command, apiKey, model)
        }
        return START_NOT_STICKY
    }

    private fun failEarly(message: String) {
        MainActivity.update(message)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        stopSelf()
    }

    private fun hasNetwork(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_agent),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun buildNotification(statusText: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, javaClass).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active))
            .setContentText(statusText.take(120))
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop_agent), stopIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun updateStatus(text: String, dotColor: Int = 0xff459dff.toInt()) {
        MainActivity.update(text)
        edgeControls?.setStatus(text, dotColor)
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    fun onUserTouch() {
        // User retains control; Stop remains available via edge bubble and notification.
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized && ::ax.isInitialized) {
            screen.set(ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds)
        }
    }

    private suspend fun <T> withOverlaysHidden(block: suspend () -> T): T {
        controls?.setHiddenForCapture(true)
        edgeControls?.setHiddenForCapture(true)
        return try {
            delay(AgentConstants.OVERLAY_HIDE_SETTLE_MS)
            block()
        } finally {
            controls?.setHiddenForCapture(false)
            edgeControls?.setHiddenForCapture(false)
        }
    }

    private suspend fun runLoop(command: String, apiKey: String, model: String) {
        val history = mutableListOf<String>()
        val plainSteps = mutableListOf<String>()
        val findings = mutableListOf<String>()
        val problems = mutableListOf<String>()
        var lastTreeHash: Int? = null
        var modelRequestedScreenshot = false
        var lastTree = PrnvWindows.TreeSnapshot("", "{\"pkg\":\"\",\"nodes\":[]}", "", emptyList(), 0, isSparse = true)
        var lastScreenshot: String? = null

        try {
            // Local fast path: pure "wait Xs" or "open <app>" commands skip Gemini entirely.
            when (val fast = AppLauncherCache.parseFastCommand(command)) {
                is AppLauncherCache.FastCommand.Wait -> {
                    val sec = fast.seconds
                    Log.i(AgentConstants.LOG_TAG, "fast_path=wait sec=$sec")
                    GeminiGate.countdownDelay(sec * 1_000L) { secLeft ->
                        updateStatus("Waiting ${secLeft}s", dotColor = 0xffffb74d.toInt())
                    }
                    addPlainStep(plainSteps, "Waited ${sec}s")
                    finishWithReport(
                        buildLocalReport("Waited ${sec} seconds.", findings, plainSteps, problems),
                        "Waited ${sec}s"
                    )
                    return
                }
                is AppLauncherCache.FastCommand.OpenApp -> {
                    Log.i(AgentConstants.LOG_TAG, "fast_path=open_app")
                    if (ax.rootInActiveWindow?.packageName?.toString() == AgentConstants.OWN_PACKAGE) {
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                        waitForPackageLeave(AgentConstants.OWN_PACKAGE, AgentConstants.TAP_TREE_POLL_MAX_MS)
                    }
                    val g = gesture ?: PrnvGesture(ax, screen)
                    val openResult = openApp(fast.target, g)
                    val entry = appCache.resolve(fast.target)
                    val appName = entry?.label ?: fast.target
                    if (openResult.startsWith("ok")) {
                        addPlainStep(plainSteps, "Opened $appName")
                        addFinding(findings, "$appName is now open.")
                        finishWithReport(
                            buildLocalReport("Opened $appName.", findings, plainSteps, problems),
                            "Opened $appName"
                        )
                    } else {
                        val err = "Could not open $appName ($openResult)."
                        addProblem(problems, err)
                        finishWithReport(
                            buildLocalReport(err, findings, plainSteps, problems),
                            "Could not open $appName"
                        )
                    }
                    return
                }
                null -> Unit
            }

            // Leave PRNV Agent so we never capture our own API key field or tap Stop.
            if (ax.rootInActiveWindow?.packageName?.toString() == AgentConstants.OWN_PACKAGE) {
                updateStatus("Going to Home screen…")
                ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                waitForPackageLeave(AgentConstants.OWN_PACKAGE, AgentConstants.TAP_TREE_POLL_MAX_MS)
                delay(AgentConstants.START_SETTLE_MS)
            }

            for (step in 1..AgentConstants.MAX_STEPS) {
                if (!serviceScope.isActive || active !== this) return
                screen.set(ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds)

                val tree = ax.dumpTreeSummary()
                lastTree = tree
                val treeUnchanged = lastTreeHash != null && tree.treeHash == lastTreeHash
                val needShot = tree.isSparse || modelRequestedScreenshot || treeUnchanged
                modelRequestedScreenshot = false

                var screenshotBase64: String? = null
                if (needShot) {
                    updateStatus("Step $step/${AgentConstants.MAX_STEPS}: capturing screen…")
                    val shot = withOverlaysHidden {
                        ax.captureScreenshotBase64(
                            maxDim = AgentConstants.SCREENSHOT_MAX_DIM,
                            quality = AgentConstants.SCREENSHOT_QUALITY
                        )
                    }
                    when (shot) {
                        is PrnvWindows.ScreenshotOutcome.Ok -> {
                            screenshotBase64 = shot.base64Jpeg
                            lastScreenshot = shot.base64Jpeg
                            if (shot.isMostlyBlack) {
                                addProblem(problems, "Android blocked screenshot (secure/black window).")
                                addFinding(findings, "Current screen produced a black/secure screenshot.")
                            }
                        }
                        is PrnvWindows.ScreenshotOutcome.Error -> {
                            addProblem(problems, shot.message)
                            Log.i(AgentConstants.LOG_TAG, "step=$step screenshot error")
                            // Continue with tree if tree is usable; otherwise stop honestly.
                            if (tree.isSparse) {
                                val report = buildLocalReport(
                                    result = "Could not observe screen.",
                                    findings = findings,
                                    plainSteps = plainSteps,
                                    problems = problems
                                )
                                finishWithReport(report, "Screenshot failed")
                                return
                            }
                        }
                    }
                }

                lastTreeHash = tree.treeHash
                val modeTag = if (screenshotBase64 != null) "tree+image" else "tree"
                Log.i(AgentConstants.LOG_TAG, "step=$step call mode=$modeTag nodes=${tree.nodes.size}")
                updateStatus("Step $step/${AgentConstants.MAX_STEPS}: thinking ($modeTag)…")

                val outcome = gate.callTurn(
                    apiKey = apiKey,
                    model = model,
                    command = command,
                    screenshotBase64 = screenshotBase64,
                    treeSummary = tree.summaryJson,
                    previousActions = history.takeLast(AgentConstants.MAX_HISTORY_ITEMS),
                    findings = findings,
                    step = step,
                    maxSteps = AgentConstants.MAX_STEPS
                ) { waitStatus ->
                    updateStatus(waitStatus, dotColor = 0xffffb74d.toInt())
                }

                if (!serviceScope.isActive || active !== this) return

                when (outcome) {
                    is GeminiClient.Outcome.Error -> {
                        val errMsg = when (outcome.kind) {
                            GeminiClient.ErrorKind.QUOTA_DAILY -> getString(R.string.error_daily_quota)
                            GeminiClient.ErrorKind.MODEL_NOT_FOUND -> getString(R.string.error_model_unavailable)
                            GeminiClient.ErrorKind.NO_KEY -> getString(R.string.error_no_key)
                            GeminiClient.ErrorKind.WRONG_KEY -> "${getString(R.string.error_wrong_key)} (${outcome.message})"
                            GeminiClient.ErrorKind.NO_INTERNET -> "${getString(R.string.error_no_internet)} (${outcome.message})"
                            else -> outcome.message
                        }
                        addProblem(problems, errMsg)
                        val report = buildLocalReport(
                            result = errMsg,
                            findings = findings,
                            plainSteps = plainSteps,
                            problems = problems
                        )
                        finishWithReport(report, errMsg)
                        return
                    }
                    is GeminiClient.Outcome.ReportOk -> Unit
                    is GeminiClient.Outcome.Ok -> {
                        val response = outcome.response
                        response.findings.forEach { addFinding(findings, it) }
                        if (response.needsScreenshot) modelRequestedScreenshot = true

                        val actions = response.actions
                        val expectedPkg = tree.currentPackage
                        val shouldHideOnce = actions.any { it.type in setOf("tap", "swipe", "send") }

                        val stopLoop = executeBatch(
                            step = step,
                            command = command,
                            apiKey = apiKey,
                            model = model,
                            actions = actions,
                            topReport = response.report,
                            tree = tree,
                            expectedPkg = expectedPkg,
                            lastScreenshot = lastScreenshot,
                            findings = findings,
                            history = history,
                            plainSteps = plainSteps,
                            problems = problems,
                            hideOnceForBatch = shouldHideOnce
                        )
                        if (stopLoop) return
                    }
                }
            }

            addProblem(problems, getString(R.string.status_max_steps))
            val maxStepsReport = maybeEnhanceReport(
                apiKey = apiKey,
                model = model,
                command = command,
                draft = buildLocalReport(
                    result = getString(R.string.status_max_steps),
                    findings = findings,
                    plainSteps = plainSteps,
                    problems = problems
                ),
                findings = findings,
                plainSteps = plainSteps,
                lastTree = lastTree,
                lastScreenshot = lastScreenshot
            )
            finishWithReport(maxStepsReport, getString(R.string.status_max_steps))
        } catch (_: CancellationException) {
            // Normal Stop requested by user or system.
        } catch (e: RuntimeException) {
            Log.w(AgentConstants.LOG_TAG, "Loop error: ${e.javaClass.simpleName}")
            addProblem(problems, "Agent error: ${e.message ?: e.javaClass.simpleName}")
            val report = buildLocalReport(
                result = "Stopped due to unexpected error.",
                findings = findings,
                plainSteps = plainSteps,
                problems = problems
            )
            finishWithReport(report, "Agent error")
        }
    }

    /** Executes up to 6 actions in one turn safely; returns true when the session has finished. */
    private suspend fun executeBatch(
        step: Int,
        command: String,
        apiKey: String,
        model: String,
        actions: List<GeminiClient.Action>,
        topReport: String,
        tree: PrnvWindows.TreeSnapshot,
        expectedPkg: String,
        lastScreenshot: String?,
        findings: MutableList<String>,
        history: MutableList<String>,
        plainSteps: MutableList<String>,
        problems: MutableList<String>,
        hideOnceForBatch: Boolean
    ): Boolean {
        var overlaysHidden = false
        try {
            if (hideOnceForBatch) {
                controls?.setHiddenForCapture(true)
                edgeControls?.setHiddenForCapture(true)
                overlaysHidden = true
                delay(AgentConstants.OVERLAY_HIDE_SETTLE_MS)
            }

            for ((idx, action) in actions.withIndex()) {
                if (!serviceScope.isActive || active !== this) return true

                if (idx > 0) {
                    val livePkg = ax.currentForegroundPackage()
                    if (expectedPkg.isNotBlank() && livePkg.isNotBlank() && livePkg != expectedPkg) {
                        Log.i(AgentConstants.LOG_TAG, "step=$step batch abort pkg_changed")
                        history.add("batch_aborted(foreground_app_changed)")
                        return false
                    }
                }

                if (action.type == "done") {
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false
                    val draft = topReport.ifBlank { action.reason }
                    val finalReport = maybeEnhanceReport(
                        apiKey = apiKey,
                        model = model,
                        command = command,
                        draft = draft.ifBlank {
                            buildLocalReport("Completed.", findings, plainSteps, problems)
                        },
                        findings = findings,
                        plainSteps = plainSteps,
                        lastTree = tree,
                        lastScreenshot = lastScreenshot
                    )
                    finishWithReport(finalReport, "Task finished")
                    return true
                }

                if (action.type == "wait") {
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false
                    val clampedSec = action.waitSeconds.coerceIn(
                        AgentConstants.WAIT_MIN_SECONDS,
                        AgentConstants.WAIT_MAX_SECONDS
                    )
                    Log.i(AgentConstants.LOG_TAG, "step=$step wait reason=model_wait sec=$clampedSec")
                    GeminiGate.countdownDelay(clampedSec * 1_000L) { secLeft ->
                        updateStatus("Waiting ${secLeft}s", dotColor = 0xffffb74d.toInt())
                    }
                    history.add("${action.summary()} -> ok")
                    addPlainStep(plainSteps, "Waited ${clampedSec}s")
                    return false // Re-observe screen after waiting.
                }

                val targetNode = resolveTargetNode(action, tree)
                val targetText = targetNode?.text
                val targetDesc = targetNode?.desc
                val confirm = AgentSafety.classifyAction(
                    action = action,
                    currentPackage = tree.currentPackage,
                    targetNodeText = targetText,
                    targetNodeDesc = targetDesc
                )
                if (confirm != null) {
                    // Always restore overlays while waiting for confirmation so Yes/No/Stop work.
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false

                    if (confirm.title.contains("blocked", ignoreCase = true)) {
                        addProblem(problems, confirm.body)
                        history.add("${action.summary()} -> sensitive_blocked")
                        finishWithReport(
                            buildLocalReport(confirm.body, findings, plainSteps, problems),
                            confirm.body
                        )
                        return true
                    }

                    val approved = edgeControls?.requestConfirmation(
                        title = confirm.title,
                        body = confirm.body,
                        onCountdownUpdate = { countdown ->
                            getSystemService(NotificationManager::class.java)
                                ?.notify(NOTIFICATION_ID, buildNotification("${confirm.title} ($countdown)"))
                        }
                    ) ?: false

                    if (!approved) {
                        val declinedMsg = "User declined or timed out: ${confirm.title}"
                        history.add("${action.summary()} -> declined")
                        addPlainStep(plainSteps, "Cancelled: ${confirm.title}")
                        addProblem(problems, declinedMsg)
                        finishWithReport(
                            buildLocalReport(declinedMsg, findings, plainSteps, problems),
                            "Action cancelled"
                        )
                        return true
                    }
                    // Hide again if executing a gesture/send right after confirmation.
                    if (action.type in setOf("tap", "swipe", "send")) {
                        controls?.setHiddenForCapture(true)
                        edgeControls?.setHiddenForCapture(true)
                        overlaysHidden = true
                        delay(AgentConstants.OVERLAY_HIDE_SETTLE_MS)
                    }
                }

                val liveLabel = describeAction(action, targetNode)
                updateStatus(liveLabel)
                Log.i(AgentConstants.LOG_TAG, "step=$step action=${action.type} batch=${idx + 1}/${actions.size}")
                val result = executeSingleAction(action, targetNode, problems)
                history.add("${action.summary()} -> $result")
                if (result.startsWith("ok")) addPlainStep(plainSteps, liveLabel)

                if (result == "sensitive_blocked") {
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false
                    addProblem(problems, getString(R.string.error_sensitive_field))
                    finishWithReport(
                        buildLocalReport(getString(R.string.error_sensitive_field), findings, plainSteps, problems),
                        getString(R.string.error_sensitive_field)
                    )
                    return true
                }

                val abortBatch = result.startsWith("target_not_found") ||
                    result.startsWith("type_failed") ||
                    result.startsWith("open_app_failed") ||
                    result.startsWith("swipe_failed") ||
                    action.type in setOf("open_app", "send", "back", "home")

                if (abortBatch) {
                    if (action.type in setOf("back", "home") && result.startsWith("ok")) {
                        waitForTreeChange(tree.treeHash)
                    }
                    return false
                }

                if (idx < actions.lastIndex) {
                    delay(AgentConstants.BATCH_ACTION_SETTLE_MS)
                } else if (action.type in setOf("tap", "swipe")) {
                    waitForTreeChange(tree.treeHash)
                }
            }
        } finally {
            restoreOverlaysIfHidden(overlaysHidden)
        }
        return false
    }

    private fun restoreOverlaysIfHidden(wasHidden: Boolean) {
        if (wasHidden) {
            controls?.setHiddenForCapture(false)
            edgeControls?.setHiddenForCapture(false)
        }
    }

    private fun resolveTargetNode(
        action: GeminiClient.Action,
        tree: PrnvWindows.TreeSnapshot
    ): PrnvWindows.NodeSnapshot? {
        if (action.type == "tap") {
            if (action.index >= 0) {
                tree.findNodeByIndex(action.index)?.let { return it }
            }
            val g = gesture ?: return null
            if (action.x > 0 || action.y > 0) {
                val (px, py) = g.toScreenPixels(action.x, action.y)
                return tree.findNodeAt(px, py)
            }
        }
        if (action.type == "type") {
            val focused = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
            return PrnvWindows.NodeSnapshot(
                index = -1,
                text = focused.hintText?.toString().orEmpty(),
                desc = focused.contentDescription?.toString().orEmpty(),
                viewId = focused.viewIdResourceName.orEmpty(),
                className = focused.className?.toString().orEmpty(),
                bounds = Rect(),
                clickable = focused.isClickable,
                editable = focused.isEditable,
                checked = focused.isChecked,
                sensitive = AgentSafety.isSensitiveNode(focused),
                node = focused
            )
        }
        return null
    }

    private suspend fun executeSingleAction(
        action: GeminiClient.Action,
        targetNode: PrnvWindows.NodeSnapshot?,
        problems: MutableList<String>
    ): String {
        val g = gesture ?: return "no_gesture"
        return when (action.type) {
            "tap" -> executeTap(action, targetNode, g)
            "swipe" -> if (g.swipeNormalized(action.x, action.y, action.x2, action.y2)) "ok" else "swipe_failed"
            "type" -> when (val r = PrnvEditor.typeText(ax, action.text)) {
                PrnvEditor.TypeResult.Ok -> {
                    lastTypedText = action.text
                    "ok"
                }
                PrnvEditor.TypeResult.SensitiveField -> "sensitive_blocked"
                is PrnvEditor.TypeResult.Failed -> "type_failed:${r.reason}"
            }
            "send" -> executeSendWithVerification(action, g, problems)
            "back" -> if (ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) "ok" else "back_failed"
            "home" -> if (ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) "ok" else "home_failed"
            "open_app" -> openApp(action.pkg, g)
            else -> "unknown"
        }
    }

    /** Tap priority: node ACTION_CLICK -> gesture at node center -> screenshot normalized coordinates. */
    private suspend fun executeTap(
        action: GeminiClient.Action,
        targetNode: PrnvWindows.NodeSnapshot?,
        g: PrnvGesture
    ): String {
        if (targetNode != null) {
            if (ax.clickNode(targetNode)) return "ok:node_click"
            if (g.tapPixels(targetNode.centerX, targetNode.centerY)) return "ok:node_center"
        }
        if (action.index >= 0 && action.x == 0 && action.y == 0) {
            return "target_not_found:index_${action.index}"
        }
        return if (g.tapNormalized(action.x, action.y)) "ok:coords" else "tap_failed"
    }

    /** Dedicated send: ACTION_CLICK send button -> IME enter -> coordinates, verifying with fast polling. */
    private suspend fun executeSendWithVerification(
        action: GeminiClient.Action,
        g: PrnvGesture,
        problems: MutableList<String>
    ): String {
        val beforeText = ax.readFocusedInputText().orEmpty().ifBlank { lastTypedText }

        // Method 1: Find & click Send button via Accessibility node.
        if (ax.clickSendButton()) {
            if (pollMessageSent(beforeText)) {
                lastTypedText = ""
                return "ok:send_button"
            }
        }

        // Method 2: IME Enter / Send action.
        if (ax.triggerImeEnter()) {
            if (pollMessageSent(beforeText)) {
                lastTypedText = ""
                return "ok:ime_enter"
            }
        }

        // Method 3: Fallback coordinates from model/screenshot.
        if (action.x > 0 || action.y > 0) {
            if (g.tapNormalized(action.x, action.y)) {
                if (pollMessageSent(beforeText)) {
                    lastTypedText = ""
                    return "ok:send_coords"
                }
            }
        }

        addProblem(problems, "could not confirm that it was sent")
        return "send_unconfirmed:could not confirm that it was sent"
    }

    private suspend fun pollMessageSent(expectedMessage: String): Boolean {
        var elapsed = 0L
        while (elapsed <= AgentConstants.SEND_POLL_MAX_MS) {
            if (verifyMessageSent(expectedMessage)) return true
            delay(AgentConstants.SEND_POLL_INTERVAL_MS)
            elapsed += AgentConstants.SEND_POLL_INTERVAL_MS
        }
        return false
    }

    private fun verifyMessageSent(expectedMessage: String): Boolean {
        val inputNow = ax.readFocusedInputText()
        if (inputNow != null && inputNow.isBlank()) return true
        if (expectedMessage.isBlank()) return inputNow == null
        if (inputNow != null && !inputNow.contains(expectedMessage, ignoreCase = true)) return true
        val postTree = ax.dumpTreeSummary()
        return postTree.nodes.any { !it.editable && it.text.contains(expectedMessage.take(30), ignoreCase = true) }
    }

    /**
     * Opens an app like a human first (one quick check on current/home window for its icon/label),
     * then falls back immediately to the cached direct launch intent. Polls every 200 ms up to 3 s.
     */
    private suspend fun openApp(pkgOrName: String, g: PrnvGesture): String {
        if (pkgOrName.isBlank()) return "open_app_failed:empty"
        val entry = appCache.resolve(pkgOrName)
        val targetPkg = entry?.packageName ?: pkgOrName.trim()
        val label = entry?.label ?: pkgOrName.trim()
        updateStatus("Opening $label")

        // Step 1: One fast check on current/home screen for the icon/label (never opens app drawer).
        val iconNode = ax.findAppIconNode(label, targetPkg)
        if (iconNode != null) {
            val tapped = if (ax.clickNode(iconNode)) true
            else withOverlaysHidden { g.tapPixels(iconNode.centerX, iconNode.centerY) }
            if (tapped && waitForAppWindow(targetPkg)) {
                Log.i(AgentConstants.LOG_TAG, "open_app mode=icon_tap")
                return "ok:icon_tap"
            }
        }

        // Step 2: Immediate fallback to cached direct launch intent.
        val intent = appCache.launchIntentFor(targetPkg)
            ?: return "open_app_failed:not_found:$pkgOrName"
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ax.startActivity(intent)
            waitForAppWindow(targetPkg)
            Log.i(AgentConstants.LOG_TAG, "open_app mode=intent")
            "ok:intent"
        } catch (e: RuntimeException) {
            "open_app_failed:${e.javaClass.simpleName}"
        }
    }

    private suspend fun waitForAppWindow(targetPkg: String): Boolean {
        var elapsed = 0L
        while (elapsed <= AgentConstants.APP_OPEN_POLL_MAX_MS) {
            val fg = ax.currentForegroundPackage()
            if (fg.isNotBlank() && fg.equals(targetPkg, ignoreCase = true)) return true
            delay(AgentConstants.APP_OPEN_POLL_INTERVAL_MS)
            elapsed += AgentConstants.APP_OPEN_POLL_INTERVAL_MS
        }
        return false
    }

    private suspend fun waitForPackageLeave(pkgToLeave: String, maxMs: Long) {
        var elapsed = 0L
        while (elapsed < maxMs) {
            val fg = ax.currentForegroundPackage()
            if (fg.isNotBlank() && fg != pkgToLeave) return
            delay(AgentConstants.TAP_TREE_POLL_INTERVAL_MS)
            elapsed += AgentConstants.TAP_TREE_POLL_INTERVAL_MS
        }
    }

    private suspend fun waitForTreeChange(previousHash: Int) {
        var elapsed = 0L
        while (elapsed < AgentConstants.TAP_TREE_POLL_MAX_MS) {
            delay(AgentConstants.TAP_TREE_POLL_INTERVAL_MS)
            elapsed += AgentConstants.TAP_TREE_POLL_INTERVAL_MS
            val nowHash = ax.dumpTreeSummary().treeHash
            if (nowHash != previousHash) return
        }
    }

    private fun describeAction(action: GeminiClient.Action, targetNode: PrnvWindows.NodeSnapshot?): String {
        val reason = action.reason.trim()
        return when (action.type) {
            "open_app" -> {
                val label = appCache.resolve(action.pkg)?.label ?: action.pkg
                "Opening $label"
            }
            "tap" -> {
                val target = targetNode?.label()?.take(40).orEmpty()
                    .ifBlank { reason.take(40) }
                if (target.isNotBlank()) "Tapping $target" else "Tapping button"
            }
            "swipe" -> when {
                action.y > action.y2 -> "Swiping up"
                action.y < action.y2 -> "Swiping down"
                action.x > action.x2 -> "Swiping left"
                action.x < action.x2 -> "Swiping right"
                else -> "Swiping screen"
            }
            "type" -> "Typing message"
            "send" -> "Sending message"
            "back" -> "Going back"
            "home" -> "Going Home"
            "wait" -> "Waiting ${action.waitSeconds.coerceIn(AgentConstants.WAIT_MIN_SECONDS, AgentConstants.WAIT_MAX_SECONDS)}s"
            else -> reason.ifBlank { action.type }
        }
    }

    private fun addPlainStep(plainSteps: MutableList<String>, label: String) {
        val clean = label.trim().take(80)
        if (clean.isEmpty()) return
        if (plainSteps.lastOrNull()?.equals(clean, ignoreCase = true) == true) return
        plainSteps.add(clean)
    }

    private fun normalizeFindingKey(text: String): String =
        text.trim()
            .removePrefix("-")
            .removePrefix("•")
            .trim()
            .lowercase()
            .replace(Regex("""[^\p{L}\p{N}\s]"""), "")
            .replace(Regex("""\s+"""), " ")

    private fun deduplicateFindings(items: List<String>): List<String> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<String>()
        for (raw in items) {
            val clean = raw.trim().removePrefix("-").removePrefix("•").trim()
            if (clean.isEmpty()) continue
            val key = normalizeFindingKey(clean)
            if (key.isEmpty() || !seen.add(key)) continue
            result.add(clean)
        }
        return result
    }

    private fun addFinding(findings: MutableList<String>, raw: String) {
        val clean = raw.trim().removePrefix("-").removePrefix("•").trim().take(AgentConstants.MAX_FINDING_CHARS)
        val key = normalizeFindingKey(clean)
        if (key.isEmpty()) return
        if (findings.any { normalizeFindingKey(it) == key }) return
        if (findings.size >= AgentConstants.MAX_FINDINGS) findings.removeAt(0)
        findings.add(clean)
        while (findings.sumOf { it.length } > AgentConstants.MAX_FINDINGS_TOTAL_CHARS && findings.size > 1) {
            findings.removeAt(0)
        }
    }

    private fun addProblem(problems: MutableList<String>, raw: String) {
        val clean = raw.trim()
        if (clean.isEmpty() || problems.any { it.equals(clean, ignoreCase = true) }) return
        problems.add(clean)
    }

    private fun isReportTooShort(draft: String, command: String): Boolean {
        val cleaned = draft.trim()
        if (cleaned.isEmpty()) return true
        val generic = cleaned.equals("done", true) ||
            cleaned.contains("screen visible", true) ||
            cleaned.contains("task completed", true) && cleaned.length < AgentConstants.SHORT_REPORT_MIN_CHARS
        val isReadTask = readTaskRegex.containsMatchIn(command)
        return generic || (isReadTask && cleaned.length < AgentConstants.SHORT_REPORT_MIN_CHARS)
    }

    private suspend fun maybeEnhanceReport(
        apiKey: String,
        model: String,
        command: String,
        draft: String,
        findings: List<String>,
        plainSteps: List<String>,
        lastTree: PrnvWindows.TreeSnapshot,
        lastScreenshot: String?
    ): String {
        val uniqueFindings = deduplicateFindings(findings)
        if (!isReportTooShort(draft, command)) return draft
        updateStatus("Writing detailed report…")
        val rewritten = gate.rewriteReport(
            apiKey = apiKey,
            model = model,
            command = command,
            draftReport = draft,
            findings = uniqueFindings,
            previousActions = plainSteps.takeLast(AgentConstants.MAX_HISTORY_ITEMS),
            treeSummary = lastTree.summaryJson,
            screenshotBase64 = lastScreenshot
        ) { waitStatus ->
            updateStatus(waitStatus, dotColor = 0xffffb74d.toInt())
        }
        return if (rewritten is GeminiClient.Outcome.ReportOk && rewritten.report.isNotBlank()) {
            rewritten.report
        } else draft
    }

    private fun buildLocalReport(
        result: String,
        findings: List<String>,
        plainSteps: List<String>,
        problems: List<String>
    ): String = buildString {
        val uniqueFindings = deduplicateFindings(findings)
        appendLine("RESULT: $result")
        appendLine("DETAILS SEEN:")
        if (uniqueFindings.isEmpty()) appendLine("- None captured")
        else uniqueFindings.forEach { appendLine("- $it") }
        appendLine("STEPS DONE:")
        if (plainSteps.isEmpty()) appendLine("- None")
        else plainSteps.takeLast(12).forEach { appendLine("- $it") }
        append("PROBLEMS: ")
        append(if (problems.isEmpty()) "None" else problems.joinToString("; "))
    }

    private fun finishWithReport(fullReport: String, shortPill: String) {
        MainActivity.showFinalReport(fullReport, shortPill)
        end(shortPill, showToast = false, bringAppForward = true, keepReport = true)
    }

    fun end(
        reason: String? = null,
        showToast: Boolean = false,
        bringAppForward: Boolean = false,
        keepReport: Boolean = false
    ) {
        if (active !== this) return
        ending = true
        current.value = null
        loopJob?.cancel()
        loopJob = null
        main.removeCallbacksAndMessages(null)
        if (::ax.isInitialized) ax.clearBinding()
        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { unregisterReceiver(locked) }
        }
        edgeControls?.close()
        edgeControls = null
        val pillShown = runCatching {
            reason != null && controls?.showEndPill(reason) == true
        }.getOrDefault(false)
        if (!pillShown) controls?.close()
        controls = null
        gesture = null
        StartWidget.refresh(this)
        if (reason == null) StartWidget.sessionCompleted(this)
        if (!keepReport) MainActivity.update(reason.orEmpty())
        if (showToast && !reason.isNullOrBlank()) {
            main.post { Toast.makeText(this, reason, Toast.LENGTH_LONG).show() }
        }
        if (bringAppForward && ::ax.isInitialized) {
            runCatching {
                ax.startActivity(Intent(ax, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        Log.i(AgentConstants.LOG_TAG, "session_end")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        serviceScope.cancel()
        super.onDestroy()
    }
}
