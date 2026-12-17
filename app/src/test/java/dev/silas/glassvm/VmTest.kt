package dev.silas.glassvm

import dev.silas.glassvm.avf.GpuBackend
import dev.silas.glassvm.vm.Fallback
import dev.silas.glassvm.vm.GraphicsChoice
import dev.silas.glassvm.vm.GuestImage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FallbackTest {
    private fun tried(choice: GraphicsChoice) =
        generateSequence(choice.backends.first()) { Fallback.after(choice, it, guestAnswered = false) }.toList()

    @Test
    fun `automatic ends with the mode that needs the least`() {
        assertEquals(GpuBackend.entries.toList(), tried(GraphicsChoice.AUTO))
    }

    @Test
    fun `an explicit choice never changes to another renderer`() {
        assertEquals(listOf(GpuBackend.VIRGL), tried(GraphicsChoice.VIRGL_ONLY))
        assertEquals(setOf("gfxstream"), tried(GraphicsChoice.GFXSTREAM_ONLY).map { it.param }.toSet())
        assertEquals(setOf("software"), tried(GraphicsChoice.SOFTWARE_ONLY).map { it.param }.toSet())
    }

    @Test
    fun `nothing is retried once Linux was up`() {
        GpuBackend.entries.forEach { assertNull(Fallback.after(GraphicsChoice.AUTO, it, guestAnswered = true)) }
    }

    @Test
    fun `only the mode without a GPU device gives up the network`() {
        // crosvm on the Pixel 9a rejects --net unless the config has a GPU device.
        GpuBackend.entries.forEach { assertEquals(it.hasGpuDevice, it.hasNetwork) }
        assertTrue(GpuBackend.SOFTWARE.hasNetwork)
    }
}

class GuestImageTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val disk = ByteArray(300_000).also { it[0] = 1; it[200_000] = 2 }

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            files.forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
            }
        }
        return output.toByteArray()
    }

    private val good get() = zip("vmlinuz" to byteArrayOf(1), "initrd.img" to byteArrayOf(2), "rootfs.img" to disk)

    @Test
    fun `installs the files and grows the disk`() {
        val image = GuestImage(folder.root)
        assertFalse(image.isInstalled)
        image.install(good.inputStream(), diskSize = 1_000_000)
        assertTrue(image.isInstalled)
        assertArrayEquals(disk.copyOf(1_000_000), image.disk.readBytes())
        assertEquals(3, folder.root.list()!!.size)
    }

    @Test
    fun `a wrong, incomplete or damaged zip leaves the installed image alone`() {
        val image = GuestImage(folder.root)
        image.install(good.inputStream(), diskSize = 0)
        val damaged = good.also { it[good.size / 4] = (it[good.size / 4] + 1).toByte() }
        val bad = listOf(
            zip("../rootfs.img" to byteArrayOf(9)),
            zip("vmlinuz" to byteArrayOf(9), "initrd.img" to byteArrayOf(9)),
            good.copyOf(good.size / 3),
            damaged,
            byteArrayOf(1, 2, 3),
        )
        for (data in bad) {
            assertThrows(IOException::class.java) { image.install(data.inputStream(), diskSize = 0) }
            assertArrayEquals(byteArrayOf(1), image.kernel.readBytes())
            assertArrayEquals(disk, image.disk.readBytes())
            assertEquals(3, folder.root.list()!!.size)
        }
    }
}
