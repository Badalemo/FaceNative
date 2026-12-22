package com.facenative.android.media

import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import com.facenative.android.core.CodecIds
import com.facenative.android.core.NativeBridge
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt

internal fun screenTicks(presentationUs: Long): Int = (presentationUs * 48L / 1000L).toInt()

internal fun computeScreenCaptureSize(
    displayW: Int,
    displayH: Int,
    maxLongSide: Int = 1280
): Pair<Int, Int> {
    if (displayW <= 0 || displayH <= 0) return 1280 to 720
    val longSide = max(displayW, displayH)
    val scale = if (longSide > maxLongSide) maxLongSide.toFloat() / longSide.toFloat() else 1f
    val rawW = (displayW * scale).roundToInt()
    val rawH = (displayH * scale).roundToInt()
    val w = (((rawW + 8) / 16) * 16).coerceAtLeast(320)
    val h = (((rawH + 8) / 16) * 16).coerceAtLeast(320)
    return w to h
}

/**
 * Splits the controller's total video budget between the camera and screen streams, so that
 * together they stay within what the peer says the link can carry. The screen gets three
 * quarters, the camera keeps at least 150 kbps (or half, when the total is below that).
 * Neither takes what the other leaves: a camera at full rate delays the screen's packets.
 */
internal fun splitVideoBitrate(totalBps: Int, cameraOn: Boolean, screenOn: Boolean): Pair<Int, Int> {
    if (!screenOn) return totalBps to 0
    if (!cameraOn) return 0 to totalBps
    val camera = max(totalBps / 4, minOf(150_000, totalBps / 2))
    return minOf(camera, 800_000) to minOf(totalBps - camera, 3_000_000)
}

/**
 * Captures the Android screen via MediaProjection + VirtualDisplay into a hardware HEVC
 * MediaCodec encoder and emits 48 kHz FaceTime screen-share (`scre`, group 3) NALUs.
 */
class ScreenShareEncoder(private val context: Context) {

    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var inputSurface: Surface? = null
    @Volatile private var codec: MediaCodec? = null
    private val stopping = AtomicBoolean(false)
    @Volatile private var timeline = VideoTimeline()
    @Volatile private var callClock = CallClock()
    private var sound: ScreenSoundCapture? = null

