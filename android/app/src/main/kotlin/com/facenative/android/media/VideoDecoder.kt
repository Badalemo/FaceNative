package com.facenative.android.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.facenative.android.core.CodecIds
import java.nio.ByteBuffer

internal data class VideoFrameItem(
    val codecId: Int,
    val isConfig: Boolean,
    val data: ByteArray,
    val timestamp: Int,
    val clockHz: Int
)

internal fun rtpTicksToUs(timestamp: Int, clockHz: Int): Long =
    (timestamp.toLong() and 0xFFFF_FFFFL) * 1_000_000L / clockHz.toLong()

internal fun isKeyFrameAnnexB(codecId: Int, data: ByteArray): Boolean {
    var i = 0
    val n = data.size
    while (i + 3 < n) {
        val headerStart = when {
            data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte() -> i + 3
            i + 4 < n && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> i + 4
            else -> {
                i++
                continue
            }
        }
        val first = data[headerStart].toInt() and 0xFF
        val isKey = if (codecId == CodecIds.H264) {
            (first and 0x1F) == 5
        } else {
            ((first shr 1) and 0x3F) in 16..21
        }
        if (isKey) return true
        i = headerStart + 1
    }
    return false
}

/**
 * Keeps frames from a decoder that has lost its reference pictures, because it was rebuilt or
 * missed a frame. [requestKeyframe] returns false when nobody can be asked, and then nothing is
 * held. Gives up after [HOLD_MS] so a peer that never sends a keyframe cannot freeze us.
 */
internal class KeyframeGate(private val requestKeyframe: () -> Boolean) {
    private var closedAt: Long? = null
    private var askedAt: Long? = null

    fun close(nowMs: Long) {
        if (closedAt == null && ask(nowMs)) closedAt = nowMs
    }

    // Throttled across holds, so keyframes that never fit cannot each trigger another request.
    private fun ask(nowMs: Long): Boolean {
        val last = askedAt
        if (last != null && nowMs - last < RETRY_MS) return true
        return requestKeyframe().also { if (it) askedAt = nowMs }
    }

    fun admit(isKeyFrame: Boolean, nowMs: Long): Boolean {
        val since = closedAt ?: return true
        if (isKeyFrame || nowMs - since >= HOLD_MS) {
            closedAt = null
            return true
        }
        ask(nowMs)
        return false
    }

    private companion object {
        const val HOLD_MS = 1_500L
        const val RETRY_MS = 500L
    }
}

internal class PendingVideoBuffer(
    private val maxFrames: Int = 30,
    private val maxBytes: Int = 2 * 1024 * 1024
) {
    private var config: VideoFrameItem? = null
    private val frames = ArrayDeque<VideoFrameItem>()
    private var bufferedBytes = 0

    fun offer(codecId: Int, isConfig: Boolean, data: ByteArray, timestamp: Int, clockHz: Int) {
        if (data.isEmpty()) return
        if (isConfig) {
            if (config != null && config?.codecId != codecId) {
                frames.clear()
                bufferedBytes = 0
            }
            config = VideoFrameItem(codecId, true, data.copyOf(), timestamp, clockHz)
            return
        }
        if (frames.isNotEmpty() && frames.first().codecId != codecId) {
            frames.clear()
            bufferedBytes = 0
        }
        if (isKeyFrameAnnexB(codecId, data)) {
            frames.clear()
            bufferedBytes = 0
            if (data.size <= maxBytes) {
                frames.addLast(VideoFrameItem(codecId, false, data.copyOf(), timestamp, clockHz))
                bufferedBytes = data.size
            }
        } else if (frames.isNotEmpty() && frames.size < maxFrames && bufferedBytes + data.size <= maxBytes) {
            frames.addLast(VideoFrameItem(codecId, false, data.copyOf(), timestamp, clockHz))
            bufferedBytes += data.size
        }
    }

    fun drain(): List<VideoFrameItem> {
        val out = ArrayList<VideoFrameItem>(frames.size + if (config != null) 1 else 0)
        config?.let { out.add(it) }
        out.addAll(frames)
        frames.clear()
        bufferedBytes = 0
        return out
    }

    fun clear() {
        config = null
        frames.clear()
        bufferedBytes = 0
    }
}

