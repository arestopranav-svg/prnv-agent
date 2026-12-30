package com.prnv.agent.core

import android.Manifest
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
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.prnv.agent.AgentConfig
import com.prnv.agent.ApiVaultStorage
import com.prnv.agent.MainActivity
import com.prnv.agent.R
import com.prnv.agent.StartWidget
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs the PRNV Agent Phase 4 automation & live voice loop:
 * - Preserves Phase 2/3/3.1 (rate gate, 30 steps, safe swipe, batching, calculator taps, send verify, icon openApp).
 * - Adds Termux terminal_type (sensitive clipboard paste + safety confirmation).
 * - Adds live voice session (partial transcript, stop words, FIFO queue max 3, continue from current screen).
 * - Adds speak-only-when-needed TTS, ask_user, voice confirmation, and clean max-8 reports.
 */
class PrnvForeground : Service() {
    companion object {
        const val ACTION_STOP = "com.prnv.agent.STOP"
        const val ACTION_VOICE_TOGGLE = "com.prnv.agent.VOICE_TOGGLE"
        const val ACTION_ANSWER = "com.prnv.agent.ANSWER"
        const val EXTRA_COMMAND = "command"
        const val EXTRA_START_VOICE = "start_voice"
        const val EXTRA_FROM_WAKE = "from_wake"
        const val EXTRA_ANSWER = "answer"
        const val EXTRA_RESUME_SESSION = "resume_session"
        private const val CHANNEL_ID = "agent_session"
        private const val NOTIFICATION_ID = 1

        private val readTaskRegex = Regex(
            pattern = """\b(find|read|check|show|tell|what|who|how\s+many|list|report|batao|btao|dikhao|dekh|padh|score|result|price|latest|top|name|caption|status)\b""",
            option = RegexOption.IGNORE_CASE
        )

        private val current = MutableStateFlow<PrnvForeground?>(null)
        val session = current.asStateFlow()
        val active get() = current.value

        private val checklistStateFlow = MutableStateFlow(SessionChecklistUiState())
        val checklistState = checklistStateFlow.asStateFlow()

        private val activeSlotLabelFlow = MutableStateFlow("")
        val activeSlotLabel = activeSlotLabelFlow.asStateFlow()

        fun loadSavedSessionIntoUi(context: Context): String {
            val store = SessionStore(context)
            val (latest, notice) = store.loadLatestAny()
            if (latest == null) {
                checklistStateFlow.value = SessionChecklistUiState(notice = notice)
            } else {
                checklistStateFlow.value = SessionChecklistUiState(
                    sessionId = latest.id,
                    redactedGoal = latest.redactedGoal,
                    steps = latest.checklist,
                    currentStepId = latest.currentStepId,
                    usedSteps = latest.usedSteps,
                    maxSteps = AgentConstants.MAX_STEPS,
                    resumable = !latest.finished && latest.checklist.isNotEmpty() && !ChecklistEngine.allDone(latest.checklist),
                    finished = latest.finished,
                    needsRedactedValuePrompt = latest.needsRedactedValuePrompt,
                    notice = notice
                )
            }
            return notice
        }

        fun discardSavedSession(context: Context, sessionId: String? = null) {
            val store = SessionStore(context)
            if (sessionId.isNullOrBlank()) store.clearAll() else store.deleteSession(sessionId)
            Log.i(AgentConstants.LOG_TAG, "session_discard")
            loadSavedSessionIntoUi(context)
        }

        fun hasResumableSession(context: Context): Boolean {
            val (saved, _) = SessionStore(context).loadLatestResumable()
            return saved != null && !ChecklistEngine.allDone(saved.checklist)
        }

        internal fun publishChecklistUi(s: SavedSession, resumable: Boolean, notice: String = "") {
            checklistStateFlow.value = SessionChecklistUiState(
                sessionId = s.id,
                redactedGoal = s.redactedGoal,
                steps = s.checklist,
                currentStepId = s.currentStepId,
                usedSteps = s.usedSteps,
                maxSteps = AgentConstants.MAX_STEPS,
                resumable = resumable,
                finished = s.finished,
                needsRedactedValuePrompt = s.needsRedactedValuePrompt,
                notice = notice
            )
        }

        internal fun publishExternalChecklist(state: SessionChecklistUiState) {
            checklistStateFlow.value = state
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gate = GeminiGate()
    private var taskJob: Job? = null
    private var sessionJob: Job? = null
    private var uiSyncJob: Job? = null
    private lateinit var ax: PrnvWindows
    private lateinit var screen: Rect
    private lateinit var config: AgentConfig
    private lateinit var vaultStorage: ApiVaultStorage
    private lateinit var appCache: AppLauncherCache
    private lateinit var voiceController: VoiceController
    private lateinit var speaker: AgentSpeaker
    private lateinit var sessionStore: SessionStore
    private var controls: PrnvOverlays? = null
    private var edgeControls: AgentEdgeControls? = null
    private var gesture: PrnvGesture? = null
    private var ending = false
    private var receiverRegistered = false
    private var unlockReceiverRegistered = false
    private var lastTypedText = ""
    private var activeAskAnswer: CompletableDeferred<String?>? = null
    private var activeConfirmAnswer: CompletableDeferred<Boolean?>? = null
    private var unclearFailures = 0
    private var isVoiceSession = false
    private var wakeTriggered = false

    private val lockedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (isVoiceSession) {
                voiceController.stopListening()
                updateStatus(getString(R.string.unlock_phone_prompt), dotColor = 0xffffb74d.toInt())
            } else {
                end(getString(R.string.error_screen_locked), showToast = true)
            }
        }
    }

