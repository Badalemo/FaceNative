package com.facenative.android

import com.facenative.android.core.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

class CallHistoryTest {
    @get:Rule val folder = TemporaryFolder()

    private fun call(
        direction: CallDirection,
        phase: CallPhase,
        connectedAt: Long? = null
    ) = ActiveCallState(
        "g", "tel:+15550100001", listOf("tel:+15550100001"), direction, phase, true, true, false, false,
        AudioRoute.SPEAKER, listOf(AudioRoute.SPEAKER), 1_000, connectedAt
    )

    private fun entry(guid: String, handle: String = "tel:+15550100001", result: CallResult = CallResult.ANSWERED) =
        CallLogEntry(guid, handle, CallDirection.INCOMING, true, 1_000, 5, result, false)

    @Test fun outcomesDescribeWhatHappened() {
        val ringing = call(CallDirection.INCOMING, CallPhase.INCOMING_RINGING)
        assertEquals(CallResult.MISSED, callResult(ringing, "ended", null))
        assertEquals(CallResult.DECLINED, callResult(ringing, "declined", null))
        assertEquals(CallResult.ELSEWHERE, callResult(ringing, "responded_elsewhere", null))
        val dialing = call(CallDirection.OUTGOING, CallPhase.OUTGOING_RINGING)
        assertEquals(CallResult.CANCELLED, callResult(dialing, "ended", "local_hangup"))
        assertEquals(CallResult.NO_ANSWER, callResult(dialing, "ended", null))
        assertEquals(CallResult.FAILED, callResult(dialing, "failed", null))
        assertEquals(CallResult.ANSWERED,
            callResult(call(CallDirection.INCOMING, CallPhase.ACTIVE, 2_000), "failed", null))
        // Accepted here, but media never connected: this is a failure, not a missed call.
        assertEquals(CallResult.FAILED,
            callResult(call(CallDirection.INCOMING, CallPhase.CONNECTING), "ended", null))
    }

    @Test fun durationsIncludeHours() {
        assertEquals("0:05", formatDuration(5))
        assertEquals("12:09", formatDuration(729))
        assertEquals("1:02:03", formatDuration(3_723))
        assertEquals("0:00", formatDuration(-4))
    }

    @Test fun callTimesAreRelativeToToday() {
        val zone = ZoneId.of("America/Toronto")
        fun ms(day: Int, hour: Int) = ZonedDateTime.of(2026, 12, day, hour, 5, 0, 0, zone).toInstant().toEpochMilli()
        val now = ms(21, 20)
        assertEquals("18:05", callTime(ms(21, 18), now, zone, Locale.US, true))
        assertEquals("6:05 PM", callTime(ms(21, 18), now, zone, Locale.US, false))
        assertEquals("Yesterday", callTime(ms(20, 23), now, zone, Locale.US, true))
        assertEquals("Thursday", callTime(ms(17, 9), now, zone, Locale.US, true))
        assertEquals("Dec 2", callTime(ms(2, 9), now, zone, Locale.US, true))
    }

    @Test fun handlesMatchAcrossFormats() {
        assertEquals(handleKey("tel:+15550100001"), handleKey("(555) 010-0001"))
        assertEquals(handleKey("mailto:Sam@Example.com"), handleKey("sam@example.com"))
        assertNotEquals(handleKey("+15550100001"), handleKey("+15550100002"))
        assertEquals("sam@example.com", displayHandle("mailto:sam@example.com"))
    }

    @Test fun historySurvivesReloadAndIsBounded() {
        val file = folder.root.resolve("history.json")
        val store = JsonStore(file, CallHistory.serializer(), CallHistory())
        val many = (1..250).fold(CallHistory()) { h, i -> h.add(entry("g$i")) }
        assertEquals(CallHistory.LIMIT, many.entries.size)
        assertEquals("g250", many.entries.first().guid)
        assertTrue(store.save(many))
        assertEquals(many, JsonStore(file, CallHistory.serializer(), CallHistory()).load())
    }

    @Test fun damagedFileFallsBackToEmpty() {
        val file = folder.root.resolve("history.json").apply { writeText("{broken") }
        assertEquals(CallHistory(), JsonStore(file, CallHistory.serializer(), CallHistory()).load())
        assertEquals("{broken", folder.root.resolve("history.json.unreadable").readText())
    }

    @Test fun peopleAreNamedPinnedAndForgotten() {
        var people = People().rename("tel:+15550100001", " Sam ")
        assertEquals("Sam", people.name("555-010-0001"))
        people = people.favorite("tel:+15550100001", true)
        assertEquals(listOf("Sam"), people.favorites.map { it.name })
        people = people.rename("+15550100001", "")
        assertEquals("+15550100001", people.name("tel:+15550100001"))
        assertTrue(people.isFavorite("+15550100001"))
        people = people.favorite("+15550100001", false)
        assertTrue(people.all.isEmpty())
    }

    @Test fun initialsComeFromNamesOnly() {
        assertEquals("SL", initials("Sam Lee"))
        assertEquals("S", initials("sam@example.com"))
        assertEquals("", initials("+1 555 010 0001"))
    }
}
