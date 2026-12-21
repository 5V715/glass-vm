package dev.silas.glassvm

import dev.silas.glassvm.link.ClipboardSync
import org.junit.Assert.assertEquals
import org.junit.Test

class ClipboardSyncTest {
    private val linux = mutableListOf<String>()
    private val phone = mutableListOf<String>()
    private var connected = true
    private val sync = ClipboardSync({ if (connected) linux.add(it) else false }, { phone.add(it) })

    @Test
    fun `passes texts both ways without echo`() {
        sync.fromPhone("vom Telefon")
        sync.fromLinux("vom Telefon") // Linux reports what it just got
        sync.fromLinux("aus Linux")
        sync.fromPhone("aus Linux") // Android reports what we just set
        sync.fromPhone(null)
        sync.fromPhone("")
        sync.fromPhone("x".repeat(ClipboardSync.LIMIT + 1))
        assertEquals(listOf("vom Telefon"), linux)
        assertEquals(listOf("aus Linux"), phone)
    }

    @Test
    fun `a text copied while Linux is away goes when it is back`() {
        connected = false
        sync.fromPhone("später")
        connected = true
        sync.fromPhone("später")
        assertEquals(listOf("später"), linux)
    }

    @Test
    fun `after a reset the same text goes again`() {
        sync.fromPhone("a")
        sync.reset()
        sync.fromPhone("a")
        assertEquals(listOf("a", "a"), linux)
    }
}
