package iondrive.nop.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit

/** Claude Code's macOS credential store, scoped to the same config directory as the CLI. */
internal object ClaudeKeychain {
    private const val DEFAULT_SERVICE = "Claude Code-credentials"

    fun oauth(account: Account): JsonObject? {
        if (account.provider != Provider.Anthropic || !System.getProperty("os.name").startsWith("Mac")) return null
        val userHome = Path.of(System.getenv("HOME") ?: System.getProperty("user.home"))
        val service = service(account.home, userHome)
        val document = read(service) ?: return null
        return runCatching {
            Json.parseToJsonElement(document).obj()?.get("claudeAiOauth").obj()?.takeIf {
                !it["accessToken"].str().isNullOrBlank() || !it["refreshToken"].str().isNullOrBlank()
            }
        }.getOrNull()
    }

    internal fun service(configDir: String, userHome: Path): String {
        if (configDir == userHome.resolve(".claude").toString()) return DEFAULT_SERVICE
        val digest = MessageDigest.getInstance("SHA-256").digest(configDir.toByteArray(Charsets.UTF_8))
        return "$DEFAULT_SERVICE-${HexFormat.of().formatHex(digest, 0, 4)}"
    }

    private fun read(service: String): String? = runCatching {
        val process = ProcessBuilder(
            "/usr/bin/security", "find-generic-password", "-a", System.getProperty("user.name"), "-s", service, "-w",
        ).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            process.outputStream.close()
            var output: String? = null
            val reader = Thread.startVirtualThread {
                output = runCatching { process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() } }.getOrNull()
            }
            if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) return null
            reader.join(1000)
            if (reader.isAlive) return null
            output
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }.getOrNull()
}
