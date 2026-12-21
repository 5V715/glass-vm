package dev.silas.glassvm.input

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Touchpad behaviour, as in Glass OS: move, tap for left click, long press for right click and a
 * scroll strip on the right. Also two-finger scrolling, two-finger tap for right click, and
 * tap-then-drag to hold the left button. Lengths are in dp, times in ms.
 */
class TouchpadGestures(private val pointer: Pointer, private val sensitivity: () -> Float) {
    private enum class Mode { NONE, PENDING, MOVE, DRAG, SCROLL, DONE }

    private var mode = Mode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var travelled = 0f
    private var fingers = 0
    private var dragCandidate = false
    private var downTime = 0L
    private var lastTapTime = Long.MIN_VALUE / 2

    /** [x] and [y] are the average of all fingers on the pad. */
    fun down(x: Float, y: Float, inScrollStrip: Boolean, time: Long) {
        anchor(x, y)
        travelled = 0f
        fingers = 1
        downTime = time
        dragCandidate = !inScrollStrip && time - lastTapTime < DOUBLE_TAP_MS
        mode = if (inScrollStrip) Mode.SCROLL else Mode.PENDING
    }

    /** A finger was added or lifted while others stay on the pad. */
    fun fingersChanged(count: Int, x: Float, y: Float) {
        anchor(x, y)
        if (count > fingers) fingers = count
        if (count >= 2 && mode != Mode.DRAG && mode != Mode.DONE) mode = Mode.SCROLL
        // The finger that stays after scrolling must not move the pointer.
        if (count == 1 && mode == Mode.SCROLL) mode = Mode.DONE
    }

    fun move(x: Float, y: Float) {
        val dx = x - lastX
        val dy = y - lastY
        travelled += hypot(dx, dy)
        if (mode == Mode.PENDING) {
            if (travelled < SLOP) return
            mode = if (dragCandidate) Mode.DRAG else Mode.MOVE
            if (mode == Mode.DRAG) pointer.button(MouseButton.LEFT, true)
        }
        anchor(x, y)
        when (mode) {
            Mode.MOVE, Mode.DRAG -> pointer.move(dx * sensitivity(), dy * sensitivity())
            Mode.SCROLL -> {
                // The content follows the fingers. The stronger direction wins.
                if (abs(dy) >= abs(dx)) pointer.scroll(dy / NOTCH, 0f) else pointer.scroll(0f, -dx / NOTCH)
            }
            else -> Unit
        }
    }

    /** Returns true if this became a right click, so the view can give haptic feedback. */
    fun longPress(): Boolean {
        if (mode != Mode.PENDING || fingers != 1) return false
        mode = Mode.DONE
        pointer.click(MouseButton.RIGHT)
        return true
    }

    fun up(time: Long) {
        val tap = travelled < SLOP && time - downTime < TAP_MS
        when {
            mode == Mode.DRAG -> pointer.button(MouseButton.LEFT, false)
            fingers >= 2 && tap -> pointer.click(MouseButton.RIGHT)
            mode == Mode.PENDING && tap -> {
                pointer.click(MouseButton.LEFT)
                lastTapTime = time
            }
        }
        mode = Mode.NONE
    }

    fun cancel() {
        if (mode == Mode.DRAG) pointer.button(MouseButton.LEFT, false)
        mode = Mode.NONE
    }

    private fun anchor(x: Float, y: Float) {
        lastX = x
        lastY = y
    }

    companion object {
        const val LONG_PRESS_MS = 450L
        private const val TAP_MS = 300L
        private const val DOUBLE_TAP_MS = 250L
        private const val SLOP = 6f
        private const val NOTCH = 24f
    }
}
