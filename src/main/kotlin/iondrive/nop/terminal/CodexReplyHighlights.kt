package iondrive.nop.terminal

import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlBlock
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.Text
import org.commonmark.parser.Parser

/** Matches phased Codex messages to the assistant blocks already drawn in the terminal. */
internal class CodexReplyHighlights {
    private val messages = LinkedHashMap<String, Int>()
    private val lengths = mutableMapOf<Int, Int>()
    private var characters = 0
    private var longest = 0

    @Volatile
    var revision: Int = 0
        private set

    @Synchronized
    fun clear() {
        messages.clear()
        lengths.clear()
        characters = 0
        longest = 0
        revision++
    }

    fun record(text: String, final: Boolean): Boolean {
        var changed = false
        for (signature in signatures(text)) {
            if (signature.isNotEmpty() && signature.length <= MAX_CHARACTERS &&
                remember(signature, if (final) FINAL else COMMENTARY)) changed = true
        }
        return changed
    }

    @Synchronized
    private fun remember(text: String, phase: Int): Boolean {
        val before = messages.remove(text)
        val phases = (before ?: 0) or phase
        messages[text] = phases
        if (phases == before) return false
        if (before == null) {
            characters += text.length
            lengths[text.length] = (lengths[text.length] ?: 0) + 1
            while (characters > MAX_CHARACTERS) {
                val it = messages.entries.iterator()
                val size = it.next().key.length
                it.remove()
                characters -= size
                val count = lengths.getValue(size) - 1
                if (count == 0) lengths.remove(size) else lengths[size] = count
            }
            longest = lengths.keys.maxOrNull() ?: 0
        }
        revision++
        return true
    }

    /** The rows of fully matched replies, intersected with the visible viewport. */
    @Synchronized
    fun find(rows: UserMessages.Rows, from: Int, to: Int, cursor: Int): List<IntRange> {
        if (messages.isEmpty() || from >= to) return emptyList()
        var row = maxOf(rows.top, from)
        val end = minOf(rows.bottom, to)
        // A reply can start above the viewport and still have visible continuation rows.
        while (row > rows.top && row < end && continuation(rows.text(row))) row--
        val found = mutableListOf<IntRange>()
        while (row < end) {
            val line = rows.text(row)
            if (line == "•" || line.startsWith("• ")) {
                val signature = StringBuilder()
                var next = row
                var matchEnd = row
                var phases = 0
                do {
                    val content = if (next == row) line.drop(1) else rows.text(next)
                    val start = signature.length
                    signature.appendSignature(LIST_MARKER.replaceFirst(content, ""))
                    if (signature.length > longest) break
                    if (signature.length != start && signature.length in lengths) {
                        messages[signature.toString()]?.let { match ->
                            phases = match
                            matchEnd = next
                        }
                    }
                    next++
                } while (next < rows.bottom && continuation(rows.text(next)))
                // Identical rendered progress and final text cannot be told apart by the screen.
                if (phases == FINAL && cursor !in row..matchEnd && matchEnd >= from) {
                    found += maxOf(row, from)..minOf(matchEnd, end - 1)
                }
                row = next.coerceAtLeast(row + 1)
            } else {
                row++
            }
        }
        return found
    }

    private fun continuation(line: String): Boolean = line.isEmpty() ||
        (line.length >= 2 && TerminalSession.isBlank(line[0]) && TerminalSession.isBlank(line[1]))

    private fun signatures(markdown: String): Set<String> {
        val labels = StringBuilder()
        val withDestinations = StringBuilder()
        fun append(text: String) {
            labels.appendSignature(text)
            withDestinations.appendSignature(text)
        }
        MARKDOWN.parse(markdown).accept(object : AbstractVisitor() {
            override fun visit(text: Text) = append(text.literal)
            override fun visit(code: Code) = append(code.literal)
            override fun visit(code: FencedCodeBlock) = append(code.literal)
            override fun visit(code: IndentedCodeBlock) = append(code.literal)
            override fun visit(html: HtmlBlock) = append(html.literal)
            override fun visit(link: Link) {
                super.visit(link)
                // Codex can print the destination in parentheses after the label.
                withDestinations.appendSignature(link.destination)
            }
        })
        return setOf(labels.toString(), withDestinations.toString())
    }

    private fun StringBuilder.appendSignature(text: String) {
        for (c in text) {
            if (c.isLetterOrDigit() || c in ".\$%?!" || c.isSurrogate() ||
                (c.category == CharCategory.OTHER_SYMBOL && c !in '\u2500'..'\u259F')) append(c)
        }
    }

    private companion object {
        const val FINAL = 1
        const val COMMENTARY = 2
        const val MAX_CHARACTERS = 1_000_000
        val MARKDOWN = Parser.builder().extensions(listOf(TablesExtension.create())).build()
        val LIST_MARKER = Regex("^\\s*\\d+[.)]\\s+")
    }
}
