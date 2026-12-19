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
import kotlinx.coroutines.withContext

/** Runs the user-initiated 15-step screenshot -> Gemini -> safety -> single-action loop. */
class PrnvForeground : Service() {
    companion object {
        const val ACTION_STOP = "com.prnv.agent.STOP"
        const val EXTRA_COMMAND = "command"
        private const val CHANNEL_ID = "agent_session"
        private const val NOTIFICATION_ID = 1
        private const val MAX_STEPS = 15
        private const val STEP_DELAY_MS = 800L
        private const val START_SETTLE_MS = 600L
        private const val ANNOUNCEMENT_MS = 2_400L
        private const val TAG = "PRNVAgent"

        private val current = MutableStateFlow<PrnvForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value
    }

    private val main = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gemini = GeminiClient()
    private var loopJob: Job? = null
    private lateinit var ax: PrnvWindows
    private lateinit var screen: Rect
    private var controls: PrnvOverlays? = null
    private var gesture: PrnvGesture? = null
    private var ending = false

    private val locked = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            end(getString(R.string.error_screen_locked), showToast = true)
        }
    }

    private var receiverRegistered = false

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
        val config = AgentConfig(this)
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
        val note = buildNotification(getString(R.string.status_starting))
        startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        current.value = this
        ending = false
        registerReceiver(locked, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        receiverRegistered = true

        try {
            screen = Rect(ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds)
            controls = PrnvOverlays(ax, ANNOUNCEMENT_MS).also {
                it.connected(voice = false)
                it.targetChanged(true)
            }
            gesture = PrnvGesture(ax, screen, controls!!)
            MainActivity.update(getString(R.string.status_starting))
            StartWidget.refresh(this)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Failed to initialize overlay", e)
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
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.stop_agent),
                    stopIntent
                ).build()
            )
            .setOngoing(true)
            .build()
    }

    private fun updateStatus(text: String) {
        MainActivity.update(text)
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(NOTIFICATION_ID, buildNotification(text))
    }

    fun onUserTouch() {
        // Keep user informed; Stop remains available via notification or app button.
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::screen.isInitialized && ::ax.isInitialized) {
            screen.set(ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds)
        }
    }

    private suspend fun runLoop(command: String, apiKey: String, model: String) {
        val history = mutableListOf<String>()
        try {
            // Move off PRNV Agent so we never screenshot the API key field or tap Stop.
            if (ax.rootInActiveWindow?.packageName?.toString() == packageName) {
                ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                delay(START_SETTLE_MS)
            }

            for (step in 1..MAX_STEPS) {
                if (!serviceScope.isActive || active !== this) return
                screen.set(ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds)

                updateStatus("Step $step/$MAX_STEPS: capturing screen…")
                val shot = ax.captureScreenshotBase64(maxWidth = 720, quality = 70)
                if (shot is PrnvWindows.ScreenshotOutcome.Error) {
                    end(shot.message, showToast = true)
                    return
                }
                val okShot = shot as PrnvWindows.ScreenshotOutcome.Ok
                val tree = ax.dumpTreeSummary(maxNodes = 120)

                updateStatus("Step $step/$MAX_STEPS: asking $model…")
                val outcome = withContext(Dispatchers.IO) {
                    gemini.nextAction(
                        apiKey = apiKey,
                        model = model,
                        command = command,
                        screenshotBase64 = okShot.base64Jpeg,
                        treeSummary = tree.summaryJson,
                        previousActions = history,
                        step = step,
                        maxSteps = MAX_STEPS
                    )
                }

                if (!serviceScope.isActive || active !== this) return

                when (outcome) {
                    is GeminiClient.Outcome.Error -> {
                        val prefix = when (outcome.kind) {
                            GeminiClient.ErrorKind.NO_KEY -> getString(R.string.error_no_key)
                            GeminiClient.ErrorKind.WRONG_KEY -> getString(R.string.error_wrong_key)
                            GeminiClient.ErrorKind.QUOTA -> getString(R.string.error_quota)
                            GeminiClient.ErrorKind.NO_INTERNET -> getString(R.string.error_no_internet)
                            else -> outcome.message
                        }
                        val full = if (prefix == outcome.message) prefix else "$prefix (${outcome.message})"
                        end(full, showToast = true)
                        return
                    }
                    is GeminiClient.Outcome.Ok -> {
                        val action = outcome.action
                        if (action.type == "done") {
                            val msg = getString(
                                R.string.status_done_prefix,
                                action.reason.ifBlank { "Task completed." }
                            )
                            end(msg, showToast = true, bringAppForward = true)
                            return
                        }

                        val targetLabel = resolveTargetLabel(action, tree)
                        val safetyBlock = AgentSafety.checkAction(
                            action = action,
                            screenTextHint = tree.screenTextHint,
                            currentPackage = tree.currentPackage,
                            targetNodeLabel = targetLabel
                        )
                        if (safetyBlock != null) {
                            end(
                                getString(R.string.status_ask_prefix, safetyBlock),
                                showToast = true,
                                bringAppForward = true
                            )
                            return
                        }

                        val label = action.reason.ifBlank { action.type }
                        updateStatus("Step $step/$MAX_STEPS: $label")
                        controls?.announce(label)

                        val execResult = executeAction(action)
                        history.add("${action.summary()} -> $execResult")
                        if (execResult == "sensitive_blocked") {
                            end(getString(R.string.error_sensitive_field), showToast = true, bringAppForward = true)
                            return
                        }

                        delay(STEP_DELAY_MS)
                    }
                }
            }

            end(getString(R.string.status_max_steps), showToast = true, bringAppForward = true)
        } catch (_: CancellationException) {
            // Normal stop requested by user or system.
        } catch (e: RuntimeException) {
            Log.w(TAG, "Agent loop failed", e)
            end("Agent error: ${e.message ?: e.javaClass.simpleName}", showToast = true)
        }
    }

    private fun resolveTargetLabel(action: GeminiClient.Action, tree: PrnvWindows.TreeSnapshot): String? {
        return when (action.type) {
            "tap" -> {
                val mapper = gesture ?: return null
                val (px, py) = mapper.toScreenPixels(action.x, action.y)
                tree.findNodeAt(px, py)?.label()?.takeIf { it.isNotBlank() }
            }
            "type" -> {
                val focused = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
                listOfNotNull(focused.hintText, focused.contentDescription, focused.viewIdResourceName)
                    .joinToString(" ")
                    .takeIf { it.isNotBlank() }
            }
            else -> null
        }
    }

    private suspend fun executeAction(action: GeminiClient.Action): String {
        val g = gesture ?: return "no_gesture"
        return when (action.type) {
            "tap" -> if (g.tapNormalized(action.x, action.y)) "ok" else "tap_failed"
            "swipe" -> if (g.swipeNormalized(action.x, action.y, action.x2, action.y2)) "ok" else "swipe_failed"
            "type" -> when (val r = PrnvEditor.typeText(ax, action.text)) {
                PrnvEditor.TypeResult.Ok -> "ok"
                PrnvEditor.TypeResult.SensitiveField -> "sensitive_blocked"
                is PrnvEditor.TypeResult.Failed -> "type_failed:${r.reason}"
            }
            "back" -> if (ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) "ok" else "back_failed"
            "home" -> if (ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) "ok" else "home_failed"
            "open_app" -> openApp(action.pkg)
            "wait" -> "ok"
            else -> "unknown"
        }
    }

    private fun openApp(pkgOrName: String): String {
        if (pkgOrName.isBlank()) return "open_app_failed:empty"
        val pm = packageManager
        val direct = pm.getLaunchIntentForPackage(pkgOrName)
        val intent = direct ?: findLaunchIntentByLabel(pkgOrName)
        if (intent == null) return "open_app_failed:not_found:$pkgOrName"
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ax.startActivity(intent)
            "ok"
        } catch (e: RuntimeException) {
            "open_app_failed:${e.javaClass.simpleName}"
        }
    }

    private fun findLaunchIntentByLabel(label: String): Intent? {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val matches = packageManager.queryIntentActivities(query, 0)
        val match = matches.firstOrNull {
            it.loadLabel(packageManager).toString().equals(label, ignoreCase = true)
        } ?: matches.firstOrNull {
            it.loadLabel(packageManager).toString().contains(label, ignoreCase = true)
        } ?: return null
        return packageManager.getLaunchIntentForPackage(match.activityInfo.packageName)
    }

    fun end(reason: String? = null, showToast: Boolean = false, bringAppForward: Boolean = false) {
        if (ending && active !== this) return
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
        val pillShown = runCatching {
            reason != null && controls?.showEndPill(reason) == true
        }.getOrDefault(false)
        if (!pillShown) controls?.close()
        controls = null
        gesture = null
        StartWidget.refresh(this)
        if (reason == null) StartWidget.sessionCompleted(this)
        MainActivity.update(reason.orEmpty())
        if (showToast && !reason.isNullOrBlank()) {
            main.post { Toast.makeText(this, reason, Toast.LENGTH_LONG).show() }
        }
        if (bringAppForward && ::ax.isInitialized) {
            runCatching {
                ax.startActivity(Intent(ax, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        Log.i(TAG, reason ?: "Session stopped")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        serviceScope.cancel()
        super.onDestroy()
    }
}
