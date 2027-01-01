package iondrive.nop.agent

import iondrive.nop.terminal.NopTerminalSettings
import java.io.File
import java.util.UUID

/**
 * A ready-to-run vendor CLI invocation: what to exec, what to put in its environment, and the
 * session id the transcript will be filed under when nop was able to choose one.
 */
data class AgentCommand(
    val argv: List<String>,
    val env: Map<String, String>,
    /**
     * The native session id, when nop minted it up front (Claude's `--session-id`) or is resuming
     * a known one. Null for a fresh Codex run, whose id only exists once the CLI has written its
     * first rollout line — [iondrive.nop.agent.transcript.CodexTailer] finds it there.
     */
    val nativeSessionId: String?,
    /** True when this command resumes an existing session rather than starting a fresh one. */
    val isResume: Boolean = false,
)

/**
 * Builds the argv and environment that run one account's CLI.
 *
 * This is the file that makes per-account isolation real: every provider in scope keeps its login
 * in a file under a directory named by one environment variable, so setting that variable to the
 * account's own home is the whole mechanism. Get it wrong and three accounts quietly share one
 * login — which is why `SpawnTest` checks the environment against a recorded capture rather than
 * against its own idea of what it should be.
 *
 * No CLI asks before it acts. This is a launcher for agents that are trusted to edit the project
 * they were opened on; a permission prompt the user cannot see the reason for, inside a TUI nop
 * does not parse, is worse than no prompt at all. See [CODEX_APPROVAL_POLICY] for Codex.
 */
object Spawn {

    fun command(
        account: Account,
        projectDir: File,
        seed: String? = null,
        resumeId: String? = null,
        mcp: McpServers.Launch = McpServers.Launch.NONE,
        /** For a private session, whose CLI is to use nothing that leads out of it. See [PrivateRun]. */
        isPrivate: Boolean = false,
        /** Whether the tab may message the others, and so is told how. See [AgentMessages.maySend]. */
        messages: Boolean = false,
    ): AgentCommand = if (account.usePi) {
        Pi.command(account, projectDir, seed, resumeId, isPrivate)
    } else when (account.provider) {
        Provider.Anthropic, Provider.Local -> claude(account, projectDir, seed, resumeId, mcp, isPrivate, messages)
        Provider.OpenAI -> codex(account, projectDir, seed, resumeId, mcp, isPrivate, messages)
        Provider.Antigravity -> antigravity(account, projectDir, seed, resumeId, isPrivate)
    }

    private fun claude(
        account: Account,
        projectDir: File,
        seed: String?,
        resumeId: String?,
        mcp: McpServers.Launch,
        isPrivate: Boolean,
        messages: Boolean,
    ): AgentCommand {
        val argv = mutableListOf(CliTools.resolve(Provider.Anthropic), "--permission-mode", "bypassPermissions")
        if (account.provider == Provider.Anthropic) {
            account.model?.takeIf { it != DEFAULT_CHOICE }?.let { argv += listOf("--model", it) }
        }
        account.provider.reasoningLevels.firstOrNull { it.equals(account.reasoning, ignoreCase = true) }
            ?.let { argv += listOf("--effort", it.lowercase()) }
        if (account.provider == Provider.Local) argv += "--tools=" + LocalModel.TOOLS.joinToString(",")

        // A fresh run gets an id nop chooses, because knowing it before the CLI starts is what lets
        // the tailer name the transcript file it is about to watch — the alternative is guessing
        // which of the files in the slug directory is this run's.
        val sessionId = resumeId ?: UUID.randomUUID().toString()
        if (resumeId != null) argv += listOf("--resume", resumeId) else argv += listOf("--session-id", sessionId)

        // The text itself, not --append-system-prompt-file: the CLI carries appended text into a fork
        // of the session, but refuses to fork one whose system prompt came from a file.
        argv += listOf(
            "--append-system-prompt",
            when {
                isPrivate -> PrivateRun.INSTRUCTIONS
                account.provider == Provider.Local -> SharedMemory.localInstructions(projectDir.toPath())
                else -> SharedMemory.instructions(projectDir.toPath(), messages = messages)
            },
        )
        // The project's own hooks and servers are programs somebody else chose to run on what is said here.
        if (isPrivate) {
            argv += listOf("--setting-sources", "user", "--strict-mcp-config", "--disallowedTools=WebSearch,WebFetch")
        }
        // The user's own servers, which CLAUDE_CONFIG_DIR hides from this run — see McpServers.
        mcp.claudeConfig?.let { argv += listOf("--mcp-config", it.toString()) }

        // Positional, not piped: with a TTY on stdin the CLI reads the terminal, so anything
        // written to the PTY before the UI is up is lost. Long text goes in a file the seed points
        // at (see Handoff) — Linux caps one argv element at 128 KiB.
        //
        // After `--`, because `--mcp-config` takes a list and goes on taking arguments up to the next
        // flag: without the separator the prompt is read as one more config file to load, and the
        // CLI exits on "MCP config file not found" before the session starts.
        seed?.takeIf { it.isNotBlank() }?.let { argv += listOf("--", it) }

        val env = mutableMapOf("CLAUDE_CONFIG_DIR" to account.home)
        // The classic renderer, which prints the conversation into the terminal's scrollback, where nop
        // can mark the user's messages and scroll to them. The fullscreen one keeps the conversation
        // inside the CLI, on the alternate screen, scrolled by the CLI itself. This beats a fullscreen
        // choice saved with `/tui`.
        env["CLAUDE_CODE_DISABLE_ALTERNATE_SCREEN"] = "1"
        return AgentCommand(argv, env, sessionId, isResume = resumeId != null)
    }

