package iondrive.nop.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** How a sync error reads in the banner: once, and naming what failed. */
class SyncProblemTest {

    private val target = "demo-bucket/agents"

    @Test
    fun `an unreachable host is said once`() {
        assertEquals(
            "Could not reach store.example.test: no answer",
            syncProblem(target, "could not reach store.example.test: no answer"),
        )
    }

    @Test
    fun `an error that names the store is kept as it is`() {
        assertEquals(
            "demo-bucket/agents did not keep the project's lease",
            syncProblem(target, "demo-bucket/agents did not keep the project's lease"),
        )
    }

    @Test
    fun `an error that names nothing is put in terms of the store`() {
        assertEquals(
            "Could not sync with demo-bucket/agents: an object in the store is larger than nop ever makes one",
            syncProblem(target, "an object in the store is larger than nop ever makes one."),
        )
    }
}
