package iondrive.nop.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class RestartDialogTest {
    @Test
    fun `one run that stops is named`() {
        assertEquals(
            "“Build” is still running and will be stopped. Its tab comes back ready to run again.",
            stoppingLine(listOf("Build")),
        )
    }

    @Test
    fun `several runs that stop are all named`() {
        assertEquals(
            "“Build”, “Serve” are still running and will be stopped. Their tabs come back ready to run again.",
            stoppingLine(listOf("Build", "Serve")),
        )
    }
}
