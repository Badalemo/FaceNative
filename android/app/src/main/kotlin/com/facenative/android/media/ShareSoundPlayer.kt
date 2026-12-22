package com.facenative.android.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Plays the sound of the other side's screen share: 48 kHz stereo, next to the 24 kHz voice.
 *
 * It opens with the first packet and closes when the share ends or goes quiet. A failure here
 * costs the share its sound, never the call.
 */
internal class ShareSoundPlayer(
    private val idleMs: Long = 3_000L,
    private val onError: (Exception) -> Unit = { Log.e("ShareSoundPlayer", "Share sound failed", it) },
    private val openOutput: () -> Output = ::TrackOutput
) {
    interface Output {
        fun write(pcm: ByteArray)
        fun release()
    }

    private class Playback(val queue: ArrayBlockingQueue<ByteArray>) {
        @Volatile var running = true
        var worker: Thread? = null
    }

    private var current: Playback? = null
    private var failed = false

    /** Never blocks: the caller is the network callback. The oldest sound goes when it is full. */
    @Synchronized
    fun play(pcm: ByteArray) {
        if (failed || pcm.isEmpty() || pcm.size % FRAME_BYTES != 0) return
        val playback = current ?: open()
        while (!playback.queue.offer(pcm)) playback.queue.poll()
    }

    @Synchronized
    fun stop() {
        failed = false
        current?.let {
            it.running = false
            it.worker?.interrupt()
        }
        current = null
    }

    private fun open(): Playback {
        val playback = Playback(ArrayBlockingQueue(QUEUE_PACKETS))
        current = playback
        playback.worker = thread(name = "FaceNative-ShareSound") { run(playback) }
        return playback
    }

    private fun run(playback: Playback) {
        var output: Output? = null
        try {
            output = openOutput()
            while (playback.running) {
                val pcm = playback.queue.poll(idleMs, TimeUnit.MILLISECONDS)
                if (pcm != null) output.write(pcm) else if (closeIfIdle(playback)) break
            }
        } catch (_: InterruptedException) {
            // stop()
        } catch (e: Exception) {
            if (playback.running) {
                synchronized(this) {
                    if (current === playback) {
                        current = null
                        failed = true
                    }
                }
                onError(e)
            }
        } finally {
            output?.release()
        }
    }

    @Synchronized
    private fun closeIfIdle(playback: Playback): Boolean {
        if (playback.queue.isNotEmpty()) return false
        if (current === playback) current = null
        return true
    }

    private class TrackOutput : Output {
        private val track = run {
            val mask = AudioFormat.CHANNEL_OUT_STEREO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minimum = AudioTrack.getMinBufferSize(RATE, mask, encoding)
            check(minimum > 0) { "48 kHz PCM unavailable" }
            AudioTrack.Builder()
                // Same usage as the voice, so it follows the call's route, volume and echo canceller.
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(RATE).setChannelMask(mask)
                        .setEncoding(encoding).build()
                )
                .setBufferSizeInBytes(maxOf(minimum, PACKET_BYTES * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }

        init {
            try {
                track.play()
            } catch (e: IllegalStateException) {
                track.release()
                throw e
            }
        }

        override fun write(pcm: ByteArray) {
            var offset = 0
            while (offset < pcm.size) {
                // Not the blocking write: stop() must be able to interrupt a stalled speaker.
                val n = track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                check(n >= 0) { "Speaker write failed: $n" }
                if (n == 0) Thread.sleep(5)
                offset += n
            }
        }

        override fun release() {
            runCatching { track.pause() }
            track.release()
        }
    }

    companion object {
        private const val RATE = 48_000
        private const val FRAME_BYTES = 4
        /** 20 ms, one packet. */
        private const val PACKET_BYTES = RATE / 50 * FRAME_BYTES
        internal const val QUEUE_PACKETS = 10
    }
}
