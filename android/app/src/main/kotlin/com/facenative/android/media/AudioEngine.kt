package com.facenative.android.media

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Log
import com.facenative.android.core.NativeBridge
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Android owns the PCM devices. The native call owns both codec directions. */
class AudioEngine {
    private val muted = AtomicBoolean(false)
    @Volatile private var session: Session? = null

    fun setMuted(isMuted: Boolean) = muted.set(isMuted)

    fun levels(): Pair<Int, Int> = session?.let { it.inputPeak to it.outputPeak } ?: (0 to 0)

    fun start(loopback: Boolean, onFailure: () -> Unit): Boolean {
        if (session != null) return true
        val current = Session(loopback, onFailure)
        session = current
        return try {
            current.open()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Cannot open call audio", e)
            stop()
            onFailure()
            false
        }
    }

    fun play(data: ByteArray) {
        if (data.isEmpty() || data.size % VoicePcm.FRAME_BYTES != 0) return
        val queue = session?.playback ?: return
        // Never block the network callback behind speaker or Bluetooth latency.
        if (!queue.offer(data)) {
            queue.poll()
            queue.offer(data)
        }
    }

    fun stop() {
        val previous = session ?: return
        session = null
        previous.close()
    }

    private inner class Session(val loopback: Boolean, val onFailure: () -> Unit) {
        @Volatile var inputPeak = 0
        @Volatile var outputPeak = 0
        val playback = ArrayBlockingQueue<ByteArray>(8)
        private val running = AtomicBoolean(true)
        private var mic: AudioRecord? = null
        private var speaker: AudioTrack? = null
        private var echo: AcousticEchoCanceler? = null
        private var noise: NoiseSuppressor? = null
        private var captureThread: Thread? = null
        private var playbackThread: Thread? = null

        @SuppressLint("MissingPermission")
        fun open() {
            val format = AudioFormat.ENCODING_PCM_16BIT
            val input = AudioFormat.CHANNEL_IN_MONO
            val output = AudioFormat.CHANNEL_OUT_MONO
            val rate = VoicePcm.RATE
            val inSize = AudioRecord.getMinBufferSize(rate, input, format)
            val outSize = AudioTrack.getMinBufferSize(rate, output, format)
            check(inSize > 0 && outSize > 0) { "24 kHz PCM unavailable" }
            val record = AudioRecord(
                if (loopback) MediaRecorder.AudioSource.MIC else MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                rate, input, format,
                maxOf(inSize, VoicePcm.FRAME_BYTES * 4)
            )
            mic = record
            check(record.state == AudioRecord.STATE_INITIALIZED)
            echo = runCatching {
                AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
            if (!loopback) noise = runCatching {
                NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
            }.getOrNull()

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                )
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(rate).setChannelMask(output)
                        .setEncoding(format).build()
                )
                .setBufferSizeInBytes(maxOf(outSize, VoicePcm.FRAME_BYTES * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            speaker = track
            if (loopback) track.setVolume(0.35f)
            track.play()
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            playbackThread = worker("Playback") {
                // Delay only the local echo so it is distinguishable from direct speech.
                val delay = ArrayDeque<ByteArray>()
                while (running.get()) {
                    var pcm = playback.take()
                    if (loopback) {
                        if (muted.get()) {
                            delay.clear()
                            outputPeak = 0
                            continue
                        }
                        delay.addLast(pcm)
                        if (delay.size <= 20) continue
                        pcm = delay.removeFirst()
                    }
                    var offset = 0
                    while (offset < pcm.size && running.get()) {
                        val n = track.write(pcm, offset, pcm.size - offset)
                        if (n == 0) break
                        check(n > 0) { "Speaker write failed: $n" }
                        offset += n
                    }
                    if (loopback) outputPeak = VoicePcm.peakPercent(pcm)
                }
            }
            captureThread = worker("Capture") {
                val frame = ByteArray(VoicePcm.FRAME_BYTES)
                while (running.get()) {
                    VoicePcm.readFrame(frame, muted::get) { offset, remaining ->
                        record.read(frame, offset, remaining)
                    }
                    if (loopback) inputPeak = VoicePcm.peakPercent(frame)
                    if (running.get()) NativeBridge.nativeSendAudioPcm(frame)
                }
            }
        }

        private fun worker(name: String, run: () -> Unit) = thread(name = "FaceNative-$name") {
            try {
                run()
            } catch (e: Exception) {
                if (running.compareAndSet(true, false)) {
                    Log.e(TAG, "$name failed", e)
                    onFailure()
                }
            }
        }

        fun close() {
            running.set(false)
            playbackThread?.interrupt()
            runCatching { mic?.stop() }
            runCatching { speaker?.pause() }
            captureThread?.join(300)
            playbackThread?.join(300)
            echo?.release()
            noise?.release()
            mic?.release()
            speaker?.release()
        }
    }

    companion object {
        private const val TAG = "AudioEngine"
    }
}