internal data class VideoTransform(
    val scaleX: Float,
    val scaleY: Float,
    val rotationDeg: Int
)

internal fun computeAspectFitTransform(
    viewW: Int,
    viewH: Int,
    videoW: Int,
    videoH: Int,
    rotationDeg: Int,
    centerCrop: Boolean = false
): VideoTransform {
    val normRot = ((rotationDeg % 360) + 360) % 360
    if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) {
        return VideoTransform(1f, 1f, normRot)
    }
    val swapped = normRot == 90 || normRot == 270
    val effW = (if (swapped) videoH else videoW).toFloat()
    val effH = (if (swapped) videoW else videoH).toFloat()
    val scale = if (centerCrop) {
        maxOf(viewW.toFloat() / effW, viewH.toFloat() / effH)
    } else {
        minOf(viewW.toFloat() / effW, viewH.toFloat() / effH)
    }
    val targetW = effW * scale
    val targetH = effH * scale
    val scaleX = if (swapped) targetW / viewH.toFloat() else targetW / viewW.toFloat()
    val scaleY = if (swapped) targetH / viewW.toFloat() else targetH / viewH.toFloat()
    return VideoTransform(scaleX, scaleY, normRot)
}

/**
 * Hardware MediaCodec video decoder for raw Annex-B HEVC (H.265) / AVC (H.264) streams
 * delivered directly from rustpush AVSession (zero WebView).
 */
