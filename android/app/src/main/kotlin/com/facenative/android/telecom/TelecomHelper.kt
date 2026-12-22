package com.facenative.android.telecom

import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.telecom.VideoProfile
import android.util.Log
import com.facenative.android.R
import com.facenative.android.core.AudioRoute
import java.util.concurrent.ConcurrentHashMap

object TelecomHelper {
    private const val TAG = "TelecomHelper"
    private const val ACCOUNT_ID = "facenative_self_managed"

    const val EXTRA_CALL_GUID = "com.facenative.android.CALL_GUID"
    const val EXTRA_PEER_HANDLE = "com.facenative.android.PEER_HANDLE"
    const val EXTRA_IS_VIDEO = "com.facenative.android.IS_VIDEO"

    private val activeConnections = ConcurrentHashMap<String, FaceNativeConnection>()

    fun accountHandle(context: Context): PhoneAccountHandle =
        PhoneAccountHandle(
            ComponentName(context, FaceNativeConnectionService::class.java),
            ACCOUNT_ID
        )

    fun registerPhoneAccount(context: Context) {
        val tm = context.getSystemService(TelecomManager::class.java) ?: return
        val handle = accountHandle(context)
        val account = PhoneAccount.builder(handle, context.getString(R.string.telecom_account_label))
            .setCapabilities(
                PhoneAccount.CAPABILITY_SELF_MANAGED or
                    PhoneAccount.CAPABILITY_SUPPORTS_VIDEO_CALLING or
                    PhoneAccount.CAPABILITY_VIDEO_CALLING
            )
            .addSupportedUriScheme(PhoneAccount.SCHEME_TEL)
            .addSupportedUriScheme(PhoneAccount.SCHEME_SIP)
            .setShortDescription("Native FaceTime Calling")
            .build()
        try {
            tm.registerPhoneAccount(account)
            Log.i(TAG, "Registered self-managed PhoneAccount")
        } catch (e: SecurityException) {
            Log.e(TAG, "Failed to register PhoneAccount: ${e.message}")
        }
    }

    fun reportIncomingCall(context: Context, guid: String, peer: String, isVideo: Boolean) {
        val tm = context.getSystemService(TelecomManager::class.java) ?: return
        val extras = Bundle().apply {
            putString(EXTRA_CALL_GUID, guid)
            putString(EXTRA_PEER_HANDLE, peer)
            putBoolean(EXTRA_IS_VIDEO, isVideo)
            putParcelable(
                TelecomManager.EXTRA_INCOMING_CALL_ADDRESS,
                Uri.fromParts(PhoneAccount.SCHEME_SIP, peer, null)
            )
            putInt(
                TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE,
                if (isVideo) VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY
            )
        }
        try {
            tm.addNewIncomingCall(accountHandle(context), extras)
        } catch (e: SecurityException) {
            Log.e(TAG, "addNewIncomingCall failed: ${e.message}")
        }
    }

    fun placeOutgoingCall(context: Context, guid: String, peer: String, isVideo: Boolean) {
        val tm = context.getSystemService(TelecomManager::class.java) ?: return
        val outgoingExtras = Bundle().apply {
            putString(EXTRA_CALL_GUID, guid)
            putString(EXTRA_PEER_HANDLE, peer)
            putBoolean(EXTRA_IS_VIDEO, isVideo)
        }
        val extras = Bundle().apply {
            putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, accountHandle(context))
            putInt(
                TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE,
                if (isVideo) VideoProfile.STATE_BIDIRECTIONAL else VideoProfile.STATE_AUDIO_ONLY
            )
            putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, outgoingExtras)
        }
        try {
            tm.placeCall(Uri.fromParts(PhoneAccount.SCHEME_SIP, peer, null), extras)
        } catch (e: SecurityException) {
            Log.e(TAG, "placeCall failed: ${e.message}")
        }
    }

    internal fun trackConnection(guid: String, conn: FaceNativeConnection) {
        activeConnections[guid] = conn
    }

    fun dismissIncoming(guid: String) {
        activeConnections[guid]?.cancelIncomingNotification()
    }

    fun markActive(guid: String) {
        dismissIncoming(guid)
        activeConnections[guid]?.setActive()
    }

    fun endConnection(guid: String) {
        val conn = activeConnections.remove(guid) ?: return
        conn.cancelIncomingNotification()
        conn.setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
        conn.destroy()
    }

    fun setAudioRoute(guid: String, route: AudioRoute) {
        val conn = activeConnections[guid] ?: return
        val telecomRoute = when (route) {
            AudioRoute.EARPIECE -> CallAudioState.ROUTE_EARPIECE
            AudioRoute.SPEAKER -> CallAudioState.ROUTE_SPEAKER
            AudioRoute.BLUETOOTH -> CallAudioState.ROUTE_BLUETOOTH
        }
        conn.setAudioRoute(telecomRoute)
    }

    fun telecomRouteToEnum(route: Int): AudioRoute = when (route) {
        CallAudioState.ROUTE_SPEAKER -> AudioRoute.SPEAKER
        CallAudioState.ROUTE_BLUETOOTH -> AudioRoute.BLUETOOTH
        else -> AudioRoute.EARPIECE
    }

    fun supportedRoutesFromMask(mask: Int): List<AudioRoute> {
        val routes = mutableListOf<AudioRoute>()
        if (mask and CallAudioState.ROUTE_EARPIECE != 0) routes.add(AudioRoute.EARPIECE)
        if (mask and CallAudioState.ROUTE_SPEAKER != 0) routes.add(AudioRoute.SPEAKER)
        if (mask and CallAudioState.ROUTE_BLUETOOTH != 0) routes.add(AudioRoute.BLUETOOTH)
        return routes.ifEmpty { listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER) }
    }
}
