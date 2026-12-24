package iondrive.nop.agent

import iondrive.nop.Log
import iondrive.nop.terminal.Posix
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Where a private session lives: a folder in memory, and a sandbox that gives its CLI nowhere else
 * to write and nobody but its model's provider to talk to. Any account can run one.
 *
 * The folder stands in for everything a session normally leaves on disk — the CLI's home, with the
 * conversation it files there, and nop's own log of the session — so whatever reads those goes on
 * working while the tab is open, and deleting the folder is what ends it. The sandbox is what makes
 * that hold for the commands the agent runs, which no setting of the CLI's governs: the disk is
 * mounted read-only, and `/tmp` is memory that goes with the process.
 *
 * The session has no network of its own. The way out is a socket in the folder: nop listens on it and
 * decides where each connection goes ([Exit]), and [INSIDE], the first thing to run in the sandbox,
 * offers the same connection to the CLI as an ordinary local port.
 *
 * The one thing it shares with the account is its sign-in, kept the same in both places by [SignIn].
 *
 * What this does not cover: memory itself. The kernel may swap any of it out, and nop holds what is on
 * screen in its own. Nor what the provider keeps of what it is sent.
 *
 * Nor is it hidden from the computer it runs on. Another program of the same user can read the folder
 * and look at the screen, root can read anything, and every user can see the arguments of the commands
 * the agent runs while they run.
 */
class PrivateRun private constructor(val dir: Path) : AutoCloseable {

    val logFile: Path = dir.resolve("session.jsonl")

    /** For images dropped on or snipped into the tab, where the CLI can see them and they go when it does. */
    val images: Path = dir.resolve("images")
    private val socket: Path = dir.resolve("model.sock")

    /** One for each account the session has run on, by name: two of one provider keep the same files. */
    private val homes = ConcurrentHashMap<String, Path>()
    private val signIns = ConcurrentHashMap<String, SignIn>()
    @Volatile private var closed = false
    private var listener: ServerSocketChannel? = null
    private val connections: MutableSet<SocketChannel> = ConcurrentHashMap.newKeySet()

    /** [account] keeping its files here rather than in its own home, and signed in as it is there. */
    @Synchronized
    fun account(account: Account): Account {
        val home = homes.getOrPut(account.name) { OwnerOnly.directory(dir.resolve("home-${homes.size + 1}")) }
        val own = account.copy(home = home.toString())
        if (account.provider != Provider.Local && Files.isRegularFile(account.credentialFile)) {
            signIns.computeIfAbsent(account.name) { SignIn(account.credentialFile, own.credentialFile) }.sync()
            if (signIns.size == 1) keepSignedIn()
        }
        return own
    }

    private val prompts = AtomicInteger()

    /**
     * What to start the CLI with so that it is asked [prompt]. Every user of this computer can read a
     * running program's arguments, so the prompt goes in a file here and they name only the file. The
     * one nop writes for a handover does no more than that already, and is passed as it is.
     */
    fun opening(prompt: String): String {
        if (Handoff.isSeedPrompt(prompt, dir)) return prompt
        val file = OwnerOnly.file(dir.resolve("prompt-${prompts.incrementAndGet()}.md"))
        Files.writeString(file, prompt)
        return "Read my message in $file and do what it says."
    }

    private var keeper: Thread? = null

    private fun keepSignedIn() {
        if (keeper != null) return
        keeper = thread(isDaemon = true, name = "private-sign-in") {
            while (!closed) {
                signIns.values.forEach(SignIn::sync)
                Thread.sleep(SIGN_IN_CHECK_MS)
            }
        }
    }

