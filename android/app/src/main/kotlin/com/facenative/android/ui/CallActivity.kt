package com.facenative.android.ui

import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.Surface as AndroidSurface
import android.view.TextureView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.facenative.android.FaceNativeApp
import com.facenative.android.core.AudioRoute
import com.facenative.android.core.CallPhase
import com.facenative.android.core.CallScreenOrientation
import com.facenative.android.core.FaceNativeRepository
import com.facenative.android.core.computePipAspectRatio
import com.facenative.android.media.LocalVideoLayout
import com.facenative.android.media.RemoteVideoLayout
import com.facenative.android.media.computeAspectFitTransform
import com.facenative.android.telecom.TelecomHelper
import kotlinx.coroutines.launch

class CallActivity : ComponentActivity() {

    private lateinit var repository: FaceNativeRepository
    private var inPipMode by mutableStateOf(false)
    private var remoteTextureView: TextureView? = null
    private var remoteSurface: AndroidSurface? = null
    private var screenTextureView: TextureView? = null
    private var screenSurface: AndroidSurface? = null
    private var localTextureView: TextureView? = null
    private var localSurface: AndroidSurface? = null
    private var displayManager: DisplayManager? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == display?.displayId) {
                syncDisplayRotation()
            }
        }
    }

    private fun syncDisplayRotation() {
        val rot = display?.rotation ?: AndroidSurface.ROTATION_0
        repository.updateDisplayRotation(rot)
    }

    private fun applyScreenOrientation(screen: CallScreenOrientation) {
        val target = when (screen) {
            CallScreenOrientation.AUTO -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            CallScreenOrientation.LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            CallScreenOrientation.PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        if (requestedOrientation != target) {
            requestedOrientation = target
        }
    }

    private fun applyVideoTransform(
        view: TextureView,
        width: Int,
        height: Int,
        rotationDeg: Int,
        centerCrop: Boolean,
        mirrorX: Boolean
    ) {
        if (view.width <= 0 || view.height <= 0 || width <= 0 || height <= 0) return
        val t = computeAspectFitTransform(
            viewW = view.width,
            viewH = view.height,
            videoW = width,
            videoH = height,
            rotationDeg = rotationDeg,
            centerCrop = centerCrop
        )
        val matrix = Matrix()
        val cx = view.width / 2f
        val cy = view.height / 2f
        if (t.rotationDeg != 0) {
            matrix.postRotate(t.rotationDeg.toFloat(), cx, cy)
        }
        val sx = if (mirrorX) -t.scaleX else t.scaleX
        matrix.postScale(sx, t.scaleY, cx, cy)
        view.setTransform(matrix)
    }

    private fun applyRemoteTransform(view: TextureView, layout: RemoteVideoLayout) {
        applyVideoTransform(
            view = view,
            width = layout.width,
            height = layout.height,
            rotationDeg = layout.rotationDeg,
            centerCrop = false,
            mirrorX = false
        )
    }

    private fun applyScreenTransform(view: TextureView, layout: RemoteVideoLayout) {
        applyVideoTransform(
            view = view,
            width = layout.width,
            height = layout.height,
            rotationDeg = layout.rotationDeg,
            centerCrop = false,
            mirrorX = false
        )
    }

    private fun applyLocalTransform(view: TextureView, layout: LocalVideoLayout) {
        applyVideoTransform(
            view = view,
            width = layout.width,
            height = layout.height,
            rotationDeg = layout.rotationDeg,
            centerCrop = true,
            mirrorX = layout.isFrontCamera
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val bars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        // The app draws its own fades, so the system need not put a grey strip under the gesture bar.
        window.isNavigationBarContrastEnforced = false
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        repository = (application as FaceNativeApp).repository
        displayManager = getSystemService(DisplayManager::class.java)
        applyScreenOrientation(repository.orientationSettings.value.screen)
        syncDisplayRotation()
        handleIntentAction(intent)

        setContent {
            FaceNativeTheme(dark = true) {
                val call by repository.activeCall.collectAsState()
                val remoteLayout by repository.mediaController.remoteVideoLayout.collectAsState()
                val remoteScreenLayout by repository.mediaController.remoteScreenLayout.collectAsState()
                val localLayout by repository.mediaController.localVideoLayout.collectAsState()
                val orientationSettings by repository.orientationSettings.collectAsState()
                val people by repository.people.collectAsState()

                val screenCaptureLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    val data = result.data
                    if (result.resultCode == RESULT_OK && data != null) {
                        val bounds = windowManager.currentWindowMetrics.bounds
                        val dpi = resources.displayMetrics.densityDpi
                        repository.startScreenShare(
                            resultCode = result.resultCode,
                            data = data,
                            displayW = bounds.width(),
                            displayH = bounds.height(),
                            densityDpi = dpi
                        )
                    }
                }

                LaunchedEffect(orientationSettings.screen) {
                    applyScreenOrientation(orientationSettings.screen)
                }

                LaunchedEffect(call?.guid, call?.phase, call?.isVideo) {
                    val active = call
                    if (active == null) {
                        finish()
                    } else if (active.phase == CallPhase.ACTIVE) {
                        repository.mediaController.startForCall(
                            lifecycleOwner = this@CallActivity,
                            remoteSurface = remoteSurface?.takeIf { it.isValid },
                            localPreview = localSurface?.takeIf { it.isValid },
                            loopback = active.isLoopback,
                            isVideo = active.isVideo,
                            cameraEnabled = active.isCameraEnabled,
                            onAudioFailure = { repository.audioFailed(active.guid) }
                        )
                    }
                }

                val current = call
                if (current != null) {
                    CallScreen(
                        state = current,
                        name = people.name(current.peerHandle),
                        remoteLayout = remoteLayout,
                        remoteScreenLayout = remoteScreenLayout,
                        localLayout = localLayout,
                        orientation = orientationSettings,
                        inPipMode = inPipMode,
                        views = CallVideoViews(
                            remoteReady = { tv ->
                                remoteTextureView = tv
                                tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                        remoteSurface?.release()
                                        val surf = AndroidSurface(st)
                                        remoteSurface = surf
                                        repository.mediaController.attachRemoteSurface(surf)
                                        applyRemoteTransform(tv, repository.mediaController.remoteVideoLayout.value)
                                    }
                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                        applyRemoteTransform(tv, repository.mediaController.remoteVideoLayout.value)
                                    }
                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        if (remoteTextureView === tv) {
                                            repository.mediaController.attachRemoteSurface(null)
                                            remoteSurface?.release()
                                            remoteSurface = null
                                        }
                                        return true
                                    }
                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                                }
                            },
                            remoteLayout = { tv, layout ->
                                applyRemoteTransform(tv, layout)
                            },
                            screenReady = { tv ->
                                screenTextureView = tv
                                tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                        screenSurface?.release()
                                        val surf = AndroidSurface(st)
                                        screenSurface = surf
                                        repository.mediaController.attachScreenSurface(surf)
                                        applyScreenTransform(tv, repository.mediaController.remoteScreenLayout.value)
                                    }
                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                        applyScreenTransform(tv, repository.mediaController.remoteScreenLayout.value)
                                    }
                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        if (screenTextureView === tv) {
                                            repository.mediaController.attachScreenSurface(null)
                                            screenSurface?.release()
                                            screenSurface = null
                                        }
                                        return true
                                    }
                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                                }
                            },
                            screenLayout = { tv, layout ->
                                applyScreenTransform(tv, layout)
                            },
                            localReady = { tv ->
                                localTextureView = tv
                                tv.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                        localSurface?.release()
                                        val surf = AndroidSurface(st)
                                        localSurface = surf
                                        repository.mediaController.attachLocalSurface(surf)
                                        applyLocalTransform(tv, repository.mediaController.localVideoLayout.value)
                                    }
                                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                        applyLocalTransform(tv, repository.mediaController.localVideoLayout.value)
                                    }
                                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                        if (localTextureView === tv) {
                                            repository.mediaController.attachLocalSurface(null)
                                            localSurface?.release()
                                            localSurface = null
                                        }
                                        return true
                                    }
                                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                                }
                            },
                            localLayout = { tv, layout ->
                                applyLocalTransform(tv, layout)
                            }
                        ),
                        actions = CallActions(
                            answer = { isVideo -> repository.answerCall(current.guid, isVideo) },
                            decline = { repository.declineCall(current.guid) },
                            end = { repository.endCall(current.guid) },
                            toggleMute = { repository.toggleMute() },
                            toggleCamera = { repository.toggleCamera() },
                            flipCamera = { repository.flipCamera() },
                            toggleScreenShare = {
                                if (current.isScreenSharing) {
                                    repository.stopScreenShare()
                                } else {
                                    val mgr = getSystemService(MediaProjectionManager::class.java)
                                    if (mgr != null) {
                                        screenCaptureLauncher.launch(mgr.createScreenCaptureIntent())
                                    }
                                }
                            },
                            stopScreenShare = { repository.stopScreenShare() },
                            screenOrientation = repository::setCallScreenOrientation,
                            cameraOrientation = repository::setCameraOrientationMode,
                            rotateCamera = repository::rotateCameraClockwise,
                            cycleAudioRoute = {
                                val next = when (current.audioRoute) {
                                    AudioRoute.EARPIECE -> AudioRoute.SPEAKER
                                    AudioRoute.SPEAKER ->
                                        if (AudioRoute.BLUETOOTH in current.availableRoutes) AudioRoute.BLUETOOTH
                                        else AudioRoute.EARPIECE
                                    AudioRoute.BLUETOOTH -> AudioRoute.EARPIECE
                                }
                                repository.selectAudioRoute(next)
                            },
                            savePhoto = { ofScreen -> savePhoto(ofScreen) }
                        ),
                        loopbackLevels = { repository.mediaController.loopbackLevels() },
                        moveCall = { shown -> MoveFromCall(repository, current, shown, inPipMode) }
                    )
                }
            }
        }
    }

    private fun savePhoto(ofScreen: Boolean) {
        val surface = if (ofScreen) screenSurface else remoteSurface
        val controller = repository.mediaController
        val layout = (if (ofScreen) controller.remoteScreenLayout else controller.remoteVideoLayout).value
        lifecycleScope.launch {
            val saved = surface != null && saveCallPhoto(this@CallActivity, surface, layout)
            Toast.makeText(
                this@CallActivity,
                if (saved) "Photo saved on this device" else "Could not save a photo",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntentAction(intent)
    }

    private fun handleIntentAction(intent: Intent?) {
        val guid = intent?.getStringExtra(TelecomHelper.EXTRA_CALL_GUID).orEmpty()
        if (guid.isBlank() || repository.activeCall.value?.guid != guid) return
        when (intent?.action) {
            ACTION_ANSWER_CALL -> {
                val isVideo = intent.getBooleanExtra(TelecomHelper.EXTRA_IS_VIDEO, true)
                repository.answerCall(guid, isVideo)
            }
            ACTION_DECLINE_CALL -> repository.declineCall(guid)
            ACTION_END_CALL -> repository.endCall(guid)
        }
    }

    override fun onStart() {
        super.onStart()
        displayManager?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        syncDisplayRotation()
    }

    override fun onStop() {
        displayManager?.unregisterDisplayListener(displayListener)
        super.onStop()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncDisplayRotation()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val active = repository.activeCall.value
        if (active != null && active.phase == CallPhase.ACTIVE &&
            (active.isVideo || active.isScreenSharing || active.isRemoteScreenSharing)
        ) {
            val layout = if (active.isRemoteScreenSharing) {
                repository.mediaController.remoteScreenLayout.value
            } else {
                repository.mediaController.remoteVideoLayout.value
            }
            val fallbackLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val (num, den) = computePipAspectRatio(
                videoW = layout.width,
                videoH = layout.height,
                rotationDeg = layout.rotationDeg,
                fallbackLandscape = fallbackLandscape
            )
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(num, den))
                .build()
            enterPictureInPictureMode(params)
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipMode = isInPictureInPictureMode
    }

    override fun onDestroy() {
        remoteSurface?.release()
        remoteSurface = null
        screenSurface?.release()
        screenSurface = null
        localSurface?.release()
        localSurface = null
        remoteTextureView = null
        screenTextureView = null
        localTextureView = null
        super.onDestroy()
    }

    companion object {
        const val ACTION_ANSWER_CALL = "com.facenative.android.ANSWER_CALL"
        const val ACTION_DECLINE_CALL = "com.facenative.android.DECLINE_CALL"
        const val ACTION_END_CALL = "com.facenative.android.END_CALL"
    }
}
