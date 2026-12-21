package dev.silas.glassvm.link

import java.io.DataInputStream
import java.io.IOException
import java.nio.ByteBuffer

/** Wire format shared with guest/agent/glassvm_agent.py. */
object Protocol {
    const val CONTROL_PORT = 7000L
    const val AUDIO_PORT = 7001L
    const val FILES_PORT = 7002L
    const val MAX_MESSAGE = 8 * 1024 * 1024

    const val INPUT = 1
    const val TEXT = 2
    const val SHUTDOWN = 3
    const val START = 4
    const val STOP = 5
    const val HELLO = 16
    const val ERROR = 17

    /** 16-bit stereo at 48 kHz, little endian. Empty when Linux goes silent. */
    const val AUDIO = 18

    /** Text copied on the phone, for Linux's clipboard. */
    const val CLIPBOARD = 6

    /** A controller's buttons and sticks: u8 pad, then events like INPUT, see input/Gamepads.kt. */
    const val GAMEPAD = 7

    /** 20 ms of the phone's microphone, 48 kHz 16-bit mono, on the audio port. */
    const val MIC = 8

    /** A program in Linux started or stopped listening, on the audio port. */
    const val MIC_ON = 22
    const val MIC_OFF = 23

    /** Text copied in Linux, for the phone's clipboard. */
    const val GUEST_CLIPBOARD = 21

    /** A request of Linux for the shared folder, and the answer, see files/FileServer.kt. */
    const val FILE_REQUEST = 19
    const val FILE_REPLY = 20

    class Message(val type: Int, val payload: ByteArray)

    fun read(input: DataInputStream): Message {
        val type = input.readUnsignedByte()
        val length = input.readInt()
        if (length !in 0..MAX_MESSAGE) throw IOException("bad message length $length")
        return Message(type, ByteArray(length).also(input::readFully))
    }

    fun encode(type: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        ByteBuffer.allocate(5 + payload.size).put(type.toByte()).putInt(payload.size).put(payload).array()

    fun start(width: Int, height: Int, fps: Int): ByteArray =
        ByteBuffer.allocate(6).putShort(width.toShort()).putShort(height.toShort()).putShort(fps.toShort()).array()

    fun gamepad(pad: Int, events: List<InputEvent>): ByteArray = byteArrayOf(pad.toByte()) + input(events)

    fun input(events: List<InputEvent>): ByteArray {
        val buffer = ByteBuffer.allocate(events.size * 8)
        events.forEach { buffer.putShort(it.type.toShort()).putShort(it.code.toShort()).putInt(it.value) }
        return buffer.array()
    }
}

/** One Linux input event (type, code, value). */
data class InputEvent(val type: Int, val code: Int, val value: Int) {
    companion object {
        const val EV_KEY = 1
        const val EV_REL = 2
        const val EV_ABS = 3
    }
}