    /** [command], which runs [account]'s CLI, run inside the sandbox. */
    fun wrap(command: AgentCommand, account: Account, projectDir: File): AgentCommand {
        val inside = "http://127.0.0.1:$INSIDE_PORT"
        val server = command.env[BASE_URL]?.let(::URI)
        val env = if (server?.scheme == "http") {
            listen(Exit.Server(server.host.removeSurrounding("[", "]"), if (server.port > 0) server.port else 80))
            mapOf(BASE_URL to "$inside${server.rawPath.orEmpty()}")
        } else {
            listen(Exit.Hosts(server?.let { setOf("${it.host}:${if (it.port > 0) it.port else 443}") } ?: hosts(account.provider)))
            PROXY_ENV.associateWith { inside } + mapOf("NO_PROXY" to "localhost,127.0.0.1", "no_proxy" to "localhost,127.0.0.1")
        }
        val programs = listOfNotNull(Path.of(command.argv.first()), CliTools.locate(account.provider))
        return command.copy(
            argv = sandbox(projectDir.toPath().toAbsolutePath(), programs, account(account).homePath) +
                listOf(PYTHON, "-I", "-c", INSIDE, socket.toString(), INSIDE_PORT.toString()) + command.argv,
            env = command.env + env + mapOf("DISABLE_AUTOUPDATER" to "1", "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC" to "1"),
        )
    }

    private fun sandbox(project: Path, programs: List<Path>, home: Path): List<String> = buildList {
        add(BWRAP)
        for (kind in listOf("user", "net", "pid", "ipc", "uts")) add("--unshare-$kind")
        // [INSIDE] as the first process: when it exits, the kernel kills whatever else is in here.
        add("--as-pid-1")
        // Named one by one rather than as `/`: a network share that has stopped answering would hang
        // the start, and `/run` and `/tmp` hold the sockets of programs that could write for it.
        for (path in SYSTEM) addAll(listOf("--ro-bind-try", path, path))
        for (name in listOf("/bin", "/sbin", "/lib", "/lib32", "/lib64")) {
            val path = Path.of(name)
            if (Files.isSymbolicLink(path)) addAll(listOf("--symlink", Files.readSymbolicLink(path).toString(), name))
            else addAll(listOf("--ro-bind-try", name, name))
        }
        addAll(listOf("--proc", "/proc", "--dev", "/dev"))
        for (path in listOf("/tmp", "/var", "/run")) addAll(listOf("--tmpfs", path))
        val files = listOf(Path.of(System.getProperty("user.home")), project)
        for (path in files.distinct()) addAll(listOf("--ro-bind", path.toString(), path.toString()))
        // A CLI installed somewhere else again, under the name it is run by and where that leads.
        val places = programs.filter { it.isAbsolute }.flatMap { listOfNotNull(it, runCatching { it.toRealPath() }.getOrNull()) }
        for (path in places.map { it.parent }.distinct()) {
            // By where the folder really is as well: `/bin` is a link into `/usr`, already here as one.
            val names = listOf(path, runCatching { path.toRealPath() }.getOrDefault(path))
            if (names.none { place -> (files + SYSTEM.map(Path::of)).any(place::startsWith) }) {
                addAll(listOf("--ro-bind-try", path.toString(), path.toString()))
            }
        }
        addAll(listOf("--bind", dir.toString(), dir.toString(), "--chdir", project.toString()))
        for (name in DESKTOP_ENV) addAll(listOf("--unsetenv", name))
        // The CLI and what it runs write under HOME whatever else they are told.
        for ((name, value) in mapOf("HOME" to home.toString(), "TMPDIR" to "/tmp", "XDG_RUNTIME_DIR" to "/run")) {
            addAll(listOf("--setenv", name, value))
        }
        for (name in XDG_HOMES) addAll(listOf("--unsetenv", name))
        add("--")
    }

    /** Where a connection out of the sandbox may lead. */
    private sealed interface Exit {
        /** One server, and every connection goes to it. */
        class Server(val host: String, val port: Int) : Exit

        /**
         * Any of [allowed], each `host:port`, named by the CLI as it would to an ordinary HTTPS proxy. What
         * is said stays encrypted between the two: nop reads the name and nothing after it.
         */
        class Hosts(val allowed: Set<String>) : Exit
    }

    /** Told of each host the sandbox was refused. Only for tests: the name may say what the session is about. */
    internal var onRefused: (String) -> Unit = {}

