package com.facenative.android.core

import android.content.Context
import android.content.Intent
import android.util.Log
import com.facenative.android.media.CallMediaController
import com.facenative.android.telecom.TelecomHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class FaceNativeRepository private constructor(
    private val appContext: Context
) : NativeCallback {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val _authState = MutableStateFlow<AuthUiState>(AuthUiState.Unconfigured)
    val authState: StateFlow<AuthUiState> = _authState.asStateFlow()

    private val _pickupSignal = MutableStateFlow(PickupSignal())
    internal val pickupSignal = _pickupSignal.asStateFlow()

    private val _activeCall = MutableStateFlow<ActiveCallState?>(null)
    val activeCall: StateFlow<ActiveCallState?> = _activeCall.asStateFlow()

    // One writer at a time, so an older save can never land after a newer one.
    private val saves = Dispatchers.IO.limitedParallelism(1)
    private val historyStore =
        JsonStore(File(appContext.filesDir, "call_history.json"), CallHistory.serializer(), CallHistory())
    private val _history = MutableStateFlow(historyStore.load())
    val history: StateFlow<CallHistory> = _history.asStateFlow()

    private val peopleStore = JsonStore(File(appContext.filesDir, "people.json"), People.serializer(), People())
    private val _people = MutableStateFlow(peopleStore.load())
    val people: StateFlow<People> = _people.asStateFlow()

    private val _dialing = MutableStateFlow(false)
    val dialing = _dialing.asStateFlow()
    private val _callError = MutableStateFlow<String?>(null)
    val callError = _callError.asStateFlow()

    private val _targetReachable = MutableStateFlow<Pair<String, Boolean>?>(null)
    val targetReachable: StateFlow<Pair<String, Boolean>?> = _targetReachable.asStateFlow()

    @Volatile
    private var initialized = false

    private val identityStorage = IdentityStorage(appContext)
    private val orientationPrefs = OrientationPreferences(appContext)
    private val _orientationSettings = MutableStateFlow(orientationPrefs.load())
    val orientationSettings: StateFlow<OrientationSettings> = _orientationSettings.asStateFlow()
    private val _registration = MutableStateFlow<RegistrationStatus?>(null)
    val registration = _registration.asStateFlow()
    private val _relayCheck = MutableStateFlow(RelayCheck())
    val relayCheck = _relayCheck.asStateFlow()

    override fun saveIdentityKeys(data: ByteArray): Boolean = try {
        identityStorage.save(data)
        true
    } catch (_: Exception) {
        false
    } finally {
        data.fill(0)
    }

    override fun onRegistrationStatus(json: String) {
        val status = runCatching { this.json.decodeFromString<RegistrationStatus>(json) }.getOrNull() ?: return
        _registration.value = status
        scope.launch {
            synchronized(RenewalReminder) {
                if (status == _registration.value) RenewalReminder.update(appContext, status)
            }
        }
    }

    fun checkRelay() {
        if (!initialized || _relayCheck.value.checking) return
        _relayCheck.value = _relayCheck.value.copy(checking = true)
        scope.launch {
            val ok = runCatching { NativeBridge.nativeCheckRelay() }.getOrDefault(false)
            _relayCheck.value = _relayCheck.value.result(ok, System.currentTimeMillis() / 1000)
        }
    }

    fun retryRenewal() {
        if (initialized && _registration.value?.registration == "retrying") NativeBridge.nativeRetryRenewal()
    }

    val mediaController: CallMediaController = CallMediaController(appContext)

    init {
        mediaController.setCameraOrientationMode(_orientationSettings.value.camera)
    }

    fun ensureInitialized() {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            if (!NativeBridge.isLoaded) {
                _authState.value = AuthUiState.Error(
                    "Native Rust core (libfacenative_core.so) is not bundled yet. Run scripts/build-rust-android.ps1."
                )
                return
            }
            initialized = try {
                val keys = identityStorage.load()
                try {
                    NativeBridge.nativeInit(appContext.filesDir.absolutePath, this, keys)
                } finally {
                    keys.fill(0)
                }
            } catch (_: Exception) {
                false
            }
            if (!initialized) {
                _authState.value = AuthUiState.Error("Could not open protected identity storage. Unlock Android and reopen the app.")
            } else {
                mediaController.setCameraOrientationMode(_orientationSettings.value.camera)
            }
        }
    }

    fun configureRelay(host: String, code: String, beeperToken: String) {
        ensureInitialized()
        if (!NativeBridge.isLoaded) return
        val origin = bridgeOrigin(host)
        if (!initialized || origin == null || code.isBlank()) return
        _relayCheck.value = RelayCheck(checking = true)
        NativeBridge.nativeConfigureRelay(origin, code.trim(), beeperToken)
    }

    fun signInApple(email: String, password: String) {
        ensureInitialized()
        if (!NativeBridge.isLoaded) return
        NativeBridge.nativeSignInApple(email, password)
    }

    fun submitTwoFactor(code: String) {
        ensureInitialized()
        if (!NativeBridge.isLoaded) return
        NativeBridge.nativeSubmitTwoFactor(code)
    }

    fun registerIds() {
        ensureInitialized()
        if (!NativeBridge.isLoaded) return
        NativeBridge.nativeRegisterIds()
    }

    fun updateNetworkInterfaces(ips: List<String>) {
        if (!initialized || !NativeBridge.isLoaded) return
        NativeBridge.nativeUpdateNetworkInterfaces(ips.toTypedArray())
    }

    fun checkTargetReachable(rawTarget: String) {
        val target = rawTarget.trim()
        if (target.isEmpty() || _authState.value !is AuthUiState.Registered) {
            _targetReachable.value = null
            return
        }
        scope.launch {
            ensureInitialized()
            if (!NativeBridge.isLoaded) return@launch
            val reachable = NativeBridge.nativeValidateTarget(target)
            _targetReachable.value = target to reachable
        }
    }

    private suspend fun move(action: String, guid: String = "", data: String = ""): String =
        withContext(Dispatchers.IO) {
            if (!initialized || _authState.value !is AuthUiState.Registered) return@withContext ""
            NativeBridge.nativeMoveCall(action, guid, data)
        }

    internal suspend fun discovery(guid: String = ""): Discovery? {
        val raw = move("discovery", guid)
        return runCatching { json.decodeFromString<Discovery>(raw) }.getOrNull()
    }

    suspend fun liveCalls(): List<LiveCall>? {
        val raw = move("list")
        return runCatching { json.decodeFromString<List<LiveCall>>(raw) }.getOrNull()
    }

    suspend fun sessionLink(guid: String): String? {
        val link = faceTimeLink(move("link", guid))
        return link.takeIf { _activeCall.value?.guid == guid }
    }

    internal suspend fun pendingGuest(guid: String): JoinRequest? {
        val raw = move("guest", guid)
        return runCatching { json.decodeFromString<JoinRequest>(raw) }.getOrNull()
    }

    suspend fun answerGuest(guid: String, id: String, allow: Boolean): Boolean =
        move(if (allow) "approve" else "deny", guid, id) == "ok"

    fun pickUpHere(call: LiveCall) {
        if (_authState.value !is AuthUiState.Registered || _activeCall.value != null ||
            _dialing.value || call.peers.isEmpty()) return
        val next = call.pickup(System.currentTimeMillis())
        _callError.value = null
        _dialing.value = true
        mediaController.setMuted(true)
        _activeCall.value = next
        scope.launch(Dispatchers.Main.immediate) {
            try {
                val joined = move("join", call.guid, json.encodeToString(call)) == "ok"
                if (_activeCall.value?.guid != call.guid) {
                    if (joined) NativeBridge.nativeEndCall(call.guid)
                    return@launch
                }
                if (!joined) {
                    handleCallEvent(RawCallEvent("failed", call.guid, error =
                        "Could not join here. Keep the original call open and refresh the list."))
                    return@launch
                }
                TelecomHelper.placeOutgoingCall(appContext, call.guid, next.peerHandle, call.video)
                // A successful join only means signaling completed. Wait for live media.
                scope.launch(Dispatchers.Main.immediate) {
                    delay(30_000)
                    val current = _activeCall.value
                    if (current?.guid == call.guid && current.startedAtMs == next.startedAtMs &&
                        current.phase == CallPhase.CONNECTING) {
                        handleCallEvent(RawCallEvent("failed", call.guid, error =
                            "Media did not connect. Continue on the original device."))
                    }
                }
            } finally {
                _dialing.value = false
            }
        }
    }

    internal suspend fun refreshMedia(guid: String): Boolean {
        if (_activeCall.value?.guid != guid || move("refresh_media", guid) != "ok") return false
        if (_activeCall.value?.guid != guid) return false
        mediaController.requestKeyFrame()
        return true
    }

    fun startOutgoingCall(target: String, isVideo: Boolean, caller: String) {
        val clean = target.trim()
        if (clean.isEmpty() || _activeCall.value != null || _dialing.value) return
        if (_authState.value !is AuthUiState.Registered) {
            _callError.value = "Complete FaceTime setup before placing a call."
            return
        }
        _callError.value = null
        _dialing.value = true
        scope.launch {
            try {
                val guid = NativeBridge.nativeStartCall(arrayOf(clean), isVideo, caller)
                if (guid.isNotBlank()) {
                    TelecomHelper.placeOutgoingCall(appContext, guid, clean, isVideo)
                }
            } finally {
                scope.launch(Dispatchers.Main.immediate) { _dialing.value = false }
            }
        }
    }

    fun startLoopbackCall(isVideo: Boolean, incoming: Boolean) {
        if (_activeCall.value != null || _dialing.value) return
        _callError.value = null
        ensureInitialized()
        if (!NativeBridge.isLoaded) return
        val guid = NativeBridge.nativeStartLoopbackCall(isVideo, incoming)
        if (guid.isNotEmpty() && !incoming) {
            TelecomHelper.placeOutgoingCall(appContext, guid, "Local Loopback Test", isVideo)
        }
    }

    fun answerCall(guid: String, isVideo: Boolean) {
        val accepted = _activeCall.value?.answer(guid, isVideo) ?: return
        _activeCall.value = accepted
        TelecomHelper.dismissIncoming(guid)
        NativeBridge.nativeAnswerCall(guid, accepted.isVideo)
    }

    fun declineCall(guid: String) {
        val current = _activeCall.value ?: return
        if (current.guid != guid || current.phase != CallPhase.INCOMING_RINGING) return
        handleCallEvent(RawCallEvent("declined", guid))
        NativeBridge.nativeDeclineCall(guid)
    }

    fun endCall(guid: String) {
        val current = _activeCall.value ?: return
        if (current.guid != guid) return
        if (current.phase == CallPhase.INCOMING_RINGING) return declineCall(guid)
        handleCallEvent(RawCallEvent("ended", guid, reason = "local_hangup"))
        NativeBridge.nativeEndCall(guid)
    }

    fun toggleMute() {
        val current = _activeCall.value ?: return
        val next = !current.isMuted
        _activeCall.value = current.copy(isMuted = next)
        mediaController.setMuted(next)
    }

    fun toggleCamera() {
        val current = _activeCall.value ?: return
        if (current.phase != CallPhase.ACTIVE) return
        if (!current.isVideo) {
            upgradeToVideo(current.guid)
            return
        }
        val next = !current.isCameraEnabled
        _activeCall.value = current.copy(isCameraEnabled = next)
        mediaController.setCameraEnabled(next)
        if (NativeBridge.isLoaded) {
            NativeBridge.nativeSetVideoEnabled(current.guid, next)
        }
    }

    fun flipCamera() {
        mediaController.flipCamera()
    }

    fun setCallScreenOrientation(screen: CallScreenOrientation) {
        val next = _orientationSettings.value.copy(screen = screen)
        _orientationSettings.value = next
        orientationPrefs.save(next)
    }

    fun setCameraOrientationMode(camera: CameraOrientationMode) {
        val next = _orientationSettings.value.copy(camera = camera)
        _orientationSettings.value = next
        orientationPrefs.save(next)
        mediaController.setCameraOrientationMode(camera)
    }

    fun rotateCameraClockwise() {
        val current = mediaController.localVideoLayout.value.rotationDeg
        setCameraOrientationMode(rotateClockwiseStep(current))
    }

    fun updateDisplayRotation(surfaceRotation: Int) {
        mediaController.updateDisplayRotation(surfaceRotation)
    }

    fun startScreenShare(
        resultCode: Int,
        data: Intent,
        displayW: Int,
        displayH: Int,
        densityDpi: Int
    ) {
        val current = _activeCall.value ?: return
        if (current.phase != CallPhase.ACTIVE || current.isScreenSharing) return
        PushForegroundService.promoteForScreenShare(
            context = appContext,
            call = current,
            onReady = {
                val active = _activeCall.value
                if (active == null || active.guid != current.guid || active.phase != CallPhase.ACTIVE) {
                    return@promoteForScreenShare
                }
                val started = mediaController.startScreenShare(
                    resultCode = resultCode,
                    data = data,
                    displayW = displayW,
                    displayH = displayH,
                    densityDpi = densityDpi,
                    onStopped = {
                        scope.launch(Dispatchers.Main.immediate) { stopScreenShare() }
                    }
                )
                if (started) {
                    _activeCall.value = active.copy(isScreenSharing = true)
                    if (NativeBridge.isLoaded) {
                        NativeBridge.nativeSetScreenEnabled(active.guid, true)
                    }
                } else {
                    PushForegroundService.promoteForCall(appContext, active)
                }
            },
            onFailed = { reason ->
                Log.w(TAG, "Screen share FGS promotion failed: $reason")
            }
        )
    }

    fun stopScreenShare() {
        mediaController.stopScreenShare()
        val current = _activeCall.value ?: return
        if (!current.isScreenSharing) return
        val updated = current.copy(isScreenSharing = false)
        _activeCall.value = updated
        if (NativeBridge.isLoaded) {
            NativeBridge.nativeSetScreenEnabled(current.guid, false)
        }
        PushForegroundService.promoteForCall(appContext, updated)
    }

    fun upgradeToVideo(guid: String) {
        val current = _activeCall.value ?: return
        if (current.guid != guid || current.phase != CallPhase.ACTIVE) return
        if (NativeBridge.isLoaded) {
            NativeBridge.nativeUpgradeToVideo(guid)
        }
    }

    fun selectAudioRoute(route: AudioRoute) {
        val current = _activeCall.value ?: return
        _activeCall.value = current.copy(audioRoute = route)
        TelecomHelper.setAudioRoute(current.guid, route)
    }

    fun updateAudioRoutesFromTelecom(guid: String, route: AudioRoute, available: List<AudioRoute>) {
        val current = _activeCall.value ?: return
        if (current.guid == guid) {
            _activeCall.value = current.copy(audioRoute = route, availableRoutes = available)
        }
    }

    // --- NativeCallback (called from Rust threads) ---

    override fun onAuthEvent(json: String) {
        try {
            val raw = this.json.decodeFromString<RawAuthEvent>(json)
            if (_relayCheck.value.checking && (raw.type == "relay_configured" || raw.type == "error")) {
                _relayCheck.value = RelayCheck(reachable = raw.type == "relay_configured", at = System.currentTimeMillis() / 1000)
            }
            _authState.value = mapAuthEvent(raw)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse auth event")
        }
    }

    override fun onCallEvent(json: String) {
        try {
            val raw = this.json.decodeFromString<RawCallEvent>(json)
            scope.launch(Dispatchers.Main.immediate) {
                _pickupSignal.value = _pickupSignal.value.observe(raw)
                handleCallEvent(raw)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse call event")
        }
    }

    override fun onMediaControl(json: String) {
        try {
            val raw = this.json.decodeFromString<RawMediaControlEvent>(json)
            scope.launch(Dispatchers.Main.immediate) {
                if (_activeCall.value?.guid != raw.guid) return@launch
                val event = raw.callEvent()
                if (event != null) {
                    handleCallEvent(event)
                } else when (raw.cmd) {
                    "request_key_frame" -> mediaController.requestKeyFrame()
                    "request_screen_key_frame" -> mediaController.requestScreenKeyFrame()
                    "remote_screen_share" -> {
                        val cur = _activeCall.value ?: return@launch
                        if (cur.isRemoteScreenSharing != raw.active) {
                            _activeCall.value = cur.copy(isRemoteScreenSharing = raw.active)
                        }
                        if (!raw.active) {
                            mediaController.clearRemoteScreen()
                        }
                    }
                    "set_video_bitrate" -> if (raw.bitrateBps > 0) {
                        mediaController.updateVideoBitrate(raw.bitrateBps)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse media control")
        }
    }

    override fun onVideoFrame(
        codec: Int,
        isConfig: Boolean,
        data: ByteArray,
        timestamp: Int,
        rotationDeg: Int
    ) {
        mediaController.onIncomingVideoFrame(codec, isConfig, data, timestamp, rotationDeg)
    }

    override fun onScreenFrame(
        codec: Int,
        isConfig: Boolean,
        data: ByteArray,
        timestamp: Int,
        rotationDeg: Int
    ) {
        mediaController.onIncomingScreenFrame(codec, isConfig, data, timestamp, rotationDeg)
        if (_activeCall.value?.isRemoteScreenSharing == false) {
            scope.launch(Dispatchers.Main.immediate) {
                val cur = _activeCall.value
                if (cur != null && cur.phase == CallPhase.ACTIVE && !cur.isRemoteScreenSharing) {
                    _activeCall.value = cur.copy(isRemoteScreenSharing = true)
                }
            }
        }
    }

    override fun onAudioPcm(data: ByteArray) {
        mediaController.onIncomingAudioPcm(data)
    }

    override fun onScreenAudioPcm(data: ByteArray) {
        mediaController.onIncomingScreenAudioPcm(data)
    }

    fun audioFailed(guid: String) {
        scope.launch(Dispatchers.Main.immediate) {
            handleCallEvent(RawCallEvent("failed", guid, error = "Audio unavailable. Check microphone access and the audio device."))
        }
    }

    private fun handleCallEvent(raw: RawCallEvent) {
        val current = _activeCall.value
        if (current == null && raw.event == "failed" && raw.guid.isBlank()) {
            _callError.value = raw.error ?: "Could not place the call."
            return
        }
        if (raw.guid.isBlank()) return
        if (raw.event == "incoming" && (_dialing.value || current != null) && raw.guid != current?.guid) {
            // This app supports one media session. Do not replace a call in progress.
            NativeBridge.nativeDeclineCall(raw.guid)
            recordBusy(raw)
            return
        }
        val next = nextCall(current, raw, System.currentTimeMillis())
        if (next == current) return
        _activeCall.value = next
        when {
            next == null && current != null -> {
                recordCallLog(current, callResult(current, raw.event, raw.reason))
                mediaController.stopAll()
                TelecomHelper.endConnection(current.guid)
                PushForegroundService.demoteToIdle(appContext)
                if (raw.event == "failed") {
                    _callError.value = raw.error ?: "Call failed"
                    NativeBridge.nativeEndCall(current.guid)
                }
            }
            next == null -> return
            current == null -> {
                _callError.value = null
                mediaController.setMuted(false)
                if (next.direction == CallDirection.INCOMING) {
                    TelecomHelper.reportIncomingCall(appContext, next.guid, next.peerHandle, next.isVideo)
                }
            }
            next.phase == CallPhase.ACTIVE && current.phase != CallPhase.ACTIVE -> {
                TelecomHelper.markActive(next.guid)
                if (next.isVideo && next.audioRoute == AudioRoute.SPEAKER) {
                    TelecomHelper.setAudioRoute(next.guid, AudioRoute.SPEAKER)
                }
                PushForegroundService.promoteForCall(appContext, next)
            }
            next.isVideo && !current.isVideo -> {
                PushForegroundService.promoteForCall(appContext, next)
            }
        }
    }

    private fun recordCallLog(call: ActiveCallState, outcome: CallResult) {
        if (call.isLoopback) return
        val duration = call.connectedAtMs?.let {
            ((System.currentTimeMillis() - it) / 1000L).coerceAtLeast(0L)
        } ?: 0L
        val entry = CallLogEntry(
            guid = call.guid,
            peerHandle = call.peerHandle,
            direction = call.direction,
            isVideo = call.isVideo,
            startedAtMs = call.startedAtMs,
            durationSecs = duration,
            outcome = outcome,
            isLoopback = call.isLoopback
        )
        addToHistory(entry)
    }

    private fun recordBusy(raw: RawCallEvent) {
        if (raw.isLoopback || _history.value.entries.any { it.guid == raw.guid }) return
        addToHistory(
            CallLogEntry(
                guid = raw.guid,
                peerHandle = raw.caller ?: raw.members.firstOrNull() ?: "FaceTime",
                direction = CallDirection.INCOMING,
                isVideo = raw.isVideo,
                startedAtMs = System.currentTimeMillis(),
                durationSecs = 0,
                outcome = CallResult.BUSY,
                isLoopback = false
            )
        )
    }

    private fun addToHistory(entry: CallLogEntry) {
        updateHistory { it.add(entry) }
        if (entry.outcome.isMissed) MissedCalls.notify(appContext, entry, _people.value.name(entry.peerHandle))
    }

    fun deleteCall(entry: CallLogEntry) = updateHistory { it.remove(entry) }
    fun clearHistory() = updateHistory { CallHistory() }
    fun renamePerson(handle: String, name: String) = updatePeople { it.rename(handle, name) }
    fun setFavorite(handle: String, on: Boolean) = updatePeople { it.favorite(handle, on) }

    private fun updateHistory(change: (CallHistory) -> CallHistory) {
        _history.update(change)
        scope.launch(saves) { if (!historyStore.save(_history.value)) Log.w(TAG, "Call history was not saved") }
    }

    private fun updatePeople(change: (People) -> People) {
        _people.update(change)
        scope.launch(saves) { if (!peopleStore.save(_people.value)) Log.w(TAG, "Names were not saved") }
    }

    companion object {
        private const val TAG = "FaceNativeRepo"

        @Volatile
        private var instance: FaceNativeRepository? = null

        fun getInstance(context: Context): FaceNativeRepository =
            instance ?: synchronized(this) {
                instance ?: FaceNativeRepository(context.applicationContext).also { instance = it }
            }

        internal fun mapAuthEvent(raw: RawAuthEvent): AuthUiState = when (raw.type) {
            "unconfigured" -> AuthUiState.Unconfigured
            "relay_configured" -> AuthUiState.RelayConfigured(raw.host.orEmpty())
            "signing_in" -> AuthUiState.SigningIn
            "needs_two_factor" -> AuthUiState.NeedsTwoFactor(
                trustedPhones = raw.trustedPhones,
                detail = raw.detail.orEmpty()
            )
            "registering_ids" -> AuthUiState.RegisteringIds
            "registered" -> AuthUiState.Registered(
                handles = raw.handles,
                relayHost = raw.relayHost.orEmpty()
            )
            "error" -> AuthUiState.Error(raw.message ?: "Unknown error")
            else -> AuthUiState.Unconfigured
        }
    }
}
