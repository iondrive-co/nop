package iondrive.nop.agent

import iondrive.nop.Log
import iondrive.nop.agent.transcript.ClaudeTailer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedWriter
import java.io.FilterInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap

/** One piece of an assistant turn, in the vocabulary every provider is mapped into. */
@Serializable
sealed interface Block {
    @Serializable @SerialName("text")
    data class Text(val text: String) : Block

    @Serializable @SerialName("thinking")
    data class Thinking(val text: String) : Block

    @Serializable @SerialName("tool_call")
    data class ToolCall(val callId: String, val tool: String, val args: Map<String, String>) : Block
}

/** What one assistant turn cost. Every field is optional: providers report different subsets. */
@Serializable
data class TokenUsage(
    val inputTokens: Long? = null,
    val outputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val cacheCreationTokens: Long? = null,
    val thinkingTokens: Long? = null,
)

/**
 * What happened in a session, in a vocabulary neither vendor uses.
 *
 * The point of a neutral log is the handoff: the summary Codex is given has to be built out of what
 * Claude did, and the only way that is possible without a special case per pair of providers is for
 * both to be read into one shape first.
 *
 * It is a fresh format rather than an inherited one, designed around what the tailers can actually
 * produce: a `ToolFinished` carries an exit code because the CLIs that report tool calls at all
 * report one, and an
 * `AssistantMessage` carries `stopReason` because that is how you tell a turn that finished from a
 * turn that was cut off.
 */
@Serializable
sealed interface AgentEvent {
    /** Epoch millis. Ordering inside a file is the log's own, but times let two runs be compared. */
    val at: Long

    @Serializable @SerialName("session_started")
    data class SessionStarted(val projectPath: String, override val at: Long) : AgentEvent

    /**
     * A vendor CLI starting. Together with [RunEnded] this is the session's manifest: reopening a
     * session natively reads the last run's [nativeSessionId] and account straight off it.
     *
     * [transcriptOffset] is where the tailer had already read to, so a run picked up mid-flight
     * never replays what is already in the log.
     */
    @Serializable @SerialName("run_started")
    data class RunStarted(
        val provider: String,
        val account: String,
        /**
         * The credential directory this run's CLI was pointed at.
         *
         * Recorded beside the account's *name* because the two are not interchangeable. A session
         * resumed out of a store rather than an account runs under a label no configured account
         * answers to — "outside nop" is the one nop coins itself — so a row rebuilt from the name
         * alone resolves to nothing, and the click asking for it is silently dropped. The directory
         * is what a resume actually needs; see [PastSession.home].
         *
         * Null in a log written before this was recorded.
         */
        val home: String? = null,
        val model: String? = null,
        val reasoning: String? = null,
        val nativeSessionId: String? = null,
        val transcriptPath: String? = null,
        val transcriptOffset: Long = 0,
        val argv: List<String> = emptyList(),
        val seededFromHandoff: Boolean = false,
        override val at: Long,
    ) : AgentEvent

    @Serializable @SerialName("user_message")
    data class UserMessage(val text: String, override val at: Long) : AgentEvent

    @Serializable @SerialName("conversation_branched")
    data class ConversationBranched(
        val sourceSession: String,
        val sourceConversation: String,
        val boundary: String?,
        override val at: Long,
    ) : AgentEvent

    @Serializable @SerialName("model_observed")
    data class ModelObserved(val model: String, val reasoning: String? = null, override val at: Long) : AgentEvent

    @Serializable @SerialName("model_authorized")
    data class ModelAuthorized(val model: String, val reasoning: String? = null, override val at: Long) : AgentEvent

    @Serializable @SerialName("assistant_message")
    data class AssistantMessage(
        val blocks: List<Block>,
        val usage: TokenUsage? = null,
        val stopReason: String? = null,
        val model: String? = null,
        override val at: Long,
    ) : AgentEvent

    @Serializable @SerialName("tool_started")
    data class ToolStarted(
        val callId: String,
        val tool: String,
        val args: Map<String, String> = emptyMap(),
        override val at: Long,
    ) : AgentEvent

    @Serializable @SerialName("tool_finished")
    data class ToolFinished(
        val callId: String,
        val summary: String = "",
        val isError: Boolean = false,
        val exitCode: Int? = null,
        val durationMs: Long? = null,
        override val at: Long,
    ) : AgentEvent

