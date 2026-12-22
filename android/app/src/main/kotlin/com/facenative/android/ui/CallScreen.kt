package com.facenative.android.ui

import android.view.TextureView
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BluetoothAudio
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.RotateRight
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.ScreenShare
import androidx.compose.material.icons.rounded.StopScreenShare
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import com.facenative.android.core.ActiveCallState
import com.facenative.android.core.AudioRoute
import com.facenative.android.core.CallPhase
import com.facenative.android.core.CallScreenOrientation
import com.facenative.android.core.CameraOrientationMode
import com.facenative.android.core.OrientationSettings
import com.facenative.android.core.formatDuration
import com.facenative.android.media.LocalVideoLayout
import com.facenative.android.media.RemoteVideoLayout
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val HIDE_CONTROLS_AFTER_MS = 4_000L
private val TileShape = RoundedCornerShape(20.dp)

/** Hands the video views to whoever owns the surfaces, and keeps their transforms current. */
class CallVideoViews(
    val remoteReady: (TextureView) -> Unit = {},
    val remoteLayout: (TextureView, RemoteVideoLayout) -> Unit = { _, _ -> },
    val screenReady: (TextureView) -> Unit = {},
    val screenLayout: (TextureView, RemoteVideoLayout) -> Unit = { _, _ -> },
    val localReady: (TextureView) -> Unit = {},
    val localLayout: (TextureView, LocalVideoLayout) -> Unit = { _, _ -> }
)

class CallActions(
    val answer: (Boolean) -> Unit = {},
    val decline: () -> Unit = {},
    val end: () -> Unit = {},
    val toggleMute: () -> Unit = {},
    val toggleCamera: () -> Unit = {},
    val flipCamera: () -> Unit = {},
    val toggleScreenShare: () -> Unit = {},
    val stopScreenShare: () -> Unit = {},
    val screenOrientation: (CallScreenOrientation) -> Unit = {},
    val cameraOrientation: (CameraOrientationMode) -> Unit = {},
    val rotateCamera: () -> Unit = {},
    val cycleAudioRoute: () -> Unit = {},
    /** Saves the picture of the shared screen when true, else of the other person's camera. */
    val savePhoto: (Boolean) -> Unit = {}
)

