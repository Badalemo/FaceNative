package com.facenative.android

import com.facenative.android.core.CodecIds
import com.facenative.android.media.KeyframeGate
import com.facenative.android.media.PendingVideoBuffer
import com.facenative.android.media.CallClock
import com.facenative.android.media.VideoTimeline
import com.facenative.android.media.VideoTimestampNormalizer
import com.facenative.android.media.cameraTicks
import com.facenative.android.media.computeAspectFitTransform
import com.facenative.android.media.computeScreenCaptureSize
import com.facenative.android.media.isKeyFrameAnnexB
import com.facenative.android.media.rtpTicksToUs
import com.facenative.android.media.screenTicks
import com.facenative.android.media.splitVideoBitrate
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoBufferTest {
    @Test
    fun rebuiltDecoderWaitsForKeyframeAndAsksForOne() {
        var asked = 0
        val gate = KeyframeGate { asked++; true }
        gate.close(0)
        assertEquals(1, asked)
        assertFalse(gate.admit(false, 100))
        assertEquals(1, asked)
        assertFalse(gate.admit(false, 500))
        assertEquals(2, asked)
        assertTrue(gate.admit(true, 600))
        assertTrue(gate.admit(false, 700))
        assertEquals(2, asked)
    }

    @Test
    fun keyframeGateThrottlesFailingKeyframes() {
        var asked = 0
        val gate = KeyframeGate { asked++; true }
        for (now in 0L..400L step 100) {
            gate.close(now)
            assertTrue(gate.admit(true, now + 50))
        }
        assertEquals(1, asked)
    }

    @Test
    fun keyframeGateNeverHoldsWhenNobodyCanBeAsked() {
        val gate = KeyframeGate { false }
        gate.close(0)
        assertTrue(gate.admit(false, 1))
    }

    @Test
    fun keyframeGateGivesUpRatherThanFreezing() {
        val gate = KeyframeGate { true }
        gate.close(0)
        gate.close(1_400)
        assertFalse(gate.admit(false, 1_499))
        assertTrue(gate.admit(false, 1_500))
    }

    private val hevcIdr19 = byteArrayOf(0, 0, 0, 1, 0x26, 0x01, 0x10)
    private val hevcIdr20 = byteArrayOf(0, 0, 1, 0x28, 0x01, 0x20)
    private val hevcCra21 = byteArrayOf(0, 0, 0, 1, 0x2A, 0x01, 0x30)
    private val hevcTrail1 = byteArrayOf(0, 0, 0, 1, 0x02, 0x01, 0x40)
    private val hevcCsd = byteArrayOf(
        0, 0, 0, 1, 0x40, 0x01, 0x01,
        0, 0, 0, 1, 0x42, 0x01, 0x02,
        0, 0, 0, 1, 0x44, 0x01, 0x03
    )
    private val h264Idr5 = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte())
    private val h264P1 = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte())

    @Test
    fun detectsKeyFramesForHevcAndH264() {
        assertTrue(isKeyFrameAnnexB(CodecIds.H265, hevcIdr19))
        assertTrue(isKeyFrameAnnexB(CodecIds.H265, hevcIdr20))
        assertTrue(isKeyFrameAnnexB(CodecIds.H265, hevcCra21))
        assertFalse(isKeyFrameAnnexB(CodecIds.H265, hevcTrail1))
        assertFalse(isKeyFrameAnnexB(CodecIds.H265, hevcCsd))

        assertTrue(isKeyFrameAnnexB(CodecIds.H264, h264Idr5))
        assertFalse(isKeyFrameAnnexB(CodecIds.H264, h264P1))
    }

    @Test
    fun convertsRtpTimestampsWithoutSignedWrapBug() {
        assertEquals(1_000_000L, rtpTicksToUs(24_000, 24_000))
        assertEquals(1_000_000L, rtpTicksToUs(90_000, 90_000))
        val high = 0xFFFF_FFF0.toInt()
        val expected24k = (high.toLong() and 0xFFFF_FFFFL) * 1_000_000L / 24_000L
        assertEquals(expected24k, rtpTicksToUs(high, 24_000))
        assertTrue(expected24k > 0L)
    }

    @Test
    fun pendingBufferKeepsLatestConfigAndKeyframeGop() {
        val buf = PendingVideoBuffer(maxFrames = 3, maxBytes = 64)
        // P-frame before any keyframe is dropped.
        buf.offer(CodecIds.H265, false, hevcTrail1, 10, 24_000)
        assertTrue(buf.drain().isEmpty())

        // Config + keyframe + trailing frames preserved in order.
        buf.offer(CodecIds.H265, true, hevcCsd, 20, 24_000)
        buf.offer(CodecIds.H265, false, hevcIdr19, 24_000, 24_000)
        buf.offer(CodecIds.H265, false, hevcTrail1, 24_800, 24_000)
        buf.offer(CodecIds.H265, false, hevcTrail1, 25_600, 24_000)
        // Exceeds maxFrames (3) -> dropped
        buf.offer(CodecIds.H265, false, hevcTrail1, 26_400, 24_000)

        val drained = buf.drain()
        assertEquals(4, drained.size)
        assertTrue(drained[0].isConfig)
        assertArrayEquals(hevcCsd, drained[0].data)
        assertArrayEquals(hevcIdr19, drained[1].data)
        assertEquals(24_000, drained[1].clockHz)
        assertEquals(25_600, drained[3].timestamp)

        // New keyframe replaces previous GOP, and clear wipes config too.
        buf.offer(CodecIds.H265, false, hevcIdr19, 30_000, 24_000)
        buf.offer(CodecIds.H265, false, hevcIdr20, 31_000, 24_000)
        val afterReset = buf.drain()
        assertEquals(2, afterReset.size)
        assertTrue(afterReset[0].isConfig)
        assertArrayEquals(hevcIdr20, afterReset[1].data)

        buf.clear()
        assertTrue(buf.drain().isEmpty())
    }

    @Test
    fun computesAspectFitTransformForRotationAndGuardsZeroSize() {
        // Portrait 720x1280 @ 0 deg inside 1920x1200 landscape view -> height-fit 675x1200
        val p0 = computeAspectFitTransform(1920, 1200, 720, 1280, 0)
        assertEquals(0, p0.rotationDeg)
        assertEquals(675f / 1920f, p0.scaleX, 0.001f)
        assertEquals(1f, p0.scaleY, 0.001f)

        // Landscape 1280x720 rotated 90 deg inside 1920x1200 -> upright portrait 675x1200
        val r90 = computeAspectFitTransform(1920, 1200, 1280, 720, 90)
        assertEquals(90, r90.rotationDeg)
        assertEquals(675f / 1200f, r90.scaleX, 0.001f)
        assertEquals(1200f / 1920f, r90.scaleY, 0.001f)

        // Landscape 1280x720 inside 1200x1920 portrait view -> width-fit 1200x675
        val lp = computeAspectFitTransform(1200, 1920, 1280, 720, 0)
        assertEquals(1f, lp.scaleX, 0.001f)
        assertEquals(675f / 1920f, lp.scaleY, 0.001f)

        // Zero-size guard returns identity scale
        val zero = computeAspectFitTransform(0, 1200, 1280, 720, -90)
        assertEquals(1f, zero.scaleX, 0.0001f)
        assertEquals(1f, zero.scaleY, 0.0001f)
        assertEquals(270, zero.rotationDeg)
    }

    @Test
    fun normalizesBootTimeAndFallbackVideoTimestamps() {
        val bootBaseUs = 747_188_990_000L
        val normalizer = VideoTimestampNormalizer { 10_000_000L }
        val r0 = normalizer.normalize(bootBaseUs)
        val r1 = normalizer.normalize(bootBaseUs + 33_333L)
        val r2 = normalizer.normalize(bootBaseUs + 66_666L)
        assertEquals(0L, r0)
        assertEquals(33_333L, r1)
        assertEquals(66_666L, r2)
        assertEquals(0, cameraTicks(r0))
        assertEquals(799, cameraTicks(r1))
        assertEquals(1_599, cameraTicks(r2))

        // Backward or equal PTS clamps strictly forward by 1 ms.
        assertEquals(67_666L, normalizer.normalize(bootBaseUs + 10_000L))
        assertEquals(68_666L, normalizer.normalize(bootBaseUs + 66_666L))

        // Zero PTS falls back to monotonic clock elapsed from first zero frame.
        var mono = 500_000L
        val zeroPts = VideoTimestampNormalizer { mono }
        assertEquals(0L, zeroPts.normalize(0L))
        mono += 33_333L
        assertEquals(33_333L, zeroPts.normalize(0L))
        mono += 0L
        assertEquals(34_333L, zeroPts.normalize(0L))
    }

    @Test
    fun computesScreenShareTicksAndAlignedCaptureSizes() {
        assertEquals(48_000, screenTicks(1_000_000L))
        assertEquals(24_000, cameraTicks(1_000_000L))
        assertEquals(1280 to 800, computeScreenCaptureSize(2304, 1440))
        assertEquals(800 to 1280, computeScreenCaptureSize(1440, 2304))
        assertEquals(960 to 544, computeScreenCaptureSize(960, 540))
        assertEquals(1280 to 720, computeScreenCaptureSize(0, 1440))
    }

    @Test
    fun timestampsContinueAcrossEncoderRestartsWithinACall() {
        var now = 5_000_000L
        val clock = { now }
        val timeline = VideoTimeline()
        val front = VideoTimestampNormalizer(timeline, clock)
        assertEquals(0L, front.normalize(700_000_000L))
        now += 2_000_000L
        assertEquals(2_000_000L, front.normalize(702_000_000L))

        // Flip: a new encoder with an unrelated PTS base, first frame 600 ms later.
        now += 600_000L
        val back = VideoTimestampNormalizer(timeline, clock)
        assertEquals(2_600_000L, back.normalize(9_000L))
        assertEquals(2_633_333L, back.normalize(42_333L))

        // A late frame from the old encoder can never move the stream backwards.
        assertEquals(2_634_333L, front.normalize(702_010_000L))

        // A new call gets a new timeline and starts again from zero.
        assertEquals(0L, VideoTimestampNormalizer(VideoTimeline(), clock).normalize(800_000L))
    }

    @Test
    fun screenShareStartedLaterCountsFromTheSameZeroAsTheCamera() {
        var now = 5_000_000L
        val clock = { now }
        val call = CallClock(clock).apply { start() }
        now += 400_000L
        val camera = VideoTimestampNormalizer(VideoTimeline(call), clock)
        assertEquals(400_000L, camera.normalize(700_000_000L))

        // Sharing starts 49 s into the call: the first screen frame is 49 s old, not 0.
        now = 5_000_000L + 49_000_000L
        val share = VideoTimeline(call)
        val screen = VideoTimestampNormalizer(share, clock)
        assertEquals(49 * 48_000, screenTicks(screen.normalize(9_000L)))
        assertEquals(49 * 24_000, cameraTicks(camera.normalize(748_600_000L)))

        // Stopping and sharing again carries on, and a second start() moves nothing.
        call.start()
        now += 10_000_000L
        assertEquals(59_000_000L, VideoTimestampNormalizer(share, clock).normalize(1_000L))
    }

    @Test
    fun splitsControllerBitrateBetweenCameraAndScreen() {
        assertEquals(1_949_000 to 0, splitVideoBitrate(1_949_000, cameraOn = true, screenOn = false))
        assertEquals(0 to 1_078_000, splitVideoBitrate(1_078_000, cameraOn = false, screenOn = true))
        assertEquals(269_500 to 808_500, splitVideoBitrate(1_078_000, cameraOn = true, screenOn = true))
        // Low rungs keep a usable camera, high rungs stay unspent.
        assertEquals(150_000 to 250_000, splitVideoBitrate(400_000, cameraOn = true, screenOn = true))
        assertEquals(100_000 to 100_000, splitVideoBitrate(200_000, cameraOn = true, screenOn = true))
        assertEquals(800_000 to 3_000_000, splitVideoBitrate(6_000_000, cameraOn = true, screenOn = true))
    }
}