    /**
     * ANSI-stripped terminal output, written **only while a run has produced no transcript event
     * yet**.
     *
     * This is the degraded path, and the switch is one-way: the first event a tailer produces stops
     * it for good. A provider whose transcript format turns out to be unreadable still runs, still
     * gets quota detection, and still hands off — from a poorer summary built out of screen text.
     * A provider whose tailer works never bloats its log with redraws of its own output.
     */
    @Serializable @SerialName("screen_tail")
    data class ScreenTail(val text: String, override val at: Long) : AgentEvent

    @Serializable @SerialName("run_ended")
    data class RunEnded(val exitCode: Int?, val reason: EndReason, override val at: Long) : AgentEvent

    @Serializable @SerialName("provider_switched")
    data class ProviderSwitched(
        val from: String,
        val to: String,
        val reason: EndReason,
        val handoffPath: String? = null,
        override val at: Long,
    ) : AgentEvent

    /** A session label from the CLI, the request fallback, or an explicit user rename. */
    @Serializable @SerialName("session_titled")
    data class SessionTitled(val title: String, override val at: Long, val byUser: Boolean = false) : AgentEvent
}

/** One earlier session, as the picker lists it. */
data class PastSession(
    val sessionId: String,
    val projectPath: String,
    val startedAt: Long,
    val title: String,
    /** Whether [title] is a name the user typed, which the CLI may not replace on a reopen. */
    val titleByUser: Boolean = false,
    val lastProvider: String?,
    val lastAccount: String?,
    val lastNativeSessionId: String?,
    /**
     * The credential directory the session's transcript lives in, for a row that came from a
     * vendor's own store rather than from one of nop's event logs — see [NativeSessions].
     *
     * Null means "look the account up by name", which is every session nop ran itself. It is set
     * for the sessions nop did *not* run, because those name a store rather than an account: work
     * done in a plain `claude` at a shell lands in the default config directory, which is usually
     * not one of the accounts the user has configured, and resuming it means launching the CLI
     * against that directory rather than picking a configured account to spend.
     */
    val home: String? = null,
    /**
     * When the session last did anything, as far as its files say: what the picker sorts by and
     * shows. Not [startedAt] — a conversation opened at breakfast and worked in all day is the one
     * the user was just in, and dating it by its first message would sink it below everything begun
     * since.
     */
    val lastActiveAt: Long = startedAt,
) {
    /**
     * The account reopening this session would run, or null when nop has no way back into it.
     *
     * One rule, in one place, because two of them disagreeing is what a dead row looks like: the
     * picker decides from this whether the row is clickable at all, and the click itself resolves
     * the same way. Were they to differ — the row asking only whether the session names an account,
     * the click whether that name is one of [configured] — a session run under a store label would
     * offer itself, accept the press and do nothing with it.
     *
     * A configured account wins over the recorded directory even when both are there: they are the
     * same credentials either way, and only the configured one carries the model and reasoning the
     * user chose for it.
     */
    fun accountIn(configured: List<Account>): Account? {
        if (lastNativeSessionId == null) return null
        val name = lastAccount ?: return null
        configured.firstOrNull {
            it.name == name && (lastProvider != Provider.Local.id || it.provider == Provider.Local)
        }?.let { return it }
        if (lastProvider == Provider.Local.id) return null
        // No account by that name, so the row names a store. That is resumable only if nop wrote
        // down which directory it was — a row from a log older than that field cannot be placed,
        // and guessing at a credential directory is not something to do on the user's behalf.
        val dir = home ?: return null
        return Account(
            name = name,
            // Every row that got this far names one. Claude is the fallback because it is the only
            // provider whose store nop reads directly, so an id from a version that knew about
            // more of them is a Claude session or nothing.
            provider = lastProvider?.let(Provider::byId) ?: Provider.Anthropic,
            home = dir,
        )
    }
}

/**
 * One session's log: a JSONL file under `~/.local/share/nop/agent/sessions/<id>.jsonl`.
 *
 * Append-only and flushed per line, for the same reason nop's own log is: the interesting moment is
 * usually the one right before something stopped, and a buffered line is the one you lose.
 * Everything here is synchronised — the tailer thread, the quota tap and the UI all write to it.
 */
