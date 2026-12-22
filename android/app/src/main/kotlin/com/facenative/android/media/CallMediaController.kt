package com.facenative.android.media

import android.content.Context
import android.content.Intent
import android.view.Surface
import androidx.lifecycle.LifecycleOwner
import com.facenative.android.core.CameraOrientationMode
import com.facenative.android.core.NativeBridge
import com.facenative.android.core.computeAutoCameraRotationDeg
import com.facenative.android.core.resolveOutgoingRotationDeg
import com.facenative.android.core.surfaceRotationToDegrees
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class RemoteVideoLayout(
    val width: Int = 0,
    val height: Int = 0,
    val rotationDeg: Int = 0
)

data class LocalVideoLayout(
    val width: Int = 1280,
    val height: Int = 720,
    val rotationDeg: Int = 0,
    val autoRotationDeg: Int = 0,
    val isFrontCamera: Boolean = true
)

internal const val DEFAULT_VIDEO_BITRATE_BPS = 1_500_000

/**
 * Coordinates hardware VideoDecoder, VideoEncoder, and AudioEngine for an active call.
 * Enforces FaceTime Audio privacy: camera/encoder are NEVER opened unless isVideo == true.
 */
class CallMediaController(private val context: Context) {

    private val _remoteVideoLayout = MutableStateFlow(RemoteVideoLayout())
    val remoteVideoLayout: StateFlow<RemoteVideoLayout> = _remoteVideoLayout.asStateFlow()

    private val _remoteScreenLayout = MutableStateFlow(RemoteVideoLayout())
    val remoteScreenLayout: StateFlow<RemoteVideoLayout> = _remoteScreenLayout.asStateFlow()

    private val _localVideoLayout = MutableStateFlow(LocalVideoLayout())
    val localVideoLayout: StateFlow<LocalVideoLayout> = _localVideoLayout.asStateFlow()

    @Volatile private var cameraOrientationMode = CameraOrientationMode.AUTO
    @Volatile private var displayRotationDeg = 0
    @Volatile private var sensorOrientation = 270
    @Volatile private var isFrontCamera = true
    @Volatile private var localWidth = 1280
    @Volatile private var localHeight = 720

    private val videoDecoder = VideoDecoder(
        requestKeyframe = { NativeBridge.nativeRequestRemoteKeyframe(false) }
    ) { w, h ->
        val cur = _remoteVideoLayout.value
        if (cur.width != w || cur.height != h) {
            _remoteVideoLayout.value = cur.copy(width = w, height = h)
        }
    }
    private val screenDecoder = VideoDecoder(
        requestKeyframe = { NativeBridge.nativeRequestRemoteKeyframe(true) }
    ) { w, h ->
        val cur = _remoteScreenLayout.value
        if (cur.width != w || cur.height != h) {
            _remoteScreenLayout.value = cur.copy(width = w, height = h)
        }
    }
    private val selfView = VideoDecoder()
    private val preStartStash = PendingVideoBuffer()
    private val preStartScreenStash = PendingVideoBuffer()
    @Volatile private var screenDecoderActive = false
    @Volatile private var showSelf = false
    private val videoEncoder = VideoEncoder(context) { sensor, isFront, w, h ->
        onCameraMetadata(sensor, isFront, w, h)
    }
    private val screenEncoder = ScreenShareEncoder(context)
    private val audioEngine = AudioEngine()
    private val shareSound = ShareSoundPlayer()
    private var callClock = CallClock()
    @Volatile private var inCall = false

    init {
        useNewCallClock()
    }

    @Volatile
    private var lastLifecycleOwner: LifecycleOwner? = null
    @Volatile
    private var videoActive = false
    private var totalVideoBitrate = DEFAULT_VIDEO_BITRATE_BPS
    private var cameraOn = false
    private var screenOn = false

