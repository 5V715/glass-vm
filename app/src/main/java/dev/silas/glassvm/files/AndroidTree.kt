package dev.silas.glassvm.files

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/** The folder that the person picked in Android's folder picker. */
class AndroidTree(private val resolver: ContentResolver, private val tree: Uri) : FileTree {
    private val rootId = DocumentsContract.getTreeDocumentId(tree)

    /** Document ids by path. Android has no paths, only ids, so finding a path asks folder by folder. */
    private val ids = ConcurrentHashMap<String, String>()

    private fun uri(id: String) = DocumentsContract.buildDocumentUriUsingTree(tree, id)

    private fun parent(path: String) = path.substringBeforeLast('/').ifEmpty { "/" }

    private fun name(path: String) = path.substringAfterLast('/')

    private fun children(id: String): List<Pair<String, FileInfo>> {
        val result = ArrayList<Pair<String, FileInfo>>()
        resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), COLUMNS, null, null, null)?.use { c ->
            while (c.moveToNext()) result += c.getString(0) to info(c.getString(1), c.getString(2), c.getLong(3), c.getLong(4))
        } ?: throw FileError(FileError.EIO, "Android gave no list")
        return result
    }

    private fun info(name: String, mime: String?, size: Long, modified: Long) =
        FileInfo(name, mime == Document.MIME_TYPE_DIR, if (mime == Document.MIME_TYPE_DIR) 0 else size, modified)

    private fun id(path: String): String {
        if (path == "/") return rootId
        ids[path]?.let { return it }
        val parentId = id(parent(path))
        var found: String? = null
        for ((childId, info) in children(parentId)) {
            val childPath = (if (parent(path) == "/") "" else parent(path)) + "/" + info.name
            ids[childPath] = childId
            if (info.name == name(path)) found = childId
        }
        return found ?: throw FileError(FileError.ENOENT)
    }

    /** Runs [action] with the id of [path], asking Android again once if the remembered id is gone. */
    private fun <T> withId(path: String, action: (String) -> T): T = try {
        action(id(path))
    } catch (_: FileNotFoundException) {
        forget(path)
        try {
            action(id(path))
        } catch (_: FileNotFoundException) {
            throw FileError(FileError.ENOENT)
        }
    }

    private fun forget(path: String) {
        ids.keys.removeIf { it == path || it.startsWith("$path/") }
    }

    override fun stat(path: String): FileInfo = withId(path) { id ->
        resolver.query(uri(id), COLUMNS, null, null, null)?.use { c ->
            if (!c.moveToFirst()) throw FileNotFoundException(path)
            info(c.getString(1), c.getString(2), c.getLong(3), c.getLong(4))
        } ?: throw FileNotFoundException(path)
    }

    override fun list(path: String): List<FileInfo> = withId(path) { id ->
        val prefix = if (path == "/") "" else path
        children(id).map { (childId, info) ->
            ids["$prefix/${info.name}"] = childId
            info
        }
    }

    override fun read(path: String, offset: Long, size: Int): ByteArray = withId(path) { id ->
        resolver.openFileDescriptor(uri(id), "r")!!.use { fd ->
            FileInputStream(fd.fileDescriptor).channel.use { channel ->
                val buffer = ByteBuffer.allocate(size)
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer, offset + buffer.position()) < 0) break
                }
                buffer.array().copyOf(buffer.position())
            }
        }
    }

    override fun write(path: String, offset: Long, data: ByteArray) = withId(path) { id ->
        // "rw" keeps what is there; "w" would empty the file first.
        resolver.openFileDescriptor(uri(id), "rw")!!.use { fd ->
            FileOutputStream(fd.fileDescriptor).channel.use { channel ->
                val buffer = ByteBuffer.wrap(data)
                while (buffer.hasRemaining()) channel.write(buffer, offset + buffer.position())
            }
        }
    }

    override fun create(path: String) = make(path, "application/octet-stream")

    override fun mkdir(path: String) = make(path, Document.MIME_TYPE_DIR)

    private fun make(path: String, mime: String) {
        if (exists(path)) throw FileError(FileError.EEXIST)
        val created = withId(parent(path)) { DocumentsContract.createDocument(resolver, uri(it), mime, name(path)) }
            ?: throw FileError(FileError.EIO, "Android made nothing")
        // Android may change the name, for example when one is taken. Linux must find what it asked for.
        val id = DocumentsContract.getDocumentId(created)
        val made = stat(path, id)
        if (made.name != name(path)) {
            DocumentsContract.deleteDocument(resolver, created)
            throw FileError(FileError.EINVAL, "Android won't use the name ${name(path)}")
        }
        ids[path] = id
    }

    private fun stat(path: String, id: String) = resolver.query(uri(id), COLUMNS, null, null, null)?.use { c ->
        if (!c.moveToFirst()) throw FileError(FileError.ENOENT)
        info(c.getString(1), c.getString(2), c.getLong(3), c.getLong(4))
    } ?: throw FileError(FileError.ENOENT, path)

    private fun exists(path: String) = try {
        forget(path)
        id(path)
        true
    } catch (_: FileError) {
        false
    }

    override fun delete(path: String) {
        if (stat(path).isDirectory && list(path).isNotEmpty()) throw FileError(FileError.ENOTEMPTY)
        withId(path) { DocumentsContract.deleteDocument(resolver, uri(it)) }
        forget(path)
    }

    override fun rename(path: String, to: String) {
        if (path == to) return
        // Linux replaces what is at the new path; Android won't, so that goes first.
        if (exists(to)) {
            if (stat(to).isDirectory && list(to).isNotEmpty()) throw FileError(FileError.ENOTEMPTY)
            delete(to)
        }
        var id = id(path)
        if (parent(path) != parent(to)) {
            val moved = DocumentsContract.moveDocument(resolver, uri(id), uri(id(parent(path))), uri(id(parent(to))))
                ?: throw FileError(FileError.EIO, "Android can't move files in this folder")
            id = DocumentsContract.getDocumentId(moved)
        }
        if (name(path) != name(to)) {
            val renamed = DocumentsContract.renameDocument(resolver, uri(id), name(to))
                ?: throw FileError(FileError.EIO, "Android can't rename files in this folder")
            id = DocumentsContract.getDocumentId(renamed)
        }
        forget(path)
        forget(to)
        ids[to] = id
    }

    override fun truncate(path: String, size: Long) = withId(path) { id ->
        resolver.openFileDescriptor(uri(id), "rw")!!.use { fd ->
            FileOutputStream(fd.fileDescriptor).channel.use { it.truncate(size) }
        }
        Unit
    }

    private companion object {
        val COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )
    }
}
