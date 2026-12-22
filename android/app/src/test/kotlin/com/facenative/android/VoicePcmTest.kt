package com.facenative.android

import com.facenative.android.media.VoicePcm
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class VoicePcmTest {
    @Test
    fun loopbackLevelsMeasureSignedLittleEndianPcm() {
        assertEquals(0, VoicePcm.peakPercent(ByteArray(960)))
        assertEquals(100, VoicePcm.peakPercent(byteArrayOf(0, -128)))
        assertEquals(50, VoicePcm.peakPercent(byteArrayOf(0, 0, 0, 64)))
        assertEquals(1, VoicePcm.peakPercent(byteArrayOf(-1, 0)))
    }

    @Test
    fun shortReadsAreCombinedIntoExactlyTwentyMilliseconds() {
        assertEquals(24_000, VoicePcm.RATE)
        assertEquals(960, VoicePcm.FRAME_BYTES)
        val buffer = ByteArray(960)
        val input = ByteArray(960) { it.toByte() }
        VoicePcm.readFrame(buffer, { false }) { offset, remaining ->
            val n = minOf(remaining, 128)
            input.copyInto(buffer, offset, offset, offset + n)
            n
        }
        assertArrayEquals(input, buffer)
    }

    @Test
    fun muteDuringCaptureSilencesTheEntireFrame() {
        val buffer = ByteArray(960)
        var muted = false
        VoicePcm.readFrame(buffer, { muted }) { offset, remaining ->
            muted = offset == 0
            buffer.fill(1, offset, offset + remaining)
            minOf(remaining, 480)
        }
        assertArrayEquals(ByteArray(960), buffer)
    }

    @Test
    fun microphoneErrorsNeverForwardPartialOrStaleAudio() {
        for (error in listOf(-3, 0, 961)) {
            assertThrows(IllegalStateException::class.java) {
                VoicePcm.readFrame(ByteArray(960), { false }) { _, _ -> error }
            }
        }
    }
}
