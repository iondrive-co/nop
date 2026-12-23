package iondrive.nop

import iondrive.nop.ipc.Handover
import kotlin.test.Test
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.fail

class RestartInPlaceTest {
    private val own = Path.of("/opt/nop-1.0.0/bin/nop")
    private val update = Path.of("/opt/nop-9.9.9/bin/nop")

    @Test
    fun `an ordinary restart starts the staged update, or this version when there is none`() {
        val pending = RestartInPlace.Pending(own, Handover.Outgoing())
        assertEquals(update, RestartInPlace.startedBy(pending) { update })
        assertEquals(own, RestartInPlace.startedBy(pending) { null })
    }

    @Test
    fun `a restart to recover starts this version again and leaves the update untried`() {
        val pending = RestartInPlace.Pending(own, Handover.Outgoing(), recovery = true)
        assertEquals(own, RestartInPlace.startedBy(pending) { fail("asking marks the update tried") })
    }
}
