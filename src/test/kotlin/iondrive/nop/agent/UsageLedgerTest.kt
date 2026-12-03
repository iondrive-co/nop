package iondrive.nop.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

class UsageLedgerTest {
    private val start = 1_900_000_000_000L

    private fun run(account: String) = """{"type":"run_started","account":"$account","provider":"anthropic"}"""

    private fun turn(at: Long, input: Int, model: String = "sample") =
        """{"type":"assistant_message","at":$at,"model":"$model","usage":{"inputTokens":$input,"outputTokens":0}}"""

    private fun append(file: Path, text: String) {
        Files.writeString(file, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
    }

    private data class Total(val tokens: Long, val turns: Int, val rows: Int)

    private fun total(entry: UsageLedger.Entry?): Total {
        var tokens = 0L
        var turns = 0
        var rows = 0
        entry?.forEachRow { _, _, t, n, _ ->
            tokens += t
            turns += n
            rows++
        }
        return Total(tokens, turns, rows)
    }

    @Test
    fun `a refresh reads only what the file gained`(@TempDir dir: Path) {
        val ledger = UsageLedger()
        val file = dir.resolve("tab.jsonl")
        append(file, run("sample-alpha") + "\n" + turn(start, 100) + "\n")
        assertEquals(100L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)
        val before = ledger.bytesRead

        val more = turn(start + 120_000, 30) + "\n"
        append(file, more)
        assertEquals(130L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)
        assertEquals(more.length.toLong(), ledger.bytesRead - before)

        val unchanged = ledger.bytesRead
        assertEquals(130L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)
        assertEquals(unchanged, ledger.bytesRead)
    }

    @Test
    fun `a half-written last line counts once, when it is whole`(@TempDir dir: Path) {
        val ledger = UsageLedger()
        val file = dir.resolve("tab.jsonl")
        val line = turn(start + 120_000, 30)
        append(file, run("sample-alpha") + "\n" + turn(start, 100) + "\n" + line.take(40))
        assertEquals(100L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)

        append(file, line.drop(40) + "\n")
        assertEquals(130L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)
        assertEquals(130L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)
    }

    @Test
    fun `a last line with no newline counts, and is not counted again when the next one arrives`(@TempDir dir: Path) {
        val ledger = UsageLedger()
        val file = dir.resolve("tab.jsonl")
        append(file, run("sample-alpha") + "\n" + turn(start, 100))
        assertEquals(100L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)

        append(file, "\n" + turn(start + 120_000, 30) + "\n")
        assertEquals(130L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)
    }

    @Test
    fun `a file replaced or rewritten in place is read again from its start`(@TempDir dir: Path) {
        val ledger = UsageLedger()
        val file = dir.resolve("tab.jsonl")
        append(file, run("sample-alpha") + "\n" + turn(start, 100) + "\n")
        assertEquals(100L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)

        val replacement = dir.resolve("tab.jsonl.new")
        Files.writeString(replacement, run("sample-alpha") + "\n" + turn(start, 7) + "\n")
        Files.move(replacement, file, StandardCopyOption.REPLACE_EXISTING)
        assertEquals(7L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)

        // Same inode, longer than before, different bytes before the old offset.
        Files.writeString(file, run("sample-alpha") + "\n" + turn(start, 900_000) + "\n" + turn(start + 60_000, 5) + "\n")
        assertEquals(900_005L, total(ledger.refresh(file, UsageLedger.Kind.NopLog)).tokens)
    }

    @Test
    fun `turns of one account and model in the same minute share a row`(@TempDir dir: Path) {
        val ledger = UsageLedger()
        val file = dir.resolve("tab.jsonl")
        append(file, listOf(
            run("sample-alpha"),
            turn(start, 10),
            turn(start + 5_000, 20),
            turn(start + 10_000, 40, model = "other"),
            turn(start + 15_000, 80),
            turn(start + 60_000, 160),
        ).joinToString("\n", postfix = "\n"))
        assertEquals(Total(tokens = 310, turns = 5, rows = 3), total(ledger.refresh(file, UsageLedger.Kind.NopLog)))
    }

    @Test
    fun `a Claude prompt sent as a list of blocks does not stop the count`(@TempDir dir: Path) {
        val ledger = UsageLedger()
        val file = dir.resolve("transcript.jsonl")
        append(file, listOf(
            """{"type":"user","cwd":"/work/sample","message":{"role":"user","content":[{"type":"image"},{"type":"text","text":"Look at this\nplease"}]}}""",
            """{"type":"assistant","timestamp":"2033-04-18T11:00:00Z","message":{"model":"sample","usage":{"input_tokens":5,"output_tokens":6,"cache_read_input_tokens":7,"cache_creation_input_tokens":8}}}""",
        ).joinToString("\n", postfix = "\n"))
        val entry = ledger.refresh(file, UsageLedger.Kind.Claude)
        assertEquals(26L, total(entry).tokens)
        assertEquals("Look at this", entry?.firstPrompt)
        assertEquals("/work/sample", entry?.projectPath)
    }
}
