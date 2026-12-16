package dev.silas.glassvm.vm

import dev.silas.glassvm.avf.Avf
import dev.silas.glassvm.avf.GpuBackend
import dev.silas.glassvm.avf.RunningVm
import dev.silas.glassvm.avf.VmSpec
import dev.silas.glassvm.display.SharedFramebuffer
import dev.silas.glassvm.link.ControlLink
import dev.silas.glassvm.link.GuestInfo
import dev.silas.glassvm.link.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

sealed interface VmState {
    data class Off(val problem: String? = null) : VmState
    data class Booting(val gpu: GpuBackend) : VmState

    /** [guest] is null while the link to the guest is down. */
    data class Running(val gpu: GpuBackend, val guest: GuestInfo?) : VmState
    data object Stopping : VmState
}

data class DisplayMode(val width: Int, val height: Int, val fps: Int)

data class VmSettings(val graphics: GraphicsChoice, val memoryMib: Int, val keyboardLayout: String)

/** Owns the one VM. Every start runs on its own thread until the VM has ended. */
class VmController(private val avf: Avf, private val image: GuestImage) {
    private val mutableState = MutableStateFlow<VmState>(VmState.Off())
    val state: StateFlow<VmState> = mutableState

    private val mutableLog = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = mutableLog

    @Volatile
    private var link: ControlLink? = null

    @Volatile
    private var stopRequested = false

    /** The connected glasses. Linux only draws while there are any. */
    @Volatile
    private var displayMode: DisplayMode? = null

    /** The memory Linux draws into. Created with the first VM. */
    private val mutableFramebuffer = MutableStateFlow<SharedFramebuffer?>(null)
    val framebuffer: StateFlow<SharedFramebuffer?> = mutableFramebuffer

    /** Returns false if a VM is already active. [onEnd] runs when it is off again. */
    fun start(settings: VmSettings, onEnd: () -> Unit): Boolean {
        val backend = settings.graphics.backend
        synchronized(this) {
            if (mutableState.value !is VmState.Off) return false
            stopRequested = false
            mutableState.value = VmState.Booting(backend)
        }
        mutableLog.value = emptyList()
        thread(name = "vm") {
            var problem: String? = null
            try {
                problem = runUntilOff(settings, backend)
            } catch (e: Exception) {
                problem = e.message ?: e.toString()
            } finally {
                problem?.let(::log)
                mutableState.value = VmState.Off(problem)
                onEnd()
            }
        }
        return true
    }

    private fun runUntilOff(settings: VmSettings, first: GpuBackend): String? {
        var backend = first
        while (true) {
            log("starting with ${backend.param} graphics")
            mutableState.update { if (it == VmState.Stopping) it else VmState.Booting(backend) }
            var failure: String? = null
            val answered = try {
                runOnce(settings, backend)
            } catch (e: Exception) {
                failure = e.message ?: e.toString()
                log("start failed: $failure")
                false
            }
            if (stopRequested) return null
            val next = Fallback.after(settings.graphics, backend, answered)
                ?: return if (answered) null else failure ?: "The VM stopped before Linux was up. See the log."
            log("the VM did not come up with ${backend.param} graphics, trying ${next.param}")
            backend = next
        }
    }

    /** Runs the VM until it ends. Returns whether the guest ever answered. */
    private fun runOnce(settings: VmSettings, backend: GpuBackend): Boolean {
        val answered = AtomicBoolean()
        val memory = mutableFramebuffer.value ?: SharedFramebuffer.create().also { mutableFramebuffer.value = it }
        memory.reset()
        val running = avf.start(
            VmSpec(
                image.kernel, image.initrd, image.disk, settings.memoryMib, backend, settings.keyboardLayout,
                memory.descriptor, SharedFramebuffer.SIZE,
            ),
            ::log,
        )
        var control: ControlLink? = null
        try {
            // Both streams must be drained, or the VM blocks when their pipes are full.
            collect("console", running.consoleOutput())
            collect("crosvm", running.logOutput())
            control = ControlLink(running::connect, { guest ->
                if (guest != null) {
                    answered.set(true)
                    displayMode?.let(::sendDisplayMode)
                    log("Linux is up, renderer: ${guest.renderer}")
                }
                mutableState.update { if (it == VmState.Stopping) it else VmState.Running(backend, guest) }
            }, ::log)
            link = control
            control.start()
            while (running.isRunning && !stopRequested) Thread.sleep(POLL_MS)
            if (stopRequested) {
                control.send(Protocol.SHUTDOWN)
                val deadline = System.nanoTime() + SHUTDOWN_TIMEOUT_NS
                // Without a guest to ask there is nothing to wait for.
                while (answered.get() && running.isRunning && System.nanoTime() < deadline) Thread.sleep(POLL_MS)
                if (running.isRunning) log("Linux did not shut down in time, turning it off")
            }
        } finally {
            link = null
            control?.close()
            running.kill()
        }
        return answered.get()
    }

    fun stop() {
        synchronized(this) {
            if (mutableState.value is VmState.Off) return
            stopRequested = true
            mutableState.value = VmState.Stopping
        }
    }

    fun send(type: Int, payload: ByteArray): Boolean = link?.send(type, payload) ?: false

    /** Tells Linux about the glasses, now and whenever it (re)connects. Null when they are unplugged. */
    fun setDisplay(mode: DisplayMode?) {
        displayMode = mode
        if (mode == null) send(Protocol.STOP, ByteArray(0)) else sendDisplayMode(mode)
    }

    private fun sendDisplayMode(mode: DisplayMode) {
        send(Protocol.START, Protocol.start(mode.width, mode.height, mode.fps))
    }

    fun log(line: String) {
        android.util.Log.i("GlassVm", line)
        mutableLog.update { (it + line).takeLast(LOG_LINES) }
    }

    private fun collect(name: String, stream: InputStream) {
        thread(name = "vm-$name", isDaemon = true) {
            runCatching {
                stream.bufferedReader().forEachLine { line ->
                    val clean = line.replace(ANSI, "").filter { it >= ' ' || it == '\t' }.trimEnd()
                    if (clean.isNotEmpty()) log("$name: ${clean.take(400)}")
                }
            }
        }
    }

    private companion object {
        const val POLL_MS = 300L
        const val SHUTDOWN_TIMEOUT_NS = 30_000_000_000L
        const val LOG_LINES = 600
        val ANSI = Regex("\u001b\\[[0-9;?]*[A-Za-z]")
    }
}
