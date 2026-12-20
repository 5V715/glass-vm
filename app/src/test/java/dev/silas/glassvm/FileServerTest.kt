package dev.silas.glassvm

import dev.silas.glassvm.files.FileError
import dev.silas.glassvm.files.FileInfo
import dev.silas.glassvm.files.FileServer
import dev.silas.glassvm.files.FileTree
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** A tree on the local disk, standing in for Android's folder. */
class LocalTree(private val root: File) : FileTree {
    private fun file(path: String) = File(root, path)
    private fun info(file: File) = FileInfo(file.name, file.isDirectory, if (file.isDirectory) 0 else file.length(), file.lastModified())

    override fun stat(path: String) = file(path).takeIf { it.exists() }?.let(::info) ?: throw FileError(FileError.ENOENT)
    override fun list(path: String) = (file(path).listFiles() ?: throw FileError(FileError.ENOENT)).map(::info)
    override fun read(path: String, offset: Long, size: Int): ByteArray = RandomAccessFile(file(path), "r").use { f ->
        f.seek(offset)
        val data = ByteArray(maxOf(0, minOf(size.toLong(), f.length() - offset).toInt()))
        f.readFully(data)
        data
    }
    override fun write(path: String, offset: Long, data: ByteArray) = RandomAccessFile(file(path), "rw").use { f ->
        f.seek(offset)
        f.write(data)
    }
    override fun create(path: String) {
        if (!file(path).createNewFile()) throw FileError(FileError.EEXIST)
    }
    override fun mkdir(path: String) {
        if (!file(path).mkdir()) throw FileError(FileError.EEXIST)
    }
    override fun delete(path: String) {
        val f = file(path)
        if (f.isDirectory && f.list()!!.isNotEmpty()) throw FileError(FileError.ENOTEMPTY)
        if (!f.delete()) throw FileError(FileError.ENOENT)
    }
    override fun rename(path: String, to: String) {
        if (!file(path).renameTo(file(to))) throw FileError(FileError.EIO)
    }
    override fun truncate(path: String, size: Long) = RandomAccessFile(file(path), "rw").use { it.setLength(size) }
}

class FileServerTest {
    @get:Rule
    val folder = TemporaryFolder()
    private lateinit var server: FileServer

    @Before
    fun setUp() {
        server = FileServer(LocalTree(folder.root))
    }

    private fun request(op: Int, path: String, offset: Long = 0, size: Int = 0, to: String = "", data: ByteArray = ByteArray(0)): ByteBuffer {
        val p = path.toByteArray()
        val t = to.toByteArray()
        val body = ByteBuffer.allocate(1 + 2 + p.size + 8 + 4 + 2 + t.size + data.size)
            .put(op.toByte()).putShort(p.size.toShort()).put(p).putLong(offset).putInt(size).putShort(t.size.toShort()).put(t).put(data)
        return ByteBuffer.wrap(server.handle(body.array()))
    }

    private fun ByteBuffer.string(): String = ByteArray(short.toInt() and 0xffff).also(::get).decodeToString()

    @Test
    fun `writes, reads and lists files`() {
        assertEquals(0, request(FileServer.CREATE, "/a.txt").get().toInt())
        assertEquals(0, request(FileServer.WRITE, "/a.txt", offset = 0, data = "Grüße".toByteArray()).get().toInt())
        assertEquals("Grüße", File(folder.root, "a.txt").readText())
        val read = request(FileServer.READ, "/a.txt", offset = 1, size = 100)
        assertEquals(0, read.get().toInt())
        assertArrayEquals("Grüße".toByteArray().copyOfRange(1, 7), ByteArray(read.remaining()).also(read::get))

        assertEquals(0, request(FileServer.MKDIR, "/dir").get().toInt())
        val list = request(FileServer.LIST, "/")
        assertEquals(0, list.get().toInt())
        val entries = (0 until list.int).map { Triple(list.string(), list.get().toInt(), list.long.also { list.long }) }
        assertEquals(setOf(Triple("a.txt", 0, 7L), Triple("dir", 1, 0L)), entries.toSet())
    }

    @Test
    fun `reports errors as Linux error numbers`() {
        assertEquals(FileError.ENOENT, request(FileServer.STAT, "/missing").get().toInt())
        request(FileServer.MKDIR, "/dir")
        request(FileServer.CREATE, "/dir/x")
        assertEquals(FileError.ENOTEMPTY, request(FileServer.DELETE, "/dir").get().toInt())
    }

    @Test
    fun `never leaves the folder`() {
        assertEquals(FileError.EACCES, request(FileServer.STAT, "/../etc").get().toInt())
        assertEquals(FileError.EACCES, request(FileServer.RENAME, "/a", to = "/x/../../b").get().toInt())
    }

    @Test
    fun `renames, truncates and stats`() {
        request(FileServer.CREATE, "/a")
        request(FileServer.WRITE, "/a", data = ByteArray(10))
        assertEquals(0, request(FileServer.TRUNCATE, "/a", offset = 4).get().toInt())
        assertEquals(0, request(FileServer.RENAME, "/a", to = "/b").get().toInt())
        val stat = request(FileServer.STAT, "/b")
        assertEquals(0, stat.get().toInt())
        assertEquals(0, stat.get().toInt())
        assertEquals(4L, stat.long)
    }
}
