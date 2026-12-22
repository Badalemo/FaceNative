package com.facenative.android

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import com.facenative.android.core.AuthUiState
import com.facenative.android.core.MissedCalls
import com.facenative.android.core.PushForegroundService
import com.facenative.android.core.RenewalReminder
import com.facenative.android.ui.CallActivity
import com.facenative.android.ui.FaceNativeTheme
import com.facenative.android.ui.HomeActions
import com.facenative.android.ui.HomeScreen
import com.facenative.android.ui.HomeState
import com.facenative.android.ui.SettingsScreen
import com.facenative.android.ui.PickUpDialog
import com.facenative.android.core.faceTimeLink

class MainActivity : ComponentActivity() {

    private var openRenewal by mutableStateOf(false)
    private var pickup by mutableStateOf<String?>(null)

    private var showCalls by mutableStateOf(false)
    private var resumeCount by mutableStateOf(0)

    override fun onResume() {
        super.onResume()
        resumeCount++
        PushForegroundService.start(this)
        MissedCalls.clear(this)
    }

    private fun receiveLink(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND || intent.type != "text/plain") return
        val link = faceTimeLink(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()) ?: return
        intent.removeExtra(Intent.EXTRA_TEXT)
        pickup = link
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receiveLink(intent)
        openRenewal = intent.action == RenewalReminder.OPEN
        showCalls = intent.action == MissedCalls.OPEN
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        // The app draws its own fades, so the system need not put a grey strip under the gesture bar.
        window.isNavigationBarContrastEnforced = false
        super.onCreate(savedInstanceState)
        receiveLink(intent)
        openRenewal = intent.action == RenewalReminder.OPEN
        showCalls = intent.action == MissedCalls.OPEN
        val repository = (application as FaceNativeApp).repository

        setContent {
            FaceNativeTheme {
                val authState by repository.authState.collectAsState()
                val registration by repository.registration.collectAsState()
                val relayCheck by repository.relayCheck.collectAsState()
                val history by repository.history.collectAsState()
                val people by repository.people.collectAsState()
                val activeCall by repository.activeCall.collectAsState()
                val targetReachable by repository.targetReachable.collectAsState()
                val dialing by repository.dialing.collectAsState()
                val callError by repository.callError.collectAsState()
                val orientationSettings by repository.orientationSettings.collectAsState()

                var showSettings by rememberSaveable { mutableStateOf(authState !is AuthUiState.Registered) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { _ -> }

                LaunchedEffect(Unit) {
                    permissionLauncher.launch(
                        arrayOf(
                            Manifest.permission.CAMERA,
                            Manifest.permission.RECORD_AUDIO,
                            Manifest.permission.POST_NOTIFICATIONS,
                            Manifest.permission.BLUETOOTH_CONNECT
                        )
                    )
                }

                LaunchedEffect(authState) {
                    if (authState is AuthUiState.Registered) {
                        showSettings = false
                    }
                }

                LaunchedEffect(showCalls) {
                    if (showCalls && authState is AuthUiState.Registered) showSettings = false
                    showCalls = false
                }

                LaunchedEffect(activeCall?.guid) {
                    if (activeCall != null) {
                        startActivity(
                            Intent(this@MainActivity, CallActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                            }
                        )
                    }
                }

                val signal by repository.pickupSignal.collectAsState()
                val canDiscover = authState is AuthUiState.Registered && activeCall == null && !dialing
                var joinable by remember(authState, canDiscover) { mutableStateOf(false) }
                LaunchedEffect(canDiscover, signal, registration, resumeCount, pickup) {
                    if (canDiscover && pickup == null) {
                        joinable = !repository.liveCalls().isNullOrEmpty()
                    }
                }
                if (activeCall == null && !dialing) {
                    pickup?.let { initial -> PickUpDialog(repository, initial, resumeCount) { pickup = null } }
                } else if (pickup != null) {
                    LaunchedEffect(Unit) { pickup = null }
                }

                val actions = remember {
                    HomeActions(
                        check = repository::checkTargetReachable,
                        call = { to, video, from -> repository.startOutgoingCall(to, video, from) },
                        moveCall = { pickup = "" },
                        rename = repository::renamePerson,
                        favorite = repository::setFavorite,
                        delete = repository::deleteCall
                    )
                }
                HomeScreen(
                    state = HomeState(
                        authState, registration, history, people, targetReachable, dialing, callError, joinable
                    ),
                    actions = actions,
                    onSettings = showSettings || openRenewal,
                    onTab = { showSettings = it; openRenewal = false }
                ) { insets ->
                    SettingsScreen(
                        authState = authState,
                        registration = registration,
                        relayCheck = relayCheck,
                        onCheckRelay = repository::checkRelay,
                        onRetryRenewal = repository::retryRenewal,
                        onConfigureRelay = repository::configureRelay,
                        onSignInApple = repository::signInApple,
                        onSubmitTwoFactor = repository::submitTwoFactor,
                        onRetryRegister = repository::registerIds,
                        onStartLoopback = { isVideo, incoming -> repository.startLoopbackCall(isVideo, incoming) },
                        orientationSettings = orientationSettings,
                        onSelectScreenOrientation = repository::setCallScreenOrientation,
                        onSelectCameraOrientation = repository::setCameraOrientationMode,
                        historySize = history.entries.size,
                        onClearHistory = repository::clearHistory,
                        insets = insets
                    )
                }
            }
        }
    }
}
