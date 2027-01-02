package iondrive.nop.agent

import java.io.File
import java.nio.file.Path

/**
 * Finds the vendor CLI binaries, and says how to install one that is missing.
 *
 * Missing tools are installed explicitly: [installCommand] hands back the command, which the picker
 * offers to run in a terminal where the user can watch it. [CliUpdates] keeps installed Codex and
 * Claude Code binaries current through their own update commands.
 *
 * `agy` has no such command. It is a signed 200 MB binary served from Google's own release service,
 * one manifest per platform naming the build, its URL and its checksum — a downloader, not a
 * one-liner, and not one worth writing blind into a string the user is told to paste. So that arm
 * answers null and the picker says where to get it instead.
 */
object CliTools {

    /**
     * The binary for [provider], or null when it isn't installed.
     *
     * PATH is searched first, then the directories these CLIs actually land in, because nop is
     * usually started from a desktop launcher: the shell's PATH — where `~/.local/bin` and any
     * node version manager's shims live — is precisely what a `.desktop` Exec= does not inherit.
     */
    fun locate(provider: Provider): Path? = locate(provider.binary)

    /** A nop-specific install can coexist with a shell launcher that forces a shared Pi profile. */
    fun locatePi(): Path? = PiInstaller.locate(Accounts.dataRoot()) ?: locate("pi")

    /** [name] where a program nop starts would find it by that name alone. */
    internal fun onPath(name: String): Path? = System.getenv("PATH").orEmpty()
        .split(File.pathSeparator)
        .asSequence()
        .filter { it.isNotBlank() }
        .map { File(it, name) }
        .firstOrNull { it.canExecute() }
        ?.toPath()

    private fun locate(name: String): Path? {
        onPath(name)?.let { return it }

        val home = System.getProperty("user.home")
        return EXTRA_BIN_DIRS
            .asSequence()
            .map { File(home, it).resolve(name) }
            .firstOrNull { it.canExecute() }
            ?.toPath()
    }

    /** [locate]'s result, or the bare name — so a spawn still tries, and fails with a real error. */
    fun resolve(provider: Provider): String = locate(provider)?.toString() ?: provider.binary

    /** The shell command that installs [provider]'s CLI, or null when there is no one-line install. */
    fun installCommand(provider: Provider): String? = when (provider) {
        Provider.Anthropic, Provider.Local -> "npm install -g @anthropic-ai/claude-code"
        Provider.OpenAI -> "npm install -g @openai/codex"
        Provider.Antigravity -> null
    }

    /** Where to get [provider]'s CLI when [installCommand] has no command to offer. */
    fun installPage(provider: Provider): String = when (provider) {
        Provider.Antigravity -> "https://antigravity.google/docs/cli"
        Provider.Anthropic, Provider.OpenAI, Provider.Local -> "https://www.npmjs.com/"
    }

    /** Where these CLIs install outside PATH: npm's default global prefix and user-local prefixes. */
    private val EXTRA_BIN_DIRS = listOf(
        ".local/bin",
        ".npm-global/bin",
        ".npm-packages/bin",
        "node_modules/.bin",
    )
}
