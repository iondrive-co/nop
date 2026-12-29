package iondrive.nop.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import java.io.File

@DisabledOnOs(OS.WINDOWS)
class PromptClockTest {
    private val clock = """\[\e[90m\]\A\[\e[0m\] """

    /** PS1 after bash has run the hook twice over a prompt of [ps1], as it does before each prompt. */
    private fun promptAfterTwoRuns(ps1: String, inherited: String? = null): String {
        assumeTrue(File("/bin/bash").canExecute())
        val hook = TerminalSession.promptClock("/bin/bash", inherited).getValue("PROMPT_COMMAND")
        val script = "PS1=\$1; eval \"\$2\"; eval \"\$2\"; printf %s \"\$PS1\""
        val process = ProcessBuilder("/bin/bash", "--norc", "-c", script, "bash", ps1, hook)
            .redirectErrorStream(true).start()
        return process.inputStream.bufferedReader().readText().also { process.waitFor() }
    }

    @Test
    fun `the time goes in front of the user's prompt once`() {
        assertEquals("""$clock\u:\w\$ """, promptAfterTwoRuns("""\u:\w\$ """))
    }

    @Test
    fun `a prompt that already has the time is left alone`() {
        assertEquals("""\A \w\$ """, promptAfterTwoRuns("""\A \w\$ """))
    }

    @Test
    fun `an inherited prompt command still runs`() {
        assertEquals("$clock> ", promptAfterTwoRuns("old", inherited = "PS1='> '"))
    }

    @Test
    fun `other shells are left alone`() {
        assertEquals(emptyMap<String, String>(), TerminalSession.promptClock("/usr/bin/zsh", null))
    }
}
