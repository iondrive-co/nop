package iondrive.nop.agent.transcript

import iondrive.nop.agent.AgentEvent
import iondrive.nop.agent.Activity
import iondrive.nop.agent.ActivityTracker
import iondrive.nop.agent.Block
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlinx.serialization.json.JsonPrimitive

/**
 * The Codex rollout reader, against an anonymised slice of real rollouts.
 *
 * Codex's format is nothing like Claude's — messages, tool calls and token counts arrive as
 * separate record kinds, tools are named differently, and a turn's usage is reported *after* the
 * message it belongs to. The point of these assertions is that both formats come out the other side
 * in one vocabulary, because that is the only thing that makes a summary written by one provider
 * readable by the other.
 */
class CodexTailerTest {
    @Test
    fun `Codex distinguishes final replies from commentary across turns`() {
        val messages = mutableListOf<CodexTailer.DisplayMessage>()
        val tailer = CodexTailer(Path.of("/nowhere")) { messages += it }
        fun replies() = messages.filter { it.final }.map { it.text }
        tailer.parse(assistantReply("I’ll check the stockroom.", phase = "commentary"))
        tailer.parse(assistantReply("There are **six** cases.\n\nTwo are reserved."))
        val completion = tailer.parse(turnComplete("There are **six** cases.\n\nTwo are reserved.")).single()
            as AgentEvent.AssistantMessage
        assertTrue(completion.blocks.isEmpty())
        tailer.parse(rollout("event_msg", """{"type":"user_message","message":"Please refresh the inventory."}"""))
        tailer.parse(assistantReply("Checking the reservations.", phase = "commentary"))
        tailer.parse(assistantReply(" "))
        tailer.parse(turnComplete("Checking the reservations."))
        tailer.parse(turnComplete(null))
        tailer.parse(rollout("event_msg", """{"type":"task_complete","error":{"message":"Unavailable"},"last_agent_message":"A partial draft"}"""))
        assertEquals(listOf("There are **six** cases.\n\nTwo are reserved."), replies())
        assertEquals(listOf("I’ll check the stockroom.", "Checking the reservations."),
            messages.filterNot { it.final }.map { it.text })

        tailer.parse(turnComplete("Five cases remain."))
        assertEquals(listOf("There are **six** cases.\n\nTwo are reserved.", "Five cases remain."), replies())
    }

    @Test
    fun `restoring a reply reads complete records before the follower offset`(@TempDir tmp: Path) {
        val replies = mutableListOf<String>()
        val tailer = CodexTailer(tmp) { if (it.final) replies += it.text }
        val file = tmp.resolve("rollout-example.jsonl")
        val longReply = "The café inventory follows.\n" + "A box of tins.\n".repeat(5000)
        val previous = listOf(turnComplete("Previous turn."), assistantReply(longReply), turnComplete(null))
            .joinToString("\n", postfix = "\n")
        val next = turnComplete("The next answer is read live.")
        Files.writeString(file, previous + next + "\n")
        val offset = previous.toByteArray().size.toLong()

        val restored = tailer.restoreMessagePhases(file, offset + 5)
        assertEquals(listOf("Previous turn.", longReply), restored.filter { it.final }.map { it.text })
        tailer.parse(next)
        assertEquals(listOf("The next answer is read live."), replies)
        assertTrue(tailer.restoreMessagePhases(file, 0).isEmpty())
    }

    @Test
    fun `restoring across a silent turn ignores its completion commentary`(@TempDir tmp: Path) {
        val replies = mutableListOf<String>()
        val tailer = CodexTailer(tmp) { if (it.final) replies += it.text }
        val file = tmp.resolve("rollout-example.jsonl")
        val progress = "Reviewing the afternoon schedule."
        val priorReply = "The afternoon delivery is confirmed."
        val openTurn = listOf(
            turnComplete(priorReply),
            rollout("event_msg", """{"type":"task_started"}"""),
            assistantReply(progress, phase = "commentary"),
        ).joinToString("\n", postfix = "\n")
        val completion = turnComplete(progress)
        Files.writeString(file, "$openTurn$completion\n")

        val open = tailer.restoreMessagePhases(file, openTurn.toByteArray().size.toLong())
        tailer.parse(completion)
        assertTrue(replies.isEmpty())
        val restored = tailer.restoreMessagePhases(file, Files.size(file))
        assertEquals(listOf(CodexTailer.DisplayMessage(priorReply, true), CodexTailer.DisplayMessage(progress, false)), restored)
        assertEquals(open, restored)
    }

