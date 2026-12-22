package com.facenative.android.core

import java.net.URI
import kotlinx.serialization.Serializable

// A revision invalidates the native snapshot even for two consecutive joins.
// Keep no participant identities or call IDs in this process-wide signal.
internal data class PickupSignal(val revision: Long = 0, val sawInvitation: Boolean = false) {
    fun observe(raw: RawCallEvent): PickupSignal {
        if (raw.isLoopback || raw.guid.isBlank()) return this
        return when (raw.event) {
            "incoming", "participant_joined", "participant_left", "members_changed",
            "responded_elsewhere", "declined", "ended" ->
                PickupSignal(revision + 1, sawInvitation || raw.event == "incoming")
            else -> this
        }
    }

    fun emptyReason(status: RegistrationStatus?): String = when {
        status == null -> "Checking registration on this device."
        status.failed -> "Check registration in Settings. Call updates may be unavailable."
        status.push != "ready" -> "Push disconnected. Call updates may be missing."
        !sawInvitation -> "No incoming invitation received since FaceNative started."
        else -> "No call has enough live participant information to join."
    }
}

internal fun registeredAddresses(handles: List<String>) = handles.map {
    it.removePrefix("mailto:").removePrefix("tel:")
}.filter { it.isNotBlank() }.distinct()

@Serializable
internal data class CallProgress(
    val audioIn: Long = 0,
    val videoIn: Long = 0,
    val audioOut: Long = 0,
    val videoOut: Long = 0,
    val audioRoute: Boolean = false,
    val videoRoute: Boolean = false,
    val errors: Long = 0
) {
    fun warning(previous: CallProgress?, video: Boolean, muted: Boolean): String? = when {
        previous == null -> null
        audioIn == previous.audioIn && videoIn == previous.videoIn -> "Waiting for incoming media"
        !muted && !audioRoute -> "Waiting for a microphone stream"
        !muted && audioOut == previous.audioOut -> "Microphone stream stalled"
        video && !videoRoute -> "Waiting for a camera stream"
        video && videoOut == previous.videoOut -> "Camera stream stalled"
        else -> null
    }
}

@Serializable
internal data class Discovery(
    val topics: Long = 0,
    val unhandled: Long = 0,
    val errors: Long = 0,
    val gaps: Long = 0,
    val invitations: Long = 0,
    val joins: Long = 0,
    val snapshots: Int = 0,
    val ready: Int = 0,
    val sibling: Boolean = false,
    val reasons: Map<String, Int> = emptyMap(),
    val media: CallProgress? = null
) {
    fun explanation(): String? = when {
        ready > 0 -> null
        "missingPeer" in reasons -> "Another device joined. Waiting for the other person."
        "missingDevice" in reasons -> "Waiting for another device on this account to join."
        "unconfirmed" in reasons -> "A saved session needs a fresh participant update before you can join."
        "incomplete" in reasons -> "Waiting for complete call details."
        "ringing" in reasons -> "Waiting for the invitation to be answered."
        errors > 0 -> "Some FaceTime updates could not be processed."
        gaps > 0 -> "Call updates were missed. Waiting for fresh details."
        else -> null
    }

    fun summary(start: Discovery?): String {
        fun diff(value: Long, baseline: Long?) = (value - (baseline ?: 0)).coerceAtLeast(0)
        return "Notifications ${diff(topics, start?.topics)}   Invitations ${diff(invitations, start?.invitations)}" +
            "\nJoins ${diff(joins, start?.joins)}   No event ${diff(unhandled, start?.unhandled)}" +
            "\nErrors ${diff(errors, start?.errors)}   Missed ${diff(gaps, start?.gaps)}"
    }
}

@Serializable
data class LiveCall(val guid: String, val peers: List<String>, val video: Boolean) {
    fun pickup(now: Long) = ActiveCallState(
        guid = guid,
        peerHandle = peers.first(),
        members = peers,
        direction = CallDirection.OUTGOING,
        phase = CallPhase.CONNECTING,
        isPickup = true,
        isVideo = video,
        isCameraEnabled = false,
        isMuted = true,
        isLoopback = false,
        audioRoute = if (video) AudioRoute.SPEAKER else AudioRoute.EARPIECE,
        availableRoutes = listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
        startedAtMs = now
    )
}

@Serializable
internal data class JoinRequest(val id: String, val name: String)

// Accept only an Apple FaceTime join URL. The fragment is a private invitation.
internal fun faceTimeLink(input: String): String? {
    val link = input.trim()
    if (link.length !in 32..2048) return null
    val uri = runCatching { URI(link) }.getOrNull() ?: return null
    if (uri.scheme != "https" || uri.rawAuthority != "facetime.apple.com" ||
        uri.rawPath != "/join" || uri.rawQuery != null) return null
    val fields = uri.rawFragment?.split('&') ?: return null
    if (fields.size != 3 || fields.any { !it.contains('=') }) return null
    val params = fields.associate { it.substringBefore('=') to it.substringAfter('=') }
    val token = Regex("[A-Za-z0-9_-]{6,512}={0,2}")
    if (params["v"] != "1" || !token.matches(params["p"].orEmpty()) ||
        !token.matches(params["k"].orEmpty())) return null
    return link
}
