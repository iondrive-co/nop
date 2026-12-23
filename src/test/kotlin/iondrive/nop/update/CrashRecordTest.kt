package iondrive.nop.update

import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CrashRecordTest {
    private fun entry(message: String) =
        """{"COREDUMP_PID":"3061737","COREDUMP_SIGNAL_NAME":"SIGSEGV","COREDUMP_SIGNAL":"11","MESSAGE":${JsonPrimitive(message)}}""" + "\n"

    @Test
    fun `a crash in the launcher is told from its stack`() {
        val crash = CrashRecord.parse(
            entry(
                """
                Process 3061737 (nop) of user 1001 dumped core.

                Stack trace of thread 3061737:
                #0  0x00007ffff7dea789 setenv (libc.so.6 + 0x41789)
                #1  0x000055555555633c jvmLauncherStartJvm (/home/u/.local/opt/nop-2.1.4/bin/nop + 0x233c)
                #2  0x000055555555567c n/a (/home/u/.local/opt/nop-2.1.4/bin/nop + 0x167c)
                ELF object binary architecture: AMD x86-64
                """.trimIndent(),
            ),
        )!!
        assertEquals(true, crash.inLauncher)
        assertEquals(3, crash.frames.size)
        assertEquals("SIGSEGV in setenv (libc.so.6 + 0x41789) ← jvmLauncherStartJvm (nop + 0x233c), core of pid 3061737", crash.describe())
    }

    @Test
    fun `only the crashing thread counts, and a JVM on its stack is not the launcher`() {
        val crash = CrashRecord.parse(
            entry("x\n\nStack trace of thread 7:\n#0  0x01 n/a (libjvm.so + 0x5)\n\nStack trace of thread 6:\n#0  0x02 main (nop + 0x6)\n"),
        )!!
        assertEquals(listOf(CrashRecord.Frame(null, "libjvm.so", "0x5")), crash.frames)
        assertEquals(false, crash.inLauncher)
    }

    @Test
    fun `a crash with no core kept does not say where it was`() {
        val crash = CrashRecord.parse(entry("Process 7 (nop) of user 1001 terminated abnormally without generating a coredump."))!!
        assertNull(crash.inLauncher)
        assertEquals("SIGSEGV in pid 3061737, with no core dump kept", crash.describe())
    }

    @Test
    fun `no entry is no crash`() {
        assertNull(CrashRecord.parse(""))
        assertNull(CrashRecord.parse("not json"))
    }
}