/** The call, as one surface: video or a contact card behind, glass controls in front. */
@Composable
fun CallScreen(
    state: ActiveCallState,
    name: String,
    remoteLayout: RemoteVideoLayout,
    remoteScreenLayout: RemoteVideoLayout,
    localLayout: LocalVideoLayout,
    orientation: OrientationSettings,
    inPipMode: Boolean,
    views: CallVideoViews,
    actions: CallActions,
    loopbackLevels: () -> Pair<Int, Int>,
    /** The "Move call" control. It decides itself whether to stay up while the others are hidden. */
    moveCall: @Composable (controlsShown: Boolean) -> Unit
) {
    var elapsed by remember(state.connectedAtMs) { mutableLongStateOf(0L) }
    LaunchedEffect(state.connectedAtMs) {
        val start = state.connectedAtMs ?: return@LaunchedEffect
        while (true) {
            elapsed = ((System.currentTimeMillis() - start) / 1000L).coerceAtLeast(0L)
            delay(1000L)
        }
    }
    val active = state.phase == CallPhase.ACTIVE
    val video = (state.isVideo || state.isRemoteScreenSharing) && active
    var cameraFirst by remember(state.isRemoteScreenSharing) { mutableStateOf(false) }
    // The small window has room for one picture, and its shape follows the shared screen.
    val screenFirst = state.isRemoteScreenSharing && (!cameraFirst || inPipMode)
    var options by remember { mutableStateOf(false) }
    var wanted by remember { mutableStateOf(true) }
    var touches by remember { mutableIntStateOf(0) }
    var dragging by remember { mutableStateOf(false) }
    val onDrag: (Boolean) -> Unit = { dragging = it }
    val accessibility = LocalContext.current.getSystemService(AccessibilityManager::class.java)
    LaunchedEffect(wanted, touches, video, options, dragging) {
        if (!wanted || !video || options || dragging || accessibility?.isTouchExplorationEnabled == true) return@LaunchedEffect
        delay(HIDE_CONTROLS_AFTER_MS)
        if (!dragging) wanted = false
    }
    val shown = !inPipMode && (wanted || !video)
    fun touch(action: () -> Unit): () -> Unit = {
        touches++
        action()
    }

    val backdrop = rememberBackdrop()
    val direction = LocalLayoutDirection.current
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val start = insets.calculateStartPadding(direction)
    val end = insets.calculateEndPadding(direction)
    val top = insets.calculateTopPadding()
    val bottom = insets.calculateBottomPadding()

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val stage = DpSize(maxWidth, maxHeight)
        val room = TileRoom(
            stage = stage,
            left = insets.calculateLeftPadding(direction) + 16.dp,
            top = top + if (shown) 76.dp else 12.dp,
            right = insets.calculateRightPadding(direction) + 16.dp,
            bottom = bottom + if (shown) 124.dp else 16.dp
        )
        // Tiles are placed and dragged in physical left and right, whatever the language.
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) { Box(
            Modifier
                .fillMaxSize()
                .backdropSource(backdrop)
                .background(if (video) Black else CardBackground)
                .then(
                    if (!video || inPipMode) Modifier
                    else Modifier.clickable(
                        remember { MutableInteractionSource() },
                        indication = null,
                        onClickLabel = if (shown) "Hide controls" else "Show controls"
                    ) {
                        if (options) options = false else wanted = !wanted
                    }.semantics {
                        contentDescription = if (screenFirst) "Shared screen from $name" else "Video from $name"
                    }
                )
        ) {
            if (video) {
                if (state.isRemoteScreenSharing) {
                    AndroidView(
                        factory = { TextureView(it).apply { isOpaque = false }.also(views.screenReady) },
                        update = { views.screenLayout(it, remoteScreenLayout) },
                        modifier = if (screenFirst) Modifier.fillMaxSize().zIndex(0f)
                        else Modifier.zIndex(2f).tile(room, DpSize(176.dp, 110.dp), onDrag, "Shared screen", "Show the shared screen large") {
                            cameraFirst = false
                        }
                    )
                }
                if (state.isVideo && !(screenFirst && inPipMode)) {
                    val wide = remoteLayout.width >= remoteLayout.height && remoteLayout.rotationDeg % 180 == 0
                    AndroidView(
                        factory = { TextureView(it).apply { isOpaque = false }.also(views.remoteReady) },
                        update = { views.remoteLayout(it, remoteLayout) },
                        modifier = if (!screenFirst) Modifier.fillMaxSize().zIndex(0f)
                        else Modifier.zIndex(2f).tile(room, tileSize(wide), onDrag, "Camera", "Show the camera large") {
                            cameraFirst = true
                        }
                    )
                }
                if (!inPipMode && !state.isLoopback && state.isVideo && state.isCameraEnabled &&
                    !state.isRemoteScreenSharing
                ) {
                    Box(
                        Modifier
                            .zIndex(2f)
                            .tile(room, tileSize(localLayout.rotationDeg % 180 == 0), onDrag)
                    ) {
                        AndroidView(
                            factory = { TextureView(it).also(views.localReady) },
                            update = { views.localLayout(it, localLayout) },
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .size(48.dp)
                                .clickable(onClickLabel = "Flip camera", role = Role.Button, onClick = touch(actions.flipCamera))
                                .semantics { contentDescription = "Flip camera" },
                            contentAlignment = Alignment.Center
                        ) {
                            Box(
                                Modifier.size(32.dp).background(Color.Black.copy(alpha = 0.45f), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(Icons.Rounded.Cameraswitch, null, tint = Color.White, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            } else {
                CallerCard(state, name, elapsed, Modifier.align(Alignment.Center).padding(horizontal = 32.dp).padding(bottom = 72.dp))
            }
        } }

        CompositionLocalProvider(LocalBackdrop provides backdrop) {
            // Top edge: who and how long, then whatever needs attention.
            Column(
                Modifier.align(Alignment.TopStart).padding(start = start + 16.dp, top = top + 12.dp, end = end + 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!inPipMode) AnimatedVisibility(shown && video, enter = fadeIn() + slideInVertically { -it }, exit = fadeOut() + slideOutVertically { -it }) {
                    val note = when {
                        state.isRemoteScreenSharing -> " · Shared screen"
                        state.isLoopback -> " · Loopback"
                        else -> ""
                    }
                    Column(
                        Modifier
                            // Leaves the photo and options buttons their own space on a phone.
                            .widthIn(max = (stage.width - start - end - 156.dp).coerceIn(120.dp, 420.dp))
                            .glass()
                            .padding(horizontal = 20.dp, vertical = 8.dp)
                    ) {
                        Text(name, color = Color.White, fontSize = 16.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(formatDuration(elapsed) + note, color = Color.White.copy(alpha = 0.78f), fontSize = 13.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (!inPipMode && active && state.isScreenSharing) SharingPill(
                    touch(actions.stopScreenShare),
                    // Ends beside the picture in the top corner on a phone.
                    Modifier.widthIn(max = (stage.width - start - end - 124.dp).coerceAtLeast(120.dp))
                )
                // Stays composed in picture in picture, so an open invitation is not lost.
                if (active && !state.isLoopback) moveCall(shown)
            }

            if (inPipMode) return@CompositionLocalProvider

            // Capsule of picture tools, with the options panel growing out of it.
            Column(
                Modifier.align(Alignment.TopEnd).padding(start = start + 16.dp, top = top + 12.dp, end = end + 16.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val changed = orientation.screen != CallScreenOrientation.AUTO || orientation.camera != CameraOrientationMode.AUTO
                AnimatedVisibility(
                    shown && state.phase != CallPhase.INCOMING_RINGING,
                    enter = fadeIn() + slideInVertically { -it },
                    exit = fadeOut() + slideOutVertically { -it }
                ) {
                    Row(Modifier.glass().padding(horizontal = 4.dp)) {
                        if (video) ToolButton(Icons.Rounded.PhotoCamera, "Save a photo to this device", false, touch { actions.savePhoto(screenFirst) })
                        ToolButton(Icons.Rounded.ScreenRotation, "Rotation options", options || changed, touch { options = !options })
                    }
                }
                AnimatedVisibility(
                    options && shown,
                    enter = fadeIn() + scaleIn(spring(0.8f, 300f), 0.6f, TransformOrigin(0.9f, 0f)),
                    exit = fadeOut() + scaleOut(spring(0.9f, 500f), 0.6f, TransformOrigin(0.9f, 0f))
                ) {
                    RotationPanel(orientation, localLayout, state.isVideo, actions)
                }
            }

            if (state.isLoopback && active) LoopbackMeter(state.isMuted, loopbackLevels, Modifier.align(Alignment.BottomCenter).padding(bottom = bottom + 132.dp))

            AnimatedVisibility(
                shown,
                Modifier.align(Alignment.BottomCenter).padding(start = start + 12.dp, end = end + 12.dp, bottom = bottom + 16.dp),
                enter = fadeIn() + slideInVertically { it },
                exit = fadeOut() + slideOutVertically { it }
            ) {
                if (state.phase == CallPhase.INCOMING_RINGING) {
                    Row(Modifier.widthIn(max = 420.dp).fillMaxWidth().padding(bottom = 24.dp), Arrangement.SpaceEvenly) {
                        AnswerButton(Icons.Rounded.CallEnd, "Decline", FnRedFill, actions.decline)
                        if (state.isVideo) AnswerButton(Icons.Rounded.Call, "Audio", Color.White.copy(alpha = 0.22f)) { actions.answer(false) }
                        AnswerButton(if (state.isVideo) Icons.Rounded.Videocam else Icons.Rounded.Call, "Accept", FnGreenFill) { actions.answer(state.isVideo) }
                    }
                } else {
                    ControlBar(state, active, actions, ::touch)
                }
            }
        }
    }
}

private val Black = Brush.verticalGradient(listOf(Color.Black, Color.Black))
private val CardBackground = Brush.linearGradient(listOf(Color(0xFF33475A), Color(0xFF1B2A35), Color(0xFF0E1519)))

private fun tileSize(wide: Boolean) = if (wide) DpSize(160.dp, 112.dp) else DpSize(112.dp, 160.dp)

/** The part of the stage a floating picture may rest in. */
private data class TileRoom(val stage: DpSize, val left: Dp, val top: Dp, val right: Dp, val bottom: Dp)

/** A floating picture that can be thrown to any corner. */
private fun Modifier.tile(
    space: TileRoom,
    size: DpSize,
    onDrag: (Boolean) -> Unit,
    description: String = "",
    label: String? = null,
    onClick: (() -> Unit)? = null
): Modifier = composed {
    val room by rememberUpdatedState(space)
    val tileSize by rememberUpdatedState(size)
    var held by remember { mutableStateOf(false) }
    // A tile that disappears under the finger never reports the end of its drag.
    DisposableEffect(Unit) { onDispose { if (held) onDrag(false) } }
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    var atRight by remember { mutableStateOf(true) }
    var atBottom by remember { mutableStateOf(false) }
    fun corner(right: Boolean, low: Boolean) = with(density) {
        Offset(
            (if (right) room.stage.width - room.right - tileSize.width else room.left).toPx(),
            (if (low) room.stage.height - room.bottom - tileSize.height else room.top).toPx()
        )
    }
    val place = remember { Animatable(corner(atRight, atBottom), Offset.VectorConverter) }
    val settle = spring<Offset>(dampingRatio = 0.8f, stiffness = 300f)
    LaunchedEffect(space, size) { if (!held) place.animateTo(corner(atRight, atBottom), settle) }
    this
        .offset { IntOffset(place.value.x.roundToInt(), place.value.y.roundToInt()) }
        .size(size)
        .clip(TileShape)
        .background(Color(0xFF1C1C1E))
        // Not keyed on the size: a camera that turns mid-drag must not cut the gesture off.
        .pointerInput(Unit) {
            val tracker = VelocityTracker()
            fun release(flung: Boolean) {
                held = false
                onDrag(false)
                val speed = if (flung) tracker.calculateVelocity() else null
                // Where the throw would come to rest decides the corner.
                val x = place.value.x + this.size.width / 2 + (speed?.x ?: 0f) * 0.2f
                val y = place.value.y + this.size.height / 2 + (speed?.y ?: 0f) * 0.2f
                atRight = x > room.stage.width.toPx() / 2
                atBottom = y > room.stage.height.toPx() / 2
                scope.launch {
                    place.animateTo(corner(atRight, atBottom), settle, Offset(speed?.x ?: 0f, speed?.y ?: 0f))
                }
            }
            detectDragGestures(
                onDragStart = {
                    held = true
                    onDrag(true)
                    tracker.resetTracking()
                },
                onDragEnd = { release(true) },
                onDragCancel = { release(false) }
            ) { change, amount ->
                change.consume()
                // The tile moves with the finger, so track the finger on the stage and not in the tile.
                val next = place.value + amount
                tracker.addPosition(change.uptimeMillis, next)
                scope.launch { place.snapTo(next) }
            }
        }
        .then(if (onClick == null) Modifier else Modifier.clickable(onClickLabel = label, role = Role.Button, onClick = onClick).semantics { contentDescription = description })
}

@Composable
private fun CallerCard(state: ActiveCallState, name: String, elapsed: Long, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Avatar(name, 128.dp)
        Spacer(Modifier.height(24.dp))
        Text(name, color = Color.White, fontSize = 32.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(6.dp))
        Text(
            when (state.phase) {
                CallPhase.INCOMING_RINGING -> if (state.isVideo) "FaceTime Video" else "FaceTime Audio"
                CallPhase.OUTGOING_RINGING -> "Ringing…"
                CallPhase.CONNECTING -> "Connecting…"
                CallPhase.ACTIVE -> formatDuration(elapsed)
                CallPhase.FAILED -> state.errorMessage ?: "Call failed"
                else -> ""
            },
            color = Color.White.copy(alpha = 0.78f),
            fontSize = 19.sp,
            lineHeight = 25.sp,
            textAlign = TextAlign.Center
        )
        if (state.isLoopback) Text("Loopback test", color = Color.White.copy(alpha = 0.78f), fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
    }
}

@Composable
private fun SharingPill(onStop: () -> Unit, modifier: Modifier = Modifier) {
    Row(modifier.glass().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.ScreenShare, null, tint = FnGreen, modifier = Modifier.size(20.dp))
        Text(
            "Sharing screen", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false).padding(horizontal = 10.dp)
        )
        Box(
            Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onStop).semantics { contentDescription = "Stop sharing your screen" },
            contentAlignment = Alignment.Center
        ) {
            Box(Modifier.size(30.dp).background(Color.White.copy(alpha = 0.2f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Close, null, tint = Color.White, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun ToolButton(icon: ImageVector, label: String, on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(52.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.size(40.dp).background(if (on) Color.White else Color.Transparent, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = if (on) Color.Black else Color.White, modifier = Modifier.size(23.dp))
        }
    }
}

@Composable
private fun ControlBar(state: ActiveCallState, active: Boolean, actions: CallActions, touch: (() -> Unit) -> () -> Unit) {
    Row(
        Modifier.widthIn(max = 460.dp).fillMaxWidth().glass(RoundedCornerShape(36.dp)).padding(horizontal = 8.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        val (routeIcon, routeName) = when (state.audioRoute) {
            AudioRoute.BLUETOOTH -> Icons.Rounded.BluetoothAudio to "Bluetooth"
            AudioRoute.SPEAKER -> Icons.Rounded.VolumeUp to "Speaker"
            AudioRoute.EARPIECE -> Icons.Rounded.PhoneInTalk to "Earpiece"
        }
        ControlButton(routeIcon, routeName, state.audioRoute != AudioRoute.EARPIECE, "Audio output, $routeName", null, touch(actions.cycleAudioRoute))
        if (state.isVideo) {
            ControlButton(
                if (state.isCameraEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                "Camera", state.isCameraEnabled, "Camera", if (state.isCameraEnabled) "On" else "Off", touch(actions.toggleCamera)
            )
        }
        ControlButton(
            if (state.isMuted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
            "Mute", state.isMuted, "Mute", if (state.isMuted) "On" else "Off", touch(actions.toggleMute)
        )
        if (active) {
            ControlButton(
                if (state.isScreenSharing) Icons.Rounded.StopScreenShare else Icons.Rounded.ScreenShare,
                "Share", state.isScreenSharing, if (state.isScreenSharing) "Stop sharing your screen" else "Share your screen",
                null, touch(actions.toggleScreenShare)
            )
        }
        ControlButton(Icons.Rounded.CallEnd, "End", false, "End call", null, actions.end, FnRedFill)
    }
}

@Composable
private fun RowScope.ControlButton(
    icon: ImageVector,
    text: String,
    on: Boolean,
    description: String,
    status: String?,
    onClick: () -> Unit,
    fill: Color = if (on) Color.White else Color.White.copy(alpha = 0.18f)
) {
    Column(
        Modifier
            // Equal shares, so End is never squeezed out of a narrow window.
            .weight(1f)
            .clip(RoundedCornerShape(24.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                if (status != null) stateDescription = status
            },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(Modifier.size(52.dp).background(fill, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = if (on) Color.Black else Color.White, modifier = Modifier.size(26.dp))
        }
        Text(text, color = Color.White, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, softWrap = false, modifier = Modifier.padding(top = 5.dp))
    }
}

@Composable
private fun AnswerButton(icon: ImageVector, text: String, fill: Color, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(76.dp).clip(CircleShape).background(fill).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = text },
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, null, tint = Color.White, modifier = Modifier.size(34.dp))
        }
        Text(text, color = Color.White, fontSize = 15.sp, modifier = Modifier.padding(top = 10.dp))
    }
}

@Composable
private fun RotationPanel(orientation: OrientationSettings, local: LocalVideoLayout, video: Boolean, actions: CallActions) {
    Column(
        Modifier.widthIn(max = 340.dp).glass(RoundedCornerShape(28.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Call screen", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Segmented(
            CallScreenOrientation.entries.map { it.label },
            orientation.screen.ordinal,
            { actions.screenOrientation(CallScreenOrientation.entries[it]) },
            Modifier.fillMaxWidth()
        )
        if (video) {
            val mode = if (orientation.camera == CameraOrientationMode.AUTO) "automatic" else "fixed"
            Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Your camera", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text("Sent at ${local.rotationDeg}°, $mode", color = Color.White.copy(alpha = 0.78f), fontSize = 13.sp)
                }
                Box(
                    Modifier.size(48.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.18f))
                        .clickable(role = Role.Button, onClick = actions.rotateCamera)
                        .semantics { contentDescription = "Turn your camera 90 degrees clockwise" },
                    contentAlignment = Alignment.Center
                ) { Icon(Icons.Rounded.RotateRight, null, tint = Color.White) }
            }
            Segmented(
                CameraOrientationMode.entries.map { it.label },
                orientation.camera.ordinal,
                { actions.cameraOrientation(CameraOrientationMode.entries[it]) },
                Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun LoopbackMeter(muted: Boolean, read: () -> Pair<Int, Int>, modifier: Modifier) {
    var levels by remember { mutableStateOf(0 to 0) }
    LaunchedEffect(Unit) {
        while (true) {
            levels = read()
            delay(100)
        }
    }
    Text(
        if (muted) "Microphone muted" else "Mic ${levels.first}%    Playback ${levels.second}%",
        modifier = modifier.glass().padding(horizontal = 18.dp, vertical = 10.dp),
        color = Color.White,
        fontSize = 15.sp
    )
}
