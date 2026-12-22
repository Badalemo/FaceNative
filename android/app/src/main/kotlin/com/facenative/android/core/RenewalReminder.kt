package com.facenative.android.core

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.facenative.android.R
import com.facenative.android.MainActivity

class RenewalReminder : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val prefs = context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)
        val at = prefs.getLong("at", 0)
        if (at > 0) {
            schedule(context, at, prefs.getBoolean("failed", false))
            if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
                PushForegroundService.offerReopen(context)
            }
        }
    }

    companion object {
        private const val CHANNEL = "registration_renewal"
        private const val ID = 6401
        const val OPEN = "com.facenative.android.RENEWAL"

        @Synchronized
        fun update(context: Context, status: RegistrationStatus) {
            val prefs = context.getSharedPreferences(CHANNEL, Context.MODE_PRIVATE)
            val at = if (status.failed) 1L else status.reminderAt ?: 0L
            prefs.edit().putLong("at", at).putBoolean("failed", status.failed).apply()
            schedule(context, at, status.failed)
        }

        private fun schedule(context: Context, at: Long, failed: Boolean) {
            val alarms = context.getSystemService(AlarmManager::class.java) ?: return
            val notifications = context.getSystemService(NotificationManager::class.java) ?: return
            val alarm = PendingIntent.getBroadcast(context, ID,
                Intent(context, RenewalReminder::class.java), PendingIntent.FLAG_IMMUTABLE)
            alarms.cancel(alarm)
            if (at == 0L || at > System.currentTimeMillis() / 1000) {
                notifications.cancel(ID)
                if (at > 0) alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at * 1000, alarm)
                return
            }
            if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, "Registration reminders", NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = PendingIntent.getActivity(context, ID,
                Intent(context, MainActivity::class.java).setAction(OPEN)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val body = if (failed) "Open FaceNative to check registration and relay availability."
                else "Bring your iPhone online before the next scheduled renewal."
            notifications.notify(ID, Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_call)
                .setContentTitle(if (failed) "FaceTime registration needs attention" else "FaceTime renewal due soon")
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentText(body)
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build())
        }
    }
}
