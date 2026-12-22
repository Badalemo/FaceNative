package com.facenative.android

import com.facenative.android.core.CallPhase
import com.facenative.android.core.RawCallEvent
import com.facenative.android.core.RawMediaControlEvent
import com.facenative.android.core.answer
import com.facenative.android.core.callEvent
import com.facenative.android.core.nextCall
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CallLifecycleTest {
    private val ringing = nextCall(null, RawCallEvent("incoming", "A", isVideo = true), 100)!!
    private val joined = Json.decodeFromString<RawMediaControlEvent>(
        """{"cmd":"active_participants","guid":"A","count":1}"""
    ).callEvent()!!

    @Test
    fun peerPresenceCannotAnswerOrStartCameraBeforeAcceptance() {
        assertSame(ringing, nextCall(ringing, joined, 200))
        assertNull(ringing.answer("B", true))
        val accepted = ringing.answer("A", false)!!
        assertNull(accepted.answer("A", true))
        val active = nextCall(accepted, joined, 300)!!
        assertEquals(CallPhase.ACTIVE, active.phase)
        assertFalse(active.isVideo)
        assertFalse(active.isCameraEnabled)
        assertEquals(100L, active.startedAtMs)
        assertEquals(300L, active.connectedAtMs)
    }

    @Test
    fun audioInvitationStaysAudioEvenWithVideoAnswerIntent() {
        val incoming = nextCall(null, RawCallEvent("incoming", "A", isVideo = false), 0)!!
        val accepted = incoming.answer("A", true)!!
        assertFalse(accepted.isVideo)
        assertFalse(accepted.isCameraEnabled)
        assertEquals(CallPhase.CONNECTING, accepted.phase)
    }

    @Test
    fun outgoingMediaStartsOnceAndWaitsForExplicitDeparture() {
        val outgoing = nextCall(null, RawCallEvent("outgoing_ringing", "A"), 10)!!
        assertNull(RawMediaControlEvent("active_participants", "A", count = 0).callEvent())
        val active = nextCall(outgoing, joined, 20)!!
        assertEquals(CallPhase.ACTIVE, active.phase)
        assertSame(active, nextCall(active, joined, 30))
        assertSame(active, nextCall(active, RawCallEvent("incoming", "A"), 35))
        assertSame(active, nextCall(active, RawCallEvent("connecting", "A"), 40))
        assertSame(active, nextCall(active, RawCallEvent("participant_left", "A"), 45))
        assertNull(nextCall(active, RawCallEvent("ended", "A", reason = "remote_hangup"), 50))
        assertNull(nextCall(null, joined, 60))
    }

    @Test
    fun staleActionsAndOtherCallsCannotReplaceCurrentCall() {
        for (event in listOf("incoming", "connected", "ended", "declined", "failed", "video_upgraded")) {
            assertSame(ringing, nextCall(ringing, RawCallEvent(event, "B"), 30))
        }
        assertSame(ringing, nextCall(ringing, RawCallEvent("failed", ""), 40))
        assertNull(nextCall(null, RawCallEvent("incoming", ""), 50))
    }

    @Test
    fun failuresAndUnansweredCallsReleaseTheSlot() {
        val failed = Json.decodeFromString<RawMediaControlEvent>(
            """{"cmd":"call_failed","guid":"A","reason":"av_session_failed"}"""
        ).callEvent()!!
        assertEquals("av_session_failed", failed.error)
        assertNull(nextCall(ringing.answer("A", true), failed, 40))
        assertNull(nextCall(ringing, RawCallEvent("declined", "A"), 50))
        assertNull(nextCall(ringing, RawCallEvent("responded_elsewhere", "A"), 60))
        assertNull(nextCall(ringing, RawCallEvent("ended", "A"), 70))
    }

    @Test
    fun lateUpgradeCannotRestartADisabledCamera() {
        val upgrade = RawCallEvent("video_upgraded", "A")
        assertSame(ringing, nextCall(ringing, upgrade, 10))
        val active = nextCall(ringing.answer("A", false), joined, 20)!!
        val video = nextCall(active, upgrade, 30)!!
        assertTrue(video.isVideo && video.isCameraEnabled)
        val cameraOff = video.copy(isCameraEnabled = false)
        assertSame(cameraOff, nextCall(cameraOff, upgrade, 40))
        assertSame(cameraOff, nextCall(cameraOff, joined, 50))
    }

    @Test
    fun localVideoLoopbackStillConnectsSynchronously() {
        val start = RawCallEvent("outgoing_ringing", "loopback-call", isLoopback = true)
        val active = nextCall(nextCall(null, start, 10), RawCallEvent("connected", start.guid), 11)!!
        assertTrue(active.isLoopback)
        assertTrue(active.isVideo)
        assertEquals(CallPhase.ACTIVE, active.phase)
    }
}