    private fun assistantReply(text: String, phase: String = "final_answer"): String = rollout(
        "response_item",
        """{"type":"message","role":"assistant","phase":"$phase","content":[{"type":"output_text","text":${JsonPrimitive(text)}}]}""",
    )

    private fun turnComplete(text: String?): String = rollout(
        "event_msg",
        """{"type":"task_complete","last_agent_message":${JsonPrimitive(text)}}""",
    )

    private fun rollout(type: String, payload: String): String = """{"type":"$type","payload":$payload}"""

    @Test
    fun `finishing or interrupting a turn releases its unanswered async question`() {
        for (ending in listOf(
            """{"type":"task_complete","last_agent_message":"Finished checking."}""",
            """{"type":"task_complete","error":{"message":"request failed"}}""",
            """{"type":"turn_aborted","reason":"interrupted"}""",
        )) {
            val tailer = CodexTailer(Path.of("/nowhere"))
            val tracker = ActivityTracker()
            tracker.onTitle("[ ⠹ ] Working | example", at = 0)
            fun feed(type: String, payload: String): List<AgentEvent> =
                tailer.parse("""{"timestamp":"2027-03-04T10:00:00Z","type":"$type","payload":$payload}""")
                    .onEach(tracker::onEvent)
            feed("response_item", """{"type":"function_call","name":"request_user_input_async","call_id":"survey","arguments":"{}"}""")
            feed("response_item", """{"type":"function_call_output","call_id":"survey","output":"{\"accepted\":true}"}""")
            feed("response_item", """{"type":"message","role":"assistant","phase":"commentary","content":[{"type":"output_text","text":"Continuing the check."}]}""")
            assertEquals(Activity.Asking, tracker.activity(now = 10_000))

            val completed = feed("event_msg", ending).filterIsInstance<AgentEvent.AssistantMessage>().single()
            assertTrue(completed.blocks.isEmpty(), "completion does not duplicate the final reply")
            assertEquals(Activity.Idle, tracker.activity(now = 10_000), ending)
            val restored = ActivityTracker().apply { restore(tracker.snapshot(), now = 20_000) }
            assertFalse(restored.activity(now = 30_000) == Activity.Asking, "a restart cannot revive the question")
        }
    }

    @Test
    fun `model settings and turn context are observations with their reasoning effort`() {
        val tailer = CodexTailer(java.nio.file.Path.of("/home/dev/agent"))
        val settings = tailer.parse("""{"timestamp":"2027-03-04T10:00:00Z","type":"event_msg","payload":{"type":"thread_settings_applied","thread_settings":{"model":"model-orchid","reasoning_effort":"high"}}}""")
        assertEquals("model-orchid", (settings.single() as AgentEvent.ModelObserved).model)
        assertEquals("high", (settings.single() as AgentEvent.ModelObserved).reasoning)
        val turn = tailer.parse("""{"timestamp":"2027-03-04T10:00:01Z","type":"turn_context","payload":{"model":"model-fern","effort":"medium"}}""")
        assertEquals("model-fern", (turn.single() as AgentEvent.ModelObserved).model)
    }

    private fun fixture(): List<String> =
        checkNotNull(javaClass.getResourceAsStream("/agent/codex-rollout.jsonl"))
            .bufferedReader().readLines().filter { it.isNotBlank() }

    private fun parseAll(tailer: CodexTailer = CodexTailer(Path.of("/nowhere"))): List<AgentEvent> =
        fixture().flatMap { tailer.parse(it) }

    @Test
    fun `the user's prompt and the agent's answer both come through`() {
        val events = parseAll()

        assertEquals(
            listOf("Check the two commits on this branch and say whether the second approach works"),
            events.filterIsInstance<AgentEvent.UserMessage>().map { it.text },
        )
        val answers = events.filterIsInstance<AgentEvent.AssistantMessage>()
            .flatMap { it.blocks }
            .filterIsInstance<Block.Text>()
        assertTrue(answers.isNotEmpty(), "no agent_message reached the log")
    }

