package dev.silas.glassvm.link

import android.os.ParcelFileDescriptor
import dev.silas.glassvm.audio.AudioOutput
import dev.silas.glassvm.audio.AudioPlayer
import java.io.IOException
import kotlin.concurrent.thread

/** Brings the sound of Linux to the phone. Reconnects between [start] and [close]. */
class AudioLink(
    /** Whether Linux is far enough to be asked. */
    private val ready: () -> Boolean,
    private val connect: (Long) -> ParcelFileDescriptor,
    private val open: () -> AudioOutput,
    private val log: (String) -> Unit,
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
                        while (!closed) {
                            val message = Protocol.read(stream.input)
                            if (message.type != Protocol.AUDIO) throw IOException("unexpected message ${message.type}")
                            if (lastProblem != "") log("sound is connected")
                            lastProblem = ""
                            if (message.payload.isEmpty()) player.idle() else player.feed(message.payload)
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
