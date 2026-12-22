package com.facenative.android.core

import android.util.Log

interface NativeCallback {
    fun onRegistrationStatus(json: String)
    fun saveIdentityKeys(data: ByteArray): Boolean
    fun onAuthEvent(json: String)
    fun onCallEvent(json: String)
    fun onMediaControl(json: String)
    fun onVideoFrame(codec: Int, isConfig: Boolean, data: ByteArray, timestamp: Int, rotationDeg: Int)
    fun onScreenFrame(codec: Int, isConfig: Boolean, data: ByteArray, timestamp: Int, rotationDeg: Int)
    fun onAudioPcm(data: ByteArray)
    fun onScreenAudioPcm(data: ByteArray)
}

object NativeBridge {
    private const val TAG = "NativeBridge"

    @Volatile
    var isLoaded: Boolean = false
        private set

    init {
        try {
            System.loadLibrary("facenative_core")
            isLoaded = true
            Log.i(TAG, "Loaded libfacenative_core.so")
        } catch (t: UnsatisfiedLinkError) {
            isLoaded = false
            Log.e(TAG, "Failed to load libfacenative_core.so: ${t.message}")
        }
    }

    external fun nativeInit(dataDir: String, callback: NativeCallback, keys: ByteArray): Boolean
    external fun nativeCheckRelay(): Boolean
    external fun nativeRetryRenewal()
    external fun nativeConfigureRelay(host: String, code: String, beeperToken: String)
    external fun nativeSignInApple(email: String, password: String)
    external fun nativeSubmitTwoFactor(code: String)
    external fun nativeRegisterIds()
    external fun nativeUpdateNetworkInterfaces(ips: Array<String>)
    external fun nativeValidateTarget(target: String): Boolean
    external fun nativeMoveCall(action: String, guid: String, data: String): String
    external fun nativeStartCall(targets: Array<String>, isVideo: Boolean, caller: String): String
    external fun nativeAnswerCall(guid: String, isVideo: Boolean)
    external fun nativeDeclineCall(guid: String)
    external fun nativeEndCall(guid: String)
    external fun nativeSetVideoEnabled(guid: String, enabled: Boolean)
    external fun nativeSetScreenEnabled(guid: String, enabled: Boolean)
    external fun nativeRequestRemoteKeyframe(screen: Boolean): Boolean
    external fun nativeSetVideoOrientation(rotationDeg: Int, isBack: Boolean, isMirrored: Boolean)
    external fun nativeUpgradeToVideo(guid: String)
    external fun nativeStartLoopbackCall(isVideo: Boolean, incoming: Boolean): String
    external fun nativeSendVideoFrame(
        codec: Int,
        isConfig: Boolean,
        data: ByteArray,
        timestamp: Int,
        width: Int,
        height: Int
    )
    external fun nativeSendScreenFrame(
        codec: Int,
        isConfig: Boolean,
        data: ByteArray,
        timestamp: Int,
        width: Int,
        height: Int
    )
    external fun nativeSendAudioPcm(data: ByteArray)
    /** 20 ms of 48 kHz mono PCM16LE from the shared screen, stamped on the call clock. */
    external fun nativeSendScreenAudioPcm(data: ByteArray, timestamp: Int)
}
