package com.facenative.android.core

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.facenative.android.FaceNativeApp
import com.facenative.android.MainActivity
import com.facenative.android.R

internal object MissedCalls {
    const val OPEN = "com.facenative.android.MISSED_CALLS"
    private const val TAG = "missed_call:"

    fun notify(context: Context, entry: CallLogEntry, name: String) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(
            context, 40, Intent(context, MainActivity::class.java)
                .setAction(OPEN)
                // Not CLEAR_TOP: that would close the screen of a call still going on.
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val kind = if (entry.isVideo) "FaceTime video call" else "FaceTime audio call"
        val notification = Notification.Builder(context, FaceNativeApp.CHANNEL_MISSED)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setContentTitle(name)
            .setContentText("Missed $kind")
            .setCategory(Notification.CATEGORY_MISSED_CALL)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setWhen(entry.startedAtMs)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        // One per caller, so several missed calls from one person stay a single line.
        context.getSystemService(NotificationManager::class.java)
            ?.notify(TAG + handleKey(entry.peerHandle), 0, notification)
    }

    /** Seen in the app, so the shade no longer needs them. */
    fun clear(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.activeNotifications.filter { it.tag?.startsWith(TAG) == true }.forEach { manager.cancel(it.tag, it.id) }
    }
}