    @Test
    fun `reasoning becomes a thinking block, the same shape Claude's does`() {
        val thinking = parseAll()
            .filterIsInstance<AgentEvent.AssistantMessage>()
            .flatMap { it.blocks }
            .filterIsInstance<Block.Thinking>()

        assertTrue(thinking.isNotEmpty())
        assertTrue(thinking.first().text.isNotBlank())
    }

    /**
     * The whole point of [Normalize]. A handoff summary that calls the same act `exec_command` in
     * one paragraph and `Bash` in the next makes the reader work out that they are the same thing —
     * which is exactly the work the summary was supposed to have done for them.
     */
    @Test
    fun `codex tool names arrive in the shared vocabulary`() {
        val started = parseAll().filterIsInstance<AgentEvent.ToolStarted>()

        assertEquals(listOf("Bash"), started.map { it.tool })
        assertEquals("git status --short", Normalize.describe("Bash", started.single().args))
    }

    @Test
    fun `a tool result is paired back to its call and carries the exit code from the output`() {
        val events = parseAll()
        val started = events.filterIsInstance<AgentEvent.ToolStarted>().single()
        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(started.callId, finished.callId)
        assertEquals(0, finished.exitCode)
        assertFalse(finished.isError)
        assertNotNull(finished.durationMs)
    }

