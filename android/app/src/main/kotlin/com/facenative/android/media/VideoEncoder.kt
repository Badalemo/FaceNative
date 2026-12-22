package com.facenative.android.media

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.SurfaceRequest
import android.util.Size
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import kotlin.concurrent.thread
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.facenative.android.core.CodecIds
import com.facenative.android.core.NativeBridge

internal fun cameraTicks(presentationUs: Long): Int = (presentationUs * 24L / 1000L).toInt()

/**
 * Zero point of every outgoing stream of one call. The peer lines up camera, screen and sound by
 * timestamp: a screen share counting from its own start looks as old as the call is long.
 */
internal class CallClock(private val nowUs: () -> Long = { System.nanoTime() / 1_000L }) {
    private var epochUs: Long? = null

    /** Sets the zero point. Later calls change nothing. */
    fun start() {
        elapsedUs(nowUs())
    }

    @Synchronized
    fun elapsedUs(nowUs: Long): Long = nowUs - (epochUs ?: nowUs.also { epochUs = it })
}

/**
 * Outgoing media clock for one RTP stream. It outlives individual encoders: the peer derives
 * network delay from RTP timestamps, so restarting at zero on the same SSRC after a camera
 * flip looks like a large, permanent delay jump.
 */
internal class VideoTimeline(private val clock: CallClock = CallClock()) {
    private var lastRelUs = -1L

    /** Elapsed time since the call's media started. */
    fun elapsedUs(nowUs: Long): Long = clock.elapsedUs(nowUs)

    /** Returns [relUs], moved forward if it would not advance the stream. */
    @Synchronized
    fun advance(relUs: Long): Long {
        lastRelUs = if (lastRelUs >= 0L && relUs <= lastRelUs) lastRelUs + 1_000L
            else relUs.coerceAtLeast(0L)
        return lastRelUs
    }
}

/** Maps one encoder's presentation times onto a [VideoTimeline]. */
internal class VideoTimestampNormalizer(
    private val timeline: VideoTimeline = VideoTimeline(),
    private val clockUs: () -> Long = { System.nanoTime() / 1_000L }
) {
    private var ptsOffsetUs: Long? = null

    fun normalize(presentationTimeUs: Long): Long {
        val elapsedUs = timeline.elapsedUs(clockUs())
        val relUs = if (presentationTimeUs > 0L) {
            val offset = ptsOffsetUs ?: (elapsedUs - presentationTimeUs).also { ptsOffsetUs = it }
            presentationTimeUs + offset
        } else {
            elapsedUs
        }
        return timeline.advance(relUs)
    }
}

/**
 * Hardware MediaCodec video encoder (HEVC/H.265 primary, AVC/H.264 fallback) fed directly
 * from a CameraX Surface so captured frames stay on the GPU until encoded into Annex-B NALUs.
 */