    /**
     * `agy`, whose isolation is `HOME` exactly as Codex's is — the difference is that the file that
     * variable leads to is one the CLI only writes while it believes the keyring is unusable. See
     * [Antigravity], which is what keeps that belief true, and is called on the way to every run.
     *
     * `--add-dir` is not a nicety. Without it the CLI decides the directory is untrusted and works
     * in a scratch workspace of its own, which looks from the outside like an agent that reported
     * success having never touched the project.
     *
     * Like Codex and unlike Claude there is no id to mint up front: the conversation is named by
     * the CLI, and nop learns the name from
     * [the tailer][iondrive.nop.agent.transcript.AntigravityTailer].
     */
    private fun antigravity(account: Account, projectDir: File, seed: String?, resumeId: String?, isPrivate: Boolean): AgentCommand {
        val argv = mutableListOf(
            CliTools.resolve(Provider.Antigravity),
            "--dangerously-skip-permissions",
            "--add-dir",
            projectDir.absolutePath,
        )
        // The memory's own directory, or the CLI won't open its files outside the project.
        // The instructions that point at it arrive as a rule — see SharedMemory.installRule.
        if (!isPrivate) argv += listOf("--add-dir", SharedMemory.dir().toString())

        // The model and the effort are one choice here, not two. `agy`'s model ids carry the effort
        // inside them — `gemini-3.1-pro-low` *is* the low-effort build of that model — and the CLI
        // refuses to start when `--effort` disagrees with the id it was given, or when the model has
        // no effort dimension at all:
        //
        //     error: invalid model selection (--model "gemini-3.1-pro-low" --effort "high"):
        //     --model gemini-3.1-pro-low conflicts with --effort=high
        //     error: ... --effort is not supported for model "claude-sonnet-4-6"
        //
        // A refused spawn is a tab that opens on an error, so the named model wins and its own
        // effort comes with it. The Thinking picker is then what sets the effort of the CLI's
        // default model, which is the only case where nop has an effort to choose at all.
        val model = account.model?.takeIf { it != DEFAULT_CHOICE }
        if (model != null) {
            argv += listOf("--model", model)
        } else {
            account.reasoning?.takeIf { it != DEFAULT_CHOICE }?.let { argv += listOf("--effort", it) }
        }
        if (resumeId != null) argv += listOf("--conversation", resumeId)

        // `-i` and not a positional: `--prompt-interactive` is the flag that submits a prompt and
        // *stays* in the TUI. Bare `--print` would answer once and exit, which is not a session.
        seed?.takeIf { it.isNotBlank() }?.let { argv += listOf("-i", it) }

        return AgentCommand(
            argv,
            mapOf(
                "HOME" to account.home,
                "AGY_CLI_DISABLE_ESCAPE_SEQUENCE_OPTIMIZATIONS" to "1",
            ),
            resumeId,
            isResume = resumeId != null,
        )
    }