    @Test
    fun `a non-zero exit code is an error`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:00.000Z","payload":{"type":"function_call",""" +
                """"name":"exec_command","arguments":"{\"cmd\":\"make test\"}","call_id":"c1"}}""",
        )

        val finished = tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:02.000Z","payload":{"type":"function_call_output",""" +
                """"call_id":"c1","output":"Wall time: 1s\nProcess exited with code 1\nOutput:\nFAILED"}}""",
        ).filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(1, finished.exitCode)
        assertTrue(finished.isError)
        assertEquals(2000, finished.durationMs)
    }

    /**
     * The exit code only ever appears in the short preamble Codex writes above a command's output.
     * Searching the whole thing would let a build log that happens to print the phrase set the code
     * of a command that in fact succeeded.
     */
    @Test
    fun `a command whose own output mentions an exit code is not misread`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        val output = "Wall time: 1s\nProcess exited with code 0\nOutput:\n" +
            "x".repeat(600) + "\nProcess exited with code 7\n"

        val finished = tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:00.000Z","payload":{"type":"function_call_output",""" +
                """"call_id":"c1","output":${kotlinx.serialization.json.JsonPrimitive(output)}}}""",
        ).filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(0, finished.exitCode, "the code in the preamble is the command's own")
    }

    /**
     * Codex reports what a turn cost in its own `token_count` event rather than on the message, so
     * the count is carried to the next assistant message. The fixture ends on the count — which is
     * where a real rollout has it, after the turn it describes — so the message it attaches to is
     * added here.
     */
    @Test
    fun `a turn's token count is carried onto the next assistant message`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        parseAll(tailer)

        val next = tailer.parse(
            """{"type":"event_msg","timestamp":"2026-09-15T00:01:00.000Z","payload":{"type":"agent_message",""" +
                """"message":"Done."}}""",
        ).filterIsInstance<AgentEvent.AssistantMessage>().single()

        val usage = next.usage
        assertNotNull(usage, "the token_count in the fixture reached no turn at all")
        assertEquals(23512L, usage!!.inputTokens)
        assertEquals(440L, usage.outputTokens)
        assertEquals(2432L, usage.cacheReadTokens)
        assertEquals(196L, usage.thinkingTokens)
    }

    @Test
    fun `token_count rate_limits update Usage live reading`(@TempDir tmp: Path) {
        val tailer = CodexTailer(tmp)
        val future = java.time.Instant.now().plusSeconds(3600).epochSecond
        val line = """{"type":"event_msg","timestamp":"2026-09-15T00:00:00.000Z","payload":{"type":"token_count",""" +
            """"info":{"total_token_usage":{"input_tokens":100,"output_tokens":20,"total_tokens":120}},""" +
            """"rate_limits":{"primary":{"used_percent":88.5,"window_minutes":300,"resets_at":$future},"secondary":null}}}"""

        tailer.parse(line)

        val live = iondrive.nop.agent.Usage.liveCodexReading(tmp)
        assertNotNull(live)
        assertEquals(88.5, live?.session?.percent)
    }

    @Test
    fun `a count is spent once, not repeated onto every later turn`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        parseAll(tailer)
        val line = """{"type":"event_msg","timestamp":"2026-09-15T00:01:00.000Z","payload":{"type":"agent_message",""" +
            """"message":"Done."}}"""

        tailer.parse(line)
        val second = tailer.parse(line).filterIsInstance<AgentEvent.AssistantMessage>().single()

        assertNull(second.usage, "the same turn's cost was counted twice")
    }

    @Test
    fun `the model comes from the turn context`() {
        val turns = parseAll().filterIsInstance<AgentEvent.AssistantMessage>()

        assertTrue(turns.all { it.model == "gpt-5.5" }, "turns reported ${turns.map { it.model }}")
    }

    @Test
    fun `an interrupted turn is recorded as one, so a handoff doesn't read as finished work`() {
        val tailer = CodexTailer(Path.of("/nowhere"))

        val aborted = tailer.parse(
            """{"type":"event_msg","timestamp":"2026-09-15T00:00:00.000Z","payload":{"type":"turn_aborted",""" +
                """"reason":"interrupted","duration_ms":36909}}""",
        ).filterIsInstance<AgentEvent.AssistantMessage>().single()

        assertEquals("aborted:interrupted", aborted.stopReason)
    }

    @Test
    fun `an exec_command_end supplies a real exit code and wall time`() {
        val tailer = CodexTailer(Path.of("/nowhere"))

        val finished = tailer.parse(
            """{"type":"event_msg","timestamp":"2026-09-15T00:00:00.000Z","payload":{"type":"exec_command_end",""" +
                """"call_id":"c9","exit_code":3,"stdout":"nope","duration":{"secs":2,"nanos":500000000}}}""",
        ).filterIsInstance<AgentEvent.ToolFinished>().single()

        assertEquals(3, finished.exitCode)
        assertEquals(2500, finished.durationMs)
        assertTrue(finished.isError)
    }

    @Test
    fun `the CLI's own preamble is not mistaken for something the user said`() {
        val tailer = CodexTailer(Path.of("/nowhere"))

        val events = tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:00.000Z","payload":{"type":"message",""" +
                """"role":"developer","content":[{"type":"input_text","text":"<permissions instructions>…"}]}}""",
        )

        assertTrue(events.isEmpty(), "the sandbox preamble is not a turn of the conversation")
    }

    @Test
    fun `a line that isn't JSON is skipped`() {
        assertTrue(CodexTailer(Path.of("/nowhere")).parse("not json at all").isEmpty())
    }

    @Test
    fun `response_item assistant message reaches the event log`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        tailer.parse(
            """{"type":"turn_context","timestamp":"2026-09-15T00:00:00.000Z","payload":{"model":"gpt-5.5"}}""",
        )

        val events = tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:01.000Z","payload":{"type":"message",""" +
                """"role":"assistant","content":[{"type":"output_text","text":"I will inspect the repository."}]}}""",
        )

        val message = events.filterIsInstance<AgentEvent.AssistantMessage>().single()
        assertEquals("gpt-5.5", message.model)
        val text = message.blocks.filterIsInstance<Block.Text>().single()
        assertEquals("I will inspect the repository.", text.text)
    }

    @Test
    fun `custom_tool_call with exec_command produces Bash tool call with command`() {
        val tailer = CodexTailer(Path.of("/nowhere"))

        val events = tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:01.000Z","payload":{"type":"custom_tool_call",""" +
                """"call_id":"c1","name":"exec","input":"text(await tools.exec_command({cmd:\"git status --short\"}));"}}""",
        )

        val started = events.filterIsInstance<AgentEvent.ToolStarted>().single()
        assertEquals("c1", started.callId)
        assertEquals("Bash", started.tool)
        assertEquals("git status --short", started.args["command"])
    }

    @Test
    fun `custom_tool_call with template literal backticks produces Bash tool call`() {
        val tailer = CodexTailer(Path.of("/nowhere"))

        val events = tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:01.000Z","payload":{"type":"custom_tool_call",""" +
                """"call_id":"c1","name":"exec","input":"const r=await tools.exec_command({cmd:`cat ${'$'}{p}`});"}}""",
        )

        val started = events.filterIsInstance<AgentEvent.ToolStarted>().single()
        assertEquals("c1", started.callId)
        assertEquals("Bash", started.tool)
        assertEquals("cat ${'$'}{p}", started.args["command"])
    }

    @Test
    fun `long strings in a code-mode script are read on a small stack`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        // 32k characters with 4000 escaped quotes: far past what a per-character recursive match
        // fits in a 512 KiB stack.
        val escaped = "word \\\"quoted\\\" ".repeat(2_000)
        val plain = "word \"quoted\" ".repeat(2_000)
        val cases = listOf(
            Triple("text(await tools.exec_command({cmd:\"echo $escaped\"}));", "Bash", "command" to "echo $plain"),
            Triple("text(await tools.exec_command({cmd:'echo $escaped'}));", "Bash", "command" to "echo $plain"),
            Triple("text(await tools.exec_command({cmd:`echo $escaped`}));", "Bash", "command" to "echo $plain"),
            Triple("text(await tools.web__run({q:\"$escaped\"}));", "WebSearch", "query" to plain),
            Triple("text(await tools.view_image({path:\"/tmp/$escaped\"}));", "Read", "file_path" to "/tmp/$plain"),
        )
        for ((code, tool, arg) in cases) {
            val line = """{"type":"response_item","timestamp":"2026-09-15T00:00:01.000Z","payload":""" +
                """{"type":"custom_tool_call","call_id":"c1","name":"exec","input":""" +
                kotlinx.serialization.json.JsonPrimitive(code).toString() + "}}"
            var result: Result<List<AgentEvent>>? = null
            val thread = Thread(null, { result = runCatching { tailer.parse(line) } }, "parse", 512L * 1024)
            thread.start()
            thread.join()

            val events = result!!.getOrThrow()
            val started = events.filterIsInstance<AgentEvent.ToolStarted>().single { it.tool == tool }
            assertEquals(arg.second, started.args[arg.first], "$tool ${arg.first}")
        }
    }

    @Test
    fun `custom_tool_call with apply_patch produces Write and Edit tool calls`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        val patch = "*** Begin Patch\\n*** Add File: docs/new.md\\n+new content\\n*** Update File: src/main.kt\\n-old\\n+new\\n*** Delete File: old.txt\\n"

        val events = tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:01.000Z","payload":{"type":"custom_tool_call",""" +
                """"call_id":"c2","name":"exec","input":"text(await tools.apply_patch(\"$patch\"));"}}""",
        )

        val started = events.filterIsInstance<AgentEvent.ToolStarted>()
        assertEquals(3, started.size)
        assertEquals("Write", started[0].tool)
        assertEquals("docs/new.md", started[0].args["file_path"])
        assertEquals("Edit", started[1].tool)
        assertEquals("src/main.kt", started[1].args["file_path"])
        assertEquals("Edit", started[2].tool)
        assertEquals("old.txt", started[2].args["file_path"])
    }

    @Test
    fun `custom_tool_call_output with JSON array and exit_code pairs back to call`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:01.000Z","payload":{"type":"custom_tool_call",""" +
                """"call_id":"c1","name":"exec","input":"text(await tools.exec_command({cmd:\"make test\"}));"}}""",
        )

        val events = tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:03.000Z","payload":{"type":"custom_tool_call_output",""" +
                """"call_id":"c1","output":[{"type":"input_text","text":"Script completed\nWall time 2.0s\nOutput:\n{\"chunk_id\":\"abc\",\"exit_code\":0,\"output\":\"ok\"}"}]}}""",
        )

        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals("c1", finished.callId)
        assertEquals(0, finished.exitCode)
        assertFalse(finished.isError)
        assertEquals(2000, finished.durationMs)
    }

    @Test
    fun `custom_tool_call_output with non-zero exit_code is an error`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:01.000Z","payload":{"type":"custom_tool_call",""" +
                """"call_id":"c1","name":"exec","input":"text(await tools.exec_command({cmd:\"make test\"}));"}}""",
        )

        val events = tailer.parse(
            """{"type":"response_item","timestamp":"2026-09-15T00:00:04.000Z","payload":{"type":"custom_tool_call_output",""" +
                """"call_id":"c1","output":[{"type":"input_text","text":"Script completed\nWall time 3.0s\nOutput:\n{\"chunk_id\":\"abc\",\"exit_code\":2,\"output\":\"FAIL\"}"}]}}""",
        )

        val finished = events.filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals("c1", finished.callId)
        assertEquals(2, finished.exitCode)
        assertTrue(finished.isError)
    }

    @Test
    fun `task_complete with error produces an aborted assistant message`() {
        val tailer = CodexTailer(Path.of("/nowhere"))

        val events = tailer.parse(
            """{"type":"event_msg","timestamp":"2026-09-15T00:00:00.000Z","payload":{"type":"task_complete",""" +
                """"turn_id":"t1","error":{"message":"usage limit reached"}}}""",
        )

        val message = events.filterIsInstance<AgentEvent.AssistantMessage>().single()
        assertEquals("aborted:usage limit reached", message.stopReason)
    }

    @Test
    fun `a handoff generated from codex 0-156-1 events contains conversation, files, commands, and remaining work`() {
        val tailer = CodexTailer(Path.of("/nowhere"))
        val lines = listOf(
            """{"type":"turn_context","timestamp":"2026-09-23T10:17:28.000Z","payload":{"model":"gpt-5.5"}}""",
            """{"type":"response_item","timestamp":"2026-09-23T10:17:28.100Z","payload":{"type":"message","role":"user","content":[{"type":"input_text","text":"Review closed plans and check status"}]}}""",
            """{"type":"response_item","timestamp":"2026-09-23T10:17:32.000Z","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"I will check the repo status and update the doc."}]}}""",
            """{"type":"response_item","timestamp":"2026-09-23T10:17:35.000Z","payload":{"type":"custom_tool_call","call_id":"c1","name":"exec","input":"text(await tools.exec_command({cmd:\"./gradlew test\"}));\ntext(await tools.apply_patch(\"*** Begin Patch\\n*** Update File: docs/plans/TODO/test.md\\n-old\\n+new\\n\"));"}}""",
            """{"type":"response_item","timestamp":"2026-09-23T10:17:39.000Z","payload":{"type":"custom_tool_call_output","call_id":"c1","output":[{"type":"input_text","text":"Script completed\nWall time 1.0s\nOutput:\n{\"chunk_id\":\"abc\",\"exit_code\":0,\"output\":\"ok\"}"}]}}""",
            """{"type":"response_item","timestamp":"2026-09-23T10:17:50.000Z","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":"Updated test.md and verified status. Ready for next steps."}]}}""",
        )
        val events = lines.flatMap { tailer.parse(it) }

        val summary = iondrive.nop.agent.Handoff.summary(events, iondrive.nop.agent.Provider.Anthropic)

        assertTrue("Review closed plans and check status" in summary)
        assertTrue("Modified: `docs/plans/TODO/test.md`" in summary)
        assertTrue("`./gradlew test`" in summary)
        assertTrue("succeeded" in summary)
        assertTrue("Updated test.md and verified status. Ready for next steps." in summary)
        assertTrue("Pick the task up from here rather than starting discovery again." in summary)
    }

    // ── Locating ──

    @Test
    fun `startup readiness is checked before any rollout directory exists`(@TempDir tmp: Path) {
        var checked = false
        val context = RunContext(tmp.resolve("work"), tmp, null, 71, resolveNativeSessionId = { checked = true; null })
        assertNull(CodexTailer(tmp).locate(context))
        assertTrue(checked)
    }

    @Test
    fun `a private backend waiting at startup cannot adopt a sibling rollout`(@TempDir tmp: Path) {
        val project = tmp.resolve("project").also { Files.createDirectories(it) }
        val now = System.currentTimeMillis()
        rollout(tmp, "rollout-sibling.jsonl", project.toString(), now)
        val tailer = CodexTailer(tmp)
        val context = RunContext(project, tmp, "stale-id", now, resolveNativeSessionId = { null })
        assertNull(tailer.locate(context))
        assertNull(tailer.nativeSessionId())
    }

    @Test
    fun `private backends identify simultaneous tabs regardless of file order or stale hints`(@TempDir tmp: Path) {
        val project = tmp.resolve("project").also { Files.createDirectories(it) }
        val now = System.currentTimeMillis()
        val orchid = rollout(tmp, "rollout-orchid.jsonl", project.toString(), now)
        val fern = rollout(tmp, "rollout-fern.jsonl", project.toString(), now + 500)
        val first = CodexTailer(tmp)
        val second = CodexTailer(tmp)
        assertEquals(orchid, first.locate(RunContext(project, tmp, "rollout-fern", now,
            resolveNativeSessionId = { "rollout-orchid" })))
        assertEquals(fern, second.locate(RunContext(project, tmp, null, now,
            resolveNativeSessionId = { "rollout-fern" })))
        assertEquals("rollout-orchid", first.nativeSessionId())
        assertEquals("rollout-fern", second.nativeSessionId())
    }

    @Test
    fun `a private backend whose transcript has not appeared never falls back to a sibling`(@TempDir tmp: Path) {
        val project = tmp.resolve("project").also { Files.createDirectories(it) }
        val now = System.currentTimeMillis()
        rollout(tmp, "rollout-sibling.jsonl", project.toString(), now)
        assertNull(CodexTailer(tmp).locate(RunContext(project, tmp, null, now,
            resolveNativeSessionId = { "thread-unwritten" })))
    }

    private fun rollout(
        home: Path,
        name: String,
        cwd: String,
        at: Long,
        source: String = "cli",
        originator: String = "codex-tui",
    ): Path {
        val dir = home.resolve(".codex/sessions/2026/09/15")
        Files.createDirectories(dir)
        val file = dir.resolve(name)
        Files.writeString(
            file,
            """{"type":"session_meta","timestamp":"2026-09-15T00:00:00.000Z","payload":""" +
                """{"id":"${name.removeSuffix(".jsonl")}","cwd":"$cwd","cli_version":"0.154.0","source":"$source","originator":"$originator"}}""" + "\n",
        )
        Files.setLastModifiedTime(file, FileTime.fromMillis(at))
        return file
    }

    /**
     * Codex names its own session, so the rollout has to be found rather than named. Matching on the
     * working directory as well as the time is what stops two sessions started seconds apart in two
     * projects from reading each other's transcripts.
     */
    @Test
    fun `the rollout is matched on the project it was opened in`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val project = tmp.resolve("project").also { Files.createDirectories(it) }
        val now = System.currentTimeMillis()
        val other = rollout(home, "rollout-other.jsonl", "/somewhere/else", now + 1_000)
        val mine = rollout(home, "rollout-mine.jsonl", project.toAbsolutePath().normalize().toString(), now)

        val tailer = CodexTailer(home)
        val located = tailer.locate(RunContext(project, home, null, now))

        assertEquals(mine, located, "the newer rollout belongs to a different project")
        assertEquals("rollout-mine", tailer.nativeSessionId(), "the id is what a native resume needs")
        assertTrue(Files.exists(other))
    }

    @Test
    fun `a rollout written before this run started is not adopted`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val project = tmp.resolve("project").also { Files.createDirectories(it) }
        val now = System.currentTimeMillis()
        rollout(home, "rollout-old.jsonl", project.toAbsolutePath().normalize().toString(), now - 600_000)

        assertNull(CodexTailer(home).locate(RunContext(project, home, null, now)))
    }

    @Test
    fun `nothing is located before the CLI has written anything`(@TempDir tmp: Path) {
        val project = tmp.resolve("project").also { Files.createDirectories(it) }

        assertNull(
            CodexTailer(tmp.resolve("empty-home"))
                .locate(RunContext(project, tmp, null, System.currentTimeMillis())),
        )
    }

    @Test
    fun `resuming by nativeSessionId finds the old transcript even when mtime is old`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val project = tmp.resolve("project").also { Files.createDirectories(it) }
        val now = System.currentTimeMillis()

        val oldRollout = rollout(
            home,
            "rollout-2026-09-22T18-55-23-target-session-id.jsonl",
            project.toAbsolutePath().normalize().toString(),
            now - 86_400_000,
        )
        // A newer background job or another session in the same project should NOT be adopted
        val newerRollout = rollout(
            home,
            "rollout-2026-09-27T00-55-36-hijacker-id.jsonl",
            project.toAbsolutePath().normalize().toString(),
            now,
        )

        val tailer = CodexTailer(home)
        val context = RunContext(project, home, "target-session-id", now)
        val located = tailer.locate(context)

        assertEquals(oldRollout, located, "resumed run must locate its requested transcript")
        assertEquals("target-session-id", tailer.nativeSessionId())
        assertTrue(Files.exists(newerRollout))
    }

    @Test
    fun `resuming by nativeSessionId returns null rather than adopting an unrelated rollout`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val project = tmp.resolve("project").also { Files.createDirectories(it) }
        val now = System.currentTimeMillis()

        val unrelated = rollout(
            home,
            "rollout-2026-09-27T00-55-36-other-session.jsonl",
            project.toAbsolutePath().normalize().toString(),
            now,
        )

        val tailer = CodexTailer(home)
        val context = RunContext(project, home, "missing-session-id", now)
        assertNull(tailer.locate(context), "must not adopt another rollout when requested id is not found")
        assertTrue(Files.exists(unrelated))
    }

    @Test
    fun `headless codex exec rollouts are ignored when locating a fresh session`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val project = tmp.resolve("project").also { Files.createDirectories(it) }
        val now = System.currentTimeMillis()

        rollout(
            home,
            "rollout-2026-09-27T00-55-36-exec-session.jsonl",
            project.toAbsolutePath().normalize().toString(),
            now,
            source = "exec",
            originator = "codex_exec",
        )

        val tailer = CodexTailer(home)
        assertNull(
            tailer.locate(RunContext(project, home, null, now)),
            "interactive tailer must not adopt a headless exec rollout",
        )
    }

    @Test
    fun `a code-mode script that failed is an error, though it reports no exit code`() {
        val finished = CodexTailer(Path.of("/nowhere")).parse(
            """{"type":"response_item","payload":{"type":"custom_tool_call_output","call_id":"c1",""" +
                """"output":[{"type":"input_text","text":"Script failed\nWall time 0.1 seconds\nOutput:\nbad argument"}]}}""",
        ).filterIsInstance<AgentEvent.ToolFinished>().single()

        assertTrue(finished.isError)
        assertEquals(null, finished.exitCode)
    }

    private fun commandsOf(script: String): List<String?> {
        val input = kotlinx.serialization.json.JsonPrimitive(script).toString()
        return CodexTailer(Path.of("/nowhere")).parse(
            """{"type":"response_item","payload":{"type":"custom_tool_call","call_id":"c1","name":"exec","input":$input}}""",
        ).filterIsInstance<AgentEvent.ToolStarted>().map {
            assertEquals("Bash", it.tool)
            it.args["command"]
        }
    }

    @Test
    fun `a command run through a helper the script stored earlier is still named`() {
        assertEquals(listOf("make test"), commandsOf("""await eval(load("sh"))("make test")"""))
        assertEquals(listOf("make \"all\""), commandsOf("""await eval(load('sh'))("make \"all\"", 720, 5000)"""))
        assertEquals(listOf("make a", "make b"), commandsOf("await eval(load('s'))(`make a`);await eval(load('s'))('make b')"))
        assertEquals(listOf("x".repeat(60_000)), commandsOf("await eval(load('s'))(`" + "x".repeat(60_000) + "`)"))
    }

    @Test
    fun `a script whose command cannot be picked out is shown itself`() {
        assertEquals(
            listOf("""text(await tools.exec_command({cmd:load("job")}))"""),
            commandsOf("// @exec: {}\n" + """text(await tools.exec_command({cmd:load("job")}))"""),
        )
        assertEquals(
            listOf("""await eval(load("w"))("notes.md", "some text")"""),
            commandsOf("""await eval(load("w"))("notes.md", "some text")"""),
        )
    }
}
