package iondrive.nop.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.eclipse.jgit.diff.HistogramDiff
import org.eclipse.jgit.diff.RawText
import org.eclipse.jgit.diff.RawTextComparator
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Files a private session's agent has asked to have saved. Its sandbox can write nothing to the disk
 * (see [PrivateRun]), so nop does it, and only once the user has approved the request in the tab.
 *
 * What reaches [ask] comes from inside the sandbox, from the agent or from any command it ran, and is
 * trusted no further for asking. So the content is held here from the moment it is asked for, links
 * are followed before the user is asked rather than after, and [approve] is given what the user was
 * shown and writes nothing when the file is no longer like that.
 */
class SaveRequests : AutoCloseable {

    /** Where a request would write, every link followed, and what is there now: null for no file yet. */
    class Found(val file: Path, val content: ByteArray?) {
        internal fun isSameAs(other: Found) = file == other.file && content.contentEquals(other.content)
    }

    class Request internal constructor(internal val path: Path, val content: ByteArray, found: Found) {
        var found: Found by mutableStateOf(found)
            internal set

        /** Why approving it has not saved it. */
        var problem: String? by mutableStateOf(null)
            internal set
        internal val answer = CompletableFuture<Answer>()
        internal var listeners = 0
    }

    data class Answer(val saved: Boolean, val text: String)

    /** Those the user has not answered, oldest first. Compose state: the tab's prompt is drawn from it. */
    val waiting = mutableStateListOf<Request>()

    /** Declined after whoever asked had stopped waiting, so asking again is told that rather than put to the user again. */
    private val unheard = mutableListOf<Request>()
    private val lock = Any()
    private var closed = false

    /**
     * Puts writing [content] to [path] to the user, and waits up to [waitMs] for the answer. The request
     * outlasts the wait, and asking for the same again takes it up where it was.
     */
    fun ask(path: String, content: ByteArray, waitMs: Long = ANSWER_WAIT_MS): Answer {
        val request = try {
            val asked = Path.of(path).normalize()
            known(asked, content) ?: run {
                val found = look(asked)
                if (found.content.contentEquals(content)) return Answer(true, "$path already has exactly that in it.")
                synchronized(lock) {
                    known(asked, content) ?: run {
                        if (closed) return Answer(false, "The session is closing.")
                        if (waiting.size >= MAX_WAITING) return Answer(false, "Too many files are already waiting for the user's approval.")
                        Request(asked, content, found).also { waiting += it }
                    }
                }
            }
        } catch (e: InvalidPathException) {
            return Answer(false, "Not a file name: ${e.reason}.")
        } catch (e: IOException) {
            return Answer(false, explain(e))
        }
        synchronized(lock) { request.listeners++ }
        try {
            return request.answer.get(waitMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            return Answer(false, NOT_ANSWERED)
        } finally {
            synchronized(lock) {
                request.listeners--
                if (request.answer.isDone) unheard -= request
            }
        }
    }

    private fun known(path: Path, content: ByteArray): Request? = synchronized(lock) {
        (waiting + unheard).firstOrNull { it.path == path && it.content.contentEquals(content) }
    }

    /**
     * The user's yes to [request] as [shown] had it. If the file is not like that any more, nothing is
     * written and the request shows how it is now.
     */
    fun approve(request: Request, shown: Found) {
        synchronized(request) {
            if (request.answer.isDone) return
            try {
                val now = look(request.path)
                if (now.isSameAs(shown)) {
                    write(now, request.content)
                    answer(request, Answer(true, "Saved ${now.file}."))
                } else {
                    request.found = now
                    request.problem = "The file changed after this was shown, so nothing was saved. This is how it is now."
                }
            } catch (e: IOException) {
                request.problem = "Not saved. ${explain(e)}"
            }
        }
    }

    fun decline(request: Request) {
        synchronized(request) {
            answer(request, Answer(false, "The user declined, and nothing was saved. Do not ask again unless they tell you to."))
        }
    }

    private fun answer(request: Request, answer: Answer) {
        synchronized(lock) {
            if (!request.answer.complete(answer)) return
            waiting -= request
            if (!answer.saved && request.listeners == 0) unheard += request
        }
    }

    /** Drops what is waiting. */
    override fun close() {
        val left = synchronized(lock) {
            closed = true
            waiting.toList()
        }
        left.forEach(::decline)
    }

    private class Refused(message: String) : IOException(message)

    private fun look(path: Path): Found {
        if (!path.isAbsolute) throw Refused("The destination has to be a full path.")
        val nearest = generateSequence(path) { it.parent }.first { Files.exists(it, NOFOLLOW_LINKS) }
        val real = nearest.toRealPath()
        val file = real.resolve(nearest.relativize(path)).normalize()
        if (SavePreview.visible(file.toString()) != file.toString()) {
            throw Refused("The destination has characters in its name that cannot be shown to the user.")
        }
        // Files here are the kernel's and nop's own memory, whatever they look like.
        if (KERNEL.any(file::startsWith)) throw Refused("$file is not on the disk.")
        if (nearest != path) {
            if (!Files.isDirectory(real)) throw Refused("$real is not a folder.")
            return Found(file, null)
        }
        if (Files.isDirectory(file)) throw Refused("$file is a folder. Give the name of the file as well.")
        if (!Files.isRegularFile(file)) throw Refused("$file is not an ordinary file.")
        if (Files.size(file) > MAX_BYTES) throw Refused("$file is too large to show the user what would change.")
        return Found(file, Files.readAllBytes(file))
    }

    private fun write(to: Found, content: ByteArray) {
        if (to.content == null) {
            Files.createDirectories(to.file.parent)
            Files.write(to.file, content, CREATE_NEW, WRITE, NOFOLLOW_LINKS)
            return
        }
        // In place, so the file keeps its owner, its permissions and any other names it has.
        try {
            Files.write(to.file, content, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS)
        } catch (e: IOException) {
            // A full disk can stop it part way through.
            runCatching { Files.write(to.file, to.content, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS) }
            throw e
        }
    }

    private fun explain(e: IOException): String =
        if (e is Refused) e.message.orEmpty() else "${e.javaClass.simpleName.removeSuffix("Exception")}: ${e.message}"

    companion object {
        /** The most a file may hold, either as it is or as it would be. */
        const val MAX_BYTES = 2 * 1024 * 1024
        const val MAX_WAITING = 10

        /** Under the two minutes a CLI gives a command by default, so the agent reads an answer, not a timeout. */
        private const val ANSWER_WAIT_MS = 90_000L

        /** Says that nothing more is needed, or an agent spends its turns asking again. */
        private const val NOT_ANSWERED =
            "The user has not answered yet. The file is saved if they approve it, so there is no need to wait. " +
                "Running the same command again tells you their answer."
        private val KERNEL = listOf("/proc", "/sys", "/dev").map(Path::of)
    }
}

/**
 * What saving a file would change, with nothing left out or made to look like something else: a line
 * ending, a missing last newline and a character that draws as nothing all show. nop's other diffs
 * leave those out as noise, which is no good for deciding whether to allow the change.
 */
class SavePreview private constructor(val lines: List<Line>, val added: Int, val removed: Int) {

