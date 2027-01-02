package iondrive.nop.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import iondrive.nop.Log
import iondrive.nop.update.Updater
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.time.Duration
import kotlin.concurrent.thread

/** Installs the standalone Pi release in nop's data directory on first use. */
internal object PiInstaller {
    sealed interface Status {
        data object Idle : Status
        data object Installing : Status
        data class Failed(val reason: String) : Status
    }

    var status: Status by mutableStateOf(Status.Idle)
        private set

    fun locate(dataRoot: Path): Path? = binary(dataRoot).takeIf { isExecutable(it) }

    private fun binary(dataRoot: Path): Path = dataRoot.resolve("pi/bin/pi")

    private fun isExecutable(path: Path): Boolean = Files.isRegularFile(path) && Files.isExecutable(path)

    @Synchronized
    fun start() {
        if (status == Status.Installing || CliTools.locatePi() != null) return
        val dataRoot = Accounts.dataRoot().toAbsolutePath()
        status = Status.Installing
        thread(isDaemon = true, name = "nop-pi-install") {
            status = runCatching {
                val release = releaseFor(System.getProperty("os.name"), System.getProperty("os.arch"))
                    ?: error("Pi has no standalone release for this platform.")
                installRelease(dataRoot, release)
                Status.Idle
            }.getOrElse {
                Log.warn("could not install Pi: $it")
                Status.Failed(it.message ?: it.javaClass.simpleName)
            }
        }
    }

    internal data class Release(val archive: String, val sha256: String) {
        val url: URI get() = URI.create("https://github.com/earendil-works/pi/releases/download/v$VERSION/$archive")
    }

    // Pin the tested release and its upstream SHA256SUMS so a changed asset cannot be installed.
    private const val VERSION = "1.12.0"
    private val releases = mapOf(
        "darwin-arm64" to "fbf4a8baf545d3f020c75f69bc4a4222ccad5c30a526c17d54716d7c7069f208",
        "darwin-x64" to "9f80ba641a765dbc97279397f41b635e0a2888094fca70031c132852756e6bcb",
        "linux-arm64" to "5c3c02ebf6df79153b7dba9642b57f42868e00bc6439f43c258b80bb6ac270b7",
        "linux-x64" to "993e539ef8b49a0b90e6ea2bf343521af1f340917e4bbeef66c30b71711a0966",
    )

    private fun releaseFor(os: String, arch: String): Release? {
        val platform = when {
            os.startsWith("Mac") -> "darwin"
            os.startsWith("Linux") -> "linux"
            else -> return null
        }
        val cpu = when (arch) {
            "aarch64", "arm64" -> "arm64"
            "amd64", "x86_64" -> "x64"
            else -> return null
        }
        val target = "$platform-$cpu"
        return releases[target]?.let { Release("pi-$target.tar.gz", it) }
    }

    internal fun installRelease(
        dataRoot: Path,
        release: Release,
        download: (URI, Path) -> Unit = ::download,
    ) {
        val binary = binary(dataRoot)
        if (isExecutable(binary)) return
        val bin = binary.parent
        val staging = Files.createTempDirectory(Files.createDirectories(bin.parent), ".install-")
        try {
            fetch("Pi", release.url, release.sha256, staging, download)
            val program = staging.resolve("pi/pi")
            check(isExecutable(program)) { "The Pi release contained no executable." }
            val probe = CliUpdates.runCommand(
                ProcessBuilder(
                    program.toAbsolutePath().toString(),
                    "--agent-dir", staging.resolve("config").toAbsolutePath().toString(),
                    "--version",
                ).directory(staging.toFile()),
                Duration.ofSeconds(15),
            )
            check(probe.success) { "The installed Pi could not start (${probe.detail})." }
            // Keep the executable next to its bundled resources and publish it only after validation.
            try {
                Files.move(program.parent, bin, ATOMIC_MOVE)
            } catch (e: IOException) {
                if (!isExecutable(binary)) throw e
            }
        } finally {
            Updater.deleteTree(staging)
        }
    }

    /** Downloads the `.tar.gz` of [name] at [url] and unpacks it in [staging]. Throws unless it is the one [sha256] names. */
    internal fun fetch(name: String, url: URI, sha256: String, staging: Path, download: (URI, Path) -> Unit) {
        val archive = staging.resolve("download.tar.gz")
        download(url, archive)
        check(Updater.sha256(archive) == sha256) { "The $name download failed its checksum." }
        val unpack = CliUpdates.runCommand(
            ProcessBuilder("tar", "-xzf", archive.toString(), "-C", staging.toString(), "--no-same-owner"),
            Duration.ofMinutes(1),
        )
        check(unpack.success) { "Could not unpack $name (${unpack.detail})." }
    }

    internal fun download(url: URI, into: Path) {
        val connection = (url.toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
        }
        try {
            connection.inputStream.use { Files.copy(it, into) }
        } finally {
            connection.disconnect()
        }
    }
}