    fun start(
        resultCode: Int,
        data: Intent,
        displayW: Int,
        displayH: Int,
        densityDpi: Int,
        bitrateBps: Int,
        onStopped: () -> Unit
    ): Boolean {
        stop()
        stopping.set(false)
        val mgr = context.getSystemService(MediaProjectionManager::class.java) ?: run {
            Log.e(TAG, "MediaProjectionManager unavailable")
            return false
        }
        val mp = try {
            mgr.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed: ${e.message}")
            return false
        } ?: return false

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (stopping.compareAndSet(false, true)) {
                    Log.i(TAG, "MediaProjection stopped by system")
                    releaseResources()
                    onStopped()
                }
            }
        }
        // Android 14+ requires registering the callback BEFORE createVirtualDisplay.
        mp.registerCallback(callback, Handler(Looper.getMainLooper()))
        projection = mp
        projectionCallback = callback

        val (encW, encH) = computeScreenCaptureSize(displayW, displayH)
        val enc = createHevcEncoder(encW, encH, bitrateBps) ?: run {
            Log.e(TAG, "No HEVC encoder available for screen share ${encW}x${encH}")
            stop()
            return false
        }
        val surface = try {
            val s = enc.createInputSurface()
            enc.start()
            s
        } catch (e: Exception) {
            Log.e(TAG, "Screen encoder start failed: ${e.message}")
            runCatching { enc.release() }
            stop()
            return false
        }
        codec = enc
        inputSurface = surface

        val vd = try {
            mp.createVirtualDisplay(
                "FaceNative-ScreenShare",
                encW,
                encH,
                densityDpi.coerceAtLeast(120),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                null
            )
        } catch (e: Exception) {
            Log.e(TAG, "createVirtualDisplay failed: ${e.message}")
            stop()
            return false
        }
        if (vd == null) {
            Log.e(TAG, "createVirtualDisplay returned null")
            stop()
            return false
        }
        virtualDisplay = vd
        Log.i(TAG, "Started screen share capture ${encW}x${encH} @ ${bitrateBps / 1000} kbps, max $MAX_FPS fps")

        sound = ScreenSoundCapture(callClock).also { it.start(mp) }

        thread(name = "FaceNative-ScreenEnc") {
            drainLoop(enc, encW, encH, onStopped)
        }
        return true
    }

    fun requestKeyFrame() {
        val enc = codec ?: return
        val params = Bundle().apply {
            putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
        }
        runCatching { enc.setParameters(params) }
            .onFailure { Log.w(TAG, "requestKeyFrame failed: ${it.message}") }
    }

    fun updateBitrate(bitrateBps: Int) {
        val enc = codec ?: return
        val params = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrateBps) }
        runCatching { enc.setParameters(params) }
            .onFailure { Log.w(TAG, "updateBitrate failed: ${it.message}") }
    }

    /** Call only between calls. A drain thread still finishing keeps the old timeline. */
    internal fun resetTimeline(clock: CallClock) {
        timeline = VideoTimeline(clock)
        callClock = clock
    }

    private fun createHevcEncoder(w: Int, h: Int, bitrate: Int): MediaCodec? {
        val mime = MediaFormat.MIMETYPE_VIDEO_HEVC
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val baseFormat = MediaFormat.createVideoFormat(mime, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, MAX_FPS)
            // The display refreshes at up to 120 Hz. Drop the excess before encoding, and
            // repeat the last frame so a static screen still refines and stays live.
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, MAX_FPS.toFloat())
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_SECONDS)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }
        val name = list.findEncoderForFormat(baseFormat) ?: return null
        val strictFormat = MediaFormat.createVideoFormat(mime, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, MAX_FPS)
            // The display refreshes at up to 120 Hz. Drop the excess before encoding, and
            // repeat the last frame so a static screen still refines and stays live.
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, MAX_FPS.toFloat())
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_SECONDS)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
        }
        for ((label, format) in listOf("strict" to strictFormat, "base" to baseFormat)) {
            var candidate: MediaCodec? = null
            try {
                val enc = MediaCodec.createByCodecName(name)
                candidate = enc
                enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                Log.i(TAG, "Configured screen encoder $name ($label ${w}x${h} @ ${bitrate / 1000} kbps)")
                return enc
            } catch (e: Exception) {
                runCatching { candidate?.release() }
                Log.w(TAG, "Screen encoder $name ($label) failed: ${e.message}")
            }
        }
        return null
    }

    private fun drainLoop(enc: MediaCodec, width: Int, height: Int, onStopped: () -> Unit) {
        val info = MediaCodec.BufferInfo()
        val normalizer = VideoTimestampNormalizer(timeline = timeline)
        var loggedConfig = false
        var loggedFrames = 0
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
                    val ticks = if (config) 0 else screenTicks(relUs)
                    if (config && !loggedConfig) {
                        loggedConfig = true
                        Log.i(TAG, "Screen config: size=${payload.size} ${width}x${height}")
                    } else if (!config && loggedFrames < 2) {
                        Log.i(TAG, "Screen frame #$loggedFrames: size=${payload.size} ticks=$ticks flags=${info.flags}")
                        loggedFrames++
                    }
                    if (codec !== enc) return
                    NativeBridge.nativeSendScreenFrame(CodecIds.H265, config, payload, ticks, width, height)
                } finally {
                    enc.releaseOutputBuffer(index, false)
                }
            }
        } catch (e: Exception) {
            if (codec === enc) {
                Log.e(TAG, "Screen encoder drain failed", e)
                onStopped()
            }
        }
    }

    fun stop() {
        if (stopping.compareAndSet(false, true)) {
            releaseResources()
        } else {
            releaseResources()
        }
    }

    private fun releaseResources() {
        sound?.stop()
        sound = null
        val oldCodec = codec
        codec = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { oldCodec?.stop() }
        runCatching { oldCodec?.release() }
        runCatching { inputSurface?.release() }
        inputSurface = null
        val mp = projection
        val cb = projectionCallback
        projection = null
        projectionCallback = null
        if (mp != null) {
            if (cb != null) runCatching { mp.unregisterCallback(cb) }
            runCatching { mp.stop() }
        }
    }

    companion object {
        private const val TAG = "ScreenShareEncoder"
        private const val MAX_FPS = 30
        // Each keyframe is a burst that delays what follows. The peer asks when it needs one.
        private const val KEY_FRAME_SECONDS = 10
    }
}
