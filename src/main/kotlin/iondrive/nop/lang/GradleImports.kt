package iondrive.nop.lang

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One [GradleClasspath] per project root for the whole process, with its Gradle run outliving the
 * project tab that asked for it.
 *
 * A project tab's composition is rebuilt on every tab switch. When the importer lived there,
 * switching away killed a running import and switching back started a new one from nothing, so a
 * build that takes minutes to configure could run again and again with no input changed, each
 * killed client leaving its daemon busy so the next run started another. A failed import was
 * likewise retried on every visit, since the record of the failure went with the composition.
 */
object GradleImports {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val entries = ConcurrentHashMap<String, Entry>()

    class Entry internal constructor(val importer: GradleClasspath) {
        private val _waiting = MutableStateFlow<String?>(null)
        /** Why the running import is waiting on the project's build admission guard, or null. */
        val waiting: StateFlow<String?> = _waiting
        @Volatile var failed: Boolean = false
            private set
        private var running: Pair<Pair<String, Int>, Deferred<GradleJavaModel?>>? = null
        private var refreshes = 0

        /** F5: run Gradle again only if the last import failed; otherwise the fingerprint decides. */
        @Synchronized fun retryIfFailed(): Boolean {
            if (!failed) return false
            refreshes += 1
            return true
        }

        /**
         * The model for [files] whose inputs hash to [fingerprint]. Joins an import already running
         * for the same inputs; one running for older inputs is cancelled, as its result is stale.
         * Cancelling the caller leaves the import running for the next one to collect. Once a run
         * has ended, the importer's own cache answers (its model, or its failure) without Gradle.
         */
        suspend fun load(fingerprint: String, files: List<String>): GradleJavaModel? = start(fingerprint, files).await()

        @Synchronized private fun start(fingerprint: String, files: List<String>): Deferred<GradleJavaModel?> {
            val key = fingerprint to refreshes
            running?.let { (runningKey, job) ->
                if (!job.isCompleted) {
                    if (runningKey == key) return job
                    job.cancel()
                }
            }
            val refresh = refreshes
            val job = scope.async {
                try {
                    importer.loadWhenAvailable(files, refresh) { _waiting.value = it.message }
                        .also { failed = false }
                } catch (error: Exception) {
                    if (error !is kotlinx.coroutines.CancellationException) failed = true
                    throw error
                } finally {
                    _waiting.value = null
                }
            }
            running = key to job
            return job
        }
    }

    /**
     * Ends any running import and waits (bounded) for its Gradle client to be killed. A tab's import
     * used to end with the tab's composition; now that it outlives the tab, exit and restart-in-place
     * end it here so the client is not left running into the next process.
     */
    fun stop(timeout: Duration = 7.seconds) {
        val running = scope.coroutineContext.job.children.toList()
        if (running.isEmpty()) return
        running.forEach { it.cancel() }
        runBlocking { withTimeoutOrNull(timeout) { running.joinAll() } }
    }

    fun entry(root: File, cacheDir: Path): Entry =
        entries.computeIfAbsent(root.absoluteFile.normalize().path) { Entry(GradleClasspath(root, cacheDir)) }
}
