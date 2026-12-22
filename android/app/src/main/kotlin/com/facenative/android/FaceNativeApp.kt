package com.facenative.android

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.facenative.android.core.FaceNativeRepository
import com.facenative.android.telecom.TelecomHelper

class FaceNativeApp : Application() {
    lateinit var repository: FaceNativeRepository
        private set

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
        TelecomHelper.registerPhoneAccount(this)
        repository = FaceNativeRepository.getInstance(this)
    }

    private fun createNotificationChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val pushChannel = NotificationChannel(
            CHANNEL_PUSH,
            getString(R.string.notif_channel_push),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
            description = "Keeps the Apple APNs socket alive for incoming FaceTime calls"
        }
        val callChannel = NotificationChannel(
            CHANNEL_CALLS,
            getString(R.string.notif_channel_calls),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Incoming and active FaceTime calls"
            enableVibration(true)
            setSound(null, null)
        }
        nm.createNotificationChannel(pushChannel)
        nm.createNotificationChannel(callChannel)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_MISSED,
                getString(R.string.notif_channel_missed),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    companion object {
        const val CHANNEL_PUSH = "facenative_push"
        const val CHANNEL_MISSED = "facenative_missed"
        const val CHANNEL_CALLS = "facenative_calls"
    }
}
