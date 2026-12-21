package dev.silas.glassvm.vm

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Build
import android.system.Os
import android.system.OsConstants
import dev.silas.glassvm.audio.AudioDevices
import dev.silas.glassvm.audio.MicSource
import dev.silas.glassvm.audio.RecordInput
import dev.silas.glassvm.audio.TrackOutput
import dev.silas.glassvm.avf.Avf
import dev.silas.glassvm.avf.GpuBackend
import dev.silas.glassvm.avf.RunningVm
import dev.silas.glassvm.avf.VmSpec
import dev.silas.glassvm.display.SharedFramebuffer
import dev.silas.glassvm.files.AndroidTree
import dev.silas.glassvm.files.FileServer
import dev.silas.glassvm.link.AudioLink
import dev.silas.glassvm.link.ClipboardSync
import dev.silas.glassvm.link.FileLink
import dev.silas.glassvm.link.CancellableInput
import dev.silas.glassvm.link.ControlLink
import dev.silas.glassvm.link.GuestInfo
import dev.silas.glassvm.link.Protocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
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
class VmController(
    private val context: Context,
    private val avf: Avf,
    private val image: GuestImage,
    private val store: SettingsStore,
) {
    private val mutableState = MutableStateFlow<VmState>(VmState.Off())
    val state: StateFlow<VmState> = mutableState

    private val clipboardManager = context.getSystemService(ClipboardManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    /** Text copied on the phone goes to Linux and back. */
    private val clipboard = ClipboardSync({ send(Protocol.CLIPBOARD, it.encodeToByteArray()) }) { text ->
        mainHandler.post { clipboardManager.setPrimaryClip(ClipData.newPlainText("Linux", text)) }
    }

    @Volatile
    private var lastClipTime = -1L

    init {
        clipboardManager.addPrimaryClipChangedListener { checkPhoneClipboard() }
    }

    /**
     * Android lets only the app in focus read the clipboard, and says so each time with a message.
     * So it is read only when the clip is new, and also when the app gets the focus back.
     */
    fun checkPhoneClipboard(force: Boolean = false) {
        mainHandler.post {
            val description = clipboardManager.primaryClipDescription ?: return@post
            if (!force && description.timestamp == lastClipTime) return@post
            val clip = runCatching { clipboardManager.primaryClip }.getOrNull() ?: return@post
            lastClipTime = description.timestamp
            val text = if (clip.itemCount > 0) clip.getItemAt(0).coerceToText(context)?.toString() else null
            clipboard.fromPhone(text)
        }
    }

    private val mutableLog = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = mutableLog

    /** The phone's speakers and microphones, also for the settings. */
    val audioDevices = AudioDevices(context, ::log, { store.current.value.audioOutput }, { store.current.value.audioInput })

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
        val candidates = Fallback.candidates(settings.graphics, store.brokenGpuModes.value)
        val backend = candidates.first()
        synchronized(this) {
            if (mutableState.value !is VmState.Off) return false
            stopRequested = false
            forceOff = false
            mutableState.value = VmState.Booting(backend)
        }
        mutableLog.value = emptyList()
        audioDevices.logAgain()
        log(DEVICE)
        thread(name = "vm") {
            var problem: String? = null
            try {
                problem = runUntilOff(settings, candidates)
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

    private fun runUntilOff(settings: VmSettings, candidates: List<GpuBackend>): String? {
        var backend = candidates.first()
        while (true) {
            log("starting with ${backend.label} graphics")
            mutableState.update { if (it == VmState.Stopping) it else VmState.Booting(backend) }
            var failure: String? = null
            val startedAt = System.currentTimeMillis()
            val outcome = try {
                runOnce(settings, backend)
            } catch (e: Exception) {
                failure = e.message ?: e.toString()
                log("start failed: $failure")
                Outcome(answered = false, accelerated = false, clean = false, secondsUp = 0)
            }
            // Also after a normal end: Android logs there why GPU memory was refused, for example.
            Thread.sleep(SYSTEM_LOG_DELAY_MS)
            SystemLog.read(startedAt).forEach { log("system: $it") }
            if (stopRequested) return null

            val broken = Fallback.isBroken(backend, outcome)
            // An exception comes from the app or Android, and says nothing about the GPU mode.
            if (broken && failure == null && settings.graphics == GraphicsChoice.AUTO) store.markBroken(backend.name)
            val next = Fallback.next(candidates, backend, outcome)
            if (next == null) {
                return when {
                    failure != null -> failure
                    !outcome.answered -> "The VM stopped before Linux was up. See the log."
                    broken && !outcome.accelerated -> "No GPU mode worked. See the log."
                    broken -> "The GPU mode \"${backend.label}\" crashed. The next start tries another one."
                    else -> null
                }
            }
            log("${backend.label} does not work here, trying ${next.label}")
            backend = next
        }
    }

    /** Runs the VM until it ends, or until it is clear that Linux can't use the GPU mode. */
    private fun runOnce(settings: VmSettings, backend: GpuBackend): Outcome {
        val guestInfo = AtomicReference<GuestInfo>()
        val answeredAt = AtomicLong()
        // The first answer decides. Later ones may come from a desktop that restarted in software.
        fun rejected() = backend.isGpu && guestInfo.get()?.accelerated == false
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
        val audio = AudioLink(
            { guestInfo.get() != null && !rejected() }, running::connect, { TrackOutput(audioDevices::output, ::log) }, ::log,
            ::openMic,
        )
        val files = FileLink({ guestInfo.get() != null && !rejected() }, running::connect, ::fileServer, ::log)
        val collectors = mutableListOf<CancellableInput>()
        try {
            // Both streams must be drained, or the VM blocks when their pipes are full.
            collect("console", running.consoleOutput(), collectors)
            collect("crosvm", running.logOutput(), collectors)
            control = ControlLink(running::connect, { guest ->
                if (guest != null) {
                    if (guestInfo.compareAndSet(null, guest)) answeredAt.set(System.nanoTime())
                    if (!rejected()) displayMode?.let(::sendDisplayMode)
                    log("Linux is up, renderer: ${guest.renderer}, image ${guest.version}")
                    if (guest.isOld) log("The Linux image is older than the app. Import the one that came with it.")
                    clipboard.reset()
                    checkPhoneClipboard(force = true)
                }
                mutableState.update {
                    val active = it is VmState.Booting || it is VmState.Running
                    if (active && !rejected()) VmState.Running(backend, guest) else it
                }
            }, ::log, clipboard::fromLinux)
            link = control
            control.start()
            devices.start()
            audio.start()
            files.start()
            while (running.isRunning && !stopRequested && !rejected()) Thread.sleep(POLL_MS)
            if (stopRequested || rejected()) {
                // Cutting the power can damage the file system. So a guest that is still booting or
                // reconnecting gets the time too, and the request is repeated until it arrives.
                val deadline = System.nanoTime() + SHUTDOWN_TIMEOUT_NS
                while (running.isRunning && !forceOff && System.nanoTime() < deadline) {
                    control.send(Protocol.SHUTDOWN)
                    Thread.sleep(POLL_MS)
                }
                if (running.isRunning) log(if (forceOff) "turned off" else "Linux did not shut down in time, turning it off")
            }
            val up = guestInfo.get()
            return Outcome(
                answered = up != null,
                accelerated = up?.accelerated == true,
                clean = running.isRunning || running.endedCleanly(),
                secondsUp = if (up == null) 0 else (System.nanoTime() - answeredAt.get()) / 1_000_000_000,
            )
        } finally {
            link = null
            control?.close()
            audio.close()
            files.close()
            devices.close()
            running.kill()
            collectors.forEach { it.cancel() }
        }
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
                    if (clean.isNotEmpty() && "cpufreq" !in clean) log("$name: ${clean.take(500)}")
                }
            }
        }
    }

    /** The microphone for a program in Linux, or null with the reason in the log. */
    private fun openMic(): MicSource? {
        if (store.current.value.audioInput == AudioDevices.OFF) {
            log("a program in Linux wants the microphone, which is off in the settings")
            return null
        }
        val allowed = context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!allowed) {
            log("a program in Linux wants the microphone; allow Glass VM to use it in Android's settings")
            return null
        }
        return try {
            RecordInput(audioDevices.input(), ::log)
        } catch (e: Exception) {
            log("no microphone: ${e.message ?: e}")
            null
        }
    }

    private var sharedServer: Pair<String, FileServer>? = null

    /** The server for the folder chosen in the settings, made again when the choice changes. */
    private fun fileServer(): FileServer? {
        val folder = store.current.value.sharedFolder ?: return null
        sharedServer?.let { (uri, server) -> if (uri == folder) return server }
        return FileServer(AndroidTree(context.contentResolver, android.net.Uri.parse(folder))).also { sharedServer = folder to it }
    }

    private companion object {
        const val POLL_MS = 300L

        /** Crash reports reach the system log a moment after the process has died. */
        const val SYSTEM_LOG_DELAY_MS = 1000L
        val DEVICE = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${Build.DISPLAY}, " +
            "${Os.sysconf(OsConstants._SC_PAGESIZE) / 1024} KB pages"
        const val SHUTDOWN_TIMEOUT_NS = 30_000_000_000L
        const val LOG_LINES = 5000
        val ANSI = Regex("\u001b\\[[0-9;?]*[A-Za-z]")
    }
}
