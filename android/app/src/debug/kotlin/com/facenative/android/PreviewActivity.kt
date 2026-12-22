package com.facenative.android

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.view.Surface
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.facenative.android.core.ActiveCallState
import com.facenative.android.core.AudioRoute
import com.facenative.android.core.AuthUiState
import com.facenative.android.core.CallDirection
import com.facenative.android.core.CallHistory
import com.facenative.android.core.CallLogEntry
import com.facenative.android.core.CallPhase
import com.facenative.android.core.CallResult
import com.facenative.android.core.OrientationSettings
import com.facenative.android.core.People
import com.facenative.android.core.Person
import com.facenative.android.media.LocalVideoLayout
import com.facenative.android.media.RemoteVideoLayout
import com.facenative.android.ui.CallActions
import com.facenative.android.ui.CallScreen
import com.facenative.android.ui.CallVideoViews
import com.facenative.android.ui.FaceNativeTheme
import com.facenative.android.ui.HomeActions
import com.facenative.android.ui.HomeScreen
import com.facenative.android.ui.HomeState

/**
 * The screens with made-up data, for looking at them without an account or a call:
 * `am start -n com.facenative.android/.PreviewActivity --es screen video --ez phone true --ez dark true`
 */
class PreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        val screen = intent.getStringExtra("screen") ?: "home"
        val phone = intent.getBooleanExtra("phone", false)
        val dark = intent.getBooleanExtra("dark", false)
        setContent {
            FaceNativeTheme(dark = dark || screen !in listOf("home", "empty")) {
                Box(Modifier.fillMaxSize().background(Color.DarkGray), contentAlignment = Alignment.Center) {
                    Box(if (phone) Modifier.size(375.dp, 780.dp) else Modifier.fillMaxSize()) {
                        if (screen in listOf("home", "empty")) Home(screen == "empty") else Call(screen)
                    }
                }
            }
        }
    }

    @androidx.compose.runtime.Composable
    private fun Home(empty: Boolean) {
        var people by remember {
            mutableStateOf(
                if (empty) People()
                else People(listOf(Person("+15550100001", "Alex Morgan", true), Person("+15550100002", "Sam Lee", true), Person("mum@example.com", "Mum", true)))
            )
        }
        val now = System.currentTimeMillis()
        val history = remember {
            if (empty) CallHistory()
            else CallHistory(List(14) {
                CallLogEntry(
                    "g$it", listOf("+15550100001", "mum@example.com", "+15550100009", "+15550100002")[it % 4],
                    if (it % 3 == 0) CallDirection.OUTGOING else CallDirection.INCOMING, it % 2 == 0,
                    now - it * it * 3_600_000L, 65L * it,
                    if (it % 3 == 1) CallResult.MISSED else CallResult.ANSWERED, false
                )
            })
        }
        HomeScreen(
            HomeState(AuthUiState.Registered(listOf("+15550100000"), "relay"), null, history, people, joinable = !empty),
            HomeActions(
                rename = { handle, name -> people = people.rename(handle, name) },
                favorite = { handle, on -> people = people.favorite(handle, on) }
            ),
            onSettings = false,
            onTab = {}
        ) {}
    }

    @androidx.compose.runtime.Composable
    private fun Call(screen: String) {
        val video = screen != "audio"
        var state by remember {
            mutableStateOf(
                ActiveCallState(
                    guid = "preview", peerHandle = "+15550100001", members = emptyList(),
                    direction = if (screen == "incoming") CallDirection.INCOMING else CallDirection.OUTGOING,
                    phase = if (screen == "incoming") CallPhase.INCOMING_RINGING else CallPhase.ACTIVE,
                    isVideo = video, isCameraEnabled = true, isMuted = false, isLoopback = false,
                    audioRoute = AudioRoute.SPEAKER, availableRoutes = emptyList(),
                    startedAtMs = System.currentTimeMillis(), connectedAtMs = System.currentTimeMillis() - 754_000,
                    isPickup = false, isScreenSharing = screen == "sharing", isRemoteScreenSharing = screen == "screen",
                    errorMessage = null
                )
            )
        }
        CallScreen(
            state = state, name = "Alex Morgan",
            remoteLayout = RemoteVideoLayout(720, 1280, 0), remoteScreenLayout = RemoteVideoLayout(1280, 800, 0),
            localLayout = LocalVideoLayout(720, 1280, 90, 90, true),
            orientation = OrientationSettings(), inPipMode = false,
            views = CallVideoViews(
                remoteReady = { paint(it, 0xFFE8A87C.toInt(), 0xFF41729F.toInt()) },
                screenReady = { paint(it, 0xFFFFFFFF.toInt(), 0xFFDDE6F0.toInt()) },
                localReady = { paint(it, 0xFF85CDCA.toInt(), 0xFF2F4858.toInt()) }
            ),
            actions = CallActions(
                toggleMute = { state = state.copy(isMuted = !state.isMuted) },
                toggleCamera = { state = state.copy(isCameraEnabled = !state.isCameraEnabled) }
            ),
            loopbackLevels = { 0 to 0 },
            moveCall = {}
        )
    }

    private fun paint(view: TextureView, from: Int, to: Int) {
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                val surface = Surface(texture)
                val canvas: Canvas = surface.lockCanvas(null)
                val fill = Paint(Paint.ANTI_ALIAS_FLAG)
                fill.shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), from, to, Shader.TileMode.CLAMP)
                canvas.drawPaint(fill)
                val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66000000; strokeWidth = 6f }
                for (i in 0..width step 90) canvas.drawLine(i.toFloat(), 0f, i * 0.8f, height.toFloat(), line)
                surface.unlockCanvasAndPost(canvas)
                surface.release()
            }

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
        }
    }
}
