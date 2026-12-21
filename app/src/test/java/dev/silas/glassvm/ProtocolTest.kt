package dev.silas.glassvm

import dev.silas.glassvm.link.InputEvent
import dev.silas.glassvm.link.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException

class ProtocolTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    @Test
    fun `matches the guest's wire format`() {
        assertArrayEquals(
            bytes(1, 0, 0, 0, 8, 0, 2, 0, 1, 0xff, 0xff, 0xff, 0xfb),
            Protocol.encode(Protocol.INPUT, Protocol.input(listOf(InputEvent(2, 1, -5)))),
        )
        assertArrayEquals(bytes(0x07, 0x80, 0x04, 0x38, 0, 60), Protocol.start(1920, 1080, 60))
    }

    @Test
    fun `reads back what it writes and rejects bad lengths`() {
        val message = Protocol.read(DataInputStream(Protocol.encode(Protocol.ERROR, "ä".toByteArray()).inputStream()))
        assertEquals(Protocol.ERROR to "ä", message.type to message.payload.decodeToString())
        assertThrows(IOException::class.java) {
            Protocol.read(DataInputStream(bytes(16, 0xff, 0xff, 0xff, 0xff).inputStream()))
        }
    }
}
