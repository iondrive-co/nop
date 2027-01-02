package iondrive.nop.agent

import iondrive.nop.update.Updater
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PiToolsTest {
    @TempDir
    lateinit var home: Path

    private fun tool(names: List<String>, sha256: String) = PiTools.Tool(
        "leaf-finder", names, "https://releases.invalid", "leaf-finder-v1",
        mapOf("x86_64" to sha256, "aarch64" to sha256),
    )

    @Test
    fun `a missing tool is downloaded once and given to every private session`() {
        val folder = tool(emptyList(), "").folder
        val program = Files.createDirectories(home.resolve("release/$folder")).resolve("leaf-finder")
        Files.writeString(program, "#!/bin/sh\necho found\n")
        assertTrue(program.toFile().setExecutable(true))
        val archive = home.resolve("fixture.tar.gz")
        val pack = CliUpdates.runCommand(
            ProcessBuilder("tar", "-czf", archive.toString(), "-C", home.resolve("release").toString(), folder),
            Duration.ofSeconds(10),
        )
        assertTrue(pack.success, pack.detail)
        val tools = listOf(tool(listOf("leaf-finder"), Updater.sha256(archive)))
        val data = home.resolve("data dir")
        fun given(session: String) = home.resolve(session).resolve("bin/leaf-finder")

        // The session starts without it, and the next one tries again.
        PiTools.provide(home.resolve("first"), tools, data) { _, into -> Files.writeString(into, "partial download") }
        assertFalse(Files.exists(given("first")))
        assertEquals(emptyList(), Files.list(data.resolve("pi/tools")).use { it.toList() })

        PiTools.provide(home.resolve("second"), tools, data) { _, into -> Files.copy(archive, into) }
        var downloads = 0
        PiTools.provide(home.resolve("third"), tools, data) { _, _ -> downloads++ }
        assertEquals(0, downloads)
        for (session in listOf("second", "third")) {
            val run = CliUpdates.runCommand(ProcessBuilder(given(session).toString()), Duration.ofSeconds(10))
            assertEquals("exit 0: found", run.detail)
        }
    }

    @Test
    fun `a tool already on PATH is left to Pi to find`() {
        var downloads = 0
        PiTools.provide(home.resolve("session"), listOf(tool(listOf("leaf-finder", "sh"), "")), home.resolve("data")) { _, _ -> downloads++ }
        assertEquals(0, downloads)
        assertFalse(Files.exists(home.resolve("session")))
    }
}
