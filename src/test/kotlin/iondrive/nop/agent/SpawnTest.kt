package iondrive.nop.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Guards the two things a spawn has to get right: the argv that decides how the CLI behaves, and
 * the environment that decides *whose account it runs as*.
 *
 * The environment half is checked against `agent/env-capture.json`, a record of the environment
 * every account and reasoning level must get, rather than a restatement of the code. Isolation
 * failing is silent: three accounts sharing one login look exactly like three accounts working,
 * right up until the usage of one of them is spent by all three.
 *
 * The argv half is checked against the design instead: nop runs the CLIs' interactive TUIs, and
 * what each is started with follows from that.
 */
class SpawnTest {

    private val projectDir = File("/home/dev/nop")

    private fun claude(model: String? = null, reasoning: String? = null) = Account(
        name = "claude-main",
        provider = Provider.Anthropic,
        home = "/home/dev/.local/share/nop/agent/homes/claude-main",
        model = model,
        reasoning = reasoning,
    )

    private fun codex(model: String? = null, reasoning: String? = null) = Account(
        name = "codex-main",
        provider = Provider.OpenAI,
        home = "/home/dev/.local/share/nop/agent/homes/codex-main",
        model = model,
        reasoning = reasoning,
    )

    private fun antigravity(model: String? = null, reasoning: String? = null) = Account(
        name = "google-main",
        provider = Provider.Antigravity,
        home = "/home/dev/.local/share/nop/agent/homes/google-main",
        model = model,
        reasoning = reasoning,
    )

    @Test
    fun `the environment matches the capture for every account and reasoning level`() {
        val text = checkNotNull(javaClass.getResourceAsStream("/agent/env-capture.json"))
            .bufferedReader().readText()
        val capture = Json.parseToJsonElement(text).jsonObject
        val homes = capture["homes"]!!.jsonObject
        val cases = capture["cases"]!!.jsonArray
        assertTrue(cases.size > 20, "the capture should cover every reasoning level of both providers")

        for (element in cases) {
            val case = element.jsonObject
            val providerId = case["provider"]!!.jsonPrimitive.content
            val provider = checkNotNull(Provider.byId(providerId)) { "unknown provider $providerId" }
            val account = Account(
                name = case["account"]!!.jsonPrimitive.content,
                provider = provider,
                home = homes[providerId]!!.jsonPrimitive.content,
                model = case["model"]!!.jsonPrimitive.contentOrNull,
                reasoning = case["reasoning"]!!.jsonPrimitive.contentOrNull,
            )
            val expected = (case["env"] as JsonObject).mapValues { it.value.jsonPrimitive.content }

            val actual = Spawn.command(account, projectDir).env

            assertEquals(expected, actual, "env for ${account.provider.id} reasoning=${account.reasoning}")
        }
    }

    @Test
    fun `a claude run bypasses permissions and carries a session id nop minted`() {
        val command = Spawn.command(claude(), projectDir)

        assertEquals("bypassPermissions", command.argv.after("--permission-mode"))
        val id = command.argv.after("--session-id")
        assertEquals(command.nativeSessionId, id)
        // The id must be a real UUID: it is what names the transcript file the tailer will follow,
        // so the CLI has to accept it and file the session under exactly it.
        assertTrue(
            id!!.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")),
            "expected a UUID session id, got $id",
        )
        assertFalse("--resume" in command.argv)
    }

    @Test
    fun `two claude runs never share a session id`() {
        val first = Spawn.command(claude(), projectDir).nativeSessionId
        val second = Spawn.command(claude(), projectDir).nativeSessionId
        assertTrue(first != second, "each run must get its own transcript, not append to the last one")
    }

    @Test
    fun `resuming claude passes the id through and mints no new one`() {
        val command = Spawn.command(claude(), projectDir, resumeId = "abc-123")

        assertEquals("abc-123", command.argv.after("--resume"))
        assertEquals("abc-123", command.nativeSessionId)
        assertTrue(command.isResume, "command must be marked as resume")
        assertFalse("--session-id" in command.argv, "a resume must not also ask for a fresh id")
        assertFalse(Spawn.command(claude(), projectDir).isResume, "fresh run must not be marked as resume")
    }

    @Test
    fun `a default model or reasoning passes no flag at all`() {
        val command = Spawn.command(claude(model = DEFAULT_CHOICE, reasoning = DEFAULT_CHOICE), projectDir)

        assertFalse("--model" in command.argv)
        assertFalse("--effort" in command.argv)
    }

