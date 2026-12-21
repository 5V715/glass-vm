package dev.silas.glassvm

import dev.silas.glassvm.vm.SystemLog
import org.junit.Assert.assertEquals
import org.junit.Test

class SystemLogTest {
    @Test
    fun `keeps only messages of the VM's processes`() {
        val lines = listOf(
            "--------- beginning of system",
            "I/virtmgr ( 1234): Running crosvm with args: [\"--name\", \"crosvm_glassvm\"]",
            "E/crosvm  (22222): exiting with error 1: bad: value",
            "F/libc    (22222): Fatal signal 6 (SIGABRT)",
            "I/GlassVm ( 1111): starting with virgl graphics",
            "D/ViewRootImpl( 1111): noise",
            "F/DEBUG   (22222):     x0  0000000000000000  x1  0000000000002831",
        )
        assertEquals(
            listOf(
                "I virtmgr: Running crosvm with args: [\"--name\", \"crosvm_glassvm\"]",
                "E crosvm: exiting with error 1: bad: value",
                "F libc: Fatal signal 6 (SIGABRT)",
            ),
            SystemLog.select(lines),
        )
    }
}
