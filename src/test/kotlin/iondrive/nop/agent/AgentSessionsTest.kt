package iondrive.nop.agent

import iondrive.nop.Settings
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

/**
 * The collection behind the agent tabs, and the naming that makes a strip of them readable.
 *
 * No process is started here: a session spawns nothing until the panel asks it for a widget, so
 * constructing one is cheap and touches only its event log.
 */
class AgentSessionsTest {
    @Test
    fun `handover kills the old CLI before attempting to write its summary`(@TempDir tmp: Path) {
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Windows"))
        val session = sessions().open(tmp.toFile(), account("claude-larch"))
        val old = session.run
        val process = com.pty4j.PtyProcessBuilder(arrayOf("sh", "-c", "echo ready; exec sleep 40"))
            .setEnvironment(System.getenv()).start()
        try {
            process.inputStream.bufferedReader().readLine()
            old.session.javaClass.getDeclaredField("process").apply { isAccessible = true }.set(old.session, process)
            val blocked = Files.writeString(tmp.resolve("blocked"), "not a directory")
            val draft = session.handoverDraft(account("claude-fern")).copy(path = blocked.resolve("brief.md"))
            org.junit.jupiter.api.Assertions.assertThrows(Exception::class.java) { session.handOver(draft.target, draft = draft).get(30, java.util.concurrent.TimeUnit.SECONDS) }
            assertFalse(process.isAlive, "the outgoing CLI must be dead even when summary writing fails")
            assertTrue(session.run === old, "a failed summary must not launch a replacement")
            assertTrue(session.ended, "delivery must stay closed after a failed switch")
            var accepted: Boolean? = null
            session.submitAgentMessage("A late notification", { accepted = it })
            assertEquals(false, accepted)
        } finally {
            process.destroyForcibly()
            process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    private val opened = mutableListOf<AgentSessions>()

    @AfterEach
    fun cleanUp() {
        opened.forEach { state ->
            state.sessions.forEach { session ->
                runCatching { Files.deleteIfExists(session.log.file) }
                // A handover writes its summary beside the log, under the session's own directory.
                runCatching {
                    val dir = Accounts.dataRoot().resolve("handoffs").resolve(session.sessionId)
                    Files.list(dir).use { it.forEach { file -> Files.deleteIfExists(file) } }
                    Files.deleteIfExists(dir)
                }
            }
            state.disposeAll()
        }
    }

    private fun sessions(): AgentSessions = AgentSessions().also { opened += it }

    private fun account(name: String, provider: Provider = Provider.Anthropic) =
        Account(name, provider, "/homes/$name")

    @Test
    fun `opening a session shows it, and the picker is how you get back`(@TempDir tmp: Path) {
        val state = sessions()

        val session = state.open(tmp.toFile(), account("claude-main"))

        assertEquals(session.sessionId, state.selectedId)
        state.showPicker()
        assertNull(state.selected, "nothing selected is the picker, not an empty panel")
        assertTrue(session in state.sessions, "showing the picker must not close what is running")
    }

    /**
     * The same reason every terminal is called "Term": which account is running answers a question
     * the settings dialog and the picker already answer, and it is not the one a tab label is for.
     */
    @Test
    fun `every tab starts under the same name, the way the terminals do`(@TempDir tmp: Path) {
        val claude = sessions().open(tmp.toFile(), account("claude-main"))
        val codex = sessions().open(tmp.toFile(), account("codex", Provider.OpenAI))

        assertEquals("Agent", claude.title)
        assertEquals("Agent", codex.title)
    }

    @Test
    fun `the first request names a Codex tab and later requests keep its name`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("codex", Provider.OpenAI))
        session.titleFromPrompt("# AGENTS.md instructions for /workspace/editor\n<INSTRUCTIONS>\nUse the style guide.\n</INSTRUCTIONS>")
        session.titleFromPrompt("<environment_context>\n<shell>sh</shell>\n</environment_context>")
        assertEquals("Agent", session.title)

        session.titleFromPrompt("<image name=[Image #1]>\n</image>\n  Add a search box\nwith keyboard support", at = 123)
        session.titleFromPrompt("Now change the colours")

        assertEquals("Add a search box", session.title)
        assertEquals(
            listOf(AgentEvent.SessionTitled("Add a search box", 123)),
            session.log.events().filterIsInstance<AgentEvent.SessionTitled>(),
        )
    }

