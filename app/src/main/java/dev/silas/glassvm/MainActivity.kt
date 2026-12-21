package dev.silas.glassvm

import android.Manifest
import android.annotation.SuppressLint
import android.hardware.display.DisplayManager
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
import kotlin.math.roundToInt

/** What the screen shows besides the VM's own state. */
class UiState {
    var checks by mutableStateOf<List<SetupCheck>>(emptyList())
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
    private val displayHandler = Handler(Looper.getMainLooper())
    private val retryGlasses = Runnable(::refreshGlasses)
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshGlasses()
        override fun onDisplayRemoved(displayId: Int) = refreshGlasses()
        override fun onDisplayChanged(displayId: Int) = refreshGlasses()
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        // The VM may have been started from the notification or another window meanwhile.
        if (uri != null && vm.state.value is VmState.Off) glassVm.imports.start(uri)
    }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@registerForActivityResult
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        contentResolver.takePersistableUriPermission(uri, flags)
        val old = glassVm.settings.current.value.sharedFolder
        glassVm.settings.update { copy(sharedFolder = uri.toString()) }
        if (old != null && old != uri.toString()) releaseFolder(old)
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        startVm()
    }
    private val askMicrophone = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        askedMicrophone = true
        startVm()
    }
    private val askMicrophoneOnly = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** When a microphone is chosen in the settings. */
    fun askForMicrophone() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            askMicrophoneOnly.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private var askedNotifications = false
    private var askedMicrophone = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { GlassVmScreen(this) }
        getSystemService(android.hardware.input.InputManager::class.java).registerInputDeviceListener(controllerListener, null)

        captureView = CaptureView(this).apply {
            onMouse = mouse::handle
            onCaptureChanged = { captured ->
                ui.mouseCaptured = captured
                if (!captured) mouse.releaseAll()
            }
        }
        keyboardSink = KeyboardSinkView(this, keyboard).apply { onMouse = mouse::handle }
        keyboard.onStickyChanged = { ui.sticky = it }
        addContentView(captureView, ViewGroup.LayoutParams(1, 1))
        addContentView(keyboardSink, ViewGroup.LayoutParams(1, 1))

        mouseMonitor.start()
        displays.registerDisplayListener(displayListener, displayHandler)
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
        getSystemService(android.hardware.input.InputManager::class.java).unregisterInputDeviceListener(controllerListener)
        mouseMonitor.stop()
        displays.unregisterDisplayListener(displayListener)
        displayHandler.removeCallbacks(retryGlasses)
        closePresentation()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Something may have been copied in another app meanwhile.
        if (hasFocus) vm.checkPhoneClipboard()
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
        lifecycleScope.launch {
            ui.checks = withContext(Dispatchers.IO) { Setup.check(this@MainActivity, glassVm.avf) }
        }
    }

    /** Asks once per app start for what is missing, then starts whatever the answers were. */
    fun startVm() {
        val granted = android.content.pm.PackageManager.PERMISSION_GRANTED
        val wantsMic = glassVm.settings.current.value.audioInput != dev.silas.glassvm.audio.AudioDevices.OFF
        when {
            !askedNotifications && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != granted -> {
                askedNotifications = true
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            wantsMic && !askedMicrophone && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != granted -> {
                askedMicrophone = true
                askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
            }
            else -> VmService.start(this)
        }
    }

    fun chooseFolder() = pickFolder.launch(null)

    fun stopSharing() {
        val old = glassVm.settings.current.value.sharedFolder ?: return
        glassVm.settings.update { copy(sharedFolder = null) }
        releaseFolder(old)
    }

    private fun releaseFolder(uri: String) {
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { contentResolver.releasePersistableUriPermission(android.net.Uri.parse(uri), flags) }
    }

    fun chooseImage() = pickImage.launch(arrayOf("application/zip", "application/octet-stream"))

    // ------------------------------------------------------------ glasses

    /** The window stays open as long as the glasses do. Only its content follows the VM. */
    private fun refreshGlasses() {
        displayHandler.removeCallbacks(retryGlasses)
        val display = displays.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).firstOrNull()
        val mode = display?.let(::modeOf)
        if (presentation?.display?.displayId != display?.displayId || presentation?.isShowing == false) closePresentation()
        if (presentation == null && display != null) {
            val window = GlassesPresentation(this, display) { vm.log("display: $it") }
            try {
                window.show()
                presentation = window
            } catch (e: WindowManager.InvalidDisplayException) {
                // Android announces a display before every part of it accepts windows.
                vm.log("display: the glasses are not ready yet, trying again (${e.message})")
                displayHandler.postDelayed(retryGlasses, GLASSES_RETRY_MS)
            }
        }
        // Without a VM the glasses stay black instead of showing its last picture.
        presentation?.setFramebuffer(vm.framebuffer.value.takeIf { vm.state.value !is VmState.Off })

        val connected = mode.takeIf { presentation != null }
        ui.glasses = connected?.let { "${display?.name} · ${it.width} × ${it.height} · ${it.fps} Hz" }
        if (connected != shownMode) {
            shownMode = connected
            vm.setDisplay(connected)
        }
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

    private val gamepads = dev.silas.glassvm.input.Gamepads { pad, events ->
        vm.send(Protocol.GAMEPAD, Protocol.gamepad(pad, events))
    }

    private val controllerListener = object : android.hardware.input.InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = Unit
        override fun onInputDeviceChanged(deviceId: Int) = Unit
        override fun onInputDeviceRemoved(deviceId: Int) = gamepads.removed(deviceId)
    }

    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean =
        gamepads.motion(event) || super.dispatchGenericMotionEvent(event)

    @SuppressLint("RestrictedApi") // a false alarm: this overrides the public Activity method
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (gamepads.key(event)) return true
        val physical = event.device?.let { !it.isVirtual && it.isExternal } == true
        if (!physical || event.scanCode == 0 || event.isSystem) return super.dispatchKeyEvent(event)
        if (event.keyCode == KeyEvent.KEYCODE_CTRL_RIGHT && ui.mouseCaptured) {
            if (event.action == KeyEvent.ACTION_UP) releaseMouse()
            return true
        }
        keyboard.physical(event.scanCode, event.action == KeyEvent.ACTION_DOWN)
        return true
    }

    private companion object {
        const val GLASSES_RETRY_MS = 1000L
    }
}
