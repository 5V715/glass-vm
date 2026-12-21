package dev.silas.glassvm.display

import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.SharedMemory
import android.system.Os
import android.view.Surface
import java.io.IOException

internal object NativeFramebuffer {
    init {
        System.loadLibrary("glassvm")
    }

    @JvmStatic external fun map(fd: Int, size: Long): Long
    @JvmStatic external fun openAshmem(size: Long): Int
    @JvmStatic external fun reset(base: Long)
    @JvmStatic external fun create(): Long
    @JvmStatic external fun stop(presenter: Long)
    @JvmStatic external fun destroy(presenter: Long)
    @JvmStatic external fun frames(presenter: Long): Long
    @JvmStatic external fun present(presenter: Long, surface: Surface, base: Long, size: Long): Int
}

/**
 * Memory that the VM sees as part of its RAM and this app reads pictures from.
 * One region serves every VM start and stays mapped until the app's process ends.
 */
class SharedFramebuffer private constructor(val descriptor: ParcelFileDescriptor, private val base: Long) {
    /** Call while no VM is running. */
    fun reset() = NativeFramebuffer.reset(base)

    internal fun present(presenter: Long, surface: Surface): Int =
        NativeFramebuffer.present(presenter, surface, base, SIZE)

    companion object {
        /** Two pictures of up to 3840 x 2160. Pages that are never used take no memory. */
        const val SIZE = 72L * 1024 * 1024

        fun create(): SharedFramebuffer {
            val descriptor = fromSharedMemory() ?: fromDevice()
            val base = NativeFramebuffer.map(descriptor.fd, SIZE)
            if (base == 0L) {
                descriptor.close()
                throw IOException("cannot map the display memory")
            }
            return SharedFramebuffer(descriptor, base)
        }

        /** Only ashmem is usable: SELinux does not let the VM's process map an app's memfd. */
        private fun fromSharedMemory(): ParcelFileDescriptor? {
            SharedMemory.create("glassvm-display", SIZE.toInt()).use { memory ->
                // There is no public getter for the descriptor, but it is all the parcel contains.
                val parcel = Parcel.obtain()
                val descriptor = try {
                    memory.writeToParcel(parcel, 0)
                    parcel.setDataPosition(0)
                    parcel.readFileDescriptor()
                } finally {
                    parcel.recycle()
                } ?: return null
                if (Os.readlink("/proc/self/fd/${descriptor.fd}").startsWith("/dev/ashmem")) return descriptor
                descriptor.close()
                return null
            }
        }

        private fun fromDevice(): ParcelFileDescriptor {
            val fd = NativeFramebuffer.openAshmem(SIZE)
            if (fd < 0) throw IOException("this phone offers no memory the VM may share (error ${-fd})")
            return ParcelFileDescriptor.adoptFd(fd)
        }
    }
}
