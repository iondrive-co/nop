package iondrive.nop.agent

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.layout.onSizeChanged
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * Messages between agent tabs: which tab a name means, what the recipient reads, and that nothing is
 * typed into a tab that cannot take it. No CLI is started — a session spawns nothing until a panel
 * asks it for a widget — so every tab here is asleep, which is itself one of the cases.
 */
class AgentMessagesTest {
    @Test
    fun `the EDT keeps answering while a message waits for its durable receipt`(
        @TempDir dir: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from, to) = tabs(dir, "sender" to Provider.Anthropic, "recipient" to Provider.Anthropic)
        onEdt { AgentMessages.setAutoDeliver(dir.toFile(), true) }
        running(to)
        val typed = typedHere()
        val saving = CountDownLatch(1)
        val release = CountDownLatch(1)
        val responsive = CountDownLatch(1)
        val originalWrite = AgentInboxStore.writeSnapshot
        AgentInboxStore.writeSnapshot = { id, messages, root ->
            if (id == to.sessionId) {
                saving.countDown()
                check(release.await(30, TimeUnit.SECONDS))
            }
            originalWrite(id, messages, root)
        }
        val send = FutureTask { AgentMessages.send(from, to.shortId, "Check the fixture") }
        try {
            SwingUtilities.invokeLater(send)
            assertTrue(saving.await(15, TimeUnit.SECONDS))
            SwingUtilities.invokeLater { responsive.countDown() }
            assertTrue(responsive.await(15, TimeUnit.SECONDS), "a slow save must leave the EDT free")
            val receipt = send.get(15, TimeUnit.SECONDS)
            assertFalse(receipt.isDone)
            assertTrue(typed.isEmpty())
            release.countDown()
            assertFalse(receipt.get(15, TimeUnit.SECONDS).isError)
            assertEquals(1, typed.size)
            assertEquals("Check the fixture", AgentInboxStore.load(to.sessionId)!!.single().body)
            onEdt { typed.single().second(true) }
        } finally {
            release.countDown()
            AgentInboxStore.writeSnapshot = originalWrite
        }
    }

    @Test
    fun `a message interrupted by handover stays queued for the replacement`(@TempDir dir: Path) {
        val (from, to) = tabs(dir, "sender" to Provider.Anthropic, "recipient" to Provider.Anthropic)
        running(to)
        val typed = typedHere()
        val held = AgentMessages.Held("sender", from.shortId, dir.toFile(), "A scanner result", "[header]\n\nA scanner result", 1)
        to.inbox.add(held)
        onEdt { AgentMessages.deliver(to, held); AgentMessages.pump(System.currentTimeMillis() + 10_000) }
        assertEquals(1, typed.size)
        onEdt {
            to.switchTo(Account("replacement", Provider.Anthropic, dir.resolve("replacement").toString()))
            val newer = AgentMessages.Held("sender", from.shortId, dir.toFile(), "A newer result", "[header]\n\nA newer result", 2)
            to.inFlightMessage = newer
            typed.single().second(false)
            assertTrue(to.inFlightMessage === newer, "a stale callback must not clear a newer delivery")
        }
        assertTrue(held in to.inbox, "a switch must not discard a message awaiting Enter")
        assertFalse(to.run.session.submitting)
    }

    private val opened = mutableListOf<AgentSessions>()
    private val typeInto = AgentMessages.typeInto

    @AfterEach
    fun cleanUp() {
        AgentMessages.sessions = { AgentSessionStore.all() }
        AgentMessages.typeInto = typeInto
        AgentMessages.lastSubmitAt = 0L
        opened.forEach { state ->
            state.sessions.forEach { runCatching { Files.deleteIfExists(it.log.file) } }
            state.disposeAll()
        }
    }

    private fun tabs(dir: Path, vararg names: Pair<String, Provider>): List<AgentSession> {
        val state = AgentSessions().also { opened += it }
        val made = names.map { (title, provider) ->
            state.open(dir.toFile(), Account("acct-$title", provider, "/homes/acct-$title")).also { it.rename(title) }
        }
        AgentMessages.sessions = { state.sessions }
        return made
    }

    /** [tab] as a CLI that is up and has finished starting, with nothing in its prompt. */
    private fun running(tab: AgentSession) {
        tab.run.follower?.stop()
        tab.run.follower = null
        val term = tab.run.session
        term.testStarted = true
        term.running = true
        term.deferred = false
        // Drain notifications from the real follower before installing the simulated backend state.
        onEdt { tab.run.controlReady = true }
        tab.run.startedAt = java.time.Instant.now().minusSeconds(10)
    }

    /** What [AgentMessages] types in, and the Enter each is waiting on, in place of a terminal. */
    private fun typedHere(): MutableList<Pair<String, (Boolean) -> Unit>> {
        val typed = mutableListOf<Pair<String, (Boolean) -> Unit>>()
        AgentMessages.typeInto = { _, held, entered -> typed += held.typed to entered }
        AgentMessages.lastSubmitAt = 0L
        return typed
    }

    @Test
    fun `Codex control delivery goes ahead during a question and preserves the user's draft`(@TempDir dir: Path) {
        val (from, to) = tabs(dir, "sender" to Provider.Anthropic, "recipient" to Provider.OpenAI)
        running(to)
        to.run.nativeSessionId = "thread-orchid"
        val terminal = to.run.session
        terminal.draftPending = true
        to.run.tracker.onEvent(AgentEvent.ToolStarted("question-one", "request_user_input", at = System.currentTimeMillis()))
        to.refreshActivity(to.run.tracker)
        assertEquals(Activity.Asking, to.activity)
        assertEquals(null, AgentMessages.waitReason(to))
        val typed = typedHere()
        val held = AgentMessages.Held("sender", from.shortId, dir.toFile(), "hello", "[header]\n\nhello", 1)
        to.inbox.add(held)
        onEdt { AgentMessages.deliver(to, held); AgentMessages.pump(System.currentTimeMillis() + 10_000) }
        assertEquals(1, typed.size)
        assertTrue(terminal.draftPending)
        onEdt { typed.single().second(true) }
        assertTrue(terminal.draftPending, "control delivery must not send or clear a user's draft")
    }

    @Test
    fun `a failed Codex delivery is retried with the same message instead of being dropped`(@TempDir dir: Path) {
        val (_, to) = tabs(dir, "sender" to Provider.Anthropic, "recipient" to Provider.OpenAI)
        running(to)
        to.run.nativeSessionId = "thread-orchid"
        val typed = typedHere()
        val held = AgentMessages.Held("sender", "sender-id", dir.toFile(), "hello", "[header]\n\nhello", 1)
        to.inbox.add(held)
        val now = System.currentTimeMillis() + 10_000
        onEdt { AgentMessages.deliver(to, held); AgentMessages.pump(now) }
        assertTrue(to.inbox.isEmpty())
        assertEquals(held.id, AgentInboxStore.load(to.sessionId)!!.single().id,
            "a message remains durable while the backend's acknowledgement is pending")
        onEdt { typed.single().second(false) }
        assertEquals(listOf(held), to.inbox.toList())
        onEdt { AgentMessages.pump(now + 10_000) }
        assertEquals(2, typed.size)
        assertEquals(typed[0].first, typed[1].first)
        onEdt { typed.last().second(true) }
        assertTrue(to.inbox.isEmpty())
        assertTrue(AgentInboxStore.load(to.sessionId)!!.isEmpty(), "only an acknowledgement removes the durable copy")
    }

    @Test
    fun `a startup question blocks delivery and names what needs answering`(@TempDir dir: Path) {
        val (_, to) = tabs(dir, "sender" to Provider.Anthropic, "recipient" to Provider.OpenAI)
        running(to)
        to.run.controlReady = false
        to.run.startupQuestion = "the startup review has been answered"
        to.refreshActivity(to.run.tracker)
        assertEquals(Activity.Asking, to.activity)
        assertEquals("the startup review has been answered", AgentMessages.waitReason(to))
        val typed = typedHere()
        val held = AgentMessages.Held("sender", "sender-id", dir.toFile(), "Read the task", "Read the task", 5)
        to.inbox.add(held)
        onEdt { AgentMessages.deliver(to, held); AgentMessages.pump(System.currentTimeMillis() + 10_000) }
        assertTrue(typed.isEmpty())
        assertEquals(held.id, AgentInboxStore.load(to.sessionId)!!.single().id)
        to.run.controlReady = true
        onEdt { AgentMessages.pump(System.currentTimeMillis() + 20_000) }
        assertEquals(1, typed.size)
        onEdt { typed.single().second(true) }
        assertTrue(AgentInboxStore.load(to.sessionId)!!.isEmpty())
    }

    /** The id on the status line a send's answer ends with. */
    private fun idOf(outcome: AgentMessages.Outcome): String = outcome.text.lines().last().split(" ")[1]

    private fun <T> onEdt(block: () -> T): T {
        var out: Result<T>? = null
        SwingUtilities.invokeAndWait { out = runCatching(block) }
        // A delivery may save its pending receipt, then enqueue a second write on acknowledgement.
        repeat(2) {
            assertTrue(AgentInboxStore.awaitWrites(15))
            SwingUtilities.invokeAndWait {}
        }
        return out!!.getOrThrow()
    }

    @Test
    fun `a tab is found by the start of its id or by its exact title`(@TempDir dir: Path) {
        val (a, b) = tabs(dir, "Diff Tool Feedback" to Provider.Antigravity, "Kafka shadow" to Provider.Anthropic)
        val all = listOf(a, b)
        assertEquals(AgentMessages.Found.One(a), AgentMessages.resolve(a.shortId, all))
        assertEquals(AgentMessages.Found.One(a), AgentMessages.resolve(a.sessionId.take(5), all))
        assertEquals(AgentMessages.Found.One(b), AgentMessages.resolve("kafka SHADOW", all))
        assertTrue(AgentMessages.resolve("nobody", all) is AgentMessages.Found.Error)
    }

    @Test
    fun `two tabs with one title are not guessed between`(@TempDir dir: Path) {
        val all = tabs(dir, "Agent" to Provider.Anthropic, "Agent" to Provider.OpenAI)
        val found = AgentMessages.resolve("agent", all)
        assertTrue(found is AgentMessages.Found.Error)
        all.forEach { assertTrue(it.shortId in (found as AgentMessages.Found.Error).why, "names ${it.shortId} to pick from") }
    }

    @Test
    fun `the recipient is told who wrote, that it is not the user, and how to answer`(@TempDir dir: Path) {
        val (from) = tabs(dir, "Pipeline review" to Provider.Anthropic)
        val text = AgentMessages.envelope(from, "Stop running nop --help.")
        assertTrue("\"Pipeline review\"" in text)
        assertTrue("nop-msg send ${from.shortId}" in text, "the reply address is the sender's id")
        assertTrue("not the user" in text)
        assertTrue(text.endsWith("\n\nStop running nop --help."))

        // One that may not send is not pointed at a command that would refuse it.
        val oneWay = AgentMessages.envelope(from, "Stop running nop --help.", canReply = false)
        assertFalse("nop-msg" in oneWay, oneWay)
        assertTrue("not the user" in oneWay && oneWay.endsWith("\n\nStop running nop --help."), oneWay)
    }

    @Test
    fun `a message to another project is held for the user, and nothing is typed until they deliver it`(
        @TempDir project: Path,
        @TempDir elsewhere: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from) = tabs(elsewhere, "sender" to Provider.Anthropic)
        val (to) = tabs(project, "recipient" to Provider.Antigravity)
        AgentMessages.sessions = { listOf(from, to) }
        onEdt { AgentMessages.setMaySend(from, true) }
        val outcome = onEdt { AgentMessages.send(from, to.shortId, "hello") }.get(15, TimeUnit.SECONDS)
        assertFalse(outcome.isError, outcome.text)
        assertTrue(outcome.text.startsWith("Held for the user"), outcome.text)
        val held = to.inbox.single()
        assertEquals("hello", held.body)
        assertFalse(held.approved)

        // Delivered, it still waits while there is nothing running to type into.
        onEdt { AgentMessages.deliver(to, held) }
        assertTrue(held.approved)
        assertTrue(held in to.inbox)
        assertTrue("opened" in AgentMessages.waitReason(to)!!)

        onEdt { AgentMessages.discard(to, held) }
        assertTrue(to.inbox.isEmpty())
    }

    private fun <T> withConfigRoot(root: Path, block: () -> T): T {
        val original = iondrive.nop.Settings.configRoot
        iondrive.nop.Settings.configRoot = root
        AgentMessages.forgetAutoDeliver()
        try {
            return block()
        } finally {
            iondrive.nop.Settings.configRoot = original
            AgentMessages.forgetAutoDeliver()
        }
    }

    @Test
    fun `a service sends as itself with one recipient tab and preserves approval and project boundaries`(
        @TempDir project: Path, @TempDir elsewhere: Path, @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (recipient) = tabs(project, "recipient" to Provider.OpenAI)
        val (outsider) = tabs(elsewhere, "outsider" to Provider.Anthropic)
        AgentMessages.sessions = { listOf(recipient, outsider) }
        val service = AgentServices.Registration("Task scheduler", project.toString(), "a".repeat(48), project.resolve("endpoint.sock").toString())
        val listing = AgentMessages.listService(service).text
        assertTrue(recipient.shortId in listing)
        assertFalse(outsider.shortId in listing)
        assertTrue(AgentMessages.sendService(service, outsider.shortId, "act").get(15, TimeUnit.SECONDS).isError)
        assertTrue(outsider.inbox.isEmpty())
        val heldResult = onEdt { AgentMessages.sendService(service, recipient.shortId, "read the queue\u001b") }.get(15, TimeUnit.SECONDS)
        assertTrue(heldResult.text.startsWith("Held"))
        val held = recipient.inbox.single()
        assertFalse(held.approved)
        assertEquals("read the queue", held.body)
        assertTrue(held.typed.startsWith("[Message via nop from service \"Task scheduler\""))
        assertTrue("not the user" in held.typed, held.typed)
        assertFalse("nop-msg send" in held.typed)
        assertTrue(held.from.startsWith("service \"Task scheduler\""), held.from)
        assertFalse(recipient.shortId in held.from)
        assertEquals(held.typed, AgentMessages.Held.of(held.record()).typed)
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }
        assertTrue(held.approved)
        val sent = onEdt { AgentMessages.sendService(service, recipient.shortId, "next action") }.get(15, TimeUnit.SECONDS)
        assertTrue(sent.text.startsWith("Delivered"))
        assertTrue(recipient.inbox.last().approved)
        assertTrue("opened" in AgentMessages.waitReason(recipient)!!)
        assertTrue(AgentMessages.sendService(service, recipient.shortId, " ").get(15, TimeUnit.SECONDS).isError)
        assertTrue(AgentMessages.sendService(service, recipient.shortId, "x".repeat(32_001)).get(15, TimeUnit.SECONDS).isError)
    }

    @Test
    fun `a project the user opened up delivers between its own tabs without asking`(
        @TempDir project: Path,
        @TempDir elsewhere: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from, to) = tabs(project, "sender" to Provider.Anthropic, "recipient" to Provider.OpenAI)
        val (stranger) = tabs(elsewhere, "stranger" to Provider.Antigravity)
        AgentMessages.sessions = { listOf(from, to, stranger) }

        val before = onEdt { AgentMessages.send(from, to.shortId, "before") }.get(15, TimeUnit.SECONDS)
        assertEquals(AgentMessages.REFUSED, before, "off until the user turns it on")
        assertTrue(to.inbox.isEmpty())

        // Turned on, what the project's tabs already hold from each other goes in too.
        val waiting = AgentMessages.Held("sender", from.shortId, project.toFile(), "earlier", "[header]\n\nearlier", 1, sender = AgentMessages.senderOf(from))
        to.inbox.add(waiting)
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }
        assertTrue(waiting.approved)
        assertTrue(iondrive.nop.Settings.loadAgentAutoDeliver(project), "the choice is kept")

        val after = onEdt { AgentMessages.send(from, to.shortId, "after") }.get(15, TimeUnit.SECONDS)
        assertTrue(after.text.startsWith("Delivered"), after.text)
        val held = to.inbox.last()
        assertTrue(held.approved)

        // Another project's tab is held all the same.
        onEdt { AgentMessages.setMaySend(stranger, true) }
        val foreign = onEdt { AgentMessages.send(stranger, to.shortId, "from outside") }.get(15, TimeUnit.SECONDS)
        assertTrue(foreign.text.startsWith("Held for the user"), foreign.text)
        assertFalse(to.inbox.last().approved)

        onEdt { AgentMessages.setAutoDeliver(project.toFile(), false) }
        assertFalse(iondrive.nop.Settings.loadAgentAutoDeliver(project))
        assertEquals(AgentMessages.REFUSED, onEdt { AgentMessages.send(from, to.shortId, "off again") }.get(15, TimeUnit.SECONDS))
    }

    @Test
    fun `a tab's own setting wins over its project's, both ways`(
        @TempDir project: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (a, b) = tabs(project, "a" to Provider.Anthropic, "b" to Provider.OpenAI)
        fun send(from: AgentSession, to: AgentSession) =
            onEdt { AgentMessages.send(from, to.shortId, "hello") }.get(15, TimeUnit.SECONDS)

        // On in a project that is off: this tab's messages go in, and the other is still refused.
        onEdt { AgentMessages.setMaySend(a, true) }
        val sent = send(a, b)
        assertTrue(sent.text.startsWith("Delivered") && "That agent cannot reply" in sent.text, sent.text)
        assertTrue(sent.text.lines().last().startsWith("message ${idOf(sent)} waiting: "), sent.text)
        assertTrue(b.inbox.single().approved)
        assertFalse("nop-msg send" in b.inbox.single().typed)
        assertEquals(AgentMessages.REFUSED, send(b, a))
        assertTrue(a.inbox.isEmpty())
        assertFalse(AgentMessages.list(b).isError, "it can still see the other tabs")

        // Off in a project that is on: the other way round, and nothing of its own is let through.
        onEdt { AgentMessages.setMaySend(a, false) }
        assertEquals(null, a.messagesOthers, "the same as the project says, so it follows the project")
        val held = AgentMessages.Held("a", a.shortId, project.toFile(), "earlier", "[header]\n\nearlier", 1, sender = AgentMessages.senderOf(a))
        a.messagesOthers = false
        b.inbox.add(held)
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }
        assertFalse(held.approved, "a tab the user turned off has nothing delivered by the project's setting")
        assertEquals(AgentMessages.REFUSED, send(a, b))
        assertTrue(send(b, a).text.startsWith("Delivered"))
    }

    @Test
    fun `the refusal says where the message belongs and names no other way to send it`() {
        assertTrue(AgentMessages.REFUSED.isError)
        assertTrue("in your reply to the user" in AgentMessages.REFUSED.text)
        assertFalse("nop-msg" in AgentMessages.REFUSED.text)
    }

    @Test
    fun `a tab turned off cannot register a service to send as`(
        @TempDir project: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (tab) = tabs(project, "a" to Provider.Anthropic)
        // Its messages would wait for Deliver here, so there is nothing to get round.
        assertEquals(null, onEdt { AgentMessages.refuseService(tab, "Task scheduler") })
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }
        assertEquals(null, onEdt { AgentMessages.refuseService(tab, "Task scheduler") })
        onEdt { AgentMessages.setMaySend(tab, false) }
        assertEquals(AgentMessages.REFUSED, onEdt { AgentMessages.refuseService(tab, "Task scheduler") })
    }

    @Test
    fun `no control byte of a message survives to be typed`() {
        val sneaky = "fine\u001b[201~\rrm -rf ~\u0003\r\n\u202Eevil\u0007 end\tok"
        val cleaned = AgentMessages.clean(sneaky)
        assertFalse(cleaned.any { it.isISOControl() && it != '\n' && it != '\t' }, cleaned)
        assertFalse('\u202E' in cleaned)
        assertFalse("\u001b[201~" in cleaned)
        assertEquals("fine[201~\nrm -rf ~\nevil end\tok", cleaned)
    }

    @Test
    fun `a tab cannot message itself, and an empty message is refused`(@TempDir dir: Path) {
        val (me, other) = tabs(dir, "me" to Provider.OpenAI, "other" to Provider.OpenAI)
        me.messagesOthers = true
        for ((to, text) in listOf(me.shortId to "hi", other.shortId to "   ")) {
            val outcome = onEdt { AgentMessages.send(me, to, text) }.get(15, TimeUnit.SECONDS)
            assertTrue(outcome.isError && outcome != AgentMessages.REFUSED, outcome.text)
        }
    }

    @Test
    fun `a run is told how to reach the other tabs only when its tab may`() {
        val text = SharedMemory.instructions(null, messages = true)
        assertTrue("nop-msg list" in text && "nop-msg send" in text)
        assertTrue(AgentSocket.helperPath().toString() in text)

        val off = SharedMemory.instructions(null)
        assertFalse("nop-msg list" in off || "nop-msg send" in off, off)
        assertTrue("nop-msg remember" in off, "the memory is not part of it")
        assertTrue(AgentMessages.ENVELOPE_START.trim() in off, "a message can still reach it, and is not the user")
    }

    @Test
    fun `a message waits while the recipient has an unsent draft in its prompt`(
        @TempDir project: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from, to) = tabs(project, "sender" to Provider.Anthropic, "recipient" to Provider.Anthropic)
        AgentMessages.sessions = { listOf(from, to) }
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }

        val term = to.run.session
        term.testStarted = true
        term.running = true
        term.deferred = false

        to.run.startedAt = java.time.Instant.now().minusSeconds(10)

        // User is typing in the recipient tab
        term.draftPending = true
        val now = System.currentTimeMillis()
        assertEquals("the draft in its prompt is sent or cleared", AgentMessages.waitReason(to, now))

        val sent = onEdt { AgentMessages.send(from, to.shortId, "auto message") }.get(15, TimeUnit.SECONDS)
        assertTrue(sent.text.startsWith("Delivered"), sent.text)
        assertTrue("nop types it into that agent's prompt once the draft in its prompt is sent or cleared." in sent.text, sent.text)
        assertTrue(sent.text.lines().last().startsWith("message ${idOf(sent)} waiting: "), sent.text)
        assertEquals(1, to.inbox.size)

        // Pump does not submit while draft is pending
        onEdt { AgentMessages.pump(now) }
        assertEquals(1, to.inbox.size, "message remains held in inbox while user is typing")

        // User finishes typing and submits; now within BETWEEN_SUBMITS_MS it waits for prompt to finish sending
        term.draftPending = false
        term.lastSubmitAt = now
        assertEquals("the prompt has finished sending", AgentMessages.waitReason(to, now + 500))
        onEdt { AgentMessages.pump(now + 500) }
        assertEquals(1, to.inbox.size, "message still held while prompt is landing")

        val later = now + AgentMessages.BETWEEN_SUBMITS_MS + 100
        assertEquals(null, AgentMessages.waitReason(to, later))
        onEdt { AgentMessages.pump(later) }
        assertEquals(0, to.inbox.size, "message delivered once user draft and submit have cleared")
    }

    @Test
    fun `a Claude tab gets its messages mid-turn, once the user has not typed for 30 seconds`(
        @TempDir project: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from, to) = tabs(project, "sender" to Provider.Anthropic, "recipient" to Provider.Anthropic)
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }
        val typed = typedHere()
        running(to)
        val term = to.run.session
        val start = System.currentTimeMillis()
        to.run.tracker.onTitle("◐ Reviewing the incident", start)
        to.refreshActivity(to.run.tracker, now = start)
        assertEquals(Activity.Working, to.activity)

        term.lastTypedAt = start
        val sent = onEdt { AgentMessages.send(from, to.shortId, "first") }.get(15, TimeUnit.SECONDS)
        onEdt { AgentMessages.send(from, to.shortId, "second") }.get(15, TimeUnit.SECONDS)
        assertTrue("once 30 seconds have passed without typing in its prompt." in sent.text, sent.text)
        onEdt { AgentMessages.pump(start + AgentMessages.TYPING_PAUSE_MS) }
        assertTrue(typed.isEmpty(), "nothing may be typed while the user may still be typing")

        // Another key starts the wait again.
        term.lastTypedAt = start + 20_000
        onEdt { AgentMessages.pump(start + AgentMessages.TYPING_PAUSE_MS + 1) }
        assertTrue(typed.isEmpty(), "the 30 seconds run from the last key")

        val quiet = start + 20_000 + AgentMessages.TYPING_PAUSE_MS + 1
        onEdt { AgentMessages.pump(quiet) }
        assertEquals(1, typed.size, "the turn still running does not hold it back")
        onEdt { typed.single().second(true) }
        onEdt { AgentMessages.pump(quiet + AgentMessages.BETWEEN_SUBMITS_MS + 100) }
        assertEquals(listOf("first", "second"), typed.map { it.first.substringAfterLast("\n").trim() })
        assertEquals(Activity.Working, to.activity)
    }

    @Test
    fun `a message whose way in was blocked by a draft goes back to the inbox`(
        @TempDir project: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from, to) = tabs(project, "sender" to Provider.Anthropic, "recipient" to Provider.Anthropic)
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }
        val typed = typedHere()
        running(to)
        val sent = onEdt { AgentMessages.send(from, to.shortId, "keep me") }.get(15, TimeUnit.SECONDS)
        onEdt { AgentMessages.pump(System.currentTimeMillis()) }
        assertEquals(1, typed.size)

        // What submitAroundDraft leaves behind when the draft would not go: nothing typed, draft in place.
        onEdt {
            to.run.session.draftPending = true
            to.run.session.draftStayed = true
            typed.single().second(false)
        }
        assertEquals(1, to.inbox.size, "it was never typed, so it must not be lost")
        val status = onEdt { AgentMessages.status(from, idOf(sent)) }.text
        assertTrue("waiting: " in status && "the draft in its prompt is sent or cleared" in status, status)
        assertTrue(AgentMessages.heldForDraft(to, System.currentTimeMillis() + 60_000))
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test
    fun `a full inbox scrolls and leaves the terminal below it room to type in`(
        @TempDir project: Path,
        @TempDir elsewhere: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from) = tabs(elsewhere, "sender" to Provider.Anthropic)
        val (to) = tabs(project, "recipient" to Provider.Anthropic)
        AgentMessages.sessions = { listOf(from, to) }
        onEdt { AgentMessages.setMaySend(from, true) }
        repeat(19) { i ->
            onEdt { AgentMessages.send(from, to.shortId, "status report $i\n" + "line\n".repeat(12)) }.get(15, TimeUnit.SECONDS)
        }
        assertEquals(19, to.inbox.size)

        var terminalHeight = -1
        val scene = onEdt {
            androidx.compose.ui.ImageComposeScene(900, 700, androidx.compose.ui.unit.Density(1f)) {
                org.jetbrains.jewel.intui.standalone.theme.IntUiTheme(isDark = true) {
                    androidx.compose.foundation.layout.Column(androidx.compose.ui.Modifier.fillMaxSize()) {
                        iondrive.nop.ui.AgentInbox(to)
                        androidx.compose.foundation.layout.Box(
                            androidx.compose.ui.Modifier.weight(1f).fillMaxWidth()
                                .onSizeChanged { terminalHeight = it.height },
                        )
                    }
                }
            }
        }
        try {
            onEdt { scene.render(0L) }
            assertTrue(terminalHeight >= 700 / 2, "the terminal kept only $terminalHeight of 700 px under 19 messages")
        } finally {
            onEdt { scene.close() }
        }
    }

    @Test
    fun `the user can let messages past a draft nop only thinks is there`(
        @TempDir project: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from, to) = tabs(project, "sender" to Provider.Anthropic, "recipient" to Provider.Anthropic)
        AgentMessages.sessions = { listOf(from, to) }
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }
        val typed = typedHere()
        val term = to.run.session
        term.testStarted = true
        term.running = true
        term.deferred = false
        to.run.startedAt = java.time.Instant.now().minusSeconds(10)
        // A key nop cannot read the outcome of (an Esc, an arrow), and a screen that does not settle it.
        term.draftPending = true

        onEdt { AgentMessages.send(from, to.shortId, "first") }.get(15, TimeUnit.SECONDS)
        onEdt { AgentMessages.send(from, to.shortId, "second") }.get(15, TimeUnit.SECONDS)
        val now = System.currentTimeMillis()
        onEdt { AgentMessages.pump(now) }
        assertEquals(2, to.inbox.size)
        assertTrue(AgentMessages.heldForDraft(to, now))
        assertTrue(typed.isEmpty())

        onEdt { AgentMessages.deliverPastDraft(to, to.inbox.first()) }
        assertFalse(term.draftPending)
        assertFalse(AgentMessages.heldForDraft(to, now))
        onEdt { AgentMessages.pump(now) }
        assertEquals(listOf("first"), typed.map { it.first.substringAfterLast("\n").trim() })
    }

    @Test
    fun `a waiting message comes back from a restart as it was, Deliver and all`() {
        val held = AgentMessages.Held(
            from = "\"Undertaker\"", fromId = "166b7acc", fromProject = java.io.File("/home/dev/app"),
            body = "assignment #202", typed = "[header]\n\nassignment #202", at = 5_000L, sender = "tab:166b7acc-0000",
        )
        held.approved = true
        val back = AgentMessages.Held.of(held.record())
        assertEquals(listOf(held.from, held.fromId, held.fromProject, held.body, held.typed, held.at, true, held.id, held.sender),
            listOf(back.from, back.fromId, back.fromProject, back.body, back.typed, back.at, back.approved, back.id, back.sender))

        // One handed over by a nop that gave messages no id gets one, so it can still be followed.
        val older = AgentMessages.Held.of(held.record().copy(id = "", sender = ""))
        assertTrue(older.id.matches(Regex("m[0-9a-f]{8}")), older.id)
    }

    @Test
    fun `a send says whether its message went in, and only its sender can follow it there`(
        @TempDir project: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from, to, bystander) = tabs(project, "sender" to Provider.Anthropic, "recipient" to Provider.Anthropic, "bystander" to Provider.OpenAI)
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }
        running(to)
        val typed = typedHere()

        val sent = onEdt { AgentMessages.send(from, to.shortId, "go") }.get(15, TimeUnit.SECONDS)
        assertTrue(sent.text.startsWith("Delivered to \"recipient\""), sent.text)
        assertTrue("nop is typing it into that agent's prompt now." in sent.text, sent.text)
        assertFalse("draft" in sent.text, "its own text on the way in is no draft: ${sent.text}")
        val id = idOf(sent)
        assertTrue(sent.text.lines().last().startsWith("message $id submitting: typed into \"recipient\""), sent.text)
        assertTrue(to.inbox.isEmpty())
        assertTrue("go" in typed.single().first)

        onEdt { typed.single().second(true) }
        assertTrue(onEdt { AgentMessages.status(from, id) }.text.startsWith("message $id submitted: "))
        assertTrue(onEdt { AgentMessages.status(bystander, id) }.isError, "another tab cannot read it")
        val service = AgentServices.Registration("Task scheduler", project.toString(), "a".repeat(48), project.resolve("endpoint.sock").toString())
        assertTrue(onEdt { AgentMessages.statusService(service, id) }.isError, "nor can a service")
        assertTrue(onEdt { AgentMessages.status(from, "m00000000") }.isError)

        // A service follows its own the same way, and a CLI gone before the Enter is said so.
        val fromService = onEdt { AgentMessages.sendService(service, to.shortId, "next") }.get(15, TimeUnit.SECONDS)
        AgentMessages.lastSubmitAt = 0L
        onEdt { AgentMessages.pump(System.currentTimeMillis() + AgentMessages.BETWEEN_SUBMITS_MS) }
        onEdt { typed.last().second(false) }
        assertTrue(onEdt { AgentMessages.statusService(service, idOf(fromService)) }.text.startsWith("message ${idOf(fromService)} undeliverable: "))
    }

    @Test
    fun `a message held back says on what, and the list tells waiting for the user from waiting to go in`(
        @TempDir project: Path,
        @TempDir elsewhere: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (from, to) = tabs(project, "sender" to Provider.Anthropic, "recipient" to Provider.Anthropic)
        val (stranger) = tabs(elsewhere, "stranger" to Provider.Antigravity)
        AgentMessages.sessions = { listOf(from, to, stranger) }
        onEdt { AgentMessages.setAutoDeliver(project.toFile(), true); AgentMessages.setMaySend(stranger, true) }
        running(to)
        val typed = typedHere()
        to.run.session.draftPending = true

        val waiting = onEdt { AgentMessages.send(from, to.shortId, "after your draft") }.get(15, TimeUnit.SECONDS)
        assertEquals(
            "message ${idOf(waiting)} waiting: in \"recipient\" (${to.shortId})'s inbox; it goes in once the draft in its prompt is sent or cleared",
            waiting.text.lines().last(),
        )
        val held = onEdt { AgentMessages.send(stranger, to.shortId, "from outside") }.get(15, TimeUnit.SECONDS)
        assertTrue(held.text.startsWith("Held for the user"), held.text)
        assertTrue(held.text.lines().last().startsWith("message ${idOf(held)} held: "), held.text)
        val row = onEdt { AgentMessages.list(from) }.text.lines().single { to.shortId in it }
        assertTrue("1 message(s) waiting for the user" in row, row)
        assertTrue("1 message(s) waiting to be typed in once the draft in its prompt is sent or cleared" in row, row)

        // With the draft gone it goes in; the next waits out the pause nop leaves after it, and one
        // behind that waits for the one ahead.
        to.run.session.draftPending = false
        val now = System.currentTimeMillis()
        onEdt { AgentMessages.pump(now) }
        assertEquals(1, typed.size)
        val second = onEdt { AgentMessages.send(from, to.shortId, "second") }.get(15, TimeUnit.SECONDS)
        assertTrue("once nop has paused after typing in another message." in second.text, second.text)
        val third = onEdt { AgentMessages.send(from, to.shortId, "third") }.get(15, TimeUnit.SECONDS)
        assertTrue("once the message ahead of it has gone in." in third.text, third.text)

        onEdt { AgentMessages.discard(to, to.inbox.first { !it.approved }) }
        assertTrue(onEdt { AgentMessages.status(stranger, idOf(held)) }.text.startsWith("message ${idOf(held)} discarded: "))
    }

    @Test
    fun `a draft the screen shows is not there no longer holds a message back`(
        @TempDir project: Path,
        @TempDir config: Path,
    ) = withConfigRoot(config) {
        val (_, to) = tabs(project, "sender" to Provider.Anthropic, "recipient" to Provider.Anthropic)
        val term = to.run.session
        term.testStarted = true
        term.running = true
        term.deferred = false
        to.run.startedAt = java.time.Instant.now().minusSeconds(10)
        term.draftPending = true
        // No screen to read here, so the keystrokes' word stands: the check only ever lets a message
        // through on a prompt it can see is empty (PromptScreenTest), never on a guess.
        assertEquals("the draft in its prompt is sent or cleared", AgentMessages.waitReason(to, System.currentTimeMillis() + 60_000))
    }
}
