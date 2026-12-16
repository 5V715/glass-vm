package dev.silas.glassvm.vm

import dev.silas.glassvm.avf.GpuBackend

enum class GraphicsChoice(val label: String, val detail: String) {
    AUTO("Automatic", "VirGL, or software if the VM can't start with it"),
    VIRGL("VirGL", "OpenGL on the phone's GPU"),
    GFXSTREAM("gfxstream", "Experimental. Hung on some Mali phones"),
    SOFTWARE("Software", "Slow, for troubleshooting"),
    ;

    val backend: GpuBackend
        get() = when (this) {
            AUTO, VIRGL -> GpuBackend.VIRGL
            GFXSTREAM -> GpuBackend.GFXSTREAM
            SOFTWARE -> GpuBackend.SOFTWARE
        }
}

object Fallback {
    /**
     * Some phones' VM monitor exits at once when asked for VirGL. Returns the backend to retry
     * with after the VM ended by itself, or null to report the failure.
     */
    fun after(choice: GraphicsChoice, used: GpuBackend, guestAnswered: Boolean): GpuBackend? =
        GpuBackend.SOFTWARE.takeIf { choice == GraphicsChoice.AUTO && used != GpuBackend.SOFTWARE && !guestAnswered }
}
