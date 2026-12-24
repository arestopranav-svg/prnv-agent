package com.prnv.agent.core

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import com.prnv.agent.AgentConfig
import com.prnv.agent.MainActivity
import com.prnv.agent.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Foreground service (type="microphone") hosting the offline WakeWordEngine.
 * Persistent notification: "Anisha is listening" with Pause/Resume and Stop actions.
 * Pauses automatically during calls and whenever TTS or the command recognizer holds the mic.
 */
class WakeWordService : Service() {
    companion object {
        const val ACTION_START = "com.prnv.agent.WAKE_START"
        const val ACTION_PAUSE = "com.prnv.agent.WAKE_PAUSE"
        const val ACTION_RESUME = "com.prnv.agent.WAKE_RESUME"
        const val ACTION_STOP = "com.prnv.agent.WAKE_STOP"

        private const val CHANNEL_ID = "wake_word_channel"
        private const val NOTIFICATION_ID = 2

        @Volatile
        var active: WakeWordService? = null
            private set

        fun startFromUserAction(context: Context) {
            val intent = Intent(context, WakeWordService::class.java).setAction(ACTION_START)
            context.startForegroundService(intent)
        }

        fun pauseIfRunning(context: Context) {
            active?.pauseListening()
        }

        fun resumeIfRunning(context: Context) {
            active?.resumeListeningIfEnabled()
        }

        fun stopService(context: Context) {
            active?.let {
                it.stopEverything()
                return
            }
            context.stopService(Intent(context, WakeWordService::class.java))
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var config: AgentConfig
    private var engine: WakeWordEngine? = null
    private var speaker: AgentSpeaker? = null
    private var audioManager: AudioManager? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var pausedByUser = false

    private val modeListener = AudioManager.OnModeChangedListener { mode ->
        val inCall = mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE
        VoiceStateMachine.setInPhoneCall(inCall)
        if (inCall) {
            engine?.pause()
            VoiceStateMachine.setWakeStatus("Paused during call")
            updateNotification(paused = true, body = "Paused during phone call.")
        } else if (!pausedByUser && PrnvForeground.active == null) {
            engine?.resume()
            VoiceStateMachine.setWakeStatus("Listening offline")
            updateNotification(paused = false)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        config = AgentConfig(this)
        audioManager = getSystemService(AudioManager::class.java)
        speaker = AgentSpeaker(this)
        audioManager?.addOnModeChangedListener(mainExecutor, modeListener)
        val initialMode = audioManager?.mode ?: AudioManager.MODE_NORMAL
        VoiceStateMachine.setInPhoneCall(
            initialMode == AudioManager.MODE_IN_CALL ||
                initialMode == AudioManager.MODE_IN_COMMUNICATION ||
                initialMode == AudioManager.MODE_RINGTONE
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                config.wakeWordEnabled = false
                stopEverything()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                pausedByUser = true
                engine?.pause()
                VoiceStateMachine.setWakeStatus("Paused")
                updateNotification(paused = true)
                return START_STICKY
            }
            ACTION_RESUME -> {
                pausedByUser = false
                resumeListeningIfEnabled()
                return START_STICKY
            }
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            notifyError(getString(R.string.mic_permission_denied))
            stopSelf()
            return START_NOT_STICKY
        }

        val wakeEngine: WakeWordEngine = engine ?: OnDeviceWakeWordEngine(this, config.wakeSensitivity).also {
            engine = it
        }
        if (!wakeEngine.isAvailable()) {
            config.wakeWordEnabled = false
            notifyError(getString(R.string.on_device_wake_unavailable))
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(paused = false),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } catch (e: RuntimeException) {
            Log.w(AgentConstants.LOG_TAG, "wake_fgs_start_denied: ${e.javaClass.simpleName}")
            notifyError("Android blocked microphone wake-word start from background.")
            stopSelf()
            return START_NOT_STICKY
        }

        active = this
        pausedByUser = false
        wakeEngine.setSensitivity(config.wakeSensitivity)
        VoiceStateMachine.transitionTo(VoiceStateMachine.State.WAKE_LISTENING)
        manageScreenOffWakeLock()

        wakeEngine.start(object : WakeWordEngine.Listener {
            override fun onWakeDetected(confidence: Float) {
                handleWakeTriggered()
            }

            override fun onAudioLevel(level: Float) {
                if (VoiceStateMachine.currentState() == VoiceStateMachine.State.WAKE_LISTENING) {
                    VoiceStateMachine.setRmsLevel(level)
                }
            }

            override fun onSpectrumBands(bands: DoubleArray) {
                // Available for visualizers attached to wake engine.
            }

            override fun onStatusChanged(status: String) {
                VoiceStateMachine.setWakeStatus(status)
            }

            override fun onUnavailable(reason: String) {
                config.wakeWordEnabled = false
                notifyError(reason)
                stopEverything()
            }
        })
        MainActivity.update()
        return START_STICKY
    }

    private fun handleWakeTriggered() {
        val currentState = VoiceStateMachine.currentState()
        if (currentState in setOf(
                VoiceStateMachine.State.LISTENING_COMMAND,
                VoiceStateMachine.State.TASK_RUNNING,
                VoiceStateMachine.State.ASKING,
                VoiceStateMachine.State.CONFIRMING,
                VoiceStateMachine.State.SPEAKING
            )
        ) {
            VoiceDebugLog.event("wake_ignored_busy", "state=$currentState")
            return
        }
        VoiceDebugLog.startSession("WAKE", forceNew = true)
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val screenOff = power != null && !power.isInteractive
        val locked = keyguard?.isKeyguardLocked == true
        VoiceDebugLog.event("wake_handoff", "screenOff=$screenOff locked=$locked listenScreenOff=${config.listenScreenOff} micOwner=${VoiceStateMachine.currentMicOwner()}")

        if (screenOff && !config.listenScreenOff) {
            VoiceDebugLog.event("wake_skip_screen_off")
            engine?.resume()
            return
        }

        engine?.pause()
        VoiceDebugLog.event("wake_after_engine_pause", "micOwner=${VoiceStateMachine.currentMicOwner()}")
        scope.launch {
            if (locked) {
                VoiceDebugLog.event("wake_locked_prompt")
                VoiceStateMachine.setWakeStatus(getString(R.string.unlock_phone_prompt))
                speaker?.speakAndWait(getString(R.string.unlock_phone_prompt), config.ttsVoiceName)
                resumeListeningIfEnabled()
                return@launch
            }
            if (screenOff) {
                brieflyWakeScreen()
            }
            // Say "Yes boss" before opening the live command microphone.
            val spoke = speaker?.speakAndWait(getString(R.string.yes_boss), config.ttsVoiceName) ?: false
            VoiceDebugLog.event("wake_yes_boss_done", "spoke=$spoke ttsActive=${VoiceStateMachine.isTtsActive()} guardRemainMs=${VoiceStateMachine.ttsGuardRemainingMs()}")

            val launchIntent = Intent(this@WakeWordService, PrnvForeground::class.java)
                .putExtra(PrnvForeground.EXTRA_START_VOICE, true)
                .putExtra(PrnvForeground.EXTRA_FROM_WAKE, true)
            try {
                startForegroundService(launchIntent)
                VoiceDebugLog.event("wake_fg_launch_ok")
            } catch (e: RuntimeException) {
                Log.w(AgentConstants.LOG_TAG, "wake_launch_agent_failed: ${e.javaClass.simpleName}")
                VoiceDebugLog.event("wake_fg_launch_err", e.javaClass.simpleName)
                VoiceDebugLog.setLastError("wake_launch_agent_failed: ${e.javaClass.simpleName}")
                notifyError("Could not start Anisha from wake word. Open PRNV Agent.")
                resumeListeningIfEnabled()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun brieflyWakeScreen() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        runCatching {
            val screenLock = pm.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "prnv:wake_screen"
            )
            screenLock.acquire(5_000L)
        }
    }

    private fun manageScreenOffWakeLock() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (config.listenScreenOff) {
            if (wakeLock?.isHeld != true) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "prnv:wake_word_cpu").apply {
                    setReferenceCounted(false)
                    acquire(60 * 60 * 1000L) // Refresh cap: 1 hour
                }
            }
        } else {
            wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
            wakeLock = null
        }
    }

