package dev.silas.glassvm.input

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.hardware.input.InputManager
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.HapticFeedbackConstants
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/** Draws the pad and feeds [TouchpadGestures]. */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class TouchpadView(context: Context, private val gestures: TouchpadGestures) : View(context) {
    private val density = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x4080D8E0
        strokeWidth = density
    }
    private val longPress = Runnable {
        if (gestures.longPress()) performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    override fun onDraw(canvas: Canvas) {
        val x = width - STRIP_DP * density
        canvas.drawLine(x, 16 * density, x, height - 16 * density, line)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val time = event.eventTime
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent.requestDisallowInterceptTouchEvent(true)
                gestures.down(event.x / density, event.y / density, event.x > width - STRIP_DP * density, time)
                postDelayed(longPress, TouchpadGestures.LONG_PRESS_MS)
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                removeCallbacks(longPress)
                val lifted = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
                val (x, y) = center(event, lifted)
                gestures.fingersChanged(event.pointerCount - if (lifted >= 0) 1 else 0, x, y)
            }
            MotionEvent.ACTION_MOVE -> center(event, -1).let { (x, y) -> gestures.move(x, y) }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                gestures.up(time)
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                gestures.cancel()
            }
        }
        return true
    }

    private fun center(event: MotionEvent, without: Int): Pair<Float, Float> {
        val fingers = (0 until event.pointerCount).filter { it != without }
        return Pair(
            fingers.map { event.getX(it) }.average().toFloat() / density,
            fingers.map { event.getY(it) }.average().toFloat() / density,
        )
    }

    private companion object {
        const val STRIP_DP = 44f
    }
}

/** Invisible view that holds the pointer capture of a physical mouse. */
class CaptureView(context: Context) : View(context) {
    var onMouse: (MotionEvent) -> Unit = {}
    var onCaptureChanged: (Boolean) -> Unit = {}

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    fun startCapture() {
        requestFocus()
        requestPointerCapture()
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        onMouse(event)
        return true
    }

    override fun onPointerCaptureChange(hasCapture: Boolean) {
        super.onPointerCaptureChange(hasCapture)
        onCaptureChanged(hasCapture)
    }
}

/** Forwards a captured mouse, including movement that Android batched between two frames. */
class CapturedMouse(private val pointer: Pointer, private val sensitivity: () -> Float) {
    private val held = mutableSetOf<MouseButton>()

    fun handle(event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_HOVER_MOVE -> {
                if (!event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)) return
                var dx = event.x
                var dy = event.y
                for (i in 0 until event.historySize) {
                    dx += event.getHistoricalX(i)
                    dy += event.getHistoricalY(i)
                }
                pointer.move(dx * sensitivity(), dy * sensitivity())
            }
            MotionEvent.ACTION_BUTTON_PRESS -> button(event.actionButton)?.let {
                held += it
                pointer.button(it, true)
            }
            MotionEvent.ACTION_BUTTON_RELEASE -> button(event.actionButton)?.let {
                held -= it
                pointer.button(it, false)
            }
            MotionEvent.ACTION_SCROLL ->
                pointer.scroll(event.getAxisValue(MotionEvent.AXIS_VSCROLL), event.getAxisValue(MotionEvent.AXIS_HSCROLL))
        }
    }

    fun releaseAll() {
        held.forEach { pointer.button(it, false) }
        held.clear()
    }

    private fun button(android: Int) = when (android) {
        MotionEvent.BUTTON_PRIMARY -> MouseButton.LEFT
        MotionEvent.BUTTON_SECONDARY -> MouseButton.RIGHT
        MotionEvent.BUTTON_TERTIARY -> MouseButton.MIDDLE
        MotionEvent.BUTTON_BACK -> MouseButton.BACK
        MotionEvent.BUTTON_FORWARD -> MouseButton.FORWARD
        else -> null
    }
}

/**
 * Invisible editor that opens the soft keyboard and passes on what it types. Suggestions are off,
 * so most keyboards commit characters directly; composed text is compared with what was sent.
 */
@SuppressLint("ViewConstructor")
class KeyboardSinkView(context: Context, private val keyboard: Keyboard) : View(context) {
    /** Android sends a captured mouse to the focused view, which is this one while typing. */
    var onMouse: (MotionEvent) -> Unit = {}

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        onMouse(event)
        return true
    }

    fun showKeyboard() {
        requestFocus()
        context.getSystemService(InputMethodManager::class.java).showSoftInput(this, 0)
    }

    override fun onCheckIsTextEditor() = true

    override fun onCreateInputConnection(attributes: EditorInfo): InputConnection {
        attributes.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        attributes.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN or
            EditorInfo.IME_ACTION_NONE
        return Connection()
    }

    private inner class Connection : BaseInputConnection(this@KeyboardSinkView, false) {
        private var composing = ""

        private fun replaceComposing(text: String) {
            val common = composing.commonPrefixWith(text).length
            repeat(composing.length - common) { keyboard.press(Key.BACKSPACE) }
            keyboard.text(text.substring(common))
            composing = text
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            replaceComposing(text.toString())
            composing = ""
            return true
        }

        override fun setComposingText(text: CharSequence, newCursorPosition: Int): Boolean {
            replaceComposing(text.toString())
            return true
        }

        override fun finishComposingText(): Boolean {
            composing = ""
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            repeat(beforeLength) { keyboard.press(Key.BACKSPACE) }
            repeat(afterLength) { keyboard.press(Key.DELETE) }
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action != KeyEvent.ACTION_DOWN) return true
            when (event.keyCode) {
                KeyEvent.KEYCODE_DEL -> keyboard.press(Key.BACKSPACE)
                KeyEvent.KEYCODE_FORWARD_DEL -> keyboard.press(Key.DELETE)
                KeyEvent.KEYCODE_ENTER -> keyboard.press(Key.ENTER)
                KeyEvent.KEYCODE_TAB -> keyboard.press(Key.TAB)
                KeyEvent.KEYCODE_DPAD_LEFT -> keyboard.press(Key.LEFT)
                KeyEvent.KEYCODE_DPAD_RIGHT -> keyboard.press(Key.RIGHT)
                KeyEvent.KEYCODE_DPAD_UP -> keyboard.press(Key.UP)
                KeyEvent.KEYCODE_DPAD_DOWN -> keyboard.press(Key.DOWN)
                else -> event.unicodeChar.takeIf { it > 0 }?.let { keyboard.text(String(Character.toChars(it))) }
            }
            return true
        }

        override fun performEditorAction(actionCode: Int): Boolean {
            keyboard.press(Key.ENTER)
            return true
        }
    }
}

/** Calls [onChanged] with whether an external mouse is connected. */
class MouseMonitor(context: Context, private val onChanged: (Boolean) -> Unit) : InputManager.InputDeviceListener {
    private val manager = context.getSystemService(InputManager::class.java)

    fun start() {
        manager.registerInputDeviceListener(this, Handler(Looper.getMainLooper()))
        refresh()
    }

    fun stop() = manager.unregisterInputDeviceListener(this)

    override fun onInputDeviceAdded(deviceId: Int) = refresh()
    override fun onInputDeviceRemoved(deviceId: Int) = refresh()
    override fun onInputDeviceChanged(deviceId: Int) = refresh()

    private fun refresh() = onChanged(
        manager.inputDeviceIds.any { id ->
            manager.getInputDevice(id)?.let { !it.isVirtual && it.isExternal && it.supportsSource(InputDevice.SOURCE_MOUSE) } == true
        },
    )
}
