package dev.silas.glassvm.vm

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.zip.ZipInputStream

/** The kernel, initrd and disk of the VM, kept in the app's private storage. */
class GuestImage(private val directory: File) {
    val kernel = File(directory, "vmlinuz")
    val initrd = File(directory, "initrd.img")
    val disk = File(directory, "rootfs.img")

    val isInstalled: Boolean get() = FILES.all { File(directory, it).isFile }

    /**
     * Installs `glass-vm-guest.zip`. This replaces the VM's disk, including the user's files in it.
     * Nothing is replaced until the whole zip was read and its checksums matched.
     */
    fun install(zip: InputStream, diskSize: Long = DISK_SIZE, onProgress: (Long) -> Unit = {}) {
        val staging = File(directory, "incoming")
        staging.deleteRecursively()
        if (!staging.mkdirs()) throw IOException("cannot create $staging")
        try {
            val seen = mutableSetOf<String>()
            var total = 0L
            ZipInputStream(zip).use { entries ->
                while (true) {
                    val entry = entries.nextEntry ?: break
                    if (entry.name !in FILES || !seen.add(entry.name)) {
                        throw IOException("This is not a Glass VM image (it contains ${entry.name})")
                    }
                    copySparse(entries, File(staging, entry.name)) { written ->
                        total += written
                        onProgress(total)
                    }
                }
            }
            val missing = FILES - seen
            if (missing.isNotEmpty()) throw IOException("This is not a Glass VM image (${missing.joinToString()} missing)")
            // The guest grows its file system to this size at boot. The file stays sparse.
            RandomAccessFile(File(staging, "rootfs.img"), "rw").use { if (it.length() < diskSize) it.setLength(diskSize) }
            for (name in FILES) {
                if (!File(staging, name).renameTo(File(directory, name))) throw IOException("cannot install $name")
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    /** Leaves runs of zeros out of the file, so free space in the image costs nothing on the phone. */
    private fun copySparse(input: InputStream, target: File, onBlock: (Int) -> Unit) {
        RandomAccessFile(target, "rw").use { output ->
            val block = ByteArray(BLOCK)
            var position = 0L
            while (true) {
                val count = input.readNBytes(block, 0, BLOCK)
                if (count == 0) break
                if ((0 until count).any { block[it] != 0.toByte() }) {
                    output.seek(position)
                    output.write(block, 0, count)
                }
                position += count
                onBlock(count)
            }
            output.setLength(position)
        }
    }

    companion object {
        val FILES = setOf("vmlinuz", "initrd.img", "rootfs.img")
        const val DISK_SIZE = 16L * 1024 * 1024 * 1024
        private const val BLOCK = 64 * 1024
    }
}
