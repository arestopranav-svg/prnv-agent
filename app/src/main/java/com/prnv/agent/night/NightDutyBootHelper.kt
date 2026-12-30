package com.prnv.agent.night

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.os.UserManager
import com.prnv.agent.MainActivity
import com.prnv.agent.R
import com.prnv.agent.core.audit.NightDutyStatus
import com.prnv.agent.core.audit.NightEnvelopeValidator
import com.prnv.agent.core.audit.TimeTrustChecker
import java.util.TimeZone

/**
 * Handles boot, first unlock after reboot, and clock/time zone broadcasts for Night Duty.
 * - Direct-boot safe: never touches credential-encrypted storage while the user is locked.
 * - Resumes ONLY if Night Duty was running, NOT stopped by user, time is trusted, and envelope passes.
 * - If Android restricts FGS launch from background/boot, posts a safe one-tap resume notification.
 */
object NightDutyBootHelper {
    private const val RESUME_NOTIF_ID = 49

    fun onSystemEvent(context: Context, action: String?) {
        val um = context.getSystemService(UserManager::class.java)
        if (um != null && !um.isUserUnlocked) {
            // Wait for ACTION_USER_UNLOCKED — do not access credential-encrypted storage yet.
            return
        }
        val storage = NightDutyStorage(context)
        val state = storage.loadState() ?: return
        val plan = storage.loadPlan() ?: return
        if (storage.isStoppedByUser() || state.stoppedByUser || !state.running) return

        when (action) {
            Intent.ACTION_TIME_CHANGED, Intent.ACTION_TIMEZONE_CHANGED -> {
                val trust = TimeTrustChecker.check(
                    anchor = state.timeAnchor,
                    nowWallMs = System.currentTimeMillis(),
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    currentTimezoneId = TimeZone.getDefault().id
                )
                val reason = if (trust is TimeTrustChecker.Result.Untrusted) {
                    trust.reason
                } else {
                    "Clock or time zone changed — time cannot be trusted; paused."
                }
                storage.saveState(
                    state.copy(
                        status = NightDutyStatus.PAUSED_TIME_UNTRUSTED,
                        running = true,
                        statusReason = reason,
                        updatedAtMs = System.currentTimeMillis()
                    )
                )
                postTapNotification(context, "Night Duty paused", reason)
                return
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_USER_UNLOCKED -> {
                val now = System.currentTimeMillis()
                val trust = TimeTrustChecker.check(
                    anchor = state.timeAnchor,
                    nowWallMs = now,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    currentTimezoneId = TimeZone.getDefault().id
                )
                if (trust is TimeTrustChecker.Result.Untrusted) {
                    storage.saveState(
                        state.copy(
                            status = NightDutyStatus.PAUSED_TIME_UNTRUSTED,
                            running = true,
                            statusReason = trust.reason,
                            updatedAtMs = now
                        )
                    )
                    postTapNotification(context, "Night Duty paused", trust.reason)
                    return
                }
                if (now > plan.endTimeMs) {
                    storage.saveState(
                        state.copy(
                            status = NightDutyStatus.EXPIRED,
                            running = false,
                            statusReason = "Night Duty window expired while device was off.",
                            updatedAtMs = now
                        )
                    )
                    return
                }
                val hasValidEnvelope = plan.entries.any { entry ->
                    val used = storage.loadProgramCheckpoint(entry.id)?.requestsUsed ?: 0
                    NightEnvelopeValidator.validate(entry.envelope, entry.profile, now, used) is
                        NightEnvelopeValidator.ValidationResult.Valid || now < plan.startTimeMs
                }
                if (!hasValidEnvelope) return

                try {
                    NightDutyService.start(context, resume = true)
                } catch (_: ForegroundServiceStartNotAllowedException) {
                    postTapNotification(
                        context,
                        "Tap to resume Night Duty",
                        "Android blocked auto-start after reboot. Tap to open OLENTU and resume."
                    )
                } catch (_: IllegalStateException) {
                    postTapNotification(
                        context,
                        "Tap to resume Night Duty",
                        "Tap to open OLENTU and resume your active Night Duty queue."
                    )
                }
            }
        }
    }

    private fun postTapNotification(context: Context, title: String, body: String) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(
                NightDutyService.CHANNEL_ID,
                context.getString(R.string.night_duty_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        val openIntent = PendingIntent.getActivity(
            context,
            409,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = Notification.Builder(context, NightDutyService.CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(title.take(60))
            .setContentText(body.take(140))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        nm.notify(RESUME_NOTIF_ID, notif)
    }
}
