package dev.silas.glassvm.link

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.DataInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Streams over a vsock connection. Closing a descriptor does not wake a thread that is blocked
 * reading it, so reads poll and notice [cancel] within [POLL_MS].
 */
class VsockStream(private val descriptor: ParcelFileDescriptor) : Closeable {
    @Volatile
    private var cancelled = false

    val input = DataInputStream(object : InputStream() {
        private val one = ByteArray(1)

        override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            try {
                val poll = StructPollfd().apply {
                    fd = descriptor.fileDescriptor
                    events = OsConstants.POLLIN.toShort()
                }
                while (true) {
                    if (cancelled) throw IOException("closed")
                    if (Os.poll(arrayOf(poll), POLL_MS) > 0) break
                }
                return Os.read(descriptor.fileDescriptor, buffer, offset, length).takeIf { it > 0 } ?: -1
            } catch (e: ErrnoException) {
                throw IOException(e)
            }
        }
    }.buffered(64 * 1024))

    val output: OutputStream = FileOutputStream(descriptor.fileDescriptor)

    /** Safe from any thread. The reading thread then fails and calls [close]. */
    fun cancel() {
        cancelled = true
    }

    /** Only for the thread that reads. */
    override fun close() {
        cancelled = true
        runCatching { descriptor.close() }
    }

    private companion object {
        const val POLL_MS = 100
    }
}
