package iondrive.nop.agent.transcript

import iondrive.nop.agent.AgentEvent
import iondrive.nop.agent.Block
import iondrive.nop.agent.Pi
import iondrive.nop.agent.TokenUsage
import iondrive.nop.agent.arr
import iondrive.nop.agent.bool
import iondrive.nop.agent.long
import iondrive.nop.agent.obj
import iondrive.nop.agent.str
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/** Follows the exact file passed to Pi's --session, independently of other tabs in the project. */
internal class PiTailer : Tailer {
    override fun locate(run: RunContext): Path? {
        val id = run.nativeSessionId ?: return null
        return Pi.transcript(run.home, id).takeIf { Files.isRegularFile(it) }
    }

    override fun parse(line: String): List<AgentEvent> {
        val record = runCatching { Json.parseToJsonElement(line).obj() }.getOrNull() ?: return emptyList()
        val message = record["message"].obj()
        // Entry time is when Pi filed the message. An assistant's own timestamp can predate a long turn.
        val at = runCatching { Instant.parse(record["timestamp"].str()).toEpochMilli() }.getOrNull()
            ?: message?.get("timestamp").long() ?: return emptyList()
        if (record["type"].str() == "session_info") {
            return listOfNotNull(record["name"].str()?.let { AgentEvent.SessionTitled(it, at) })
        }
        if (message == null || record["type"].str() != "message") return emptyList()
        val content = message["content"]
        fun text() = content.str() ?: content.arr().orEmpty().mapNotNull {
            it.obj()?.takeIf { block -> block["type"].str() == "text" }?.get("text").str()
        }.joinToString("\n")
        return when (message["role"].str()) {
            "user" -> listOf(AgentEvent.UserMessage(text(), at))
            "assistant" -> assistant(message, at)
            "toolResult" -> {
                val id = message["toolCallId"].str() ?: return emptyList()
                listOf(AgentEvent.ToolFinished(id, Normalize.summarise(text()), message["isError"].bool(),
                    durationMs = message["durationMs"].long(), at = at))
            }
            else -> emptyList()
        }
    }

    private fun assistant(message: JsonObject, at: Long): List<AgentEvent> {
        val blocks = message["content"].arr().orEmpty().mapNotNull { element ->
            val block = element.obj() ?: return@mapNotNull null
            when (block["type"].str()) {
                "text" -> block["text"].str()?.let(Block::Text)
                "thinking" -> block["thinking"].str()?.let(Block::Thinking)
                "toolCall" -> {
                    val id = block["id"].str() ?: return@mapNotNull null
                    val name = block["name"].str() ?: return@mapNotNull null
                    val tool = when (name) {
                        "bash", "edit", "read", "write", "grep" -> name.replaceFirstChar(Char::uppercase)
                        else -> name
                    }
                    Block.ToolCall(id, tool, Normalize.args(block["arguments"].obj()))
                }
                else -> null
            }
        }
        val stop = when (val reason = message["stopReason"].str()) {
            "stop" -> "end_turn"
            "toolUse" -> "tool_use"
            "aborted", "error", "length" -> "aborted:$reason"
            else -> reason
        }
        val usage = message["usage"].obj()?.let {
            TokenUsage(it["input"].long(), it["output"].long(), it["cacheRead"].long(), it["cacheWrite"].long())
        }
        return buildList {
            add(AgentEvent.AssistantMessage(blocks, usage, stop, message["model"].str(), at))
            for (call in blocks.filterIsInstance<Block.ToolCall>()) {
                add(AgentEvent.ToolStarted(call.callId, call.tool, call.args, at))
            }
        }
    }
}
