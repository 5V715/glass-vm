package dev.silas.glassvm

import android.Manifest
import android.annotation.SuppressLint
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import dev.silas.glassvm.avf.Setup
import dev.silas.glassvm.avf.SetupCheck
import dev.silas.glassvm.display.GlassesPresentation
import dev.silas.glassvm.display.SharedFramebuffer
import dev.silas.glassvm.input.CaptureView
import dev.silas.glassvm.input.CapturedMouse
import dev.silas.glassvm.input.Key
import dev.silas.glassvm.input.Keyboard
import dev.silas.glassvm.input.KeyboardSinkView
import dev.silas.glassvm.input.MouseMonitor
import dev.silas.glassvm.input.Pointer
import dev.silas.glassvm.input.TouchpadGestures
import dev.silas.glassvm.link.InputEvent
import dev.silas.glassvm.link.Protocol
import dev.silas.glassvm.ui.GlassVmScreen
import dev.silas.glassvm.vm.DisplayMode
import dev.silas.glassvm.vm.VmService
import dev.silas.glassvm.vm.VmState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

/** What the screen shows besides the VM's own state. */
class UiState {
    var checks by mutableStateOf<List<SetupCheck>>(emptyList())
    var imageInstalled by mutableStateOf(false)
    var importing by mutableStateOf<Long?>(null)
    var importError by mutableStateOf<String?>(null)
    var glasses by mutableStateOf<String?>(null)
    var framesPerSecond by mutableLongStateOf(0)
    var mouseConnected by mutableStateOf(false)
    var mouseCaptured by mutableStateOf(false)
    var sticky by mutableStateOf<Set<Key>>(emptySet())
}

class MainActivity : ComponentActivity() {
    val ui = UiState()
    private val vm by lazy { glassVm.vm }
    private val settings by lazy { glassVm.settings }