    @Test
    fun `an explicit claude model and reasoning reach the CLI`() {
        val command = Spawn.command(claude(model = "claude-opus-5", reasoning = "high"), projectDir)

        assertEquals("claude-opus-5", command.argv.after("--model"))
        assertEquals("high", command.argv.after("--effort"))
    }

    @Test
    fun `a local account passes the reasoning it is set to and nothing by default`() {
        fun argv(reasoning: String?) = Spawn.command(
            Account("local", Provider.Local, "/home/dev/.local/share/nop/agent/homes/local", reasoning = reasoning),
            projectDir,
        ).argv

        for (level in listOf("low", "medium", "high", "xhigh", "max")) {
            assertTrue(level in Provider.Local.reasoningLevels)
            assertEquals(level, argv(level).after("--effort"))
        }
        for (unset in listOf(null, DEFAULT_CHOICE)) assertFalse("--effort" in argv(unset))
    }

    @Test
    fun `a local account is given only the tools a local model can use, fresh, resumed or private`() {
        val local = Account("local", Provider.Local, "/home/dev/.local/share/nop/agent/homes/local")
        val runs = listOf(
            Spawn.command(local, projectDir, seed = "Count the pears."),
            Spawn.command(local, projectDir, resumeId = "11111111-2222-3333-4444-555555555555"),
            Spawn.command(local, projectDir, isPrivate = true),
        )

        for (run in runs) {
            // One argument: the flag takes a list, and as a word of its own would go on to take what follows.
            val tools = run.argv.single { it.startsWith("--tools") }.removePrefix("--tools=").split(",")
            assertTrue(tools.containsAll(listOf("Bash", "Read", "Edit", "Write", "AskUserQuestion")), "$tools")
            for (left in listOf("WebSearch", "Agent", "Workflow", "Monitor", "Skill")) assertFalse(left in tools, left)
        }
        assertEquals(listOf("--", "Count the pears."), runs.first().argv.takeLast(2))
        assertTrue(Spawn.command(claude(), projectDir).argv.none { it.startsWith("--tools") }, "a Claude account keeps every tool")
    }

    @Test
    fun `a handover to Opus 5 point 5 requests xhigh effort on its first turn`() {
        val seed = "Continue the handed-over task."
        for (reasoning in listOf("xHigh", "xhigh")) {
            val command = Spawn.command(claude(model = "claude-opus-5-5", reasoning = reasoning), projectDir, seed = seed)

            assertEquals("claude-opus-5-5", command.argv.after("--model"))
            assertEquals("xhigh", command.argv.after("--effort"))
            assertEquals(listOf("--", seed), command.argv.takeLast(2))
            assertTrue(command.argv.indexOf("--effort") < command.argv.indexOf("--"))
            assertFalse("MAX_THINKING_TOKENS" in command.env)
        }
    }

    /**
     * Codex must never stop an unattended tab on an interactive shell approval prompt. Under
     * Codex's exec policy, any `granular` approval policy still prompts on commands flagged as
     * dangerous (such as `rm -rf`), so nop must pass `approval_policy="never"` rather than a
     * granular table.
     */
    @Test
    fun `a codex run sets approval_policy to never so dangerous commands cannot block unattended tabs`() {
        val command = Spawn.command(codex(), projectDir)

        assertFalse("--dangerously-bypass-approvals-and-sandbox" in command.argv)
        assertTrue("sandbox_mode=\"danger-full-access\"" in command.argv.configs())
        val policy = command.argv.configs().single { it.startsWith("approval_policy=") }
        assertEquals("approval_policy=\"never\"", policy)
        assertFalse("granular" in policy, "granular policies still prompt on dangerous commands: $policy")
        assertTrue("approvals_reviewer=\"user\"" in command.argv.configs())
        assertTrue("notice.hide_rate_limit_model_nudge=true" in command.argv.configs())
    }

    /**
     * A resize or a resume makes Codex clear the scrollback and print the conversation again, by
     * default only its last ~1000 rows. It should print as much as the terminal keeps, on a resume
     * too, so the limit goes ahead of the subcommand.
     */
    @Test
    fun `a codex run reprints as much of the conversation as nop's terminal keeps`() {
        val limit = "tui.terminal_resize_reflow_max_rows=${iondrive.nop.terminal.NopTerminalSettings.SCROLLBACK_LINES}"

        assertTrue(limit in Spawn.command(codex(), projectDir).argv.configs())
        val resumed = Spawn.command(codex(), projectDir, resumeId = "roll-7").argv
        assertTrue(resumed.indexOf(limit) in 1 until resumed.indexOf("resume"), "$resumed")
    }

