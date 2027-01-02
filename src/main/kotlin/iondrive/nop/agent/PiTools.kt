package iondrive.nop.agent

import iondrive.nop.Log
import iondrive.nop.update.Updater
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES

/**
 * The programs Pi searches with. It downloads a missing one for itself, except in a private session:
 * the sandbox reaches only the model, and the session's folder starts empty every time. So nop
 * downloads it once, outside the sandbox, and copies it to where that session's Pi looks first.
 */
internal object PiTools {
    /** One release of [program], which may be on PATH under any of [names]. */
    internal class Tool(
        val program: String,
        val names: List<String>,
        private val releases: String,
        private val archive: String,
        private val sha256: Map<String, String>,
    ) {
        /** The folder the release for this computer unpacks to. */
        val folder: String get() = "$archive-$CPU-unknown-linux-musl"
        val url: URI get() = URI.create("$releases/$folder.tar.gz")
        val checksum: String get() = sha256[CPU] ?: error("$program has no release for this platform.")
    }

    private val CPU = when (val arch = System.getProperty("os.arch")) {
        "amd64" -> "x86_64"
        "arm64" -> "aarch64"
        else -> arch
    }

    // Pinned like Pi itself, to the checksums GitHub lists for each release.
    internal val TOOLS = listOf(
        Tool(
            "fd", listOf("fd", "fdfind"),
            "https://github.com/sharkdp/fd/releases/download/v10.5.2", "fd-v10.5.2",
            mapOf(
                "x86_64" to "7e2d07fa2b8807642aaec67b7e2972a9fbe4db26fcb340a7372392db42b26694",
                "aarch64" to "63ea52cb31586e6d98efa2f06d73d542f16c7d0c4af0f07b579aaf9714cf907a",
            ),
        ),
        Tool(
            "rg", listOf("rg"),
            "https://github.com/BurntSushi/ripgrep/releases/download/16.0.0", "ripgrep-16.0.0",
            mapOf(
                "x86_64" to "54268ab4643c00a290a29b0086066d64b3f56236dd805ec64629a86f9bd29fd0",
                "aarch64" to "374f1886be881e8e8683d7107278f7af1b6017fda75eb97de71f5783f42b0110",
            ),
        ),
    )

    /** Puts what is missing in [profile], a Pi agent folder. Pi still runs without one that cannot be had. */
    fun provide(
        profile: Path,
        tools: List<Tool> = TOOLS,
        dataRoot: Path = Accounts.dataRoot(),
        download: (URI, Path) -> Unit = PiInstaller::download,
    ) {
        for (tool in tools) {
            val own = profile.resolve("bin").resolve(tool.program)
            if (Files.exists(own) || tool.names.any { CliTools.onPath(it) != null }) continue
            runCatching {
                val installed = install(tool, dataRoot, download)
                OwnerOnly.directory(own.parent)
                Files.copy(installed, own, COPY_ATTRIBUTES)
            }.onFailure { Log.warn("could not get ${tool.program} for Pi: $it") }
        }
    }

    @Synchronized
    private fun install(tool: Tool, dataRoot: Path, download: (URI, Path) -> Unit): Path {
        val root = dataRoot.resolve("pi/tools")
        val program = root.resolve(tool.folder).resolve(tool.program)
        if (Files.isExecutable(program)) return program
        val staging = Files.createTempDirectory(Files.createDirectories(root), ".install-")
        try {
            PiInstaller.fetch(tool.program, tool.url, tool.checksum, staging, download)
            val unpacked = staging.resolve(tool.folder)
            check(Files.isExecutable(unpacked.resolve(tool.program))) { "The ${tool.program} release contained no executable." }
            try {
                Files.move(unpacked, program.parent, ATOMIC_MOVE)
            } catch (e: IOException) {
                // Another nop may have put it there first.
                if (!Files.isExecutable(program)) throw e
            }
        } finally {
            Updater.deleteTree(staging)
        }
        return program
    }
}