class VideoDecoder(
    private val requestKeyframe: () -> Boolean = { false },
    private val onVideoSizeChanged: ((Int, Int) -> Unit)? = null
) {
    @Volatile private var worker: Worker? = null

    fun start(outputSurface: Surface?) {
        val current = worker ?: Worker(requestKeyframe, onVideoSizeChanged).also { worker = it }
        current.updateSurface(outputSurface)
    }

    fun updateSurface(outputSurface: Surface?) {
        worker?.updateSurface(outputSurface)
    }

    fun onFrame(codecId: Int, isConfig: Boolean, data: ByteArray, timestamp: Int, clockHz: Int = 90_000) {
        worker?.onFrame(codecId, isConfig, data, timestamp, clockHz)
    }

    fun stop() {
        val previous = worker
        worker = null
        previous?.stop()
    }

    private class Worker(
        requestKeyframe: () -> Boolean,
        private val sizeListener: ((Int, Int) -> Unit)?
    ) {
        private val thread = HandlerThread("FaceNative-VideoDec").also { it.start() }
        private val handler = Handler(thread.looper)
        private val pendingFrames = PendingVideoBuffer()
        private val gate = KeyframeGate(requestKeyframe)
        private var droppedInputs = 0
        private var codec: MediaCodec? = null
        private var surface: Surface? = null
        private var activeMime: String? = null
        private var activeCodecId: Int? = null
        private var pendingCsd: ByteArray? = null
        private var configured = false

        fun updateSurface(outputSurface: Surface?) {
            handler.post {
                if (surface === outputSurface && configured) return@post
                releaseCodec()
                surface = outputSurface
                val csd = pendingCsd
                val mime = activeMime
                if (csd != null && mime != null) configureCodec(mime, csd)
            }
        }

        fun onFrame(codecId: Int, isConfig: Boolean, data: ByteArray, timestamp: Int, clockHz: Int) {
            val h = handler
            val mime = if (codecId == CodecIds.H264) {
                MediaFormat.MIMETYPE_VIDEO_AVC
            } else {
                MediaFormat.MIMETYPE_VIDEO_HEVC
            }
            val copy = data
            h.post {
                if (isConfig) {
                    if (!configured || activeMime != mime || pendingCsd?.contentEquals(copy) != true) {
                        pendingCsd = copy
                        activeMime = mime
                        activeCodecId = codecId
                        configureCodec(mime, copy)
                    }
                    return@post
                }
                if (!configured || activeMime != mime) {
                    pendingFrames.offer(codecId, false, copy, timestamp, clockHz)
                    return@post
                }
                feedFrame(codecId, copy, timestamp, clockHz)
            }
        }

        private fun feedFrame(codecId: Int, data: ByteArray, timestamp: Int, clockHz: Int) {
            val now = SystemClock.elapsedRealtime()
            if (!gate.admit(isKeyFrameAnnexB(codecId, data), now)) return
            if (!feedBuffer(data, timestamp, clockHz, 0)) {
                droppedInputs++
                Log.w(TAG, "Decoder dropped frame #$droppedInputs (${data.size} bytes)")
                gate.close(now)
            }
            drainOutput()
        }

        private fun configureCodec(mime: String, csd: ByteArray) {
            val outSurface = surface?.takeIf { it.isValid } ?: return
            releaseCodec()
            try {
                val format = MediaFormat.createVideoFormat(mime, 1280, 720).apply {
                    setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                }
                val dec = MediaCodec.createDecoderByType(mime)
                codec = dec
                dec.configure(format, outSurface, null, 0)
                dec.start()
                activeMime = mime
                configured = true
                Log.i(TAG, "Started hardware decoder for $mime (csd=${csd.size} bytes)")
                val replay = pendingFrames.drain().filter { !it.isConfig && it.codecId == activeCodecId }
                // A new decoder knows no earlier picture. The stash always begins with a keyframe.
                if (replay.isEmpty()) gate.close(SystemClock.elapsedRealtime())
                for (frame in replay) feedFrame(frame.codecId, frame.data, frame.timestamp, frame.clockHz)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to configure decoder for $mime: ${e.message}")
                releaseCodec()
            }
        }

        private fun feedBuffer(data: ByteArray, timestamp: Int, clockHz: Int, flags: Int): Boolean {
            val dec = codec ?: return false
            try {
                var inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                var tries = 1
                while (inIdx < 0 && tries++ < INPUT_TRIES) {
                    // Finished pictures can hold up the input side.
                    drainOutput()
                    inIdx = dec.dequeueInputBuffer(TIMEOUT_US)
                }
                if (inIdx < 0) return false
                val buf = dec.getInputBuffer(inIdx) ?: return false
                buf.clear()
                val fits = data.size <= buf.remaining()
                if (fits) buf.put(data)
                val ptsUs = rtpTicksToUs(timestamp, clockHz)
                dec.queueInputBuffer(inIdx, 0, if (fits) data.size else 0, ptsUs, flags)
                return fits
            } catch (e: Exception) {
                Log.w(TAG, "Decoder input error: ${e.message}")
                return false
            }
        }

        private fun drainOutput() {
            val dec = codec ?: return
            val info = MediaCodec.BufferInfo()
            try {
                while (true) {
                    val outIdx = dec.dequeueOutputBuffer(info, 0)
                    when {
                        outIdx >= 0 -> dec.releaseOutputBuffer(outIdx, true)
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = dec.outputFormat
                            Log.i(TAG, "Decoder format changed: $fmt")
                            val w = if (fmt.containsKey("crop-left") && fmt.containsKey("crop-right")) {
                                fmt.getInteger("crop-right") - fmt.getInteger("crop-left") + 1
                            } else if (fmt.containsKey(MediaFormat.KEY_WIDTH)) {
                                fmt.getInteger(MediaFormat.KEY_WIDTH)
                            } else 0
                            val h = if (fmt.containsKey("crop-top") && fmt.containsKey("crop-bottom")) {
                                fmt.getInteger("crop-bottom") - fmt.getInteger("crop-top") + 1
                            } else if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) {
                                fmt.getInteger(MediaFormat.KEY_HEIGHT)
                            } else 0
                            if (w > 0 && h > 0) sizeListener?.invoke(w, h)
                        }
                        else -> break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Decoder drain error: ${e.message}")
            }
        }

        private fun releaseCodec() {
            configured = false
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            codec = null
        }

        fun stop() {
            handler.post {
                pendingFrames.clear()
                pendingCsd = null
                activeMime = null
                activeCodecId = null
                releaseCodec()
                thread.quit()
            }
        }
    }

    companion object {
        private const val TAG = "VideoDecoder"
        private const val TIMEOUT_US = 5_000L
        private const val INPUT_TRIES = 10
    }
}
