package iondrive.nop.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant

/**
 * Token usage read from agent transcripts and nop's own session logs, kept between calls so that
 * a refresh reads only the lines a file gained since the previous one. These files are appended
 * to for as long as an agent runs and add up to gigabytes a month; reading them whole every time
 * costs that much disk traffic, page cache and garbage for totals that have barely moved.
 *
 * Usage is summed per minute: a row holds the turns of one account and model that ended in the
 * same minute, so a window boundary is honoured to the minute. Not thread-safe; callers lock.
 */
internal class UsageLedger {
    enum class Kind { NopLog, Claude, Codex }

    private val entries = HashMap<Path, Entry>()

    /** Bytes read from files so far, for tests to see what a refresh had to read. */
    var bytesRead = 0L
        private set

    /** The usage in [file] as of now, reading only what it gained since the last call; null if it is gone. */
    fun refresh(file: Path, kind: Kind): Entry? {
        val attributes = runCatching { Files.readAttributes(file, BasicFileAttributes::class.java) }.getOrNull()
            ?: return null.also { entries.remove(file) }
        val entry = entries[file]?.takeIf { it.kind == kind } ?: Entry(kind).also { entries[file] = it }
        runCatching { read(file, attributes, entry) }
        return entry
    }

    /** Forgets every file under [root] that is not in [keep]. */
    fun retain(root: Path, keep: Set<Path>) {
        entries.keys.removeIf { it.startsWith(root) && it !in keep }
    }

