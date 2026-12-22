package com.facenative.android.telecom

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Intent
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.util.Log
import com.facenative.android.R
import com.facenative.android.FaceNativeApp
import com.facenative.android.core.CallPhase
import com.facenative.android.core.FaceNativeRepository
import com.facenative.android.ui.CallActivity

class FaceNativeConnection(
    private val service: FaceNativeConnectionService,
    private val repository: FaceNativeRepository,
    val guid: String,
    val peerHandle: String,
    val isVideo: Boolean
) : Connection() {

    init {
        connectionProperties = PROPERTY_SELF_MANAGED
        connectionCapabilities = CAPABILITY_MUTE or CAPABILITY_SUPPORT_HOLD
        audioModeIsVoip = true
        setCallerDisplayName(peerHandle, TelecomManager.PRESENTATION_ALLOWED)
        videoState = if (isVideo) VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY
        TelecomHelper.trackConnection(guid, this)
    }

    override fun onShowIncomingCallUi() {
        val current = repository.activeCall.value
        if (current?.guid != guid || current.phase != CallPhase.INCOMING_RINGING) return
        val fullScreenIntent = Intent(service, CallActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(TelecomHelper.EXTRA_CALL_GUID, guid)
            putExtra(TelecomHelper.EXTRA_PEER_HANDLE, peerHandle)
            putExtra(TelecomHelper.EXTRA_IS_VIDEO, isVideo)
        }
        val fullScreenPi = PendingIntent.getActivity(
            service,
            100,
            fullScreenIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val answerPi = PendingIntent.getActivity(
            service,
            101,
            Intent(service, CallActivity::class.java).apply {
                identifier = guid
                action = CallActivity.ACTION_ANSWER_CALL
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(TelecomHelper.EXTRA_CALL_GUID, guid)
                putExtra(TelecomHelper.EXTRA_IS_VIDEO, isVideo)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val declinePi = PendingIntent.getActivity(
            service,
            102,
            Intent(service, CallActivity::class.java).apply {
                identifier = guid
                action = CallActivity.ACTION_DECLINE_CALL
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(TelecomHelper.EXTRA_CALL_GUID, guid)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val person = Person.Builder().setName(repository.people.value.name(peerHandle)).setImportant(true).build()
        val notification = Notification.Builder(service, FaceNativeApp.CHANNEL_CALLS)
            .setStyle(Notification.CallStyle.forIncomingCall(person, declinePi, answerPi))
            .setSmallIcon(R.drawable.ic_stat_call)
            .setFullScreenIntent(fullScreenPi, true)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .build()

        service.getSystemService(NotificationManager::class.java)
            ?.notify(INCOMING_NOTIF_ID, notification)

        service.startActivity(fullScreenIntent)
    }

    override fun onAnswer() {
        onAnswer(VideoProfile.STATE_AUDIO_ONLY)
    }

    override fun onAnswer(videoState: Int) {
        cancelIncomingNotification()
        val answerVideo = videoState != VideoProfile.STATE_AUDIO_ONLY && isVideo
        repository.answerCall(guid, answerVideo)
    }

    override fun onReject() {
        cancelIncomingNotification()
        repository.declineCall(guid)
    }

    override fun onDisconnect() {
        repository.endCall(guid)
    }

    override fun onAbort() {
        onDisconnect()
    }

    override fun onSilence() {
        cancelIncomingNotification()
    }

    override fun onCallAudioStateChanged(state: CallAudioState?) {
        state ?: return
        val current = TelecomHelper.telecomRouteToEnum(state.route)
        val supported = TelecomHelper.supportedRoutesFromMask(state.supportedRouteMask)
        repository.updateAudioRoutesFromTelecom(guid, current, supported)
    }

    internal fun cancelIncomingNotification() {
        service.getSystemService(NotificationManager::class.java)?.cancel(INCOMING_NOTIF_ID)
    }

    companion object {
        private const val TAG = "FaceNativeConnection"
        private const val INCOMING_NOTIF_ID = 2001
    }
}

class FaceNativeConnectionService : ConnectionService() {

    private fun repo(): FaceNativeRepository =
        (application as FaceNativeApp).repository

    override fun onCreateIncomingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ): Connection {
        val extras = request?.extras
        val guid = extras?.getString(TelecomHelper.EXTRA_CALL_GUID).orEmpty()
        val peer = extras?.getString(TelecomHelper.EXTRA_PEER_HANDLE) ?: "FaceTime Caller"
        val current = repo().activeCall.value
        if (current?.guid != guid) return Connection.createCanceledConnection()
        return FaceNativeConnection(this, repo(), guid, peer, current.isVideo).apply {
            when (current.phase) {
                CallPhase.ACTIVE -> setActive()
                CallPhase.INCOMING_RINGING -> setRinging()
                else -> setInitializing()
            }
        }
    }

    override fun onCreateOutgoingConnection(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ): Connection {
        val extras = request?.extras?.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS)
            ?: request?.extras
        val guid = extras?.getString(TelecomHelper.EXTRA_CALL_GUID).orEmpty()
        val peer = extras?.getString(TelecomHelper.EXTRA_PEER_HANDLE) ?: "FaceTime"
        val isVideo = extras?.getBoolean(TelecomHelper.EXTRA_IS_VIDEO, true) ?: true

        val current = repo().activeCall.value
        if (current?.guid != guid) return Connection.createCanceledConnection()
        return FaceNativeConnection(this, repo(), guid, peer, isVideo).apply {
            if (current.phase == CallPhase.ACTIVE) setActive() else setDialing()
            val intent = Intent(this@FaceNativeConnectionService, CallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(TelecomHelper.EXTRA_CALL_GUID, guid)
                putExtra(TelecomHelper.EXTRA_PEER_HANDLE, peer)
                putExtra(TelecomHelper.EXTRA_IS_VIDEO, isVideo)
            }
            startActivity(intent)
        }
    }

    override fun onCreateIncomingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ) {
        Log.w(TAG, "onCreateIncomingConnectionFailed")
    }

    override fun onCreateOutgoingConnectionFailed(
        connectionManagerPhoneAccount: PhoneAccountHandle?,
        request: ConnectionRequest?
    ) {
        Log.w(TAG, "onCreateOutgoingConnectionFailed")
    }

    companion object {
        private const val TAG = "FTConnectionService"
    }
}
