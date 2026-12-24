package iondrive.nop.terminal

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.NativeLong
import com.sun.jna.Pointer
import java.nio.file.Files
import java.nio.file.Path

/**
 * The few libc calls that handing a terminal from one nop to the next needs, and that neither the JDK
 * nor pty4j exposes: reading and writing a PTY master nop did not open itself, reaping a child it did
 * not start, and replacing the running program with another while keeping chosen descriptors open.
 *
 * Linux and macOS, and only 64-bit: `size_t` is mapped as a Kotlin `Long`. That is every machine
 * nop's handover runs on; anything else never gets as far as calling these (see
 * [Handover][iondrive.nop.ipc.Handover]). The two differ in a few numbers (the ioctls, `EAGAIN`,
 * `SIG_SETMASK`) and in macOS having no `/proc`, which is answered from `/dev/fd`, `ProcessHandle` and
 * `TIOCPTYGNAME` there instead. [swap] is macOS's own.
 */
internal object Posix {
    private interface C : Library {
        fun read(fd: Int, buf: ByteArray, count: Long): Long
        fun write(fd: Int, buf: ByteArray, count: Long): Long
        fun close(fd: Int): Int
        // fcntl and ioctl are variadic, and Apple silicon passes a variadic argument on the stack
        // rather than in a register: declared with a fixed third argument, they read garbage there.
        fun fcntl(fd: Int, cmd: Int, vararg arg: Any): Int
        fun poll(fds: Pointer, nfds: Long, timeout: Int): Int
        fun ioctl(fd: Int, request: NativeLong, vararg arg: Any): Int
        fun waitpid(pid: Int, status: IntArray, options: Int): Int
        fun kill(pid: Int, sig: Int): Int
        fun close_range(first: Int, last: Int, flags: Int): Int
        fun sigprocmask(how: Int, set: Pointer, old: Pointer?): Int
        fun execve(path: String, argv: Array<String>, envp: Array<String>): Int
        fun getuid(): Int
        fun getrlimit(resource: Int, limit: Pointer): Int
        fun setrlimit(resource: Int, limit: Pointer): Int
        fun renamex_np(from: String, to: String, flags: Int): Int
        fun syscall(number: NativeLong, vararg arg: Any?): NativeLong
    }

    private val c: C by lazy { Native.load("c", C::class.java) }

    private val MAC = System.getProperty("os.name").orEmpty().startsWith("Mac")

    const val EINTR = 4
    const val EIO = 5
    val EAGAIN = if (MAC) 35 else 11
    const val ECHILD = 10

    const val SIGHUP = 1
    const val SIGKILL = 9
    const val SIGTERM = 15

    private const val F_GETFD = 1
    private const val F_SETFD = 2
    private const val FD_CLOEXEC = 1
    private const val CLOSE_RANGE_CLOEXEC = 4
    private val SIG_SETMASK = if (MAC) 3 else 2
    private const val RENAME_SWAP = 0x2
    private const val RLIMIT_CORE = 4
    private const val POLLIN: Short = 0x001
    private const val POLLERR: Short = 0x008
    private const val POLLHUP: Short = 0x010
    private val TIOCGWINSZ = if (MAC) 0x40087468L else 0x5413L
    private val TIOCSWINSZ = if (MAC) 0x80087467L else 0x5414L
    /** macOS: the slave's name, which only a PTY master answers. */
    private const val TIOCPTYGNAME = 0x40807453L

    /** The errno of the last call on this thread. */
    fun errno(): Int = Native.getLastError()

    /** The real user ID of the calling process. */
    fun getuid(): Int = c.getuid()

    /**
     * Has the kernel save nothing of this process's memory if it crashes, nor of a program it starts
     * from here on. Only the soft limit is lowered, so a program that wants its dumps can raise it again.
     * False when the kernel refused.
     *
     * A core size limit of 1 rather than 0: the kernel hands a crash to a handler such as
     * systemd-coredump whatever the limit is, except at 1, which it takes to mean "not this one".
     */
    fun refuseCrashDumps(): Boolean {
        // struct rlimit: the soft limit, then the hard one, 64 bits each.
        val limit = Memory(16)
        if (c.getrlimit(RLIMIT_CORE, limit) != 0) return false
        limit.setLong(0, 1)
        return c.setrlimit(RLIMIT_CORE, limit) == 0
    }

