package com.facenative.android

import com.facenative.android.core.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.Decoder
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class MoveCallTest {
    private val link = "https://facetime.apple.com/join#v=1&p=sample_id-1&k=example_key-2"

    @Test fun acceptsExactFaceTimeLinkAndKeepsFragment() {
        assertEquals(link, faceTimeLink("  $link\n"))
        assertNull(faceTimeLink(link.replace("https", "http")))
        assertNull(faceTimeLink(link.replace("apple.com", "apple.com.fake.example")))
        assertNull(faceTimeLink(link.replace("apple.com", "apple.com@fake.example")))
        assertNull(faceTimeLink(link.replace("/join", "/join?redirect=evil")))
        assertNull(faceTimeLink(link.substringBefore("#")))
        assertNull(faceTimeLink("$link&k=another"))
        assertNull(faceTimeLink(link.replace("v=1", "v=2")))
    }

    @Test fun localQrRetainsPrivateFragment() {
        val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 0, 0,
            mapOf(com.google.zxing.EncodeHintType.MARGIN to 0))
        assertEquals(link, Decoder().decode(matrix).text)
    }

    @Test fun pickupStartsMutedAndDoesNotAnnounceARingingCall() {
        val session = Json.decodeFromString<LiveCall>(
            """{"guid":"abc","peers":["person"],"video":true}"""
        )
        val state = session.pickup(10)
        assertEquals(CallPhase.CONNECTING, state.phase)
        assertTrue(state.isPickup)
        assertTrue(state.isMuted)
        assertFalse(state.isCameraEnabled)
        val active = nextCall(state, RawCallEvent("connected", "abc"), 15)!!
        assertEquals(CallPhase.ACTIVE, active.phase)
        assertTrue(active.isMuted)
        assertFalse(active.isCameraEnabled)
        assertEquals(active, nextCall(active, RawCallEvent("ended", "other"), 20))
        assertNull(nextCall(state, RawCallEvent("failed", "abc"), 30))
    }

    @Test fun discoveryTracksConsecutiveJoinsAndDeparturesWithoutAnInvitation() {
        val first = PickupSignal().observe(RawCallEvent("participant_joined", "session"))
        assertFalse(first.sawInvitation)
        val second = first.observe(RawCallEvent("participant_joined", "session"))
        assertEquals(2L, second.revision)
        assertEquals(3L, second.observe(RawCallEvent("participant_left", "session")).revision)
        assertEquals(second, second.observe(RawCallEvent("incoming", "loop", isLoopback = true)))
        assertEquals(second, second.observe(RawCallEvent("incoming")))
    }

    @Test fun discoveryDistinguishesDisconnectedFromMissingInvitation() {
        val ready = RegistrationStatus(registration = "ready", push = "ready")
        val initial = PickupSignal()
        assertTrue(initial.emptyReason(ready).contains("No incoming"))
        assertTrue(initial.emptyReason(ready.copy(push = "working")).contains("disconnected"))
        val answered = initial.observe(RawCallEvent("incoming", "one"))
            .observe(RawCallEvent("responded_elsewhere", "one"))
        assertTrue(answered.sawInvitation)
        assertTrue(answered.emptyReason(ready).contains("participant"))
    }

    @Test fun addressListDeduplicatesServiceRegistrations() {
        assertEquals(listOf("user@example.org", "+10000000000"), registeredAddresses(
            listOf("mailto:user@example.org", "tel:+10000000000", "user@example.org", "")))
    }

    @Test fun diagnosticsAreRelativeAndDoNotCarryPeerIdentifiers() {
        val sample = Json.decodeFromString<Discovery>(
            """{"topics":7,"joins":4,"reasons":{"unconfirmed":1},"sibling":true,"media":{"audioIn":3,"videoRoute":true}}"""
        )
        assertTrue(sample.sibling)
        assertTrue(sample.explanation()!!.contains("fresh"))
        assertEquals(3L, sample.media!!.audioIn)
        assertTrue(sample.summary(Discovery(topics = 5, joins = 3)).contains("Notifications 2"))
        assertTrue(sample.summary(Discovery(joins = 9)).contains("Joins 0"))
        assertNull(sample.copy(ready = 1).explanation())
    }

    @Test fun distinguishesMissingPeerFromMissingSibling() {
        assertTrue(Discovery(reasons = mapOf("missingDevice" to 1)).explanation()!!.contains("another device"))
        assertTrue(Discovery(reasons = mapOf("missingPeer" to 1)).explanation()!!.contains("other person"))
    }

    @Test fun activeSignalingDoesNotImplyWorkingMedia() {
        val start = CallProgress(audioRoute = true, videoRoute = true)
        assertNull(start.warning(null, true, false))
        assertTrue(start.warning(start, true, false)!!.contains("incoming"))
        val received = start.copy(audioIn = 2)
        assertTrue(received.warning(start, true, false)!!.contains("Microphone"))
        assertNull(received.warning(start, false, true))
        val sent = received.copy(audioOut = 1)
        assertTrue(sent.warning(start, true, false)!!.contains("Camera"))
        assertNull(sent.copy(videoOut = 1).warning(start, true, false))
    }

    @Test fun networkVideoClockUsesTwentyFourThousandTicksPerSecond() {
        assertEquals(24000, com.facenative.android.media.cameraTicks(1_000_000))
        val start = 20_000_000_000L
        assertEquals(2400, com.facenative.android.media.cameraTicks(start + 100_000) -
            com.facenative.android.media.cameraTicks(start))
    }

    @Test fun audioPickupNeverRequestsCamera() {
        val call = LiveCall("audio", listOf("person"), false).pickup(100)
        assertFalse(call.isVideo)
        assertFalse(call.isCameraEnabled)
        assertTrue(call.isMuted)
    }
}
