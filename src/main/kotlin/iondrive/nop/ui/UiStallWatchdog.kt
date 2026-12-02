package iondrive.nop.ui

import java.lang.management.ManagementFactory
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

/**
 * Times a heartbeat through the EDT's event queue. The EDT only acknowledges it, so collecting
 * stacks, writing the log and saving a recording never run on the thread being measured.
 */
internal class UiStallWatchdog(
    private val clock: () -> Long,
    private val post: (Runnable) -> Unit,
    private val warn: (String) -> Unit,
    private val info: (String) -> Unit,
    private val stallAfterMs: Long = 500,
    private val repeatEveryMs: Long = 5_000,
) {
    private class Heartbeat(val sentAt: Long, val cpuAtPost: Long) {
        @Volatile var answeredAt = -1L
        var cpuAtAnswer = -1L
        var reportedAt = -1L
    }

    private val threads = ManagementFactory.getThreadMXBean()
    private var pending: Heartbeat? = null
    @Volatile private var uiThread: Thread? = null

    fun tick() {
        val now = clock()
        val heartbeat = pending
        if (heartbeat != null) {
            val answer = heartbeat.answeredAt
            if (answer < 0) {
                val waited = now - heartbeat.sentAt
                if (waited >= stallAfterMs &&
                    (heartbeat.reportedAt < 0 || now - heartbeat.reportedAt >= repeatEveryMs)
                ) {
                    heartbeat.reportedAt = now
                    warn("UI thread has not answered for ${waited} ms${cpuDelta(heartbeat)}:\n${uiStack()}")
                }
                return
            }
            val waited = answer - heartbeat.sentAt
            if (waited >= stallAfterMs) {
                // A JVM pause or a descheduled watchdog can end before either thread samples it.
                // Label that stack as post-recovery so it isn't mistaken for the blocked frame.
                val stack = if (heartbeat.reportedAt < 0) " (stack sampled after recovery):\n${uiStack()}" else ""
                info("UI thread answered again after ${waited} ms${cpuDelta(heartbeat)}$stack")
            }
        }
        val next = Heartbeat(clock(), cpuTime())
        pending = next
        post(Runnable {
            uiThread = Thread.currentThread()
            next.cpuAtAnswer = threads.currentThreadCpuTime
            next.answeredAt = clock()
        })
    }

    private fun cpuTime(): Long = uiThread?.let { threads.getThreadCpuTime(it.threadId()) } ?: -1L

    private fun cpuDelta(heartbeat: Heartbeat): String {
        val end = if (heartbeat.answeredAt < 0) cpuTime() else heartbeat.cpuAtAnswer
        if (heartbeat.cpuAtPost < 0 || end < heartbeat.cpuAtPost) return ""
        return "; EDT CPU time ${(end - heartbeat.cpuAtPost) / 1_000_000} ms"
    }

    private fun uiStack(): String {
        val ui = uiThread
            ?: Thread.getAllStackTraces().keys.firstOrNull { it.name.startsWith("AWT-EventQueue") }
            ?: return "\t(the UI thread could not be found)"
        return buildString {
            val seen = mutableSetOf<Long>()
            var id = ui.threadId()
            while (id > 0 && seen.size < 8 && seen.add(id)) {
                val snapshot = threads.getThreadInfo(id, 80) ?: break
                append('"').append(snapshot.threadName).append("\" ").append(snapshot.threadState)
                snapshot.lockInfo?.let { append(" waiting on ").append(it) }
                snapshot.lockOwnerName?.let { append(" held by \"").append(it).append('"') }
                appendLine()
                for (frame in snapshot.stackTrace) appendLine("\tat $frame")
                id = snapshot.lockOwnerId
            }
        }.trimEnd()
    }

    companion object {
        @Volatile private var diagnostics: UiStallDiagnostics? = null

        /** Starts watching nop's UI thread, for as long as nop runs. */
        fun start() {
            thread(isDaemon = true, name = "ui-stall-watchdog") {
                val capture = UiStallDiagnostics()
                diagnostics = capture
                val watchdog = UiStallWatchdog(
                    clock = { System.nanoTime() / 1_000_000 },
                    post = SwingUtilities::invokeLater,
                    warn = capture::stall,
                    info = capture::recovered,
                )
                while (true) {
                    watchdog.tick()
                    Thread.sleep(75)
                }
            }
        }

        /** In-place exec skips JVM shutdown hooks, including the JFR repository cleanup. */
        fun closeRecording() {
            diagnostics?.close()
        }
    }
}