class EventLog private constructor(val file: Path) : AutoCloseable {

    /**
     * Whether this log already held events before the session opened it — a tab put back from the
     * state file, or one reopened from the picker, as against a session that has never run.
     *
     * Read before the writer below creates the file, because afterwards there is no telling the two
     * apart. What it decides is whether the run about to start replays its vendor transcript from
     * the beginning: everything in that file is already in *this* one, so replaying it would file a
     * second copy of every message and, because the last title in the history wins, rename the tab
     * out from under the user. See [iondrive.nop.agent.transcript.RunContext.resumingLoggedWork].
     */
    val hadHistory: Boolean = runCatching { Files.size(file) > 0 }.getOrDefault(false)

    private var writer: BufferedWriter? = runCatching {
        // Created owner-only before the writer opens it: what goes in here is everything the user
        // typed and everything the model said back, and the default umask would make that readable
        // by every other account on the machine.
        OwnerOnly.file(file)
        Files.newBufferedWriter(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }.onFailure { Log.warn("could not open the agent session log $file: $it") }.getOrNull()

    /**
     * Whether a tailer has produced anything for the current run. While false, screen output is
     * logged as a fallback; the first real event turns it off for the rest of the run.
     */
    @Volatile
    var hasTranscriptEvents: Boolean = false
        private set

    @Synchronized
    fun append(event: AgentEvent) {
        if (event !is AgentEvent.ScreenTail && event !is AgentEvent.RunStarted &&
            event !is AgentEvent.SessionStarted && event !is AgentEvent.RunEnded
        ) {
            hasTranscriptEvents = true
        }
        val w = writer ?: return
        runCatching {
            w.write(JSON.encodeToString(eventSerializer, event))
            w.newLine()
            w.flush()
        }.onFailure { Log.warn("could not write to the agent session log $file: $it") }
    }

    /** Logs screen output, but only while nothing better has arrived. See [AgentEvent.ScreenTail]. */
    fun appendScreenTail(text: String) {
        if (hasTranscriptEvents || text.isBlank()) return
        append(AgentEvent.ScreenTail(text, System.currentTimeMillis()))
    }

    /** Starts the fallback again for a fresh run, whose tailer has produced nothing yet. */
    @Synchronized
    fun beginRun() {
        hasTranscriptEvents = false
    }

    /** Everything written so far, in order. Unreadable lines are skipped rather than fatal. */
    fun events(): List<AgentEvent> = read(file)

    internal fun <T> readEvents(consume: (Sequence<AgentEvent>) -> T): T = readEvents(file, consume = consume)

    internal fun runStarts(): List<AgentEvent.RunStarted> = runStarts(file)

    /** A fallback for a restored tab whose CLI supplies no session title. */
    fun firstPromptTitle(): String? = runCatching {
        Files.newBufferedReader(file).use { reader ->
            reader.lineSequence().firstNotNullOfOrNull { line ->
                if ("\"user_message\"" !in line) return@firstNotNullOfOrNull null
                val event = runCatching {
                    JSON.decodeFromString(eventSerializer, line)
                }.getOrNull() as? AgentEvent.UserMessage
                event?.text?.let(SessionTitle::fromPrompt)
            }
        }
    }.getOrNull()

    @Synchronized
    override fun close() {
        runCatching { writer?.close() }
        writer = null
    }

    companion object {
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val eventSerializer = AgentEvent.serializer()

        /** Maximum transcript prefix searched for its first timestamp. */
        private const val HEAD_LINES = 200

        fun sessionsDir(): Path = Accounts.dataRoot().resolve("sessions")

        fun open(sessionId: String): EventLog =
            EventLog(sessionsDir().resolve("$sessionId.jsonl"))

        /** A log kept somewhere of its own rather than among the others. See [PrivateRun]. */
        internal fun openAt(file: Path): EventLog = EventLog(file)

        /** Reads a log written earlier, without opening it for writing. */
        fun read(file: Path): List<AgentEvent> = try {
            readEvents(file) { it.toList() }
        } catch (_: IOException) {
            emptyList()
        }

        /** Reads a fixed prefix of the log. The sequence is valid only inside [consume]. */
        internal fun <T> readEvents(
            file: Path,
            record: String? = null,
            consume: (Sequence<AgentEvent>) -> T,
        ): T {
            val input = try {
                Files.newInputStream(file)
            } catch (_: NoSuchFileException) {
                return consume(emptySequence())
            }
            input.use {
                // An active writer must not extend the snapshot indefinitely.
                val bounded = object : FilterInputStream(input) {
                    var remaining = Files.size(file)
                    override fun read(): Int {
                        if (remaining <= 0) return -1
                        return super.read().also { if (it >= 0) remaining-- }
                    }

                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        if (remaining <= 0) return -1
                        return input.read(bytes, offset, minOf(length.toLong(), remaining).toInt())
                            .also { if (it > 0) remaining -= it }
                    }
                }
                val tag = record?.let { "\"$it\"" }
                return bounded.bufferedReader().useLines { lines ->
                    consume(lines.filter { tag == null || tag in it }.mapNotNull { line ->
                        try {
                            JSON.decodeFromString(eventSerializer, line)
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                    })
                }
            }
        }

        private fun runStarts(file: Path): List<AgentEvent.RunStarted> = try {
            readEvents(file, "run_started") { it.filterIsInstance<AgentEvent.RunStarted>().toList() }
        } catch (_: IOException) {
            emptyList()
        }

        /**
         * The sessions this project has had, most recently active first.
         *
         * Each log is read once, streaming, keeping only what a row needs: the label comes from the
         * latest title, or failing that the first request, and the account to resume from comes
         * from the last run anywhere in the file. That cannot be taken from the head: after a
         * provider switch the run at the top of the log is
         * the one that ran out, so a row built from it would offer to reopen the account that
         * already failed. The project is the last one the log names, for the same reason: a tab
         * sent to another project carries on in this log, and filed under the project it began in
         * it vanished from the one it was sent to as soon as it ended.
         */
        fun sessions(projectPath: Path): List<PastSession> {
            val wanted = projectPath.toAbsolutePath().normalize().toString()
            return sessions().filter { it.projectPath == wanted }
        }

        /**
         * Every project's sessions, most recently active first. The picker needs the ones filed
         * elsewhere too: a conversation sent from this project to another still has its transcript
         * in this project's vendor store, and only nop's log says it now belongs over there.
         */
        fun sessions(): List<PastSession> {
            val dir = sessionsDir()
            val files = runCatching {
                Files.list(dir).use { it.filter { p -> p.fileName.toString().endsWith(".jsonl") }.toList() }
            }.getOrDefault(emptyList())

            val present = HashSet<String>(files.size)
            val rows = files.mapNotNull { file ->
                val id = file.fileName.toString().removeSuffix(".jsonl")
                present += id
                summarise(file, id)
            }
            // A log that is no longer on disk keeps nothing here: the picker is drawn against what
            // the directory holds now, and a summary nothing can ask for again is just a leak.
            summaries.keys.retainAll(present)
            // Filtered by the caller rather than inside the read, so one log read serves every
            // project: a log does not say whose it is until its records have been decoded, and the
            // summary is cached once for a directory that holds every project's sessions together.
            return rows.sortedByDescending { it.lastActiveAt }
        }

        /**
         * Summaries already read, by session id, with the file state each was read from.
         *
         * A log that has not been appended to since cannot summarise differently, and almost none
         * of them ever are again: all but the handful belonging to live sessions are finished files.
         * Without this, drawing the picker costs a pass over every line of every log nop has ever
         * written — 985,398 lines across 1,104 files and 253 MiB on the machine this was measured
         * on, which was 55% of what nop's CPU was doing and ~98 MiB/s of its allocation.
         *
         * Size and mtime together, not mtime alone: a log appended to twice inside one filesystem
         * timestamp tick still changes length when the clock has not moved.
         *
         * A row that could not be read caches too, as a null. An unparseable log is unparseable
         * every time, and re-reading it on every pass is the same cost as re-reading a good one.
         */
        private val summaries = ConcurrentHashMap<String, CachedSummary>()

        private class CachedSummary(val size: Long, val modifiedAt: Long, val session: PastSession?)

        /** One log's row, from [summaries] when the file has not changed since it was last read. */
        private fun summarise(file: Path, sessionId: String): PastSession? {
            val stat = runCatching {
                Files.readAttributes(file, BasicFileAttributes::class.java)
            }.getOrNull() ?: return null
            val size = stat.size()
            val modifiedAt = stat.lastModifiedTime().toMillis()
            summaries[sessionId]?.let {
                if (it.size == size && it.modifiedAt == modifiedAt) return it.session
            }
            val session = summarise(file, sessionId, modifiedAt)
            summaries[sessionId] = CachedSummary(size, modifiedAt, session)
            return session
        }

        /** The last run in a session, for reopening it natively. */
        fun lastRun(sessionId: String): AgentEvent.RunStarted? =
            runStarts(sessionsDir().resolve("$sessionId.jsonl")).lastOrNull()

        private fun summarise(file: Path, sessionId: String, modifiedAt: Long): PastSession? {
            var started: AgentEvent.SessionStarted? = null
            // Where the session is now, which is not where it began once its tab has been sent to
            // another project: see AgentSessionStore.sendSession.
            var placed: AgentEvent.SessionStarted? = null
            var lastRun: AgentEvent.RunStarted? = null
            // The spawn record of the last run, which is the one with no transcript yet: it is
            // when the CLI was started, where [lastRun] is when its transcript was found. See
            // [resumeId], which needs the difference.
            var lastSpawn: AgentEvent.RunStarted? = null
            // The last run whose transcript was found, and when it was spawned. See [resumable].
            var lastLocated: AgentEvent.RunStarted? = null
            var locatedSpawnAt: Long? = null
            var titled: String? = null
            var titledByUser = false
            var firstPrompt: String? = null

            val read = runCatching {
                Files.newBufferedReader(file).use { reader ->
                    for (line in reader.lineSequence()) {
                        if (line.isBlank()) continue
                        // Decode only records the row needs. Startup output can put the first
                        // request anywhere in the log, and a title can arrive on any later turn.
                        if ("\"run_started\"" !in line && "\"session_started\"" !in line &&
                            "\"session_titled\"" !in line &&
                            (firstPrompt != null || "\"user_message\"" !in line)
                        ) continue
                        val event = runCatching {
                            JSON.decodeFromString(eventSerializer, line)
                        }.getOrNull() ?: continue
                        when (event) {
                            is AgentEvent.SessionStarted -> {
                                started = started ?: event
                                placed = event
                            }
                            is AgentEvent.RunStarted -> {
                                lastRun = event
                                if (event.transcriptPath == null) {
                                    lastSpawn = event
                                } else {
                                    lastLocated = event
                                    locatedSpawnAt = lastSpawn?.at
                                }
                            }
                            is AgentEvent.SessionTitled -> {
                                if (event.byUser || !SessionTitle.isInjected(event.title)) {
                                    titled = event.title
                                    titledByUser = event.byUser
                                }
                            }
                            is AgentEvent.UserMessage ->
                                firstPrompt = firstPrompt ?: SessionTitle.fromPrompt(event.text)
                            else -> Unit
                        }
                    }
                }
            }
            if (read.isFailure) return null

            val session = started ?: return null

            // A run closed before its transcript was found (a resume shut seconds later, a new
            // session never typed in) must not hide the conversation the tab held before it.
            val resumable = lastLocated?.takeIf { lastRun?.transcriptPath == null }
                ?.let { run -> resumeId(run, locatedSpawnAt ?: session.at)?.let { run to it } }
            val rowRun = resumable?.first ?: lastRun

            val resolvedTitle = titled
                ?: (if (lastRun?.provider == Provider.Antigravity.id && lastRun.nativeSessionId != null && (lastRun.home ?: storeOf(lastRun)) != null) {
                    Antigravity.conversationTitle(Path.of(lastRun.home ?: storeOf(lastRun)), lastRun.nativeSessionId)
                } else null)
                ?: firstPrompt
                ?: "Untitled session"

            return PastSession(
                sessionId = sessionId,
                projectPath = placed?.projectPath ?: session.projectPath,
                startedAt = session.at,
                title = resolvedTitle,
                titleByUser = titledByUser,
                lastProvider = rowRun?.provider,
                lastAccount = rowRun?.account,
                lastNativeSessionId = resumable?.second ?: resumeId(lastRun, lastSpawn?.at ?: session.at),
                home = rowRun?.home ?: storeOf(rowRun),
                // The log's own time rather than the transcript's: the tailer appends to it for
                // everything the conversation does, whichever provider, and one Antigravity keeps
                // its prompts in a single file for every conversation, whose time says nothing.
                lastActiveAt = modifiedAt,
            )
        }

        /**
         * The credential directory a run's transcript is sitting inside, for a log that does not
         * record that directory beside it.
         *
         * Claude files a session at `<configDir>/projects/<slug>/<id>.jsonl`, so the store is three
         * directories up — and the transcript path is written down for every located run, where
         * [AgentEvent.RunStarted.home] may be missing. Without this, a session in such a log whose
         * account is a store label rather than a configured account would stay unreachable: the row
         * could not be placed, and the picker would grey it out.
         *
         * Claude only, and only for a path shaped the way Claude shapes one. Codex nests its
         * rollouts by date under `<home>/.codex/sessions/`, where the same arithmetic lands on a
         * directory that is not a home at all — and a CLI pointed at the wrong credentials is a
         * worse answer than a row that admits it does not know.
         */
        private fun storeOf(run: AgentEvent.RunStarted?): String? {
            if (run == null || Provider.byId(run.provider)?.usesClaude != true) return null
            val path = run.transcriptPath ?: return null
            return runCatching {
                val projects = Path.of(path).parent?.parent ?: return null
                if (projects.fileName?.toString() != "projects") return null
                projects.parent?.toString()
            }.getOrNull()
        }

        /**
         * The vendor session a row resumes, or null when there is nothing on disk to resume.
         *
         * nop picks Claude's session id before the CLI starts and writes it down at the spawn, so
         * the id in the log exists from the first moment — while the conversation it names does
         * not. Open a session, close it without typing anything, and no transcript is ever filed
         * under that id; the picker still listed it as resumable, and the CLI answered the click
         * with "No conversation found with session ID".
         *
         * So the id only counts once a tailer has found the transcript it belongs to and that file
         * is still there. The located run is the one carrying a [AgentEvent.RunStarted.transcriptPath]
         * — logged a second time, on top of the spawn's own record, exactly when the file turns up.
         *
         * Nulling it also puts the session back in reach the other way round: the picker suppresses
         * a vendor's own row when one of these claims the same id, and a row that no longer claims
         * it stops hiding a transcript that is genuinely there. See [NativeSessions].
         */
        private fun resumeId(run: AgentEvent.RunStarted?, spawnedAt: Long): String? {
            val path = run?.transcriptPath ?: return null
            val followed = runCatching { Path.of(path) }.getOrNull() ?: return null
            val id = run.nativeSessionId
            val asked = askedFor(run)
            // A run whose log followed a `claude -p` worker's transcript resumes the conversation it
            // was spawned on, never the worker's.
            if (id != null && id != asked && headless(run, followed)) return tabsOwn(run, followed)
            // The run ended up somewhere other than where nop pointed it. Typing `/clear` does
            // that, and so does a log that recorded a tailer adopting a conversation somebody else
            // was already in (see ClaudeTailer.switched). A conversation this run started began after this run did; one it
            // merely walked into was already going.
            if (asked != null && id != null && id != asked && !beganAfter(followed, spawnedAt)) {
                val its = followed.resolveSibling("$asked.jsonl")
                if (Files.isRegularFile(its)) return asked
                if (run?.provider == Provider.OpenAI.id) {
                    val codexHome = (run.home ?: storeOf(run))?.let { Path.of(it) }
                    val sessionsRoot = codexHome?.resolve(".codex")?.resolve("sessions")
                    if (sessionsRoot != null && Files.isDirectory(sessionsRoot)) {
                        val exists = runCatching {
                            Files.walk(sessionsRoot).use { stream ->
                                stream.anyMatch {
                                    Files.isRegularFile(it) &&
                                        it.fileName.toString().startsWith("rollout-") &&
                                        it.fileName.toString().endsWith(".jsonl") &&
                                        (it.fileName.toString().endsWith("-$asked.jsonl") ||
                                            it.fileName.toString() == "$asked.jsonl" ||
                                            it.fileName.toString() == "rollout-$asked.jsonl")
                                }
                            }
                        }.getOrDefault(false)
                        if (exists) return asked
                    }
                }
            }
            return id?.takeIf { Files.isRegularFile(followed) }
        }

        /**
         * The conversation a restored tab resumes, given the id the state file saved for it.
         *
         * That id is whatever the tab's tailer was following at the last save, which can be a
         * `claude -p` worker's transcript instead of its own (see `ClaudeTailer.switched`). Resuming
         * that would put the worker's conversation in the tab
         * and carry on its work. So a Claude id whose transcript the TUI did not write is swapped for
         * the one nop spawned the run on, read from the tab's own log; any other id is kept.
         */
        fun ownConversation(sessionId: String, saved: String): String? {
            var located: AgentEvent.RunStarted? = null
            runCatching {
                Files.newBufferedReader(sessionsDir().resolve("$sessionId.jsonl")).use { reader ->
                    for (line in reader.lineSequence()) {
                        if ("\"run_started\"" !in line) continue
                        val event = runCatching { JSON.decodeFromString(eventSerializer, line) }
                            .getOrNull() as? AgentEvent.RunStarted ?: continue
                        if (event.nativeSessionId == saved && event.transcriptPath != null) located = event
                    }
                }
            }
            val run = located ?: return saved
            val followed = runCatching { Path.of(run.transcriptPath!!) }.getOrNull() ?: return saved
            // A session the user reopened on purpose is the tab's own, whatever wrote it.
            if (saved == askedFor(run) || !headless(run, followed)) return saved
            return tabsOwn(run, followed).also {
                Log.warn("agent tab $sessionId was saved on $saved, a headless session; resuming ${it ?: "nothing"}")
            }
        }

        /** Whether [run] was following a Claude transcript that something other than the TUI wrote. */
        private fun headless(run: AgentEvent.RunStarted, followed: Path): Boolean =
            !Pi.owns(run.nativeSessionId) && Provider.byId(run.provider)?.usesClaude == true && ClaudeTailer.writtenOutsideTui(followed)

        /**
         * The conversation nop spawned [run] on, for a run that ended up following a headless one:
         * the tab's own, when it is still on disk beside [followed], and otherwise nothing. Never the
         * headless session, which is somebody else's work.
         */
        private fun tabsOwn(run: AgentEvent.RunStarted, followed: Path): String? {
            val asked = askedFor(run) ?: return null
            return asked.takeIf { Files.isRegularFile(followed.resolveSibling("$asked.jsonl")) }
        }

        /**
         * The session a run was pointed at when it was spawned, read off its own argv.
         *
         * The one id in a run's record that is not a guess: nop wrote that command line itself.
         * Everything else about which conversation a run was in is something a tailer worked out by
         * looking at files, which is exactly the part that can be wrong.
         */
        internal fun askedFor(run: AgentEvent.RunStarted): String? {
            val flags = resumeFlags(run.provider)
            val at = run.argv.indexOfFirst { it in flags }
            return if (at >= 0) run.argv.getOrNull(at + 1)?.takeIf { it.isNotBlank() } else null
        }

        /**
         * The words [provider]'s CLI takes the conversation to open after. Each CLI names the same
         * thing differently: Codex takes a subcommand, Claude a flag, agy a flag of its own. Matched
         * per provider rather than by looking for any of them, because a bare word is also what a
         * seed prompt is.
         */
        internal fun resumeFlags(provider: String): Set<String> = when (provider) {
            Provider.OpenAI.id -> setOf("resume")
            Provider.Antigravity.id -> setOf("--conversation")
            else -> setOf("--resume", "--session-id")
        }

        /**
         * Whether the conversation in [file] began at or after [at] — how a `/clear` is told from a
         * transcript that was already being written when this run started.
         *
         * Reads to the first record carrying a time and stops, which is the second or third line of
         * the file. Only reached when a run's id moved off the one nop asked for, which is three
         * sessions in a hundred, so the whole cost is a few lines of a file the picker would
         * otherwise not open at all.
         */
        private fun beganAfter(file: Path, at: Long): Boolean {
            val began = runCatching {
                Files.newBufferedReader(file).use { reader ->
                    reader.lineSequence().take(HEAD_LINES).firstNotNullOfOrNull { line ->
                        val stamp = runCatching {
                            JSON.parseToJsonElement(line).obj()?.get("timestamp").str()
                        }.getOrNull() ?: return@firstNotNullOfOrNull null
                        runCatching { java.time.Instant.parse(stamp).toEpochMilli() }.getOrNull()
                    }
                }
            }.getOrNull() ?: return false
            return began >= at
        }
    }
}
