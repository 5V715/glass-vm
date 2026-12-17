package dev.silas.glassvm

import dev.silas.glassvm.avf.GpuBackend
import dev.silas.glassvm.vm.Fallback
import dev.silas.glassvm.vm.GraphicsChoice
import dev.silas.glassvm.vm.GuestImage
import dev.silas.glassvm.vm.Outcome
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
    private val dead = Outcome(answered = false, accelerated = false, clean = false, secondsUp = 0)
    private val software = Outcome(answered = true, accelerated = false, clean = true, secondsUp = 5)
    private val all = GpuBackend.entries.toList()

    private fun tried(choice: GraphicsChoice, outcome: Outcome): List<GpuBackend> {
        val candidates = Fallback.candidates(choice, emptySet())
        return generateSequence(candidates.first()) { Fallback.next(candidates, it, outcome) }.toList()
    }

    @Test
    fun `automatic tries everything and ends with the mode that needs the least`() {
        assertEquals(all, tried(GraphicsChoice.AUTO, dead))
        assertEquals(GpuBackend.MINIMAL, all.last())
    }

    @Test
    fun `a GPU mode without acceleration is not accepted, software is`() {
        assertEquals(all - GpuBackend.MINIMAL, tried(GraphicsChoice.AUTO, software))
    }

    @Test
    fun `modes that failed before are skipped, but software never is`() {
        val broken = all.map { it.name }.toSet()
        assertEquals(listOf(GpuBackend.SOFTWARE, GpuBackend.MINIMAL), Fallback.candidates(GraphicsChoice.AUTO, broken))
        assertEquals(4, Fallback.candidates(GraphicsChoice.GFXSTREAM_ONLY, broken).size)
    }

    @Test
    fun `a working mode stays, an early crash moves on, a late crash only marks it`() {
        val gpu = GpuBackend.GFXSTREAM_APPS
        val good = Outcome(answered = true, accelerated = true, clean = true, secondsUp = 5)
        assertFalse(Fallback.isBroken(gpu, good))
        assertNull(Fallback.next(all, gpu, good))
        assertEquals(GpuBackend.GFXSTREAM_APPS_BASIC, Fallback.next(all, gpu, good.copy(clean = false)))
        val late = good.copy(clean = false, secondsUp = 600)
        assertTrue(Fallback.isBroken(gpu, late))
        assertNull(Fallback.next(all, gpu, late))
    }

    @Test
    fun `the app asks for the Linux image it was built with`() {
        val image = java.io.File("../guest/overlay/etc/glassvm/version").readText().trim().toInt()
        assertEquals(dev.silas.glassvm.link.GuestInfo.NEEDED_VERSION, image)
        assertTrue(dev.silas.glassvm.link.GuestInfo("", true, image - 1).isOld)
    }

    @Test
    fun `only the mode without a GPU device gives up the network`() {
        // crosvm on the Pixel 9a rejects --net unless the config has a GPU device.
        assertEquals(listOf(GpuBackend.MINIMAL), all.filter { !it.hasNetwork })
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
