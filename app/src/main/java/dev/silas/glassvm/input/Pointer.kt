package dev.silas.glassvm.input

import dev.silas.glassvm.link.InputEvent
import dev.silas.glassvm.link.InputEvent.Companion.EV_KEY
import dev.silas.glassvm.link.InputEvent.Companion.EV_REL

enum class MouseButton(val code: Int) { LEFT(0x110), RIGHT(0x111), MIDDLE(0x112), BACK(0x113), FORWARD(0x114) }

/**
 * Turns movement in fractions of a pixel into whole Linux mouse steps. The rest is carried over,
 * so slow movement is not lost.
 */
class Pointer(private val emit: (List<InputEvent>) -> Unit) {
    private var restX = 0f
    private var restY = 0f
    private val wheel = Wheel(REL_WHEEL, REL_WHEEL_HI_RES)
    private val sideWheel = Wheel(REL_HWHEEL, REL_HWHEEL_HI_RES)

    fun move(dx: Float, dy: Float) {
        restX += dx
        restY += dy
        val x = restX.toInt()
        val y = restY.toInt()
        restX -= x
        restY -= y
        val events = buildList {
            if (x != 0) add(InputEvent(EV_REL, REL_X, x))
            if (y != 0) add(InputEvent(EV_REL, REL_Y, y))
        }
        if (events.isNotEmpty()) emit(events)
    }

    fun button(button: MouseButton, down: Boolean) = emit(listOf(InputEvent(EV_KEY, button.code, if (down) 1 else 0)))

    fun click(button: MouseButton) {
        button(button, true)
        button(button, false)
    }

    /** In wheel notches. Positive values scroll up and right. */
    fun scroll(vertical: Float, horizontal: Float) {
        val events = wheel.turn(vertical) + sideWheel.turn(horizontal)
        if (events.isNotEmpty()) emit(events)
    }

    /** Linux wants both: fine steps (120 per notch) and, for older programs, whole notches. */
    private class Wheel(private val coarse: Int, private val fine: Int) {
        private var restFine = 0f
        private var sinceNotch = 0

        fun turn(notches: Float): List<InputEvent> {
            restFine += notches * PER_NOTCH
            val steps = restFine.toInt()
            if (steps == 0) return emptyList()
            restFine -= steps
            sinceNotch += steps
            val whole = sinceNotch / PER_NOTCH
            sinceNotch -= whole * PER_NOTCH
            return buildList {
                add(InputEvent(EV_REL, fine, steps))
                if (whole != 0) add(InputEvent(EV_REL, coarse, whole))
            }
        }
    }

    private companion object {
        const val REL_X = 0
        const val REL_Y = 1
        const val REL_HWHEEL = 6
        const val REL_WHEEL = 8
        const val REL_WHEEL_HI_RES = 11
        const val REL_HWHEEL_HI_RES = 12
        const val PER_NOTCH = 120
    }
}
