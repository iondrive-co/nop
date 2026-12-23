package iondrive.nop.ui

import iondrive.nop.git.ChangeKind
import iondrive.nop.git.FileChange
import iondrive.nop.git.GitRepo
import iondrive.nop.git.GitStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class StatusLoadsTest {
    @Test
    fun `load populates last and returns status`(@TempDir tmp: Path) = runBlocking {
        initGitRepo(tmp)
        (tmp / "change.txt").writeText("dirty\n")

        val status = StatusLoads.load(tmp)
        assertEquals(1, status.changes.size)
        assertEquals("change.txt", status.changes[0].path)
        assertEquals(ChangeKind.UNTRACKED, status.changes[0].kind)

        val cached = StatusLoads.last(tmp)
        assertNotNull(cached)
        assertEquals(status, cached!!.status)
        assertNotNull(cached.headSha)
    }

    @Test
    fun `cancelled caller leaves background walk running to populate last`(@TempDir tmp: Path) = runBlocking {
        initGitRepo(tmp)
        (tmp / "file.txt").writeText("hello\n")

        // Start a load in a child coroutine
        val job = async(Dispatchers.Default) {
            StatusLoads.load(tmp)
        }
        // Wait until load has actually started before cancelling the caller
        var startWaitMs = 0
        while (!StatusLoads.isInFlight(tmp) && StatusLoads.last(tmp) == null) {
            delay(5)
            startWaitMs += 5
            check(startWaitMs < 2000) { "Status load did not start" }
        }
        job.cancel(CancellationException("tab switched away"))

        // Wait until the background task completes
        var waitedMs = 0
        while (StatusLoads.isInFlight(tmp) || StatusLoads.last(tmp) == null) {
            delay(20)
            waitedMs += 20
            check(waitedMs < 5000) { "Background status load timed out" }
        }

        assertFalse(StatusLoads.isInFlight(tmp))
        val cached = StatusLoads.last(tmp)
        assertNotNull(cached)
        assertEquals(1, cached!!.status.changes.size)
        assertEquals("file.txt", cached.status.changes[0].path)
    }

    @Test
    fun `concurrent loads join the same in-flight task`(@TempDir tmp: Path) = runBlocking {
        initGitRepo(tmp)
        (tmp / "concurrent.txt").writeText("data\n")

        val first = async(Dispatchers.Default) { StatusLoads.load(tmp) }
        val second = async(Dispatchers.Default) { StatusLoads.load(tmp) }

        val status1 = first.await()
        val status2 = second.await()

        assertEquals(status1, status2)
        assertEquals(1, status1.changes.size)
        assertEquals("concurrent.txt", status1.changes[0].path)
    }

    private fun loaded(head: String, vararg paths: String) =
        StatusLoads.Loaded(GitStatus("main", paths.map { FileChange(it, ChangeKind.MODIFIED) }), head)

    @Test
    fun `a view with no ticks kept opens with every change ticked`(@TempDir tmp: Path) {
        val ticks = StatusLoads.ticks(tmp, loaded("h1", "a.kt", "b.kt"), writing = false)

        assertEquals(setOf("a.kt", "b.kt"), ticks.ticked)
    }

    @Test
    fun `a returning view opens on the ticks the last one left`(@TempDir tmp: Path) {
        val paths = setOf("a.kt", "b.kt", "c.kt")
        StatusLoads.keepTicks(tmp, CommitSelection.loaded(paths).toggle("b.kt").toggle("c.kt"), paths, "h1")

        val ticks = StatusLoads.ticks(tmp, loaded("h1", "a.kt", "b.kt", "c.kt"), writing = false)

        assertEquals(setOf("a.kt"), ticks.ticked)
        assertEquals(emptySet<String>(), ticks.returned)
    }

    @Test
    fun `changes made while the view was away are reconciled into its ticks`(@TempDir tmp: Path) {
        val paths = setOf("a.kt", "b.kt")
        StatusLoads.keepTicks(tmp, CommitSelection.loaded(paths).toggle("b.kt"), paths, "h1")

        // Away: an agent stashed a.kt and wrote new.kt, with a commit message half written.
        val ticks = StatusLoads.ticks(tmp, loaded("h1", "b.kt", "new.kt"), writing = true)

        assertEquals(setOf("new.kt"), ticks.ticked)
        assertEquals(setOf("new.kt"), ticks.arrived)
    }

    @Test
    fun `a commit made while the view was away forgets the files it took`(@TempDir tmp: Path) {
        val paths = setOf("a.kt", "b.kt")
        StatusLoads.keepTicks(tmp, CommitSelection.loaded(paths).toggle("b.kt"), paths, "h1")

        val afterCommit = StatusLoads.ticks(tmp, loaded("h2", "b.kt"), writing = false)
        assertEquals(emptySet<String>(), afterCommit.ticked)

        // a.kt edited again after the commit is a new change, not one coming back.
        StatusLoads.keepTicks(tmp, afterCommit, setOf("b.kt"), "h2")
        val edited = StatusLoads.ticks(tmp, loaded("h2", "a.kt", "b.kt"), writing = false)
        assertEquals(setOf("a.kt"), edited.ticked)
        assertEquals(emptySet<String>(), edited.returned)
    }

    private fun initGitRepo(dir: Path) {
        runShell(dir, "git init -q && git config user.email dev@test.local && git config user.name Dev")
        (dir / "initial.txt").writeText("seed\n")
        runShell(dir, "git add -A && git commit -q -m init")
    }

    private operator fun Path.div(name: String): Path = resolve(name)

    private fun runShell(cwd: Path, cmd: String) {
        cwd.createDirectories()
        val proc = ProcessBuilder("sh", "-c", cmd)
            .directory(cwd.toFile())
            .redirectErrorStream(true)
            .start()
        val out = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()
        check(exit == 0) { "Command failed (exit=$exit): $cmd\n$out" }
    }
}
