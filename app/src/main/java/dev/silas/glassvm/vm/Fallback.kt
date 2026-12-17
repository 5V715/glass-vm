package dev.silas.glassvm.vm

import dev.silas.glassvm.avf.GpuBackend
import dev.silas.glassvm.avf.GpuBackend.GFXSTREAM
import dev.silas.glassvm.avf.GpuBackend.GFXSTREAM_GLES
import dev.silas.glassvm.avf.GpuBackend.MINIMAL
import dev.silas.glassvm.avf.GpuBackend.SOFTWARE
import dev.silas.glassvm.avf.GpuBackend.VIRGL

/** [backends] are tried in this order until Linux answers. */
enum class GraphicsChoice(val label: String, val detail: String, val backends: List<GpuBackend>) {
    AUTO("Automatic", "Tries VirGL, gfxstream, then software", listOf(VIRGL, GFXSTREAM, GFXSTREAM_GLES, SOFTWARE, MINIMAL)),
    VIRGL_ONLY("VirGL", "OpenGL on the phone's GPU. Not on Pixel 9a", listOf(VIRGL)),
    GFXSTREAM_ONLY("gfxstream", "Vulkan on the phone's GPU. Experimental", listOf(GFXSTREAM, GFXSTREAM_GLES)),
    SOFTWARE_ONLY("Software", "Works without the GPU, but is slow", listOf(SOFTWARE, MINIMAL)),
}

object Fallback {
    /**
     * Phones differ in what their VM monitor was built with, and it exits at once when it can't do
     * something. Returns what to try after the VM ended by itself, or null to report the failure.
     */
    fun after(choice: GraphicsChoice, used: GpuBackend, guestAnswered: Boolean): GpuBackend? =
        if (guestAnswered) null else choice.backends.getOrNull(choice.backends.indexOf(used) + 1)
}
