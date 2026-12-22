package com.facenative.android.media

internal object VoicePcm {
    const val RATE = 24_000
    const val FRAME_BYTES = RATE / 50 * 2 // 20 ms, mono PCM16

    fun peakPercent(frame: ByteArray): Int {
        var peak = 0
        for (i in frame.indices step 2) {
            val sample = (frame[i].toInt() and 255) or (frame[i + 1].toInt() shl 8)
            peak = maxOf(peak, kotlin.math.abs(sample))
        }
        return (peak * 100 + 32767) / 32768
    }

    inline fun readFrame(frame: ByteArray, muted: () -> Boolean, read: (Int, Int) -> Int) {
        require(frame.size == FRAME_BYTES)
        var offset = 0
        var silence = muted()
        while (offset < frame.size) {
            val remaining = frame.size - offset
            val n = read(offset, remaining)
            check(n in 1..remaining) { "Microphone read failed: $n" }
            offset += n
            silence = silence || muted()
        }
        if (silence) frame.fill(0)
    }
}
