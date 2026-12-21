package dev.silas.glassvm

import android.view.KeyEvent
import android.view.MotionEvent
import dev.silas.glassvm.input.PadState
import dev.silas.glassvm.link.InputEvent
import dev.silas.glassvm.link.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PadStateTest {
    private val pad = PadState()
    private fun abs(code: Int, value: Int) = InputEvent(InputEvent.EV_ABS, code, value)

    @Test
    fun `buttons become the codes of an Xbox 360 pad`() {
        assertEquals(listOf(InputEvent(1, 0x130, 1)), pad.key(KeyEvent.KEYCODE_BUTTON_A, true))
        assertEquals(listOf(InputEvent(1, 0x133, 0)), pad.key(KeyEvent.KEYCODE_BUTTON_X, false))
        assertNull(pad.key(KeyEvent.KEYCODE_A, true))
    }

    @Test
    fun `cross keys become the hat`() {
        assertEquals(listOf(abs(0x10, -1)), pad.key(KeyEvent.KEYCODE_DPAD_LEFT, true))
        assertEquals(listOf(abs(0x10, 0)), pad.key(KeyEvent.KEYCODE_DPAD_LEFT, false))
    }

    @Test
    fun `axes are scaled and only changes are sent`() {
        val values = mutableMapOf(MotionEvent.AXIS_X to -1f, MotionEvent.AXIS_RZ to 0.5f, MotionEvent.AXIS_GAS to 1f,
            MotionEvent.AXIS_HAT_Y to 1f)
        assertEquals(
            listOf(abs(0x00, -32767), abs(0x04, 16384), abs(0x05, 255), abs(0x11, 1)),
            pad.motion { values[it] ?: 0f },
        )
        assertEquals(emptyList<InputEvent>(), pad.motion { values[it] ?: 0f })
        values[MotionEvent.AXIS_X] = 0f
        assertEquals(listOf(abs(0x00, 0)), pad.motion { values[it] ?: 0f })
    }

    @Test
    fun `release lets go of everything that is held`() {
        pad.motion { if (it == MotionEvent.AXIS_Y) 1f else 0f }
        val released = pad.release()
        assertEquals(PadState.BUTTONS.size + 1, released.size)
        assertEquals(abs(0x01, 0), released.last())
    }

    @Test
    fun `wire format starts with the pad`() {
        assertArrayEquals(byteArrayOf(2, 0, 3, 0, 0x10, -1, -1, -1, -1), Protocol.gamepad(2, listOf(abs(0x10, -1))))
    }
}
