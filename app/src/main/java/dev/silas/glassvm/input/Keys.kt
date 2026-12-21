package dev.silas.glassvm.input

import dev.silas.glassvm.link.InputEvent
import dev.silas.glassvm.link.InputEvent.Companion.EV_KEY

/** Linux key codes (input-event-codes.h) for the on-screen keys and shortcuts. */
enum class Key(val code: Int) {
    ESC(1), BACKSPACE(14), TAB(15), ENTER(28), CTRL(29), SHIFT(42), ALT(56), SPACE(57),
    HOME(102), UP(103), PAGE_UP(104), LEFT(105), RIGHT(106), END(107), DOWN(108), PAGE_DOWN(109),
    DELETE(111), SUPER(125),
    F1(59), F2(60), F3(61), F4(62), F5(63), F6(64), F7(65), F8(66), F9(67), F10(68), F11(87), F12(88),
}

object KeyCodes {
    private val ROWS = mapOf(2 to "1234567890", 16 to "qwertyuiop", 30 to "asdfghjkl", 44 to "zxcvbnm")

    /** The physical key for a letter or digit, for shortcuts such as Ctrl+Z. Null for anything else. */
    fun forShortcut(char: Char, layout: String): Int? {
        var wanted = char.lowercaseChar()
        if (layout in QWERTZ) wanted = when (wanted) {
            'y' -> 'z'
            'z' -> 'y'
            else -> wanted
        }
        for ((first, row) in ROWS) {
            val index = row.indexOf(wanted)
            if (index >= 0) return first + index
        }
        return null
    }

    private val QWERTZ = setOf("de", "at", "ch")

    /** Layouts offered in the settings. */
    val LAYOUTS = listOf("de", "us", "gb", "ch", "at")

    fun defaultLayout(country: String): String = country.lowercase().takeIf { it in LAYOUTS } ?: "us"
}

/**
 * Sends keys and remembers which are held, so that [releaseAll] can let go of them when the app
 * loses focus and never sees the key go up.
 */
class Keyboard(
    private val emit: (List<InputEvent>) -> Unit,
    private val type: (String) -> Unit,
    private val layout: () -> String,
) {
    private val held = linkedSetOf<Int>()

    /** Modifiers tapped on screen. They apply to the next key. */
    var sticky: Set<Key> = emptySet()
        private set
    var onStickyChanged: (Set<Key>) -> Unit = {}

    fun toggleSticky(key: Key) = updateSticky(if (key in sticky) sticky - key else sticky + key)

    /** A key on a physical keyboard, by its Linux code. Android repeats held keys, Linux does so itself. */
    fun physical(code: Int, down: Boolean) {
        if (code !in 1..248) return
        val changed = if (down) held.add(code) else held.remove(code)
        if (changed) emit(listOf(event(code, down)))
    }

    fun press(key: Key) = press(key.code)

    private fun press(code: Int) {
        val modifiers = sticky.map { it.code }
        emit(modifiers.map { event(it, true) } + event(code, true))
        emit(listOf(event(code, false)) + modifiers.reversed().map { event(it, false) })
        updateSticky(emptySet())
    }

    /** Text from the soft keyboard. With Ctrl, Alt or Super active a letter becomes a shortcut. */
    fun text(text: String) {
        for (part in text.split("(?<=\n)|(?=\n)".toRegex())) {
            val shortcut = part.singleOrNull()?.takeIf { sticky.any { key -> key != Key.SHIFT } }
                ?.let { KeyCodes.forShortcut(it, layout()) }
            when {
                part.isEmpty() -> Unit
                part == "\n" -> press(Key.ENTER)
                shortcut != null -> press(shortcut)
                else -> {
                    type(if (Key.SHIFT in sticky) part.uppercase() else part)
                    updateSticky(emptySet())
                }
            }
        }
    }

    fun releaseAll() {
        if (held.isNotEmpty()) emit(held.map { event(it, false) })
        held.clear()
        updateSticky(emptySet())
    }

    private fun updateSticky(keys: Set<Key>) {
        sticky = keys
        onStickyChanged(keys)
    }

    private fun event(code: Int, down: Boolean) = InputEvent(EV_KEY, code, if (down) 1 else 0)
}