class VideoEncoder(
    private val context: Context,
    private val onCameraMetadata: ((sensorOrientation: Int, isFront: Boolean, width: Int, height: Int) -> Unit)? = null
) {

    private val main = ContextCompat.getMainExecutor(context)
    private var cameraProvider: ProcessCameraProvider? = null
    private var useFrontCamera = true
    @Volatile private var sensorOrientation = 270
    @Volatile private var encodedWidth = 1280
    @Volatile private var encodedHeight = 720
    private var currentBitrate = DEFAULT_VIDEO_BITRATE_BPS
    @Volatile private var timeline = VideoTimeline()
    private var lastLifecycleOwner: LifecycleOwner? = null
    private var preview: Preview? = null
    private var local: VideoDecoder? = null
    @Volatile private var codec: MediaCodec? = null

    fun start(owner: LifecycleOwner, localPreview: VideoDecoder?) {
        stop()
        lastLifecycleOwner = owner
        local = localPreview
        val resolution = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy(Size(1280, 720),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build()
        val stream = Preview.Builder().setResolutionSelector(resolution).build()
        preview = stream
        stream.setSurfaceProvider(main) { request ->
            if (preview !== stream) request.willNotProvideSurface()
            else supplyEncoder(request, localPreview)
        }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (preview !== stream) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider
                val selector = if (useFrontCamera) CameraSelector.DEFAULT_FRONT_CAMERA
                    else CameraSelector.DEFAULT_BACK_CAMERA
                val camera = provider.bindToLifecycle(owner, selector, stream)
                val sensor = camera.cameraInfo.sensorRotationDegrees
                sensorOrientation = sensor
                onCameraMetadata?.invoke(sensor, useFrontCamera, encodedWidth, encodedHeight)
            } catch (e: Exception) {
                Log.e(TAG, "CameraX bind failed", e)
            }
        }, main)
    }

    fun flipCamera() {
        useFrontCamera = !useFrontCamera
        lastLifecycleOwner?.let { start(it, local) }
    }

    private fun supplyEncoder(request: SurfaceRequest, localPreview: VideoDecoder?) {
        val size = request.resolution
        encodedWidth = size.width
        encodedHeight = size.height
        onCameraMetadata?.invoke(sensorOrientation, useFrontCamera, size.width, size.height)
        val (enc, id) = createBestEncoder(size.width, size.height, currentBitrate) ?: run {
            request.willNotProvideSurface()
            Log.e(TAG, "No video encoder for $size")
            return
        }
        var input: Surface? = null
        try {
            val surface = enc.createInputSurface()
            input = surface
            enc.start()
            codec = enc
            request.provideSurface(surface, main) {
                if (codec === enc) codec = null
                surface.release()
                runCatching { enc.release() }
            }
        } catch (e: Exception) {
            if (codec === enc) codec = null
            request.willNotProvideSurface()
            input?.release()
            runCatching { enc.release() }
            Log.e(TAG, "Encoder input failed", e)
            return
        }
        thread(name = "FaceNative-VideoEnc") {
            drainLoop(enc, id, size, localPreview)
        }
    }

    fun requestKeyFrame() {
        val enc = codec ?: return
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        try {
            enc.setParameters(params)
        } catch (e: Exception) {
            Log.w(TAG, "requestKeyFrame failed: ${e.message}")
        }
    }

    fun updateBitrate(bitrateBps: Int) {
        val clamped = bitrateBps.coerceIn(150_000, 4_000_000)
        currentBitrate = clamped
        val enc = codec ?: return
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped)
        }
        try {
            enc.setParameters(params)
        } catch (e: Exception) {
            Log.w(TAG, "updateBitrate failed: ${e.message}")
        }
    }

    private fun createBestEncoder(w: Int, h: Int, bitrate: Int): Pair<MediaCodec, Int>? {
        val candidates = listOf(
            MediaFormat.MIMETYPE_VIDEO_HEVC to CodecIds.H265,
        ) + if (local == null) listOf(MediaFormat.MIMETYPE_VIDEO_AVC to CodecIds.H264)
            else emptyList()
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        for ((mime, codecId) in candidates) {
            val baseFormat = MediaFormat.createVideoFormat(mime, w, h).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
            val name = list.findEncoderForFormat(baseFormat) ?: continue
            val strictFormat = MediaFormat.createVideoFormat(mime, w, h).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                }
            }
            for ((label, format) in listOf("strict" to strictFormat, "base" to baseFormat)) {
                var candidate: MediaCodec? = null
                try {
                    val enc = MediaCodec.createByCodecName(name)
                    candidate = enc
                    enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    Log.i(TAG, "Configured encoder $name ($label $mime ${w}x${h} @ ${bitrate / 1000} kbps)")
                    return enc to codecId
                } catch (e: Exception) {
                    runCatching { candidate?.release() }
                    Log.w(TAG, "Encoder $name ($label) failed for $mime: ${e.message}")
                }
            }
        }
        return null
    }

    private fun drainLoop(enc: MediaCodec, id: Int, size: Size, localPreview: VideoDecoder?) {
        val info = MediaCodec.BufferInfo()
        val normalizer = VideoTimestampNormalizer(timeline = timeline)
        var loggedConfig = false
        var loggedMedia = 0
        try {
            while (codec === enc) {
                val index = enc.dequeueOutputBuffer(info, 10_000L)
                if (index < 0) continue
                try {
                    val out = enc.getOutputBuffer(index) ?: continue
                    if (info.size <= 0 || codec !== enc) continue
                    out.position(info.offset)
                    val payload = ByteArray(info.size)
                    out.get(payload)
                    val config = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val relUs = if (config) 0L else normalizer.normalize(info.presentationTimeUs)
                    val ts = (relUs * 90L / 1000L).toInt()
                    if (codec !== enc) return
                    localPreview?.onFrame(id, config, payload, ts)
                    // Native FaceTime camera group 1 uses a 24 kHz clock. Local
                    // preview and loopback retain the decoder's 90 kHz convention.
                    val ticks = if (config) 0 else if (localPreview != null) cameraTicks(relUs) else ts
                    if (config && !loggedConfig) {
                        loggedConfig = true
                        Log.i(TAG, "Encoded config: size=${payload.size} rawPtsUs=${info.presentationTimeUs} relUs=$relUs ticks=$ticks flags=${info.flags}")
                    } else if (!config && loggedMedia < 2) {
                        Log.i(TAG, "Encoded frame #$loggedMedia: size=${payload.size} rawPtsUs=${info.presentationTimeUs} relUs=$relUs ticks=$ticks flags=${info.flags}")
                        loggedMedia++
                    }
                    NativeBridge.nativeSendVideoFrame(id, config, payload, ticks, size.width, size.height)
                } finally {
                    enc.releaseOutputBuffer(index, false)
                }
            }
        } catch (e: Exception) {
            if (codec === enc) Log.e(TAG, "Encoder drain failed", e)
        }
    }

    /** Call only between calls. A drain thread still finishing keeps the old timeline. */
    internal fun resetTimeline(clock: CallClock) {
        timeline = VideoTimeline(clock)
    }

    fun stop() {
        codec = null
        val old = preview
        preview = null
        if (old != null) cameraProvider?.unbind(old)
        lastLifecycleOwner = null
        local = null
    }

    companion object {
        private const val TAG = "VideoEncoder"
    }
}
