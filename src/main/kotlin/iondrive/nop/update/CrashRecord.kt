package iondrive.nop.update

import iondrive.nop.agent.obj
import iondrive.nop.agent.str
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * What systemd-coredump wrote in the journal about a process that crashed: the signal, and the
 * crashing thread's stack. The one witness to a death that happens before any of nop's own code runs,
 * such as in jpackage's launcher. Linux with systemd only; elsewhere there is never one.
 */
internal data class CrashRecord(val pid: Long, val signal: String, val frames: List<Frame>) {

    /** [symbol] is null where the module has none. [module] is a file name, [offset] is into it. */
    data class Frame(val symbol: String?, val module: String, val offset: String) {
        override fun toString() = "${symbol ?: "?"} ($module + $offset)"
    }

    /**
     * Whether it died in jpackage's launcher, with no JVM yet on the stack. Null when there is no
     * stack to tell by: systemd records the crash but no frames where core dumps are off.
     */
    val inLauncher: Boolean?
        get() = if (frames.isEmpty()) null else frames.any { it.module == LAUNCHER } && frames.none { it.module in JVM }

    /** `SIGSEGV in setenv (libc.so.6 + 0x3f789) ← jvmLauncherStartJvm (nop + 0x233c), core of pid 42`. */
    fun describe(): String {
        if (frames.isEmpty()) return "$signal in pid $pid, with no core dump kept"
        // Down to the first frame of nop's launcher when it is near the top: what is above it is libc's.
        val launcher = frames.indexOfFirst { it.module == LAUNCHER }
        val shown = frames.take(if (launcher in 0 until MAX_FRAMES) launcher + 1 else MAX_FRAMES)
        return "$signal in ${shown.joinToString(" ← ")}, core of pid $pid"
    }

    companion object {
        private const val LAUNCHER = "nop"
        private const val MAX_FRAMES = 4
        private val JVM = setOf("libjvm.so", "libjli.so")

        /** systemd-coredump's id for "a process dumped core" (SD_MESSAGE_COREDUMP). */
        private const val COREDUMP = "fc2e22bc6ee647b6b90729ab34a250b1"
        private val FRAME = Regex("""#\d+\s+0x[0-9a-f]+ (.+?) \((.+) \+ (0x[0-9a-f]+)\)""")

        /**
         * The newest crash since [sinceMillis] of process [pid], or of any process running [exe] when
         * the pid is not known. Null when there is none, or no journal to ask. Blocks on journalctl.
         */
        fun find(pid: Long?, exe: Path, sinceMillis: Long): CrashRecord? = runCatching {
            val process = ProcessBuilder(
                "journalctl", "--quiet", "--output=json", "--all", "--lines=1",
                "--output-fields=COREDUMP_PID,COREDUMP_SIGNAL_NAME,COREDUMP_SIGNAL,MESSAGE",
                "--since=@${sinceMillis / 1000}", "MESSAGE_ID=$COREDUMP",
                if (pid != null) "COREDUMP_PID=$pid" else "COREDUMP_EXE=$exe",
            ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process.outputStream.close()
            val killer = process.onExit().orTimeout(QUERY_SECONDS, TimeUnit.SECONDS)
                .whenComplete { _, late -> if (late != null) process.destroyForcibly() }
            val output = process.inputStream.bufferedReader().readText()
            runCatching { killer.join() }
            parse(output)
        }.getOrNull()

        /** The record in [output], journalctl's JSON for one entry. */
        internal fun parse(output: String): CrashRecord? {
            val line = output.lineSequence().lastOrNull { it.isNotBlank() } ?: return null
            val entry = runCatching { Json.parseToJsonElement(line).obj() }.getOrNull() ?: return null
            val pid = entry["COREDUMP_PID"].str()?.toLongOrNull() ?: return null
            val signal = entry["COREDUMP_SIGNAL_NAME"].str() ?: entry["COREDUMP_SIGNAL"].str()?.let { "signal $it" } ?: return null
            // The crashing thread's stack comes first, and a blank line or the next heading ends it.
            val frames = entry["MESSAGE"].str().orEmpty().lines()
                .dropWhile { !it.startsWith("Stack trace of thread") }.drop(1)
                .takeWhile { it.startsWith("#") }
                .mapNotNull { FRAME.matchEntire(it.trim()) }
                .map { m ->
                    val (symbol, module, offset) = m.destructured
                    Frame(symbol.takeIf { it != "n/a" }, module.substringAfterLast('/'), offset)
                }
            return CrashRecord(pid, signal, frames)
        }

        private const val QUERY_SECONDS = 10L
    }
}
