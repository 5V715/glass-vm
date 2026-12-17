package dev.silas.glassvm.vm

import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException
import kotlin.concurrent.thread

/** [bytes] is null when no import runs. */
data class ImportState(val installed: Boolean, val bytes: Long? = null, val error: String? = null)

/** Runs one import at a time. It belongs to the app, so it survives the activity. */
class ImageImport(private val image: GuestImage, private val resolver: ContentResolver, private val onInstalled: () -> Unit) {
    private val mutable = MutableStateFlow(ImportState(image.isInstalled))
    val state: StateFlow<ImportState> = mutable

    fun start(uri: Uri) {
        synchronized(this) {
            if (mutable.value.bytes != null) return
            mutable.value = ImportState(image.isInstalled, bytes = 0)
        }
        thread(name = "image-import") {
            val error = try {
                val input = resolver.openInputStream(uri) ?: throw IOException("the file cannot be opened")
                input.use { image.install(it) { bytes -> mutable.value = mutable.value.copy(bytes = bytes) } }
                onInstalled()
                null
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            mutable.value = ImportState(image.isInstalled, error = error)
        }
    }
}
