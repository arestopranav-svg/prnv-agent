package com.prnv.agent.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.prnv.agent.AgentConfig
import com.prnv.agent.MainActivity
import com.prnv.agent.R

/**
 * Best-effort boot handler: Android 15+ blocks starting a microphone foreground service directly
 * from BOOT_COMPLETED, so we post a one-tap notification to open PRNV Agent and start listening.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        com.prnv.agent.night.NightDutyBootHelper.onSystemEvent(context, action)
        if (action != Intent.ACTION_BOOT_COMPLETED) return
        val config = AgentConfig(context)
        if (!config.startOnBoot || !config.wakeWordEnabled) return

        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.notification_channel_wake),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
        val openIntent = PendingIntent.getActivity(
            context,
            20,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_START_WAKE_PROMPT, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(context.getString(R.string.wake_boot_title))
            .setContentText(context.getString(R.string.wake_boot_body))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    private companion object {
        const val CHANNEL_ID = "wake_word_boot"
        const val NOTIFICATION_ID = 3
    }
}
