package iondrive.nop.agent.transcript

import iondrive.nop.agent.AgentEvent
import iondrive.nop.agent.Block
import iondrive.nop.agent.TokenUsage
import iondrive.nop.agent.Usage
import iondrive.nop.agent.arr
import iondrive.nop.agent.bool
import iondrive.nop.agent.int
import iondrive.nop.agent.long
import iondrive.nop.agent.obj
import iondrive.nop.agent.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Reads Codex's own session rollout.
 *
 * Unlike Claude there is no id to hand the CLI up front, so the file has to be found rather than
 * named: the newest `rollout-*.jsonl` under `<home>/.codex/sessions/YYYY/MM/DD/` whose `session_meta`
 * says it was opened on this project, written since the run started. Matching on the working
 * directory as well as the time is what keeps two sessions started seconds apart in two projects
 * from reading each other's transcripts.
 *
 * Codex's own token accounting arrives in `token_count` events rather than on the message, so the
 * usage of a turn is carried forward onto the next assistant message. The same events carry
 * `rate_limits`, which is the only place a Codex usage figure exists anywhere — see
 * [Usage][iondrive.nop.agent.Usage].
 */
class CodexTailer(
    private val home: Path,
    private val onMessage: (DisplayMessage) -> Unit = {},
) : Tailer {
    data class DisplayMessage(val text: String, val final: Boolean)

    private val json = Json { ignoreUnknownKeys = true }
    private var phasedTurn = false

    /** Exec calls in flight, so an output can be paired with what started it. */
    private val callStartedAt = ConcurrentHashMap<String, Long>()

    /** The most recent `token_count`, attached to the next assistant message that arrives. */
    @Volatile
    private var pendingUsage: TokenUsage? = null

    @Volatile
    private var model: String? = null

    @Volatile
    private var sessionId: String? = null

    private var checkedIdentityAt = 0L
    private var backendIdentity: String? = null

    private fun identity(run: RunContext): String? {
        val resolve = run.resolveNativeSessionId ?: return run.knownNativeSessionId?.invoke() ?: run.nativeSessionId
        val now = System.nanoTime()
        if (checkedIdentityAt == 0L || now - checkedIdentityAt >= 1_000_000_000L) {
            checkedIdentityAt = now
            backendIdentity = runCatching { resolve() }.getOrNull()
        }
        return backendIdentity
    }

    override fun nativeSessionId(): String? = sessionId

    override fun locate(run: RunContext): Path? {
        val knownId = identity(run)
        if (run.resolveNativeSessionId != null && knownId == null) return null
        val root = home.resolve(".codex").resolve("sessions")
        if (!Files.isDirectory(root)) return null
        val wanted = run.projectDir.toAbsolutePath().normalize().toString()

        if (knownId != null) {
            val targetId = knownId
            val candidates = runCatching {
                Files.walk(root).use { stream ->
                    stream.filter {
                        Files.isRegularFile(it) &&
                            it.fileName.toString().startsWith("rollout-") &&
                            it.fileName.toString().endsWith(".jsonl") &&
                            (it.fileName.toString().endsWith("-$targetId.jsonl") ||
                                it.fileName.toString() == "$targetId.jsonl" ||
                                it.fileName.toString() == "rollout-$targetId.jsonl")
                    }.toList()
                }
            }.getOrDefault(emptyList())

            val found = candidates.firstOrNull() ?: runCatching {
                Files.walk(root).use { stream ->
                    stream.filter {
                        Files.isRegularFile(it) &&
                            it.fileName.toString().startsWith("rollout-") &&
                            it.fileName.toString().endsWith(".jsonl")
                    }.filter { sessionMeta(it)?.get("id").str() == targetId }
                        .findFirst().orElse(null)
                }
            }.getOrNull()

            if (found != null) {
                sessionId = targetId
                return found
            }
            return null
        }

        val candidates = runCatching {
            Files.walk(root).use { stream ->
                stream.filter {
                    Files.isRegularFile(it) &&
                        it.fileName.toString().startsWith("rollout-") &&
                        it.fileName.toString().endsWith(".jsonl") &&
                        modified(it) >= run.startedAt - CLOCK_SLACK_MS
                }.toList()
            }
        }.getOrDefault(emptyList()).sortedByDescending { modified(it) }

        for (file in candidates) {
            val meta = sessionMeta(file) ?: continue
            if (meta["cwd"].str() != wanted) continue
            if (meta["source"].str() == "exec" || meta["originator"].str() == "codex_exec") continue
            val id = meta["id"].str()
            // A rollout another run is already following is not this run's, however new it is: two
            // Codex tabs on one project both match "newest rollout opened here", and the one that
            // lost would log the other's turns and take its name. See [RunContext.foreign].
            if (id != null && run.foreign(id)) continue
            sessionId = id
            return file
        }
        return null
    }

    override fun switched(run: RunContext, current: Path): Path? {
        if (run.resolveNativeSessionId == null) return null
        val id = identity(run) ?: return null
        if (id == sessionId) return null
        return locate(run)?.takeIf { it != current }
    }

    override fun parse(line: String): List<AgentEvent> {
        val record = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return emptyList()
        val at = record["timestamp"].str()?.let(::epochMillis)
            ?: System.currentTimeMillis()
        val payload = record["payload"].obj() ?: return emptyList()
        val type = record["type"].str()
        recordReply(type, payload)?.let { reply ->
            when (reply.boundary) {
                TurnBoundary.Complete -> {
                    if (!phasedTurn) reply.message?.let(onMessage)
                    phasedTurn = false
                }
                TurnBoundary.Start, TurnBoundary.Abort -> phasedTurn = false
                null -> {
                    phasedTurn = true
                    reply.message?.let(onMessage)
                }
            }
        }

        return when (type) {
            "session_meta" -> {
                sessionId = payload["id"].str() ?: sessionId
                emptyList()
            }
            "turn_context" -> {
                model = payload["model"].str() ?: model
                payload["model"].str()?.let {
                    listOf(AgentEvent.ModelObserved(it, payload["effort"].str(), at))
                } ?: emptyList()
            }
            "response_item" -> responseItem(payload, at)
            "event_msg" -> if (payload["type"].str() == "thread_settings_applied") {
                val settings = payload["thread_settings"].obj()
                settings?.get("model").str()?.let {
                    model = it
                    listOf(AgentEvent.ModelObserved(it, settings?.get("reasoning_effort").str(), at))
                } ?: emptyList()
            } else eventMsg(payload, at)
            else -> emptyList()
        }
    }

    /** Resume and in-place restart skip the logged part of a rollout. Recover recent message phases. */
    internal fun restoreMessagePhases(path: Path, offset: Long): List<DisplayMessage> {
        phasedTurn = false
        if (offset <= 0) return emptyList()
        return runCatching {
            RandomAccessFile(path.toFile(), "r").use {
                val end = offset.coerceAtMost(it.length())
                restoredMessages(recordsBefore(it, end), end <= RESTORE_BYTES)
            }
        }.getOrDefault(emptyList())
    }

    private fun restoredMessages(replies: Sequence<ReplyRecord>, reachedStart: Boolean): List<DisplayMessage> {
        // Looking backward, a completion is only a candidate until its turn's earlier records
        // show whether Codex gave the messages their own phases.
        val messages = mutableListOf<DisplayMessage>()
        var atTail = true
        var phased = false
        var completion: DisplayMessage? = null
        for (reply in replies) {
            if (reply.boundary == null) {
                if (atTail) phasedTurn = true
                phased = true
                reply.message?.let(messages::add)
            } else {
                if (!phased) completion?.let(messages::add)
                atTail = false
                phased = false
                completion = reply.message
            }
        }
        if (reachedStart && !phased) completion?.let(messages::add)
        return messages.asReversed()
    }

    /** Only the records that can describe a reply or bound its turn, from newest to oldest. */
    private fun recordsBefore(file: RandomAccessFile, offset: Long): Sequence<ReplyRecord> = sequence {
        val chunk = ByteArray(64 * 1024)
        val floor = (offset - RESTORE_BYTES).coerceAtLeast(0)
        var end = offset
        // The first newline from the end tells us where the last complete record ends.
        var lineEnd: Long? = null
        while (end > floor) {
            val start = (end - chunk.size).coerceAtLeast(floor)
            val count = (end - start).toInt()
            file.seek(start)
            file.readFully(chunk, 0, count)
            for (i in count - 1 downTo 0) {
                val newline = chunk[i] == '\n'.code.toByte()
                if (!newline && start + i != 0L) continue
                val lineStart = start + i + if (newline) 1 else 0
                val stop = lineEnd
                lineEnd = start + i
                if (stop == null || stop <= lineStart) continue
                val length = (stop - lineStart).toInt()
                val line = if (stop <= end) {
                    chunk.decodeToString((lineStart - start).toInt(), (stop - start).toInt())
                } else {
                    file.seek(lineStart)
                    ByteArray(length).also { file.readFully(it) }.decodeToString()
                }
                if (REPLY_RECORD_HINTS.none { it in line }) continue
                val record = runCatching { json.parseToJsonElement(line).obj() }.getOrNull() ?: continue
                val payload = record["payload"].obj() ?: continue
                recordReply(record["type"].str(), payload)?.let { yield(it) }
            }
            end = start
        }
    }

    private enum class TurnBoundary { Start, Complete, Abort }

    /** A phased message, or a boundary that can carry an old-style reply. */
    private data class ReplyRecord(val message: DisplayMessage? = null, val boundary: TurnBoundary? = null)

    private fun recordReply(type: String?, payload: JsonObject): ReplyRecord? {
        val kind = payload["type"].str()
        val phase = payload["phase"].str()
        if (type == "response_item" && kind == "message" && payload["role"].str() == "assistant" && phase != null) {
            return phasedMessage(messageText(payload), phase)
        }
        if (type != "event_msg") return null
        return when (kind) {
            "agent_message" -> phase?.let { phasedMessage(payload["message"].str(), it) }
            "task_started", "turn_started" -> ReplyRecord(boundary = TurnBoundary.Start)
            "turn_aborted" -> ReplyRecord(boundary = TurnBoundary.Abort)
            "task_complete" -> {
                // With phases, Codex can still put commentary here when it ended without an answer.
                val text = if (taskError(payload) == null) payload["last_agent_message"].str() else null
                ReplyRecord(text?.takeIf(String::isNotBlank)?.let { DisplayMessage(it, true) }, TurnBoundary.Complete)
            }
            else -> null
        }
    }

    private fun phasedMessage(text: String?, phase: String): ReplyRecord =
        ReplyRecord(text?.takeIf(String::isNotBlank)?.let { DisplayMessage(it, phase == "final_answer") })

    private fun taskError(payload: JsonObject): String? =
        payload["error"].obj()?.get("message").str() ?: payload["error"].str()

    private fun responseItem(payload: JsonObject, at: Long): List<AgentEvent> =
        when (payload["type"].str()) {
            "message" -> when (payload["role"].str()) {
                "user" -> messageText(payload).takeIf { it.isNotBlank() }
                    ?.let { listOf(AgentEvent.UserMessage(it, at)) } ?: emptyList()

                "assistant" -> messageText(payload).takeIf { it.isNotBlank() }
                    ?.let {
                        val usage = pendingUsage
                        pendingUsage = null
                        listOf(
                            AgentEvent.AssistantMessage(
                                blocks = listOf(Block.Text(it)),
                                usage = usage,
                                model = model,
                                at = at,
                            ),
                        )
                    } ?: emptyList()

                else -> emptyList()
            }

            "function_call", "custom_tool_call", "local_shell_call" -> {
                val callId = payload["call_id"].str()
                    ?: payload["id"].str()
                val rawName = payload["name"].str()
                if (callId == null || rawName == null) {
                    emptyList()
                } else {
                    callStartedAt[callId] = at
                    val inputStr = payload["input"].str()
                    if (rawName == "exec" && inputStr != null) {
                        val parsed = parseExecTools(callId, inputStr, at)
                        if (parsed.isNotEmpty()) {
                            parsed
                        } else {
                            val args = Normalize.args(arguments(payload))
                            if (args.isNotEmpty()) listOf(AgentEvent.ToolStarted(callId, "Bash", args, at))
                            else scriptCommands(callId, inputStr, at)
                        }
                    } else {
                        val tool = Normalize.tool("openai", rawName)
                        val args = Normalize.args(arguments(payload))
                        listOf(AgentEvent.ToolStarted(callId, tool, args, at))
                    }
                }
            }

            "function_call_output", "custom_tool_call_output" -> {
                val callId = payload["call_id"].str()
                if (callId == null) {
                    emptyList()
                } else {
                    val output = outputText(payload)
                    listOf(
                        AgentEvent.ToolFinished(
                            callId = callId,
                            summary = Normalize.summarise(output),
                            isError = exitCodeOf(output)?.let { it != 0 } ?: output.startsWith(SCRIPT_FAILED),
                            exitCode = exitCodeOf(output),
                            durationMs = callStartedAt.remove(callId)?.let { at - it },
                            at = at,
                        ),
                    )
                }
            }

            "reasoning" -> summaryText(payload).takeIf { it.isNotBlank() }
                ?.let { listOf(AgentEvent.AssistantMessage(listOf(Block.Thinking(it)), model = model, at = at)) }
                ?: emptyList()

            else -> emptyList()
        }

    private fun eventMsg(payload: JsonObject, at: Long): List<AgentEvent> =
        when (payload["type"].str()) {
            "user_message" -> payload["message"].str()
                ?.takeIf { it.isNotBlank() }
                ?.let { listOf(AgentEvent.UserMessage(it, at)) } ?: emptyList()

            "agent_message" -> payload["message"].str()
                ?.takeIf { it.isNotBlank() }
                ?.let {
                    val usage = pendingUsage
                    pendingUsage = null
                    listOf(
                        AgentEvent.AssistantMessage(
                            blocks = listOf(Block.Text(it)),
                            usage = usage,
                            model = model,
                            at = at,
                        ),
                    )
                } ?: emptyList()

            "agent_reasoning" -> payload["text"].str()
                ?.takeIf { it.isNotBlank() }
                ?.let { listOf(AgentEvent.AssistantMessage(listOf(Block.Thinking(it)), model = model, at = at)) }
                ?: emptyList()

            // The real exit code and wall time, where the CLI records them separately rather than
            // folding them into the output text.
            "exec_command_end" -> {
                val callId = payload["call_id"].str()
                if (callId == null) {
                    emptyList()
                } else {
                    val exit = payload["exit_code"].int()
                    listOf(
                        AgentEvent.ToolFinished(
                            callId = callId,
                            summary = Normalize.summarise(
                                payload["stdout"].str()
                                    ?: payload["aggregated_output"].str() ?: "",
                            ),
                            isError = exit != null && exit != 0,
                            exitCode = exit,
                            durationMs = payload["duration"]?.let(::durationMillis)
                                ?: callStartedAt.remove(callId)?.let { at - it },
                            at = at,
                        ),
                    )
                }
            }

            "token_count" -> {
                pendingUsage = tokenUsage(payload)
                payload["rate_limits"].obj()?.let { Usage.recordCodexLimits(home, it) }
                emptyList()
            }

            // A turn the user interrupted. Worth recording as a stop reason: a handoff built from a
            // session that was cut off should not read as though the work finished.
            "turn_aborted" -> listOf(
                AgentEvent.AssistantMessage(
                    blocks = emptyList(),
                    stopReason = "aborted:" + (payload["reason"].str() ?: "unknown"),
                    model = model,
                    at = at,
                ),
            )

            "task_complete" -> {
                val errorMsg = taskError(payload)
                if (errorMsg != null) {
                    listOf(
                        AgentEvent.AssistantMessage(
                            blocks = emptyList(),
                            stopReason = "aborted:$errorMsg",
                            model = model,
                            at = at,
                        ),
                    )
                } else {
                    listOf(AgentEvent.AssistantMessage(emptyList(), stopReason = "end_turn", model = model, at = at))
                }
            }

            else -> emptyList()
        }

    private fun tokenUsage(payload: JsonObject): TokenUsage? {
        val last = payload["info"].obj()?.get("last_token_usage").obj() ?: return null
        fun field(name: String) = last[name].long()
        return TokenUsage(
            inputTokens = field("input_tokens"),
            outputTokens = field("output_tokens"),
            cacheReadTokens = field("cached_input_tokens"),
            thinkingTokens = field("reasoning_output_tokens"),
        )
    }

    /**
     * The exit code an exec output reports in its own text.
     *
     * Codex writes shell results as a short preamble followed by the output, and the code is only
     * ever in that preamble — so the search is bounded rather than run over a megabyte of build log
     * that might happen to contain the phrase.
     */
    private fun exitCodeOf(output: String): Int? =
        EXIT_CODE.find(output.take(EXIT_CODE_SEARCH_CHARS))?.groupValues?.get(1)?.toIntOrNull()

    private fun arguments(payload: JsonObject): JsonObject? {
        payload["arguments"].obj()?.let { return it }
        // Usually a JSON string rather than an object, since it is what the model emitted.
        val raw = payload["arguments"].str()
            ?: payload["input"].str()
            ?: return payload["input"].obj()
        return runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
    }

    private fun parseExecTools(callId: String, code: String, at: Long): List<AgentEvent.ToolStarted> {
        val events = mutableListOf<AgentEvent.ToolStarted>()

        if (code.contains("tools.apply_patch")) {
            val unescaped = code.replace("\\\\n", "\n").replace("\\n", "\n")
            for (line in unescaped.lineSequence()) {
                val trimmed = line.trim()
                val addMatch = ADD_FILE_REGEX.matchEntire(trimmed)
                if (addMatch != null) {
                    val path = addMatch.groupValues[1].trim().removeSurrounding("\"").removeSurrounding("'")
                    events += AgentEvent.ToolStarted(callId, "Write", mapOf("file_path" to path), at)
                }
                val updateMatch = UPDATE_FILE_REGEX.matchEntire(trimmed)
                if (updateMatch != null) {
                    val path = updateMatch.groupValues[1].trim().removeSurrounding("\"").removeSurrounding("'")
                    events += AgentEvent.ToolStarted(callId, "Edit", mapOf("file_path" to path), at)
                }
                val deleteMatch = DELETE_FILE_REGEX.matchEntire(trimmed)
                if (deleteMatch != null) {
                    val path = deleteMatch.groupValues[1].trim().removeSurrounding("\"").removeSurrounding("'")
                    events += AgentEvent.ToolStarted(callId, "Edit", mapOf("file_path" to path), at)
                }
            }
            if (events.none { it.tool == "Write" || it.tool == "Edit" }) {
                events += AgentEvent.ToolStarted(callId, "Edit", emptyMap(), at)
            }
        }

        if (code.contains("tools.exec_command")) {
            for (m in EXEC_CMD_REGEX.findAll(code)) {
                val cmd = unescapeJsString(m.groupValues[1])
                if (cmd.isNotBlank()) {
                    events += AgentEvent.ToolStarted(callId, "Bash", mapOf("command" to cmd), at)
                }
            }
            for (m in EXEC_CMD_SQ_REGEX.findAll(code)) {
                val cmd = unescapeJsString(m.groupValues[1])
                if (cmd.isNotBlank()) {
                    events += AgentEvent.ToolStarted(callId, "Bash", mapOf("command" to cmd), at)
                }
            }
            for (m in EXEC_CMD_BT_REGEX.findAll(code)) {
                val cmd = unescapeJsString(m.groupValues[1])
                if (cmd.isNotBlank()) {
                    events += AgentEvent.ToolStarted(callId, "Bash", mapOf("command" to cmd), at)
                }
            }
            if (events.none { it.tool == "Bash" }) events += scriptCommands(callId, code, at)
        }

        if (code.contains("tools.write_stdin")) {
            events += AgentEvent.ToolStarted(callId, "Bash", mapOf("command" to "write_stdin"), at)
        }

        if (code.contains("tools.web__run")) {
            for (m in WEB_QUERY_REGEX.findAll(code)) {
                val q = unescapeJsString(m.groupValues[1])
                if (q.isNotBlank()) {
                    events += AgentEvent.ToolStarted(callId, "WebSearch", mapOf("query" to q), at)
                }
            }
            for (m in WEB_URL_REGEX.findAll(code)) {
                val url = unescapeJsString(m.groupValues[1])
                if (url.isNotBlank()) {
                    events += AgentEvent.ToolStarted(callId, "WebFetch", mapOf("url" to url), at)
                }
            }
            if (events.none { it.tool == "WebSearch" || it.tool == "WebFetch" }) {
                events += AgentEvent.ToolStarted(callId, "WebSearch", emptyMap(), at)
            }
        }

        if (code.contains("tools.view_image")) {
            for (m in VIEW_IMAGE_REGEX.findAll(code)) {
                val path = unescapeJsString(m.groupValues[1])
                if (path.isNotBlank()) {
                    events += AgentEvent.ToolStarted(callId, "Read", mapOf("file_path" to path), at)
                }
            }
            if (events.none { it.tool == "Read" }) {
                events += AgentEvent.ToolStarted(callId, "Read", emptyMap(), at)
            }
        }

        return events
    }

    /**
     * The commands of a script that names none beside `exec_command`. Codex saves itself a helper
     * (`store("sh", …)`) and from then on writes only `await eval(load("sh"))("make test")`, so the
     * literal handed to the helper is the command. A literal followed by more than numbers belongs
     * to some other kind of helper; for that, and anything else, the script itself says what ran.
     */
    private fun scriptCommands(callId: String, code: String, at: Long): List<AgentEvent.ToolStarted> {
        val commands = HELPER_CALL_REGEX.findAll(code).map { m ->
            unescapeJsString(m.groupValues.drop(1).first { it.isNotEmpty() })
        }.filter { it.isNotBlank() }.toList()
        return commands.ifEmpty { listOf(code.replaceFirst(SCRIPT_HEADER, "").trim().take(SCRIPT_LIMIT)) }
            .map { AgentEvent.ToolStarted(callId, "Bash", mapOf("command" to it), at) }
    }

    private fun unescapeJsString(raw: String): String {
        if (!raw.contains('\\')) return raw
        val sanitized = raw.replace("\r", "\\r").replace("\n", "\\n")
        return runCatching {
            json.parseToJsonElement("\"$sanitized\"").str() ?: raw
        }.getOrElse {
            raw.replace("\\\"", "\"")
                .replace("\\'", "'")
                .replace("\\`", "`")
                .replace("\\n", "\n")
                .replace("\\t", "\t")
                .replace("\\\\", "\\")
        }
    }

    private fun messageText(payload: JsonObject): String =
        payload["content"].str()
            ?: (payload["content"].arr())?.mapNotNull {
                it.obj()?.get("text").str() ?: it.str()
            }?.joinToString("\n").orEmpty()

    private fun summaryText(payload: JsonObject): String =
        payload["summary"].str()
            ?: (payload["summary"].arr())?.mapNotNull {
                it.obj()?.get("text").str() ?: it.str()
            }?.joinToString("\n").orEmpty()

    private fun outputText(payload: JsonObject): String {
        payload["output"].str()?.let { return it }
        payload["output"].arr()?.let { arr ->
            return arr.mapNotNull { it.obj()?.get("text").str() ?: it.str() }.joinToString("\n")
        }
        payload["output"].obj()?.let { obj ->
            obj["content"].str()?.let { return it }
            obj["content"].arr()?.let { arr ->
                return arr.mapNotNull { it.obj()?.get("text").str() ?: it.str() }.joinToString("\n")
            }
        }
        return ""
    }

    private fun durationMillis(element: kotlinx.serialization.json.JsonElement): Long? {
        val obj = element.obj() ?: return null
        val secs = obj["secs"].long() ?: return null
        val nanos = obj["nanos"].long() ?: 0
        return secs * 1000 + nanos / 1_000_000
    }

    private fun sessionMeta(file: Path): JsonObject? = runCatching {
        Files.newBufferedReader(file).use { reader ->
            val first = reader.readLine() ?: return null
            val record = json.parseToJsonElement(first).jsonObject
            if (record["type"].str() != "session_meta") return null
            record["payload"].obj()
        }
    }.getOrNull()

    private fun modified(path: Path): Long =
        runCatching { Files.getLastModifiedTime(path).toMillis() }.getOrDefault(0L)

    private fun epochMillis(value: String): Long? =
        runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()

    private companion object {
        const val RESTORE_BYTES = 16L * 1024 * 1024
        val REPLY_RECORD_HINTS = listOf("\"phase\"", "\"task_started\"", "\"turn_started\"", "\"task_complete\"", "\"turn_aborted\"")

        /**
         * Codex stamps a rollout's name from its own clock and files it under a dated directory, so
         * the file can read as a second or two older than the spawn that made it.
         */
        const val CLOCK_SLACK_MS = 5_000L

        val EXIT_CODE = Regex("""(?:Process exited with code |"exit_code"\s*:\s*)(-?\d+)""")
        const val EXIT_CODE_SEARCH_CHARS = 1000

        /** How a code-mode script that threw opens its result, which carries no exit code. */
        const val SCRIPT_FAILED = "Script failed"

        val ADD_FILE_REGEX = Regex("""\*\*\*\s*Add File:\s*(.+)""")
        val UPDATE_FILE_REGEX = Regex("""\*\*\*\s*Update File:\s*(.+)""")
        val DELETE_FILE_REGEX = Regex("""\*\*\*\s*Delete File:\s*(.+)""")
        // The quoted-string loops are possessive (`*+`). Java runs a greedy `(?:a|b)*` by recursing
        // once per character, so a code-mode script with a long string overflows the stack; the
        // possessive form runs as a plain loop. The alternatives start with different characters,
        // so giving characters back could never produce a match, and the results are the same.
        val EXEC_CMD_REGEX = Regex("""["']?cmd["']?\s*:\s*"((?:[^"\\]|\\.)*+)"""")
        val EXEC_CMD_SQ_REGEX = Regex("""["']?cmd["']?\s*:\s*'((?:[^'\\]|\\.)*+)'""")
        val EXEC_CMD_BT_REGEX = Regex("""["']?cmd["']?\s*:\s*`((?:[^`\\]|\\.)*+)`""")
        val HELPER_CALL_REGEX = Regex(
            """eval\(\s*load\([^()]*\)\s*\)\(\s*(?:"((?:[^"\\]|\\.)++)"|'((?:[^'\\]|\\.)++)'|`((?:[^`\\]|\\.)++)`)\s*(?:,\s*\d+\s*)*+\)""",
        )

        /** The `// @exec: {…}` settings line a script can open with. */
        val SCRIPT_HEADER = Regex("""^\s*//[^\n]*\n""")
        const val SCRIPT_LIMIT = 500
        val WEB_QUERY_REGEX = Regex("""["']?q["']?\s*:\s*["'`]((?:[^"'`\\]|\\.)*+)["'`]""")
        val WEB_URL_REGEX = Regex("""["']?(?:url|ref_id)["']?\s*:\s*["'`]((?:[^"'`\\]|\\.)*+)["'`]""")
        val VIEW_IMAGE_REGEX = Regex("""["']?(?:path|file_path)["']?\s*:\s*["'`]((?:[^"'`\\]|\\.)*+)["'`]""")
    }
}