    fun startForCall(
        lifecycleOwner: LifecycleOwner,
        remoteSurface: Surface?,
        localPreview: Surface?,
        loopback: Boolean,
        isVideo: Boolean,
        cameraEnabled: Boolean,
        onAudioFailure: () -> Unit
    ) {
        lastLifecycleOwner = lifecycleOwner
        showSelf = isVideo && !loopback

        if (!audioEngine.start(loopback, onAudioFailure)) return
        // The microphone starts counting now, so the pictures must count from here too.
        callClock.start()
        inCall = true

        if (isVideo) {
            videoDecoder.start(remoteSurface)
            synchronized(preStartStash) {
                videoActive = true
                if (!loopback) {
                    for (frame in preStartStash.drain()) {
                        videoDecoder.onFrame(frame.codecId, frame.isConfig, frame.data, frame.timestamp, frame.clockHz)
                    }
                } else {
                    preStartStash.clear()
                }
            }
            if (showSelf) selfView.start(localPreview)
            syncOrientationToNative()
            cameraOn = cameraEnabled
            applyVideoBudget()
            if (cameraEnabled) videoEncoder.start(lifecycleOwner, selfView.takeIf { showSelf })
        } else {
            synchronized(preStartStash) {
                videoActive = false
                preStartStash.clear()
            }
        }
    }

    fun attachRemoteSurface(surface: Surface?) {
        if (!videoActive) return
        videoDecoder.updateSurface(surface)
        if (surface != null) videoEncoder.requestKeyFrame()
    }

    fun attachLocalSurface(surface: Surface?) {
        if (!showSelf) return
        selfView.updateSurface(surface)
        if (surface != null) videoEncoder.requestKeyFrame()
    }

    fun attachScreenSurface(surface: Surface?) {
        if (surface == null) {
            synchronized(preStartScreenStash) {
                screenDecoderActive = false
            }
            screenDecoder.updateSurface(null)
            return
        }
        screenDecoder.start(surface)
        synchronized(preStartScreenStash) {
            screenDecoderActive = true
            for (frame in preStartScreenStash.drain()) {
                screenDecoder.onFrame(frame.codecId, frame.isConfig, frame.data, frame.timestamp, frame.clockHz)
            }
        }
    }

    fun startScreenShare(
        resultCode: Int,
        data: Intent,
        displayW: Int,
        displayH: Int,
        densityDpi: Int,
        onStopped: () -> Unit
    ): Boolean {
        val (_, screenBps) = splitVideoBitrate(totalVideoBitrate, cameraOn, screenOn = true)
        screenOn = screenEncoder.start(
            resultCode, data, displayW, displayH, densityDpi, screenBps, onStopped
        )
        applyVideoBudget()
        return screenOn
    }

    fun stopScreenShare() {
        screenEncoder.stop()
        screenOn = false
        applyVideoBudget()
    }

    fun requestScreenKeyFrame() {
        screenEncoder.requestKeyFrame()
    }

    fun clearRemoteScreen() {
        synchronized(preStartScreenStash) {
            screenDecoderActive = false
            preStartScreenStash.clear()
        }
        _remoteScreenLayout.value = RemoteVideoLayout()
        screenDecoder.stop()
        shareSound.stop()
    }

    fun loopbackLevels() = audioEngine.levels()

    fun setCameraEnabled(enabled: Boolean) {
        if (enabled) {
            val owner = lastLifecycleOwner ?: return
            cameraOn = true
            applyVideoBudget()
            videoEncoder.start(owner, selfView.takeIf { showSelf })
        } else {
            cameraOn = false
            videoEncoder.stop()
            applyVideoBudget()
        }
    }

    fun flipCamera() {
        videoEncoder.flipCamera()
    }

    fun setCameraOrientationMode(mode: CameraOrientationMode) {
        cameraOrientationMode = mode
        syncOrientationToNative()
    }

    fun updateDisplayRotation(surfaceRotation: Int) {
        val deg = surfaceRotationToDegrees(surfaceRotation)
        if (displayRotationDeg != deg) {
            displayRotationDeg = deg
            syncOrientationToNative()
        }
    }

    private fun onCameraMetadata(sensor: Int, isFront: Boolean, width: Int, height: Int) {
        sensorOrientation = sensor
        isFrontCamera = isFront
        if (width > 0 && height > 0) {
            localWidth = width
            localHeight = height
        }
        syncOrientationToNative()
    }

