package dev.silas.glassvm

import dev.silas.glassvm.input.Key
import dev.silas.glassvm.input.KeyCodes
import dev.silas.glassvm.input.Keyboard
import dev.silas.glassvm.input.Pointer
import dev.silas.glassvm.input.TouchpadGestures
import dev.silas.glassvm.link.InputEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InputTest {
    private val events = mutableListOf<InputEvent>()
    private val typed = mutableListOf<String>()
    private val pointer = Pointer { events += it }
    private val pad = TouchpadGestures(pointer) { 1f }
    private val keyboard = Keyboard({ events += it }, { typed += it }, { "de" })

    private fun key(code: Int, down: Int) = InputEvent(1, code, down)
    private val leftClick = listOf(key(0x110, 1), key(0x110, 0))
    private val rightClick = listOf(key(0x111, 1), key(0x111, 0))

    @Test
    fun `slow movement adds up`() {
        repeat(10) { pointer.move(0.25f, -0.25f) }
        assertEquals(2, events.filter { it.code == 0 }.sumOf { it.value })
        assertEquals(-2, events.filter { it.code == 1 }.sumOf { it.value })
    }

    @Test
    fun `fine scrolling also produces whole notches`() {
        repeat(8) { pointer.scroll(0.25f, 0f) }
        assertEquals(240, events.filter { it.code == 11 }.sumOf { it.value })
        assertEquals(2, events.filter { it.code == 8 }.sumOf { it.value })
    }

    @Test
    fun `tap clicks left`() {
        pad.down(10f, 10f, false, 0)
        pad.move(12f, 11f)
        pad.up(100)
        assertEquals(leftClick, events)
    }

    @Test
    fun `long press clicks right once`() {
        pad.down(10f, 10f, false, 0)
        assertTrue(pad.longPress())
        pad.up(900)
        assertEquals(rightClick, events)
    }

    @Test
    fun `moving does not click`() {
        pad.down(0f, 0f, false, 0)
        pad.move(30f, 0f)
        assertFalse(pad.longPress())
        pad.up(100)
        assertEquals(listOf(InputEvent(2, 0, 30)), events)
    }

    @Test
    fun `tap then drag holds the button`() {
        pad.down(0f, 0f, false, 0)
        pad.up(50)
        events.clear()
        pad.down(0f, 0f, false, 150)
        pad.move(20f, 0f)
        pad.up(1000)
        assertEquals(listOf(key(0x110, 1), InputEvent(2, 0, 20), key(0x110, 0)), events)
    }

    @Test
    fun `an interrupted drag releases the button`() {
        pad.down(0f, 0f, false, 0)
        pad.up(50)
        pad.down(0f, 0f, false, 150)
        pad.move(20f, 0f)
        pad.cancel()
        assertEquals(key(0x110, 0), events.last())
    }

    @Test
    fun `two fingers scroll or click right, and the last finger does not move the pointer`() {
        pad.down(0f, 0f, false, 0)
        pad.fingersChanged(2, 10f, 0f)
        pad.up(80)
        assertEquals(rightClick, events)
        events.clear()
        pad.down(0f, 0f, false, 1000)
        pad.fingersChanged(2, 10f, 0f)
        pad.move(10f, 24f)
        pad.fingersChanged(1, 0f, 24f)
        pad.move(50f, 24f)
        pad.up(1500)
        assertEquals(listOf(InputEvent(2, 11, 120), InputEvent(2, 8, 1)), events)
    }

    @Test
    fun `held keys are released once and repeats are ignored`() {
        keyboard.physical(29, true)
        keyboard.physical(29, true)
        keyboard.releaseAll()
        keyboard.physical(29, false)
        assertEquals(listOf(key(29, 1), key(29, 0)), events)
    }

    @Test
    fun `sticky modifiers make shortcuts for the chosen layout, other text is typed`() {
        keyboard.toggleSticky(Key.CTRL)
        keyboard.text("z")
        assertEquals(listOf(key(29, 1), key(21, 1), key(21, 0), key(29, 0)), events)
        keyboard.text("Größe €\nx")
        assertEquals(listOf("Größe €", "x"), typed)
        assertEquals(listOf(key(28, 1), key(28, 0)), events.drop(4))
        assertEquals(44, KeyCodes.forShortcut('Z', "us"))
        assertEquals(11, KeyCodes.forShortcut('0', "us"))
    }
}
