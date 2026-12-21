package dev.silas.glassvm.files

import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/**
 * Answers the file requests of Linux, see guest/overlay/usr/local/bin/glassvm-files.
 *
 * A request is: operation (1 byte), path, offset (8), size (4), second path, data. A path is its
 * length (2) and UTF-8. The answer starts with 0 or a Linux error number (1 byte), then what the
 * operation returns. Numbers are big endian.
 */
class FileServer(private val tree: FileTree) {
    fun handle(request: ByteArray): ByteArray = try {
        val buffer = ByteBuffer.wrap(request)
        val op = buffer.get().toInt()
        val path = buffer.path()
        val offset = buffer.long
        val size = buffer.int
        val to = buffer.path(allowEmpty = true)
        val data = ByteArray(buffer.remaining()).also(buffer::get)
        answer(op, path, offset, size, to, data)
    } catch (e: FileError) {
        byteArrayOf(e.errno.toByte())
    } catch (_: BufferUnderflowException) {
        byteArrayOf(FileError.EINVAL.toByte())
    } catch (_: SecurityException) {
        byteArrayOf(FileError.EACCES.toByte())
    } catch (_: Exception) {
        byteArrayOf(FileError.EIO.toByte())
    }

    private fun answer(op: Int, path: String, offset: Long, size: Int, to: String, data: ByteArray): ByteArray = when (op) {
        STAT -> ok(INFO) { info(tree.stat(path)) }
        LIST -> {
            val entries = tree.list(path)
            val names = entries.map { it.name.toByteArray() }
            ok(4 + names.sumOf { 2 + it.size + INFO }) {
                putInt(entries.size)
                entries.forEachIndexed { i, entry ->
                    putShort(names[i].size.toShort()).put(names[i])
                    info(entry)
                }
            }
        }
        READ -> {
            val bytes = tree.read(path, offset, size.coerceIn(0, MAX_READ))
            ok(bytes.size) { put(bytes) }
        }
        WRITE -> ok(0) { tree.write(path, offset, data) }
        CREATE -> ok(0) { tree.create(path) }
        MKDIR -> ok(0) { tree.mkdir(path) }
        DELETE -> ok(0) { tree.delete(path) }
        RENAME -> ok(0) { tree.rename(path, checked(to)) }
        TRUNCATE -> ok(0) { tree.truncate(path, offset) }
        else -> throw FileError(FileError.EINVAL)
    }

    private fun ByteBuffer.info(info: FileInfo) {
        put((if (info.isDirectory) 1 else 0).toByte()).putLong(info.size).putLong(info.modified)
    }

    private inline fun ok(size: Int, fill: ByteBuffer.() -> Unit): ByteArray {
        val buffer = ByteBuffer.allocate(1 + size).put(0)
        buffer.fill()
        return buffer.array()
    }

    private fun ByteBuffer.path(allowEmpty: Boolean = false): String {
        val text = ByteArray(short.toInt() and 0xffff).also(::get).decodeToString()
        return if (allowEmpty && text.isEmpty()) text else checked(text)
    }

    /** Linux sends only clean paths. Anything else could reach outside the folder. */
    private fun checked(path: String): String {
        val parts = path.split("/")
        if (!path.startsWith("/") || parts.drop(1).any { it == ".." || it == "." } || '\u0000' in path) {
            throw FileError(FileError.EACCES)
        }
        return if (path.length > 1) path.trimEnd('/') else path
    }

    companion object {
        const val STAT = 1
        const val LIST = 2
        const val READ = 3
        const val WRITE = 4
        const val CREATE = 5
        const val MKDIR = 6
        const val DELETE = 7
        const val RENAME = 8
        const val TRUNCATE = 9

        const val MAX_READ = 1 shl 20
        private const val INFO = 1 + 8 + 8
    }
}
