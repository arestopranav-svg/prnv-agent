package com.prnv.agent

import android.Manifest
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowInsets
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.activity.ComponentActivity
import com.prnv.agent.art.ApiKeysView
import com.prnv.agent.art.HomeView
import com.prnv.agent.art.OlentuSplashOverlay
import com.prnv.agent.art.ScopeAuditView
import com.prnv.agent.art.SetupView
import com.prnv.agent.art.WelcomeView
import com.prnv.agent.art.dp
import com.prnv.agent.art.glass.GlassConfig
import com.prnv.agent.art.glass.GlassDialogHelper
import com.prnv.agent.art.glass.LiquidBackgroundView
import com.prnv.agent.core.AgentSpeaker
import com.prnv.agent.core.ApiVaultPolicy
import com.prnv.agent.core.GeminiGate
import com.prnv.agent.core.OnDeviceWakeWordEngine
import com.prnv.agent.core.PrnvForeground
import com.prnv.agent.core.PrnvWindows
import com.prnv.agent.core.VoiceDebugLog
import com.prnv.agent.core.VoiceStateMachine
import com.prnv.agent.core.WakeWordService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private enum class Page { WELCOME, ACCESS, HOME, API_KEYS, SCOPE_AUDIT }
    private enum class AccessStep { INTRO, GUIDE, RETRY }

    private val config by lazy { AgentConfig(applicationContext) }
    private val vault by lazy { ApiVaultStorage(applicationContext) }
    private val testGate = GeminiGate()
    private val scopeAuditStorage by lazy { ScopeAuditStorage(applicationContext) }
    private val scopeAuditAi by lazy { ScopeAuditAiAdapter(vault, testGate) }
    private val setup by lazy { getSharedPreferences("setup", MODE_PRIVATE) }
    private val live get() = PrnvForeground.active != null
    private val connected get() = PrnvWindows.instance != null
    private val controls by lazy { ComponentName(this, PrnvWindows::class.java) }
    private val accessGuide = AccessGuide.current()
    private val controlsEnabled get() = connected || isServiceEnabled(contentResolver, controls)
    private val controlsWait = ControlsWait()
    private val main = Handler(Looper.getMainLooper())
    private val reconnectTimeout = Runnable { refresh() }
    private val back = OnBackInvokedCallback { goBack() }

    private lateinit var rootView: FrameLayout
    private lateinit var liquidBackground: LiquidBackgroundView
    private lateinit var container: ScrollView
    private lateinit var homeHost: FrameLayout
    private lateinit var pages: FrameLayout
    private val current get() = if (::page.isInitialized && (page == Page.HOME || page == Page.API_KEYS || page == Page.SCOPE_AUDIT)) homeHost.getChildAt(homeHost.childCount - 1) else pages.getChildAt(pages.childCount - 1)
    private lateinit var page: Page
    private var unwrapped = false
    private var accessStep = AccessStep.INTRO
    private var widgetStart = false
    private var offerWidget = false
    private var pendingStart = false
    private var pendingResume = false
    private var pendingCommand = ""
    private var popup: PopupMenu? = null
    private var dialog: AlertDialog? = null
    private var pendingMicAction: MicAction? = null
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var voiceUiJob: Job? = null
    private var checklistUiJob: Job? = null
    private var slotLabelUiJob: Job? = null
    private var splashOverlay: OlentuSplashOverlay? = null
    private val speaker by lazy { AgentSpeaker(this) }

    private enum class MicAction { START_VOICE_SESSION, ENABLE_WAKE_WORD }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        rootView = FrameLayout(this)
        liquidBackground = LiquidBackgroundView(this).apply {
            visibility = View.GONE
            setActive(false)
        }
        val applySafeInsets = View.OnApplyWindowInsetsListener { v, insets ->
            val safe = insets.getInsets(
                WindowInsets.Type.systemBars() or
                    WindowInsets.Type.displayCutout() or
                    WindowInsets.Type.ime()
            )
            val pad = ((windowManager.currentWindowMetrics.bounds.width() - safe.left - safe.right - dp(680)) / 2)
                .coerceAtLeast(0)
            v.setPadding(safe.left + pad, safe.top, safe.right + pad, safe.bottom)
            insets
        }
        container = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            setOnApplyWindowInsetsListener(applySafeInsets)
        }
        homeHost = FrameLayout(this).apply {
            visibility = View.GONE
            setOnApplyWindowInsetsListener(applySafeInsets)
        }
        pages = FrameLayout(this)
        container.addView(pages, MATCH_PARENT, MATCH_PARENT)
        rootView.addView(liquidBackground, MATCH_PARENT, MATCH_PARENT)
        rootView.addView(container, MATCH_PARENT, MATCH_PARENT)
        rootView.addView(homeHost, MATCH_PARENT, MATCH_PARENT)
        setContentView(rootView)

        vault.ensureMigrated()
        PrnvForeground.loadSavedSessionIntoUi(this)

        unwrapped = state?.getBoolean("unwrapped") == true
        accessStep = state?.getString("accessStep")?.let(AccessStep::valueOf) ?: AccessStep.INTRO
        pendingStart = state?.getBoolean("pendingStart") == true
        pendingCommand = state?.getString("pendingCommand").orEmpty()
        controlsWait.deadline = state?.getLong("controlsDeadline") ?: 0L
        widgetStart = state?.getBoolean("widgetStart") ?: isWidgetStart(intent)
        val saved = state?.getString("page")?.let(Page::valueOf)

        show(
            when {
                live -> Page.HOME
                saved != null -> saved
                !setup.getBoolean("welcomed", false) -> Page.WELCOME
                !setup.getBoolean("finished", false) -> Page.ACCESS
                else -> Page.HOME
            }
        )

        // Cold-start Netflix-style OLENTU splash (<1.4s, tap to skip, never runs on resume/rotation).
        if (state == null && !hasPlayedColdSplash && !live && page == Page.HOME) {
            hasPlayedColdSplash = true
            val splash = OlentuSplashOverlay(
                context = this,
                wordmarkProvider = { (current as? HomeView)?.getWordmarkView() },
                onFinished = {
                    splashOverlay?.let { rootView.removeView(it) }
                    splashOverlay = null
                }
            )
            splashOverlay = splash
            rootView.addView(splash, MATCH_PARENT, MATCH_PARENT)
            rootView.post { splash.startIfNeeded() }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("page", page.name)
        out.putBoolean("unwrapped", (current as? WelcomeView)?.unwrapped ?: unwrapped)
        out.putString("accessStep", accessStep.name)
        out.putBoolean("widgetStart", widgetStart)
        out.putBoolean("pendingStart", pendingStart)
        out.putString("pendingCommand", pendingCommand)
        out.putLong("controlsDeadline", controlsWait.deadline)
    }

    private fun show(next: Page, rebuild: Boolean = false) {
        if (::page.isInitialized && page == next && !rebuild) return
        offerWidget = false
        if (next != Page.SCOPE_AUDIT) {
            setSecureWindow(false)
        }
        page = next
        val intro = (current as? WelcomeView)?.takeIf {
            next == Page.ACCESS && it.width > 0 && ValueAnimator.areAnimatorsEnabled()
        }
        if (intro == null) {
            pages.removeAllViews()
            homeHost.removeAllViews()
        }
        val screen = when (next) {
            Page.WELCOME -> WelcomeView(this, unwrapped) {
                unwrapped = true
                setup.edit().putBoolean("welcomed", true).apply()
                show(Page.ACCESS)
            }
            Page.ACCESS -> SetupView(this, ::goBack, ::enableAccess, ::skip)
            Page.HOME -> HomeView(
                context = this,
                onStart = ::startAgent,
                onStop = ::stopAgent,
                onMicTap = ::onMicButtonTapped,
                onSaveCommand = { command ->
                    config.lastCommand = command
                },
                onOpenApiKeys = { show(Page.API_KEYS) },
                onOpenAccessibility = {
                    accessStep = AccessStep.INTRO
                    show(Page.ACCESS)
                },
                onSubmitAnswer = { answer ->
                    PrnvForeground.active?.submitUserAnswer(answer)
                },
                onWakeToggle = ::onWakeWordToggled,
                onScreenOffToggle = { enabled ->
                    config.listenScreenOff = enabled
                    WakeWordService.active?.updateSensitivity(config.wakeSensitivity)
                    refresh()
                },
                onBootToggle = { enabled ->
                    config.startOnBoot = enabled
                    refresh()
                },
                onVoiceQuestionsToggle = { enabled ->
                    config.voiceQuestionsEnabled = enabled
                    refresh()
                },
                onLanguageSelected = { lang ->
                    config.recognitionLanguage = lang
                    refresh()
                },
                onSensitivitySelected = { sens ->
                    config.wakeSensitivity = sens
                    WakeWordService.active?.updateSensitivity(sens)
                    refresh()
                },
                onPickTtsVoice = ::showTtsVoicePicker,
                onTestTts = ::testTtsVoice,
                onResumeSession = ::resumeSavedSession,
                onDiscardSession = ::discardSavedSession,
                onClearSession = ::clearSavedSessions,
                options = ::options
            ).apply {
                setInitialCommand(config.lastCommand)
            }
            Page.API_KEYS -> ApiKeysView(
                context = this,
                onBack = { show(Page.HOME) },
                onSaveSlot = { provider, index, newApiKey, model, enabled ->
                    vault.updateSlot(provider, index, newApiKey, model, enabled)
                },
                onClearSlot = { provider, index ->
                    vault.clearSlot(provider, index)
                },
                onToggleSlot = { provider, index, enabled ->
                    vault.updateSlot(provider, index, enabled = enabled)
                },
                onTestSlot = { slot, callback ->
                    uiScope.launch {
                        val outcome = testGate.testSlot(slot)
                        val (ok, msg) = ApiVaultPolicy.formatTestResult(outcome)
                        callback(ok, msg)
                    }
                }
            ).apply {
                bindSlots(vault.loadSlots())
            }
            Page.SCOPE_AUDIT -> ScopeAuditView(
                context = this,
                storage = scopeAuditStorage,
                aiGateway = scopeAuditAi,
                uiScope = uiScope,
                onChecklistUpdate = { state -> PrnvForeground.publishExternalChecklist(state) },
                onBack = { show(Page.HOME) },
                onBridgeSecureChanged = ::setSecureWindow
            )
        }
        if (next == Page.HOME || next == Page.API_KEYS || next == Page.SCOPE_AUDIT) {
            liquidBackground.setActive(false)
            liquidBackground.visibility = View.GONE
            rootView.setBackgroundColor(0xFF0A0A0D.toInt())
            container.visibility = View.GONE
            homeHost.visibility = View.VISIBLE
            homeHost.addView(screen, MATCH_PARENT, MATCH_PARENT)
            homeHost.requestApplyInsets()
        } else {
            homeHost.visibility = View.GONE
            container.visibility = View.VISIBLE
            rootView.setBackgroundColor(GlassConfig.BASE_BG)
            if (next == Page.WELCOME) {
                liquidBackground.setActive(false)
                liquidBackground.visibility = View.GONE
            } else if (intro == null) {
                liquidBackground.visibility = View.VISIBLE
                liquidBackground.setActive(true)
            }
            pages.addView(screen, MATCH_PARENT, MATCH_PARENT)
            if (intro != null) {
                intro.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                screen.setBackgroundColor(GlassConfig.BASE_BG)
                screen.translationX = intro.width.toFloat()
                screen.animate().translationX(0f).setDuration(300).setInterpolator(DecelerateInterpolator())
                    .withEndAction {
                        pages.removeView(intro)
                        screen.background = null
                        if (page == Page.ACCESS) {
                            liquidBackground.visibility = View.VISIBLE
                            liquidBackground.setActive(true)
                        }
                    }.start()
            }
            container.scrollTo(0, 0)
        }
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(back)
        if (next == Page.ACCESS || next == Page.API_KEYS || next == Page.SCOPE_AUDIT) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, back)
        }
        refresh()
    }

    private fun goBack() {
        when (page) {
            Page.ACCESS -> {
                if (accessStep != AccessStep.INTRO && controlsEnabled) return finishSetup()
                when (accessStep) {
                    AccessStep.RETRY -> showAccessGuide()
                    AccessStep.GUIDE -> {
                        accessStep = AccessStep.INTRO
                        show(Page.ACCESS, rebuild = true)
                    }
                    AccessStep.INTRO -> {
                        if (setup.getBoolean("finished", false)) {
                            pendingStart = false
                            show(Page.HOME)
                        } else {
                            unwrapped = true
                            show(Page.WELCOME)
                        }
                    }
                }
            }
            Page.API_KEYS -> show(Page.HOME)
            Page.SCOPE_AUDIT -> show(Page.HOME)
            else -> Unit
        }
    }

    private fun refresh() {
        if (page == Page.ACCESS && (accessStep != AccessStep.INTRO || pendingStart) && controlsEnabled) {
            return finishSetup()
        }
        when (val view = current) {
            is SetupView -> {
                val title = getString(R.string.access_title)
                val controlsName = getString(R.string.controls_name)
                if (controlsEnabled) {
                    view.show(
                        title,
                        getString(R.string.access_enabled_detail, controlsName),
                        getString(R.string.continue_label)
                    )
                } else if (accessStep != AccessStep.INTRO) {
                    view.showAccessHelp(
                        accessStep == AccessStep.RETRY,
                        ::openAppInfo,
                        ::showAccessGuide,
                        accessGuide
                    )
                } else {
                    view.show(
                        title,
                        getString(R.string.enable_controls, controlsName),
                        getString(R.string.enable_app_access),
                        canSkip = true
                    )
                }
            }
            is HomeView -> {
                if (controlsWait.deadline != 0L && visible.value === this) {
                    main.removeCallbacks(reconnectTimeout)
                    when (controlsWait.advance(SystemClock.uptimeMillis(), connected, controlsEnabled)) {
                        ControlsWait.Result.ENABLE -> {
                            showError(getString(R.string.error_access_off))
                            return show(Page.ACCESS)
                        }
                        ControlsWait.Result.WAIT -> main.postAtTime(reconnectTimeout, controlsWait.deadline)
                        ControlsWait.Result.READY -> launchServiceAfterNotificationCheck()
                        ControlsWait.Result.TIMEOUT -> {
                            pendingStart = false
                            showError(getString(R.string.controls_timeout))
                        }
                        ControlsWait.Result.IDLE -> Unit
                    }
                }
                if (!widgetStart && !live && !pendingStart && message.isEmpty() && visible.value === this) {
                    offerWidget = offerWidget || StartWidget.takeOffer(this, setup)
                }
                val status = if (controlsWait.deadline != 0L) getString(R.string.controls_wait) else message
                val slots = vault.loadSlots()
                val slotSummary = ApiVaultPolicy.readySummary(slots, System.currentTimeMillis())
                val activeSlot = PrnvForeground.activeSlotLabel.value
                view.show(
                    live = live,
                    pending = pendingStart,
                    controlsEnabled = controlsEnabled,
                    message = status,
                    finalReport = finalReport,
                    voiceSnap = VoiceStateMachine.ui.value,
                    checklistState = PrnvForeground.checklistState.value,
                    config = config,
                    apiKeysSummary = slotSummary,
                    activeSlotLabel = activeSlot,
                    addWidget = if (offerWidget) ::addWidget else null
                )
            }
            is ApiKeysView -> {
                view.bindSlots(vault.loadSlots())
            }
        }
    }

    private fun startAgent(rawCommand: String) {
        if (live || pendingStart) return
        val command = rawCommand.trim()
        config.lastCommand = command

        if (command.isEmpty()) {
            showError(getString(R.string.error_no_command))
            return refresh()
        }
        if (!vault.hasAnyConfiguredKey()) {
            showError(getString(R.string.error_no_key))
            return show(Page.API_KEYS)
        }
        if (!controlsEnabled) {
            showError(getString(R.string.error_access_off))
            pendingCommand = command
            pendingStart = true
            accessStep = AccessStep.INTRO
            return show(Page.ACCESS)
        }

        (current as? HomeView)?.clearCommandAfterStart()
        offerWidget = false
        message = ""
        finalReport = ""
        pendingResume = false
        pendingCommand = command
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun resumeSavedSession() {
        if (live || pendingStart) return
        if (!vault.hasAnyConfiguredKey()) {
            showError(getString(R.string.error_no_key))
            return show(Page.API_KEYS)
        }
        if (!controlsEnabled) {
            showError(getString(R.string.error_access_off))
            accessStep = AccessStep.INTRO
            return show(Page.ACCESS)
        }
        offerWidget = false
        message = ""
        finalReport = ""
        pendingResume = true
        pendingCommand = ""
        pendingStart = true
        controlsWait.begin(SystemClock.uptimeMillis())
        refresh()
    }

    private fun discardSavedSession() {
        if (live || pendingStart) return
        val id = PrnvForeground.checklistState.value.sessionId
        PrnvForeground.discardSavedSession(this, id.ifBlank { null })
        refresh()
    }

    private fun clearSavedSessions() {
        if (live || pendingStart) return
        PrnvForeground.discardSavedSession(this, null)
        finalReport = ""
        message = ""
        refresh()
    }

    private fun stopAgent() {
        pendingStart = false
        controlsWait.deadline = 0L
        val session = PrnvForeground.active
        if (session != null) {
            session.end(getString(R.string.status_stopped))
        } else {
            message = getString(R.string.status_stopped)
            refresh()
        }
    }

    private fun launchServiceAfterNotificationCheck() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !setup.getBoolean("asked_notifications", false)
        ) {
            setup.edit().putBoolean("asked_notifications", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), NOTIFICATIONS)
        } else {
            launchForegroundService()
        }
    }

    private fun launchForegroundService() {
        if (!pendingStart) return
        val doResume = pendingResume
        val command = pendingCommand.ifBlank { config.lastCommand.trim() }
        pendingStart = false
        pendingResume = false
        if (!connected) {
            showError(getString(R.string.controls_timeout))
            return refresh()
        }
        if (live) return refresh()
        val intent = Intent(this, PrnvForeground::class.java).apply {
            if (doResume) putExtra(PrnvForeground.EXTRA_RESUME_SESSION, true)
            else putExtra(PrnvForeground.EXTRA_COMMAND, command)
        }
        startForegroundService(intent)
        refresh()
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        if (code == NOTIFICATIONS && pendingStart) {
            if (grants.firstOrNull() != PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(
                    this,
                    "Notification permission denied. Stop stays available inside OLENTU.",
                    Toast.LENGTH_LONG
                ).show()
            }
            launchForegroundService()
        } else if (code == RECORD_AUDIO_REQ) {
            val action = pendingMicAction
            pendingMicAction = null
            if (grants.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                when (action) {
                    MicAction.START_VOICE_SESSION -> launchVoiceSession()
                    MicAction.ENABLE_WAKE_WORD -> startWakeWordServiceChecked()
                    null -> Unit
                }
            } else {
                if (action == MicAction.ENABLE_WAKE_WORD) config.wakeWordEnabled = false
                showError(getString(R.string.mic_permission_denied))
                refresh()
            }
        }
    }

    private fun onMicButtonTapped() {
        val activeSession = PrnvForeground.active
        if (activeSession != null) {
            startService(Intent(this, PrnvForeground::class.java).setAction(PrnvForeground.ACTION_VOICE_TOGGLE))
            return
        }
        if (config.apiKey.isBlank()) {
            showError(getString(R.string.error_no_key))
            return refresh()
        }
        if (!controlsEnabled) {
            showError(getString(R.string.error_access_off))
            accessStep = AccessStep.INTRO
            return show(Page.ACCESS)
        }
        ensureMicPermission(MicAction.START_VOICE_SESSION) { launchVoiceSession() }
    }

    private fun launchVoiceSession() {
        if (!connected) {
            showError(getString(R.string.error_access_off))
            return refresh()
        }
        finalReport = ""
        message = "Listening…"
        val intent = Intent(this, PrnvForeground::class.java)
            .putExtra(PrnvForeground.EXTRA_START_VOICE, true)
        startForegroundService(intent)
        refresh()
    }

    private fun onWakeWordToggled(enabled: Boolean) {
        if (!enabled) {
            config.wakeWordEnabled = false
            WakeWordService.stopService(this)
            return refresh()
        }
        ensureMicPermission(MicAction.ENABLE_WAKE_WORD) { startWakeWordServiceChecked() }
    }

    private fun startWakeWordServiceChecked() {
        val probe = OnDeviceWakeWordEngine(this, config.wakeSensitivity)
        if (!probe.isAvailable()) {
            config.wakeWordEnabled = false
            showError(getString(R.string.on_device_wake_unavailable))
            return refresh()
        }
        config.wakeWordEnabled = true
        WakeWordService.startFromUserAction(this)
        refresh()
    }

    private fun ensureMicPermission(action: MicAction, onGranted: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            onGranted()
            return
        }
        pendingMicAction = action
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, R.style.GlassOptionsDialog)
            .setTitle(R.string.mic_permission_title)
            .setMessage(R.string.mic_permission_rationale)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), RECORD_AUDIO_REQ)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                pendingMicAction = null
                if (action == MicAction.ENABLE_WAKE_WORD) config.wakeWordEnabled = false
                refresh()
            }
            .show()
            .also { GlassDialogHelper.applyGlass(it, this) }
    }

    private fun showTtsVoicePicker() {
        speaker.listEnglishVoices { voices ->
            runOnUiThread {
                if (voices.isEmpty()) {
                    Toast.makeText(this, R.string.tts_unavailable, Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val labels = arrayOf("Auto (English female preferred)") + voices.map { "${it.name} (${it.locale.displayCountry})" }.toTypedArray()
                dialog?.dismiss()
                dialog = AlertDialog.Builder(this, R.style.GlassOptionsDialog)
                    .setTitle(R.string.setting_tts_voice)
                    .setItems(labels) { _, which ->
                        config.ttsVoiceName = if (which == 0) "" else voices[which - 1].name
                        speaker.configureVoice(config.ttsVoiceName)
                        refresh()
                    }
                    .show()
                    .also { GlassDialogHelper.applyGlass(it, this) }
            }
        }
    }

    private fun testTtsVoice() {
        uiScope.launch {
            val spoke = speaker.speakAndWait(getString(R.string.tts_test_phrase), config.ttsVoiceName)
            if (!spoke) {
                Toast.makeText(this@MainActivity, R.string.tts_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun copyDebugLog() {
        val logText = VoiceDebugLog.buildCopyableLog(packageName)
        val lineCount = VoiceDebugLog.snapshot.value.totalLines
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText("prnv_voice_log", logText))
        Toast.makeText(this, getString(R.string.debug_log_copied, lineCount), Toast.LENGTH_SHORT).show()
    }

    private fun showError(text: String) {
        message = text
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun showAccessGuide() {
        accessStep = AccessStep.GUIDE
        refresh()
    }

    private fun openAppInfo() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)
                )
            )
            accessStep = AccessStep.RETRY
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.app_info_fallback, Toast.LENGTH_LONG).show()
        }
    }

    private fun enableAccess() {
        if (controlsEnabled) return finishSetup()
        try {
            startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .putExtra(":settings:fragment_args_key", controls.flattenToString())
            )
            accessStep = AccessStep.GUIDE
            val hint = if (accessGuide == AccessGuide.ANDROID) R.string.controls_hint else R.string.galaxy_hint
            Toast.makeText(this, getString(hint, getString(R.string.controls_name)), Toast.LENGTH_LONG).show()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.open_accessibility_fallback, Toast.LENGTH_LONG).show()
        }
    }

    private fun skip() {
        pendingStart = false
        finishSetup()
    }

    private fun finishSetup() {
        accessStep = AccessStep.INTRO
        setup.edit().putBoolean("finished", true).apply()
        val resumeStart = pendingStart
        pendingStart = false
        show(Page.HOME)
        if (resumeStart && pendingCommand.isNotBlank()) {
            startAgent(pendingCommand)
        }
    }

    private fun addWidget() {
        offerWidget = false
        refresh()
        if (!StartWidget.requestPin(this, setup)) {
            dialog = AlertDialog.Builder(this, R.style.GlassOptionsDialog)
                .setTitle(R.string.add_widget)
                .setMessage(R.string.manual_widget)
                .setPositiveButton(android.R.string.ok, null)
                .show()
                .also { GlassDialogHelper.applyGlass(it, this) }
        }
    }

    private fun addTile() {
        val manager = getSystemService(StatusBarManager::class.java)
        if (manager == null) {
            Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            return
        }
        manager.requestAddTileService(
            ComponentName(this, StartTile::class.java),
            getString(R.string.app_name),
            Icon.createWithResource(this, R.drawable.notification_cursor),
            mainExecutor
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED ->
                    Toast.makeText(this, R.string.tile_already_added, Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, R.string.manual_tile, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun options(anchor: View) {
        if (popup != null) return
        val options = PopupMenu(this, anchor, Gravity.END, 0, R.style.GlassPopupMenu)
        val home = current as? HomeView
        if (home != null) {
            options.menu.add(R.string.api_keys_menu).setOnMenuItemClickListener {
                show(Page.API_KEYS)
                true
            }
            options.menu.add(R.string.scope_audit_menu).setOnMenuItemClickListener {
                show(Page.SCOPE_AUDIT)
                true
            }
            val label = if (home.isSettingsExpanded()) "Hide settings" else getString(R.string.settings_menu)
            options.menu.add(label).setOnMenuItemClickListener {
                home.setSettingsExpanded(!home.isSettingsExpanded())
                true
            }
            if (!live && !pendingStart && PrnvForeground.checklistState.value.steps.isNotEmpty()) {
                options.menu.add(R.string.clear_session_menu).setOnMenuItemClickListener {
                    clearSavedSessions()
                    true
                }
            }
        }
        if (!live && !pendingStart) {
            options.menu.add(R.string.enable_access_menu).setOnMenuItemClickListener {
                accessStep = AccessStep.INTRO
                show(Page.ACCESS)
                true
            }
            options.menu.add(R.string.add_widget).setOnMenuItemClickListener {
                addWidget()
                true
            }
            options.menu.add(R.string.add_tile).setOnMenuItemClickListener {
                addTile()
                true
            }
            if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
                options.menu.add(R.string.replay_setup).setOnMenuItemClickListener {
                    unwrapped = false
                    show(Page.WELCOME)
                    true
                }
            }
        }
        options.setOnDismissListener { popup = null }
        popup = options
        options.show()
    }

    private fun isWidgetStart(source: Intent) =
        source.component?.className == "$packageName.WidgetStart" &&
            source.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widgetStart = isWidgetStart(intent)
    }

    override fun onResume() {
        super.onResume()
        visible.value = this
        if (!live) PrnvForeground.loadSavedSessionIntoUi(this)
        (current as? HomeView)?.setAppForeground(true)
        (current as? ApiKeysView)?.startTicker()
        refresh()
        voiceUiJob?.cancel()
        voiceUiJob = uiScope.launch {
            VoiceStateMachine.ui.collect { refresh() }
        }
        checklistUiJob?.cancel()
        checklistUiJob = uiScope.launch {
            PrnvForeground.checklistState.collect { refresh() }
        }
        slotLabelUiJob?.cancel()
        slotLabelUiJob = uiScope.launch {
            PrnvForeground.activeSlotLabel.collect { refresh() }
        }
        if (intent?.getBooleanExtra(EXTRA_START_WAKE_PROMPT, false) == true) {
            intent.removeExtra(EXTRA_START_WAKE_PROMPT)
            if (config.wakeWordEnabled && WakeWordService.active == null) {
                ensureMicPermission(MicAction.ENABLE_WAKE_WORD) { startWakeWordServiceChecked() }
            }
        }
        if (widgetStart) {
            widgetStart = false
            if (page == Page.HOME && !live && !pendingStart) {
                dialog?.dismiss()
                if (config.lastCommand.isNotBlank() && vault.hasAnyConfiguredKey()) {
                    startAgent(config.lastCommand)
                }
            }
        }
    }

    override fun onPause() {
        voiceUiJob?.cancel()
        voiceUiJob = null
        checklistUiJob?.cancel()
        checklistUiJob = null
        slotLabelUiJob?.cancel()
        slotLabelUiJob = null
        (current as? HomeView)?.setAppForeground(false)
        (current as? ApiKeysView)?.stopTicker()
        main.removeCallbacks(reconnectTimeout)
        popup?.dismiss()
        offerWidget = false
        visible.compareAndSet(this, null)
        super.onPause()
    }

    override fun onDestroy() {
        splashOverlay?.skip()
        splashOverlay = null
        dialog?.dismiss()
        speaker.release()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setSecureWindow(enabled: Boolean) {
        if (enabled) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    companion object {
        const val EXTRA_START_WAKE_PROMPT = "start_wake_prompt"
        private const val NOTIFICATIONS = 1
        private const val RECORD_AUDIO_REQ = 2
        private var hasPlayedColdSplash = false
        private val visible = MutableStateFlow<MainActivity?>(null)
        private var message = ""
        private var finalReport = ""

        internal fun isServiceEnabled(resolver: ContentResolver, service: ComponentName): Boolean {
            val enabled = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            return enabled?.split(':')?.any { ComponentName.unflattenFromString(it) == service } == true
        }

        fun update(text: String? = null) {
            if (text != null) message = text
            visible.value?.runOnUiThread { visible.value?.refresh() }
        }

        fun showFinalReport(report: String, shortStatus: String) {
            finalReport = report
            message = shortStatus
            visible.value?.runOnUiThread { visible.value?.refresh() }
        }
    }
}
