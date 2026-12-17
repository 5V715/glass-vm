package dev.silas.glassvm.vm

import dev.silas.glassvm.avf.GpuBackend

/** [backends] are tried in this order. */
enum class GraphicsChoice(val label: String, val detail: String, val backends: List<GpuBackend>) {
    AUTO("Automatic", "Finds a GPU mode that works and remembers it", GpuBackend.entries),
    VIRGL_ONLY("VirGL", "OpenGL on the phone's GPU. Not on Pixel 9a", listOf(GpuBackend.VIRGL)),
    GFXSTREAM_ONLY(
        "gfxstream", "Vulkan on the phone's GPU. Tries every mode, each time",
        GpuBackend.entries.filter { it.crosvmName == "gfxstream" },
    ),
    SOFTWARE_ONLY("Software", "Works without the GPU, but is slow", listOf(GpuBackend.SOFTWARE, GpuBackend.MINIMAL)),
}

/** How one run of the VM went. [secondsUp] counts from the moment Linux answered. */
data class Outcome(val answered: Boolean, val accelerated: Boolean, val clean: Boolean, val secondsUp: Long)

object Fallback {
    /** A GPU mode that crashes later than this has been in use, so the VM is not restarted unasked. */
    private const val TRIAL_SECONDS = 60L

    /** Leaves out the GPU modes that are known not to work. Software is always left. */
    fun candidates(choice: GraphicsChoice, broken: Set<String>): List<GpuBackend> =
        choice.backends.filter { choice != GraphicsChoice.AUTO || !it.isGpu || it.name !in broken }

    /** A GPU mode has to start, really use the GPU, and not take the VM down. */
    fun isBroken(used: GpuBackend, outcome: Outcome): Boolean =
        used.isGpu && !(outcome.answered && outcome.accelerated && outcome.clean)

    /** What to try next, or null if the VM should stay off. */
    fun next(candidates: List<GpuBackend>, used: GpuBackend, outcome: Outcome): GpuBackend? {
        val failed = if (used.isGpu) isBroken(used, outcome) else !outcome.answered
        val inUse = outcome.answered && (outcome.accelerated || !used.isGpu) && outcome.secondsUp >= TRIAL_SECONDS
        return if (failed && !inUse) candidates.getOrNull(candidates.indexOf(used) + 1) else null
    }
}
