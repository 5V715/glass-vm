package dev.silas.glassvm.link

import android.os.ParcelFileDescriptor
import dev.silas.glassvm.audio.AudioOutput
import dev.silas.glassvm.audio.AudioPlayer
import dev.silas.glassvm.audio.MicSource
import java.io.IOException
import java.io.OutputStream
import kotlin.concurrent.thread

/** Brings the sound of Linux to the phone. Reconnects between [start] and [close]. */
class AudioLink(
    /** Whether Linux is far enough to be asked. */
    private val ready: () -> Boolean,
    private val connect: (Long) -> ParcelFileDescriptor,
    private val open: () -> AudioOutput,
    private val log: (String) -> Unit,
    /** The microphone, or null when Linux may not hear it; says why in the log. */
    private val openMic: () -> MicSource? = { null },
) {
    @Volatile
    private var closed = false

    @Volatile
    private var current: VsockStream? = null

    private val worker = thread(start = false, name = "audio-link", isDaemon = true) { run() }

    fun start() = worker.start()

    fun close() {
        closed = true
        current?.cancel()
        worker.interrupt()
        worker.join(CLOSE_TIMEOUT_MS)
    }

    private fun run() {
        var lastProblem: String? = null
        while (!closed) {
            val player = AudioPlayer(open)
            try {
                if (ready()) {
                    VsockStream(connect(Protocol.AUDIO_PORT)).use { stream ->
                        current = stream
                        val mic = MicStreamer(stream.output, openMic)
                        try {
                            while (!closed) {
                                val message = Protocol.read(stream.input)
                                when (message.type) {
                                    Protocol.AUDIO -> {
                                        if (lastProblem != "") log("sound is connected")
                                        lastProblem = ""
                                        if (message.payload.isEmpty()) player.idle() else player.feed(message.payload)
                                    }
                                    Protocol.MIC_ON -> mic.start()
                                    Protocol.MIC_OFF -> mic.stop()
                                    else -> throw IOException("unexpected message ${message.type}")
                                }
                            }
                        } finally {
                            mic.stop()
                        }
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                // Sound is optional, so a problem is logged once and never stops the VM.
                val problem = e.message ?: e.toString()
                if (!closed && problem != lastProblem) log("no sound: $problem")
                lastProblem = problem
            } finally {
                player.close()
            }
            try {
                if (!closed) Thread.sleep(RETRY_MS)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private companion object {
        const val RETRY_MS = 1000L
        const val CLOSE_TIMEOUT_MS = 3000L
    }
}

/** Sends the microphone to Linux between [start] and [stop]. Only one thread writes to [output]. */
class MicStreamer(private val output: OutputStream, private val open: () -> MicSource?) {
    @Volatile
    private var wanted = false
    private var worker: Thread? = null

    @Synchronized
    fun start() {
        if (wanted) return
        worker?.join(JOIN_MS)
        wanted = true
        worker = thread(name = "microphone", isDaemon = true) { run() }
    }

    @Synchronized
    fun stop() {
        wanted = false
        worker?.join(JOIN_MS)
    }

    private fun run() {
        val source = try {
            open()
        } catch (_: Exception) {
            null
        } ?: return
        try {
            while (wanted) {
                val chunk = source.read() ?: break
                output.write(Protocol.encode(Protocol.MIC, chunk))
                output.flush()
            }
        } catch (_: IOException) {
            // The connection is gone; the reader notices and reconnects.
        } finally {
            source.close() // on this thread, so it never closes under a read
        }
    }

    private companion object {
        const val JOIN_MS = 1000L
    }
}