    @Test
    fun `a codex run is pointed at the project`() {
        val command = Spawn.command(codex(), projectDir)

        assertTrue("--no-alt-screen" in command.argv)
        assertEquals(projectDir.absolutePath, command.argv.after("-C"))
        // Codex names its own session, so there is nothing to know until it writes its first line.
        assertEquals(null, command.nativeSessionId)
    }

    @Test
    fun `codex offers extra high reasoning and passes it as a quoted config override`() {
        assertTrue("xhigh" in Provider.OpenAI.reasoningLevels)
        val command = Spawn.command(codex(model = "gpt-5.5-codex", reasoning = "xhigh"), projectDir)

        assertEquals("gpt-5.5-codex", command.argv.after("-m"))
        assertTrue("model_reasoning_effort=\"xhigh\"" in command.argv.configs(), "${command.argv}")
    }

    @Test
    fun `resume is a subcommand, so it follows every codex option`() {
        val command = Spawn.command(codex(model = "gpt-5.5"), projectDir, resumeId = "roll-7")

        val resumeAt = command.argv.indexOf("resume")
        assertTrue(resumeAt > 0, "expected a resume subcommand")
        assertEquals("roll-7", command.argv[resumeAt + 1])
        assertTrue(command.argv.indexOf("--no-alt-screen") in 1 until resumeAt)
        assertTrue(
            command.argv.indexOf("-m") < resumeAt,
            "options must come before the subcommand or the CLI rejects them: ${command.argv}",
        )
    }

    /**
     * `HOME`, and nothing else. This is the assertion the whole provider rests on: `agy` keeps its
     * login under the home it is given, and three accounts that share a home share one login.
     */
    @Test
    fun `an antigravity run is isolated by its own home`() {
        val command = Spawn.command(antigravity(), projectDir)

        assertEquals(
            mapOf(
                "HOME" to "/home/dev/.local/share/nop/agent/homes/google-main",
                "AGY_CLI_DISABLE_ESCAPE_SEQUENCE_OPTIMIZATIONS" to "1",
            ),
            command.env,
        )
    }

    @Test
    fun `an antigravity run skips permissions and is given the project as a workspace`() {
        val command = Spawn.command(antigravity(), projectDir)

        assertTrue("--dangerously-skip-permissions" in command.argv)
        // Without --add-dir the CLI treats the directory as untrusted and works in a scratch
        // workspace of its own — a run that reports success having never touched the project.
        assertEquals(projectDir.absolutePath, command.argv.after("--add-dir"))
        // Like Codex, it names its own conversation; nothing is known until it opens one.
        assertEquals(null, command.nativeSessionId)
    }

    @Test
    fun `an explicit antigravity model reaches the CLI`() {
        val command = Spawn.command(antigravity(model = "gemini-3.1-pro-high"), projectDir)

        assertEquals("gemini-3.1-pro-high", command.argv.after("--model"))
    }

    /**
     * An effort with no model of its own: this is the case the Thinking picker exists for on this
     * provider, and it is the CLI's default model whose effort it sets.
     */
    @Test
    fun `an antigravity effort on the default model reaches the CLI`() {
        val command = Spawn.command(antigravity(reasoning = "high"), projectDir)

        assertEquals("high", command.argv.after("--effort"))
        assertFalse("--model" in command.argv)
    }

    /**
     * The CLI refuses a run whose `--effort` disagrees with the effort named in its `--model`, and
     * every id it offers names one. Sending both is a tab that opens on
     * `invalid model selection` instead of a session.
     */
    @Test
    fun `a named antigravity model carries its own effort, so none is sent beside it`() {
        val command = Spawn.command(antigravity(model = "gemini-3.1-pro-low", reasoning = "high"), projectDir)

        assertEquals("gemini-3.1-pro-low", command.argv.after("--model"))
        assertFalse("--effort" in command.argv, "the CLI rejects this pair: ${command.argv}")
    }

    @Test
    fun `a default antigravity model or effort passes no flag at all`() {
        val command = Spawn.command(antigravity(model = DEFAULT_CHOICE, reasoning = DEFAULT_CHOICE), projectDir)

        assertFalse("--model" in command.argv)
        assertFalse("--effort" in command.argv)
    }

    @Test
    fun `resuming antigravity names the conversation and mints nothing`() {
        val command = Spawn.command(antigravity(), projectDir, resumeId = "conv-7")

        assertEquals("conv-7", command.argv.after("--conversation"))
        assertEquals("conv-7", command.nativeSessionId)
    }