    private fun syncOrientationToNative() {
        val autoDeg = computeAutoCameraRotationDeg(sensorOrientation, isFrontCamera, displayRotationDeg)
        val effectiveDeg = resolveOutgoingRotationDeg(
            cameraOrientationMode,
            sensorOrientation,
            isFrontCamera,
            displayRotationDeg
        )
        _localVideoLayout.value = LocalVideoLayout(
            width = localWidth,
            height = localHeight,
            rotationDeg = effectiveDeg,
            autoRotationDeg = autoDeg,
            isFrontCamera = isFrontCamera
        )
        if (NativeBridge.isLoaded) {
            NativeBridge.nativeSetVideoOrientation(
                rotationDeg = effectiveDeg,
                isBack = !isFrontCamera,
                isMirrored = false
            )
        }
    }

    fun setMuted(muted: Boolean) {
        audioEngine.setMuted(muted)
    }

    fun requestKeyFrame() {
        videoEncoder.requestKeyFrame()
    }

    fun updateVideoBitrate(bitrateBps: Int) {
        totalVideoBitrate = bitrateBps
        applyVideoBudget()
    }

    private fun applyVideoBudget() {
        val (cameraBps, screenBps) = splitVideoBitrate(totalVideoBitrate, cameraOn, screenOn)
        if (cameraOn) videoEncoder.updateBitrate(cameraBps)
        if (screenOn) screenEncoder.updateBitrate(screenBps)
    }

    fun onIncomingVideoFrame(
        codec: Int,
        isConfig: Boolean,
        data: ByteArray,
        timestamp: Int,
        rotationDeg: Int
    ) {
        val cur = _remoteVideoLayout.value
        if (cur.rotationDeg != rotationDeg) {
            _remoteVideoLayout.value = cur.copy(rotationDeg = rotationDeg)
        }
        val active = synchronized(preStartStash) {
            if (videoActive) {
                true
            } else {
                preStartStash.offer(codec, isConfig, data, timestamp, 24_000)
                false
            }
        }
        if (active) {
            val clockHz = if (showSelf) 24_000 else 90_000
            videoDecoder.onFrame(codec, isConfig, data, timestamp, clockHz)
        }
    }

    fun onIncomingAudioPcm(data: ByteArray) {
        audioEngine.play(data)
    }

    fun onIncomingScreenAudioPcm(data: ByteArray) {
        if (inCall) shareSound.play(data)
    }

    fun onIncomingScreenFrame(
        codec: Int,
        isConfig: Boolean,
        data: ByteArray,
        timestamp: Int,
        rotationDeg: Int
    ) {
        val cur = _remoteScreenLayout.value
        if (cur.rotationDeg != rotationDeg) {
            _remoteScreenLayout.value = cur.copy(rotationDeg = rotationDeg)
        }
        val active = synchronized(preStartScreenStash) {
            if (screenDecoderActive) {
                true
            } else {
                preStartScreenStash.offer(codec, isConfig, data, timestamp, 48_000)
                false
            }
        }
        if (active) {
            screenDecoder.onFrame(codec, isConfig, data, timestamp, 48_000)
        }
    }

    private fun useNewCallClock() {
        callClock = CallClock()
        videoEncoder.resetTimeline(callClock)
        screenEncoder.resetTimeline(callClock)
    }

    fun stopAll() {
        synchronized(preStartStash) {
            videoActive = false
            preStartStash.clear()
        }
        _remoteVideoLayout.value = RemoteVideoLayout()
        inCall = false
        screenEncoder.stop()
        clearRemoteScreen()
        videoEncoder.stop()
        screenOn = false
        cameraOn = false
        totalVideoBitrate = DEFAULT_VIDEO_BITRATE_BPS
        useNewCallClock()
        videoDecoder.stop()
        audioEngine.stop()
        lastLifecycleOwner = null
        showSelf = false
        selfView.stop()
    }
}
