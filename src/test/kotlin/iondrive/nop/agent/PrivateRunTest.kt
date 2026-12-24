package iondrive.nop.agent

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** What a private session may leave behind, and what its commands can reach. Runs the real sandbox. */
class PrivateRunTest {
    private val local = Account("local-birch", Provider.Local, "/nowhere/home")
    private val open = mutableListOf<AutoCloseable>()

    @AfterEach
    fun cleanUp() = open.asReversed().forEach { it.close() }

    private fun privateRun(): PrivateRun {
        assumeTrue(PrivateRun.unavailable() == null, PrivateRun.unavailable())
        return PrivateRun.create().also { open += it }
    }

    private fun server(reply: String): HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            val body = "$reply ${exchange.requestURI}".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
        open += AutoCloseable { stop(0) }
    }

    private fun PrivateRun.sh(script: String, project: Path, endpoint: String? = "http://127.0.0.1:9", account: Account = local): String {
        val env = endpoint?.let { mapOf("ANTHROPIC_BASE_URL" to it) }.orEmpty()
        return start(AgentCommand(listOf("/bin/sh", "-c", script), env, null), project, account)
    }

    private fun PrivateRun.start(unwrapped: AgentCommand, project: Path, account: Account): String {
        val command = wrap(unwrapped, account, project.toFile())
        val output = Files.createTempFile("private-run", ".out")
        try {
            val process = ProcessBuilder(command.argv).redirectErrorStream(true).redirectOutput(output.toFile())
                .apply { environment().putAll(command.env) }.start()
            process.outputStream.close()
            val finished = process.waitFor(60, TimeUnit.SECONDS)
            if (!finished) process.descendants().forEach { it.destroyForcibly() }
            assertTrue(finished, "the sandbox did not close when its command had finished")
            return Files.readString(output).trim()
        } finally {
            Files.deleteIfExists(output)
        }
    }

    @Test
    fun `a command can read the project but not change it`(@TempDir project: Path) {
        Files.writeString(project.resolve("notes.txt"), "the plan")
        val output = privateRun().sh("cat notes.txt; echo more >> notes.txt; touch new.txt; echo done", project)
        assertTrue(output.startsWith("the plan"), output)
        assertTrue(output.endsWith("done"), output)
        assertEquals("the plan", Files.readString(project.resolve("notes.txt")))
        assertFalse(Files.exists(project.resolve("new.txt")))
    }

    @Test
    fun `what a command writes stays in memory and goes with the session`(@TempDir project: Path) {
        val run = privateRun()
        val name = "private-run-test-${System.nanoTime()}"
        val output = run.sh("echo kept > ~/$name; echo gone > /tmp/$name; cat ~/$name /tmp/$name", project)
        assertEquals("kept\ngone", output)
        val home = run.account(local).homePath
        assertTrue(Files.exists(home.resolve(name)))
        assertFalse(Files.exists(Path.of("/tmp", name)))
        assertTrue(PrivateRun.inMemory(home))
        run.close()
        assertFalse(Files.exists(run.dir))
    }

    @Test
    fun `only the model server can be reached`(@TempDir project: Path) {
        val other = server("other")
        val model = server("model")
        val fetch = "/usr/bin/python3 -I -c 'import sys,urllib.request as r; print(r.urlopen(sys.argv[1], timeout=5).read().decode())'"
        val output = privateRun().sh(
            "$fetch \"\$ANTHROPIC_BASE_URL/v1/models\"; $fetch http://127.0.0.1:${other.address.port}/ 2>/dev/null || echo refused",
            project,
            "http://127.0.0.1:${model.address.port}/api",
        )
        assertEquals("model /api/v1/models\nrefused", output)
    }

    @Test
    fun `a command left in the background ends with the CLI`(@TempDir project: Path) {
        val run = privateRun()
        // Long enough to outlast the wait in [sh] many times over, and unlike anything else running.
        val seconds = "86${System.nanoTime() % 1_000_000}"
        assertEquals("started", run.sh("setsid sleep $seconds >/dev/null 2>&1 & sleep 0.2; echo started", project))
        val left = ProcessHandle.allProcesses().filter { it.info().arguments().orElse(emptyArray()).contentEquals(arrayOf(seconds)) }
        assertEquals(0, left.count())
    }

    @Test
    fun `a crash is not offered to the crash collector`(@TempDir project: Path) {
        assertEquals("1", privateRun().sh("/usr/bin/python3 -I -c 'import resource; print(resource.getrlimit(resource.RLIMIT_CORE)[1])'", project))
    }

    @Test
    fun `a crash of nop itself is not offered to the crash collector either`() {
        privateRun()
        val limit = Files.readAllLines(Path.of("/proc/self/limits")).single { it.startsWith("Max core file size") }
        assertEquals("1", limit.removePrefix("Max core file size").trim().split(Regex("\\s+")).first())
    }

    @Test
    fun `starting up clears what a dead nop left and nothing a live one has`(@TempDir root: Path) {
        val live = ProcessHandle.current().parent().orElseThrow()
        val started = live.info().startInstant().orElseThrow().toEpochMilli()
        val kept = Files.createDirectories(root.resolve("${live.pid()}-$started-aaaa"))
        val reused = Files.createDirectories(root.resolve("${live.pid()}-${started - 5000}-bbbb").resolve("home")).parent
        Files.writeString(reused.resolve("home/talk.jsonl"), "words")
        val mine = Files.createDirectories(root.resolve("${ProcessHandle.current().pid()}-1-cccc"))
        PrivateRun.sweep(root)
        assertTrue(Files.exists(kept))
        assertFalse(Files.exists(reused))
        assertFalse(Files.exists(mine))
    }

    @Test
    fun `a private tab is never saved or listed`(@TempDir project: Path) {
        assumeTrue(PrivateRun.unavailable() == null)
        val sessions = AgentSessions()
        val session = sessions.open(project.toFile(), local, isPrivate = true)
        val folder = session.log.file.parent
        try {
            assertTrue(PrivateRun.inMemory(session.log.file))
            assertFalse(Files.exists(EventLog.sessionsDir().resolve("${session.sessionId}.jsonl")))
            assertEquals(local.home, session.account.home)
            assertNull(session.asOpenAgent())
            assertNull(session.resumeCommand())
            val argv = session.run.command.argv
            assertTrue("--strict-mcp-config" in argv)
            assertFalse("--mcp-config" in argv)
            assertTrue(PrivateRun.INSTRUCTIONS in argv)
            assertFalse(Files.exists(Path.of(local.home)))
        } finally {
            sessions.close(session.sessionId)
        }
        assertFalse(Files.exists(folder))
    }

    @Test
    fun `answers already given to the CLI are not asked for again, and nothing else comes with them`(@TempDir tmp: Path) {
        assumeTrue(PrivateRun.unavailable() == null)
        val project = Files.createDirectories(tmp.resolve("orchard"))
        val home = Files.createDirectories(tmp.resolve("home"))
        Files.writeString(home.resolve("settings.json"), """{"skipDangerousModePermissionPrompt":true,"hooks":{"Stop":[]}}""")
        Files.writeString(
            home.resolve(".claude.json"),
            """{"userID":"u1","projects":{"$project":{"hasTrustDialogAccepted":true,"history":["hi"]},"/elsewhere":{"hasTrustDialogAccepted":true}}}""",
        )
        val sessions = AgentSessions()
        val session = sessions.open(project.toFile(), local.copy(home = home.toString()), isPrivate = true)
        try {
            val settings = Files.readString(session.log.file.parent.resolve("home-1/settings.json"))
            val config = Files.readString(session.log.file.parent.resolve("home-1/.claude.json"))
            assertTrue("skipDangerousModePermissionPrompt" in settings, settings)
            assertFalse("hooks" in settings, settings)
            assertTrue(project.toString() in config && "hasTrustDialogAccepted" in config, config)
            for (other in listOf("/elsewhere", "history", "u1")) assertFalse(other in config, config)
        } finally {
            sessions.close(session.sessionId)
        }
    }

    @Test
    fun `Codex is not asked again about a trusted folder either`(@TempDir tmp: Path) {
        val project = tmp.resolve("orchard")
        val from = Account("codex-birch", Provider.OpenAI, tmp.resolve("real").toString())
        val to = from.copy(home = tmp.resolve("private").toString())
        Files.writeString(
            Files.createDirectories(tmp.resolve("real/.codex")).resolve("config.toml"),
            listOf(
                "model = \"model-cedar\"", "notify = [\"a-program\"]",
                "[projects.\"$project\"]", "trust_level = \"trusted\"",
                "[projects.\"/elsewhere\"]", "trust_level = \"trusted\"",
                "[mcp_servers.plum]", "command = \"another-program\"",
            ).joinToString("\n"),
        )
        VendorConfig.carryAnswers(from, to, project)
        assertEquals(
            listOf("model = \"model-cedar\"", "[projects.\"$project\"]", "trust_level = \"trusted\""),
            Files.readAllLines(tmp.resolve("private/.codex/config.toml")),
        )
    }

    @Test
    fun `a cloud session reaches its provider's hosts and no others`(@TempDir project: Path) {
        val run = privateRun()
        val refused = java.util.concurrent.CopyOnWriteArrayList<String>()
        run.onRefused = { refused += it }
        val ask = """/usr/bin/python3 -I -c '
import socket,sys
for host in sys.argv[1:]:
    s=socket.create_connection(("127.0.0.1",8000))
    s.sendall(("CONNECT "+host+" HTTP/1.1\r\n\r\n").encode())
    print(s.recv(100).decode().split(" ")[1])
'"""
        val output = run.sh("$ask example.invalid:443 api.anthropic.com:80 127.0.0.1:443; echo \$HTTPS_PROXY", project, null, cloud(project))
        assertEquals("403\n403\n403\nhttp://127.0.0.1:8000", output)
        assertEquals(listOf("example.invalid:443", "api.anthropic.com:80", "127.0.0.1:443"), refused)
    }

    @Test
    fun `a secure model server is reached through the proxy and nothing else is`(@TempDir project: Path) {
        val model = server("model")
        // Plain text behind the tunnel is enough: nop passes on whatever is said once it is open.
        val ask = """/usr/bin/python3 -I -c '
import socket
s=socket.create_connection(("127.0.0.1",8000))
s.sendall(b"CONNECT 127.0.0.1:${model.address.port} HTTP/1.1\r\n\r\n")
print(s.recv(100).decode().split(" ")[1])
s.sendall(b"GET /hello HTTP/1.0\r\n\r\n")
d=b""
while True:
    b=s.recv(999)
    if not b: break
    d+=b
print(d.decode().split("\r\n")[-1])
'"""
        assertEquals("200\nmodel /hello", privateRun().sh(ask, project, "https://127.0.0.1:${model.address.port}"))
    }

    @Test
    fun `a sign-in renewed on either side reaches the other`(@TempDir tmp: Path) {
        val original = tmp.resolve("real.json")
        val copy = tmp.resolve("private/copy.json")
        Files.writeString(original, """{"token":"one","other":{"id":"x"}}""")
        val signIn = PrivateRun.SignIn(original, copy)
        signIn.sync()
        assertEquals(Files.readString(original), Files.readString(copy))

        Files.writeString(copy, """{"token":"two","other":{"id":"x"}}""")
        signIn.sync()
        assertEquals("""{"token":"two","other":{"id":"x"}}""", Files.readString(original))

        Files.writeString(original, """{"token":"three","other":{"id":"x"}}""")
        signIn.sync()
        assertEquals(Files.readString(original), Files.readString(copy))
    }

    @Test
    fun `signing out or a half-written file in a private session leaves the account signed in`(@TempDir tmp: Path) {
        val original = tmp.resolve("real.json")
        val copy = tmp.resolve("private/copy.json")
        val text = """{"token":"one","other":{"id":"x"}}"""
        Files.writeString(original, text)
        val signIn = PrivateRun.SignIn(original, copy)
        signIn.sync()
        for (broken in listOf("", "{}", """{"token":"two","oth""", """{"token":"","other":{"id":"x"}}""", """{"token":"two"}""")) {
            Files.writeString(copy, broken)
            signIn.sync()
            assertEquals(text, Files.readString(original), broken)
        }
        Files.delete(copy)
        signIn.sync()
        assertEquals(text, Files.readString(original))
    }

    @Test
    fun `every provider's private session keeps its files in memory`(@TempDir tmp: Path) {
        assumeTrue(PrivateRun.unavailable() == null)
        val project = Files.createDirectories(tmp.resolve("orchard"))
        for (provider in Provider.entries) {
            val account = Account("birch", provider, tmp.resolve("home-$provider").toString())
            val sessions = AgentSessions()
            val session = sessions.open(project.toFile(), account, isPrivate = true)
            try {
                val command = session.run.command
                assertTrue(command.env.values.none { it.startsWith(account.home) }, "$provider: ${command.env}")
                assertTrue(command.env.values.any { it.startsWith(session.log.file.parent.toString()) }, "$provider: ${command.env}")
                assertFalse(Files.exists(account.homePath), "$provider wrote in the account's own home")
                assertTrue(command.argv.none { SharedMemory.dir().toString() in it }, "$provider was given the shared memory")
            } finally {
                sessions.close(session.sessionId)
            }
        }
    }

    @Test
    fun `a private session moves to another account without leaving memory`(@TempDir tmp: Path) {
        assumeTrue(PrivateRun.unavailable() == null)
        val sessions = AgentSessions()
        val session = onEdt { sessions.open(tmp.toFile(), local, isPrivate = true) }
        try {
            val folder = session.log.file.parent
            val draft = session.handoverDraft(cloud(tmp))
            assertTrue(draft.isPrivate)
            onEdt { sessions.handOver(session, draft) }
            waitFor { session.account.name == "claude-birch" }
            assertTrue(session.isPrivate)
            assertEquals(listOf(session), sessions.sessions.toList())
            assertTrue(session.run.command.argv.any { folder.toString() in it }, "the summary is not in memory")
            assertTrue(session.run.command.env.values.any { it.startsWith(folder.toString()) })
        } finally {
            onEdt { sessions.close(session.sessionId) }
        }
    }

    @Test
    fun `an ordinary session handed over as private goes to a private tab in its place`(@TempDir tmp: Path) {
        assumeTrue(PrivateRun.unavailable() == null)
        val sessions = AgentSessions()
        val (first, source) = onEdt { List(2) { sessions.open(tmp.toFile(), cloud(tmp), title = "orchard $it") } }
        val last = onEdt { sessions.open(tmp.toFile(), cloud(tmp)) }
        try {
            onEdt { sessions.handOver(source, source.handoverDraft(local, toPrivate = true)) }
            waitFor { source !in sessions.sessions }
            val opened = sessions.sessions[1]
            assertEquals(listOf(first, opened, last), sessions.sessions.toList())
            assertTrue(opened.isPrivate)
            assertEquals("orchard 1", opened.title)
            assertEquals("local-birch", opened.account.name)
            val folder = opened.log.file.parent
            val seed = opened.run.command.argv.last()
            assertTrue(folder.toString() in seed, seed)
            assertEquals(1, Files.list(folder).use { files -> files.filter { it.fileName.toString() in seed }.count() })
            assertEquals(last.sessionId, sessions.selectedId)
        } finally {
            onEdt { sessions.sessions.toList().forEach { sessions.close(it.sessionId) } }
        }
    }

    @Test
    fun `what the user adds to a private handover's prompt stays out of the command line`(@TempDir tmp: Path) {
        assumeTrue(PrivateRun.unavailable() == null)
        val sessions = AgentSessions()
        val source = onEdt { sessions.open(tmp.toFile(), cloud(tmp)) }
        try {
            val draft = source.handoverDraft(local, toPrivate = true)
            onEdt { sessions.handOver(source, draft.copy(prompt = draft.prompt + " Mention the quince.")) }
            waitFor { source !in sessions.sessions }
            val opened = sessions.sessions.single()
            val argv = opened.run.command.argv
            assertTrue(argv.none { "quince" in it }, argv.toString())
            val file = Path.of(argv.last().substringAfter("Read my message in ").substringBefore(" and do"))
            assertEquals(opened.log.file.parent, file.parent)
            val prompt = Files.readString(file)
            assertTrue(prompt.endsWith("Mention the quince."), prompt)
            assertTrue(Files.exists(Path.of(prompt.substringAfter("Read the brief at ").substringBefore(", verify"))), prompt)
        } finally {
            onEdt { sessions.sessions.toList().forEach { sessions.close(it.sessionId) } }
        }
    }

    @Test
    fun `a file can be moved from one folder to another`(@TempDir project: Path) {
        val script = "mkdir /tmp/a /tmp/b; echo plum > /tmp/a/f; /usr/bin/python3 -c 'import os; os.rename(\"/tmp/a/f\", \"/tmp/b/f\")'; cat /tmp/b/f"
        assertEquals("plum", privateRun().sh(script, project))
    }

    /** The backend here does as Codex's does: its socket is in a folder it makes in `/tmp`, with a link to it where it was asked for. */
    @Test
    fun `nop reaches a Codex backend in the sandbox, by a socket the session cannot replace`(@TempDir project: Path) {
        val run = privateRun()
        val codex = project.resolve("codex")
        Files.writeString(codex, """
            #!/usr/bin/python3 -I
            import glob, os, socket, sys, time
            if sys.argv[1] == "app-server":
                os.mkdir("/tmp/backend")
                listener = socket.socket(socket.AF_UNIX)
                listener.bind("/tmp/backend/real")
                listener.listen()
                os.symlink("/tmp/backend/real", sys.argv[3].removeprefix("unix://"))
                while True:
                    client, _ = listener.accept()
                    while said := client.recv(100):
                        client.sendall(b"heard " + said)
                    client.close()
                    open("/tmp/reached", "w").close()
            def attempt(name, what):
                try:
                    what()
                    print(name, "done")
                except OSError as error:
                    print(name, error.strerror)
            def replace(made):
                os.symlink("/tmp/backend/real", made + ".link")
                os.rename(made + ".link", made)
            for folder in ("${run.control}", "/nop-control"):
                [made] = glob.glob(folder + "/*.sock")
                attempt("remove", lambda: os.unlink(made))
                attempt("replace", lambda: replace(made))
            attempt("move the folder", lambda: os.rename("${run.control}", "${run.dir}/aside"))
            for _ in range(3000):
                if os.path.exists("/tmp/reached"): break
                time.sleep(0.01)
        """.trimIndent())
        codex.toFile().setExecutable(true)
        val account = Account("codex-birch", Provider.OpenAI, project.resolve("none").toString())
        val command = CodexLaunch.wrap(
            AgentCommand(listOf(codex.toString()), mapOf("HOME" to run.account(account).home), null),
            Path.of("/tmp"), run.dir, reachedIn = run.control,
        )
        val output = CompletableFuture.supplyAsync { run.start(command, project, account) }
        val socket = UnixDomainSocketAddress.of(command.env.getValue(CodexLaunch.SOCKET_ENV))
        var heard = ""
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        // The sandbox's end is there before the backend has made its own, and closes what comes too soon.
        while (heard.isEmpty() && !output.isDone && System.nanoTime() < until) {
            heard = runCatching {
                SocketChannel.open(socket).use {
                    it.write(ByteBuffer.wrap("plum".toByteArray()))
                    val reply = ByteBuffer.allocate(100)
                    it.read(reply)
                    String(reply.array(), 0, reply.position())
                }
            }.getOrDefault("")
            if (heard.isEmpty()) Thread.sleep(10)
        }
        val said = output.get(60, TimeUnit.SECONDS)
        assertEquals("heard plum", heard, said)
        assumeTrue(iondrive.nop.terminal.Posix.landlockVersion() > 1)
        assertEquals(
            listOf("remove Read-only file system", "replace Read-only file system", "remove Permission denied",
                "replace Permission denied", "move the folder Device or resource busy"),
            said.lines(),
        )
    }

    private fun cloud(dir: Path) = Account("claude-birch", Provider.Anthropic, dir.resolve("claude-home").toString())

    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        java.awt.EventQueue.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun waitFor(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!onEdt(condition)) {
            assertTrue(System.nanoTime() < until, "timed out")
            Thread.sleep(20)
        }
    }
}
