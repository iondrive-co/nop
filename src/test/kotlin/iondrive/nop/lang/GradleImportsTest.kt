package iondrive.nop.lang

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GradleImportsTest {
    private fun write(root: Path, path: String, text: String): Path = root.resolve(path).also {
        Files.createDirectories(it.parent)
        Files.writeString(it, text)
    }

    /** A wrapper that logs each call, waits for `finish` when [gated], then writes an empty model or fails. */
    private fun wrapper(root: Path, gated: Boolean = false, fail: Boolean = false) = write(root, "gradlew", """
        #!/bin/sh
        printf '.\n' >> wrapper-calls
        touch started
        ${if (gated) "while [ ! -f finish ]; do sleep 0.05; done" else ""}
        ${if (fail) "echo 'Fixture dependency resolution failed' >&2; exit 7" else ""}
        for argument do
            case "${'$'}argument" in
                -Dnop.gradle.output=*) output=${'$'}{argument#*=} ;;
            esac
        done
        printf '{"sourceSets":[],"inputs":[]}' > "${'$'}output"
    """.trimIndent())

    private fun calls(root: Path) = Files.readAllLines(root.resolve("wrapper-calls")).size

    @Test fun `switching tabs neither kills nor repeats a running import`(@TempDir root: Path) = runBlocking {
        write(root, "build.gradle", "")
        wrapper(root, gated = true)
        val files = listOf("build.gradle")
        val first = GradleImports.entry(root.toFile(), root.resolve("cache"))
        val fingerprint = first.importer.inputFingerprint(files)
        val leaving = launch { first.load(fingerprint, files) }
        withTimeout(5000) { while (!Files.exists(root.resolve("started"))) delay(10) }
        leaving.cancelAndJoin()
        val returning = GradleImports.entry(root.toFile(), root.resolve("cache"))
        val model = launch { assertNotNull(returning.load(returning.importer.inputFingerprint(files), files)) }
        write(root, "finish", "")
        withTimeout(10_000) { model.join() }
        assertEquals(1, calls(root), "The returning tab collects the import the leaving tab started")
        assertNotNull(GradleImports.entry(root.toFile(), root.resolve("cache")).load(fingerprint, files))
        assertEquals(1, calls(root))
    }

    @Test fun `changed build inputs replace a running import`(@TempDir root: Path) = runBlocking {
        write(root, "build.gradle", "")
        wrapper(root, gated = true)
        val files = listOf("build.gradle")
        val entry = GradleImports.entry(root.toFile(), root.resolve("cache"))
        val stale = launch { entry.load(entry.importer.inputFingerprint(files), files) }
        withTimeout(5000) { while (!Files.exists(root.resolve("started"))) delay(10) }
        write(root, "build.gradle", "// Changed build configuration")
        val fresh = launch { assertNotNull(entry.load(entry.importer.inputFingerprint(files), files)) }
        withTimeout(5000) { stale.join() }
        assertTrue(stale.isCancelled, "The stale import was cancelled, not left to finish")
        write(root, "finish", "")
        withTimeout(10_000) { fresh.join() }
        assertEquals(2, calls(root))
    }

    @Test fun `stopping nop kills a running import's client`(@TempDir root: Path) = runBlocking {
        write(root, "build.gradle", "")
        write(root, "gradlew", "#!/bin/sh\necho ${'$'}${'$'} > client-pid\nsleep 60\n")
        val files = listOf("build.gradle")
        val entry = GradleImports.entry(root.toFile(), root.resolve("cache"))
        val caller = launch { runCatching { entry.load(entry.importer.inputFingerprint(files), files) } }
        withTimeout(5000) { while (!Files.exists(root.resolve("client-pid"))) delay(10) }
        GradleImports.stop()
        val pid = Files.readString(root.resolve("client-pid")).trim().toLong()
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        caller.join()
    }

    @Test fun `refresh re-runs Gradle only after a failed import`(@TempDir root: Path) = runBlocking {
        write(root, "build.gradle", "")
        wrapper(root)
        val files = listOf("build.gradle")
        val entry = GradleImports.entry(root.toFile(), root.resolve("cache"))
        val fingerprint = entry.importer.inputFingerprint(files)
        assertNotNull(entry.load(fingerprint, files))
        assertFalse(entry.retryIfFailed(), "F5 after a good import does not run Gradle")
        assertNotNull(entry.load(fingerprint, files))
        assertEquals(1, calls(root))

        val failing = Files.createDirectories(root.resolve("failing"))
        write(failing, "build.gradle", "")
        wrapper(failing, fail = true)
        val broken = GradleImports.entry(failing.toFile(), failing.resolve("cache"))
        val key = broken.importer.inputFingerprint(files)
        repeat(2) { assertFailsWith<java.io.IOException> { GradleImports.entry(failing.toFile(), failing.resolve("cache")).load(key, files) } }
        assertEquals(1, calls(failing), "Coming back to a failed project does not retry it")
        assertTrue(broken.retryIfFailed())
        assertFailsWith<java.io.IOException> { broken.load(key, files) }
        assertEquals(2, calls(failing), "F5 retries a failed import")
    }
}
