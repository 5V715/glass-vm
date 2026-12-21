package dev.silas.glassvm.link

import android.os.ParcelFileDescriptor
import dev.silas.glassvm.files.FileServer
import java.io.IOException
import kotlin.concurrent.thread

/** Lets Linux use the shared folder. Reconnects between [start] and [close]. */
class FileLink(
    private val ready: () -> Boolean,
    private val connect: (Long) -> ParcelFileDescriptor,
    /** The folder's server, or null when no folder is shared. */
    private val server: () -> FileServer?,
    private val log: (String) -> Unit,
) {
    @Volatile
    private var closed = false

    @Volatile
    private var current: VsockStream? = null

    private val worker = thread(start = false, name = "file-link", isDaemon = true) { run() }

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
            try {
                val files = server()
                if (files != null && ready()) {
                    VsockStream(connect(Protocol.FILES_PORT)).use { stream ->
                        current = stream
                        if (lastProblem != "") log("the shared folder is connected")
                        lastProblem = ""
                        while (!closed) {
                            val message = Protocol.read(stream.input)
                            if (message.type != Protocol.FILE_REQUEST) throw IOException("unexpected message ${message.type}")
                            stream.output.write(Protocol.encode(Protocol.FILE_REPLY, files.handle(message.payload)))
                            stream.output.flush()
                        }
                    }
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                val problem = e.message ?: e.toString()
                if (!closed && problem != lastProblem) log("shared folder: $problem")
                lastProblem = problem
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