    /** Passes connections made to [socket] on to [exit]. Replaces whatever an earlier run in this tab had. */
    private fun listen(exit: Exit) {
        stopListening()
        Files.deleteIfExists(socket)
        val opened = ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket))
        listener = opened
        thread(isDaemon = true, name = "private-model") {
            while (true) {
                val client = try { opened.accept() } catch (_: IOException) { break }
                thread(isDaemon = true, name = "private-model-connection") { forward(client, exit) }
            }
        }
    }

    private fun forward(client: SocketChannel, exit: Exit) {
        connections += client
        try {
            client.use {
                val server = when (exit) {
                    is Exit.Server -> InetSocketAddress(exit.host, exit.port)
                    is Exit.Hosts -> requested(client, exit.allowed) ?: return
                }
                SocketChannel.open(server).use { upstream ->
                    if (exit is Exit.Hosts) client.say("HTTP/1.1 200 Connection established\r\n\r\n")
                    val replies = thread(isDaemon = true, name = "private-model-replies") { pump(upstream, client) }
                    pump(client, upstream)
                    replies.join()
                }
            }
        } catch (e: IOException) {
            Log.warn("private session: lost the connection to its model: $e")
        } finally {
            connections -= client
        }
    }

    /** The server a proxy request on [client] asks for, or null when it has been refused. */
    private fun requested(client: SocketChannel, allowed: Set<String>): InetSocketAddress? {
        val head = StringBuilder()
        val byte = ByteBuffer.allocate(1)
        // One at a time, so nothing of what follows the request is taken from it.
        while (!head.endsWith("\r\n\r\n")) {
            if (head.length >= MAX_REQUEST || client.read(byte.clear()) < 0) return null
            head.append(byte.get(0).toInt().toChar())
        }
        val (method, target) = head.lineSequence().first().split(' ').let { it[0] to it.getOrElse(1) { "" } }
        if (method != "CONNECT" || target.lowercase() !in allowed) {
            onRefused(target)
            client.say("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            return null
        }
        return InetSocketAddress(target.substringBeforeLast(':'), target.substringAfterLast(':').toInt())
    }

    private fun SocketChannel.say(text: String) {
        val bytes = ByteBuffer.wrap(text.toByteArray(Charsets.US_ASCII))
        while (bytes.hasRemaining()) write(bytes)
    }

    private fun pump(from: SocketChannel, to: SocketChannel) {
        val buffer = ByteBuffer.allocate(64 * 1024)
        try {
            while (from.read(buffer.clear()) >= 0) {
                buffer.flip()
                while (buffer.hasRemaining()) to.write(buffer)
            }
        } catch (_: IOException) {
            // Either end hanging up is how a connection finishes.
        }
        runCatching { to.shutdownOutput() }
    }

    private fun stopListening() {
        runCatching { listener?.close() }
        listener = null
        connections.forEach { runCatching { it.close() } }
    }

    /** Deletes everything the session had. The CLI must have been stopped first. */
    override fun close() {
        stopListening()
        closed = true
        // The CLI may have renewed its sign-in on the way out.
        signIns.values.forEach(SignIn::sync)
        // A process killed a moment ago can still be finishing a write as the folder is emptied.
        repeat(DELETE_ATTEMPTS) {
            if (delete(dir)) return
            Thread.sleep(DELETE_RETRY_MS)
        }
        Log.warn("could not delete a private session's folder in memory: $dir")
    }

    companion object {
        private const val BWRAP = "/usr/bin/bwrap"
        private const val PYTHON = "/usr/bin/python3"
        private const val BASE_URL = "ANTHROPIC_BASE_URL"
        private const val INSIDE_PORT = 8000
        private const val MAX_REQUEST = 8 * 1024
        private const val SIGN_IN_CHECK_MS = 500L
        private val PROXY_ENV = listOf("HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy")

        /** What each provider's CLI needs to answer a prompt and to renew its sign-in. */
        private fun hosts(provider: Provider): Set<String> = when (provider) {
            Provider.Anthropic -> listOf("api.anthropic.com", "platform.claude.com")
            Provider.OpenAI -> listOf("chatgpt.com", "api.openai.com", "auth.openai.com")
            Provider.Antigravity -> listOf(
                "cloudcode-pa.googleapis.com", "daily-cloudcode-pa.googleapis.com", "oauth2.googleapis.com", "www.googleapis.com",
            )
            Provider.Local -> emptyList()
        }.map { "$it:443" }.toSet()
        private const val DELETE_ATTEMPTS = 10
        private const val DELETE_RETRY_MS = 50L

        private val SYSTEM = listOf("/usr", "/etc", "/opt", "/nix")

        /** Ways to ask a program outside the sandbox to do something. */
        private val DESKTOP_ENV = listOf(
            "DISPLAY", "WAYLAND_DISPLAY", "XAUTHORITY", "DBUS_SESSION_BUS_ADDRESS", "SSH_AUTH_SOCK", "GPG_AGENT_INFO",
        )
        private val XDG_HOMES = listOf("XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_STATE_HOME", "XDG_CACHE_HOME")

        /**
         * Runs first in the sandbox: listens on a local port, passes connections on to the socket, and
         * starts the CLI. The port is open before the CLI starts, so its first request finds it.
         *
         * It exits when the CLI does, and takes with it every command the agent left running in the
         * background, which could otherwise go on holding the conversation with no tab to stop it from.
         *
         * A core size limit of 1 rather than 0: the kernel hands a crash to a handler such as
         * systemd-coredump whatever the limit is, except at 1, which it takes to mean "not this one".
         */
        private val INSIDE = """
            import os, resource, signal, socket, sys, threading
            path, port, command = sys.argv[1], int(sys.argv[2]), sys.argv[3:]
            resource.setrlimit(resource.RLIMIT_CORE, (1, 1))
            listener = socket.socket()
            listener.bind(("127.0.0.1", port))
            listener.listen(64)
            cli = os.fork()
            if cli == 0:
                listener.close()
                os.execvp(command[0], command)
            for name in (signal.SIGINT, signal.SIGQUIT, signal.SIGTSTP):
                signal.signal(name, signal.SIG_IGN)
            def pump(source, target):
                try:
                    while data := source.recv(65536):
                        target.sendall(data)
                except OSError:
                    pass
                try:
                    target.shutdown(socket.SHUT_WR)
                except OSError:
                    pass
            def serve(client):
                with client, socket.socket(socket.AF_UNIX) as server:
                    try:
                        server.connect(path)
                    except OSError:
                        return
                    replies = threading.Thread(target=pump, args=(server, client), daemon=True)
                    replies.start()
                    pump(client, server)
                    replies.join()
            def accept():
                while True:
                    client, _ = listener.accept()
                    threading.Thread(target=serve, args=(client,), daemon=True).start()
            threading.Thread(target=accept, daemon=True).start()
            while True:
                ended, status = os.wait()
                if ended == cli:
                    code = os.waitstatus_to_exitcode(status)
                    os._exit(code if code >= 0 else 128 - code)
        """.trimIndent()

        /** What a private session's agent is told, in place of where the shared memory is. */
        const val INSTRUCTIONS: String =
            "This is a private session. The disk is read-only, including the project: you can read files but not " +
                "change them. Only /tmp and your home folder can be written to; both are in memory and are deleted " +
                "when the session ends. Commands have no internet access, and web search is not to be used. If asked to save or change a file, say that a " +
                "private session cannot, and show the content in your reply instead."

        /** Why this computer cannot run a private session, or null when it can. */
        fun unavailable(): String? = when {
            !System.getProperty("os.name").startsWith("Linux") -> "Private sessions need Linux."
            !Files.isExecutable(Path.of(BWRAP)) -> "Private sessions need bubblewrap. Install the bubblewrap package."
            !Files.isExecutable(Path.of(PYTHON)) -> "Private sessions need Python. Install the python3 package."
            memoryFolder() == null -> "Private sessions need a folder in memory, and XDG_RUNTIME_DIR is not one."
            else -> null
        }

        private fun memoryFolder(): Path? = System.getenv("XDG_RUNTIME_DIR")?.takeIf { it.isNotBlank() }
            ?.let(Path::of)?.takeIf { Files.isDirectory(it) && inMemory(it) }

        internal fun inMemory(path: Path): Boolean =
            runCatching { Files.getFileStore(path).type() in setOf("tmpfs", "ramfs") }.getOrDefault(false)

        /** Throws rather than falling back: a private session that quietly used the disk is the one thing this must not be. */
        fun create(): PrivateRun {
            unavailable()?.let { error(it) }
            return create(checkNotNull(memoryFolder()).resolve(ROOT_NAME))
        }

        internal fun create(root: Path): PrivateRun {
            OwnerOnly.directory(root)
            val run = PrivateRun(OwnerOnly.directory(root.resolve("${ownerTag()}-${UUID.randomUUID().toString().take(8)}")))
            check(inMemory(run.dir)) { "A private session's folder has to be in memory, and ${run.dir} is not." }
            OwnerOnly.directory(run.images)
            // nop holds what is on the session's screen, and a crash would have its memory saved to disk.
            // For good, not until the tab closes: closing it does not clear that memory at once.
            if (!Posix.refuseCrashDumps()) Log.warn("could not turn off crash dumps for a private session")
            return run
        }

        private const val ROOT_NAME = "nop-private"

        /** Where the folder of a session not yet started stands in a prompt shown for editing. Never created. */
        internal fun placeholder(): Path? = memoryFolder()?.resolve(ROOT_NAME)

        /** This process, told apart from an earlier one that had the same pid. */
        private fun ownerTag(of: ProcessHandle = ProcessHandle.current()): String =
            "${of.pid()}-${of.info().startInstant().map { it.toEpochMilli() }.orElse(0)}"

        /**
         * Deletes what a nop that was killed left behind. For when nop starts, before it has private
         * sessions of its own: a restart in place keeps the pid, so a folder under this process's name is
         * an earlier nop's too.
         */
        fun sweep() {
            memoryFolder()?.let { sweep(it.resolve(ROOT_NAME)) }
        }

        internal fun sweep(root: Path) {
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return
            val folders = Files.newDirectoryStream(root).use { it.toList() }
            for (folder in folders) {
                val tag = folder.fileName.toString().substringBeforeLast('-')
                val pid = tag.substringBefore('-').toLongOrNull()
                val owner = pid?.takeIf { it != ProcessHandle.current().pid() }
                    ?.let { ProcessHandle.of(it).orElse(null) }?.takeIf { it.isAlive }
                if (owner != null && ownerTag(owner) == tag) continue
                if (!delete(folder)) Log.warn("could not delete a private session left behind in memory: $folder")
            }
        }

        private fun delete(dir: Path): Boolean = runCatching {
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
                // Deepest first. Links are removed, not followed.
                Files.walk(dir).use { files -> files.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }.isSuccess
    }

    /**
     * Keeps the sign-in at [original] and the private session's [copy] of it the same.
     *
     * A copy alone would not do. A CLI renews its sign-in as it goes, and the token it renews with can
     * only be used once, so whichever of the two did not hear about it would be signed out.
     */
    internal class SignIn(original: Path, private val copy: Path) {
        private val original: Path = runCatching { original.toRealPath() }.getOrDefault(original)

        /** What both held when last looked at. */
        private var known: String? = null

        @Synchronized
        fun sync() {
            runCatching {
                val theirs = read(original) ?: return
                val ours = read(copy)
                when {
                    theirs == ours -> known = ours
                    // Renewed in here, unless it was renewed out there later still.
                    ours != null && ours != known && complete(ours, theirs) &&
                        (theirs == known || Files.getLastModifiedTime(copy) > Files.getLastModifiedTime(original)) -> put(ours, original)
                    theirs != known -> put(theirs, copy)
                }
            }.onFailure { Log.warn("could not keep a private session signed in: $it") }
        }

        private fun read(file: Path): String? = runCatching { Files.readString(file) }.getOrNull()

        private fun put(text: String, file: Path) {
            OwnerOnly.directory(file.parent)
            val staged = Files.createTempFile(file.parent, ".sign-in", ".tmp")
            Files.writeString(staged, text)
            Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            known = text
        }

        /** Whether [text] still has everything [than] does: a file half written, or signed out, is not a renewal. */
        private fun complete(text: String, than: String): Boolean {
            fun covers(new: JsonElement?, old: JsonElement): Boolean = when (old) {
                is JsonObject -> new is JsonObject && old.all { (key, value) -> covers(new[key], value) }
                is JsonPrimitive -> !old.isString || old.content.isBlank() || (new is JsonPrimitive && new.content.isNotBlank())
                else -> true
            }
            return runCatching { covers(Json.parseToJsonElement(text), Json.parseToJsonElement(than)) }.getOrDefault(false)
        }
    }
}
