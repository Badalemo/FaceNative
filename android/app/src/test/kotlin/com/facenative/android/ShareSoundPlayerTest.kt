package com.facenative.android

import com.facenative.android.media.ShareSoundPlayer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShareSoundPlayerTest {
    private val written = LinkedBlockingQueue<Int>()
    private val opened = LinkedBlockingQueue<Unit>()
    private val released = LinkedBlockingQueue<Unit>()

    private fun output(gate: CountDownLatch? = null) = object : ShareSoundPlayer.Output {
        init { opened.add(Unit) }
        override fun write(pcm: ByteArray) {
            written.add(pcm[0].toInt())
            gate?.await()
        }
        override fun release() { released.add(Unit) }
    }

    private fun packet(id: Int) = ByteArray(3840).also { it[0] = id.toByte() }
    private fun <T> LinkedBlockingQueue<T>.next(): T? = poll(5, TimeUnit.SECONDS)

    @Test
    fun opensOnFirstSoundAndClosesWithTheShare() {
        val player = ShareSoundPlayer { output() }
        assertEquals(0, opened.size)
        player.play(packet(1))
        player.play(packet(2))
        assertEquals(1, written.next())
        assertEquals(2, written.next())
        player.stop()
        assertEquals(Unit, released.next())

        player.play(packet(3))
        assertEquals(3, written.next())
        assertEquals(2, opened.size)
        player.stop()
    }

    @Test
    fun dropsTheOldestSoundWhenTheSpeakerFallsBehind() {
        val gate = CountDownLatch(1)
        val player = ShareSoundPlayer { output(gate) }
        player.play(packet(0))
        assertEquals(0, written.next())
        val last = ShareSoundPlayer.QUEUE_PACKETS + 5
        for (id in 1..last) player.play(packet(id))
        gate.countDown()
        for (id in 6..last) assertEquals(id, written.next())
        player.stop()
    }

    @Test
    fun releasesTheSpeakerWhenSoundStopsArriving() {
        val player = ShareSoundPlayer(idleMs = 20) { output() }
        player.play(packet(1))
        assertEquals(Unit, released.next())
        player.play(packet(2))
        assertEquals(1, written.next())
        assertEquals(2, written.next())
    }

    @Test
    fun brokenPacketsNeverReachTheSpeaker() {
        val player = ShareSoundPlayer { output() }
        player.play(ByteArray(0))
        player.play(ByteArray(3))
        assertNull(opened.poll(50, TimeUnit.MILLISECONDS))
    }

    @Test
    fun aFailingSpeakerIsNotReopenedUntilTheNextShare() {
        val attempts = AtomicInteger()
        val broken = CountDownLatch(1)
        val player = ShareSoundPlayer(onError = {}) {
            if (attempts.incrementAndGet() == 1) {
                object : ShareSoundPlayer.Output {
                    override fun write(pcm: ByteArray) = error("no speaker")
                    override fun release() { broken.countDown() }
                }
            } else output()
        }
        player.play(packet(1))
        broken.await(5, TimeUnit.SECONDS)
        player.play(packet(2))
        assertEquals(1, attempts.get())
        player.stop()
        player.play(packet(3))
        assertEquals(3, written.next())
        player.stop()
    }
}