    fun updateSensitivity(sensitivity: String) {
        engine?.setSensitivity(sensitivity)
        manageScreenOffWakeLock()
    }

    fun pauseListening() {
        engine?.pause()
        VoiceStateMachine.setWakeStatus("Paused")
        updateNotification(paused = true)
    }

    fun resumeListeningIfEnabled() {
        if (pausedByUser || !config.wakeWordEnabled || PrnvForeground.active != null) return
        if (VoiceStateMachine.isInPhoneCall()) return
        manageScreenOffWakeLock()
        VoiceStateMachine.transitionTo(VoiceStateMachine.State.WAKE_LISTENING)
        engine?.resume()
        updateNotification(paused = false)
    }

    private fun notifyError(text: String) {
        VoiceStateMachine.setWakeStatus(text)
        MainActivity.update(text)
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_wake),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun buildNotification(paused: Boolean, body: String? = null): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val toggleAction = if (paused) ACTION_RESUME else ACTION_PAUSE
        val toggleLabel = getString(if (paused) R.string.wake_resume else R.string.wake_pause)
        val toggleIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, javaClass).setAction(toggleAction),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            12,
            Intent(this, javaClass).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.wake_listening_title))
            .setContentText(body ?: getString(if (paused) R.string.wake_paused_body else R.string.wake_listening_body))
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, toggleLabel, toggleIntent).build())
            .addAction(Notification.Action.Builder(null, getString(R.string.stop_agent), stopIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(paused: Boolean, body: String? = null) {
        if (active !== this) return
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(paused, body))
    }

    private fun stopEverything() {
        active = null
        engine?.stop()
        engine = null
        speaker?.release()
        speaker = null
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        if (PrnvForeground.active == null) {
            VoiceStateMachine.transitionTo(VoiceStateMachine.State.IDLE)
        }
        VoiceStateMachine.setWakeStatus("Off")
        MainActivity.update()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        audioManager?.removeOnModeChangedListener(modeListener)
        stopEverything()
        scope.cancel()
        super.onDestroy()
    }
}
