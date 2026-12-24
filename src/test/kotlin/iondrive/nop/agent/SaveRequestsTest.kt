package iondrive.nop.agent

import iondrive.nop.terminal.Posix
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** What a private session's agent can have written, and that the user's approval is the only way to it. */
class SaveRequestsTest {
    private val open = mutableListOf<AutoCloseable>()

    @AfterEach
    fun cleanUp() = open.asReversed().forEach { it.close() }

    private val requests = SaveRequests().also { open += it }

    private fun ask(file: Path, text: String, on: SaveRequests = requests): CompletableFuture<SaveRequests.Answer> =
        CompletableFuture.supplyAsync { on.ask(file.toString(), text.toByteArray(), 30_000) }

    private fun next(on: SaveRequests = requests): SaveRequests.Request {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (on.waiting.isEmpty()) {
            assertTrue(System.nanoTime() < until, "nothing was asked for")
            Thread.sleep(10)
        }
        return on.waiting.first()
    }

    private fun SaveRequests.approve(request: SaveRequests.Request) = approve(request, request.found)

    private fun <T> CompletableFuture<T>.now(): T = get(30, TimeUnit.SECONDS)

    @Test
    fun `nothing is written until it is approved`(@TempDir dir: Path) {
        val file = dir.toRealPath().resolve("notes/plum.txt")
        val answer = ask(file, "ripe\n")
        val request = next()
        assertEquals(file, request.found.file)
        assertNull(request.found.content)
        assertFalse(Files.exists(file.parent))
        requests.approve(request)
        assertTrue(answer.now().saved)
        assertEquals("ripe\n", Files.readString(file))
        assertTrue(requests.waiting.isEmpty())
    }

