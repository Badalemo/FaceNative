package com.facenative.android.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class TrustedPhoneDto(
    val id: Int,
    @SerialName("obfuscated_number") val obfuscatedNumber: String
)

sealed interface AuthUiState {
    data object Unconfigured : AuthUiState
    data class RelayConfigured(val host: String) : AuthUiState
    data object SigningIn : AuthUiState
    data class NeedsTwoFactor(val trustedPhones: List<TrustedPhoneDto>, val detail: String) : AuthUiState
    data object RegisteringIds : AuthUiState
    data class Registered(val handles: List<String>, val relayHost: String) : AuthUiState
    data class Error(val message: String) : AuthUiState
}

enum class CallPhase {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    CONNECTING,
    ACTIVE,
    ENDED,
    FAILED
}

@Serializable
enum class CallDirection {
    INCOMING,
    OUTGOING
}

enum class AudioRoute {
    EARPIECE,
    SPEAKER,
    BLUETOOTH
}

data class ActiveCallState(
    val guid: String,
    val peerHandle: String,
    val members: List<String>,
    val direction: CallDirection,
    val phase: CallPhase,
    val isVideo: Boolean,
    val isCameraEnabled: Boolean,
    val isMuted: Boolean,
    val isLoopback: Boolean,
    val audioRoute: AudioRoute,
    val availableRoutes: List<AudioRoute>,
    val startedAtMs: Long,
    val connectedAtMs: Long? = null,
    val isPickup: Boolean = false,
    val isScreenSharing: Boolean = false,
    val isRemoteScreenSharing: Boolean = false,
    val errorMessage: String? = null
)

@Serializable
data class CallLogEntry(
    val guid: String,
    val peerHandle: String,
    val direction: CallDirection,
    val isVideo: Boolean,
    val startedAtMs: Long,
    val durationSecs: Long,
    val outcome: CallResult,
    val isLoopback: Boolean
)

@Serializable
data class RawAuthEvent(
    val type: String,
    val host: String? = null,
    val detail: String? = null,
    @SerialName("trusted_phones") val trustedPhones: List<TrustedPhoneDto> = emptyList(),
    val handles: List<String> = emptyList(),
    @SerialName("relay_host") val relayHost: String? = null,
    val message: String? = null
)

@Serializable
data class RawCallEvent(
    val event: String,
    val guid: String = "",
    val caller: String? = null,
    val members: List<String> = emptyList(),
    val targets: List<String> = emptyList(),
    @SerialName("is_video") val isVideo: Boolean = true,
    @SerialName("is_loopback") val isLoopback: Boolean = false,
    @SerialName("participant_count") val participantCount: Int = 0,
    val handle: String? = null,
    val added: Boolean = false,
    val reason: String? = null,
    val error: String? = null,
    val requestor: String? = null,
    val nickname: String? = null,
    val pseud: String? = null
)

@Serializable
data class RawMediaControlEvent(
    val cmd: String,
    val guid: String = "",
    @SerialName("bitrate_bps") val bitrateBps: Int = 0,
    val count: Int = 0,
    val active: Boolean = false,
    val reason: String? = null
)

object CodecIds {
    const val H265 = 0
    const val H264 = 1
}