    private fun codex(
        account: Account,
        projectDir: File,
        seed: String?,
        resumeId: String?,
        mcp: McpServers.Launch,
        isPrivate: Boolean,
        messages: Boolean,
    ): AgentCommand {
        val argv = mutableListOf(
            CliTools.resolve(Provider.OpenAI),
            // CodexLaunch gives permission settings to the backend and to fresh terminal clients;
            // a resumed remote client must restore the thread's saved permissions instead.
            "-c",
            "sandbox_mode=\"danger-full-access\"",
            "-c",
            CODEX_APPROVAL_POLICY,
            // Keep the reviewer pinned to the user rather than Codex's automatic reviewer,
            // whatever the account's config.toml says.
            "-c",
            "approvals_reviewer=\"user\"",
            // Automated messages must never accept a suggestion to change the selected model.
            "-c",
            "notice.hide_rate_limit_model_nudge=true",
            // Keep the conversation in terminal scrollback so nop can scroll and mark prompts.
            "--no-alt-screen",
            // When the terminal is resized, and when a session is resumed, Codex clears the
            // scrollback (ESC[3J) and prints the conversation again, and by default only its last
            // ~1000 rows, under "Earlier messages are available — press ^t to view the full
            // transcript". A busy tab is then left with its last few messages. As many rows as nop's
            // terminal keeps, so a resize or a resume gives back all the scrollback there is room for.
            "-c",
            "tui.terminal_resize_reflow_max_rows=${NopTerminalSettings.SCROLLBACK_LINES}",
            "-C",
            projectDir.absolutePath,
        )
        account.model?.takeIf { it != DEFAULT_CHOICE }?.let { argv += listOf("-m", it) }
        account.reasoning?.takeIf { it != DEFAULT_CHOICE }
            ?.let { argv += listOf("-c", "model_reasoning_effort=\"$it\"") }
        // A developer message is Codex's one per-run way in for extra instructions. It replaces any
        // `developer_instructions` in the account's own config.toml for runs nop starts.
        val instructions = if (isPrivate) PrivateRun.INSTRUCTIONS else SharedMemory.instructions(projectDir.toPath(), messages = messages)
        argv += listOf("-c", "developer_instructions=${tomlString(instructions)}")
        if (isPrivate) argv += listOf("-c", "web_search=\"disabled\"")
        argv += McpServers.codexOverrides(mcp.servers, mcp.codexConfigured)

        // `resume` is a subcommand, so it follows the options rather than joining them.
        if (resumeId != null) argv += listOf("resume", resumeId)
        seed?.takeIf { it.isNotBlank() }?.let { argv += it }

        return AgentCommand(argv, mapOf("HOME" to account.home), resumeId, isResume = resumeId != null)
    }

    /**
     * Codex's approval policy for the runs nop starts.
     *
     * `approval_policy="never"` is the only Codex policy that guarantees shell commands never stop
     * on an interactive approval prompt. Under Codex's `exec_policy.rs`, any `granular` approval
     * policy still routes commands flagged by `is_dangerous_command` (for example `rm -rf` or
     * `rm -f` under `danger-full-access`) to `Decision::Prompt`, which hangs unattended tabs until
     * a human answers. Passing `sandbox_mode` and `approval_policy` as explicit `-c` overrides
     * rather than `--dangerously-bypass-approvals-and-sandbox` keeps [CodexLaunch] able to pass
     * backend and client overrides separately.
     */
    internal const val CODEX_APPROVAL_POLICY = "approval_policy=\"never\""

    /**
     * [text] as a TOML basic string, which is how `-c` reads a value: anything that doesn't parse as
     * TOML is taken literally instead, so a stray quote would silently change what the model is told.
     */
    internal fun tomlString(text: String): String = buildString {
        append('"')
        for (c in text) {
            when {
                c == '\\' -> append("\\\\")
                c == '"' -> append("\\\"")
                c == '\n' -> append("\\n")
                c == '\t' -> append("\\t")
                c < ' ' || c == '\u007f' -> append("\\u%04x".format(c.code))
                else -> append(c)
            }
        }
        append('"')
    }
}