    private val pointer = Pointer(::sendInput)
    val gestures by lazy { TouchpadGestures(pointer) { settings.current.value.touchSensitivity } }
    private val mouse by lazy { CapturedMouse(pointer) { settings.current.value.mouseSensitivity } }
    val keyboard by lazy {
        Keyboard(::sendInput, { vm.send(Protocol.TEXT, it.encodeToByteArray()) }, { settings.current.value.layout })
    }
    private lateinit var captureView: CaptureView
    private lateinit var keyboardSink: KeyboardSinkView
    private val mouseMonitor by lazy { MouseMonitor(this) { ui.mouseConnected = it } }

    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var presentation: GlassesPresentation? = null
    private var shownMode: DisplayMode? = null
    private var shownFramebuffer: SharedFramebuffer? = null
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshGlasses()
        override fun onDisplayRemoved(displayId: Int) = refreshGlasses()
        override fun onDisplayChanged(displayId: Int) = refreshGlasses()
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(::importImage) }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        VmService.start(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { GlassVmScreen(this) }

        captureView = CaptureView(this).apply {
            onMouse = mouse::handle
            onCaptureChanged = { captured ->
                ui.mouseCaptured = captured
                if (!captured) mouse.releaseAll()
            }
        }
        keyboardSink = KeyboardSinkView(this, keyboard)
        keyboard.onStickyChanged = { ui.sticky = it }
        addContentView(captureView, ViewGroup.LayoutParams(1, 1))
        addContentView(keyboardSink, ViewGroup.LayoutParams(1, 1))

        mouseMonitor.start()
        displays.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
        refreshGlasses()
        lifecycleScope.launch { vm.framebuffer.collect { refreshGlasses() } }
        lifecycleScope.launch { vm.state.collect { refreshGlasses() } }
        lifecycleScope.launch { countFrames() }
    }

    override fun onResume() {
        super.onResume()
        refreshSetup()
    }

    override fun onDestroy() {
        mouseMonitor.stop()
        displays.unregisterDisplayListener(displayListener)
        closePresentation()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Keys that go up while another window has focus are never reported here.
        if (!hasFocus) {
            keyboard.releaseAll()
            mouse.releaseAll()
        }
    }

    private fun sendInput(events: List<InputEvent>) {
        vm.send(Protocol.INPUT, Protocol.input(events))
    }

    // ------------------------------------------------------------ setup and VM

    fun refreshSetup() {
        ui.imageInstalled = glassVm.image.isInstalled
        lifecycleScope.launch {
            ui.checks = withContext(Dispatchers.IO) { Setup.check(this@MainActivity, glassVm.avf) }
        }
    }

    fun startVm() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            VmService.start(this)
        } else {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun chooseImage() = pickImage.launch(arrayOf("application/zip", "application/octet-stream"))

    private fun importImage(uri: Uri) {
        if (ui.importing != null) return
        ui.importing = 0
        ui.importError = null
        // Not tied to the activity, so that closing the app does not cut the import short.
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            val error = try {
                val input = contentResolver.openInputStream(uri) ?: throw IOException("the file cannot be opened")
                input.use { glassVm.image.install(it) { bytes -> ui.importing = bytes } }
                null
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            withContext(Dispatchers.Main) {
                ui.importing = null
                ui.importError = error
                ui.imageInstalled = glassVm.image.isInstalled
            }
        }
    }

    val deviceName: String get() = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}, ${Build.DISPLAY}"

    // ------------------------------------------------------------ glasses

    private fun refreshGlasses() {
        val display = displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull()
        val mode = display?.let(::modeOf)
        // Without a VM the glasses stay black instead of showing its last picture.
        val framebuffer = vm.framebuffer.value.takeIf { vm.state.value !is VmState.Off }
        val unchanged = presentation != null && presentation?.display?.displayId == display?.displayId &&
            mode == shownMode && framebuffer === shownFramebuffer
        if (unchanged) return

        closePresentation()
        if (display != null && mode != null) {
            val window = GlassesPresentation(this, display, framebuffer) { vm.log("display: $it") }
            try {
                window.show()
                presentation = window
            } catch (e: WindowManager.InvalidDisplayException) {
                vm.log("display: the glasses disappeared (${e.message})")
            }
        }
        val connected = mode.takeIf { presentation != null }
        shownMode = connected
        shownFramebuffer = framebuffer
        ui.glasses = connected?.let { "${display?.name} · ${it.width} × ${it.height} · ${it.fps} Hz" }
        vm.setDisplay(connected)
    }

    private fun modeOf(display: Display): DisplayMode = display.mode.let {
        // Linux display modes need even sizes.
        DisplayMode(
            it.physicalWidth.coerceIn(320, 3840) and 1.inv(),
            it.physicalHeight.coerceIn(240, 2160) and 1.inv(),
            it.refreshRate.roundToInt().coerceIn(24, 240),
        )
    }

    private fun closePresentation() {
        presentation?.dismiss()
        presentation = null
    }

    private suspend fun countFrames() {
        var last = 0L
        while (true) {
            delay(1000)
            val frames = presentation?.frames ?: 0
            ui.framesPerSecond = (frames - last).coerceAtLeast(0)
            last = frames
        }
    }

    // ------------------------------------------------------------ mouse and keyboard

    fun captureMouse() = captureView.startCapture()

    fun releaseMouse() = captureView.releasePointerCapture()

    fun showKeyboard() = keyboardSink.showKeyboard()

    @SuppressLint("RestrictedApi") // a false alarm: this overrides the public Activity method
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val physical = event.device?.let { !it.isVirtual && it.isExternal } == true
        if (!physical || event.scanCode == 0 || event.isSystem) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_CTRL_RIGHT && ui.mouseCaptured) {
            if (event.action == KeyEvent.ACTION_UP) releaseMouse()
            return true
        }
        keyboard.physical(event.scanCode, event.action == KeyEvent.ACTION_DOWN)
        return true
    }
}
