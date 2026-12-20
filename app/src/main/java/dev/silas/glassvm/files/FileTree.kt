package dev.silas.glassvm.files

/** One file or folder. [modified] is in milliseconds since 1970. */
data class FileInfo(val name: String, val isDirectory: Boolean, val size: Long, val modified: Long)

/** A failure that Linux knows by its error number. */
class FileError(val errno: Int, message: String? = null) : Exception(message ?: "error $errno") {
    companion object {
        const val ENOENT = 2
        const val EIO = 5
        const val EACCES = 13
        const val EEXIST = 17
        const val ENOTDIR = 20
        const val EISDIR = 21
        const val EINVAL = 22
        const val ENOTEMPTY = 39
    }
}

/** The folder that Linux sees. Paths start with "/" at its top and never contain "..". */
interface FileTree {
    fun stat(path: String): FileInfo
    fun list(path: String): List<FileInfo>

    /** Fewer bytes than [size] only at the end of the file. */
    fun read(path: String, offset: Long, size: Int): ByteArray
    fun write(path: String, offset: Long, data: ByteArray)
    fun create(path: String)
    fun mkdir(path: String)

    /** A file, or a folder that is empty. */
    fun delete(path: String)
    fun rename(path: String, to: String)
    fun truncate(path: String, size: Long)
}
