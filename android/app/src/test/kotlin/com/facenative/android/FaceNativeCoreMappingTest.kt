package com.facenative.android

import com.facenative.android.core.AudioRoute
import com.facenative.android.core.AuthUiState
import com.facenative.android.core.FaceNativeRepository
import com.facenative.android.core.RawAuthEvent
import com.facenative.android.core.RawCallEvent
import com.facenative.android.telecom.TelecomHelper
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FaceNativeCoreMappingTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun mapsRegisteredAuthEventFromRustJson() {
        val payload = """
            {"type":"registered","handles":["tel:+19025550199","mailto:test@icloud.com"],"relay_host":"http://192.168.1.10:8080"}
        """.trimIndent()
        val raw = json.decodeFromString<RawAuthEvent>(payload)
        val mapped = FaceNativeRepository.mapAuthEvent(raw)
        assertTrue(mapped is AuthUiState.Registered)
        val reg = mapped as AuthUiState.Registered
        assertEquals(listOf("tel:+19025550199", "mailto:test@icloud.com"), reg.handles)
        assertEquals("http://192.168.1.10:8080", reg.relayHost)
    }

    @Test
    fun parsesIncomingLoopbackCallEvent() {
        val payload = """
            {"event":"incoming","guid":"loopback-call","caller":"Local Loopback Test","members":["Local Loopback Test"],"is_video":true,"is_loopback":true}
        """.trimIndent()
        val raw = json.decodeFromString<RawCallEvent>(payload)
        assertEquals("incoming", raw.event)
        assertEquals("loopback-call", raw.guid)
        assertTrue(raw.isVideo)
        assertTrue(raw.isLoopback)
    }

    @Test
    fun mapsTelecomAudioRouteBitmasks() {
        assertEquals(AudioRoute.SPEAKER, TelecomHelper.telecomRouteToEnum(8))
        assertEquals(AudioRoute.BLUETOOTH, TelecomHelper.telecomRouteToEnum(2))
        assertEquals(AudioRoute.EARPIECE, TelecomHelper.telecomRouteToEnum(1))
        assertEquals(
            listOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER, AudioRoute.BLUETOOTH),
            TelecomHelper.supportedRoutesFromMask(1 or 2 or 8)
        )
    }
}
