package dev.silas.glassvm.link

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import java.io.Closeable
import java.io.DataInputStream
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Closing a descriptor does not wake a thread that is blocked reading it. So this polls, and fails
 * within [POLL_MS] after [cancel] once there is nothing left to read.
 */
class CancellableInput(private val descriptor: FileDescriptor) : InputStream() {
    @Volatile
    private var cancelled = false
    private val one = ByteArray(1)

    fun cancel() {
        cancelled = true
    }

    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        try {
            val poll = StructPollfd().apply {
                fd = descriptor
                events = OsConstants.POLLIN.toShort()
            }
            while (Os.poll(arrayOf(poll), POLL_MS) == 0) {
                if (cancelled) throw IOException("closed")
            }
            return Os.read(descriptor, buffer, offset, length).takeIf { it > 0 } ?: -1
        } catch (e: ErrnoException) {
            throw IOException(e)
        }
    }

    private companion object {
        const val POLL_MS = 100
    }
}

/** Both directions of a vsock connection. */
class VsockStream(private val descriptor: ParcelFileDescriptor) : Closeable {
    private val source = CancellableInput(descriptor.fileDescriptor)
    val input = DataInputStream(source.buffered(64 * 1024))

    val output: OutputStream = FileOutputStream(descriptor.fileDescriptor)

    /** Safe from any thread. The reading thread then fails and calls [close]. */
    fun cancel() = source.cancel()

    /** Only once no thread reads any more. */
    override fun close() {
        runCatching { descriptor.close() }
    }
}
