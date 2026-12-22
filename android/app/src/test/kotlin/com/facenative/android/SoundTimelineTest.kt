package com.facenative.android

import com.facenative.android.media.SoundTimeline
import org.junit.Assert.assertEquals
import org.junit.Test

class SoundTimelineTest {
    private val second = 1_000_000L

    @Test
    fun startsAtTheCallTimeOfTheFirstSample() {
        // A share that begins 60 s into the call, like the pictures on the same clock.
        assertEquals(60 * 48_000, SoundTimeline().stamp(60 * second + 20_000L))
    }

    @Test
    fun staysEvenWhenReadsArriveInBursts() {
        val timeline = SoundTimeline()
        val first = timeline.stamp(10 * second)
        val late = longArrayOf(75_000L, 75_100L, 75_200L, 80_000L)
        late.forEachIndexed { i, us ->
            assertEquals(first + (i + 1) * 960, timeline.stamp(10 * second + us))
        }
    }

    @Test
    fun catchesUpAfterAPauseAndNeverGoesBack() {
        val timeline = SoundTimeline()
        timeline.stamp(second)
        assertEquals(3 * 48_000 - 960, timeline.stamp(3 * second))
        assertEquals(3 * 48_000, timeline.stamp(second))
    }
}
