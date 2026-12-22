package com.facenative.android.core

import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.IBinder
import android.util.Log
import com.facenative.android.R
import com.facenative.android.FaceNativeApp
import com.facenative.android.MainActivity
import com.facenative.android.telecom.TelecomHelper
import com.facenative.android.ui.CallActivity
import java.net.InetAddress

class PushForegroundService : Service() {

    private lateinit var repository: FaceNativeRepository
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        repository = (application as FaceNativeApp).repository
        getSystemService(android.app.NotificationManager::class.java)?.cancel(NOTIF_REOPEN)
        startForeground(
            NOTIF_ID_PUSH,
            buildIdleNotification("Listening for FaceTime calls"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        repository.ensureInitialized()
        registerNetworkMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PROMOTE_CALL -> {
                val guid = intent.getStringExtra(TelecomHelper.EXTRA_CALL_GUID)
                if (guid == null || repository.activeCall.value?.guid != guid) return START_STICKY
                val peer = intent.getStringExtra(EXTRA_PEER).orEmpty().ifEmpty { "FaceTime Call" }
                val isVideo = intent.getBooleanExtra(EXTRA_IS_VIDEO, true)
                // Dropping the projection type while sharing makes Android end the share.
                val sharing = repository.activeCall.value?.isScreenSharing == true
                val baseType = if (isVideo) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                val type = if (sharing) {
                    baseType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    baseType
                }
                try {
                    startForeground(NOTIF_ID_PUSH, buildActiveCallNotification(guid, peer, isVideo, sharing), type)
                } catch (e: SecurityException) {
                    Log.w(TAG, "Falling back to PHONE_CALL FGS type: ${e.message}")
                    startForeground(
                        NOTIF_ID_PUSH,
                        buildActiveCallNotification(guid, peer, isVideo, false),
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL
                    )
                }
            }
            ACTION_PROMOTE_SCREEN_SHARE -> {
                val guid = intent.getStringExtra(TelecomHelper.EXTRA_CALL_GUID)
                val onReady = onScreenShareFgsReady
                val onFailed = onScreenShareFgsFailed
                onScreenShareFgsReady = null
                onScreenShareFgsFailed = null
                if (guid == null || repository.activeCall.value?.guid != guid) {
                    onFailed?.invoke("No active call")
                    return START_STICKY
                }
                val peer = intent.getStringExtra(EXTRA_PEER).orEmpty().ifEmpty { "FaceTime Call" }
                val isVideo = intent.getBooleanExtra(EXTRA_IS_VIDEO, true)
                val baseType = if (isVideo) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
                val type = baseType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                try {
                    startForeground(NOTIF_ID_PUSH, buildActiveCallNotification(guid, peer, isVideo, true), type)
                    onReady?.invoke()
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to promote FGS for MediaProjection: ${e.message}")
                    onFailed?.invoke(e.message ?: "Screen share permission denied")
                }
            }
            ACTION_DEMOTE_IDLE -> {
                startForeground(
                    NOTIF_ID_PUSH,
                    buildIdleNotification("Listening for FaceTime calls"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        if (fgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC == 0) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        offerReopen(this)
    }

    override fun onDestroy() {
        networkCallback?.let { cb ->
            connectivityManager?.unregisterNetworkCallback(cb)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerNetworkMonitor() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = cm
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = pushCurrentIps(cm)
            override fun onLinkPropertiesChanged(
                network: Network,
                linkProperties: android.net.LinkProperties
            ) = pushCurrentIps(cm)
            override fun onLost(network: Network) = pushCurrentIps(cm)
        }
        networkCallback = callback
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(request, callback)
        pushCurrentIps(cm)
    }

    private fun pushCurrentIps(cm: ConnectivityManager) {
        val active = cm.activeNetwork
        val lp = active?.let { cm.getLinkProperties(it) }
        val ips = lp?.linkAddresses
            ?.mapNotNull { la ->
                val addr: InetAddress = la.address
                if (!addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    addr.hostAddress
                } else {
                    null
                }
            }
            .orEmpty()
        Log.d(TAG, "Updating Rust local interfaces: $ips")
        repository.updateNetworkInterfaces(ips)
    }

    private fun buildIdleNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, FaceNativeApp.CHANNEL_PUSH)
            .setContentTitle("FaceNative")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_call)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun buildActiveCallNotification(
        guid: String,
        peer: String,
        isVideo: Boolean,
        sharingScreen: Boolean
    ): Notification {
        val callIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, CallActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val person = Person.Builder().setName(repository.people.value.name(peer)).setImportant(true).build()
        val endIntent = PendingIntent.getActivity(
            this,
            2,
            Intent(this, CallActivity::class.java).apply {
                action = CallActivity.ACTION_END_CALL
                identifier = guid
                putExtra(TelecomHelper.EXTRA_CALL_GUID, guid)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = Notification.Builder(this, FaceNativeApp.CHANNEL_CALLS)
            .setStyle(Notification.CallStyle.forOngoingCall(person, endIntent))
            .setSmallIcon(R.drawable.ic_stat_call)
            .setContentIntent(callIntent)
            .setOngoing(true)
        if (sharingScreen) {
            builder.setContentText("Sharing your screen")
        }
        return builder.build()
    }

    companion object {
        private const val TAG = "PushForegroundService"
        private const val NOTIF_ID_PUSH = 1001
        private const val NOTIF_REOPEN = 1002

        fun offerReopen(context: Context) {
            if (context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) return
            val intent = PendingIntent.getActivity(context, NOTIF_REOPEN,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE)
            context.getSystemService(android.app.NotificationManager::class.java)?.notify(
                NOTIF_REOPEN, Notification.Builder(context, FaceNativeApp.CHANNEL_PUSH)
                    .setSmallIcon(R.drawable.ic_stat_call)
                    .setContentTitle("Resume FaceNative")
                    .setContentText("Open FaceNative to resume listening for calls.")
                    .setContentIntent(intent).setAutoCancel(true).build()
            )
        }
        private const val ACTION_PROMOTE_CALL = "com.facenative.android.PROMOTE_CALL"
        private const val ACTION_PROMOTE_SCREEN_SHARE = "com.facenative.android.PROMOTE_SCREEN_SHARE"
        private const val ACTION_DEMOTE_IDLE = "com.facenative.android.DEMOTE_IDLE"
        private const val EXTRA_PEER = "peer"
        private const val EXTRA_IS_VIDEO = "is_video"

        @Volatile private var onScreenShareFgsReady: (() -> Unit)? = null
        @Volatile private var onScreenShareFgsFailed: ((String) -> Unit)? = null

        fun start(context: Context) {
            val intent = Intent(context, PushForegroundService::class.java)
            context.startForegroundService(intent)
        }

        fun promoteForCall(context: Context, call: ActiveCallState) {
            val intent = Intent(context, PushForegroundService::class.java).apply {
                action = ACTION_PROMOTE_CALL
                putExtra(TelecomHelper.EXTRA_CALL_GUID, call.guid)
                putExtra(EXTRA_PEER, call.peerHandle)
                putExtra(EXTRA_IS_VIDEO, call.isVideo)
            }
            context.startForegroundService(intent)
        }

        fun promoteForScreenShare(
            context: Context,
            call: ActiveCallState,
            onReady: () -> Unit,
            onFailed: (String) -> Unit
        ) {
            onScreenShareFgsReady = onReady
            onScreenShareFgsFailed = onFailed
            val intent = Intent(context, PushForegroundService::class.java).apply {
                action = ACTION_PROMOTE_SCREEN_SHARE
                putExtra(TelecomHelper.EXTRA_CALL_GUID, call.guid)
                putExtra(EXTRA_PEER, call.peerHandle)
                putExtra(EXTRA_IS_VIDEO, call.isVideo)
            }
            context.startForegroundService(intent)
        }

        fun demoteToIdle(context: Context) {
            val intent = Intent(context, PushForegroundService::class.java).apply {
                action = ACTION_DEMOTE_IDLE
            }
            context.startForegroundService(intent)
        }
    }
}
