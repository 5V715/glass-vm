package dev.silas.glassvm.link

/**
 * Keeps the clipboards of the phone and Linux the same, for text.
 *
 * Both sides report every change, also the ones that came from the other side. Remembering the
 * last text stops it from going back and forth forever.
 */
class ClipboardSync(
    /** Sends a text to Linux; false when Linux is not connected. */
    private val toLinux: (String) -> Boolean,
    /** Puts a text on the phone's clipboard. */
    private val toPhone: (String) -> Unit,
) {
    private var last: String? = null

    @Synchronized
    fun fromPhone(text: String?) {
        if (text.isNullOrEmpty() || text == last || text.encodeToByteArray().size > LIMIT) return
        if (toLinux(text)) last = text
    }

    @Synchronized
    fun fromLinux(text: String) {
        if (text.isEmpty() || text == last) return
        last = text
        toPhone(text)
    }

    /** Linux forgot what it had, for example after a restart, so the next phone text goes again. */
    @Synchronized
    fun reset() {
        last = null
    }

    companion object {
        const val LIMIT = 1024 * 1024
    }
}