    enum class Kind { SAME, ADDED, REMOVED, SKIPPED }

    data class Line(val kind: Kind, val text: String)

    companion object {
        private const val CONTEXT = 3

        /** Longer lines go on over several, since a view cannot lay out one of any length. */
        private const val MAX_LINE = 2_000

        /** Null when either is not text, and so cannot be shown. */
        fun of(old: ByteArray?, new: ByteArray): SavePreview? {
            if (!isText(new) || (old != null && !isText(old))) return null
            val before = RawText(old ?: ByteArray(0))
            val after = RawText(new)
            val lines = mutableListOf<Line>()
            var added = 0
            var removed = 0
            var shown = 0
            fun same(until: Int) {
                for (i in shown until until) lines.add(Kind.SAME, before, i)
                shown = maxOf(shown, until)
            }
            fun skip(to: Int) {
                if (to <= shown) return
                val count = to - shown
                lines += Line(Kind.SKIPPED, if (count == 1) "1 unchanged line" else "$count unchanged lines")
                shown = to
            }
            for (edit in HistogramDiff().diff(RawTextComparator.DEFAULT, before, after)) {
                if (lines.isNotEmpty()) same(minOf(shown + CONTEXT, edit.beginA))
                skip(edit.beginA - CONTEXT)
                same(edit.beginA)
                for (i in edit.beginA until edit.endA) lines.add(Kind.REMOVED, before, i)
                for (i in edit.beginB until edit.endB) lines.add(Kind.ADDED, after, i)
                removed += edit.lengthA
                added += edit.lengthB
                shown = edit.endA
            }
            same(minOf(shown + CONTEXT, before.size()))
            skip(before.size())
            return SavePreview(lines, added, removed)
        }

        private fun MutableList<Line>.add(kind: Kind, text: RawText, index: Int) {
            val line = text.getString(index, index + 1, false)
            val shown = visible(line.removeSuffix("\n")) + if (line.endsWith("\n")) "" else "  (no newline at the end)"
            shown.chunked(MAX_LINE).ifEmpty { listOf("") }.forEach { add(Line(kind, it)) }
        }

        private fun isText(bytes: ByteArray): Boolean = 0.toByte() !in bytes &&
            try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)); true } catch (_: CharacterCodingException) { false }

        /** [text] with each character that draws as nothing, or changes how the rest is drawn, written out as its code. */
        internal fun visible(text: String): String = buildString {
            text.codePoints().forEach { c ->
                when {
                    c == '\t'.code -> append("    ")
                    c == '\r'.code -> append("\\r")
                    Character.getType(c).toByte() in UNSEEN -> append("\\u{").append(c.toString(16)).append('}')
                    else -> appendCodePoint(c)
                }
            }
        }

        private val UNSEEN = setOf(
            Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
            Character.SURROGATE, Character.PRIVATE_USE, Character.UNASSIGNED,
        )
    }
}