    @Test
    fun `a request fallback yields to the CLI title and respects manual names`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("codex", Provider.OpenAI))
        session.titleFromPrompt("Add a search box")
        session.titleFromTranscript("Search interface")
        assertEquals("Search interface", session.title)

        session.rename("Agent")
        session.titleFromPrompt("Another request")
        assertEquals("Agent", session.title)
    }

    @Test
    fun `a handover prompt does not name an unnamed tab`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("codex", Provider.OpenAI))
        session.titleFromPrompt("Continue the handover", fromHandoff = true)

        assertEquals("Agent", session.title)
        assertTrue(session.log.events().filterIsInstance<AgentEvent.SessionTitled>().isEmpty())
    }

    @Test
    fun `restoring an unnamed Codex tab recovers the request from its log`(@TempDir tmp: Path) {
        val state = sessions()
        val codex = account("codex", Provider.OpenAI)
        val original = state.open(tmp.toFile(), codex)
        original.log.append(AgentEvent.UserMessage("<environment_context>\n</environment_context>", 1))
        original.log.append(AgentEvent.UserMessage("Add a search box", 2))
        state.disposeAll()

        val row = Settings.OpenAgent(
            sessionId = original.sessionId, title = "Agent", account = codex.name,
            provider = codex.provider.id, nativeSessionId = "sample-conversation", titleIsUsers = false,
        )
        val restored = sessions()
        restored.restore(listOf(row), tmp.toFile(), listOf(codex))
        assertEquals("Add a search box", restored.sessions.single().title)

        val manual = sessions()
        manual.restore(listOf(row.copy(titleIsUsers = true)), tmp.toFile(), listOf(codex))
        assertEquals("Agent", manual.sessions.single().title)
    }

    @Test
    fun `tabs added after the restore go after the open ones, and none twice`(@TempDir tmp: Path) {
        val codex = account("codex", Provider.OpenAI)
        fun row(sid: String) = Settings.OpenAgent(
            sessionId = sid, title = "Tab $sid", account = codex.name,
            provider = codex.provider.id, nativeSessionId = "conversation-$sid", titleIsUsers = true,
        )
        val state = sessions()
        state.restore(listOf(row("first"), row("second")), tmp.toFile(), listOf(codex))
        // A restore is once per run, whatever asks again.
        state.restore(listOf(row("third")), tmp.toFile(), listOf(codex))
        assertEquals(listOf("first", "second"), state.sessions.map { it.sessionId })

        state.addRestored(listOf(row("second"), row("third")), tmp.toFile(), listOf(codex))
        assertEquals(listOf("first", "second", "third"), state.sessions.map { it.sessionId })
        state.addRestored(listOf(row("fourth").copy(account = "gone")), tmp.toFile(), listOf(codex))
        assertEquals(3, state.sessions.size)
    }

    @Test
    fun `restoring an automatically injected title recovers a delayed request`(@TempDir tmp: Path) {
        val state = sessions()
        val codex = account("codex", Provider.OpenAI)
        val original = state.open(tmp.toFile(), codex)
        val injected = "# AGENTS.md instructions for /workspace/editor"
        original.log.append(AgentEvent.SessionTitled(injected, 1))
        repeat(240) { original.log.append(AgentEvent.ScreenTail("Waiting for input", 2)) }
        original.log.append(AgentEvent.UserMessage("$injected\n<INSTRUCTIONS>\nUse the style guide.\n</INSTRUCTIONS>", 3))
        original.log.append(AgentEvent.UserMessage("Fix toolbar spacing", 4))
        state.disposeAll()

        val row = Settings.OpenAgent(
            sessionId = original.sessionId, title = injected, account = codex.name,
            provider = codex.provider.id, nativeSessionId = "example-conversation", titleIsUsers = false,
        )
        val restored = sessions()
        restored.restore(listOf(row), tmp.toFile(), listOf(codex))
        assertEquals("Fix toolbar spacing", restored.sessions.single().title)

        val manual = sessions()
        manual.restore(listOf(row.copy(titleIsUsers = true)), tmp.toFile(), listOf(codex))
        assertEquals(injected, manual.sessions.single().title)
    }

    @Test
    fun `switching provider does not overwrite a name already earned`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-main"))
        session.titleFromTranscript("AWS support")

        session.switchTo(account("codex", Provider.OpenAI))

        assertEquals("AWS support", session.title, "a handoff continues the work, so it keeps its name")
    }

    @Test
    fun `renaming a tab sticks`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))

        state.rename(session.sessionId, "  parser rewrite  ")

        assertEquals("parser rewrite", session.title, "the name should be trimmed, not padded")
    }

    private fun past(title: String, byUser: Boolean = false) = PastSession(
        sessionId = "earlier",
        projectPath = "/p",
        startedAt = 0L,
        title = title,
        titleByUser = byUser,
        lastProvider = "anthropic",
        lastAccount = "claude-main",
        lastNativeSessionId = "kept-1",
    )

    @Test
    fun `reopening an earlier session keeps its name and resumes its conversation`(@TempDir tmp: Path) {
        val state = sessions()

        val session = state.reopen(past("Trade", byUser = true), tmp.toFile(), account("claude-main"))

        assertEquals("Trade", session.title)
        assertEquals("kept-1", session.run.nativeSessionId)
        assertEquals(session.sessionId, state.selectedId)
    }

    @Test
    fun `a reopened tab the user named keeps that name when the CLI offers its own`(@TempDir tmp: Path) {
        val session = sessions().reopen(past("Trade", byUser = true), tmp.toFile(), account("claude-main"))

        session.titleFromTranscript("Fix the order router")

        assertEquals("Trade", session.title)
    }

    @Test
    fun `a reopened tab with an inferred name still takes the CLI's`(@TempDir tmp: Path) {
        val session = sessions().reopen(past("Fix the router"), tmp.toFile(), account("claude-main"))

        session.titleFromTranscript("Order router rewrite")

        assertEquals("Order router rewrite", session.title)
    }

    /** A placeholder is no name: the tab should behave like any other that has yet to earn one. */
    @Test
    fun `reopening an untitled session does not call the tab Untitled session`(@TempDir tmp: Path) {
        val session = sessions().reopen(past("Untitled session"), tmp.toFile(), account("claude-main"))

        assertEquals("Agent", session.title)
    }

    /** The tab has a log of its own, so the name has to reach it to survive a second trip through the picker. */
    @Test
    fun `the name survives being closed and reopened from the picker again`(@TempDir tmp: Path) {
        val first = sessions().reopen(past("Trade", byUser = true), tmp.toFile(), account("claude-main"))

        val listed = EventLog.sessions().single { it.sessionId == first.sessionId }

        assertEquals("Trade", listed.title)
        assertTrue(listed.titleByUser, "whose name it is has to travel with it")
    }

    @Test
    fun `a blank rename is a cancel, not an unlabelled tab`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))

        state.rename(session.sessionId, "   ")

        assertEquals("Agent", session.title)
    }

    @Test
    fun `moving a session reorders the sessions list and preserves selection`(@TempDir tmp: Path) {
        val state = sessions()
        val a = state.open(tmp.toFile(), account("claude-1"))
        val b = state.open(tmp.toFile(), account("claude-2"))
        val c = state.open(tmp.toFile(), account("claude-3"))
        state.select(b.sessionId)

        state.move(0, 2)
        assertEquals(listOf(b, c, a), state.sessions)
        assertEquals(b.sessionId, state.selectedId)

        state.move(2, 0)
        assertEquals(listOf(a, b, c), state.sessions)
        assertEquals(b.sessionId, state.selectedId)

        // Stale or out-of-bounds indices are no-ops
        state.move(-1, 1)
        assertEquals(listOf(a, b, c), state.sessions)

        state.move(0, 10)
        assertEquals(listOf(a, b, c), state.sessions)

        state.move(1, 1)
        assertEquals(listOf(a, b, c), state.sessions)
    }

    @Test
    fun `detaching a session removes it without disposing and updates selection`(@TempDir tmp: Path) {
        val state = sessions()
        val a = state.open(tmp.toFile(), account("claude-1"))
        val b = state.open(tmp.toFile(), account("claude-2"))
        state.select(a.sessionId)

        val detached = state.detach(a.sessionId)
        assertEquals(a, detached)
        assertFalse(detached!!.ended)
        assertEquals(listOf(b), state.sessions)
        assertEquals(b.sessionId, state.selectedId)

        val last = state.detach(b.sessionId)
        assertEquals(b, last)
        assertTrue(state.sessions.isEmpty())
        assertNull(state.selectedId)
        assertTrue(state.pickerTabVisible)
    }

    @Test
    fun `attaching a session adds it, selects it, and sets pickerTabVisible false`(@TempDir tmp: Path) {
        val src = sessions()
        val session = src.open(tmp.toFile(), account("claude-1"))
        val detached = src.detach(session.sessionId)!!

        val dst = sessions()
        assertTrue(dst.pickerTabVisible)
        dst.attach(detached)

        assertEquals(listOf(detached), dst.sessions)
        assertEquals(detached.sessionId, dst.selectedId)
        assertFalse(dst.pickerTabVisible)
    }

    @Test
    fun `the title the CLI gives the session replaces the default`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-main"))

        session.titleFromTranscript("AWS support")

        assertEquals("AWS support", session.title, "the work is a better label than a placeholder")
    }

    /**
     * A name the user typed being quietly replaced a minute later, when the CLI decides what the
     * session is about, is worse than no rename at all.
     */
    @Test
    fun `a name the user chose outlives the CLI's own`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))

        state.rename(session.sessionId, "parser rewrite")
        session.titleFromTranscript("AWS support")

        assertEquals("parser rewrite", session.title)
    }

    /**
     * Quitting nop kills every session it is running — that is what [AgentSessions.disposeAll] is
     * for, because a vendor CLI is a real process and leaving one per tab behind is worse. But the
     * state file is written from the same sessions, and a row that reads its own killing as "the
     * user is finished with this" takes the whole strip out with it on the way down. Which is the
     * difference between a restart that comes back where you left off and one that comes back
     * empty.
     */
    @Test
    fun `a session nop killed on its own way out still comes back`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))
        state.rename(session.sessionId, "task 40")

        session.dispose()

        val row = session.asOpenAgent()
        assertNotNull(row, "nop ending the session is not the user ending it")
        assertEquals("task 40", row?.title)
        assertEquals(session.sessionId, row?.sessionId, "the tab keeps the log it already has")
    }

    @Test
    fun `renaming a session that isn't there is not an error`(@TempDir tmp: Path) {
        sessions().rename("no-such-session", "whatever")
    }

    @Test
    fun `closing a session drops it and lands on the tab beside it`(@TempDir tmp: Path) {
        val state = sessions()
        val first = state.open(tmp.toFile(), account("claude-main"))
        val second = state.open(tmp.toFile(), account("codex", Provider.OpenAI))

        state.close(second.sessionId)

        assertEquals(listOf(first.sessionId), state.sessions.map { it.sessionId })
        assertEquals(
            first.sessionId,
            state.selectedId,
            "closing a tab is not a request for an empty one — the strip keeps what is left",
        )
    }

    @Test
    fun `each session gets its own id and its own log`(@TempDir tmp: Path) {
        val state = sessions()

        val first = state.open(tmp.toFile(), account("claude-main"))
        val second = state.open(tmp.toFile(), account("claude-main"))

        assertTrue(first.sessionId != second.sessionId)
        assertTrue(first.log.file != second.log.file)
    }

    /**
     * The point of nominating an account: the work carries on without anybody being at the keyboard
     * to press the button. The wall itself is a phrase in a vendor's terminal output, which no test
     * can arrange — [QuotaWatcher] has its own tests for the parsing that leads here, and this
     * drives what is decided once it has fired.
     */
    @Test
    fun `an account that runs out hands its work to the one it nominated`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex")
        val codex = Account("codex", Provider.OpenAI, "/homes/codex")
        val state = sessions()
        state.handoverTarget = { from -> listOf(claude, codex).handoverTarget(from) }
        val session = state.open(tmp.toFile(), claude)

        session.onQuotaWall(QuotaHit("usage limit", "you have hit your usage limit"))

        assertEquals("codex", session.account.name)
        assertFalse(
            session.ended,
            "the tab carries on in the new account rather than stopping at the post-exit choices",
        )
        assertEquals("claude-main", session.autoHandover?.from, "the bar has to be able to own up to it")
        assertEquals("codex", session.autoHandover?.to)
    }

    @Test
    fun `with nobody nominated, running out leaves the choice where it has always been`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))

        session.onQuotaWall(QuotaHit("usage limit", "you have hit your usage limit"))

        assertFalse(session.ended, "the CLI and its history stay; the notice is what offers another account")
        assertNull(session.run.endReason)
        assertEquals("usage limit", session.quotaNotice?.hit?.kind)
        assertNull(session.autoHandover, "nothing happened by itself, so there is nothing to own up to")
    }

    /** Staying on the same account must touch neither the run nor its terminal. */
    @Test
    fun `dismissing the usage limit notice leaves the same run in the tab`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))
        val run = session.run
        session.onQuotaWall(QuotaHit("usage limit", "you have hit your usage limit"))

        session.dismissQuotaNotice()

        assertNull(session.quotaNotice)
        assertTrue(run === session.run, "nothing was restarted")
        assertFalse(session.ended)
        assertEquals(listOf(session), state.sessions)
    }

    @Test
    fun `the same wall redrawn after it was dismissed does not bring the notice back`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))
        val hit = QuotaHit("usage limit", "you have hit your usage limit")
        session.onQuotaWall(hit)
        session.dismissQuotaNotice()

        session.onQuotaWall(hit)

        assertNull(session.quotaNotice)
        assertFalse(session.ended)
    }

    /**
     * One of each provider, each nominating the other, is the arrangement this feature is for — and
     * the one that would ring. Without a memory of who has already been refused, the pair would trade
     * a dead session back and forth for as long as nop was open.
     */
    @Test
    fun `an account already refused once is not handed the same work again`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex")
        val codex = Account("codex", Provider.OpenAI, "/homes/codex", handoverTo = "claude-main")
        val state = sessions()
        state.handoverTarget = { from -> listOf(claude, codex).handoverTarget(from) }
        val session = state.open(tmp.toFile(), claude)

        session.onQuotaWall(QuotaHit("usage limit", "claude-main is out"))
        assertEquals("codex", session.account.name)

        session.onQuotaWall(QuotaHit("usage limit", "codex is out"))

        assertEquals("codex", session.account.name, "claude-main ran out already; it is not asked twice")
        assertFalse(session.ended, "with everybody spent, the CLI is left running")
        assertNotNull(session.quotaNotice, "and the user is asked")
    }

    /**
     * The alternative to handing over: the CLI stays at its wall with its conversation whole, and
     * once the window has reset nop tells it to carry on.
     */
    @Test
    fun `an account set to wait keeps its run and is told to resume after the reset`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex", resumeAfterReset = true)
        val codex = Account("codex", Provider.OpenAI, "/homes/codex")
        val accounts = listOf(claude, codex)
        val state = sessions()
        state.handoverTarget = { from -> accounts.handoverTarget(from) }
        state.resumesAfterReset = { from -> accounts.resumesAfterReset(from) }
        var spent = true
        state.hasRunOut = { spent }
        val now = java.time.Instant.parse("2026-10-03T12:00:00Z")
        val reset = now.plus(Duration.ofHours(2))
        state.spentUntil = { reset }
        val session = state.open(tmp.toFile(), claude)

        session.onQuotaWall(QuotaHit("usage limit", "you have hit your usage limit"), now)

        assertEquals("claude-main", session.account.name, "waiting means not handing over")
        assertFalse(session.ended, "the CLI is left at its wall, not killed")
        assertEquals(reset, session.resumeWait?.resumeAt)

        // Still spent when the timer fires: wait again rather than type into a wall.
        session.resumeIfDue(reset)
        assertNotNull(session.resumeWait, "a reading that still says spent puts the resume off")

        spent = false
        session.resumeIfDue(reset.plus(Duration.ofMinutes(16)))
        // The PTY was never started here, so the message waits for a CLI that can take it.
        assertNotNull(session.resumeWait)
        assertFalse(session.ended)
    }

    @Test
    fun `calling off a resume leaves the run as it stands`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", resumeAfterReset = true)
        val state = sessions()
        state.resumesAfterReset = { from -> listOf(claude).resumesAfterReset(from) }
        val session = state.open(tmp.toFile(), claude)

        session.onQuotaWall(QuotaHit("usage limit", "you have hit your usage limit"))
        assertNotNull(session.resumeWait)
        session.cancelResume()

        assertNull(session.resumeWait)
        assertFalse(session.ended)
    }

    @Test
    fun `a session waiting to resume clears its wait when the CLI starts working`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", resumeAfterReset = true)
        val state = sessions()
        state.resumesAfterReset = { from -> listOf(claude).resumesAfterReset(from) }
        val session = state.open(tmp.toFile(), claude)

        session.onQuotaWall(QuotaHit("usage limit", "you have hit your usage limit"))
        assertNotNull(session.resumeWait)

        session.run.tracker.onTitle("◐ Working", 1000)
        session.refreshActivity(session.run.tracker, now = 1000)

        assertNull(session.resumeWait, "the CLI working by itself or on user prompt clears the wait banner")
        assertFalse(session.ended)
    }

    @Test
    fun `a session hitting a wall with clock time retry sets resume wait for that time`(@TempDir tmp: Path) {
        val codex = Account("codex-alpha", Provider.OpenAI, "/homes/codex-alpha", resumeAfterReset = true)
        val state = sessions()
        state.resumesAfterReset = { from -> listOf(codex).resumesAfterReset(from) }
        val session = state.open(tmp.toFile(), codex)

        val now = java.time.Instant.parse("2026-06-15T10:00:00Z")
        val zone = java.time.ZoneOffset.UTC
        val line = "You’ve hit your usage limit. Try again at 11:30 AM."
        val resetsIn = QuotaWatcher.resetsInFrom(line, now, zone)
        session.onQuotaWall(QuotaHit("usage limit", line, matched = "You’ve hit your usage limit", resetsIn = resetsIn), now = now)

        assertNotNull(session.resumeWait)
        assertEquals(now.plus(Duration.ofHours(1).plusMinutes(30)), session.resumeWait?.resumeAt)
        assertFalse(session.ended)
    }


    /**
     * A Claude wall prints when it resets and Claude Code waits for that time by itself. With no
     * usage reading to go by, nop has to wait for that same time, not check every few minutes and
     * type into a CLI that is still walled.
     */
    @Test
    fun `a wall that prints its reset time is waited out to that time without a reading`(@TempDir tmp: Path) {
        val claude = Account("claude-alpha", Provider.Anthropic, "/homes/claude-alpha", resumeAfterReset = true)
        val state = sessions()
        state.resumesAfterReset = { from -> listOf(claude).resumesAfterReset(from) }
        state.hasRunOut = { null }
        state.spentUntil = { null }
        val session = state.open(tmp.toFile(), claude)

        val now = java.time.Instant.parse("2026-06-15T07:14:00Z")
        val resets = java.time.Instant.parse("2026-06-15T08:10:00Z")
        val line = "You've hit your session limit · resets 8:10am (UTC)"
        session.onQuotaWall(QuotaHit("usage limit", line, matched = "You've hit your session limit", resetsAt = resets), now)

        assertEquals(resets, session.resumeWait?.resumeAt, "the wall's own reset, not the 15-minute recheck")
        assertEquals(true, session.resumeWait?.resetKnown)
        assertEquals("claude-alpha", session.account.name)
        assertFalse(session.ended)
    }

    @Test
    fun `a fresh weekly refusal waits for the next clock time despite a stale usage reading`(@TempDir tmp: Path) {
        val claude = account("claude-alpha").copy(resumeAfterReset = true)
        val state = sessions()
        state.resumesAfterReset = { true }
        var usageChecks = 0
        state.hasRunOut = { usageChecks++; false }
        val session = state.open(tmp.toFile(), claude)
        val now = Instant.parse("2026-07-07T17:00:00Z")
        val line = "You've hit your weekly limit · resets 9am (UTC)"
        session.run.startedAt = now.minusSeconds(60)
        session.run.transcriptPath = Files.writeString(
            tmp.resolve("session.jsonl"),
            """{"type":"assistant","isApiErrorMessage":true,"timestamp":"$now","message":{"content":[{"type":"text","text":"$line"}]}}""",
        )

        session.onQuotaWall(QuotaHit("weekly limit", line, resetsAt = QuotaWatcher.resetsAtFrom(line, now)), now)
        val reset = Instant.parse("2026-07-08T09:00:00Z")
        assertEquals(reset, session.resumeWait?.resumeAt)

        session.resumeIfDue(now.plusSeconds(60))
        assertEquals(1, usageChecks, "the resume timer must wait for the reset even when the usage reading says there is room")
        assertEquals(reset, session.resumeWait?.resumeAt)
    }

    @Test
    fun `wait to resume honors a later reset from a spent usage window`(@TempDir tmp: Path) {
        val state = sessions()
        state.resumesAfterReset = { true }
        state.hasRunOut = { true }
        val now = Instant.parse("2026-07-07T17:00:00Z")
        val accountReset = now.plus(Duration.ofHours(3))
        state.spentUntil = { accountReset }
        val session = state.open(tmp.toFile(), account("claude-alpha"))
        val line = "You've hit your session limit · resets 5:05pm (UTC)"

        session.onQuotaWall(QuotaHit("session limit", line, resetsAt = QuotaWatcher.resetsAtFrom(line, now)), now)

        assertEquals(accountReset, session.resumeWait?.resumeAt)
    }

    /** A wall reported for a run that is already over is news about nothing. */
    @Test
    fun `a wall hit after the run has ended changes nothing`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex")
        val codex = Account("codex", Provider.OpenAI, "/homes/codex")
        val state = sessions()
        state.handoverTarget = { from -> listOf(claude, codex).handoverTarget(from) }
        val session = state.open(tmp.toFile(), claude)
        session.endRun(EndReason.Exited)

        session.onQuotaWall(QuotaHit("usage limit", "you have hit your usage limit"))

        assertEquals("claude-main", session.account.name, "the user quit; nop does not restart them elsewhere")
        assertNull(session.autoHandover)
    }

    /**
     * Worth spelling out, because the symptom is nothing like the cause.
     *
     * A session editing quota code prints the phrases those tests are built from, and a watcher that
     * trusted the screen would read them and kill the run mid-turn. Resuming would make it worse
     * rather than better: the text is in the conversation, so every resume would replay it and be
     * killed again within seconds, and the session would become one nop could not get back into at
     * all. Output is not evidence about an account; the provider's own number is, and it gets to
     * say no.
     */
    @Test
    fun `a limit phrase the agent merely printed does not kill a session with quota left`(@TempDir tmp: Path) {
        val state = sessions()
        state.hasRunOut = { false }
        val session = state.open(tmp.toFile(), account("claude-main"))

        session.onQuotaWall(QuotaHit("usage limit", """fire("You've hit your usage limit")"""))

        assertFalse(session.ended, "the account had quota; the phrase was something it was showing")
        assertNull(session.run.quota)
        assertNull(session.run.endReason)
    }

    @Test
    fun `a limit phrase is still acted on when the account really has run out`(@TempDir tmp: Path) {
        val state = sessions()
        state.hasRunOut = { true }
        val session = state.open(tmp.toFile(), account("claude-main"))

        session.onQuotaWall(QuotaHit("usage limit", "You've hit your usage limit"))

        assertFalse(session.ended)
        assertNotNull(session.quotaNotice)
    }

    /**
     * Not knowing must not stop a handover — a Codex reading
     * is days old and a Claude one may not have arrived yet, and neither is a reason to sit on a
     * wall the CLI has plainly hit.
     */
    @Test
    fun `with no usable reading the wall is believed, as it always was`(@TempDir tmp: Path) {
        val state = sessions()
        state.hasRunOut = { null }
        val session = state.open(tmp.toFile(), account("claude-main"))

        session.onQuotaWall(QuotaHit("usage limit", "You've hit your usage limit"))

        assertFalse(session.ended)
        assertNotNull(session.quotaNotice)
    }

    /** An ignored phrase must not leave the watcher spent: the run has hours left to go wrong in. */
    @Test
    fun `ignoring a phrase leaves the watcher armed for the rest of the run`(@TempDir tmp: Path) {
        val state = sessions()
        var spent = false
        state.hasRunOut = { spent }
        val session = state.open(tmp.toFile(), account("claude-main"))

        session.onQuotaWall(QuotaHit("usage limit", "a diff the agent was reading"))
        assertNull(session.quotaNotice)

        spent = true
        session.onQuotaWall(QuotaHit("usage limit", "You've hit your usage limit"))

        assertNotNull(session.quotaNotice, "the same run must still be able to hit a real wall afterwards")
    }

    /** A nomination is no reason to act on a phrase the account's own numbers contradict. */
    @Test
    fun `a session with quota left is not handed over on a phrase either`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex")
        val codex = Account("codex", Provider.OpenAI, "/homes/codex")
        val state = sessions()
        state.handoverTarget = { from -> listOf(claude, codex).handoverTarget(from) }
        state.hasRunOut = { false }
        val session = state.open(tmp.toFile(), claude)

        session.onQuotaWall(QuotaHit("usage limit", "You've hit your usage limit"))

        assertEquals("claude-main", session.account.name, "nothing ran out, so nothing changes hands")
        assertNull(session.autoHandover)
    }

    /**
     * The same protection without asking the vendor anything, which is what Codex — and whatever is
     * added after it — needs. Only one provider offers a usage reading worth contradicting a screen
     * with; every provider nop can run writes a transcript.
     */
    @Test
    fun `a phrase echoed from the session's own transcript does not kill it, whatever the provider`(
        @TempDir tmp: Path,
    ) {
        val state = sessions()
        // No usage reading at all — this is the guard that has to stand on its own.
        state.hasRunOut = { null }
        val session = state.open(tmp.toFile(), account("codex", Provider.OpenAI))
        session.run.transcriptPath = tmp.resolve("rollout.jsonl").also {
            Files.writeString(it, """{"text":"wrote fire(\"You've hit your usage limit\") to the test"}""")
        }

        session.onQuotaWall(
            QuotaHit("usage limit", "173 + fire(...)", matched = "You've hit your usage limit"),
        )

        assertFalse(session.ended, "the phrase is in the conversation, so the agent put it on screen")
        assertNull(session.run.quota)
    }

    @Test
    fun `a phrase the conversation never mentions is the vendor's, and is still acted on`(
        @TempDir tmp: Path,
    ) {
        val state = sessions()
        state.hasRunOut = { null }
        val session = state.open(tmp.toFile(), account("codex", Provider.OpenAI))
        session.run.transcriptPath = tmp.resolve("rollout.jsonl").also {
            Files.writeString(it, """{"text":"refactor the stash path"}""")
        }

        session.onQuotaWall(
            QuotaHit("usage limit", "You've hit your usage limit", matched = "You've hit your usage limit"),
        )

        assertFalse(session.ended)
        assertNotNull(session.quotaNotice)
    }

    /**
     * The whole reason the session became unreachable: resuming replays the conversation, so the text
     * that triggered the first kill is on screen again within seconds of every restart.
     */
    @Test
    fun `a resumed run is not killed again by the text that killed the first one`(@TempDir tmp: Path) {
        val state = sessions()
        state.hasRunOut = { null }
        val session = state.open(tmp.toFile(), account("claude-main"))
        val replayed = QuotaHit(
            "usage limit",
            "173 + fire(...)",
            matched = "You've hit your usage limit",
        )
        val transcript = tmp.resolve("session.jsonl").also {
            Files.writeString(it, """{"text":"fire(\"You've hit your usage limit\")"}""")
        }
        session.run.transcriptPath = transcript

        repeat(3) {
            session.onQuotaWall(replayed)
            assertFalse(session.ended, "resume must not walk back into the same kill")
            session.reopen(resumeId = "native-1")
            session.run.transcriptPath = transcript
        }

        assertFalse(session.ended)
    }

    @Test
    fun `resuming a session on a spent account does not hand over until a prompt is submitted`(@TempDir tmp: Path) {
        val alpha = Account("claude-alpha", Provider.Anthropic, "/homes/claude-alpha", handoverTo = "claude-bravo")
        val bravo = Account("claude-bravo", Provider.Anthropic, "/homes/claude-bravo")
        val state = sessions()
        state.handoverTarget = { from -> listOf(alpha, bravo).handoverTarget(from) }
        state.hasRunOut = { it == alpha }

        val session = state.open(tmp.toFile(), alpha, resumeId = "native-1")
        assertTrue(session.run.isResume)
        assertFalse(session.run.userPromptSubmitted)

        val replayed = QuotaHit("usage limit", "You've hit your usage limit")
        session.onQuotaWall(replayed)

        assertFalse(session.ended, "merely viewing a resumed session must not end it")
        assertNull(session.autoHandover, "merely viewing a resumed session must not trigger auto-handover")
        assertEquals(alpha.name, session.account.name, "session must remain on original account while inspecting")

        // Now user enters a question
        session.run.userPromptSubmitted = true
        session.onQuotaWall(replayed)

        assertEquals(bravo.name, session.account.name, "work must have handed over to bravo after prompt")
    }

    @Test
    fun `Codex resumes the authorized model even when its transcript names another model`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val transcript = home.resolve(".codex/sessions/sample/rollout-native-orchid.jsonl")
        Files.createDirectories(transcript.parent)
        Files.writeString(transcript, """{"type":"turn_context","payload":{"model":"model-fern","effort":"medium"}}""" + "\n")
        val selected = Account("codex-alpha", Provider.OpenAI, home.toString(), model = "model-orchid", reasoning = "high")
        val session = sessions().open(tmp.toFile(), selected, resumeId = "native-orchid")
        assertEquals("model-orchid", session.run.account.model)
        assertEquals("model-orchid", session.run.command.argv.let { it[it.indexOf("-m") + 1] })

        session.run.modelAuthorization.observe(ConversationModel("model-iris", "medium"), 20_000, 19_900)
        val row = session.asOpenAgent()!!
        assertEquals("model-iris", row.authorizedModel)
        session.dispose()
        val restored = sessions()
        restored.restore(listOf(row), tmp.toFile(), listOf(selected))
        val resumed = restored.sessions.single()
        assertEquals("model-iris", resumed.run.modelAuthorization.choice?.model)
        assertEquals("medium", resumed.run.modelAuthorization.choice?.reasoning)
        resumed.reopen()
        assertEquals("model-iris", resumed.run.account.model)
    }

    @Test
    fun `a resumed conversation comes back in the model it was last switched to`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val transcript = home.resolve("projects")
            .resolve(iondrive.nop.agent.transcript.ClaudeTailer.slug(tmp.resolve("work")))
            .resolve("native-1.jsonl")
        java.nio.file.Files.createDirectories(transcript.parent)
        java.nio.file.Files.writeString(
            transcript,
            """{"type":"assistant","message":{"model":"claude-fable-9-0","content":[]}}""" + "\n" +
                """{"type":"user","message":{"role":"user","content":"<local-command-stdout>Set model to """ +
                """`Opus 9.1 (default)` and saved as your default for new sessions</local-command-stdout>"}}""" + "\n",
        )
        val alpha = Account("claude-alpha", Provider.Anthropic, home.toString(), model = "claude-fable-9-0")
        java.nio.file.Files.createDirectories(tmp.resolve("work"))

        val session = sessions().open(tmp.resolve("work").toFile(), alpha, resumeId = "native-1")

        assertEquals("claude-opus-9-1", session.account.model)
        val argv = session.run.command.argv
        assertEquals("claude-opus-9-1", argv[argv.indexOf("--model") + 1])

        session.reopen()
        assertEquals("claude-opus-9-1", session.account.model, "a reopen resumes in the same model")
    }

    @Test
    fun `a local server's refused reasoning level is shown until the run is replaced at one it takes`(@TempDir tmp: Path) {
        val work = Files.createDirectories(tmp.resolve("work"))
        val local = Account("local", Provider.Local, tmp.resolve("home").toString(), reasoning = "xhigh")
        val session = sessions().open(work.toFile(), local)
        val native = session.run.nativeSessionId
        val transcript = tmp.resolve("home/projects")
            .resolve(iondrive.nop.agent.transcript.ClaudeTailer.slug(work)).resolve("$native.jsonl")
        Files.createDirectories(transcript.parent)
        Files.writeString(
            transcript,
            """{"type":"assistant","isApiErrorMessage":true,"timestamp":"${Instant.now().plusMillis(5)}","message":{"model":"<synthetic>",""" +
                """"content":[{"type":"text","text":"API Error: 400 reasoning_effort \"xhigh\" is not supported by the """ +
                """chat template, supported levels: low, medium"}]}}""" + "\n",
        )

        val deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (session.refusedReasoning == null && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(listOf("low", "medium"), session.refusedReasoning?.supported)

        session.reopenWithReasoning("low")
        assertNull(session.refusedReasoning)
        val argv = session.run.command.argv
        assertEquals("low", argv[argv.indexOf("--effort") + 1])
        assertEquals(native, argv[argv.indexOf("--resume") + 1])
    }

    /**
     * The 19:48 wall. A session nop has handed over reads a handoff quoting the wall that ended the
     * last run, so the phrase is in its conversation from its first turn — and its own wall, when it
     * came, was vetoed as an echo of that one. The refusal the CLI filed for it says otherwise.
     */
    @Test
    fun `a handed-over session hands over again at its own wall`(@TempDir tmp: Path) {
        val bravo = Account(
            "claude-bravo",
            Provider.Anthropic,
            "/homes/claude-bravo",
            handoverTo = "claude-alpha",
        )
        val alpha = Account("claude-alpha", Provider.Anthropic, "/homes/claude-alpha")
        val state = sessions()
        state.handoverTarget = { from -> listOf(bravo, alpha).handoverTarget(from) }
        state.hasRunOut = { null }
        val session = state.open(tmp.toFile(), bravo)
        val wall = "You've hit your session limit"
        session.run.transcriptPath = tmp.resolve("session.jsonl").also {
            Files.writeString(
                it,
                listOf(
                    """{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"t1",""" +
                        """"content":"The previous agent's last message was: $wall · resets 8:10pm"}]}}""",
                    """{"type":"assistant","isApiErrorMessage":true,"timestamp":"${session.run.startedAt}",""" +
                        """"message":{"content":[{"type":"text","text":"$wall · resets 11pm"}]}}""",
                ).joinToString("\n"),
            )
        }

        session.onQuotaWall(QuotaHit("usage limit", "$wall · resets 11pm", matched = wall))

        assertEquals("claude-alpha", session.account.name)
        assertEquals("claude-bravo", session.autoHandover?.from)
    }

    /**
     * When the account's own number says it is spent, the screen and the provider agree, and the
     * conversation quoting a wall is no reason to sit at one — a user pasting a wall to ask about
     * it puts the phrase there as surely as a handoff does.
     */
    @Test
    fun `a spent reading is not argued with by the conversation`(@TempDir tmp: Path) {
        val state = sessions()
        state.hasRunOut = { true }
        val session = state.open(tmp.toFile(), account("claude-main"))
        val wall = "You've hit your session limit"
        session.run.transcriptPath = tmp.resolve("session.jsonl").also {
            Files.writeString(it, """{"type":"user","message":{"content":"pasted: $wall · resets 8:10pm"}}""")
        }

        session.onQuotaWall(QuotaHit("usage limit", wall, matched = wall))

        assertFalse(session.ended)
        assertNotNull(session.quotaNotice)
    }

    /**
     * A resume redraws the wall that ended the last run. With no reading to say whether the account
     * has reset since, that is history on a screen, and the run is left to hit a wall of its own —
     * which, if the account is still out, it does the moment it is asked for anything.
     */
    @Test
    fun `a resume is not ended by redrawing the wall that ended the last run`(@TempDir tmp: Path) {
        val state = sessions()
        state.hasRunOut = { null }
        val session = state.open(tmp.toFile(), account("claude-main"))
        val wall = "You've hit your session limit"
        val lastRun = session.run.startedAt.minusSeconds(3600)
        session.run.transcriptPath = tmp.resolve("session.jsonl").also {
            Files.writeString(
                it,
                """{"type":"assistant","isApiErrorMessage":true,"timestamp":"$lastRun",""" +
                    """"message":{"content":[{"type":"text","text":"$wall · resets 8:10pm"}]}}""",
            )
        }

        session.onQuotaWall(QuotaHit("usage limit", "$wall · resets 8:10pm", matched = wall))

        assertFalse(session.ended)
        assertNull(session.run.quota)
    }

    /**
     * An account reading 99%, a session that has just finished answering a question about some
     * service's 429 "too many requests", and a nominated account ready to take over. The reading
     * makes a wall believable; the agent's own reply, twelve seconds old, says this is not one.
     */
    @Test
    fun `a session that has just talked about a rate limit is not handed over, spent or not`(
        @TempDir tmp: Path,
    ) {
        val alpha = Account(
            "claude-alpha",
            Provider.Anthropic,
            "/homes/claude-alpha",
            handoverTo = "claude-bravo",
        )
        val bravo = Account("claude-bravo", Provider.Anthropic, "/homes/claude-bravo")
        val state = sessions()
        state.handoverTarget = { from -> listOf(alpha, bravo).handoverTarget(from) }
        state.hasRunOut = { true }
        val session = state.open(tmp.toFile(), alpha)
        // Written during this run, as the reply is.
        val said = java.time.Instant.now()
        session.run.transcriptPath = tmp.resolve("session.jsonl").also {
            Files.writeString(
                it,
                """{"type":"assistant","timestamp":"$said","message":{"content":[{"type":"text",""" +
                    """"text":"02:10Z: The payments API refused a request (a 429 \"too many requests\" reply)."}]}}""",
            )
        }

        session.onQuotaWall(
            QuotaHit("rate limit", "429 \"too many requests\" reply", matched = "too many requests"),
        )

        assertEquals("claude-alpha", session.account.name)
        assertFalse(session.ended)
        assertNull(session.autoHandover)
    }

    /**
     * The same afternoon's other half: the window reset thirty seconds after the handover. A wall
     * that is about to lift is waited out — neither handed over nor ended.
     */
    @Test
    fun `a wall that lifts in a few minutes is waited out rather than handed over`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex")
        val codex = Account("codex", Provider.OpenAI, "/homes/codex")
        val state = sessions()
        state.handoverTarget = { from -> listOf(claude, codex).handoverTarget(from) }
        state.hasRunOut = { true }
        state.spentUntil = { java.time.Instant.now().plusSeconds(30) }
        val session = state.open(tmp.toFile(), claude)

        session.onQuotaWall(QuotaHit("usage limit", "You've hit your session limit"))

        assertEquals("claude-main", session.account.name)
        assertFalse(session.ended, "a wall that lifts by itself is not a reason to end the run either")
        assertNull(session.autoHandover)
    }

    @Test
    fun `a wall hours from lifting is still handed over`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex")
        val codex = Account("codex", Provider.OpenAI, "/homes/codex")
        val state = sessions()
        state.handoverTarget = { from -> listOf(claude, codex).handoverTarget(from) }
        state.hasRunOut = { true }
        state.spentUntil = { java.time.Instant.now().plus(AgentSession.WAIT_FOR_RESET).plusSeconds(60) }
        val session = state.open(tmp.toFile(), claude)

        session.onQuotaWall(QuotaHit("usage limit", "You've hit your session limit"))

        assertEquals("codex", session.account.name)
    }

    /**
     * A wait for a reset, and then Claude Code carrying on by itself: its redraw puts the same wall
     * back in front of the re-armed watcher while the usage reading still reads spent. The session
     * must not be handed over seconds after it has started working again.
     */
    @Test
    fun `a wall already waited out is not handed over when the CLI redraws it`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex")
        val codex = Account("codex", Provider.OpenAI, "/homes/codex")
        val state = sessions()
        state.handoverTarget = { from -> listOf(claude, codex).handoverTarget(from) }
        state.hasRunOut = { true }
        var resetsAt = java.time.Instant.now().plusSeconds(30)
        state.spentUntil = { resetsAt }
        val session = state.open(tmp.toFile(), claude)
        val wall = "You've hit your session limit"
        val filedAt = session.run.startedAt
        val transcript = tmp.resolve("session.jsonl").also {
            Files.writeString(
                it,
                """{"type":"assistant","isApiErrorMessage":true,"timestamp":"$filedAt",""" +
                    """"message":{"content":[{"type":"text","text":"$wall · resets 2:10pm"}]}}""" + "\n",
            )
        }
        session.run.transcriptPath = transcript
        val hit = QuotaHit("usage limit", "$wall · resets 2:10pm", matched = wall)

        session.onQuotaWall(hit, now = filedAt.plusSeconds(3))
        assertEquals("claude-main", session.account.name, "a wall that lifts in 30s is waited out")

        // Past the reset, and the reading has not caught up: still spent, and the next window hours away.
        resetsAt = java.time.Instant.now().plus(Duration.ofHours(5))
        session.onQuotaWall(hit, now = filedAt.plusSeconds(90))

        assertEquals("claude-main", session.account.name, "the wall on screen is the one already waited out")
        assertFalse(session.ended)
        assertNull(session.autoHandover)
    }

    /** The watcher re-arms after a wait so that a wall still to come is caught; this is one. */
    @Test
    fun `a new wall after one waited out is still acted on`(@TempDir tmp: Path) {
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex")
        val codex = Account("codex", Provider.OpenAI, "/homes/codex")
        val state = sessions()
        state.handoverTarget = { from -> listOf(claude, codex).handoverTarget(from) }
        state.hasRunOut = { true }
        var resetsAt = java.time.Instant.now().plusSeconds(30)
        state.spentUntil = { resetsAt }
        val session = state.open(tmp.toFile(), claude)
        val wall = "You've hit your session limit"
        val filedAt = session.run.startedAt
        fun refusal(at: java.time.Instant) =
            """{"type":"assistant","isApiErrorMessage":true,"timestamp":"$at",""" +
                """"message":{"content":[{"type":"text","text":"$wall · resets 2:10pm"}]}}""" + "\n"
        val transcript = tmp.resolve("session.jsonl").also { Files.writeString(it, refusal(filedAt)) }
        session.run.transcriptPath = transcript
        val hit = QuotaHit("usage limit", "$wall · resets 2:10pm", matched = wall)

        session.onQuotaWall(hit, now = filedAt.plusSeconds(3))
        assertEquals("claude-main", session.account.name)

        resetsAt = java.time.Instant.now().plus(Duration.ofHours(5))
        Files.writeString(transcript, refusal(filedAt.plusSeconds(10)), java.nio.file.StandardOpenOption.APPEND)
        session.onQuotaWall(hit, now = filedAt.plusSeconds(12))

        assertEquals("codex", session.account.name, "the CLI filed a refusal after the wait, so this wall is new")
    }

    /**
     * A tab that hands over ends its run, and two sibling tabs on the same project, still running,
     * must not adopt its Claude session as a `/clear` of their own: their handoffs would be built
     * from its conversation, and the next provider would do its work twice.
     */
    @Test
    fun `a session stays its tab's after the run following it ends`(@TempDir tmp: Path) {
        val state = sessions()
        val first = state.open(tmp.toFile(), account("claude-main"))
        val sibling = state.open(tmp.toFile(), account("claude-main"))
        val id = first.run.nativeSessionId!!

        first.endRun(EndReason.Quota)

        assertTrue(
            iondrive.nop.agent.transcript.LiveTranscripts.isForeign(id, sibling.sessionId),
            "a sibling tab must not adopt a session because the tab that ran it has moved on",
        )
        assertFalse(iondrive.nop.agent.transcript.LiveTranscripts.isForeign(id, first.sessionId))

        // Reopening it from another tab is a deliberate claim, and moves it.
        sibling.reopen(resumeId = id)
        assertFalse(iondrive.nop.agent.transcript.LiveTranscripts.isForeign(id, sibling.sessionId))
        assertTrue(iondrive.nop.agent.transcript.LiveTranscripts.isForeign(id, first.sessionId))
    }

    @Test
    fun `changing handover nomination mid-session to ask me prevents auto-handover`(@TempDir tmp: Path) {
        val claudeStarted = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = "codex")
        val codex = Account("codex", Provider.OpenAI, "/homes/codex")
        val state = sessions()
        // Nomination cleared mid-session in the active accounts list:
        val claudeUpdated = Account("claude-main", Provider.Anthropic, "/homes/claude-main", handoverTo = null)
        state.handoverTarget = { from -> listOf(claudeUpdated, codex).handoverTarget(from) }
        state.hasRunOut = { true }
        state.spentUntil = { java.time.Instant.now().plus(AgentSession.WAIT_FOR_RESET).plusSeconds(60) }
        val session = state.open(tmp.toFile(), claudeStarted)

        session.onQuotaWall(QuotaHit("usage limit", "You've hit your session limit"))

        assertNull(session.autoHandover, "clearing nomination mid-session should prevent auto-handover")
        assertEquals("claude-main", session.account.name)
    }

    /**
     * "Individual quota reached ... Resets in 7m31s" is a limit `agy`'s own `/usage` never mentions:
     * both of the windows it does report can have hours left, so the account's reading says there is
     * quota and is telling the truth about something else. A vendor that has just said when it
     * will serve again outranks a number that is not about the allowance it refused against.
     */
    @Test
    fun `a wall the vendor timed itself is acted on though the reading has room`(@TempDir tmp: Path) {
        val google = Account(
            "google-alpha",
            Provider.Antigravity,
            "/homes/google-alpha",
            handoverTo = "codex-bravo",
        )
        val codex = Account("codex-bravo", Provider.OpenAI, "/homes/codex-bravo")
        val state = sessions()
        state.handoverTarget = { from -> listOf(google, codex).handoverTarget(from) }
        state.hasRunOut = { false }
        val session = state.open(tmp.toFile(), google)

        session.onQuotaWall(
            QuotaHit(
                "usage limit",
                "⚠ Individual quota reached. Please upgrade your subscription to increase your " +
                    "limits. Resets in 7m31s.",
                matched = "quota reached",
                resetsIn = Duration.ofMinutes(7).plusSeconds(31),
            ),
        )

        assertEquals("codex-bravo", session.account.name)
        assertEquals("google-alpha", session.autoHandover?.from)
    }

    @Test
    fun `Antigravity stopped at its quota menu is handed over though the reading has room`(@TempDir tmp: Path) {
        val google = Account(
            "google-alpha",
            Provider.Antigravity,
            "/homes/google-alpha",
            handoverTo = "codex-bravo",
        )
        val codex = Account("codex-bravo", Provider.OpenAI, "/homes/codex-bravo")
        val state = sessions()
        state.handoverTarget = { from -> listOf(google, codex).handoverTarget(from) }
        state.hasRunOut = { false }
        val session = state.open(tmp.toFile(), google)

        session.onQuotaWall(QuotaHit("usage limit", "Quota limit reached", matched = "Quota limit reached", menu = true))

        assertEquals("codex-bravo", session.account.name)
        assertEquals("google-alpha", session.autoHandover?.from)
    }

    /**
     * The other half of that: the reading only stands aside for a wall that timed itself. A phrase
     * with no countdown on it, on an account with quota, is the false positive this all exists to
     * stop — see the test above about a session editing nop's own quota code.
     */
    @Test
    fun `a phrase with no countdown is still nothing on an account with quota`(@TempDir tmp: Path) {
        val state = sessions()
        state.hasRunOut = { false }
        val session = state.open(tmp.toFile(), account("google-alpha", Provider.Antigravity))

        session.onQuotaWall(QuotaHit("usage limit", """the log said "quota reached" at 17:03"""))

        assertFalse(session.ended)
        assertNull(session.run.quota)
    }

    @Test
    fun `a fresh refusal hands over even when poller says the account still has quota`(@TempDir tmp: Path) {
        val codex = Account("codex-bravo", Provider.OpenAI, "/homes/codex-bravo", handoverTo = "claude-main")
        val claude = Account("claude-main", Provider.Anthropic, "/homes/claude-main")
        val state = sessions()
        state.handoverTarget = { from -> listOf(codex, claude).handoverTarget(from) }
        state.hasRunOut = { false } // Poller reading claims account still has quota
        val session = state.open(tmp.toFile(), codex)

        val wall = "You've hit your usage limit"
        val now = java.time.Instant.now()
        session.run.transcriptPath = tmp.resolve("session.jsonl").also {
            Files.writeString(
                it,
                """{"timestamp":"$now","type":"event_msg","payload":{"type":"task_complete","error":{"message":"$wall. Upgrade to Pro... or try again at 4:14 PM.","codex_error_info":"usage_limit_exceeded"}}}""",
            )
        }

        session.onQuotaWall(QuotaHit("usage limit", "$wall. Upgrade to Pro... or try again at 4:14 PM.", matched = wall))

        assertEquals("claude-main", session.account.name, "CLI refusal must override stale poller reading and trigger handover")
    }

    /**
     * `agy` does not sit out a window and carry on the way Claude Code does: at a wall it retries for
     * a few minutes, files an executor error and sits idle at its prompt. Waiting on that is not
     * patience, it is a tab nobody comes back to.
     */
    @Test
    fun `a CLI that gives up at a wall is handed over rather than waited for`(@TempDir tmp: Path) {
        val google = Account(
            "google-alpha",
            Provider.Antigravity,
            "/homes/google-alpha",
            handoverTo = "codex-bravo",
        )
        val codex = Account("codex-bravo", Provider.OpenAI, "/homes/codex-bravo")
        val state = sessions()
        state.handoverTarget = { from -> listOf(google, codex).handoverTarget(from) }
        state.hasRunOut = { true }
        state.spentUntil = { java.time.Instant.now().plusSeconds(30) }
        val session = state.open(tmp.toFile(), google)

        session.onQuotaWall(QuotaHit("usage limit", "Individual quota reached", matched = "quota reached"))

        assertEquals("codex-bravo", session.account.name, "nothing was going to resume that session")
    }

    /**
     * Two accounts nominating each other: claude-alpha runs out and hands the work to claude-bravo;
     * hours later bravo runs out in turn, and alpha is by then rested and reading 0% used. Running
     * out once must not strike it off for the rest of the session, or the run ends at the post-exit
     * panel with the right answer sitting in it as a button to press.
     */
    @Test
    fun `an account that has rested since its own wall is handed the work again`(@TempDir tmp: Path) {
        val alpha = Account(
            "claude-alpha",
            Provider.Anthropic,
            "/homes/claude-alpha",
            handoverTo = "claude-bravo",
        )
        val bravo = Account(
            "claude-bravo",
            Provider.Anthropic,
            "/homes/claude-bravo",
            handoverTo = "claude-alpha",
        )
        val state = sessions()
        state.handoverTarget = { from -> listOf(alpha, bravo).handoverTarget(from) }
        var rested = false
        state.hasRunOut = { who -> if (who.name == "claude-alpha") !rested else true }
        val session = state.open(tmp.toFile(), alpha)

        val firstWall = java.time.Instant.now().minus(Duration.ofHours(3)).minusSeconds(40 * 60)
        session.onQuotaWall(QuotaHit("usage limit", "You've hit your session limit"), now = firstWall)
        assertEquals("claude-bravo", session.account.name)
        rested = true

        session.onQuotaWall(QuotaHit("usage limit", "You've hit your session limit"))

        assertEquals("claude-alpha", session.account.name, "its window rolled over hours ago")
        assertFalse(session.ended)
    }

    /**
     * And not straight back. The provider's number is not always about the allowance that refused —
     * an `agy` account walls on one `/usage` never mentions and reads as having room the whole time
     * — so a reading alone would let a pair trade the session as fast as two CLIs can start.
     */
    @Test
    fun `an account is not handed the work back moments after its own wall`(@TempDir tmp: Path) {
        val alpha = Account(
            "claude-alpha",
            Provider.Anthropic,
            "/homes/claude-alpha",
            handoverTo = "claude-bravo",
        )
        val bravo = Account(
            "claude-bravo",
            Provider.Anthropic,
            "/homes/claude-bravo",
            handoverTo = "claude-alpha",
        )
        val state = sessions()
        state.handoverTarget = { from -> listOf(alpha, bravo).handoverTarget(from) }
        // Both read as having room throughout, which is what makes this the dangerous shape.
        state.hasRunOut = { false }
        val session = state.open(tmp.toFile(), alpha)
        val timed = QuotaHit(
            "usage limit",
            "Individual quota reached. Resets in 5m7s.",
            matched = "quota reached",
            resetsIn = Duration.ofMinutes(5).plusSeconds(7),
        )

        session.onQuotaWall(timed)
        assertEquals("claude-bravo", session.account.name)

        session.onQuotaWall(timed)

        assertEquals("claude-bravo", session.account.name, "alpha walled seconds ago")
        assertFalse(session.ended, "with nowhere rested to go, the CLI is left running")
        assertNotNull(session.quotaNotice, "and the user is asked")
    }

    /**
     * The CLI that takes over names its conversation after the handoff it was given. The tab is
     * already named after the work, and "Handoff from Claude Code" would hide it from the user.
     */
    @Test
    fun `a handover keeps the tab's name when the new CLI names the handoff`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-alpha"))
        session.titleFromTranscript("BACKFILL rule health")

        session.handOver(account("claude-bravo")).get(30, java.util.concurrent.TimeUnit.SECONDS)
        session.titleFromTranscript("Handoff from Claude Code")

        assertEquals("BACKFILL rule health", session.title)
        assertEquals(listOf("BACKFILL rule health"), session.log.events().filterIsInstance<AgentEvent.SessionTitled>().map { it.title })
    }

    @Test
    fun `a handover keeps the default tab name when the new CLI names the handoff`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("codex", Provider.OpenAI))
        assertEquals("Agent", session.title)

        session.handOver(account("claude-bravo")).get(30, java.util.concurrent.TimeUnit.SECONDS)
        session.titleFromTranscript("Handoff from Codex continuation")

        assertEquals("Agent", session.title)
        assertTrue(session.log.events().filterIsInstance<AgentEvent.SessionTitled>().isEmpty())
    }

    @Test
    fun `a handover keeps a user-chosen tab name when the new CLI names the handoff`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-alpha"))
        session.rename("Custom investigation")

        session.handOver(account("claude-bravo")).get(30, java.util.concurrent.TimeUnit.SECONDS)
        session.titleFromTranscript("Handoff from Claude Code")

        assertEquals("Custom investigation", session.title)
        assertEquals(listOf("Custom investigation"), session.log.events().filterIsInstance<AgentEvent.SessionTitled>().map { it.title })
    }

    @Test
    fun `a handover starts the new run with the chosen model`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-alpha"))
        session.handOver(account("claude-bravo").copy(model = "claude-haiku-4-5")).get(30, java.util.concurrent.TimeUnit.SECONDS)

        assertEquals("claude-haiku-4-5", session.run.account.model)
    }

    @Test
    fun `a handover starts the new run with the prompt the user edited`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-alpha"))
        val draft = session.handoverDraft(account("claude-bravo"))
        val edited = draft.prompt + " Then run the tests."

        val written = session.handOver(draft.target, draft = draft.copy(prompt = edited)).get(30, java.util.concurrent.TimeUnit.SECONDS)

        assertEquals(draft.path, written.path)
        assertTrue(java.nio.file.Files.exists(written.path))
        assertEquals(edited, session.run.command.argv.last())
    }

    @Test
    fun `a handover streams long conversations into the history while keeping the brief small`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-larch"))
        session.log.append(AgentEvent.UserMessage("Repair the settings parser", 1))
        val early = "Initial findings about the configuration format"
        val largeBody = "Parsed settings and recorded the relevant fields.\n".repeat(4_000)
        session.log.append(AgentEvent.AssistantMessage(listOf(Block.Text(early + "\n" + largeBody)), stopReason = "end_turn", at = 2))
        session.log.append(AgentEvent.ToolStarted("check", "Bash", mapOf("command" to "make test"), 3))
        session.log.append(AgentEvent.ToolFinished("check", exitCode = 0, at = 4))
        session.log.append(AgentEvent.AssistantMessage(listOf(Block.Text("Next, verify the defaults.")), at = 5))

        val written = session.handOver(account("claude-fern")).get(30, java.util.concurrent.TimeUnit.SECONDS)
        val history = written.path.resolveSibling(written.path.fileName.toString().removeSuffix(".md") + "-history.md")
        assertTrue(written.text.length <= Handoff.BRIEF_LIMIT)
        assertTrue("Next, verify the defaults." in written.text)
        assertFalse(early in written.text)
        assertTrue("`make test` — succeeded" in written.text)
        assertTrue(early + "\n" + largeBody in Files.readString(history))
        assertTrue(written.path.toString() in session.run.command.argv.last())
    }

    @Test
    fun `an edited handover prompt follows the summary when its path was taken meanwhile`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-alpha"))
        val draft = session.handoverDraft(account("claude-bravo"))
        java.nio.file.Files.createDirectories(draft.path.parent)
        java.nio.file.Files.writeString(draft.path, "another handover")

        val written = session.handOver(draft.target, draft = draft).get(30, java.util.concurrent.TimeUnit.SECONDS)

        assertNotEquals(draft.path, written.path)
        assertEquals("another handover", java.nio.file.Files.readString(draft.path))
        assertTrue(written.path.toAbsolutePath().toString() in session.run.command.argv.last())
    }

    @Test
    fun `a surviving history also reserves an edited handover path`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-larch"))
        val draft = session.handoverDraft(account("claude-fern"))
        val history = draft.path.resolveSibling(draft.path.fileName.toString().removeSuffix(".md") + "-history.md")
        Files.createDirectories(history.parent)
        Files.writeString(history, "Keep this earlier history")
        val written = session.handOver(draft.target, draft = draft).get(30, java.util.concurrent.TimeUnit.SECONDS)
        assertNotEquals(draft.path, written.path)
        assertEquals("Keep this earlier history", Files.readString(history))
        assertTrue(written.path.toAbsolutePath().toString() in session.run.command.argv.last())
    }

    @Test
    fun `a handover to the same account starts the new run with the chosen model`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-alpha"))
        session.handOver(account("claude-alpha").copy(model = "claude-haiku-4-5")).get(30, java.util.concurrent.TimeUnit.SECONDS)

        assertEquals("claude-alpha", session.account.name)
        assertEquals("claude-haiku-4-5", session.run.account.model)
    }

    @Test
    fun `a handover eagerly starts the new terminal run if the previous run was started`(@TempDir tmp: Path) {
        org.junit.jupiter.api.Assumptions.assumeFalse(
            java.awt.GraphicsEnvironment.isHeadless(),
            "Starting terminal widgets eagerly requires a non-headless environment",
        )
        val session = sessions().open(tmp.toFile(), account("claude-alpha"))
        assertFalse(session.run.session.isStarted, "freshly opened session in test is not started until widget requested")

        // Simulate that the session was focused and started in the UI
        val customBg = java.awt.Color(10, 20, 30)
        val customFg = java.awt.Color(200, 210, 220)
        val customLink = java.awt.Color(50, 100, 150)
        session.run.session.getOrCreateWidget(customBg, customFg, customLink)
        assertTrue(session.run.session.isStarted)

        // Handover happens (e.g. while the user is focused on another project or tab)
        session.handOver(account("claude-bravo")).get(30, java.util.concurrent.TimeUnit.SECONDS)

        // The new session must be started immediately without waiting for focus!
        assertTrue(session.run.session.isStarted, "new run after handover must start eagerly so work continues in background")
        assertEquals(customBg, session.run.session.themeColors?.first, "new run should inherit previous run's theme colors")
    }

    @Test
    fun `a handover of an unstarted run does not eagerly start the terminal`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-alpha"))
        assertFalse(session.run.session.isStarted)

        session.handOver(account("claude-bravo")).get(30, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(session.run.session.isStarted, "an unstarted run should remain unstarted across handover in tests")
    }

    /**
     * The picker's tab closes the way a terminal's does: it goes out of the strip. There is no
     * process behind it to kill — closing the last terminal leaves the strip with only its "+", and
     * this is the same gesture with the same result.
     */
    @Test
    fun `closing the picker tab takes it out of the strip, and the + puts one back`(@TempDir tmp: Path) {
        val state = sessions()
        assertTrue(state.pickerTabVisible)

        state.hidePickerTab()
        assertFalse(state.pickerTabVisible)

        state.showPicker()
        assertTrue(state.pickerTabVisible, "the + has to be able to bring it back")
    }

    /**
     * The picker is a tab with no session in it yet, so the session it starts belongs in that tab.
     * Leaving it there as well put two tabs in the strip for one press — the picker on one side of
     * the new session and the "+" that opened it on the other.
     */
    @Test
    fun `starting a session uses up the picker's tab rather than adding one beside it`(@TempDir tmp: Path) {
        val state = sessions()
        assertTrue(state.pickerTabVisible)

        val session = state.open(tmp.toFile(), account("claude-main"))

        assertFalse(state.pickerTabVisible, "the picker's tab is the session's tab now")
        assertEquals(session.sessionId, state.selectedId)
    }

    /** While sessions are running, the selector tab is not added to the strip; the picker is accessed via + */
    @Test
    fun `the + opens the picker without adding a selector tab when sessions are running`(@TempDir tmp: Path) {
        val state = sessions()
        state.open(tmp.toFile(), account("claude-main"))

        state.showPicker()
        state.showPicker()

        assertFalse(state.pickerTabVisible, "the selector tab only shows if there are no sessions running")
        assertNull(state.selectedId, "the picker is what is on screen after the +")
    }

    /**
     * The selector tab for the sessions only shows if there are no sessions running.
     * When the last session is closed, the selector tab returns to the strip.
     */
    @Test
    fun `closing the last session restores the selector tab`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))
        assertFalse(state.pickerTabVisible)

        state.close(session.sessionId)

        assertTrue(state.pickerTabVisible, "the selector tab shows when no sessions are running")
        assertNull(state.selectedId, "with nothing left to show, the pane holds the picker")
    }

    /** With something left, closing the tab on screen lands on its neighbour, as a terminal's does. */
    @Test
    fun `closing the session on screen falls to a neighbour`(@TempDir tmp: Path) {
        val state = sessions()
        val first = state.open(tmp.toFile(), account("claude-main"))
        val second = state.open(tmp.toFile(), account("codex", Provider.OpenAI))
        state.select(second.sessionId)

        state.close(second.sessionId)

        assertEquals(first.sessionId, state.selectedId)
        assertFalse(state.pickerTabVisible)
    }

    /**
     * Typing `/exit` is the user saying the work in that tab is over. Leaving the dead TUI in the
     * strip made them say it a second time, to nop.
     */
    @Test
    fun `quitting the CLI closes the tab`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))

        session.run.session.onExit?.invoke(0)
        javax.swing.SwingUtilities.invokeAndWait { }

        assertTrue(state.sessions.isEmpty(), "the CLI exited cleanly, so the tab has done its job")
        assertTrue(state.pickerTabVisible, "with no sessions running, the selector tab shows")
    }

    @Test
    fun `restoring sessions hides the selector tab`(@TempDir tmp: Path) {
        val state = sessions()
        assertTrue(state.pickerTabVisible)

        val row = Settings.OpenAgent("s-1", Provider.Anthropic.id, "claude-main", "conv-1", "Title", titleIsUsers = false)
        val accounts = listOf(Account("claude-main", Provider.Anthropic, tmp.toString()))
        state.restore(listOf(row), tmp.toFile(), accounts)

        assertEquals(1, state.sessions.size)
        assertFalse(state.pickerTabVisible, "selector tab should hide when sessions are restored")
    }

    /**
     * A CLI that fell over is the one case where the dead frame is worth keeping: it is where the
     * reason is, and the post-exit choices are how the run is picked back up.
     */
    @Test
    fun `a CLI that exits badly keeps its tab`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))

        session.run.session.onExit?.invoke(1)
        javax.swing.SwingUtilities.invokeAndWait { }

        assertEquals(listOf(session), state.sessions)
        assertTrue(session.ended, "the run is over either way")
    }

    /**
     * And a run ended for its quota has its CLI killed, which exits like any other dying process.
     * The choice of where the work goes next is the whole point of the tab
     * staying, so that exit must not take it away.
     */
    @Test
    fun `a session ended at a quota wall keeps its tab`(@TempDir tmp: Path) {
        val state = sessions()
        state.hasRunOut = { true }
        val session = state.open(tmp.toFile(), account("claude-main"))

        session.endRun(EndReason.Quota)
        session.run.session.onExit?.invoke(0)
        javax.swing.SwingUtilities.invokeAndWait { }

        assertEquals(listOf(session), state.sessions)
        assertEquals(EndReason.Quota, session.run.endReason)
    }

    /** Closing a tab the user is not looking at moves nothing: the strip is theirs to arrange. */
    @Test
    fun `closing a session in the background leaves the strip alone`(@TempDir tmp: Path) {
        val state = sessions()
        val first = state.open(tmp.toFile(), account("claude-main"))
        val second = state.open(tmp.toFile(), account("codex", Provider.OpenAI))

        state.close(first.sessionId)

        assertEquals(second.sessionId, state.selectedId)
        assertFalse(state.pickerTabVisible, "an empty tab nobody asked for is still a tab")
    }

    /**
     * nop cannot put a session into the store a bare `claude` reads — the vendor keeps a transcript
     * beside the credentials that wrote it — so it says where it put it instead. One environment
     * variable in front of the ordinary command is the whole difference.
     */
    @Test
    fun `a session can say how to resume it from a shell`(@TempDir tmp: Path) {
        val claude = sessions().open(tmp.toFile(), account("claude-main"))
        val native = claude.run.nativeSessionId
        assertEquals(
            "CLAUDE_CONFIG_DIR=/homes/claude-main claude --resume $native",
            claude.resumeCommand(),
        )

        val codex = sessions().open(tmp.toFile(), account("codex", Provider.OpenAI))
        assertNull(
            codex.resumeCommand(),
            "Codex names its own session, so there is nothing to resume until it has",
        )
    }

    @Test
    fun `a session records where it was started`(@TempDir tmp: Path) {
        val project: File = tmp.toFile()
        val session = sessions().open(project, account("claude-main"))

        val started = session.log.events().filterIsInstance<AgentEvent.SessionStarted>().single()
        assertEquals(project.absolutePath, started.projectPath)
    }

    // Tabs put back from the state file at the next start. Nothing is spawned here either: a restored
    // session is a session, and a session starts no PTY until a panel asks it for a widget.

    @Test
    fun `restored agents come back in order, named as they were left`(@TempDir tmp: Path) {
        val state = sessions()

        state.restore(
            listOf(row(title = "parser rewrite"), row(sessionId = "nop-2", title = "AWS support")),
            tmp.toFile(),
            listOf(account("claude-main")),
        )

        assertEquals(listOf("parser rewrite", "AWS support"), state.sessions.map { it.title })
    }

    /** The log the session already had is the one it carries on writing — see AgentSession.sessionId. */
    @Test
    fun `a restored agent keeps nop's own id, so its history stays one session`(@TempDir tmp: Path) {
        val state = sessions()

        state.restore(listOf(row(sessionId = "nop-1")), tmp.toFile(), listOf(account("claude-main")))

        assertEquals("nop-1", state.sessions.single().sessionId)
    }

    /** Putting the strip back is one claim; deciding what the user wants to look at is another. */
    @Test
    fun `restoring selects nothing`(@TempDir tmp: Path) {
        val state = sessions()
        state.restore(listOf(row()), tmp.toFile(), listOf(account("claude-main")))
        assertNull(state.selected)
    }

    @Test
    fun `a restored agent resumes the conversation it was in`(@TempDir tmp: Path) {
        val state = sessions()

        state.restore(
            listOf(row(nativeSessionId = "11111111-2222-3333-4444-555555555555")),
            tmp.toFile(),
            listOf(account("claude-main")),
        )

        val argv = state.sessions.single().run.command.argv
        assertTrue(
            argv.windowed(2).any { it == listOf("--resume", "11111111-2222-3333-4444-555555555555") },
            "expected a --resume in $argv",
        )
    }

    /**
     * This collection outlives the composition that draws it, so the restore has to be once per nop
     * run rather than once per look at the project.
     */
    @Test
    fun `restoring twice does not double the strip`(@TempDir tmp: Path) {
        val state = sessions()
        val rows = listOf(row())

        state.restore(rows, tmp.toFile(), listOf(account("claude-main")))
        state.restore(rows, tmp.toFile(), listOf(account("claude-main")))

        assertEquals(1, state.sessions.size)
    }

    /** The row names which quota to spend. An account that has since been deleted is not nop's to pick. */
    @Test
    fun `a row whose account is gone is skipped rather than run on another`(@TempDir tmp: Path) {
        val state = sessions()

        state.restore(
            listOf(row(account = "deleted"), row(sessionId = "nop-2", title = "kept")),
            tmp.toFile(),
            listOf(account("claude-main")),
        )

        assertEquals(listOf("kept"), state.sessions.map { it.title })
    }

    /** An account name is not enough on its own: the row has to name the provider it belongs to. */
    @Test
    fun `a row is not restored onto an account of the other provider`(@TempDir tmp: Path) {
        val state = sessions()

        state.restore(
            listOf(row(provider = "openai")),
            tmp.toFile(),
            listOf(account("claude-main")),
        )

        assertTrue(state.sessions.isEmpty())
    }

    // What gets written down. A session describes itself, or declines to.

    @Test
    fun `a session describes itself for the state file`(@TempDir tmp: Path) {
        val state = sessions()
        val session = state.open(tmp.toFile(), account("claude-main"))
        state.rename(session.sessionId, "parser rewrite")

        assertEquals(
            Settings.OpenAgent(
                sessionId = session.sessionId,
                provider = "anthropic",
                account = "claude-main",
                nativeSessionId = session.run.nativeSessionId!!,
                title = "parser rewrite",
                titleIsUsers = true,
            ),
            session.asOpenAgent(),
        )
    }

    /** A name the CLI gave the session may be replaced by a better one after the resume. */
    @Test
    fun `a title the CLI chose is written down as the CLI's`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-main"))
        session.titleFromTranscript("AWS support")

        val row = session.asOpenAgent()!!
        assertEquals("AWS support", row.title)
        assertFalse(row.titleIsUsers)
    }

    /**
     * The tab stays in the strip after the run ends so its last frame can be read, but starting nop
     * again is not a reason to start that CLI again — the picker is where a deliberate return lives.
     */
    @Test
    fun `a session the user quit is not written down`(@TempDir tmp: Path) {
        val session = sessions().open(tmp.toFile(), account("claude-main"))

        session.endRun(EndReason.Exited)

        assertNull(session.asOpenAgent())
    }

    @Test
    fun `whether a tab may message others is kept over a handover and a restart`(@TempDir tmp: Path) {
        val owner = account("claude-main")
        val state = sessions()
        assertNull(state.open(tmp.toFile(), owner).messagesOthers, "it follows the project until the user chooses")
        assertNull(state.open(tmp.toFile(), owner, messages = false).messagesOthers, "the project already says off")
        val session = state.open(tmp.toFile(), owner, messages = true)
        assertEquals(true, session.messagesOthers)

        session.handOver(account("claude-bravo")).get(30, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals(true, session.messagesOthers, "a handover leaves it as it was")

        val restored = sessions()
        restored.restore(listOf(session.asOpenAgent()!!), tmp.toFile(), listOf(owner, account("claude-bravo")))
        assertEquals(true, restored.sessions.single().messagesOthers)

        val draft = session.handoverDraft(owner).copy(messages = false)
        session.handOver(draft.target, draft = draft).get(30, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(AgentMessages.maySend(session), "unless the user changed it on the way")
    }

    @Test
    fun `a starting session preserves its pending launch instead of borrowing a conversation`(@TempDir tmp: Path) {
        val owner = account("codex", Provider.OpenAI)
        val session = sessions().open(tmp.toFile(), owner, seed = "Read the queued work and continue.")

        assertNull(session.run.nativeSessionId, "codex names its own session, a moment after it starts")
        val row = session.asOpenAgent()!!
        assertEquals("", row.nativeSessionId)
        assertEquals("Read the queued work and continue.", row.pendingStart)
        val restored = sessions()
        restored.restore(listOf(row), tmp.toFile(), listOf(owner))
        assertEquals(session.sessionId, restored.sessions.single().sessionId)
        assertEquals("Read the queued work and continue.", restored.sessions.single().run.startupPrompt)
        assertFalse(restored.sessions.single().run.isResume)
    }

    private fun row(
        sessionId: String = "nop-1",
        provider: String = "anthropic",
        account: String = "claude-main",
        nativeSessionId: String = "vendor-1",
        title: String = "parser rewrite",
        titleIsUsers: Boolean = false,
    ) = Settings.OpenAgent(sessionId, provider, account, nativeSessionId, title, titleIsUsers)

    /**
     * A resume whose transcript is gone cannot succeed however many times it is asked, so the run
     * says so, and the post-exit panel offers nop's own record instead.
     */
    @Test
    fun `a resume whose transcript is gone is marked, and one whose transcript is there is not`(@TempDir tmp: Path) {
        val home = tmp.resolve("home")
        val account = Account("claude-alpha", Provider.Anthropic, home.toString())
        val project = java.nio.file.Files.createDirectories(tmp.resolve("shop"))
        val kept = home.resolve("projects")
            .resolve(iondrive.nop.agent.transcript.ClaudeTailer.slug(project)).resolve("kept-1.jsonl")
        java.nio.file.Files.createDirectories(kept.parent)
        java.nio.file.Files.writeString(kept, "{}\n")
        val state = sessions()

        assertTrue(state.open(project.toFile(), account, resumeId = "gone-1").run.conversationMissing)
        assertFalse(state.open(project.toFile(), account, resumeId = "kept-1").run.conversationMissing)
        assertFalse(state.open(project.toFile(), account).run.conversationMissing, "a new session resumes nothing")
    }
}