    private fun read(file: Path, attributes: BasicFileAttributes, entry: Entry) {
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            val size = channel.size()
            val same = attributes.fileKey() == entry.fileKey && size >= entry.offset && tailUnchanged(channel, entry)
            if (!same) entry.reset(attributes.fileKey())
            if (size == entry.offset) return
            channel.position(entry.offset)
            val buffer = ByteBuffer.allocate(CHUNK)
            val bytes = buffer.array()
            var pending = ByteArray(0)
            var pendingSize = 0
            var consumed = entry.offset
            while (true) {
                buffer.clear()
                val n = channel.read(buffer)
                if (n < 0) break
                bytesRead += n
                var start = 0
                for (i in 0 until n) {
                    if (bytes[i] != NEWLINE) continue
                    val length = pendingSize + i - start
                    val line = if (pendingSize == 0) {
                        String(bytes, start, length, Charsets.UTF_8)
                    } else {
                        pending = append(pending, pendingSize, bytes, start, i - start)
                        pendingSize = 0
                        String(pending, 0, length, Charsets.UTF_8)
                    }
                    entry.take(line)
                    consumed += length + 1
                    start = i + 1
                }
                if (start < n) {
                    pending = append(pending, pendingSize, bytes, start, n - start)
                    pendingSize += n - start
                }
            }
            // A last line with no newline yet is either still being written or the file's end.
            // Only a whole JSON value counts; a half-written one is read again next time.
            if (pendingSize > 0) {
                val line = String(pending, 0, pendingSize, Charsets.UTF_8)
                if (runCatching { json.parseToJsonElement(line) }.isSuccess) {
                    entry.take(line)
                    consumed += pendingSize
                }
            }
            entry.offset = consumed
            entry.tail = readTail(channel, consumed)
        }
    }

    // The bytes just before the offset, read again on the next refresh: a file rewritten in place
    // keeps its inode and may even grow, and then has to be read from the start.
    private fun tailUnchanged(channel: FileChannel, entry: Entry): Boolean =
        entry.tail.isEmpty() || readTail(channel, entry.offset).contentEquals(entry.tail)

    private fun readTail(channel: FileChannel, end: Long): ByteArray {
        val length = minOf(TAIL.toLong(), end).toInt()
        val buffer = ByteBuffer.allocate(length)
        var at = end - length
        while (buffer.hasRemaining()) {
            val n = channel.read(buffer, at)
            if (n < 0) break
            at += n
        }
        return buffer.array().copyOf(buffer.position())
    }

    /** What one file has contributed so far, and where its parse stands. */
    class Entry internal constructor(val kind: Kind) {
        internal var fileKey: Any? = null
        internal var offset = 0L
        internal var tail = ByteArray(0)

        // nop log: the run in progress. Codex: the model of the turn in progress.
        private var account: String? = null
        private var provider: String? = null
        private var model: String? = null

        /** Codex: the thread its session_meta names. */
        var threadId: String? = null
            private set
        var projectPath: String? = null
            private set
        /** nop log: the latest title the session was given. */
        var title: String? = null
            private set
        var firstPrompt: String? = null
            private set
        /** nop log: the native sessions its runs drove, whose own transcripts must not count them again. */
        val nativeIds = mutableSetOf<String>()

        private val keys = ArrayList<Pair<String?, String>>()
        private var rows = 0
        private var keyOf = IntArray(8)
        private var tokensOf = LongArray(8)
        private var turnsOf = IntArray(8)
        private var lastAtOf = LongArray(8)

        /** Each row's account (null in a native transcript), model, tokens, turns and last turn time. */
        fun forEachRow(visit: (account: String?, model: String, tokens: Long, turns: Int, lastAt: Long) -> Unit) {
            for (i in 0 until rows) {
                val (account, model) = keys[keyOf[i]]
                visit(account, model, tokensOf[i], turnsOf[i], lastAtOf[i])
            }
        }

        internal fun reset(key: Any?) {
            fileKey = key
            offset = 0
            tail = ByteArray(0)
            account = null; provider = null; model = null
            threadId = null; projectPath = null; title = null; firstPrompt = null
            nativeIds.clear()
            keys.clear()
            rows = 0
        }

        internal fun take(line: String) {
            if (line.isBlank()) return
            runCatching {
                when (kind) {
                    Kind.NopLog -> takeNopLog(line)
                    Kind.Claude -> takeClaude(line)
                    Kind.Codex -> takeCodex(line)
                }
            }
        }

        private fun takeNopLog(line: String) {
            val type = when {
                "\"assistant_message\"" in line -> "assistant_message"
                "\"run_started\"" in line -> "run_started"
                "\"session_started\"" in line -> "session_started"
                "\"session_titled\"" in line -> "session_titled"
                "\"user_message\"" in line && firstPrompt == null -> "user_message"
                else -> return
            }
            val obj = json.parseToJsonElement(line).jsonObject
            if (obj.text("type") != type) return
            when (type) {
                "session_started" -> obj.text("projectPath")?.let { projectPath = it }
                "run_started" -> {
                    account = obj.text("account")
                    provider = obj.text("provider")
                    obj.text("nativeSessionId")?.let { nativeIds += it }
                }
                "session_titled" -> obj.text("title")?.let { title = it }
                "user_message" -> firstPrompt = firstLine(obj.text("text"))
                "assistant_message" -> {
                    val acc = account ?: return
                    val at = obj.text("at")?.toLongOrNull() ?: 0L
                    val usage = obj["usage"] as? JsonObject
                    val input = usage.long("inputTokens") + usage.long("outputTokens")
                    // Codex's input includes cache reads; Claude reports them separately.
                    val cache = if (provider == "openai") 0L else usage.long("cacheReadTokens") + usage.long("cacheCreationTokens")
                    add(acc, obj.text("model") ?: "unknown", input + cache, at)
                }
            }
        }

        private fun takeClaude(line: String) {
            val assistant = "\"type\":\"assistant\"" in line || "\"type\": \"assistant\"" in line
            val user = !assistant && firstPrompt == null && ("\"type\":\"user\"" in line || "\"type\": \"user\"" in line)
            if (!assistant && !user) return
            val obj = json.parseToJsonElement(line).jsonObject
            if (projectPath == null) projectPath = obj.text("cwd")
            val message = obj["message"] as? JsonObject
            if (assistant && obj.text("type") == "assistant") {
                val at = obj.text("timestamp")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
                val usage = message?.get("usage") as? JsonObject
                val tokens = usage.long("input_tokens") + usage.long("output_tokens") +
                    usage.long("cache_read_input_tokens") + usage.long("cache_creation_input_tokens")
                add(null, message?.text("model") ?: "claude", tokens, at)
            } else if (user && obj.text("type") == "user") {
                // A typed prompt is a string; one with attachments is a list holding a text block.
                val content = message?.get("content")
                val text = (content as? JsonPrimitive)?.contentOrNull
                    ?: (content as? JsonArray)?.firstNotNullOfOrNull { block ->
                        (block as? JsonObject)?.takeIf { it.text("type") == "text" }?.text("text")
                    }
                firstPrompt = firstLine(text)
            }
        }

        private fun takeCodex(line: String) {
            val type = when {
                "\"token_count\"" in line -> "token_count"
                "\"session_meta\"" in line -> "session_meta"
                "\"turn_context\"" in line -> "turn_context"
                else -> return
            }
            val obj = json.parseToJsonElement(line).jsonObject
            val payload = obj["payload"] as? JsonObject ?: return
            when (type) {
                "session_meta" -> if (obj.text("type") == "session_meta") {
                    threadId = payload.text("id")
                    projectPath = payload.text("cwd")
                }
                "turn_context" -> if (obj.text("type") == "turn_context") payload.text("model")?.let { model = it }
                "token_count" -> if (payload.text("type") == "token_count") {
                    val at = obj.text("timestamp")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L
                    val last = (payload["info"] as? JsonObject)?.get("last_token_usage") as? JsonObject
                    // Codex's input_tokens already includes cached_input_tokens.
                    add(null, model ?: "codex", last.long("input_tokens") + last.long("output_tokens"), at)
                }
            }
        }

        private fun add(account: String?, model: String, tokens: Long, at: Long) {
            val pair = account to model
            var key = keys.indexOf(pair)
            if (key < 0) {
                keys += pair
                key = keys.size - 1
            }
            val minute = Math.floorDiv(at, MINUTE)
            var i = rows - 1
            while (i >= 0 && Math.floorDiv(lastAtOf[i], MINUTE) == minute) {
                if (keyOf[i] == key) {
                    tokensOf[i] += tokens
                    turnsOf[i] += 1
                    if (at > lastAtOf[i]) lastAtOf[i] = at
                    return
                }
                i--
            }
            if (rows == keyOf.size) {
                val grown = rows * 2
                keyOf = keyOf.copyOf(grown)
                tokensOf = tokensOf.copyOf(grown)
                turnsOf = turnsOf.copyOf(grown)
                lastAtOf = lastAtOf.copyOf(grown)
            }
            keyOf[rows] = key
            tokensOf[rows] = tokens
            turnsOf[rows] = 1
            lastAtOf[rows] = at
            rows++
        }
    }

    private companion object {
        const val CHUNK = 1 shl 20
        const val TAIL = 64
        const val MINUTE = 60_000L
        const val NEWLINE = '\n'.code.toByte()
        val json = Json { ignoreUnknownKeys = true }

        fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

        fun JsonObject?.long(name: String): Long = this?.text(name)?.toLongOrNull() ?: 0L

        fun firstLine(text: String?): String? = text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(80)

        fun append(into: ByteArray, size: Int, from: ByteArray, start: Int, length: Int): ByteArray {
            val target = if (size + length <= into.size) into else into.copyOf(maxOf(size + length, into.size * 2))
            System.arraycopy(from, start, target, size, length)
            return target
        }
    }
}
