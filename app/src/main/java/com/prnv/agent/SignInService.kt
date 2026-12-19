package com.prnv.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent

/** Keep Android from freezing the loopback listener while the browser or authenticator is in front. */
class SignInService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val channel = NotificationChannel("sign_in", getString(R.string.sign_in_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = Notification.Builder(this, channel.id)
            .setSmallIcon(R.drawable.notification_cursor)
            .setContentTitle(getString(R.string.signing_in))
            .setOngoing(true)
            .build()
        startForeground(2, notification)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) { stopSelf(startId) }
    override fun onTimeout(startId: Int, fgsType: Int) { stopSelf(startId) }
}
