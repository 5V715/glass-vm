package dev.silas.glassvm.display

import android.view.Surface
import kotlin.concurrent.thread

/** Shows the VM's frames on [surface] until [close]. */
class Presenter(framebuffer: SharedFramebuffer, surface: Surface, onFailure: (String) -> Unit) : AutoCloseable {
    private val handle = NativeFramebuffer.create()
    private val worker = thread(name = "presenter", priority = Thread.MAX_PRIORITY) {
        val result = framebuffer.present(handle, surface)
        if (result != 0) onFailure("the glasses stopped accepting pictures (error $result)")
    }

    /** Frames shown so far. */
    val frames: Long get() = synchronized(this) { if (closed) 0 else NativeFramebuffer.frames(handle) }
    private var closed = false

    /** Returns once the surface is no longer used, as SurfaceHolder.Callback.surfaceDestroyed requires. */
    override fun close() = synchronized(this) {
        if (closed) return
        closed = true
        NativeFramebuffer.stop(handle)
        worker.join()
        NativeFramebuffer.destroy(handle)
    }
}
