package iondrive.nop.agent

import iondrive.nop.update.Updater
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PiInstallerTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `a corrupt download leaves Pi missing and can be retried`() {
        val source = Files.createDirectories(home.resolve("release/pi"))
        val program = Files.writeString(source.resolve("pi"), "#!/bin/sh\ntest -f \"\${0%/*}/runtime.dat\"\n")
        assertTrue(program.toFile().setExecutable(true))
        Files.writeString(source.resolve("runtime.dat"), "bundled resource")
        val archive = home.resolve("fixture.tar.gz")
        val pack = CliUpdates.runCommand(
            ProcessBuilder("tar", "-czf", archive.toString(), "-C", source.parent.toString(), "pi"),
            Duration.ofSeconds(10),
        )
        assertTrue(pack.success, pack.detail)
        val release = PiInstaller.Release(archive.fileName.toString(), Updater.sha256(archive))
        val data = home.resolve("data dir")

        assertFailsWith<IllegalStateException> {
            PiInstaller.installRelease(data, release) { _, into -> Files.writeString(into, "partial download") }
        }
        assertNull(PiInstaller.locate(data))
        assertEquals(emptyList(), Files.list(data.resolve("pi")).use { it.toList() })

        PiInstaller.installRelease(data, release) { _, into -> Files.copy(archive, into) }
        val installed = data.resolve("pi/bin/pi")
        assertEquals(installed, PiInstaller.locate(data))
        assertEquals("bundled resource", Files.readString(installed.resolveSibling("runtime.dat")))
        PiInstaller.installRelease(data, release) { _, _ -> error("Pi is already installed") }
    }
}
