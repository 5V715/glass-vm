package dev.silas.glassvm.vm

import android.os.Build
import android.system.Os
import android.system.OsConstants
import dev.silas.glassvm.avf.Avf
import dev.silas.glassvm.avf.GpuBackend
import dev.silas.glassvm.avf.RunningVm
import dev.silas.glassvm.avf.VmSpec
import dev.silas.glassvm.display.SharedFramebuffer
import dev.silas.glassvm.link.CancellableInput
import dev.silas.glassvm.link.ControlLink
import dev.silas.glassvm.link.GuestInfo
import dev.silas.glassvm.link.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.FileInputStream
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

    @Volatile
    private var forceOff = false

    /** The connected glasses. Linux only draws while there are any. */
    @Volatile
    private var displayMode: DisplayMode? = null

    /** The memory Linux draws into. Created with the first VM. */
    private val mutableFramebuffer = MutableStateFlow<SharedFramebuffer?>(null)
    val framebuffer: StateFlow<SharedFramebuffer?> = mutableFramebuffer

    /** Returns false if a VM is already active. [onEnd] runs when it is off again. */
    fun start(settings: VmSettings, onEnd: () -> Unit): Boolean {
        val backend = settings.graphics.backends.first()
        synchronized(this) {
            if (mutableState.value !is VmState.Off) return false
            stopRequested = false
            forceOff = false
            mutableState.value = VmState.Booting(backend)
        }
        mutableLog.value = emptyList()
        log(DEVICE)
        thread(name = "vm") {
            var problem: String? = null
            try {
                problem = runUntilOff(settings, backend)
            } catch (e: Exception) {
                problem = e.message ?: e.toString()
            } finally {
                problem?.let(::log)
                synchronized(this) { mutableState.value = VmState.Off(problem) }
                onEnd()
            }
        }
        return true
    }

    private fun runUntilOff(settings: VmSettings, first: GpuBackend): String? {
        var backend = first
        while (true) {
            log("starting with ${backend.label} graphics")
            mutableState.update { if (it == VmState.Stopping) it else VmState.Booting(backend) }
            var failure: String? = null
            val startedAt = System.currentTimeMillis()
            val answered = try {
                runOnce(settings, backend)
            } catch (e: Exception) {
                failure = e.message ?: e.toString()
                log("start failed: $failure")
                false
            }
            if (stopRequested) return null
            if (!answered) {
                Thread.sleep(SYSTEM_LOG_DELAY_MS)
                SystemLog.read(startedAt).forEach { log("system: $it") }
            }
            val next = Fallback.after(settings.graphics, backend, answered)
                ?: return if (answered) null else failure ?: "The VM stopped before Linux was up. See the log."
            log("the VM did not come up with ${backend.label} graphics, trying ${next.label}")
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
        val collectors = mutableListOf<CancellableInput>()
        try {
            // Both streams must be drained, or the VM blocks when their pipes are full.
            collect("console", running.consoleOutput(), collectors)
            collect("crosvm", running.logOutput(), collectors)
            control = ControlLink(running::connect, { guest ->
                if (guest != null) {
                    answered.set(true)
                    displayMode?.let(::sendDisplayMode)
                    log("Linux is up, renderer: ${guest.renderer}")
                }
                mutableState.update {
                    if (it is VmState.Booting || it is VmState.Running) VmState.Running(backend, guest) else it
                }
            }, ::log)
            link = control
            control.start()
            while (running.isRunning && !stopRequested) Thread.sleep(POLL_MS)
            if (stopRequested) {
                // Cutting the power can damage the file system. So a guest that is still booting or
                // reconnecting gets the time too, and the request is repeated until it arrives.
                val deadline = System.nanoTime() + SHUTDOWN_TIMEOUT_NS
                while (running.isRunning && !forceOff && System.nanoTime() < deadline) {
                    control.send(Protocol.SHUTDOWN)
                    Thread.sleep(POLL_MS)
                }
                if (running.isRunning) log(if (forceOff) "turned off" else "Linux did not shut down in time, turning it off")
            }
        } finally {
            link = null
            control?.close()
            running.kill()
            collectors.forEach { it.cancel() }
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

    /** Like pulling the plug, for when Linux hangs while it shuts down. */
    fun forceOff() {
        forceOff = true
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

    /** AVF keeps the writing ends of these pipes open in this process, so they never end by themselves. */
    private fun collect(name: String, stream: FileInputStream, collectors: MutableList<CancellableInput>) {
        val input = CancellableInput(stream.fd).also { collectors += it }
        thread(name = "vm-$name", isDaemon = true) {
            runCatching {
                input.bufferedReader().forEachLine { line ->
                    val clean = line.replace(ANSI, "").filter { it >= ' ' || it == '\t' }.trimEnd()
                    if (clean.isNotEmpty()) log("$name: ${clean.take(400)}")
                }
            }
        }
    }

    private companion object {
        const val POLL_MS = 300L

        /** Crash reports reach the system log a moment after the process has died. */
        const val SYSTEM_LOG_DELAY_MS = 1000L
        val DEVICE = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${Build.DISPLAY}, " +
            "${Os.sysconf(OsConstants._SC_PAGESIZE) / 1024} KB pages"
        const val SHUTDOWN_TIMEOUT_NS = 30_000_000_000L
        const val LOG_LINES = 2000
        val ANSI = Regex("\u001b\\[[0-9;?]*[A-Za-z]")
    }
}