    private val unlockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_USER_PRESENT) return
            val queued = VoiceStateMachine.takeLockedCommand() ?: return
            if (active === this@PrnvForeground && taskJob?.isActive != true) {
                startCommandTask(queued, continueFromCurrent = VoiceStateMachine.shouldContinueFromCurrentScreen())
            }
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                end(getString(R.string.status_stopped))
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_ANSWER -> {
                val answer = intent.getStringExtra(EXTRA_ANSWER)?.trim().orEmpty()
                if (answer.isNotEmpty()) submitUserAnswer(answer)
                return START_NOT_STICKY
            }
            ACTION_VOICE_TOGGLE -> {
                if (active === this) {
                    handleMicToggle()
                    return START_NOT_STICKY
                }
            }
        }

        if (active != null) {
            val extraCmd = intent?.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
            if (extraCmd.isNotEmpty()) {
                handleIncomingSpokenOrTypedCommand(extraCmd)
            } else if (intent?.getBooleanExtra(EXTRA_START_VOICE, false) == true) {
                handleMicToggle()
            }
            return START_NOT_STICKY
        }

        val access = PrnvWindows.instance
        if (access == null) {
            failEarly(getString(R.string.error_access_off))
            return START_NOT_STICKY
        }
        config = AgentConfig(this)
        vaultStorage = ApiVaultStorage(this)
        sessionStore = SessionStore(this)
        val startVoice = intent?.getBooleanExtra(EXTRA_START_VOICE, false) == true
        val resumeRequested = intent?.getBooleanExtra(EXTRA_RESUME_SESSION, false) == true
        wakeTriggered = intent?.getBooleanExtra(EXTRA_FROM_WAKE, false) == true
        val (savedToResume, loadNotice) = if (resumeRequested) sessionStore.loadLatestResumable() else (null to "")
        if (resumeRequested && savedToResume == null) {
            failEarly(loadNotice.ifBlank { "No saved session to resume." })
            return START_NOT_STICKY
        }
        val initialCommand = if (savedToResume != null) {
            savedToResume.redactedGoal
        } else {
            intent?.getStringExtra(EXTRA_COMMAND)?.trim().orEmpty()
                .ifBlank { if (!startVoice) config.lastCommand.trim() else "" }
        }

        when {
            !startVoice && initialCommand.isEmpty() -> {
                failEarly(getString(R.string.error_no_command)); return START_NOT_STICKY
            }
            !vaultStorage.hasAnyConfiguredKey() -> {
                failEarly(getString(R.string.error_no_key)); return START_NOT_STICKY
            }
            buildProviderList().none { it.model.isNotBlank() } -> {
                failEarly(getString(R.string.error_no_model)); return START_NOT_STICKY
            }
            !hasNetwork() -> {
                failEarly(getString(R.string.error_no_internet)); return START_NOT_STICKY
            }
            startVoice && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> {
                failEarly(getString(R.string.mic_permission_denied)); return START_NOT_STICKY
            }
        }

        if (!access.isScreenUnlocked()) {
            if (initialCommand.isNotEmpty()) {
                VoiceStateMachine.stashLockedCommand(initialCommand)
                failEarly(getString(R.string.unlock_phone_prompt))
            } else {
                failEarly(getString(R.string.error_screen_locked))
            }
            return START_NOT_STICKY
        }

        ax = access
        ax.dismissEndAlert()
        ensureChannel()
        startForeground(
            NOTIFICATION_ID,
            buildNotification(getString(R.string.status_starting)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        current.value = this
        ending = false
        lastTypedText = ""
        unclearFailures = 0
        isVoiceSession = startVoice
        voiceController = VoiceController(this)
        speaker = AgentSpeaker(this)
        if (wakeTriggered) {
            VoiceDebugLog.startSession("WAKE", forceNew = false)
        } else {
            VoiceDebugLog.startSession("MANUAL", forceNew = true)
        }
        val wakeServiceWasActive = WakeWordService.active != null
        VoiceDebugLog.event(
            "fg_start",
            "fromWake=$wakeTriggered startVoice=$startVoice wakeSvcActive=$wakeServiceWasActive ttsActive=${VoiceStateMachine.isTtsActive()} guardRemainMs=${VoiceStateMachine.ttsGuardRemainingMs()} micOwner=${VoiceStateMachine.currentMicOwner()} apiKeySet=${config.apiKey.isNotEmpty()} netOk=${hasNetwork()}"
        )
        WakeWordService.pauseIfRunning(this)
        VoiceDebugLog.event(
            "fg_after_wake_pause",
            "micOwner=${VoiceStateMachine.currentMicOwner()} ttsActive=${VoiceStateMachine.isTtsActive()} guardRemainMs=${VoiceStateMachine.ttsGuardRemainingMs()}"
        )
        VoiceStateMachine.startSession()
        VoiceStateMachine.setContinueFromCurrentScreen(startVoice)

        registerReceiver(lockedReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        registerReceiver(unlockReceiver, IntentFilter(Intent.ACTION_USER_PRESENT), RECEIVER_NOT_EXPORTED)
        unlockReceiverRegistered = true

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
                },
                onMicRequested = { handleMicToggle() }
            )
            gesture = PrnvGesture(ax, screen)
            appCache = AppLauncherCache(packageManager).also { it.warmUp() }
            StartWidget.refresh(this)
            startUiSync()
        } catch (e: RuntimeException) {
            Log.w(AgentConstants.LOG_TAG, "Overlay init error: ${e.javaClass.simpleName}")
            end("Could not start overlay: ${e.javaClass.simpleName}", showToast = true)
            return START_NOT_STICKY
        }

        if (startVoice) {
            beginVoiceCommandListen(
                timeoutMs = if (wakeTriggered) AgentConstants.WAKE_COMMAND_TIMEOUT_MS
                else AgentConstants.SESSION_IDLE_TIMEOUT_MS
            )
        } else if (savedToResume != null) {
            startCommandTask(initialCommand, continueFromCurrent = true, resumeSession = savedToResume)
        } else {
            startCommandTask(initialCommand, continueFromCurrent = false)
        }
        return START_NOT_STICKY
    }

    private fun startUiSync() {
        uiSyncJob?.cancel()
        uiSyncJob = serviceScope.launch {
            VoiceStateMachine.ui.collect { snap ->
                edgeControls?.setLiveVoice(snap.liveTranscript, snap.rmsLevel, snap.queue.size)
                MainActivity.update()
            }
        }
    }

    fun submitUserAnswer(answer: String) {
        val clean = answer.trim()
        if (clean.isEmpty()) return
        val pendingAsk = activeAskAnswer
        if (pendingAsk != null && !pendingAsk.isCompleted) {
            VoiceStateMachine.setPendingQuestion(null)
            pendingAsk.complete(clean)
            return
        }
        val pendingConfirm = activeConfirmAnswer
        if (pendingConfirm != null && !pendingConfirm.isCompleted) {
            when (VoiceController.classifyYesNo(clean)) {
                VoiceController.YesNo.YES -> {
                    pendingConfirm.complete(true)
                    edgeControls?.answerConfirmationExternally(true)
                }
                VoiceController.YesNo.NO -> {
                    pendingConfirm.complete(false)
                    edgeControls?.answerConfirmationExternally(false)
                }
                VoiceController.YesNo.UNCLEAR -> Unit
            }
            return
        }
        handleIncomingSpokenOrTypedCommand(clean)
    }

    private fun handleMicToggle() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateStatus(getString(R.string.mic_permission_denied), dotColor = 0xffffb74d.toInt())
            return
        }
        if (VoiceStateMachine.currentState() == VoiceStateMachine.State.LISTENING_COMMAND) {
            end(getString(R.string.status_stopped))
            return
        }
        isVoiceSession = true
        VoiceStateMachine.setContinueFromCurrentScreen(true)
        if (taskJob?.isActive == true) {
            startParallelTaskListener()
        } else {
            beginVoiceCommandListen(AgentConstants.SESSION_IDLE_TIMEOUT_MS)
        }
    }

    private fun beginVoiceCommandListen(timeoutMs: Long) {
        sessionJob?.cancel()
        sessionJob = serviceScope.launch {
            if (!voiceController.isAvailable()) {
                val msg = getString(R.string.voice_not_available)
                VoiceDebugLog.setLastError(msg)
                VoiceDebugLog.event("listen_unavailable", msg)
                speakIfAllowed(msg)
                end(msg, showToast = true)
                return@launch
            }
            VoiceStateMachine.transitionTo(VoiceStateMachine.State.LISTENING_COMMAND)
            VoiceStateMachine.clearTranscript()
            updateStatus("Listening…")
            VoiceDebugLog.event(
                "listen_begin",
                "timeoutMs=$timeoutMs wakeTriggered=$wakeTriggered micOwner=${VoiceStateMachine.currentMicOwner()} ttsActive=${VoiceStateMachine.isTtsActive()} guardRemainMs=${VoiceStateMachine.ttsGuardRemainingMs()}"
            )

            val result = listenOnce(timeoutMs)
            if (!isActive || ending || active !== this@PrnvForeground) {
                VoiceDebugLog.event("listen_aborted_inactive", "isActive=$isActive ending=$ending")
                return@launch
            }

            when (result) {
                is ListenResult.Spoken -> {
                    unclearFailures = 0
                    val stopWord = VoiceController.classifyStopWord(result.text)
                    VoiceDebugLog.event("listen_result", "kind=Spoken conf=${result.confidence} raw=\"${result.text}\" stopWord=$stopWord")
                    if (stopWord == VoiceController.StopWord.SLEEP || stopWord == VoiceController.StopWord.STOP) {
                        VoiceDebugLog.setParserResult("stop_word:$stopWord")
                        end(getString(R.string.status_stopped), silent = wakeTriggered && result.text.isBlank())
                        return@launch
                    }
                    val cleaned = VoiceController.stripLeadingWakeWord(result.text)
                    VoiceDebugLog.event("strip_wake", "raw=\"${result.text}\" cleaned=\"$cleaned\" isBlank=${cleaned.isBlank()}")
                    if (cleaned.isBlank()) {
                        VoiceDebugLog.setParserResult("strip_wake->BLANK (from \"${result.text}\")")
                        VoiceDebugLog.setLastError("stripLeadingWakeWord returned blank")
                        handleUnclearAndRetry("stripLeadingWakeWord_blank")
                        return@launch
                    }
                    VoiceStateMachine.setLiveTranscript(cleaned)
                    wakeTriggered = false
                    startCommandTask(cleaned, continueFromCurrent = VoiceStateMachine.shouldContinueFromCurrentScreen())
                }
                is ListenResult.Timeout -> {
                    VoiceDebugLog.event("listen_result", "kind=Timeout timeoutMs=$timeoutMs wakeTriggered=$wakeTriggered")
                    if (wakeTriggered) {
                        // Silent return to wake word listening after 5 s of silence following "Yes boss".
                        end(reason = null, showToast = false, bringAppForward = false, keepReport = true)
                    } else {
                        end("Session ended (idle).", bringAppForward = false, keepReport = true)
                    }
                }
                is ListenResult.Unclear -> {
                    VoiceDebugLog.event("listen_result", "kind=Unclear reason=\"${result.reason}\"")
                    VoiceDebugLog.setLastError("Unclear: ${result.reason}")
                    handleUnclearAndRetry(result.reason)
                }
                is ListenResult.Fatal -> {
                    VoiceDebugLog.event("listen_result", "kind=Fatal reason=\"${result.reason}\"")
                    VoiceDebugLog.setLastError("Fatal: ${result.reason}")
                    speakIfAllowed(result.reason)
                    end(result.reason, showToast = true)
                }
            }
        }
    }

    private suspend fun handleUnclearAndRetry(cause: String = "unspecified") {
        unclearFailures++
        VoiceDebugLog.event(
            "unclear_retry",
            "cause=\"$cause\" attempt=$unclearFailures/${AgentConstants.MAX_UNCLEAR_SPEECH_FAILURES} wakeTriggered=$wakeTriggered backoffMs=${voiceController.currentBackoffMs()}"
        )
        VoiceDebugLog.setActionResult("did_not_understand (cause=$cause)")
        if (unclearFailures >= AgentConstants.MAX_UNCLEAR_SPEECH_FAILURES) {
            val msg = "Ended voice session after ${AgentConstants.MAX_UNCLEAR_SPEECH_FAILURES} unclear attempts."
            updateStatus(msg, dotColor = 0xffffb74d.toInt())
            end(msg, keepReport = true)
            return
        }
        val prompt = getString(R.string.did_not_understand)
        updateStatus(prompt, dotColor = 0xffffb74d.toInt())
        speakIfAllowed(prompt)
        delay(voiceController.currentBackoffMs().coerceAtMost(1_500L))
        beginVoiceCommandListen(AgentConstants.SESSION_IDLE_TIMEOUT_MS)
    }

    private fun startParallelTaskListener() {
        if (!isVoiceSession || !::voiceController.isInitialized || !voiceController.isAvailable()) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (VoiceStateMachine.isSpeechGuardActive() || VoiceStateMachine.isInPhoneCall()) return
        sessionJob?.cancel()
        sessionJob = serviceScope.launch {
            while (isActive && !ending && taskJob?.isActive == true &&
                VoiceStateMachine.currentState() == VoiceStateMachine.State.TASK_RUNNING
            ) {
                val res = listenOnce(AgentConstants.SESSION_IDLE_TIMEOUT_MS)
                if (!isActive || ending || taskJob?.isActive != true) break
                if (res is ListenResult.Spoken) {
                    handleIncomingSpokenOrTypedCommand(res.text)
                } else if (res is ListenResult.Fatal) {
                    updateStatus(res.reason, dotColor = 0xffffb74d.toInt())
                    break
                } else {
                    delay(voiceController.currentBackoffMs().coerceAtMost(2_000L))
                }
            }
        }
    }

    private fun handleIncomingSpokenOrTypedCommand(rawText: String) {
        val stopWord = VoiceController.classifyStopWord(rawText)
        if (stopWord == VoiceController.StopWord.SLEEP) {
            VoiceStateMachine.clearQueue()
            end(getString(R.string.status_stopped))
            return
        }
        if (stopWord == VoiceController.StopWord.STOP) {
            speaker.stopImmediately()
            taskJob?.cancel()
            activeAskAnswer?.complete(null)
            activeConfirmAnswer?.complete(false)
            edgeControls?.answerConfirmationExternally(false)
            VoiceStateMachine.clearQueue()
            updateStatus(getString(R.string.status_stopped), dotColor = 0xffffb74d.toInt())
            if (isVoiceSession) {
                beginVoiceCommandListen(AgentConstants.SESSION_IDLE_TIMEOUT_MS)
            } else {
                end(getString(R.string.status_stopped))
            }
            return
        }
        val cleaned = VoiceController.stripLeadingWakeWord(rawText)
        if (cleaned.isBlank()) return

        if (taskJob?.isActive == true) {
            if (!VoiceStateMachine.enqueueCommand(cleaned)) {
                updateStatus("Queue full (max ${AgentConstants.MAX_COMMAND_QUEUE})", dotColor = 0xffffb74d.toInt())
            } else {
                updateStatus("Queued: $cleaned")
            }
        } else {
            startCommandTask(cleaned, continueFromCurrent = VoiceStateMachine.shouldContinueFromCurrentScreen())
        }
    }

    private sealed class ListenResult {
        data class Spoken(val text: String, val confidence: Float) : ListenResult()
        data class Unclear(val reason: String) : ListenResult()
        data class Fatal(val reason: String) : ListenResult()
        data object Timeout : ListenResult()
    }

    private suspend fun listenOnce(timeoutMs: Long): ListenResult {
        val deferred = CompletableDeferred<ListenResult>()
        voiceController.startListening(config.recognitionLanguage, object : VoiceController.Callback {
            override fun onPartialTranscript(text: String) {
                VoiceStateMachine.setLiveTranscript(text)
            }

            override fun onFinalTranscript(text: String, confidence: Float) {
                VoiceStateMachine.setLiveTranscript(text)
                if (!deferred.isCompleted) deferred.complete(ListenResult.Spoken(text, confidence))
            }

            override fun onRmsLevel(normalized: Float) {
                VoiceStateMachine.setRmsLevel(normalized)
            }

            override fun onUnclearSpeech(reason: String) {
                if (!deferred.isCompleted) deferred.complete(ListenResult.Unclear(reason))
            }

            override fun onFatalError(reason: String) {
                if (!deferred.isCompleted) deferred.complete(ListenResult.Fatal(reason))
            }

            override fun onStatusNotice(message: String) {
                updateStatus(message, dotColor = 0xffffb74d.toInt())
            }
        })
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() } ?: ListenResult.Timeout
        } finally {
            voiceController.stopListening()
        }
    }

    private fun startCommandTask(
        command: String,
        continueFromCurrent: Boolean,
        resumeSession: SavedSession? = null
    ) {
        if (!ax.isScreenUnlocked()) {
            VoiceStateMachine.stashLockedCommand(command)
            updateStatus(getString(R.string.unlock_phone_prompt), dotColor = 0xffffb74d.toInt())
            serviceScope.launch { speakIfAllowed(getString(R.string.unlock_phone_prompt)) }
            return
        }
        taskJob?.cancel()
        VoiceStateMachine.transitionTo(VoiceStateMachine.State.TASK_RUNNING)
        if (isVoiceSession) startParallelTaskListener()

        taskJob = serviceScope.launch {
            runLoop(command, buildProviderList(), continueFromCurrent, resumeSession)
            if (!isActive || ending || active !== this@PrnvForeground) return@launch

            val nextQueued = VoiceStateMachine.dequeueCommand()
            if (nextQueued != null) {
                VoiceStateMachine.setContinueFromCurrentScreen(true)
                startCommandTask(nextQueued, continueFromCurrent = true)
            } else if (isVoiceSession) {
                VoiceStateMachine.setContinueFromCurrentScreen(true)
                beginVoiceCommandListen(AgentConstants.SESSION_IDLE_TIMEOUT_MS)
            }
        }
    }

    private suspend fun speakIfAllowed(text: String) {
        if (!config.voiceQuestionsEnabled) return
        val wasParallel = isVoiceSession && taskJob?.isActive == true
        voiceController.stopListening()
        speaker.speakAndWait(text, config.ttsVoiceName)
        if (wasParallel && taskJob?.isActive == true && !ending) {
            startParallelTaskListener()
        }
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
            this, 0,
            Intent(this, javaClass).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.session_active))
            .setContentText(ApiKeyRedactor.redact(statusText).take(120))
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop_agent), stopIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun updateStatus(text: String, dotColor: Int = 0xff459dff.toInt()) {
        val safeText = ApiKeyRedactor.redact(text)
        activeSlotLabelFlow.value = gate.activeProviderLabel()
        MainActivity.update(safeText)
        edgeControls?.setStatus(safeText, dotColor)
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(safeText))
    }

    fun onUserTouch() = Unit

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

    private fun buildProviderList(): List<GeminiGate.ProviderConfig> {
        if (!::vaultStorage.isInitialized) vaultStorage = ApiVaultStorage(this)
        return vaultStorage.loadSlots().map { GeminiGate.ProviderConfig.fromVaultSlot(it) }
    }

    private suspend fun runLoop(
        command: String,
        providers: List<GeminiGate.ProviderConfig>,
        continueFromCurrent: Boolean,
        resumeSession: SavedSession? = null
    ) {
        gate.resetSessionProvider(providers)
        activeSlotLabelFlow.value = gate.activeProviderLabel()
        gate.resetTaskCounters()
        if (!::sessionStore.isInitialized) sessionStore = SessionStore(this)
        val history = mutableListOf<String>()
        val plainSteps = mutableListOf<String>()
        val findings = mutableListOf<String>()
        val problems = mutableListOf<String>()
        var lastTreeHash: Int? = null
        var modelRequestedScreenshot = false
        var forceScreenshotNext = false
        var lastTree = PrnvWindows.TreeSnapshot("", "{\"pkg\":\"\",\"nodes\":[]}", "", emptyList(), 0, isSparse = true)
        var lastScreenshot: String? = null
        var lastScreenshotTreeHash: Int? = null
        var lastScreenshotBytes = 0
        var lastScreenshotWidth = 0
        var lastScreenshotHeight = 0
        val blockedTapKeys = mutableSetOf<String>()
        val imagedTreeHashes = mutableSetOf<Int>()
        var unchangedLocalWaits = 0
        var notifiedUnchangedHash: Int? = null
        var hadActionLastStep = false
        var lastActionWasWait = false
        var hasUserReply = false
        var currentCommand = command
        val loopGuard = AgentLoopGuard()
        var pendingLoopDirective = ""
        var skipGoHome = continueFromCurrent
        var backedOutOfPaymentPage = false

        val isResumed = resumeSession != null
        var activeSession: SavedSession = if (resumeSession != null) {
            val recovered = ChecklistEngine.prepareForResume(resumeSession)
            blockedTapKeys.addAll(recovered.blockedElements)
            loopGuard.restoreSnapshot(recovered.loopSnapshot)
            Log.i(
                AgentConstants.LOG_TAG,
                "session_resume id=${recovered.id} usedSteps=${recovered.usedSteps} steps=${recovered.checklist.size}"
            )
            recovered
        } else {
            val redactedGoal = SessionRedactor.redactGoal(command)
            val initialSteps = ChecklistEngine.createInitialChecklist(command)
            SavedSession(
                id = ChecklistEngine.newSessionId(),
                redactedGoal = redactedGoal.text,
                checklist = initialSteps,
                currentStepId = initialSteps.firstOrNull { it.status == StepStatus.IN_PROGRESS }?.id,
                usedSteps = 0,
                needsRedactedValuePrompt = redactedGoal.removedSensitiveOrUrlPath,
                savedAtMs = System.currentTimeMillis(),
                finished = false
            ).also {
                Log.i(
                    AgentConstants.LOG_TAG,
                    "task_start id=${it.id} steps=${it.checklist.size} goal=\"${SessionRedactor.redactText(it.redactedGoal, 48)}\""
                )
            }
        }
        val completedResults = activeSession.completedResults.toMutableList()

        fun persistSession(
            screenPkg: String = activeSession.lastScreenPackage,
            screenSummary: String = activeSession.lastScreenSummary,
            finished: Boolean = activeSession.finished
        ) {
            activeSession = SessionCodec.sanitizeSession(
                activeSession.copy(
                    currentStepId = ChecklistEngine.currentActiveStep(activeSession.checklist)?.id,
                    completedResults = completedResults.toList(),
                    blockedElements = blockedTapKeys.toList(),
                    loopSnapshot = loopGuard.exportSnapshot(),
                    lastScreenPackage = screenPkg,
                    lastScreenSummary = screenSummary,
                    savedAtMs = System.currentTimeMillis(),
                    finished = finished
                )
            )
            sessionStore.saveSession(activeSession)
            publishChecklistUi(
                activeSession,
                resumable = !finished && !ChecklistEngine.allDone(activeSession.checklist)
            )
        }

        persistSession()

        try {
            if (isResumed) {
                val resumeTree = ax.dumpTreeSummary()
                val fit = ChecklistEngine.checkResumeScreenFit(activeSession, resumeTree.currentPackage)
                when (fit) {
                    is ChecklistEngine.ResumeFit.NeedsUserValue -> {
                        addProblem(problems, fit.message)
                        completeTaskWithSession(currentCommand, buildLocalReport(fit.message, findings, plainSteps, problems), "Needs input to resume", activeSession, ::persistSession)
                        return
                    }
                    is ChecklistEngine.ResumeFit.ScreenChanged -> {
                        addProblem(problems, fit.message)
                        completeTaskWithSession(currentCommand, buildLocalReport(fit.message, findings, plainSteps, problems), "Screen changed since pause", activeSession, ::persistSession)
                        return
                    }
                    ChecklistEngine.ResumeFit.Fit -> {
                        // Also notify if any step recovered from ATTEMPTING -> UNVERIFIED/BLOCKED.
                        val unverifiedCount = activeSession.checklist.count { it.unverified }
                        if (unverifiedCount > 0) {
                            addProblem(problems, "$unverifiedCount side-effect step(s) were left unverified after restart and will not be repeated. Please check manually.")
                        }
                    }
                }
            }

            // Local URL fast path: detect http/https URL before calling the model (skip on resume).
            when (val urlIntent = if (isResumed) null else UrlHelper.detectPreLoopUrl(currentCommand)) {
                is UrlHelper.PreLoopUrlIntent.OpenAndFinish -> {
                    val safeHost = UrlHelper.safeUrlForLog(urlIntent.url)
                    Log.i(AgentConstants.LOG_TAG, "fast_path=open_url mode=finish target=$safeHost")
                    VoiceDebugLog.setParserResult("fast_path=open_url($safeHost)")
                    val launch = openUrl(urlIntent.url)
                    history.add("open_url($safeHost) -> ${launch.resultCode}")
                    if (launch.ok) {
                        activeSession.checklist.firstOrNull()?.id?.let { firstId ->
                            activeSession = activeSession.copy(
                                checklist = ChecklistEngine.applyVerifiedActionResult(
                                    activeSession.checklist, firstId, "open_url", launch.resultCode, note = "Opened $safeHost"
                                )
                            )
                            completedResults.add("Opened $safeHost")
                        }
                        persistSession(screenPkg = AgentConstants.CHROME_PACKAGE, screenSummary = "Opened $safeHost", finished = ChecklistEngine.allDone(activeSession.checklist))
                        addPlainStep(plainSteps, "Opened $safeHost")
                        addFinding(findings, "Opened $safeHost in browser.")
                        completeTaskWithSession(currentCommand, buildLocalReport("Opened $safeHost.", findings, plainSteps, problems), "Opened $safeHost", activeSession, ::persistSession)
                    } else {
                        activeSession.checklist.firstOrNull()?.id?.let { firstId ->
                            activeSession = activeSession.copy(
                                checklist = ChecklistEngine.applyVerifiedActionResult(
                                    activeSession.checklist, firstId, "open_url", launch.resultCode, note = launch.userMessage
                                )
                            )
                        }
                        persistSession(finished = false)
                        addProblem(problems, launch.userMessage)
                        speakIfAllowed(launch.userMessage)
                        completeTaskWithSession(currentCommand, buildLocalReport(launch.userMessage, findings, plainSteps, problems), "Could not open link", activeSession, ::persistSession)
                    }
                    return
                }
                is UrlHelper.PreLoopUrlIntent.OpenAndContinue -> {
                    val safeHost = UrlHelper.safeUrlForLog(urlIntent.url)
                    Log.i(AgentConstants.LOG_TAG, "fast_path=open_url mode=continue target=$safeHost")
                    VoiceDebugLog.setParserResult("fast_path=open_url_continue($safeHost)")
                    val launch = openUrl(urlIntent.url)
                    if (!launch.ok) {
                        history.add("open_url($safeHost) -> ${launch.resultCode} (failed; do NOT type URL in address bar)")
                        addProblem(problems, launch.userMessage)
                        speakIfAllowed(launch.userMessage)
                        persistSession(finished = false)
                        completeTaskWithSession(currentCommand, buildLocalReport(launch.userMessage, findings, plainSteps, problems), "Could not open link", activeSession, ::persistSession)
                        return
                    }
                    history.add("Pre-loop opened $safeHost directly (${launch.resultCode}). The URL is already open in the browser; do not reopen it or type it in the address bar.")
                    addPlainStep(plainSteps, "Opened $safeHost")
                    addFinding(findings, "$safeHost is already open in browser.")
                    completedResults.add("Opened $safeHost")
                    if (activeSession.checklist.size >= 2) {
                        activeSession = activeSession.copy(
                            checklist = ChecklistEngine.applyVerifiedActionResult(
                                activeSession.checklist, activeSession.checklist[0].id, "open_url", launch.resultCode, note = "Opened $safeHost"
                            )
                        )
                    }
                    skipGoHome = true
                    persistSession(screenPkg = AgentConstants.CHROME_PACKAGE, screenSummary = "Opened $safeHost")
                }
                null -> Unit
            }

            // Local fast path: pure "wait Xs" or "open <app>" commands skip Gemini entirely (skip on resume).
            when (val fast = if (skipGoHome || isResumed) null else AppLauncherCache.parseFastCommand(currentCommand)) {
                is AppLauncherCache.FastCommand.Wait -> {
                    val sec = fast.seconds
                    Log.i(AgentConstants.LOG_TAG, "fast_path=wait sec=$sec")
                    VoiceDebugLog.setParserResult("fast_path=wait(${sec}s)")
                    VoiceDebugLog.event("fast_path", "kind=wait sec=$sec")
                    GeminiGate.countdownDelay(sec * 1_000L) { secLeft ->
                        updateStatus("Waiting ${secLeft}s", dotColor = 0xffffb74d.toInt())
                    }
                    addPlainStep(plainSteps, "Waited ${sec}s")
                    VoiceDebugLog.setActionResult("ok:wait(${sec}s)")
                    completeTaskWithSession(currentCommand, buildLocalReport("Waited ${sec} seconds.", findings, plainSteps, problems), "Waited ${sec}s", activeSession, ::persistSession)
                    return
                }
                is AppLauncherCache.FastCommand.OpenApp -> {
                    Log.i(AgentConstants.LOG_TAG, "fast_path=open_app")
                    VoiceDebugLog.setParserResult("fast_path=open_app(${fast.target})")
                    VoiceDebugLog.event("fast_path", "kind=open_app target=\"${fast.target}\"")
                    if (!continueFromCurrent && ax.rootInActiveWindow?.packageName?.toString() == AgentConstants.OWN_PACKAGE) {
                        ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                        waitForPackageLeave(AgentConstants.OWN_PACKAGE, AgentConstants.TAP_TREE_POLL_MAX_MS)
                    }
                    val g = gesture ?: PrnvGesture(ax, screen)
                    val openResult = openApp(fast.target, g)
                    val entry = appCache.resolve(fast.target)
                    val appName = entry?.label ?: fast.target
                    val targetPkg = entry?.packageName ?: fast.target.trim()
                    val fgMatched = ax.currentForegroundPackage().equals(targetPkg, ignoreCase = true)
                    VoiceDebugLog.setActionResult("open_app($appName)->$openResult")
                    VoiceDebugLog.event("open_app_result", "target=\"$appName\" result=$openResult")
                    if (openResult.startsWith("ok")) {
                        activeSession.checklist.firstOrNull()?.id?.let { firstId ->
                            activeSession = activeSession.copy(
                                checklist = ChecklistEngine.applyVerifiedActionResult(
                                    activeSession.checklist, firstId, "open_app", openResult, appForegroundMatched = fgMatched, note = "Opened $appName"
                                )
                            )
                        }
                        if (fgMatched) completedResults.add("Opened $appName")
                        persistSession(screenPkg = targetPkg, screenSummary = "Opened $appName", finished = ChecklistEngine.allDone(activeSession.checklist))
                        addPlainStep(plainSteps, "Opened $appName")
                        addFinding(findings, "$appName is now open.")
                        completeTaskWithSession(currentCommand, buildLocalReport("Opened $appName.", findings, plainSteps, problems), "Opened $appName", activeSession, ::persistSession)
                    } else {
                        val err = "Could not open $appName ($openResult)."
                        activeSession.checklist.firstOrNull()?.id?.let { firstId ->
                            activeSession = activeSession.copy(
                                checklist = ChecklistEngine.applyVerifiedActionResult(
                                    activeSession.checklist, firstId, "open_app", openResult, appForegroundMatched = false, note = err
                                )
                            )
                        }
                        persistSession(finished = false)
                        addProblem(problems, err)
                        completeTaskWithSession(currentCommand, buildLocalReport(err, findings, plainSteps, problems), "Could not open $appName", activeSession, ::persistSession)
                    }
                    return
                }
                null -> {
                    VoiceDebugLog.setParserResult("fast_path=null -> gemini_fallback")
                    VoiceDebugLog.event("fast_path", "kind=null cmd=\"$currentCommand\"")
                }
            }

            // Leave PRNV Agent ONLY when starting fresh (never on follow-up live session commands or after opening a URL).
            if (!continueFromCurrent && !skipGoHome && ax.rootInActiveWindow?.packageName?.toString() == AgentConstants.OWN_PACKAGE) {
                updateStatus("Going to Home screen…")
                ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                waitForPackageLeave(AgentConstants.OWN_PACKAGE, AgentConstants.TAP_TREE_POLL_MAX_MS)
                delay(AgentConstants.START_SETTLE_MS)
            }

            val startStep = (activeSession.usedSteps + 1).coerceAtLeast(1)
            for (step in startStep..AgentConstants.MAX_STEPS) {
                if (!serviceScope.isActive || active !== this) return
                screen.set(ax.getSystemService(WindowManager::class.java)!!.maximumWindowMetrics.bounds)
                activeSession = activeSession.copy(usedSteps = step)

                val tree = ax.dumpTreeSummary()
                lastTree = tree
                val screenTexts = tree.nodes.mapNotNull { it.label().takeIf { l -> l.isNotBlank() } }
                val payPageDecision = AgentSafety.evaluatePaymentPage(
                    screenPackage = tree.currentPackage,
                    screenTexts = screenTexts,
                    userCommand = currentCommand,
                    canGoBackSafely = !backedOutOfPaymentPage
                )
                if (payPageDecision.action != AgentSafety.PaymentPageAction.ALLOW) {
                    val didGoBack = if (payPageDecision.action == AgentSafety.PaymentPageAction.STOP_AND_BACK) {
                        backedOutOfPaymentPage = true
                        val okBack = ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        if (okBack) waitForTreeChange(tree.treeHash)
                        okBack
                    } else false
                    val activeId = ChecklistEngine.currentActiveStep(activeSession.checklist)?.id
                    if (activeId != null) {
                        activeSession = activeSession.copy(
                            checklist = ChecklistEngine.markStepBlocked(activeSession.checklist, activeId, "Payment/trial page blocked")
                        )
                    }
                    val backSuffix = if (didGoBack) " Went back once." else ""
                    val msg = "${payPageDecision.reason} Stopped tapping for your safety.$backSuffix"
                    Log.w(AgentConstants.LOG_TAG, "payment_page_blocked back=$didGoBack")
                    addProblem(problems, msg)
                    speakIfAllowed("Stopped because an unexpected payment or subscription page appeared.")
                    completeTaskWithSession(
                        currentCommand,
                        buildLocalReport(msg, findings, plainSteps, problems),
                        "Stopped (payment page)",
                        activeSession,
                        ::persistSession
                    )
                    return
                }
                val inTerminal = tree.currentPackage in AgentConstants.TERMINAL_PACKAGES
                val treeUnchanged = lastTreeHash != null && tree.treeHash == lastTreeHash
                if (!treeUnchanged) {
                    unchangedLocalWaits = 0
                    notifiedUnchangedHash = null
                }

                val terminalReadable = if (inTerminal) {
                    ScreenshotPolicy.isTerminalOutputReadable(
                        nodeTexts = tree.nodes.map { it.label() },
                        isSparse = tree.isSparse
                    )
                } else {
                    true
                }

                val shotDecision = ScreenshotPolicy.decideScreenshot(
                    ScreenshotPolicy.ScreenshotInput(
                        treeHash = tree.treeHash,
                        isSparse = tree.isSparse,
                        inTerminal = inTerminal,
                        terminalReadable = terminalReadable,
                        modelRequestedScreenshot = modelRequestedScreenshot,
                        forceScreenshotNext = forceScreenshotNext,
                        imagedTreeHashes = imagedTreeHashes
                    )
                )
                modelRequestedScreenshot = false
                forceScreenshotNext = false

                val unchangedDecision = ScreenshotPolicy.decideUnchangedScreen(
                    ScreenshotPolicy.UnchangedScreenInput(
                        treeUnchanged = treeUnchanged,
                        hadActionLastStep = hadActionLastStep,
                        lastActionWasWait = lastActionWasWait,
                        hasLoopDirective = pendingLoopDirective.isNotBlank(),
                        hasUserReply = hasUserReply,
                        needsScreenshotAllowed = shotDecision.shouldCapture,
                        localWaitCount = unchangedLocalWaits,
                        maxLocalWaits = AgentConstants.UNCHANGED_MAX_LOCAL_WAITS,
                        alreadyNotifiedUnchangedHash = notifiedUnchangedHash,
                        currentTreeHash = tree.treeHash
                    )
                )

                if (unchangedDecision == ScreenshotPolicy.UnchangedScreenAction.WAIT_LOCALLY_FIRST) {
                    unchangedLocalWaits++
                    val localLog = "step=$step mode=local reason=unchanged_wait wait=$unchangedLocalWaits/${AgentConstants.UNCHANGED_MAX_LOCAL_WAITS} imgKb=0 calls=${gate.apiCallsCount()}"
                    Log.i(AgentConstants.LOG_TAG, localLog)
                    VoiceDebugLog.event("step_obs", localLog)
                    updateStatus("Step $step/${AgentConstants.MAX_STEPS}: waiting for screen update…")
                    delay(AgentConstants.UNCHANGED_LOCAL_WAIT_MS)
                    continue
                }

                if (unchangedDecision == ScreenshotPolicy.UnchangedScreenAction.STOP_STUCK) {
                    val stuckMsg = "Stopped: screen did not change after waiting and retrying with no new progress."
                    val stopLog = "step=$step mode=local reason=unchanged_stop imgKb=0 calls=${gate.apiCallsCount()}"
                    Log.i(AgentConstants.LOG_TAG, stopLog)
                    VoiceDebugLog.event("step_obs", stopLog)
                    addProblem(problems, stuckMsg)
                    completeTask(currentCommand, buildLocalReport(stuckMsg, findings, plainSteps, problems), "Stopped (screen stuck)")
                    return
                }

                val noEffectNote = if (unchangedDecision == ScreenshotPolicy.UnchangedScreenAction.CALL_AI_NO_EFFECT) {
                    notifiedUnchangedHash = tree.treeHash
                    "NO EFFECT: Screen did not change after the previous action and local waits. Do NOT repeat the same action. Choose a different element, press back, or call done and report what is stuck."
                } else ""
                hasUserReply = false

                var screenshotBase64: String? = null
                var shotSizeBytes = 0
                val shotReason = if (shotDecision.shouldCapture) shotDecision.reason else ScreenshotPolicy.ScreenshotReason.NONE
                if (shotDecision.shouldCapture) {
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
                            shotSizeBytes = shot.sizeBytes
                            lastScreenshot = shot.base64Jpeg
                            lastScreenshotTreeHash = tree.treeHash
                            lastScreenshotBytes = shot.sizeBytes
                            lastScreenshotWidth = shot.width
                            lastScreenshotHeight = shot.height
                            imagedTreeHashes.add(tree.treeHash)
                            if (shot.isMostlyBlack) {
                                addProblem(problems, "Android blocked screenshot (secure/black window).")
                                addFinding(findings, "Current screen produced a black/secure screenshot.")
                            }
                        }
                        is PrnvWindows.ScreenshotOutcome.Error -> {
                            addProblem(problems, shot.message)
                            val errLog = "step=$step mode=local reason=screenshot_error imgKb=0 calls=${gate.apiCallsCount()}"
                            Log.i(AgentConstants.LOG_TAG, errLog)
                            VoiceDebugLog.event("step_obs", errLog)
                            if (tree.isSparse) {
                                completeTask(
                                    currentCommand,
                                    buildLocalReport("Could not observe screen.", findings, plainSteps, problems),
                                    "Screenshot failed"
                                )
                                return
                            }
                        }
                    }
                }

                lastTreeHash = tree.treeHash
                val modeTag = if (screenshotBase64 != null) "tree+image" else "tree"
                val imgKb = if (screenshotBase64 != null) (shotSizeBytes + 1023) / 1024 else 0
                val reasonTag = if (shotDecision.suppressedDuplicate) "suppressed_duplicate" else shotReason.name.lowercase()
                updateStatus("Step $step/${AgentConstants.MAX_STEPS} (${gate.activeProviderLabel()}): thinking ($modeTag)…")

                val baseSessionContext = if (isVoiceSession || VoiceStateMachine.shouldContinueFromCurrentScreen()) {
                    VoiceStateMachine.formatSessionContext(tree.currentPackage)
                } else ""
                val checklistContext = ContextSummaryBuilder.build(activeSession)
                val goalLooksVisible = ChecklistEngine.isGoalAlreadyVisibleOnScreen(
                    goal = currentCommand,
                    screenTexts = screenTexts,
                    findings = findings,
                    currentPackage = tree.currentPackage
                )
                val sessionContext = buildString {
                    if (checklistContext.isNotBlank()) appendLine(checklistContext)
                    if (baseSessionContext.isNotBlank()) appendLine(baseSessionContext)
                    if (goalLooksVisible) {
                        appendLine("GOAL EVIDENCE VISIBLE: Screen evidence appears to match the user's goal. If the requested result is already visible, call done immediately and report it; do NOT tap again to confirm.")
                    }
                    if (pendingLoopDirective.isNotBlank()) {
                        append(pendingLoopDirective)
                    } else if (noEffectNote.isNotBlank()) {
                        append(noEffectNote)
                    }
                }.trim()
                pendingLoopDirective = ""
                val screenSummary = SessionRedactor.redactText(
                    tree.nodes.take(4).mapNotNull { it.label().takeIf { l -> l.isNotBlank() }?.take(28) }.joinToString(" | "),
                    AgentConstants.SESSION_SCREEN_SUMMARY_MAX_CHARS
                )
                persistSession(screenPkg = tree.currentPackage, screenSummary = screenSummary)

                val outcome = gate.callTurn(
                    providers = buildProviderList(),
                    command = currentCommand,
                    screenshotBase64 = screenshotBase64,
                    treeSummary = tree.summaryJson,
                    previousActions = history.takeLast(AgentConstants.MAX_HISTORY_ITEMS),
                    findings = ReportSanitizer.capFindings(findings),
                    step = step,
                    maxSteps = AgentConstants.MAX_STEPS,
                    sessionContext = sessionContext,
                    onSlotStateChanged = { updated ->
                        vaultStorage.applyRuntimeSlotState(updated)
                    }
                ) { waitStatus ->
                    updateStatus(waitStatus, dotColor = 0xffffb74d.toInt())
                }
                activeSlotLabelFlow.value = gate.activeProviderLabel()
                val stepLog = "step=$step slot=${gate.activeProviderLabel()} mode=$modeTag reason=$reasonTag imgKb=$imgKb calls=${gate.apiCallsCount()}"
                Log.i(AgentConstants.LOG_TAG, stepLog)
                VoiceDebugLog.event("step_obs", stepLog)

                if (!serviceScope.isActive || active !== this) return

                when (outcome) {
                    is GeminiClient.Outcome.Error -> {
                        val errMsg = ApiKeyRedactor.redact(
                            when {
                                outcome.message.startsWith("All API key slots exhausted.") -> outcome.message
                                outcome.kind == GeminiClient.ErrorKind.QUOTA_DAILY -> outcome.message.ifBlank { getString(R.string.error_daily_quota) }
                                outcome.kind == GeminiClient.ErrorKind.MODEL_NOT_FOUND -> getString(R.string.error_model_unavailable)
                                outcome.kind == GeminiClient.ErrorKind.NO_KEY -> getString(R.string.error_no_key)
                                outcome.kind == GeminiClient.ErrorKind.WRONG_KEY -> "${getString(R.string.error_wrong_key)} (${outcome.message})"
                                outcome.kind == GeminiClient.ErrorKind.NO_INTERNET -> "${getString(R.string.error_no_internet)} (${outcome.message})"
                                else -> outcome.message
                            }
                        )
                        addProblem(problems, errMsg)
                        speakIfAllowed(errMsg)
                        // Keep session resumable when API slots are exhausted or errored.
                        completeTaskWithSession(
                            currentCommand,
                            buildLocalReport(errMsg, findings, plainSteps, problems),
                            if (outcome.message.startsWith("All API key slots exhausted.")) "All keys exhausted" else errMsg,
                            activeSession,
                            ::persistSession
                        )
                        return
                    }
                    is GeminiClient.Outcome.ReportOk -> Unit
                    is GeminiClient.Outcome.Ok -> {
                        val response = outcome.response
                        response.findings.forEach { addFinding(findings, it) }
                        if (response.needsScreenshot) modelRequestedScreenshot = true

                        if (response.subSteps.isNotEmpty()) {
                            activeSession = activeSession.copy(
                                checklist = ChecklistEngine.applyModelSubSteps(activeSession.checklist, response.subSteps)
                            )
                            persistSession()
                        }

                        val actions = response.actions
                        val expectedPkg = tree.currentPackage
                        val shouldHideOnce = actions.any { it.type in setOf("tap", "swipe", "send") }

                        val batchOutcome = executeBatch(
                            step = step,
                            command = currentCommand,
                            providers = providers,
                            actions = actions,
                            topReport = response.report,
                            tree = tree,
                            expectedPkg = expectedPkg,
                            lastScreenshot = lastScreenshot,
                            lastScreenshotTreeHash = lastScreenshotTreeHash,
                            lastScreenshotBytes = lastScreenshotBytes,
                            screenshotWidth = lastScreenshotWidth,
                            screenshotHeight = lastScreenshotHeight,
                            blockedTapKeys = blockedTapKeys,
                            findings = findings,
                            history = history,
                            plainSteps = plainSteps,
                            problems = problems,
                            hideOnceForBatch = shouldHideOnce,
                            loopGuard = loopGuard,
                            getSession = { activeSession },
                            updateSession = { updated, finished ->
                                activeSession = updated
                                persistSession(screenPkg = lastTree.currentPackage, finished = finished)
                            },
                            addCompletedResult = { note -> completedResults.add(note) }
                        )
                        if (batchOutcome.updatedCommand != null) {
                            currentCommand = batchOutcome.updatedCommand
                            hasUserReply = true
                        }
                        if (batchOutcome.forceScreenshotNext) {
                            forceScreenshotNext = true
                        }
                        if (batchOutcome.loopDirective.isNotBlank()) {
                            pendingLoopDirective = batchOutcome.loopDirective
                        }
                        hadActionLastStep = batchOutcome.didExecuteAction
                        lastActionWasWait = batchOutcome.lastActionWasWait
                        if (batchOutcome.stopLoop) return
                    }
                }
            }

            addProblem(problems, getString(R.string.status_max_steps))
            if (!ChecklistEngine.allDone(activeSession.checklist)) {
                addProblem(problems, "Remaining: ${ChecklistEngine.remainingSummary(activeSession.checklist)}")
            }
            val maxStepsReport = maybeEnhanceReport(
                providers = providers,
                command = currentCommand,
                draft = buildLocalReport(getString(R.string.status_max_steps), findings, plainSteps, problems),
                findings = findings,
                plainSteps = plainSteps,
                lastTree = lastTree,
                lastScreenshot = lastScreenshot,
                lastScreenshotTreeHash = lastScreenshotTreeHash,
                lastScreenshotBytes = lastScreenshotBytes
            )
            completeTaskWithSession(currentCommand, maxStepsReport, getString(R.string.status_max_steps), activeSession, ::persistSession)
        } catch (_: CancellationException) {
            // Normal stop requested by user or stop word.
        } catch (e: RuntimeException) {
            Log.w(AgentConstants.LOG_TAG, "Loop error: ${e.javaClass.simpleName}")
            val err = "Agent error: ${e.message ?: e.javaClass.simpleName}"
            addProblem(problems, err)
            speakIfAllowed(err)
            completeTaskWithSession(currentCommand, buildLocalReport("Stopped due to unexpected error.", findings, plainSteps, problems), "Agent error", activeSession, ::persistSession)
        }
    }

    private data class BatchOutcome(
        val stopLoop: Boolean,
        val updatedCommand: String? = null,
        val forceScreenshotNext: Boolean = false,
        val loopDirective: String = "",
        val didExecuteAction: Boolean = false,
        val lastActionWasWait: Boolean = false
    )

    private suspend fun executeBatch(
        step: Int,
        command: String,
        providers: List<GeminiGate.ProviderConfig>,
        actions: List<GeminiClient.Action>,
        topReport: String,
        tree: PrnvWindows.TreeSnapshot,
        expectedPkg: String,
        lastScreenshot: String?,
        lastScreenshotTreeHash: Int?,
        lastScreenshotBytes: Int,
        screenshotWidth: Int,
        screenshotHeight: Int,
        blockedTapKeys: MutableSet<String>,
        findings: MutableList<String>,
        history: MutableList<String>,
        plainSteps: MutableList<String>,
        problems: MutableList<String>,
        hideOnceForBatch: Boolean,
        loopGuard: AgentLoopGuard,
        getSession: () -> SavedSession,
        updateSession: (SavedSession, Boolean) -> Unit,
        addCompletedResult: (String) -> Unit
    ): BatchOutcome {
        var overlaysHidden = false
        var forceScreenshotNext = false
        var executedAny = false
        try {
            if (hideOnceForBatch) {
                controls?.setHiddenForCapture(true)
                edgeControls?.setHiddenForCapture(true)
                overlaysHidden = true
                delay(AgentConstants.OVERLAY_HIDE_SETTLE_MS)
            }

            for ((idx, action) in actions.withIndex()) {
                if (!serviceScope.isActive || active !== this) return BatchOutcome(true)

                val liveTree = if (idx == 0) tree else ax.dumpTreeSummary()
                if (idx > 0 && expectedPkg.isNotBlank() && liveTree.currentPackage.isNotBlank() && liveTree.currentPackage != expectedPkg) {
                    history.add("batch_aborted(foreground_app_changed)")
                    return BatchOutcome(false, didExecuteAction = executedAny)
                }

                if (action.type == "done") {
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false
                    val sessionNow = getSession()
                    val draft = topReport.ifBlank { action.reason }
                    val doneScreenTexts = liveTree.nodes.mapNotNull { it.label().takeIf { l -> l.isNotBlank() } }
                    val recon = ChecklistEngine.reconcileRemainingStepsForFinish(
                        steps = sessionNow.checklist,
                        screenTexts = doneScreenTexts,
                        findings = findings,
                        goalText = command,
                        currentPackage = liveTree.currentPackage,
                        reportText = draft
                    )
                    val reconciledSession = if (recon.markedDoneIds.isNotEmpty()) {
                        Log.i(AgentConstants.LOG_TAG, "finish_reconciled doneIds=${recon.markedDoneIds.joinToString(",")}")
                        sessionNow.copy(checklist = recon.steps)
                    } else {
                        sessionNow
                    }
                    val allStepsDone = recon.allSatisfied
                    if (!allStepsDone) {
                        addProblem(problems, "Model stopped before every checklist step was verified. Remaining: ${ChecklistEngine.remainingSummary(reconciledSession.checklist)}")
                    }
                    val finalReport = maybeEnhanceReport(
                        providers = providers,
                        command = command,
                        draft = draft.ifBlank { buildLocalReport(if (allStepsDone) "Completed." else "Stopped with unverified steps remaining.", findings, plainSteps, problems) },
                        findings = findings,
                        plainSteps = plainSteps,
                        lastTree = tree,
                        lastScreenshot = lastScreenshot,
                        lastScreenshotTreeHash = lastScreenshotTreeHash,
                        lastScreenshotBytes = lastScreenshotBytes
                    )
                    updateSession(reconciledSession, allStepsDone)
                    completeTask(command, ReportSanitizer.sanitizeReport(finalReport), if (allStepsDone) "Task finished" else "Stopped (incomplete)")
                    return BatchOutcome(true)
                }

                if (action.type == "ask_user") {
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false
                    val q = action.question.ifBlank { action.reason }.ifBlank { "What would you like me to do next?" }
                    val answer = askUserForReply(q)
                    if (answer.isNullOrBlank()) {
                        addProblem(problems, "No answer received for question: $q")
                        completeTask(
                            command,
                            buildLocalReport("Paused: no answer received.", findings, plainSteps, problems),
                            "No answer received"
                        )
                        return BatchOutcome(true)
                    }
                    history.add("ask_user -> answered")
                    addPlainStep(plainSteps, "User answered question")
                    addFinding(findings, "User replied: $answer")
                    return BatchOutcome(false, updatedCommand = "$command\nUser clarification: $answer")
                }

                // Strict Update 4 step_id validation: reject missing/unknown/DONE/BLOCKED steps before executing.
                val preCheckSession = getSession()
                val stepValidation = ChecklistEngine.validateModelStepId(preCheckSession.checklist, action.stepId)
                if (stepValidation is ChecklistEngine.StepValidation.Rejected) {
                    val rejectedCount = preCheckSession.rejectedModelActions + 1
                    val updatedRejected = preCheckSession.copy(rejectedModelActions = rejectedCount)
                    updateSession(updatedRejected, false)
                    Log.w(
                        AgentConstants.LOG_TAG,
                        "step_rejected reason=${stepValidation.reason} count=$rejectedCount/${AgentConstants.CHECKLIST_MAX_REJECTED_ACTIONS}"
                    )
                    history.add("STEP_REJECTED(${stepValidation.reason}) $rejectedCount/${AgentConstants.CHECKLIST_MAX_REJECTED_ACTIONS}")
                    if (rejectedCount >= AgentConstants.CHECKLIST_MAX_REJECTED_ACTIONS) {
                        restoreOverlaysIfHidden(overlaysHidden)
                        overlaysHidden = false
                        val stopMsg = "Stopped: model returned $rejectedCount invalid or already-done step_id actions (${stepValidation.safeDetail}). Remaining: ${ChecklistEngine.remainingSummary(updatedRejected.checklist)}"
                        addProblem(problems, stopMsg)
                        completeTask(command, buildLocalReport(stopMsg, findings, plainSteps, problems), "Stopped (invalid step)")
                        return BatchOutcome(true)
                    }
                    val activeId = ChecklistEngine.currentActiveStep(updatedRejected.checklist)?.id ?: "none"
                    val directive = "STEP GUARD: ${stepValidation.safeDetail}. Do NOT repeat DONE or BLOCKED steps. Set \"step_id\" to \"$activeId\"."
                    return BatchOutcome(false, loopDirective = directive, didExecuteAction = executedAny)
                }
                val validatedStepId = (stepValidation as ChecklistEngine.StepValidation.Allowed).step.id

                if (action.type == "wait") {
                    when (val loopCheck = loopGuard.checkAndRecord(liveTree.treeHash, action, null, null)) {
                        is AgentLoopGuard.CheckResult.Block -> {
                            restoreOverlaysIfHidden(overlaysHidden)
                            overlaysHidden = false
                            return handleLoopBlock(command, loopCheck, loopGuard, history, findings, plainSteps, problems)
                        }
                        AgentLoopGuard.CheckResult.Allow -> Unit
                    }
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false
                    val clampedSec = action.waitSeconds.coerceIn(
                        AgentConstants.WAIT_MIN_SECONDS,
                        AgentConstants.WAIT_MAX_SECONDS
                    )
                    GeminiGate.countdownDelay(clampedSec * 1_000L) { secLeft ->
                        updateStatus("Waiting ${secLeft}s", dotColor = 0xffffb74d.toInt())
                    }
                    history.add("${action.summary()} -> ok")
                    addPlainStep(plainSteps, "Waited ${clampedSec}s")
                    return BatchOutcome(false, didExecuteAction = executedAny, lastActionWasWait = true)
                }

                val targetNode = resolveTargetNode(action, liveTree, screenshotWidth, screenshotHeight)
                val tapPixels = resolveTapPixels(action, targetNode, screenshotWidth, screenshotHeight)
                val screenArea = screen.width().toLong() * screen.height().toLong()
                val safetyNodeText = if (action.type == "tap" || action.type == "send") {
                    liveTree.collectSafetyLabelsAt(
                        target = targetNode,
                        xPx = tapPixels?.first ?: -1,
                        yPx = tapPixels?.second ?: -1,
                        screenArea = screenArea
                    )
                } else {
                    targetNode?.text
                }
                if (action.type == "tap" || action.type == "send") {
                    val liveTexts = liveTree.nodes.mapNotNull { it.label().takeIf { l -> l.isNotBlank() } }
                    val payGuard = AgentSafety.evaluatePaymentPage(
                        screenPackage = liveTree.currentPackage,
                        screenTexts = liveTexts,
                        userCommand = command,
                        canGoBackSafely = idx == 0
                    )
                    if (payGuard.action != AgentSafety.PaymentPageAction.ALLOW) {
                        restoreOverlaysIfHidden(overlaysHidden)
                        overlaysHidden = false
                        val wentBack = if (payGuard.action == AgentSafety.PaymentPageAction.STOP_AND_BACK) {
                            val okBack = ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            if (okBack) waitForTreeChange(liveTree.treeHash)
                            okBack
                        } else false
                        val blocked = getSession().let { s ->
                            s.copy(checklist = ChecklistEngine.markStepBlocked(s.checklist, validatedStepId, "Payment/trial page blocked"))
                        }
                        updateSession(blocked, false)
                        val msg = "${payGuard.reason} Stopped tapping for your safety.${if (wentBack) " Went back once." else ""}"
                        addProblem(problems, msg)
                        speakIfAllowed("Stopped because an unexpected payment or subscription page appeared.")
                        history.add("${action.summary()} -> payment_page_blocked")
                        completeTask(command, buildLocalReport(msg, findings, plainSteps, problems), "Stopped (payment page)")
                        return BatchOutcome(true)
                    }
                }
                val confirm = AgentSafety.classifyAction(
                    action = action,
                    currentPackage = liveTree.currentPackage,
                    targetNodeText = safetyNodeText,
                    targetNodeDesc = targetNode?.desc
                )
                if (confirm != null) {
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false

                    if (confirm.hardBlock) {
                        val blocked = getSession().let { s ->
                            s.copy(checklist = ChecklistEngine.markStepBlocked(s.checklist, validatedStepId, confirm.title))
                        }
                        updateSession(blocked, false)
                        addProblem(problems, confirm.body)
                        speakIfAllowed(confirm.body)
                        history.add("${action.summary()} -> safety_blocked")
                        completeTask(command, buildLocalReport(confirm.body, findings, plainSteps, problems), confirm.title)
                        return BatchOutcome(true)
                    }

                    val approved = requestVoiceAndTapConfirmation(confirm)
                    if (!approved) {
                        val declined = getSession().let { s ->
                            s.copy(checklist = ChecklistEngine.markStepBlocked(s.checklist, validatedStepId, "User declined: ${confirm.title}"))
                        }
                        updateSession(declined, false)
                        val declinedMsg = "User declined or timed out: ${confirm.title}"
                        history.add("${action.summary()} -> declined")
                        addPlainStep(plainSteps, "Cancelled: ${confirm.title}")
                        addProblem(problems, declinedMsg)
                        completeTask(command, buildLocalReport(declinedMsg, findings, plainSteps, problems), "Action cancelled")
                        return BatchOutcome(true)
                    }
                    if (action.type in setOf("tap", "swipe", "send")) {
                        controls?.setHiddenForCapture(true)
                        edgeControls?.setHiddenForCapture(true)
                        overlaysHidden = true
                        delay(AgentConstants.OVERLAY_HIDE_SETTLE_MS)
                    }
                }

                when (val loopCheck = loopGuard.checkAndRecord(liveTree.treeHash, action, targetNode, tapPixels)) {
                    is AgentLoopGuard.CheckResult.Block -> {
                        restoreOverlaysIfHidden(overlaysHidden)
                        overlaysHidden = false
                        return handleLoopBlock(command, loopCheck, loopGuard, history, findings, plainSteps, problems)
                    }
                    AgentLoopGuard.CheckResult.Allow -> Unit
                }

                val liveLabel = describeAction(action, targetNode)
                updateStatus(liveLabel)
                // Crash safety (Update 4): persist ATTEMPTING BEFORE executing any side-effect or device action.
                val isSideEffect = ChecklistEngine.isSideEffectAction(
                    actionType = action.type,
                    label = targetNode?.label().orEmpty(),
                    desc = targetNode?.desc.orEmpty(),
                    viewId = targetNode?.viewId.orEmpty(),
                    isToggleable = targetNode?.toNodeInfo()?.isToggleable() == true
                )
                val attemptingSession = getSession().let { s ->
                    s.copy(checklist = ChecklistEngine.markAttempting(s.checklist, validatedStepId, isSideEffect))
                }
                updateSession(attemptingSession, false)
                Log.i(AgentConstants.LOG_TAG, "step=$step action=${action.type} batch=${idx + 1}/${actions.size} stepId=$validatedStepId sideEffect=$isSideEffect")

                val actionOutcome = executeSingleAction(
                    step = step,
                    action = action,
                    liveTree = liveTree,
                    targetNode = targetNode,
                    screenshotWidth = screenshotWidth,
                    screenshotHeight = screenshotHeight,
                    loopGuard = loopGuard,
                    blockedTapKeys = blockedTapKeys,
                    problems = problems
                )
                val result = actionOutcome.result
                executedAny = true
                history.add("${action.summary()} -> $result")
                if (result.startsWith("ok")) addPlainStep(plainSteps, liveLabel)
                if (action.type == "open_url") forceScreenshotNext = true

                // Wait for swipe tree change before evaluating evidence.
                val swipeTreeChanged = if (action.type == "swipe" && result == "ok" && idx == actions.lastIndex) {
                    waitForTreeChange(liveTree.treeHash)
                } else false

                val appFgMatched = if (action.type == "open_app" && result.startsWith("ok")) {
                    val targetPkg = appCache.resolve(action.pkg)?.packageName ?: action.pkg.trim()
                    ax.currentForegroundPackage().equals(targetPkg, ignoreCase = true)
                } else false

                val postSession = getSession().let { s ->
                    val nextChecklist = ChecklistEngine.applyVerifiedActionResult(
                        steps = s.checklist,
                        stepId = validatedStepId,
                        actionType = action.type,
                        resultCode = result,
                        verifyResult = actionOutcome.verifyResult,
                        appForegroundMatched = appFgMatched,
                        swipeTreeChanged = swipeTreeChanged,
                        note = liveLabel
                    )
                    val updatedStep = nextChecklist.firstOrNull { it.id == validatedStepId }
                    if (updatedStep != null) {
                        Log.i(
                            AgentConstants.LOG_TAG,
                            "step_status ${SessionRedactor.safeLogStep(updatedStep.id, updatedStep.title, updatedStep.status, updatedStep.note)}"
                        )
                        if (updatedStep.status == StepStatus.DONE) {
                            addCompletedResult("${updatedStep.id}: ${updatedStep.title}")
                        }
                    }
                    s.copy(checklist = nextChecklist)
                }
                updateSession(postSession, false)

                if (result.startsWith("safety_blocked")) {
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false
                    val blockedLabel = result.substringAfter(':', missingDelimiterValue = "").ifBlank { "this button" }
                    val msg = "Blocked \"$blockedLabel\" for your safety. Please tap it manually if you want to proceed."
                    addProblem(problems, msg)
                    speakIfAllowed(msg)
                    completeTask(command, buildLocalReport(msg, findings, plainSteps, problems), "Manual tap required")
                    return BatchOutcome(true)
                }

                if (result == "sensitive_blocked") {
                    restoreOverlaysIfHidden(overlaysHidden)
                    overlaysHidden = false
                    addProblem(problems, getString(R.string.error_sensitive_field))
                    speakIfAllowed(getString(R.string.error_sensitive_field))
                    completeTask(command, buildLocalReport(getString(R.string.error_sensitive_field), findings, plainSteps, problems), getString(R.string.error_sensitive_field))
                    return BatchOutcome(true)
                }

                val tapAbort = action.type == "tap" && TapPolicy.shouldAbortBatchAfterTap(result, actionOutcome.verifyResult)
                if (tapAbort) {
                    val safeNote = result.substringAfter(':', missingDelimiterValue = result)
                    if (result.startsWith("tap_loading_timeout")) {
                        addProblem(problems, "Timed out waiting for the page or reply to finish loading.")
                    } else if (result.startsWith("tap_unchanged")) {
                        addProblem(problems, "Tap had no effect after retry; element blocked for this task.")
                    } else if (result.startsWith("target_unverified")) {
                        addProblem(problems, "Refused uncertain tap ($safeNote).")
                    }
                    return BatchOutcome(false, forceScreenshotNext = forceScreenshotNext, didExecuteAction = executedAny)
                }

                val abortBatch = result.startsWith("target_not_found") ||
                    result.startsWith("type_failed") ||
                    result.startsWith("terminal_failed") ||
                    result.startsWith("open_app_failed") ||
                    result.startsWith("open_url_failed") ||
                    result.startsWith("open_url_rejected") ||
                    result.startsWith("swipe_failed") ||
                    action.type in setOf("open_app", "open_url", "terminal_type", "send", "back", "home")

                if (abortBatch) {
                    if (action.type in setOf("back", "home") && result.startsWith("ok")) {
                        waitForTreeChange(liveTree.treeHash)
                    }
                    return BatchOutcome(false, forceScreenshotNext = forceScreenshotNext, didExecuteAction = executedAny)
                }

                if (idx < actions.lastIndex) {
                    delay(AgentConstants.BATCH_ACTION_SETTLE_MS)
                }
            }
        } finally {
            restoreOverlaysIfHidden(overlaysHidden)
        }
        return BatchOutcome(false, forceScreenshotNext = forceScreenshotNext, didExecuteAction = executedAny)
    }

    /** Feature 4: asks a question with 0 API calls, speaks if voiceQuestionsEnabled, accepts voice or typed answer. */
    private suspend fun askUserForReply(question: String): String? {
        VoiceStateMachine.transitionTo(VoiceStateMachine.State.ASKING)
        VoiceStateMachine.setPendingQuestion(VoiceStateMachine.PendingQuestion(question, isConfirmation = false))
        updateStatus("Asking: $question", dotColor = 0xffffb74d.toInt())

        val answerDeferred = CompletableDeferred<String?>()
        activeAskAnswer = answerDeferred

        val voiceJob = serviceScope.launch {
            if (config.voiceQuestionsEnabled &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) {
                voiceController.stopListening()
                speaker.speakAndWait(question, config.ttsVoiceName)
                if (!answerDeferred.isCompleted && voiceController.isAvailable()) {
                    val res = listenOnce(AgentConstants.ASK_USER_TIMEOUT_MS)
                    if (!answerDeferred.isCompleted) {
                        when (res) {
                            is ListenResult.Spoken -> answerDeferred.complete(res.text)
                            is ListenResult.Timeout -> answerDeferred.complete(null)
                            else -> answerDeferred.complete(null)
                        }
                    }
                }
            }
        }

        return try {
            withTimeoutOrNull(AgentConstants.ASK_USER_TIMEOUT_MS) { answerDeferred.await() }
        } finally {
            voiceJob.cancel()
            activeAskAnswer = null
            VoiceStateMachine.setPendingQuestion(null)
            VoiceStateMachine.transitionTo(VoiceStateMachine.State.TASK_RUNNING)
            if (isVoiceSession) startParallelTaskListener()
        }
    }

    /** Accepts EITHER tap on confirm card OR voice Yes/No (retries once if unclear; 20 s timeout = No). */
    private suspend fun requestVoiceAndTapConfirmation(confirm: AgentSafety.ConfirmationRequest): Boolean {
        VoiceStateMachine.transitionTo(VoiceStateMachine.State.CONFIRMING)
        VoiceStateMachine.setPendingQuestion(VoiceStateMachine.PendingQuestion("${confirm.title} ${confirm.body}", isConfirmation = true))
        val deferred = CompletableDeferred<Boolean?>()
        activeConfirmAnswer = deferred

        val cardJob = serviceScope.launch {
            val tapAnswer = edgeControls?.requestConfirmation(
                title = confirm.title,
                body = confirm.body,
                timeoutMs = AgentConstants.CONFIRM_VOICE_TIMEOUT_MS,
                onCountdownUpdate = { countdown ->
                    getSystemService(NotificationManager::class.java)
                        ?.notify(NOTIFICATION_ID, buildNotification("${confirm.title} ($countdown)"))
                }
            ) ?: false
            if (!deferred.isCompleted) deferred.complete(tapAnswer)
        }

        val voiceJob = serviceScope.launch {
            if (config.voiceQuestionsEnabled &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            ) {
                voiceController.stopListening()
                val prompt = "${confirm.title} Say yes or no."
                speaker.speakAndWait(prompt, config.ttsVoiceName)
                var attempts = 0
                while (!deferred.isCompleted && attempts < 2 && voiceController.isAvailable()) {
                    attempts++
                    val res = listenOnce(AgentConstants.CONFIRM_VOICE_TIMEOUT_MS)
                    if (deferred.isCompleted) break
                    if (res is ListenResult.Spoken) {
                        when (VoiceController.classifyYesNo(res.text)) {
                            VoiceController.YesNo.YES -> {
                                deferred.complete(true)
                                edgeControls?.answerConfirmationExternally(true)
                                break
                            }
                            VoiceController.YesNo.NO -> {
                                deferred.complete(false)
                                edgeControls?.answerConfirmationExternally(false)
                                break
                            }
                            VoiceController.YesNo.UNCLEAR -> {
                                if (attempts == 1) {
                                    speaker.speakAndWait("Please say yes or no.", config.ttsVoiceName)
                                }
                            }
                        }
                    } else if (res is ListenResult.Timeout) {
                        break
                    }
                }
            }
        }

        val approved = try {
            withTimeoutOrNull(AgentConstants.CONFIRM_VOICE_TIMEOUT_MS) { deferred.await() } ?: false
        } finally {
            voiceJob.cancel()
            cardJob.cancel()
            activeConfirmAnswer = null
            VoiceStateMachine.setPendingQuestion(null)
            VoiceStateMachine.transitionTo(VoiceStateMachine.State.TASK_RUNNING)
            if (isVoiceSession) startParallelTaskListener()
        }
        return approved
    }

    private fun restoreOverlaysIfHidden(wasHidden: Boolean) {
        if (wasHidden) {
            controls?.setHiddenForCapture(false)
            edgeControls?.setHiddenForCapture(false)
        }
    }

    private fun handleLoopBlock(
        command: String,
        block: AgentLoopGuard.CheckResult.Block,
        loopGuard: AgentLoopGuard,
        history: MutableList<String>,
        findings: MutableList<String>,
        plainSteps: MutableList<String>,
        problems: MutableList<String>
    ): BatchOutcome {
        val entry = "LOOP_BLOCKED(${block.safeDescription}) on unchanged screen (already executed ${block.executionCount} times; block ${block.totalBlocks}/${AgentConstants.LOOP_MAX_BLOCKED_ATTEMPTS}). Rest of batch skipped. Choose a DIFFERENT element, call back, or call done and report what is stuck."
        history.add(entry)
        Log.i(AgentConstants.LOG_TAG, "loop_blocked count=${block.executionCount} totalBlocks=${block.totalBlocks}")
        if (block.shouldStop) {
            val stuckMsg = "Stopped: agent got stuck repeating ${loopGuard.stuckSummary()} on an unchanged screen (${block.totalBlocks} blocked attempts)."
            addProblem(problems, stuckMsg)
            completeTask(command, buildLocalReport(stuckMsg, findings, plainSteps, problems), "Stopped (loop detected)")
            return BatchOutcome(stopLoop = true)
        }
        val directive = "LOOP GUARD: ${block.safeDescription} already ran ${block.executionCount} times on this unchanged screen and was blocked (block ${block.totalBlocks}/${AgentConstants.LOOP_MAX_BLOCKED_ATTEMPTS}). Do NOT repeat it. Choose a different element, press back, or call done and report what is stuck."
        return BatchOutcome(stopLoop = false, forceScreenshotNext = false, loopDirective = directive)
    }

    private data class ActionExecutionResult(
        val result: String,
        val verifyResult: TapPolicy.VerifyResult? = null
    )

    private fun resolveTapPixels(
        action: GeminiClient.Action,
        targetNode: PrnvWindows.NodeSnapshot?,
        screenshotWidth: Int = 0,
        screenshotHeight: Int = 0
    ): Pair<Int, Int>? {
        if (action.type != "tap" && action.type != "send") return null
        if (targetNode != null && targetNode.bounds.width() > 0 && targetNode.bounds.height() > 0) {
            val vis = visibleBoundsForCurrentScreen(targetNode.bounds)
            return if (vis != null) vis.centerX to vis.centerY else targetNode.centerX to targetNode.centerY
        }
        val g = gesture ?: return null
        return if (action.x > 0 || action.y > 0) {
            g.toScreenPixels(action.x, action.y, screenshotWidth, screenshotHeight)
        } else null
    }

    private fun visibleBoundsForCurrentScreen(
        nodeBounds: Rect,
        windowBounds: Rect? = null
    ): TapPolicy.Box? {
        val screenBox = TapPolicy.Box(screen.left, screen.top, screen.right, screen.bottom)
        val clippedScreen = if (windowBounds != null && windowBounds.width() > 0 && windowBounds.height() > 0) {
            screenBox.intersect(TapPolicy.Box(windowBounds.left, windowBounds.top, windowBounds.right, windowBounds.bottom)) ?: screenBox
        } else screenBox
        return TapPolicy.visibleIntersection(
            TapPolicy.Box(nodeBounds.left, nodeBounds.top, nodeBounds.right, nodeBounds.bottom),
            clippedScreen
        )
    }

    private fun resolveTargetNode(
        action: GeminiClient.Action,
        tree: PrnvWindows.TreeSnapshot,
        screenshotWidth: Int = 0,
        screenshotHeight: Int = 0
    ): PrnvWindows.NodeSnapshot? {
        if (action.type == "tap" || action.type == "send") {
            if (action.type == "tap" && action.index >= 0) {
                tree.findNodeByIndex(action.index)?.let { return it }
            }
            val g = gesture ?: return null
            if (action.x > 0 || action.y > 0) {
                val (px, py) = g.toScreenPixels(action.x, action.y, screenshotWidth, screenshotHeight)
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
        step: Int,
        action: GeminiClient.Action,
        liveTree: PrnvWindows.TreeSnapshot,
        targetNode: PrnvWindows.NodeSnapshot?,
        screenshotWidth: Int,
        screenshotHeight: Int,
        loopGuard: AgentLoopGuard,
        blockedTapKeys: MutableSet<String>,
        problems: MutableList<String>
    ): ActionExecutionResult {
        val g = gesture ?: return ActionExecutionResult("no_gesture")
        return when (action.type) {
            "tap" -> executeVerifiedTap(
                step = step,
                action = action,
                initialTree = liveTree,
                initialTarget = targetNode,
                screenshotWidth = screenshotWidth,
                screenshotHeight = screenshotHeight,
                g = g,
                loopGuard = loopGuard,
                blockedTapKeys = blockedTapKeys,
                problems = problems
            )
            "swipe" -> ActionExecutionResult(
                if (g.swipeNormalized(action.x, action.y, action.x2, action.y2)) "ok" else "swipe_failed"
            )
            "type" -> ActionExecutionResult(
                when (val r = PrnvEditor.typeText(ax, action.text)) {
                    PrnvEditor.TypeResult.Ok -> {
                        lastTypedText = action.text
                        "ok"
                    }
                    PrnvEditor.TypeResult.SensitiveField -> "sensitive_blocked"
                    is PrnvEditor.TypeResult.Failed -> "type_failed:${r.reason}"
                }
            )
            "terminal_type" -> ActionExecutionResult(executeTerminalType(action.command, action.enter, g, problems))
            "send" -> ActionExecutionResult(executeSendWithVerification(action, g, problems))
            "back" -> ActionExecutionResult(if (ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) "ok" else "back_failed")
            "home" -> ActionExecutionResult(if (ax.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) "ok" else "home_failed")
            "open_app" -> ActionExecutionResult(openApp(action.pkg, g))
            "open_url" -> {
                val launch = openUrl(action.url)
                if (!launch.ok) addProblem(problems, launch.userMessage)
                ActionExecutionResult(launch.resultCode)
            }
            else -> ActionExecutionResult("unknown")
        }
    }

    /**
     * Feature 1: Termux clipboard paste (API 33+ EXTRA_IS_SENSITIVE, cleared right after paste).
     * Never double-pastes when uncertain. Searches all windows for the Paste popup on long-press fallback.
     */
    private suspend fun executeTerminalType(
        rawCommand: String,
        pressEnter: Boolean,
        g: PrnvGesture,
        problems: MutableList<String>
    ): String {
        val command = rawCommand
        if (command.isBlank()) return "terminal_failed:empty_command"
        if (com.prnv.agent.core.audit.BridgePrivacyGuard.isTokenSensitiveCommand(command)) {
            val msg = "Blocked terminal command referencing the Linux Bridge token or script."
            addProblem(problems, msg)
            return "terminal_failed:bridge_token_blocked"
        }

        val clipText = if (pressEnter && !ax.isKeyboardVisible()) "$command\n" else command
        ax.setSensitiveClipboard(clipText)
        var pasted = false
        try {
            // Method 1: Direct ACTION_PASTE only if advertised by the node.
            if (ax.tryActionPasteOnTerminal()) {
                pasted = true
            } else {
                // Method 2: Long-press terminal area and search ALL windows for Paste button.
                val (cx, cy) = ax.getTerminalAreaCenter(screen)
                val pressed = withOverlaysHidden { g.longPressPixels(cx, cy) }
                if (pressed) {
                    delay(AgentConstants.TERMINAL_PASTE_SETTLE_MS)
                    val pasteNode = ax.findPasteNodeAcrossAllWindows()
                    if (pasteNode != null) {
                        pasted = if (ax.clickNode(pasteNode)) true
                        else withOverlaysHidden { g.tapPixels(pasteNode.centerX, pasteNode.centerY) }
                    }
                }
            }
            if (pasted) {
                delay(AgentConstants.TERMINAL_PASTE_SETTLE_MS)
            }
        } finally {
            // Always clear clipboard after attempting paste.
            ax.clearClipboard()
        }

        if (!pasted) {
            val msg = "Could not paste command into terminal (Paste button not found)."
            addProblem(problems, msg)
            return "terminal_failed:paste_not_found"
        }

        // If enter requested, try tapping keyboard Enter key (show keyboard first if hidden).
        var enterNote = ""
        if (pressEnter) {
            if (!ax.isKeyboardVisible()) {
                val (cx, cy) = ax.getTerminalAreaCenter(screen)
                withOverlaysHidden { g.tapPixels(cx, cy) }
                delay(250L)
            }
            val enterNode = ax.findKeyboardEnterNode()
            val pressedEnter = if (enterNode != null) {
                if (ax.clickNode(enterNode)) true
                else withOverlaysHidden { g.tapPixels(enterNode.centerX, enterNode.centerY) }
            } else {
                false
            }
            if (!pressedEnter && !clipText.endsWith("\n")) {
                enterNote = " (Enter key not confirmed)"
                addProblem(problems, "Could not confirm Enter key press in terminal.")
            }
            delay(AgentConstants.TERMINAL_OUTPUT_SETTLE_MS)
        }
        return "ok:terminal_paste$enterNote"
    }

    private suspend fun executeVerifiedTap(
        step: Int,
        action: GeminiClient.Action,
        initialTree: PrnvWindows.TreeSnapshot,
        initialTarget: PrnvWindows.NodeSnapshot?,
        screenshotWidth: Int,
        screenshotHeight: Int,
        g: PrnvGesture,
        loopGuard: AgentLoopGuard,
        blockedTapKeys: MutableSet<String>,
        problems: MutableList<String>
    ): ActionExecutionResult {
        var currentTree = initialTree
        val fallbackPt = if (action.x > 0 || action.y > 0) {
            val (px, py) = g.toScreenPixels(action.x, action.y, screenshotWidth, screenshotHeight)
            TapPolicy.Pt(px, py)
        } else null

        val validation = TapPolicy.validateTargetBeforeTap(
            expected = initialTarget?.toNodeInfo(),
            liveNodes = currentTree.nodes.map { it.toNodeInfo() },
            actionIndex = action.index,
            fallbackCoord = fallbackPt,
            hasWebView = currentTree.hasWebView
        )
        if (validation is TapPolicy.TargetValidation.Rejected) {
            logTapVerify(
                step = step,
                label = initialTarget?.label().orEmpty().ifBlank { action.reason },
                method = "none",
                pt = fallbackPt,
                bounds = initialTarget?.let { TapPolicy.Box(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom) },
                verify = TapPolicy.VerifyResult.UNVERIFIABLE,
                retry = 0,
                result = "target_unverified:${validation.reason}"
            )
            return ActionExecutionResult("target_unverified:${validation.reason}", TapPolicy.VerifyResult.UNVERIFIABLE)
        }

        val resolvedTarget = currentTree.nodes.firstOrNull {
            val info = (validation as TapPolicy.TargetValidation.Valid).node
            it.index == info.index && it.bounds.left == info.bounds.left && it.bounds.top == info.bounds.top
        } ?: initialTarget ?: return ActionExecutionResult("target_unverified:missing_node", TapPolicy.VerifyResult.UNVERIFIABLE)
        var target: PrnvWindows.NodeSnapshot = resolvedTarget

        val blockKey = TapPolicy.elementBlockKey(currentTree.windowId, currentTree.currentPackage, target.toNodeInfo())
        if (blockKey in blockedTapKeys) {
            logTapVerify(
                step = step,
                label = target.label(),
                method = "none",
                pt = null,
                bounds = TapPolicy.Box(target.bounds.left, target.bounds.top, target.bounds.right, target.bounds.bottom),
                verify = TapPolicy.VerifyResult.UNCHANGED,
                retry = 0,
                result = "tap_blocked:previously_failed"
            )
            return ActionExecutionResult("tap_blocked:previously_failed", TapPolicy.VerifyResult.UNCHANGED)
        }

        // Scroll off-screen/clipped target into view (bounded).
        var scrollAttempts = 0
        var visibleScreen = screenBoxForWindow(currentTree.contentBounds)
        var targetBox = TapPolicy.Box(target.bounds.left, target.bounds.top, target.bounds.right, target.bounds.bottom)
        while (TapPolicy.isMostlyOffScreen(targetBox, visibleScreen) && scrollAttempts < AgentConstants.TAP_MAX_SCROLL_INTO_VIEW) {
            scrollAttempts++
            if (!ax.scrollNodeIntoView(target)) break
            delay(AgentConstants.TAP_VERIFY_SETTLE_MS)
            currentTree = ax.dumpTreeSummary()
            visibleScreen = screenBoxForCurrentScreen(currentTree.contentBounds)
            val reVal = TapPolicy.validateTargetBeforeTap(
                expected = target.toNodeInfo().copy(bounds = targetBox),
                liveNodes = currentTree.nodes.map { it.toNodeInfo() },
                actionIndex = target.index,
                hasWebView = currentTree.hasWebView
            )
            if (reVal !is TapPolicy.TargetValidation.Valid) break
            target = currentTree.nodes.firstOrNull { it.index == reVal.node.index } ?: break
            targetBox = TapPolicy.Box(target.bounds.left, target.bounds.top, target.bounds.right, target.bounds.bottom)
        }

        // Chrome desktop / WebView small element handling: bounded pinch-zoom-out before tapping.
        val isChromeOrWeb = currentTree.hasWebView || UrlHelper.isLikelyBrowserPackage(currentTree.currentPackage)
        var zoomAttempts = 0
        if (isChromeOrWeb && TapPolicy.isSmallElement(targetBox, currentTree.density)) {
            val prevArea = targetBox.area
            while (TapPolicy.canAttemptZoom(zoomAttempts) &&
                TapPolicy.isSmallElement(targetBox, currentTree.density)
            ) {
                zoomAttempts++
                val zoomed = g.pinchZoomOut(currentTree.contentBounds.takeIf { it.width() >= 120 && it.height() >= 120 } ?: screen)
                if (!zoomed) {
                    addProblem(problems, "Could not zoom small web element (page may disable pinch zoom).")
                    break
                }
                delay(AgentConstants.TAP_ZOOM_SETTLE_MS)
                currentTree = ax.dumpTreeSummary()
                visibleScreen = screenBoxForCurrentScreen(currentTree.contentBounds)
                val reFound = currentTree.nodes.firstOrNull {
                    it.visible && it.enabled && it.label().equals(target.label(), ignoreCase = true) && it.className == target.className
                }
                if (reFound == null) {
                    addProblem(problems, "Small web element moved out of the accessibility tree after zoom.")
                    break
                }
                target = reFound
                val newBox = TapPolicy.Box(target.bounds.left, target.bounds.top, target.bounds.right, target.bounds.bottom)
                if (newBox.area <= prevArea) {
                    addProblem(problems, "Page did not zoom larger; tapping exact element center.")
                    break
                }
                targetBox = newBox
            }
        }

        val obstacleBoxes = buildClickableObstacles(currentTree, target)
        val firstPoint = TapPolicy.pickTapPoint(targetBox, visibleScreen, obstacleBoxes, avoidPoint = null)
            ?: TapPolicy.Pt(target.centerX, target.centerY)
        val isSideEffect = TapPolicy.isSideEffectTarget(
            label = target.label(),
            desc = target.desc,
            viewId = target.viewId,
            actionType = action.type,
            isToggleable = target.toNodeInfo().isToggleable()
        )

        // Attempt 1: prefer ACTION_CLICK when supported on verified node; otherwise exact visible-center gesture.
        val beforeSnap = currentTree.toVerifySnapshot()
        val beforeTargetInfo = target.toNodeInfo()
        var usedNodeClick = false
        var blockedLabel: String? = null
        val dispatchedFirst = if (ax.supportsActionClick(target)) {
            usedNodeClick = true
            val clicked = ax.clickNode(target) { blockedLabel = it }
            if (blockedLabel != null) return ActionExecutionResult("safety_blocked:$blockedLabel")
            if (clicked) true else {
                usedNodeClick = false
                g.tapPixels(firstPoint.x, firstPoint.y)
            }
        } else {
            g.tapPixels(firstPoint.x, firstPoint.y)
        }
        val firstMethod = if (usedNodeClick) "node_click" else "gesture"
        if (!dispatchedFirst) {
            logTapVerify(step, target.label(), firstMethod, firstPoint, targetBox, TapPolicy.VerifyResult.UNVERIFIABLE, 0, "tap_failed:dispatch_rejected")
            return ActionExecutionResult("tap_failed:dispatch_rejected", TapPolicy.VerifyResult.UNVERIFIABLE)
        }

        val firstVerify = verifyTapEffect(beforeSnap, beforeTargetInfo)
        if (firstVerify == TapPolicy.VerifyResult.CHANGED) {
            logTapVerify(step, target.label(), firstMethod, firstPoint, targetBox, firstVerify, 0, "ok:$firstMethod")
            return ActionExecutionResult("ok:$firstMethod", firstVerify)
        }
        if (firstVerify == TapPolicy.VerifyResult.LOADING) {
            logTapVerify(step, target.label(), firstMethod, firstPoint, targetBox, firstVerify, 0, "tap_loading_timeout:$firstMethod")
            return ActionExecutionResult("tap_loading_timeout:$firstMethod", firstVerify)
        }
        if (firstVerify == TapPolicy.VerifyResult.UNVERIFIABLE) {
            logTapVerify(step, target.label(), firstMethod, firstPoint, targetBox, firstVerify, 0, "tap_unverified:$firstMethod")
            return ActionExecutionResult("tap_unverified:$firstMethod", firstVerify)
        }
        if (isSideEffect) {
            logTapVerify(step, target.label(), firstMethod, firstPoint, targetBox, firstVerify, 0, "tap_unverified:side_effect_no_retry")
            return ActionExecutionResult("tap_unverified:side_effect_no_retry", TapPolicy.VerifyResult.UNVERIFIABLE)
        }

        // Single retry on UNCHANGED non-side-effect tap using a different safe interior point.
        if (!TapPolicy.decideRetry(firstVerify, isSideEffect, retryCount = 0)) {
            logTapVerify(step, target.label(), firstMethod, firstPoint, targetBox, firstVerify, 0, "tap_unchanged:no_retry")
            return ActionExecutionResult("tap_unchanged:no_retry", firstVerify)
        }

        val retryTree = ax.dumpTreeSummary()
        val retryVal = TapPolicy.validateTargetBeforeTap(
            expected = target.toNodeInfo(),
            liveNodes = retryTree.nodes.map { it.toNodeInfo() },
            actionIndex = target.index,
            hasWebView = retryTree.hasWebView
        )
        if (retryVal !is TapPolicy.TargetValidation.Valid) {
            logTapVerify(step, target.label(), firstMethod, firstPoint, targetBox, firstVerify, 0, "target_unverified:retry_${(retryVal as TapPolicy.TargetValidation.Rejected).reason}")
            return ActionExecutionResult("target_unverified:retry_${retryVal.reason}", TapPolicy.VerifyResult.UNVERIFIABLE)
        }

        val retryTarget = retryTree.nodes.firstOrNull {
            it.index == retryVal.node.index && it.bounds.left == retryVal.node.bounds.left && it.bounds.top == retryVal.node.bounds.top
        } ?: return ActionExecutionResult("target_unverified:retry_missing", TapPolicy.VerifyResult.UNVERIFIABLE)

        val retrySafety = AgentSafety.classifyAction(
            action = action,
            currentPackage = retryTree.currentPackage,
            targetNodeText = retryTree.collectSafetyLabelsAt(retryTarget, retryTarget.centerX, retryTarget.centerY, screen.width().toLong() * screen.height().toLong()),
            targetNodeDesc = retryTarget.desc
        )
        if (retrySafety != null) {
            if (retrySafety.hardBlock) return ActionExecutionResult("safety_blocked:${retryTarget.label().take(40)}")
            logTapVerify(step, retryTarget.label(), "none", firstPoint, targetBox, firstVerify, 1, "tap_blocked:retry_requires_approval")
            return ActionExecutionResult("tap_blocked:retry_requires_approval", TapPolicy.VerifyResult.UNVERIFIABLE)
        }

        val retryVisScreen = screenBoxForCurrentScreen(retryTree.contentBounds)
        val retryBox = TapPolicy.Box(retryTarget.bounds.left, retryTarget.bounds.top, retryTarget.bounds.right, retryTarget.bounds.bottom)
        val retryObstacles = buildClickableObstacles(retryTree, retryTarget)
        val retryPt = TapPolicy.pickTapPoint(retryBox, retryVisScreen, retryObstacles, avoidPoint = firstPoint)
            ?: return ActionExecutionResult("tap_failed:no_retry_point", TapPolicy.VerifyResult.UNCHANGED)

        // Count attempt 1 + retry as 2 executions in Update 1 loop guard so a 3rd tap is impossible.
        val retryLoop = loopGuard.checkAndRecord(initialTree.treeHash, action, target, retryPt.x to retryPt.y)
        if (retryLoop is AgentLoopGuard.CheckResult.Block) {
            blockedTapKeys.add(blockKey)
            logTapVerify(step, retryTarget.label(), "gesture", retryPt, retryBox, firstVerify, 1, "tap_blocked:loop_guard")
            return ActionExecutionResult("tap_blocked:loop_guard", TapPolicy.VerifyResult.UNCHANGED)
        }

        val retryBeforeSnap = retryTree.toVerifySnapshot()
        val retryDispatched = g.tapPixels(retryPt.x, retryPt.y)
        if (!retryDispatched) {
            blockedTapKeys.add(blockKey)
            logTapVerify(step, retryTarget.label(), "gesture", retryPt, retryBox, TapPolicy.VerifyResult.UNVERIFIABLE, 1, "tap_failed:retry_dispatch_rejected")
            return ActionExecutionResult("tap_failed:retry_dispatch_rejected", TapPolicy.VerifyResult.UNVERIFIABLE)
        }

        val retryVerify = verifyTapEffect(retryBeforeSnap, retryTarget.toNodeInfo())
        if (retryVerify == TapPolicy.VerifyResult.CHANGED) {
            logTapVerify(step, retryTarget.label(), "gesture", retryPt, retryBox, retryVerify, 1, "ok:gesture_retry")
            return ActionExecutionResult("ok:gesture_retry", retryVerify)
        }
        if (retryVerify == TapPolicy.VerifyResult.LOADING) {
            logTapVerify(step, retryTarget.label(), "gesture", retryPt, retryBox, retryVerify, 1, "tap_loading_timeout:gesture_retry")
            return ActionExecutionResult("tap_loading_timeout:gesture_retry", retryVerify)
        }
        if (retryVerify == TapPolicy.VerifyResult.UNVERIFIABLE) {
            logTapVerify(step, retryTarget.label(), "gesture", retryPt, retryBox, retryVerify, 1, "tap_unverified:gesture_retry")
            return ActionExecutionResult("tap_unverified:gesture_retry", retryVerify)
        }

        blockedTapKeys.add(blockKey)
        logTapVerify(step, retryTarget.label(), "gesture", retryPt, retryBox, retryVerify, 1, "tap_unchanged:failed_after_retry")
        return ActionExecutionResult("tap_unchanged:failed_after_retry", retryVerify)
    }

    private fun screenBoxForWindow(windowBounds: Rect?): TapPolicy.Box {
        val full = TapPolicy.Box(screen.left, screen.top, screen.right, screen.bottom)
        if (windowBounds == null || windowBounds.width() <= 0 || windowBounds.height() <= 0) return full
        return full.intersect(TapPolicy.Box(windowBounds.left, windowBounds.top, windowBounds.right, windowBounds.bottom)) ?: full
    }

    private fun screenBoxForCurrentScreen(windowBounds: Rect?): TapPolicy.Box = screenBoxForWindow(windowBounds)

    private fun buildClickableObstacles(
        tree: PrnvWindows.TreeSnapshot,
        target: PrnvWindows.NodeSnapshot
    ): List<TapPolicy.Box> {
        val tArea = (target.bounds.width().toLong() * target.bounds.height().toLong()).coerceAtLeast(1L)
        return tree.nodes
            .filter { n ->
                n !== target &&
                    n.index != target.index &&
                    n.visible &&
                    n.clickable &&
                    n.bounds.width() > 0 &&
                    n.bounds.height() > 0 &&
                    (n.bounds.width().toLong() * n.bounds.height().toLong()) < tArea
            }
            .map { TapPolicy.Box(it.bounds.left, it.bounds.top, it.bounds.right, it.bounds.bottom) }
    }

    private suspend fun verifyTapEffect(
        before: TapPolicy.VerifySnapshot,
        targetBefore: TapPolicy.NodeInfo
    ): TapPolicy.VerifyResult {
        var elapsed = 0L
        var sawLoading = false
        var lastResult = TapPolicy.VerifyResult.UNCHANGED
        delay(AgentConstants.TAP_VERIFY_SETTLE_MS)
        elapsed += AgentConstants.TAP_VERIFY_SETTLE_MS
        while (true) {
            val afterTree = ax.dumpTreeSummary()
            val afterSnap = afterTree.toVerifySnapshot()
            val targetAfter = afterSnap.nodes.firstOrNull {
                it.index == targetBefore.index && it.className == targetBefore.className
            } ?: afterSnap.nodes.firstOrNull {
                targetBefore.label().isNotBlank() &&
                    it.label().equals(targetBefore.label(), ignoreCase = true) &&
                    it.className == targetBefore.className
            }
            lastResult = TapPolicy.classifyTapEffect(before, afterSnap, targetBefore, targetAfter)
            when (lastResult) {
                TapPolicy.VerifyResult.CHANGED -> return TapPolicy.VerifyResult.CHANGED
                TapPolicy.VerifyResult.UNVERIFIABLE -> return TapPolicy.VerifyResult.UNVERIFIABLE
                TapPolicy.VerifyResult.LOADING -> {
                    sawLoading = true
                    if (elapsed >= AgentConstants.TAP_LOADING_POLL_MAX_MS) {
                        return TapPolicy.VerifyResult.LOADING
                    }
                    delay(AgentConstants.TAP_LOADING_POLL_INTERVAL_MS)
                    elapsed += AgentConstants.TAP_LOADING_POLL_INTERVAL_MS
                }
                TapPolicy.VerifyResult.UNCHANGED -> {
                    val limit = if (sawLoading) AgentConstants.TAP_LOADING_POLL_MAX_MS else AgentConstants.TAP_TREE_POLL_MAX_MS
                    if (elapsed >= limit) return TapPolicy.VerifyResult.UNCHANGED
                    delay(AgentConstants.TAP_TREE_POLL_INTERVAL_MS)
                    elapsed += AgentConstants.TAP_TREE_POLL_INTERVAL_MS
                }
            }
        }
    }

    private fun logTapVerify(
        step: Int,
        label: String,
        method: String,
        pt: TapPolicy.Pt?,
        bounds: TapPolicy.Box?,
        verify: TapPolicy.VerifyResult,
        retry: Int,
        result: String
    ) {
        val safeLabel = TapPolicy.redactLabelForLog(label)
        val xy = pt?.let { "${it.x},${it.y}" } ?: "none"
        val b = bounds?.toCompactString() ?: "none"
        val msg = "step=$step label=\"$safeLabel\" method=$method xy=$xy bounds=$b changed=${verify.logToken} retry=$retry result=$result"
        Log.i(AgentConstants.LOG_TAG, "tap_verify $msg")
        VoiceDebugLog.event("tap_verify", msg)
    }

    private suspend fun executeSendWithVerification(
        action: GeminiClient.Action,
        g: PrnvGesture,
        problems: MutableList<String>
    ): String {
        val beforeText = ax.readFocusedInputText().orEmpty().ifBlank { lastTypedText }

        var blockedLabel: String? = null
        if (ax.clickSendButton { blockedLabel = it } && pollMessageSent(beforeText)) {
            lastTypedText = ""
            return "ok:send_button"
        }
        if (blockedLabel != null) return "safety_blocked:$blockedLabel"
        if (ax.triggerImeEnter() && pollMessageSent(beforeText)) {
            lastTypedText = ""
            return "ok:ime_enter"
        }
        if ((action.x > 0 || action.y > 0) && g.tapNormalized(action.x, action.y) && pollMessageSent(beforeText)) {
            lastTypedText = ""
            return "ok:send_coords"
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

    private suspend fun openApp(pkgOrName: String, g: PrnvGesture): String {
        if (pkgOrName.isBlank()) return "open_app_failed:empty"
        val entry = appCache.resolve(pkgOrName)
        val targetPkg = entry?.packageName ?: pkgOrName.trim()
        val label = entry?.label ?: pkgOrName.trim()
        updateStatus("Opening $label")

        val iconNode = ax.findAppIconNode(label, targetPkg)
        if (iconNode != null) {
            val tapped = if (ax.clickNode(iconNode)) true
            else withOverlaysHidden { g.tapPixels(iconNode.centerX, iconNode.centerY) }
            if (tapped && waitForAppWindow(targetPkg)) {
                return "ok:icon_tap"
            }
        }

        val intent = appCache.launchIntentFor(targetPkg)
            ?: return "open_app_failed:not_found:$pkgOrName"
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ax.startActivity(intent)
            waitForAppWindow(targetPkg)
            "ok:intent"
        } catch (e: RuntimeException) {
            "open_app_failed:${e.javaClass.simpleName}"
        }
    }

    private data class UrlLaunchResult(
        val ok: Boolean,
        val resultCode: String,
        val userMessage: String
    )

    /**
     * Shared launcher for both pre-loop URL detection and the model's open_url action.
     * Validates http/https strictly, passes the exact URL untouched to Uri.parse, tries Chrome first
     * then the default browser with FLAG_ACTIVITY_NEW_TASK, catches all failures, and verifies the
     * browser came to the foreground (catches silent Android background activity start blocks).
     */
    private suspend fun openUrl(rawUrl: String): UrlLaunchResult {
        val validation = UrlHelper.validateHttpUrl(rawUrl)
        val safeTarget = UrlHelper.safeUrlForLog(rawUrl)
        if (!validation.valid) {
            Log.w(AgentConstants.LOG_TAG, "open_url rejected reason=${validation.reason} scheme=${validation.schemeHint}")
            return UrlLaunchResult(
                ok = false,
                resultCode = "open_url_rejected:${validation.reason}",
                userMessage = "Blocked URL ($safeTarget): only http and https links are allowed."
            )
        }
        val scopeBlockReason = com.prnv.agent.core.audit.ScopeAuditRuntime.checkNavigationUrl(rawUrl)
        if (scopeBlockReason != null) {
            Log.w(AgentConstants.LOG_TAG, "open_url blocked_by_scope_audit target=$safeTarget")
            return UrlLaunchResult(
                ok = false,
                resultCode = "open_url_rejected:scope_audit_lock",
                userMessage = "Blocked by Scope Audit Lock ($safeTarget): $scopeBlockReason"
            )
        }

        val uri = try {
            Uri.parse(rawUrl)
        } catch (e: Exception) {
            Log.w(AgentConstants.LOG_TAG, "open_url parse_error target=$safeTarget err=${e.javaClass.simpleName}")
            return UrlLaunchResult(
                ok = false,
                resultCode = "open_url_rejected:parse_error",
                userMessage = "Could not parse URL ($safeTarget)."
            )
        }

        val prevPkg = ax.currentForegroundPackage()
        updateStatus("Opening $safeTarget")

        val chromeErr = tryLaunchViewIntent(uri, AgentConstants.CHROME_PACKAGE)
        if (chromeErr == null) {
            if (waitForBrowserForeground(AgentConstants.CHROME_PACKAGE, prevPkg)) {
                Log.i(AgentConstants.LOG_TAG, "open_url ok target=$safeTarget via=chrome")
                return UrlLaunchResult(true, "ok:chrome", "Opened $safeTarget.")
            }
            Log.w(AgentConstants.LOG_TAG, "open_url chrome_not_foreground target=$safeTarget")
        } else {
            Log.w(AgentConstants.LOG_TAG, "open_url chrome_failed target=$safeTarget err=$chromeErr")
        }

        val defaultErr = tryLaunchViewIntent(uri, targetPackage = null)
        if (defaultErr == null) {
            if (waitForBrowserForeground(expectedPkg = null, prevPkg = prevPkg)) {
                Log.i(AgentConstants.LOG_TAG, "open_url ok target=$safeTarget via=default_browser")
                return UrlLaunchResult(true, "ok:default_browser", "Opened $safeTarget.")
            }
            Log.w(AgentConstants.LOG_TAG, "open_url default_not_foreground target=$safeTarget")
        } else {
            Log.w(AgentConstants.LOG_TAG, "open_url default_failed target=$safeTarget err=$defaultErr")
        }

        val failureDetail = when {
            chromeErr == null && defaultErr == null -> "background_launch_blocked"
            else -> "chrome=${chromeErr ?: "not_foreground"},default=${defaultErr ?: "not_foreground"}"
        }
        return UrlLaunchResult(
            ok = false,
            resultCode = "open_url_failed:$failureDetail",
            userMessage = "Could not open $safeTarget in Chrome or the default browser ($failureDetail). Open it manually."
        )
    }

    private fun tryLaunchViewIntent(uri: Uri, targetPackage: String?): String? {
        return try {
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (targetPackage != null) setPackage(targetPackage)
            }
            ax.startActivity(intent)
            null
        } catch (e: Exception) {
            e.javaClass.simpleName
        }
    }

    private suspend fun waitForBrowserForeground(expectedPkg: String?, prevPkg: String): Boolean {
        var elapsed = 0L
        while (elapsed <= AgentConstants.APP_OPEN_POLL_MAX_MS) {
            val fg = ax.currentForegroundPackage()
            val matched = when {
                expectedPkg != null -> fg.equals(expectedPkg, ignoreCase = true)
                fg.isBlank() || fg == AgentConstants.OWN_PACKAGE -> false
                prevPkg.isBlank() || fg != prevPkg -> true
                else -> UrlHelper.isLikelyBrowserPackage(fg)
            }
            if (matched) return true
            delay(AgentConstants.APP_OPEN_POLL_INTERVAL_MS)
            elapsed += AgentConstants.APP_OPEN_POLL_INTERVAL_MS
        }
        return false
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

    private suspend fun waitForTreeChange(previousHash: Int): Boolean {
        var elapsed = 0L
        while (elapsed < AgentConstants.TAP_TREE_POLL_MAX_MS) {
            delay(AgentConstants.TAP_TREE_POLL_INTERVAL_MS)
            elapsed += AgentConstants.TAP_TREE_POLL_INTERVAL_MS
            val nowHash = ax.dumpTreeSummary().treeHash
            if (nowHash != previousHash) return true
        }
        return false
    }

    private fun describeAction(action: GeminiClient.Action, targetNode: PrnvWindows.NodeSnapshot?): String {
        val reason = action.reason.trim()
        return when (action.type) {
            "open_app" -> "Opening ${appCache.resolve(action.pkg)?.label ?: action.pkg}"
            "open_url" -> "Opening ${UrlHelper.safeUrlForLog(action.url)}"
            "terminal_type" -> "Running terminal command"
            "ask_user" -> "Asking question"
            "tap" -> {
                val target = targetNode?.label()?.take(40).orEmpty().ifBlank { reason.take(40) }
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
        val clean = ReportSanitizer.stripTechnicalArtifacts(label).take(80)
        if (clean.isEmpty()) return
        if (plainSteps.lastOrNull()?.equals(clean, ignoreCase = true) == true) return
        plainSteps.add(clean)
    }

    private fun addFinding(findings: MutableList<String>, raw: String) {
        val clean = ReportSanitizer.stripTechnicalArtifacts(raw)
            .removePrefix("-")
            .removePrefix("•")
            .trim()
            .take(AgentConstants.MAX_FINDING_CHARS)
        val key = ReportSanitizer.normalizeKey(clean)
        if (key.isEmpty() || findings.any { ReportSanitizer.normalizeKey(it) == key }) return
        findings.add(clean)
        val capped = ReportSanitizer.capFindings(findings)
        findings.clear()
        findings.addAll(capped)
    }

    private fun addProblem(problems: MutableList<String>, raw: String) {
        val clean = ReportSanitizer.stripTechnicalArtifacts(raw)
        if (clean.isEmpty() || problems.any { it.equals(clean, ignoreCase = true) }) return
        problems.add(clean)
    }

    private fun isReportTooShort(draft: String, command: String): Boolean {
        val cleaned = draft.trim()
        if (cleaned.isEmpty()) return true
        val generic = cleaned.equals("done", true) ||
            cleaned.contains("screen visible", true) ||
            (cleaned.contains("task completed", true) && cleaned.length < AgentConstants.SHORT_REPORT_MIN_CHARS)
        val isReadTask = readTaskRegex.containsMatchIn(command)
        return generic || (isReadTask && cleaned.length < AgentConstants.SHORT_REPORT_MIN_CHARS)
    }

    private suspend fun maybeEnhanceReport(
        providers: List<GeminiGate.ProviderConfig>,
        command: String,
        draft: String,
        findings: List<String>,
        plainSteps: List<String>,
        lastTree: PrnvWindows.TreeSnapshot,
        lastScreenshot: String?,
        lastScreenshotTreeHash: Int?,
        lastScreenshotBytes: Int
    ): String {
        val uniqueFindings = ReportSanitizer.capFindings(findings)
        if (!isReportTooShort(draft, command)) return ReportSanitizer.sanitizeReport(draft)
        val attachImage = ScreenshotPolicy.shouldAttachImageForReport(
            findings = uniqueFindings,
            treeIsSparse = lastTree.isSparse,
            lastScreenshot = lastScreenshot,
            lastScreenshotTreeHash = lastScreenshotTreeHash,
            currentTreeHash = lastTree.treeHash
        )
        val reportScreenshot = if (attachImage) lastScreenshot else null
        val reportMode = if (attachImage) "tree+image" else "tree"
        val reportImgKb = if (attachImage) (lastScreenshotBytes + 1023) / 1024 else 0
        updateStatus("Writing detailed report (${gate.activeProviderLabel()})…")
        val rewritten = gate.rewriteReport(
            providers = buildProviderList(),
            command = command,
            draftReport = draft,
            findings = uniqueFindings,
            previousActions = plainSteps.takeLast(AgentConstants.MAX_HISTORY_ITEMS),
            treeSummary = lastTree.summaryJson,
            screenshotBase64 = reportScreenshot,
            onSlotStateChanged = { updated ->
                vaultStorage.applyRuntimeSlotState(updated)
            }
        ) { waitStatus ->
            updateStatus(waitStatus, dotColor = 0xffffb74d.toInt())
        }
        val reportLog = "report mode=$reportMode imgKb=$reportImgKb calls=${gate.apiCallsCount()}"
        Log.i(AgentConstants.LOG_TAG, reportLog)
        VoiceDebugLog.event("report_obs", reportLog)
        return if (rewritten is GeminiClient.Outcome.ReportOk && rewritten.report.isNotBlank()) {
            ReportSanitizer.sanitizeReport(rewritten.report)
        } else {
            ReportSanitizer.sanitizeReport(draft)
        }
    }

    private fun buildLocalReport(
        result: String,
        findings: List<String>,
        plainSteps: List<String>,
        problems: List<String>
    ): String = buildString {
        val uniqueFindings = ReportSanitizer.capFindings(findings)
        appendLine("RESULT: ${ReportSanitizer.stripTechnicalArtifacts(result)}")
        appendLine("DETAILS SEEN:")
        if (uniqueFindings.isEmpty()) appendLine("- None captured")
        else uniqueFindings.forEach { appendLine("- $it") }
        appendLine("STEPS DONE:")
        if (plainSteps.isEmpty()) appendLine("- None")
        else plainSteps.takeLast(12).forEach { appendLine("- ${ReportSanitizer.stripTechnicalArtifacts(it)}") }
        append("PROBLEMS: ")
        append(if (problems.isEmpty()) "None" else problems.joinToString("; "))
    }

    private fun completeTaskWithSession(
        command: String,
        fullReport: String,
        shortPill: String,
        session: SavedSession,
        persist: (screenPkg: String, screenSummary: String, finished: Boolean) -> Unit
    ) {
        val allDone = ChecklistEngine.allDone(session.checklist)
        persist(session.lastScreenPackage, session.lastScreenSummary, allDone)
        completeTask(command, fullReport, shortPill)
    }

    private fun completeTask(command: String, fullReport: String, shortPill: String) {
        val endLog = "task_end calls=${gate.apiCallsCount()} images=${gate.imagesSentCount()}"
        Log.i(AgentConstants.LOG_TAG, endLog)
        VoiceDebugLog.event("task_end", endLog)
        val sanitized = ReportSanitizer.sanitizeReport(fullReport)
        val oneLine = sanitized.lineSequence().firstOrNull { it.startsWith("RESULT:") }
            ?.removePrefix("RESULT:")?.trim().orEmpty().ifBlank { shortPill }
        val fgPkg = runCatching { ax.currentForegroundPackage() }.getOrDefault("")
        VoiceStateMachine.recordTurn(command, oneLine, fgPkg)
        MainActivity.showFinalReport(sanitized, shortPill)

        if (!isVoiceSession) {
            end(shortPill, showToast = false, bringAppForward = true, keepReport = true)
        } else {
            updateStatus(shortPill)
        }
    }

    fun end(
        reason: String? = null,
        showToast: Boolean = false,
        bringAppForward: Boolean = false,
        keepReport: Boolean = false,
        silent: Boolean = false
    ) {
        if (active !== this) return
        ending = true
        current.value = null
        activeSlotLabelFlow.value = ""
        sessionJob?.cancel()
        sessionJob = null
        taskJob?.cancel()
        taskJob = null
        uiSyncJob?.cancel()
        uiSyncJob = null
        activeAskAnswer?.complete(null)
        activeAskAnswer = null
        activeConfirmAnswer?.complete(false)
        activeConfirmAnswer = null
        if (::voiceController.isInitialized) voiceController.stopListening()
        if (::speaker.isInitialized) speaker.release()
        VoiceStateMachine.endSession()
        main.removeCallbacksAndMessages(null)
        if (::ax.isInitialized) ax.clearBinding()
        if (receiverRegistered) {
            receiverRegistered = false
            runCatching { unregisterReceiver(lockedReceiver) }
        }
        if (unlockReceiverRegistered) {
            unlockReceiverRegistered = false
            runCatching { unregisterReceiver(unlockReceiver) }
        }
        edgeControls?.close()
        edgeControls = null
        val pillShown = runCatching {
            !silent && reason != null && controls?.showEndPill(reason) == true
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
        // Return silently to wake word listening if enabled.
        if (config.wakeWordEnabled) {
            WakeWordService.resumeIfRunning(this)
        } else {
            VoiceStateMachine.transitionTo(VoiceStateMachine.State.IDLE)
        }
        Log.i(AgentConstants.LOG_TAG, "session_end")
        VoiceDebugLog.event("session_end", "reason=\"${reason.orEmpty()}\" silent=$silent keepReport=$keepReport")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        end()
        serviceScope.cancel()
        super.onDestroy()
    }
}
