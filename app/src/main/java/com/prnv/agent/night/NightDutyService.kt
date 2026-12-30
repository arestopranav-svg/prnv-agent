package com.prnv.agent.night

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
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.prnv.agent.ApiVaultStorage
import com.prnv.agent.MainActivity
import com.prnv.agent.R
import com.prnv.agent.core.ApiKeyRedactor
import com.prnv.agent.core.audit.ApiVaultNightDutyBoss
import com.prnv.agent.core.audit.NightDutyConstants
import com.prnv.agent.core.audit.NightDutyCoordinator
import com.prnv.agent.core.audit.NightDutyEnvironment
import com.prnv.agent.core.audit.NightDutyState
import com.prnv.agent.core.audit.NightDutyStatus
import com.prnv.agent.core.audit.NightEnvelopeValidator
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service for OLENTU Update 8 ("Night Duty").
 * - Uses foregroundServiceType="specialUse" (no 6-hour dataSync timeout on targetSdk 35–37).
 * - Displays persistent notification with state, current program, and Stop action button.
 * - Acquires bounded 10-minute PARTIAL_WAKE_LOCK chunks (always released on pause/stop/destroy).
 * - Watches validated network, battery/charging level, and clock/timezone changes.
 * - Runs HTTP/TLS checks ONLY — zero phone taps or browser automation.
 */
class NightDutyService : Service() {
    companion object {
        const val ACTION_START = "com.prnv.agent.night.START"
        const val ACTION_RESUME = "com.prnv.agent.night.RESUME"
        const val ACTION_STOP = "com.prnv.agent.night.STOP"
        const val CHANNEL_ID = "olentu_night_duty"
        const val NOTIFICATION_ID = 48

        private val runningFlow = MutableStateFlow(false)
        val isRunningFlow = runningFlow.asStateFlow()

        private val stateFlow = MutableStateFlow<NightDutyState?>(null)
        val latestStateFlow = stateFlow.asStateFlow()

        fun start(context: Context, resume: Boolean = false) {
            val intent = Intent(context, NightDutyService::class.java)
                .setAction(if (resume) ACTION_RESUME else ACTION_START)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            NightDutyStorage(context).markStoppedByUser("Stopped by user.")
            val intent = Intent(context, NightDutyService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }
    }

    private val stopFlag = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var storage: NightDutyStorage
    private lateinit var vaultStorage: ApiVaultStorage
    private var wakeLock: PowerManager.WakeLock? = null
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var timeReceiverRegistered = false
    @Volatile
    private var networkValidated = false

    private val timeChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED) {
                val cur = storage.loadState()
                if (cur != null && cur.running) {
                    val paused = cur.copy(
                        status = NightDutyStatus.PAUSED_TIME_UNTRUSTED,
                        statusReason = "Clock or time zone changed — time cannot be trusted; paused.",
                        updatedAtMs = System.currentTimeMillis()
                    )
                    storage.saveState(paused)
                    stateFlow.value = paused
                    updateNotification(paused)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        storage = NightDutyStorage(this)
        vaultStorage = ApiVaultStorage(this)
        ensureChannel()
        registerNetworkMonitor()
        registerTimeReceiver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopFlag.set(true)
                storage.markStoppedByUser("Stopped by user.")
                releaseWakeLock()
                runningFlow.value = false
                stateFlow.value = storage.loadState()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val isResume = intent?.action == ACTION_RESUME || intent?.action == null
        val plan = storage.loadPlan()
        if (plan == null || !plan.confirmedByUser) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (storage.isStoppedByUser()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (isResume) {
            val savedState = storage.loadState()
            if (savedState == null || savedState.dutyId != plan.dutyId || !savedState.running || savedState.stoppedByUser) {
                stopSelf()
                return START_NOT_STICKY
            }
            val now = System.currentTimeMillis()
            val anyValid = plan.entries.any { entry ->
                val used = storage.loadProgramCheckpoint(entry.id)?.requestsUsed ?: 0
                NightEnvelopeValidator.validate(entry.envelope, entry.profile, now, used) is
                    NightEnvelopeValidator.ValidationResult.Valid || now < plan.startTimeMs
            }
            if (!anyValid && now > plan.endTimeMs) {
                stopSelf()
                return START_NOT_STICKY
            }
        }

        startForeground(
            NOTIFICATION_ID,
            buildNotification("Starting Night Duty…", "Preparing queue"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        runningFlow.value = true
        stopFlag.set(false)
        renewWakeLockChunk()

        val env = object : NightDutyEnvironment {
            override fun isNetworkValidated(): Boolean = checkValidatedNetwork()
            override fun batteryPercent(): Int = readBatteryState().first
            override fun isCharging(): Boolean = readBatteryState().second
            override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
            override fun timezoneId(): String = TimeZone.getDefault().id
        }
        val boss = ApiVaultNightDutyBoss(
            caller = NightDutyBossAdapter(vaultStorage),
            maxBossCalls = plan.effectiveMaxBossCalls()
        )
        val coordinator = NightDutyCoordinator(
            environment = env,
            persistence = storage,
            boss = boss,
            waitPollMs = NightDutyConstants.NETWORK_RETRY_POLL_MS,
            onStatusUpdate = { st ->
                stateFlow.value = st
                updateNotification(st)
                if (st.status == NightDutyStatus.RUNNING) {
                    renewWakeLockChunk()
                } else {
                    releaseWakeLock()
                }
            }
        )

        worker.submit {
            try {
                coordinator.run(plan = plan, stopFlag = stopFlag, isResume = isResume)
            } catch (e: Exception) {
                val cur = storage.loadState()
                if (cur != null) {
                    val err = cur.copy(
                        status = NightDutyStatus.ERROR,
                        running = false,
                        statusReason = ApiKeyRedactor.redact("Night Duty stopped: ${e.javaClass.simpleName}"),
                        updatedAtMs = System.currentTimeMillis()
                    )
                    storage.saveState(err)
                    stateFlow.value = err
                    updateNotification(err)
                }
            } finally {
                releaseWakeLock()
                runningFlow.value = false
                val finalState = storage.loadState()
                if (finalState != null) {
                    postFinishedSummary(finalState)
                }
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        stopFlag.set(true)
        releaseWakeLock()
        unregisterNetworkMonitor()
        unregisterTimeReceiver()
        worker.shutdownNow()
        runningFlow.value = false
        super.onDestroy()
    }

    private fun renewWakeLockChunk() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java) ?: return
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "olentu:night_duty")
                    .apply { setReferenceCounted(false) }
            }
            // Always time-limited chunk so wake lock can never stay stuck forever.
            wakeLock?.acquire(NightDutyConstants.WAKE_LOCK_CHUNK_MS)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    private fun registerNetworkMonitor() {
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        networkValidated = checkValidatedNetwork()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                networkValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }

            override fun onLost(network: Network) {
                networkValidated = checkValidatedNetwork()
            }
        }
        networkCallback = cb
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching { connectivityManager?.registerNetworkCallback(req, cb) }
    }

    private fun unregisterNetworkMonitor() {
        val cb = networkCallback ?: return
        runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        networkCallback = null
    }

    private fun registerTimeReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        runCatching {
            registerReceiver(timeChangeReceiver, filter, RECEIVER_NOT_EXPORTED)
            timeReceiverRegistered = true
        }
    }

