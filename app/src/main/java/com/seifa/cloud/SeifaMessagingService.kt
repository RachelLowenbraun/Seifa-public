package com.seifa.cloud

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.seifa.MainActivity
import com.seifa.R
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

const val CIRCLE_ALERT_CHANNEL_ID = "seifa_circle_alerts"

/**
 * Push notifications from Seifa's server: a Safety Circle alert for a
 * driver this person is a member of, or its all-clear.
 */
@AndroidEntryPoint
class SeifaMessagingService : FirebaseMessagingService() {

    @Inject lateinit var sync: CloudSync

    override fun onNewToken(token: String) {
        sync.saveToken(token)
    }

    @Inject lateinit var circleAlerts: CircleAlertWatcher

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        // Safety Circle alert / all-clear from Seifa's server: same alarm as the live path.
        if (data["type"] == "alert" || data["type"] == "clear") {
            circleAlerts.notifyFromPush(data)
            return
        }
        val title = data["title"] ?: message.notification?.title ?: getString(R.string.circle_push_title)
        val body = data["body"] ?: message.notification?.body ?: return
        val urgent = data["type"] == "alert"

        val nm = getSystemService(NotificationManager::class.java)
        CircleAlertWatcher.createChannel(this)
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, CIRCLE_ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_seifa)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(if (urgent) NotificationCompat.PRIORITY_MAX else NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(if (urgent) NotificationCompat.CATEGORY_ALARM else NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify((data["alertId"] ?: "seifa").hashCode(), n) }
    }
}
