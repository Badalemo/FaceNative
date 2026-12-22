package com.facenative.android

import com.facenative.android.core.LEGACY_BRIDGE
import com.facenative.android.core.RegistrationStatus
import com.facenative.android.core.RelayCheck
import com.facenative.android.core.bridgeOrigin
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class RegistrationTest {
    @Test fun bridgeRequiresHttpsOrigin() {
        assertEquals(LEGACY_BRIDGE, bridgeOrigin(LEGACY_BRIDGE))
        assertEquals("https://relay.example:8443", bridgeOrigin(" https://relay.example:8443/ "))
        assertEquals("https://relay.example", bridgeOrigin("Https://Relay.example"))
        assertEquals("https://relay.example", bridgeOrigin("relay.example"))
        for (bad in listOf("http://192.168.1.50:8080", "wss://relay.example/api/v1/provider",
            "https://me@relay.example", "https://relay.example?code=1", "https://relay.example#fragment",
            "", "https://", "https://host:70000", LEGACY_BRIDGE + "https://relay.example", "https://relay.example/api/v1/bridge")) {
            assertNull(bad, bridgeOrigin(bad))
        }
    }

    private val state = RegistrationStatus(1000L, 87400L, "ready", "ready")

    @Test fun hourlyWarningIsNotAnExpiryGuarantee() {
        assertEquals(83800L, state.reminderAt)
        assertTrue(state.advice(1001).contains("earlier"))
        assertTrue(state.advice(83800).contains("approaching"))
        assertTrue(state.advice(87400).contains("due"))
    }

    @Test fun shortHeartbeatLeavesTimeAfterRegistration() {
        assertEquals(1450L, state.copy(renewAt = 1600L).reminderAt)
    }

    @Test fun unexpectedRequestOverridesFutureDeadline() {
        val retry = state.copy(registration = "retrying")
        assertTrue(retry.failed)
        assertTrue(retry.advice(1050).contains("failed"))
        assertFalse(state.copy(push = "retrying").failed)
        assertTrue(state.copy(registration = "stopped").failed)
        assertTrue(state.copy(saved = false).failed)
    }

    @Test fun stoppedRegistrationNeedsSignInEvenWhenPushIsReady() {
        val stopped = state.copy(registration = "stopped")
        assertTrue(stopped.stopped)
        assertTrue(stopped.advice(1050).contains("sign in again"))
        assertFalse(state.copy(registration = "retrying").stopped)
        assertFalse(state.copy(push = "stopped").stopped)
        assertFalse(state.advice(1050).contains("sign in again"))
    }

    @Test fun repeatedMissesKeepTheFirstTimestampUntilContact() {
        val missed = RelayCheck().result(false, 100L).result(false, 400L)
        assertEquals(100L, missed.firstMiss)
        assertEquals(400L, missed.at)
        assertNull(missed.result(true, 500L).firstMiss)
    }

    @Test fun missingDeadlineDoesNotInventAnOfflineWindow() {
        val sample = Json.decodeFromString<RegistrationStatus>(
            """{"registeredAt":null,"renewAt":null,"registration":"ready","push":"working","saved":true}"""
        )
        assertNull(sample.reminderAt)
        assertTrue(sample.advice(1500).contains("unavailable"))
    }
}