    /** Which version of Landlock, by which a program gives up access for good, the kernel has. 0 for none. */
    fun landlockVersion(): Int {
        if (MAC) return 0
        // landlock_create_ruleset, asked for its version. The number is the same on every architecture.
        return runCatching { c.syscall(NativeLong(444), null, NativeLong(0), 1).toInt() }.getOrDefault(0).coerceAtLeast(0)
    }

    fun read(fd: Int, buf: ByteArray, len: Int): Long = c.read(fd, buf, len.toLong())

    /** Writes all of [bytes], retrying short writes and interruptions. False when the fd refused. */
    fun writeFully(fd: Int, bytes: ByteArray): Boolean {
        var off = 0
        while (off < bytes.size) {
            val chunk = if (off == 0) bytes else bytes.copyOfRange(off, bytes.size)
            val n = c.write(fd, chunk, chunk.size.toLong())
            if (n < 0) {
                val e = errno()
                if (e == EINTR || e == EAGAIN) continue
                return false
            }
            off += n.toInt()
        }
        return true
    }

    fun close(fd: Int): Int = c.close(fd)

    /** Marks [fd] to close when this process next execs, as every descriptor nop opens should. */
    fun closeOnExec(fd: Int) {
        c.fcntl(fd, F_SETFD, FD_CLOEXEC)
    }

    /** Whether [fd] is open in this process. */
    fun isOpen(fd: Int): Boolean = c.fcntl(fd, F_GETFD, 0) != -1

    /** A `struct pollfd` per thread, since every read of a terminal polls and a [Memory] is costly to make. */
    private val pollFd = ThreadLocal.withInitial { Memory(8) }

    /**
     * Waits up to [timeoutMs] for [fd] to have something to read — or to have hung up, which a read
     * then reports. False on a timeout.
     */
    fun awaitReadable(fd: Int, timeoutMs: Int): Boolean {
        val pfd = pollFd.get()
        pfd.setInt(0, fd)
        pfd.setShort(4, POLLIN)
        pfd.setShort(6, 0)
        val n = c.poll(pfd, 1, timeoutMs)
        if (n <= 0) return false
        val revents = pfd.getShort(6).toInt()
        return revents and (POLLIN.toInt() or POLLHUP.toInt() or POLLERR.toInt()) != 0
    }

    /** The window size of the terminal behind [fd], as columns to rows, or null if it has none. */
    fun windowSize(fd: Int): Pair<Int, Int>? {
        val ws = Memory(8).apply { clear() }
        if (c.ioctl(fd, NativeLong(TIOCGWINSZ), ws) != 0) return null
        val rows = ws.getShort(0).toInt() and 0xffff
        val cols = ws.getShort(2).toInt() and 0xffff
        return if (cols > 0 && rows > 0) cols to rows else null
    }

    /** Sets the window size of the terminal behind [fd], which sends its foreground group SIGWINCH. */
    fun setWindowSize(fd: Int, columns: Int, rows: Int): Boolean {
        val ws = Memory(8).apply { clear() }
        ws.setShort(0, rows.toShort())
        ws.setShort(2, columns.toShort())
        return c.ioctl(fd, NativeLong(TIOCSWINSZ), ws) == 0
    }

    /**
     * Blocks until the child [pid] exits and reaps it. Its exit code, 128 + the signal for one that
     * was killed, or null when [pid] is not a child of this process.
     */
    fun waitFor(pid: Int): Int? {
        val status = IntArray(1)
        while (true) {
            val r = c.waitpid(pid, status, 0)
            if (r == pid) break
            if (r == -1 && errno() == EINTR) continue
            return null
        }
        val s = status[0]
        val signal = s and 0x7f
        return if (signal == 0) (s shr 8) and 0xff else 128 + signal
    }

