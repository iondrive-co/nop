package iondrive.nop.ui

import iondrive.nop.agent.SyncLease
import iondrive.nop.agent.SyncRole
import iondrive.nop.agent.SyncView
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/** When the sync mark beside the backup's warns, and what it says. */
class SyncHealthTest {

    private val target = "demo-bucket/agents"
    private val now = 1_800_000_000_000L
    private fun secondsAgo(seconds: Long) = Instant.ofEpochMilli(now - seconds * 1000)

    @Test
    fun `a project held here is fine and says so`() {
        val health = syncHealth(target, SyncView(role = SyncRole.Owner, checked = secondsAgo(20)), now)
        assertFalse(health.failing)
        assertTrue(health.line.contains("synced with $target"), health.line)
        assertTrue(health.line.contains("run on this machine"), health.line)
    }

    @Test
    fun `a project held elsewhere names the machine`() {
        val lease = SyncLease(3, "seat-b", "bravo-box", "/home/dev/shop", "abc123", false, 1_700_000_000)
        val health = syncHealth(target, SyncView(role = SyncRole.Viewer, lease = lease, checked = secondsAgo(20)), now)
        assertFalse(health.failing)
        assertTrue(health.line.contains("run on bravo-box"), health.line)
    }

    @Test
    fun `connecting is not a failure`() {
        assertFalse(syncHealth(target, SyncView(), now).failing)
        assertFalse(syncHealth(target, SyncView(role = SyncRole.Owner, checked = secondsAgo(5), pending = true), now).failing)
    }

    @Test
    fun `an error warns and says when the remote last answered`() {
        val view = SyncView(role = SyncRole.Owner, checked = secondsAgo(600), error = "connection refused")
        val health = syncHealth(target, view, now)
        assertTrue(health.failing)
        assertTrue(health.line.contains("connection refused"), health.line)
        assertTrue(health.line.contains("10 minutes ago"), health.line)
    }

    @Test
    fun `a sync that has gone quiet warns`() {
        val health = syncHealth(target, SyncView(role = SyncRole.Owner, checked = secondsAgo(600)), now)
        assertTrue(health.failing)
        assertTrue(health.line.contains("stopped syncing"), health.line)
    }
}
