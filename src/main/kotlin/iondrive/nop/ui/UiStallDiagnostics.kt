package iondrive.nop.ui

import iondrive.nop.Log
import iondrive.nop.agent.Accounts
import iondrive.nop.agent.OwnerOnly
import jdk.jfr.Configuration
import jdk.jfr.Recording
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.time.OffsetDateTime
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.management.ObjectName

/** Bounded files kept beside nop's data so notes and recordings survive an in-place restart. */
internal class UiStallDiagnostics {
    private val dir = OwnerOnly.directory(Accounts.dataRoot().resolveSibling("diagnostics"))
    private val log = dir.resolve("ui-stall.log")
    private val dumpPending = AtomicBoolean(false)
    private val dumps = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ui-stall-jfr").apply { isDaemon = true }
    }
    private var nextDump = 0
    private val recording: Recording?

    init {
        log("capture started; pid=${ProcessHandle.current().pid()}")
        runCatching {
            // A dynamic output path can follow XDG_DATA_HOME, including when launched by the desktop.
            val gc = OwnerOnly.file(dir.resolve("gc.log"))
            val answer = ManagementFactory.getPlatformMBeanServer().invoke(
                ObjectName("com.sun.management:type=DiagnosticCommand"), "vmLog",
                arrayOf(arrayOf("output=\"$gc\"", "what=gc*,safepoint", "decorators=time,uptime",
                    "output_options=filecount=3,filesize=8M")),
                arrayOf("[Ljava.lang.String;"),
            )
            if (answer is String && answer.isNotBlank()) log(answer.trim())
        }.onFailure { log("could not start GC and safepoint logging: $it") }
        recording = runCatching {
            Recording(Configuration.getConfiguration("default")).apply {
                name = "nop-ui-stalls"
                maxAge = Duration.ofMinutes(5)
                maxSize = 32L shl 20
                // Every program running on the computer with its full command line, written to disk:
                // what an agent's commands say, a private session's included, is not nop's to keep.
                disable("jdk.SystemProcess")
                disable("jdk.ProcessStart")
                start()
            }
        }.onFailure { log("could not start JFR: $it") }.getOrNull()
        Log.info("UI stall diagnostics: $dir")
    }

    fun stall(message: String) = log(message)

    fun recovered(message: String) {
        log(message)
        // A dump can request a JVM safepoint. The rolling recording already contains the stall.
        dump()
    }

    @Synchronized private fun log(message: String) {
        runCatching {
            if (Files.exists(log) && Files.size(log) >= 4L * 1024 * 1024) {
                Files.move(log, dir.resolve("ui-stall.log.1"), StandardCopyOption.REPLACE_EXISTING)
            }
            Files.writeString(OwnerOnly.file(log), "${OffsetDateTime.now()} $message\n", StandardOpenOption.APPEND)
        }.onFailure { Log.warn("could not write UI stall diagnostics: $it") }
    }

    @Synchronized fun close() {
        dumps.shutdown()
        runCatching { recording?.close() }.onFailure { log("could not close JFR: $it") }
    }

    @Synchronized private fun dump() {
        val current = recording ?: return
        if (dumps.isShutdown) return
        if (!dumpPending.compareAndSet(false, true)) return
        dumps.execute {
            try {
                val file = dir.resolve("stall-${nextDump++ % 6}.jfr")
                current.dump(file)
                OwnerOnly.tighten(file)
                log("JFR dump ${file.fileName}")
            } catch (e: Exception) {
                log("could not dump JFR: $e")
            } finally {
                dumpPending.set(false)
            }
        }
    }
}
