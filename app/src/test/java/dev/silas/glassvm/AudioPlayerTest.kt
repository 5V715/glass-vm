package dev.silas.glassvm

import dev.silas.glassvm.audio.AudioDevices
import dev.silas.glassvm.audio.AudioOutput
import dev.silas.glassvm.audio.AudioPlayer
import org.junit.Assert.assertEquals
import org.junit.Test

class AudioPlayerTest {
    private class FakeOutput : AudioOutput {
        val calls = mutableListOf<String>()
        var room = Int.MAX_VALUE
        override var underruns = 0
        override fun write(pcm: ByteArray, offset: Int, length: Int) = minOf(length, room)
        override fun play() { calls += "play" }
        override fun pause() { calls += "pause" }
        override fun drain() { calls += "drain" }
        override fun release() { calls += "release" }
    }

    private val outputs = mutableListOf<FakeOutput>()
    private val player = AudioPlayer { FakeOutput().also(outputs::add) }
    private val chunk = ByteArray(AudioPlayer.RESERVE_BYTES / 2)

    @Test
    fun `starts with a reserve and builds a new one after running empty`() {
        player.feed(chunk)
        assertEquals(emptyList<String>(), outputs[0].calls)
        player.feed(chunk)
        player.feed(chunk)
        assertEquals(listOf("play"), outputs[0].calls)
        outputs[0].underruns = 1
        player.feed(chunk)
        assertEquals(listOf("play", "pause"), outputs[0].calls)
        player.feed(chunk)
        assertEquals(listOf("play", "pause", "play"), outputs[0].calls)
    }

    @Test
    fun `the external display is preferred to the phone`() {
        val (earpiece, speaker, bluetooth, hdmi, usb) = listOf(1, 2, 8, 9, 11)
        assertEquals(3, AudioDevices.pick(listOf(earpiece, speaker, usb, hdmi)))
        assertEquals(2, AudioDevices.pick(listOf(earpiece, speaker, usb)))
        assertEquals(null, AudioDevices.pick(listOf(earpiece, speaker, bluetooth)))
    }

    @Test
    fun `sleeps in silence and starts again`() {
        repeat(2) { player.feed(chunk) }
        player.idle()
        repeat(2) { player.feed(chunk) }
        assertEquals(listOf("play", "drain", "play"), outputs[0].calls)
    }

    @Test
    fun `a full buffer starts playback, a dead output is replaced`() {
        player.feed(ByteArray(0))
        outputs[0].room = 100
        player.feed(chunk)
        assertEquals(listOf("play"), outputs[0].calls)
        outputs[0].room = -6
        player.feed(chunk)
        assertEquals(listOf("play", "release"), outputs[0].calls)
        player.feed(chunk)
        assertEquals(2, outputs.size)
    }
}
