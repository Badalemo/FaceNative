package com.facenative.android.core

/** Rust emits signaling and AV events independently. Both refer to the same call GUID. */
internal fun RawMediaControlEvent.callEvent(): RawCallEvent? = when (cmd) {
    "active_participants" -> if (count > 0) {
        RawCallEvent("connected", guid, participantCount = count)
    } else null // A temporary relay interruption does not mean the peer hung up.
    "call_failed" -> RawCallEvent("failed", guid, error = reason ?: "Media session failed")
    else -> null
}

internal fun ActiveCallState.answer(guid: String, video: Boolean): ActiveCallState? {
    if (this.guid != guid || phase != CallPhase.INCOMING_RINGING) return null
    val useVideo = isVideo && video
    return copy(phase = CallPhase.CONNECTING, isVideo = useVideo, isCameraEnabled = useVideo)
}

internal fun nextCall(
    current: ActiveCallState?,
    event: RawCallEvent,
    nowMs: Long
): ActiveCallState? {
    if (event.guid.isBlank()) return current
    if (current == null) {
        val incoming = when (event.event) {
            "incoming" -> true
            "outgoing_ringing" -> false
            else -> return null
        }
        val members = if (incoming) event.members else event.targets
        val peer = (if (incoming) event.caller else null) ?: members.firstOrNull() ?: "FaceTime"
        return ActiveCallState(
            guid = event.guid,
            peerHandle = peer,
            members = members.ifEmpty { listOf(peer) },
            direction = if (incoming) CallDirection.INCOMING else CallDirection.OUTGOING,
            phase = if (incoming) CallPhase.INCOMING_RINGING else CallPhase.OUTGOING_RINGING,
            isVideo = event.isVideo,
            isCameraEnabled = event.isVideo,
            isMuted = false,
            isLoopback = event.isLoopback,
            audioRoute = if (event.isVideo) AudioRoute.SPEAKER else AudioRoute.EARPIECE,
            availableRoutes = listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
            startedAtMs = nowMs
        )
    }
    if (event.guid != current.guid) return current
    return when (event.event) {
        "connected" -> when (current.phase) {
            CallPhase.CONNECTING, CallPhase.OUTGOING_RINGING ->
                current.copy(phase = CallPhase.ACTIVE, connectedAtMs = nowMs)
            else -> current // Never accept a ringing invitation on a peer event.
        }
        "video_upgraded" -> if (current.phase == CallPhase.ACTIVE && !current.isVideo) {
            current.copy(isVideo = true, isCameraEnabled = true)
        } else current
        "declined", "responded_elsewhere", "ended", "failed" -> null
        else -> current
    }
}