    /**
     * `-i` and not `-p`: print mode answers once and exits, which is a script, not a session. The
     * distinction is invisible in the argv and total in the result.
     */
    @Test
    fun `a seeded antigravity run stays in its TUI`() {
        val command = Spawn.command(antigravity(), projectDir, seed = "Carry on from Claude Code.")

        assertEquals("Carry on from Claude Code.", command.argv.after("-i"))
        assertFalse("-p" in command.argv)
        assertFalse("--print" in command.argv)
    }

    @Test
    fun `antigravity disables escape sequence optimizations to avoid rendering artifacts in jediterm`() {
        val command = Spawn.command(antigravity(), projectDir)
        assertEquals("1", command.env["AGY_CLI_DISABLE_ESCAPE_SEQUENCE_OPTIMIZATIONS"])
    }

    /**
     * Each CLI is told where the shared memory is in the one way it takes extra instructions. `agy`
     * takes them as a rule instead (see SharedMemoryTest), and needs the memory's directory as a
     * second workspace before it will open the file; the project stays the first.
     */
    @Test
    fun `every run is pointed at the shared memory`() {
        val instructions = SharedMemory.instructions(projectDir.toPath())

        assertEquals(instructions, Spawn.command(claude(), projectDir).argv.after("--append-system-prompt"))
        assertTrue(
            "developer_instructions=${Spawn.tomlString(instructions)}" in Spawn.command(codex(), projectDir).argv,
        )
        // How to message the other tabs is in it only for a tab that may.
        val messaging = SharedMemory.instructions(projectDir.toPath(), messages = true)
        assertEquals(messaging, Spawn.command(claude(), projectDir, messages = true).argv.after("--append-system-prompt"))
        assertTrue(
            "developer_instructions=${Spawn.tomlString(messaging)}" in Spawn.command(codex(), projectDir, messages = true).argv,
        )
        val local = Account("local", Provider.Local, "/home/dev/.local/share/nop/agent/homes/local")
        assertEquals(
            SharedMemory.localInstructions(projectDir.toPath()),
            Spawn.command(local, projectDir).argv.after("--append-system-prompt"),
        )
        val agy = Spawn.command(antigravity(), projectDir).argv
        assertEquals(
            listOf(projectDir.absolutePath, SharedMemory.dir().toString()),
            agy.indices.filter { agy[it] == "--add-dir" }.map { agy[it + 1] },
        )
    }

    @Test
    fun `the codex developer message stays one TOML string whatever the path holds`() {
        assertEquals(
            "\"say \\\"hi\\\" at C:\\\\nop\\nthen\\ttab\\u0001\"",
            Spawn.tomlString("say \"hi\" at C:\\nop\nthen\ttab\u0001"),
        )
    }

    @Test
    fun `a resumed codex run still gets the developer message ahead of the subcommand`() {
        val argv = Spawn.command(codex(), projectDir, resumeId = "roll-7").argv

        val message = argv.indexOfFirst { it.startsWith("developer_instructions=") }
        assertTrue(message in 1 until argv.indexOf("resume"), "options must precede the subcommand: $argv")
    }

    @Test
    fun `a seed prompt is the last argument, so long text can't be mistaken for a flag value`() {
        val seed = "Continue the task handed over from Claude Code."

        val accounts = listOf(
            claude(model = "m", reasoning = "high"),
            codex(model = "m", reasoning = "high"),
            antigravity(model = "m", reasoning = "high"),
        )
        for (account in accounts) {
            val argv = Spawn.command(account, projectDir, seed = seed).argv
            assertEquals(seed, argv.last(), "the seed should come last for ${account.provider.id}")
        }
    }

    @Test
    fun `a blank seed adds no empty argument`() {
        for (account in listOf(claude(), codex(), antigravity())) {
            val argv = Spawn.command(account, projectDir, seed = "   ").argv
            assertFalse(argv.any { it.isBlank() }, "a blank seed must not become an empty prompt: $argv")
        }
    }

    /** The value following [flag], or null when the flag isn't there. */
    private fun List<String>.after(flag: String): String? =
        indexOf(flag).takeIf { it >= 0 && it + 1 < size }?.let { this[it + 1] }

    /** Every `-c` override, in order. */
    private fun List<String>.configs(): List<String> =
        indices.filter { this[it] == "-c" && it + 1 < size }.map { this[it + 1] }
}