    /** Signals the process group [pid] leads, falling back to the process alone. */
    fun signalGroup(pid: Int, signal: Int): Int {
        val r = c.kill(-pid, signal)
        return if (r == 0) r else c.kill(pid, signal)
    }

    /**
     * Makes every descriptor from 3 up close when this process execs, except [keep], which stay open
     * across it. Without the first half, the next nop would start holding the X connection, the
     * sockets and every file this one had open, for the rest of its life.
     */
    fun keepOnlyAcrossExec(keep: Collection<Int>) {
        val ranged = runCatching { c.close_range(3, -1, CLOSE_RANGE_CLOEXEC) == 0 }.getOrDefault(false)
        if (!ranged) {
            // A kernel or libc without close_range, or macOS: mark them one at a time instead.
            for (fd in openFds()) if (fd >= 3) c.fcntl(fd, F_SETFD, FD_CLOEXEC)
        }
        for (fd in keep) c.fcntl(fd, F_SETFD, 0)
    }

    /**
     * Replaces this process with [path], keeping its pid, its children and whatever
     * [keepOnlyAcrossExec] left open. Returns only when the exec failed, with the errno.
     *
     * The signal mask is cleared first because it survives an exec, and the JVM's threads do not all
     * run with an empty one; the program that starts in this process's place should begin with every
     * signal deliverable, as it would from a shell.
     */
    fun exec(path: String, argv: List<String>, env: Map<String, String>): Int {
        val empty = Memory(128).apply { clear() }
        c.sigprocmask(SIG_SETMASK, empty, null)
        c.execve(path, argv.toTypedArray(), env.map { (k, v) -> "$k=$v" }.toTypedArray())
        return errno()
    }

    /**
     * Exchanges the directories [a] and [b] in one step (macOS's `renamex_np` with `RENAME_SWAP`), so
     * each path always names one or the other. False where that is not available, changing nothing.
     */
    fun swap(a: String, b: String): Boolean =
        MAC && runCatching { c.renamex_np(a, b, RENAME_SWAP) == 0 }.getOrDefault(false)

    /** Every descriptor open in this process, from `/proc/self/fd`, or `/dev/fd` where there is no `/proc`. */
    private fun openFds(): List<Int> = listOf("/proc/self/fd", "/dev/fd").firstNotNullOfOrNull { dir ->
        runCatching {
            Files.list(Path.of(dir)).use { s -> s.toList().mapNotNull { it.fileName.toString().toIntOrNull() } }
        }.getOrNull()
    }.orEmpty()

    /** The parent pid of [pid], from `/proc` (`ProcessHandle` on macOS), or null when it cannot be read. */
    fun parentOf(pid: Long): Long? = if (MAC) {
        ProcessHandle.of(pid).flatMap { it.parent() }.map { it.pid() }.orElse(null)
    } else runCatching {
        // The command name is in parentheses and may itself hold spaces or parentheses, so the fields
        // are counted from the last closing one.
        val stat = Files.readString(Path.of("/proc/$pid/stat"))
        stat.substring(stat.lastIndexOf(')') + 2).split(' ')[1].toLong()
    }.getOrNull()

    /** The PTY masters open in this process, by descriptor. */
    fun openMasters(): List<Int> = openFds().filter { isMaster(it) }

    /** Whether [fd] is a PTY master. */
    fun isMaster(fd: Int): Boolean =
        if (MAC) slaveName(fd) != null else describe(fd).let { it == "/dev/ptmx" || it == "/dev/pts/ptmx" }

    /** macOS: the slave of the PTY master [fd], or null when [fd] is not one. */
    private fun slaveName(fd: Int): String? = runCatching {
        val name = Memory(128).apply { clear() }
        if (c.ioctl(fd, NativeLong(TIOCPTYGNAME), name) == 0) name.getString(0) else null
    }.getOrNull()

    /** What [fd] in this process refers to, for the log: its `/proc/self/fd` link, or on macOS a master's slave. */
    fun describe(fd: Int): String? =
        if (MAC) slaveName(fd)?.let { "the PTY master of $it" } ?: "not a PTY master"
        else runCatching { Files.readSymbolicLink(Path.of("/proc/self/fd/$fd")).toString() }.getOrNull()
}
