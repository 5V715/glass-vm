package dev.silas.glassvm

import dev.silas.glassvm.audio.MicSource
import dev.silas.glassvm.link.MicStreamer
import dev.silas.glassvm.link.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.util.concurrent.atomic.AtomicInteger

class MicStreamerTest {
    private class FakeMic : MicSource {
        val reads = AtomicInteger()
        @Volatile var closed = false

        override fun read(): ByteArray? {
            Thread.sleep(2)
            return if (closed) null else ByteArray(MicSource.CHUNK_BYTES) { reads.get().toByte() }.also { reads.incrementAndGet() }
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `sends while Linux listens and closes the microphone after`() {
        val output = ByteArrayOutputStream()
        val mics = mutableListOf<FakeMic>()
        val streamer = MicStreamer(output) { FakeMic().also { synchronized(mics) { mics += it } } }
        streamer.start()
        streamer.start() // a second MIC_ON changes nothing
        Thread.sleep(100)
        streamer.stop()
        assertEquals(1, mics.size)
        assertTrue(mics[0].closed)
        val bytes = output.toByteArray()
        val first = Protocol.read(DataInputStream(ByteArrayInputStream(bytes)))
        assertEquals(Protocol.MIC, first.type)
        assertEquals(MicSource.CHUNK_BYTES, first.payload.size)
        assertEquals(mics[0].reads.get() * (5 + MicSource.CHUNK_BYTES), bytes.size)
    }

    @Test
    fun `no microphone means nothing is sent`() {
        val output = ByteArrayOutputStream()
        val streamer = MicStreamer(output) { null }
        streamer.start()
        Thread.sleep(50)
        streamer.stop()
        assertEquals(0, output.size())
    }
}
