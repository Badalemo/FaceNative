package com.facenative.android.media

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import com.facenative.android.core.NativeBridge
import kotlin.concurrent.thread

/**
 * RTP time of captured sound. It counts samples, so that it stays even while reads arrive in
 * bursts, and jumps forward to the call clock only after a real pause.
 */
internal class SoundTimeline {
    private var next = -1L

    /** [endUs] is the call time at which the last sample of this packet was read. */
    fun stamp(endUs: Long): Int {
        val began = (endUs * RATE / 1_000_000L - PACKET_SAMPLES).coerceAtLeast(0L)
        if (next < 0L || began - next > MAX_LAG) next = began
        return next.toInt().also { next += PACKET_SAMPLES }
    }

    companion object {
        const val RATE = 48_000
        const val PACKET_SAMPLES = 960
        const val PACKET_BYTES = PACKET_SAMPLES * 2
        private const val MAX_LAG = RATE / 5
    }
}

/**
 * Captures what other apps play while the screen is shared and sends it as the share's own
 * stream, next to the microphone. Apps may refuse capture, and protected media is silent.
 * A failure here costs the share its sound, never the share or the call.
 */
internal class ScreenSoundCapture(private val clock: CallClock) {
    @Volatile private var running = false
    private var record: AudioRecord? = null

    @SuppressLint("MissingPermission")
    fun start(projection: MediaProjection) {
        try {
            val format = AudioFormat.Builder()
                .setSampleRate(SoundTimeline.RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build()
            // The only usages Android lets an app capture. The call's own voice is not one of
            // them, so the other side never hears itself back.
            val source = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val minimum = AudioRecord.getMinBufferSize(
                SoundTimeline.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val opened = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(source)
                .setBufferSizeInBytes(maxOf(minimum, SoundTimeline.PACKET_BYTES * 4))
                .build()
            record = opened
            opened.startRecording()
            check(opened.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "not recording" }
            running = true
            thread(name = "FaceNative-ShareCapture") { run(opened) }
            Log.i(TAG, "Share sound capture started")
        } catch (e: Exception) {
            Log.e(TAG, "Share sound capture unavailable", e)
            record?.release()
            record = null
        }
    }

    private fun run(source: AudioRecord) {
        val timeline = SoundTimeline()
        val packet = ByteArray(SoundTimeline.PACKET_BYTES)
        try {
            while (running) {
                var offset = 0
                while (offset < packet.size && running) {
                    val n = source.read(packet, offset, packet.size - offset)
                    if (!running) return
                    check(n > 0) { "read returned $n" }
                    offset += n
                }
                if (!running) return
                val stamp = timeline.stamp(clock.elapsedUs(System.nanoTime() / 1_000L))
                NativeBridge.nativeSendScreenAudioPcm(packet, stamp)
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "Share sound capture failed", e)
        } finally {
            // Released here, never under a read still in progress.
            source.release()
        }
    }

    fun stop() {
        if (!running) return
        running = false
        runCatching { record?.stop() }
        record = null
        Log.i(TAG, "Share sound capture stopped")
    }

    private companion object {
        const val TAG = "ScreenSoundCapture"
    }
}