    private fun unregisterTimeReceiver() {
        if (!timeReceiverRegistered) return
        runCatching { unregisterReceiver(timeChangeReceiver) }
        timeReceiverRegistered = false
    }

    private fun checkValidatedNetwork(): Boolean {
        val cm = connectivityManager ?: getSystemService(ConnectivityManager::class.java) ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun readBatteryState(): Pair<Int, Boolean> {
        val bm = getSystemService(BatteryManager::class.java)
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
        val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = pct ?: run {
            val l = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
            val s = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
            (l * 100) / s
        }
        val status = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            (bm?.isCharging == true)
        return level to charging
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.night_duty_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    private fun buildNotification(title: String, body: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            401,
            Intent(this, NightDutyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this,
            402,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(ApiKeyRedactor.redact(title).take(60))
            .setContentText(ApiKeyRedactor.redact(body).take(140))
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, getString(R.string.stop_agent), stopIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(state: NightDutyState) {
        val title = "Night Duty: ${state.status.name.replace('_', ' ')}"
        val body = buildString {
            if (state.currentProgramName.isNotBlank()) append(state.currentProgramName).append(" — ")
            append(state.statusReason.ifBlank { "Active" })
        }
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, buildNotification(title, body))
    }

    private fun postFinishedSummary(state: NightDutyState) {
        val openIntent = PendingIntent.getActivity(
            this,
            403,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle("Night Duty ${state.status.name.replace('_', ' ').lowercase()}")
            .setContentText(ApiKeyRedactor.redact(state.statusReason.ifBlank { "Morning report ready." }).take(140))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notif)
    }
}