    @Test
    fun `a declined file is left alone`(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("plum.txt"), "ripe")
        val answer = ask(file, "eaten")
        requests.decline(next())
        assertFalse(answer.now().saved)
        assertEquals("ripe", Files.readString(file))
        assertTrue(requests.waiting.isEmpty())
    }

    @Test
    fun `a file keeps its permissions`(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("pick.sh"), "one")
        val permissions = PosixFilePermissions.fromString("rwxr-x---")
        Files.setPosixFilePermissions(file, permissions)
        val answer = ask(file, "two")
        requests.approve(next())
        assertTrue(answer.now().saved)
        assertEquals(permissions, Files.getPosixFilePermissions(file))
    }

    @Test
    fun `a file that changed after it was shown is shown again instead`(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("plum.txt"), "ripe")
        val answer = ask(file, "eaten")
        val request = next()
        Files.writeString(file, "picked")
        requests.approve(request)
        assertEquals("picked", Files.readString(file))
        assertFalse(answer.isDone)
        assertEquals("picked", request.found.content?.decodeToString())
        requests.approve(request)
        assertTrue(answer.now().saved)
        assertEquals("eaten", Files.readString(file))
    }

    @Test
    fun `a link is shown as where it leads, and one put there later is not followed`(@TempDir tmp: Path) {
        val dir = tmp.toRealPath()
        val real = Files.writeString(dir.resolve("orchard.txt"), "ripe")
        val link = Files.createSymbolicLink(dir.resolve("harmless.txt"), real)
        ask(link, "eaten")
        assertEquals(real, next().found.file)
        requests.decline(next())

        val fresh = dir.resolve("fresh.txt")
        ask(fresh, "eaten")
        val request = next()
        Files.createSymbolicLink(fresh, real)
        requests.approve(request)
        assertEquals("ripe", Files.readString(real))
        assertEquals(real, request.found.file)
    }

    @Test
    fun `asking again takes up the same request, and hears an answer given meanwhile`(@TempDir dir: Path) {
        val file = dir.resolve("plum.txt")
        val content = "ripe".toByteArray()
        assertFalse(requests.ask(file.toString(), content, 1).saved)
        assertFalse(requests.ask(file.toString(), content, 1).saved)
        val request = requests.waiting.single()
        requests.decline(request)
        assertTrue("declined" in requests.ask(file.toString(), content, 1).text)
        // Heard once. After that it is a new request, as when the user has changed their mind.
        requests.ask(file.toString(), content, 1)
        requests.approve(requests.waiting.single())
        assertEquals("ripe", Files.readString(file))
        assertTrue(requests.ask(file.toString(), content, 1).saved)
        assertTrue(requests.waiting.isEmpty())
    }

    @Test
    fun `what cannot be shown for what it is, or is not a file, is never put to the user`(@TempDir dir: Path) {
        val folder = Files.createDirectories(dir.resolve("folder"))
        val big = Files.write(dir.resolve("big"), ByteArray(SaveRequests.MAX_BYTES + 1))
        val broken = Files.createSymbolicLink(dir.resolve("broken"), dir.resolve("nowhere"))
        val refused = listOf("$folder", "$big", "$broken", "$big/under", "plum.txt", "/proc/self/mem", "/dev/null", "$dir/a\u202Eb", "$dir/a\nb")
        for (path in refused) {
            assertFalse(requests.ask(path, byteArrayOf(1), 1).saved, path)
            assertTrue(requests.waiting.isEmpty(), path)
        }
    }

    @Test
    fun `only so many can wait at once`(@TempDir dir: Path) {
        repeat(SaveRequests.MAX_WAITING + 3) { requests.ask(dir.resolve("$it").toString(), byteArrayOf(1), 1) }
        assertEquals(SaveRequests.MAX_WAITING, requests.waiting.size)
    }

    private fun preview(old: String?, new: String) =
        SavePreview.of(old?.toByteArray(), new.toByteArray())!!.lines.map { "${it.kind.name.first()}${it.text}" }

    @Test
    fun `a preview shows each change with the lines around it`() {
        val old = (1..20).joinToString("") { "line $it\n" }
        assertEquals(
            listOf("S6 unchanged lines", "Sline 7", "Sline 8", "Sline 9", "Rline 10", "Aplum", "Sline 11", "Sline 12", "Sline 13", "S7 unchanged lines"),
            preview(old, old.replace("line 10\n", "plum\n")),
        )
        assertEquals(listOf("Aone", "A", "Atwo"), preview(null, "one\n\ntwo\n"))
        assertEquals(listOf("Rone"), preview("one\n", ""))
    }

    @Test
    fun `a preview shows what usually goes unseen`() {
        assertEquals(listOf("Rone\\r", "Aone"), preview("one\r\n", "one\n"))
        assertEquals(listOf("Rone", "Aone  (no newline at the end)"), preview("one\n", "one"))
        assertEquals(listOf("Aa\\u{202e}b\\u{200b}\\u{1b}[8m"), preview(null, "a\u202Eb\u200B\u001B[8m\n"))
        val long = "x".repeat(5_000)
        assertEquals(long, SavePreview.of(null, "$long\n".toByteArray())!!.lines.joinToString("") { it.text })
        assertNull(SavePreview.of(null, byteArrayOf(1, 0, 2)))
        assertNull(SavePreview.of(byteArrayOf(-1, -2), "text".toByteArray()))
    }

    // From here on, in the real sandbox.

    private fun privateRun(): PrivateRun {
        assumeTrue(PrivateRun.unavailable() == null, PrivateRun.unavailable())
        return PrivateRun.create().also { open += it }
    }

    private fun PrivateRun.sh(script: String, project: Path): CompletableFuture<String> {
        val command = wrap(
            AgentCommand(listOf("/bin/sh", "-c", script), mapOf("ANTHROPIC_BASE_URL" to "http://127.0.0.1:9"), null),
            Account("local-birch", Provider.Local, "/nowhere/home"),
            project.toFile(),
        )
        val process = ProcessBuilder(command.argv).redirectErrorStream(true).apply { environment().putAll(command.env) }.start()
        open += AutoCloseable { process.destroyForcibly() }
        process.outputStream.close()
        return CompletableFuture.supplyAsync { process.inputStream.use { it.readBytes().decodeToString().trim() } }
    }

    @Test
    fun `a command in the sandbox has a file saved by asking`(@TempDir tmp: Path) {
        val project = tmp.toRealPath()
        val file = Files.writeString(project.resolve("plum.txt"), "ripe\n")
        val run = privateRun()
        val output = run.sh("echo eaten > /tmp/new; /run/nop-save /tmp/new plum.txt; echo \$?", project)
        val request = next(run.saves)
        assertEquals(file, request.found.file)
        assertEquals("ripe\n", Files.readString(file))
        run.saves.approve(request)
        assertEquals("Saved $file.\n0", output.now())
        assertEquals("eaten\n", Files.readString(file))
    }

    @Test
    fun `a command in the sandbox is told no`(@TempDir tmp: Path) {
        val run = privateRun()
        val output = run.sh("echo eaten > /tmp/new; /run/nop-save /tmp/new plum.txt; echo \$?", tmp)
        run.saves.decline(next(run.saves))
        assertTrue(output.now().startsWith("The user declined"), output.now())
        assertTrue(output.now().endsWith("\n1"), output.now())
        assertFalse(Files.exists(tmp.resolve("plum.txt")))
    }

    @Test
    fun `a file of the largest size arrives whole, and a larger one is refused`(@TempDir tmp: Path) {
        val run = privateRun()
        val write = "/usr/bin/python3 -I -c 'open(\"/tmp/new\",\"wb\").write(bytes(range(256))*4*1024*2)'"
        val output = run.sh("$write; /run/nop-save /tmp/new most; echo x >> /tmp/new; /run/nop-save /tmp/new more", tmp)
        val request = next(run.saves)
        run.saves.approve(request)
        assertTrue(output.now().endsWith("too large to show the user."), output.now())
        val all = ByteArray(256) { it.toByte() }
        val saved = Files.readAllBytes(tmp.resolve("most"))
        assertEquals(SaveRequests.MAX_BYTES, saved.size)
        assertArrayEquals(all, saved.copyOfRange(saved.size - 256, saved.size))
        assertFalse(Files.exists(tmp.resolve("more")))
    }

    @Test
    fun `sockets and pipes on the disk lead nowhere, and the session's own still work`(@TempDir tmp: Path) {
        val run = privateRun()
        assumeTrue(Posix.landlockVersion() >= PrivateRun.LANDLOCK_SOCKETS)
        assertNull(PrivateRun.gap)
        // In the checkout, since a session may write in the /tmp that [tmp] is in.
        val project = Files.createTempDirectory(Files.createDirectories(Path.of("build/tmp").toAbsolutePath()), "ps")
        open += AutoCloseable { project.toFile().deleteRecursively() }
        for (dir in listOf(tmp, project)) {
            open += ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(dir.resolve("s.sock")))
        }
        assertEquals(0, ProcessBuilder("mkfifo", project.resolve("pipe").toString()).start().waitFor())
        // Something has to have the pipe open for a write to it to go through.
        open += java.io.RandomAccessFile(project.resolve("pipe").toFile(), "rw")
        val script = """/usr/bin/python3 -I - <<'END'
import os, socket
def attempt(name, what):
    try:
        what()
        print(name, "open")
    except OSError as error:
        print(name, error.strerror)
attempt("socket", lambda: socket.socket(socket.AF_UNIX).connect("s.sock"))
if os.path.exists("pipe"):
    attempt("pipe", lambda: os.open("pipe", os.O_WRONLY | os.O_NONBLOCK))
own = socket.socket(socket.AF_UNIX)
own.bind("/tmp/own.sock")
own.listen()
attempt("own", lambda: socket.socket(socket.AF_UNIX).connect("/tmp/own.sock"))
attempt("null", lambda: open("/dev/null", "w"))
END"""
        assertEquals("socket Permission denied\npipe Permission denied\nown open\nnull open", run.sh(script, project).now())
        assertEquals("socket Permission denied\nown open\nnull open", run.sh(script, tmp).now())
    }
}
