package dev.silas.glassvm.input

import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import dev.silas.glassvm.link.InputEvent
import dev.silas.glassvm.link.InputEvent.Companion.EV_ABS
import dev.silas.glassvm.link.InputEvent.Companion.EV_KEY
import kotlin.math.roundToInt

/**
 * One controller as Linux sees it: an Xbox 360 pad, which games and browsers know how to read.
 * Android has already turned the controller's own codes into its standard buttons and axes.
 */
class PadState {
    private val axes = IntArray(AXES.size)

    /** The events for a button, or null for a key that is not a controller button. */
    fun key(keyCode: Int, down: Boolean): List<InputEvent>? {
        BUTTONS[keyCode]?.let { return listOf(InputEvent(EV_KEY, it, if (down) 1 else 0)) }
        // Some controllers report the cross as keys instead of a hat.
        val (axis, value) = DPAD[keyCode] ?: return null
        return change(axis, if (down) value else 0)
    }

    /** The events for the sticks, triggers and cross; [value] reads an Android axis. */
    fun motion(value: (Int) -> Float): List<InputEvent> {
        val events = ArrayList<InputEvent>()
        val stick = { axis: Int -> (value(axis).coerceIn(-1f, 1f) * STICK_MAX).roundToInt() }
        val trigger = { a: Int, b: Int -> (maxOf(value(a), value(b)).coerceIn(0f, 1f) * TRIGGER_MAX).roundToInt() }
        events += change(LEFT_X, stick(MotionEvent.AXIS_X))
        events += change(LEFT_Y, stick(MotionEvent.AXIS_Y))
        events += change(RIGHT_X, stick(MotionEvent.AXIS_Z))
        events += change(RIGHT_Y, stick(MotionEvent.AXIS_RZ))
        events += change(LEFT_TRIGGER, trigger(MotionEvent.AXIS_LTRIGGER, MotionEvent.AXIS_BRAKE))
        events += change(RIGHT_TRIGGER, trigger(MotionEvent.AXIS_RTRIGGER, MotionEvent.AXIS_GAS))
        events += change(HAT_X, value(MotionEvent.AXIS_HAT_X).roundToInt().coerceIn(-1, 1))
        events += change(HAT_Y, value(MotionEvent.AXIS_HAT_Y).roundToInt().coerceIn(-1, 1))
        return events
    }

    /** Lets go of everything, for a controller that went away. */
    fun release(): List<InputEvent> =
        BUTTONS.values.map { InputEvent(EV_KEY, it, 0) } + AXES.indices.flatMap { change(it, 0) }

    private fun change(axis: Int, value: Int): List<InputEvent> {
        if (axes[axis] == value) return emptyList()
        axes[axis] = value
        return listOf(InputEvent(EV_ABS, AXES[axis], value))
    }

    companion object {
        fun handles(keyCode: Int) = keyCode in BUTTONS || keyCode in DPAD

        const val STICK_MAX = 32767
        const val TRIGGER_MAX = 255

        /** Android buttons to Linux codes, as the xpad driver reports an Xbox 360 pad. */
        val BUTTONS = mapOf(
            KeyEvent.KEYCODE_BUTTON_A to 0x130, KeyEvent.KEYCODE_BUTTON_B to 0x131,
            KeyEvent.KEYCODE_BUTTON_X to 0x133, KeyEvent.KEYCODE_BUTTON_Y to 0x134,
            KeyEvent.KEYCODE_BUTTON_L1 to 0x136, KeyEvent.KEYCODE_BUTTON_R1 to 0x137,
            KeyEvent.KEYCODE_BUTTON_SELECT to 0x13a, KeyEvent.KEYCODE_BUTTON_START to 0x13b,
            KeyEvent.KEYCODE_BUTTON_MODE to 0x13c, KeyEvent.KEYCODE_BUTTON_THUMBL to 0x13d,
            KeyEvent.KEYCODE_BUTTON_THUMBR to 0x13e,
        )

        // Indices into AXES.
        private const val LEFT_X = 0
        private const val LEFT_Y = 1
        private const val RIGHT_X = 2
        private const val RIGHT_Y = 3
        private const val LEFT_TRIGGER = 4
        private const val RIGHT_TRIGGER = 5
        private const val HAT_X = 6
        private const val HAT_Y = 7

        /** ABS_X, ABS_Y, ABS_RX, ABS_RY, ABS_Z, ABS_RZ, ABS_HAT0X, ABS_HAT0Y. */
        val AXES = intArrayOf(0x00, 0x01, 0x03, 0x04, 0x02, 0x05, 0x10, 0x11)

        private val DPAD = mapOf(
            KeyEvent.KEYCODE_DPAD_LEFT to (HAT_X to -1), KeyEvent.KEYCODE_DPAD_RIGHT to (HAT_X to 1),
            KeyEvent.KEYCODE_DPAD_UP to (HAT_Y to -1), KeyEvent.KEYCODE_DPAD_DOWN to (HAT_Y to 1),
        )
    }
}

/** Passes up to [MAX_PADS] controllers to Linux, each as its own pad. */
class Gamepads(private val send: (pad: Int, events: List<InputEvent>) -> Unit) {
    private val pads = LinkedHashMap<Int, PadState>() // by Android device id, in the order they came

    fun key(event: KeyEvent): Boolean {
        if (!isController(event.device)) return false
        val (pad, state) = pad(event.deviceId) ?: return false
        if (event.repeatCount > 0) return PadState.handles(event.keyCode) // Android's repeats, Linux makes its own
        val events = state.key(event.keyCode, event.action == KeyEvent.ACTION_DOWN) ?: return false
        if (events.isNotEmpty()) send(pad, events)
        return true
    }

    fun motion(event: MotionEvent): Boolean {
        if (!event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.action != MotionEvent.ACTION_MOVE) return false
        val (pad, state) = pad(event.deviceId) ?: return false
        val events = state.motion(event::getAxisValue)
        if (events.isNotEmpty()) send(pad, events)
        return true
    }

    /** For a controller that was switched off or went out of reach. */
    fun removed(deviceId: Int) {
        val index = pads.keys.indexOf(deviceId)
        if (index < 0) return
        send(index, pads.getValue(deviceId).release())
        pads[deviceId] = PadState() // keeps its number, so the other pads keep theirs
    }

    private fun pad(deviceId: Int): Pair<Int, PadState>? {
        pads[deviceId]?.let { return pads.keys.indexOf(deviceId) to it }
        if (pads.size >= MAX_PADS) return null
        val state = PadState()
        pads[deviceId] = state
        return pads.size - 1 to state
    }

    companion object {
        const val MAX_PADS = 4

        fun isController(device: InputDevice?): Boolean =
            device != null && !device.isVirtual &&
                (device.supportsSource(InputDevice.SOURCE_GAMEPAD) || device.supportsSource(InputDevice.SOURCE_JOYSTICK))
    }
}
