package iondrive.nop.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import iondrive.nop.Log
import iondrive.nop.Settings
import iondrive.nop.agent.transcript.AntigravityTailer
import iondrive.nop.agent.transcript.ClaudeTailer
import iondrive.nop.agent.transcript.CodexTailer
import iondrive.nop.agent.transcript.LiveTranscripts
import iondrive.nop.agent.transcript.PiTailer
import iondrive.nop.agent.transcript.RunContext
import iondrive.nop.agent.transcript.TranscriptFollower
import iondrive.nop.ipc.Handover
import iondrive.nop.ipc.SingleInstance
import iondrive.nop.terminal.Adopted
import iondrive.nop.terminal.PtyHandoff
import iondrive.nop.terminal.TerminalSession
import iondrive.nop.terminal.CodexReplyHighlights
import iondrive.nop.ui.TerminalTab
import java.awt.Color
import java.awt.GraphicsEnvironment
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import javax.swing.SwingUtilities

/** Why a run stopped. Only [Exited] is the user simply quitting the TUI. */
enum class EndReason { Exited, Quota, Switched, Killed }

/**
 * A handover nop made on its own, once it has been made: who ran out, who took over, and what the
 * vendor called the wall. Shown once and dismissed — see [AgentSession.autoHandover].
 */
data class AutoHandover(val from: String, val to: String, val kind: String)

/**
 * A wall this session is waiting out so it can tell the CLI to carry on, for the session bar to say
 * so. [resumeAt] is when nop next checks, which is the reset when anything said when that is.
 */
/**
 * A handover the user has chosen but not yet sent: the prompt the incoming CLI will be started with,
 * shown for editing first, and the summary path that prompt names. See [AgentSession.handoverDraft].
 */
data class HandoverDraft(
    val target: Account,
    val path: Path,
    val prompt: String,
    /** Whether [target] carries on in a private session. See [PrivateRun]. */
    val isPrivate: Boolean = false,
    /** Whether the tab may message others from here on, or null to leave that as it is. See [AgentMessages.maySend]. */
    val messages: Boolean? = null,
)

data class ResumeWait(val account: String, val kind: String, val resumeAt: Instant, val resetKnown: Boolean)

/** A usage limit the CLI is sitting at, and when it lifts if that is known. See [AgentSession.quotaNotice]. */
data class QuotaNotice(val hit: QuotaHit, val resetAt: Instant?)

/**
 * One run of one account's CLI inside a session: the argv and environment it was started with, the
 * PTY behind it, and the native session id its transcript is filed under.
 *
 * A run is not a session. Handing the work from Claude to Codex ends one run and starts another
 * inside the same [AgentSession], which is what keeps one event log, one history entry and one tab
 * across a provider switch.
 */
class AgentRun(
    val account: Account,
    val command: AgentCommand,
    val session: TerminalSession,
    /** Set when this run was started from a handoff summary rather than from scratch. */
    val seededFromHandoff: Boolean,
    /**
     * What this run's CLI has said about whether it is working — see [ActivityTracker]. Per run,
     * because a title or an open tool call belongs to the CLI that wrote it: a question the last
     * provider was asking is not one the next is.
     */
    internal val tracker: ActivityTracker = ActivityTracker(),
    /**
     * True when this run resumes a conversation whose transcript is not on disk, not even after
     * asking the [Backup] for it. The CLI will say it has no such conversation and exit, and resuming
     * again would do the same; nop's own log still has the session, which is what the post-exit panel
     * offers to carry on from instead.
     */
    val conversationMissing: Boolean = false,
    /**
     * When nop started this run. What the CLI filed before it — the wall that ended the last run,
     * replayed by a resume — is history rather than something the vendor is saying now; see
     * [QuotaEcho.judge]. A run carried across a restart keeps the time the first nop started it.
     */
    var startedAt: Instant = Instant.now(),
) {
    internal val modelAuthorization = ModelAuthorization(account.model?.takeIf { it != DEFAULT_CHOICE }
        ?.let { ConversationModel(it, account.reasoning?.takeIf { r -> r != DEFAULT_CHOICE }) })

    internal var restoringModel = false
    /** True when this command resumes an existing session rather than starting a fresh one. */
    val isResume: Boolean get() = command.isResume

    /**
     * Whether a user prompt has been entered in this run. A resumed run starts false so opening
     * a past session to inspect it never triggers an auto-handover on old replayed quota walls.
     */
    @Volatile
    var userPromptSubmitted: Boolean = !isResume

    /**
     * The native session id, once it is known. Claude's is minted before the spawn; Codex's only
     * exists after its first rollout line, so the tailer fills this in when it finds it.
     *
     * Compose state rather than a plain `@Volatile`, and written from the tailer thread the way
     * [AgentSession.endedAt] is written from the watcher thread. Two things read it and both are
     * wrong a moment after the spawn without it: the post-exit panel, which can only offer to resume
     * a session the vendor has an id for, and the state file, whose row for a Codex session cannot
     * be written until the CLI has named it.
     */
    var nativeSessionId: String? by mutableStateOf(command.nativeSessionId)

    internal var controlReady: Boolean by mutableStateOf(command.env[CodexLaunch.SOCKET_ENV] == null)
    internal var startupQuestion: String? by mutableStateOf(null)
    internal var controlDeliveryError: String? by mutableStateOf(null)
    internal var startupPrompt: String? = null

    /**
     * The handover prompt the user has open and not yet sent or cancelled: [barDraft] from the
     * session bar, [exitDraft] from the post-exit panel. Held here rather than in those panels,
     * which leave the composition whenever another tab is in front and used to take a half-written
     * prompt with them. Per run, because a prompt names its run's provider and summary path.
     */
    var barDraft: HandoverDraft? by mutableStateOf(null)
    var exitDraft: HandoverDraft? by mutableStateOf(null)

    /** Why the run ended, set when it does. Null while it is still going. */
    @Volatile
    var endReason: EndReason? = null

    /** Follows this run's transcript. Null when the provider has no tailer nop can use. */
    var follower: TranscriptFollower? = null

    /**
     * The transcript the follower settled on, once it has found one.
     *
     * Kept because it is the other channel: what the CLI recorded, as against what it drew. Deciding
     * whether a limit phrase on the screen came from the vendor or from the agent's own output means
     * looking for it here — see [QuotaEcho].
     */
    @Volatile
    var transcriptPath: java.nio.file.Path? = null

    /** What the vendor said as it ran out, when that is why the run ended. */
    @Volatile
    var quota: QuotaHit? = null

    /**
     * When nop last chose to wait out a wall in this run rather than act on it. Null until it has.
     *
     * The wall stays on screen after the reset, and the CLI carrying on redraws it, so what the
     * re-armed watcher sees first is the wall already waited out. Only a refusal filed after this
     * is a new one — see [AgentSession.onQuotaWall].
     */
    @Volatile
    var waitedOutWallAt: Instant? = null
}

/**
 * One agent session in one project: a tab in the tool strip, the run currently in it, and the
 * account behind that run.
 *
 * The session outlives its runs. That is the whole point of it — "switch to Codex" kills the Claude
 * TUI and opens a Codex one in the same tab, carrying the same session id, so the history entry and
 * the event log both stay continuous across the switch rather than splitting into two unrelated
 * halves.
 *
 * Nothing here parses the terminal. The TUI is drawn by JediTerm exactly as it would be in a shell;
 * what nop knows about what happened inside it comes from the CLI's own transcript on disk, read by
 * a tailer on a separate channel that this session owns but never renders.
 */
class AgentSession(
    var projectDir: File,
    account: Account,
    seed: String? = null,
    resumeId: String? = null,
    /**
     * nop's own id for the session, distinct from any provider's. Names the event log file.
     *
     * Given rather than minted when a tab is being put back from the state file: the log the session
     * already has is the one it should carry on writing, so a restart continues one piece of work
     * rather than starting a second session that happens to resume the same conversation.
     */
    val sessionId: String = UUID.randomUUID().toString(),
    /** What the tab was called when it was written down. Null for a session nobody has named yet. */
    restoredTitle: String? = null,
    /** Whether [restoredTitle] is a name the user typed. See [titleIsUsers]. */
    titleByUser: Boolean = false,
    /**
     * Where the repository stood when this session began — HEAD's sha at the moment the tab was
     * opened, or null for a session nop cannot place (no repository, or a tab restored from a state
     * file written before this was recorded).
     *
     * It is what the Diff tab's "session" base means: everything this agent has done, whether or
     * not it has committed any of it. Recorded once and never moved, which is the whole point —
     * a base that followed HEAD would empty the panel at the first commit, which is the moment the
     * user most wants to see what changed.
     */
    val baselineSha: String? = null,
    /**
     * Who the work goes to when the account running it says it will not continue, or null for
     * nobody — which leaves the choice on screen, where it has always been.
     *
     * A question asked at the wall rather than an answer captured at the start, because the
     * settings dialog is reachable the whole time a session is running: an account nominated ten
     * minutes into a session is the one the session should use.
     */
    var handoverTarget: (Account) -> Account? = { _ -> null },
    /**
     * Whether the poller's last reading agrees that [account] has run out — true when it does,
     * false when it says there is quota left, null when it cannot say. See
     * [UsageReading.looksSpent], which is where the reasoning for this lives.
     *
     * It is here to be allowed to say no. Everything else about a quota wall is inferred from text
     * on a screen the agent itself is writing to, and that is not evidence about an account.
     */
    var hasRunOut: (Account) -> Boolean? = { _ -> null },
    /**
     * When [account] can be served again, going by the poller's last reading, or null when it does
     * not say. See [UsageReading.spentUntil], and [onQuotaWall] for what a reset close at hand
     * changes.
     */
    var spentUntil: (Account) -> Instant? = { _ -> null },
    /**
     * Whether [account] waits out its wall and is then told to resume, rather than handing over or
     * ending the run. Asked at the wall for the same reason as [handoverTarget].
     */
    var resumesAfterReset: (Account) -> Boolean = { _ -> false },
    /**
     * What to do when the CLI in this tab quits of its own accord and cleanly — `/exit`, `quit`,
     * Ctrl-D at its prompt. Wired by [AgentSessions] to closing the tab.
     *
     * Quitting the CLI is how the user says the work in that tab is over, and a dead TUI left in
     * the strip made them say it twice: once to the agent and once to nop. Every other way a run
     * can end keeps its tab, because each of those leaves something on screen worth reading — a
     * wall and a crash both do, and the post-exit choices are the answer to them (see
     * [iondrive.nop.ui.AgentExitPanel]). A non-zero exit is a crash as far as this can tell, so it
     * is not this.
     */
    var onExited: (AgentSession) -> Unit = { },
    /**
     * The run the last nop handed over across a restart, still going, for this session to carry on
     * rather than start — see [handOff]. Null for every other session.
     */
    adoption: Pair<Handover.AgentRecord, Adopted>? = null,
    /**
     * Where a private session keeps everything, in memory and gone when its tab closes: it is never
     * saved, backed up, synced or messaged, and handed over only inside this tab. Null for an
     * ordinary one. The session closes it.
     */
    private val privateRun: PrivateRun? = null,
    /** Whether the user lets this tab message others. See [messagesOthers]. */
    messages: Boolean? = null,
) : TerminalTab {

    val isPrivate: Boolean get() = privateRun != null

    /** What a private session's agent has asked to have saved. Null for an ordinary one, which saves for itself. */
    val saveRequests: SaveRequests? get() = privateRun?.saves

    /** Whether nop itself is holding something in this tab for the user to answer. */
    val needsAnswer: Boolean get() = inbox.any { !it.approved } || saveRequests?.waiting.orEmpty().isNotEmpty()

    /**
     * What this tab's runs carry in their environment to prove to [AgentSocket] which tab they are.
     * One per tab, kept across handovers and reopens, so the id other agents reply to stays the same
     * however many runs the tab goes through. Declared ahead of [run], whose first run is started
     * while the rest of this class is still being built.
     */
    val agentTicket: String = adoption?.first?.ticket ?: AgentSocket.newTicket()

    /**
     * Whether the user lets this tab message others, or null while they have not chosen for it and it
     * follows its project's setting: see [AgentMessages.maySend]. The tab's rather than its run's, so a
     * handover to another account or CLI keeps it. Declared ahead of [run] as [agentTicket] is: the
     * first run is told how to message others only when it may.
     */
    var messagesOthers: Boolean? by mutableStateOf(messages)
        internal set

    /** The id other agents address this tab by: the start of [sessionId], which names its log files too. */
    val shortId: String get() = sessionId.take(8)

    val summary = ConversationSummaryState()

    /**
     * Messages other agents have sent this tab, waiting for the user to deliver or discard them —
     * see [AgentMessages]. Compose state: the tab's inbox and its mark in the strip are drawn from it.
     * Persisted before delivery, including a message in flight until its receipt is confirmed.
     */
    val inbox = androidx.compose.runtime.mutableStateListOf<AgentMessages.Held>().apply {
        (adoption?.first?.inbox ?: if (isPrivate) null else AgentInboxStore.load(sessionId)).orEmpty().forEach { add(AgentMessages.Held.of(it)) }
    }
    internal var inFlightMessage: AgentMessages.Held? = null

    internal fun persistInbox(done: (Throwable?) -> Unit = { error ->
        if (error != null) Log.warn("could not save agent inbox $shortId: $error")
    }) = if (isPrivate) done(null) else AgentInboxStore.saveLater(sessionId, inboxRecords(), done)

    private fun inboxRecords() = (listOfNotNull(inFlightMessage) + inbox).distinctBy { it.id }.map { it.record() }

    /**
     * What happened in this session, in a vocabulary neither vendor uses — which is what makes a
     * handoff between them possible at all. Written by the tailer, and by the terminal tap while a
     * run has produced no transcript event yet.
     */
    val log: EventLog = (privateRun?.let { EventLog.openAt(it.logFile) } ?: EventLog.open(sessionId)).also {
        it.append(
            AgentEvent.SessionStarted(
                projectPath = projectDir.absolutePath,
                at = System.currentTimeMillis(),
            ),
        )
    }

    /**
     * Reads the vendor's terminal output looking for the moment it refuses to continue.
     *
     * One per session rather than per run, and [QuotaWatcher.reset] on each new run, so the tail
     * left over from an account that ran out cannot fire again the instant its replacement starts.
     *
     * Declared before [run], and it has to be: property initialisers run in declaration order, and
     * initialising `run` starts a run that installs this as its output tap. Below `run` it is still
     * null at that moment. What the lambda calls reaching back into the session is safe the other
     * way round — nothing reaches it until the PTY starts, which is when the panel first asks for a
     * widget, and later still now that the decision is taken on the UI thread.
     */
    private val quotaWatcher: QuotaWatcher = QuotaWatcher { hit ->
        // Off the PTY's reader thread before anything is decided. What happens next may be a
        // handover, and a handover disposes the very terminal whose output is calling us and starts
        // another in its place — which is the UI thread's work, and exactly what the Hand over
        // button already does there.
        //
        // And not at once. The screen can be ahead of the transcript — a reply is drawn as it
        // streams and filed when it ends — and the transcript is what tells the agent's words from
        // the vendor's (see [QuotaEcho]). A real wall has already ended the turn, so a moment's
        // wait costs it nothing.
        val firedOn = run
        SwingUtilities.invokeLater {
            if (run !== firedOn || ended) return@invokeLater
            javax.swing.Timer(QUOTA_SETTLE_MS) {
                if (run === firedOn && !ended) {
                    val antigravity = firedOn.account.provider == Provider.Antigravity
                    onQuotaWall(if (antigravity) QuotaWatcher.withMenu(hit, firedOn.session.screenText()) else hit)
                }
            }
                .apply { isRepeats = false }
                .start()
        }
    }

    /**
     * The accounts that have already hit a wall in this session, and when each of them did.
     *
     * A handover chain has to be able to stop. Two accounts nominating each other is the obvious
     * arrangement for someone with one of each provider, and without this, the pair would trade a
     * dead session back and forth for as long as nop was open — each switch spawning a CLI that
     * reads the summary, asks for a turn, is refused, and hands on again.
     *
     * The times are what keeps that from outliving its reason. A wall lasts hours and a session
     * can last longer: by the time the second account of a pair runs out, the first may long since
     * have rolled over and read 0% used, and struck off for good it would leave the run ending at
     * the post-exit panel with a rested account sitting in it as a button to press. See
     * [canTakeOver] for what gets an account back into the rotation.
     */
    private val spent: MutableMap<String, Instant> = ConcurrentHashMap()

    /**
     * Bumped for each run so the terminal card panel — which files widgets under [id] — sees a
     * genuinely new card when a switch replaces the TUI, rather than re-showing the dead one.
     */
    private var runIndex by mutableStateOf(0)

    var run: AgentRun by mutableStateOf(
        start(account, seed, resumeId, seededFromHandoff = adoption?.first?.seededFromHandoff ?: false, adoption = adoption),
    )
        private set

    override val id: String get() = "agent:$sessionId:$runIndex"
    override val session: TerminalSession get() = run.session

    /** The account whose CLI is running now — which a switch changes. */
    val account: Account get() = run.account

    /**
     * The tab's label.
     *
     * Every session starts under the same name, for the reason every terminal is called "Term":
     * a label nop guesses at is a label the user has to read past. The account name is the obvious
     * guess, and it answers the wrong question — which quota is being spent, not which piece of work the
     * tab is doing — while the settings dialog and the picker both already say it.
     *
     * The first request supplies a fallback until the CLI writes its own title. The user can
     * right-click the tab to name it themselves. A restored tab keeps the name it already earned.
     */
    var title: String by mutableStateOf(
        restoredTitle?.takeIf {
            it.isNotBlank() && (titleByUser || !SessionTitle.isPlaceholder(it))
        }
            ?: (if (log.hadHistory) log.firstPromptTitle() else null)
            ?: DEFAULT_TITLE,
    )
        private set

    /**
     * Whether the user named this tab themselves. Once they have, nothing else writes to [title] —
     * not a switch, not the CLI's own idea of what the session is about. A name you typed being
     * quietly replaced a minute later is worse than no rename at all — including a minute later on
     * the other side of a restart, which is why it is written to the state file beside the name.
     */
    internal var titleIsUsers by mutableStateOf(titleByUser)

    /** A request names an untitled tab; explicit names and handovers retain their own titles. */
    internal fun titleFromPrompt(
        text: String,
        fromHandoff: Boolean = run.seededFromHandoff,
        at: Long = System.currentTimeMillis(),
    ) {
        if (titleIsUsers || fromHandoff || !SessionTitle.isPlaceholder(title)) return
        SessionTitle.fromPrompt(text)?.let { titleFromTranscript(it, fromHandoff, at) }
    }

    /** Renames the tab. A blank name is ignored: the user who cleared the field meant to cancel. */
    fun rename(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        title = trimmed
        titleIsUsers = true
        log.append(AgentEvent.SessionTitled(trimmed, System.currentTimeMillis(), byUser = true))
    }

    /**
     * A title the CLI gave the session. Yields to a name the user chose, and to the name the work
     * already had when a handover started the run naming it ([fromHandoff]): the CLI that takes over
     * names its conversation after the handoff it was given ("Handoff from Claude Code"), which says
     * nothing about the work.
     */
    fun titleFromTranscript(
        name: String,
        fromHandoff: Boolean = run.seededFromHandoff,
        at: Long = System.currentTimeMillis(),
    ) {
        if (titleIsUsers) return
        if (fromHandoff) return
        val trimmed = name.trim()
        if (!SessionTitle.isPlaceholder(trimmed)) {
            title = trimmed
            log.append(AgentEvent.SessionTitled(trimmed, at))
        }
    }

    /** True once the current run has ended and the post-exit choices belong on screen. */
    val ended: Boolean get() = endedAt > 0 || switching

    /** Close delivery before stopping the outgoing run or writing its handoff. */
    @Volatile
    internal var switching: Boolean = false
        private set

    /**
     * When the current run ended, or 0 while it is still going.
     *
     * The session's own record of the ending rather than the terminal's, because the two disagree
     * in the case that matters: a run killed at a quota wall never reports an exit code, so waiting
     * for one would mean the panel offering to hand the work over was the one thing that never
     * appeared when it was needed. It is also the piece of Compose state that makes the panel show
     * at all — the end is noticed on a watcher thread, and [run] itself does not change.
     */
    var endedAt: Long by mutableStateOf(0L)
        private set

    /**
     * What the tab is doing — see [Activity].
     *
     * Two of the answers come from the terminal rather than the CLI. [Activity.Ended] is this
     * session's own record of the run stopping, and [Activity.Asleep] is a PTY that has never been
     * started: the state a restored tab stays in until somebody opens it.
     */
    val activity: Activity
        get() = when {
            ended -> Activity.Ended
            !run.session.running && run.session.exitCode == null -> Activity.Asleep
            else -> live
        }

    /** What the running CLI is doing, as its title and transcript say — see [ActivityTracker]. */
    private var live: Activity by mutableStateOf(Activity.Running)

    /** When [activity] last changed, in epoch millis — how long a question has been waiting. */
    var activitySince: Long by mutableStateOf(System.currentTimeMillis())
        private set

    /**
     * Whether the current run has done any work yet. An [Activity.Idle] CLI that has not is one that
     * has just come up — a fresh tab, or one resumed at start — and "finished its turn" would be
     * describing a turn that never happened.
     */
    var hasWorked: Boolean by mutableStateOf(false)
        private set

    /**
     * Whether the tab has stopped since anyone last looked at it: asked a question, finished its
     * turn, or ended, while it was not on screen.
     *
     * This is what the strip marks loudly, and it is the difference between a tab and a state. A tab
     * the user is watching finish needs no flag; one that finished behind another tab at 21:03 needs
     * to still say so at 08:48. Only a change *from* working counts — see [noteChange] — so a restart
     * does not bring the strip back with every tab announcing itself at once.
     */
    var unseen: Boolean by mutableStateOf(false)
        private set

    /** How many strips are showing this session's TUI now. See [watch]. */
    @Volatile
    private var watchers = 0

    /** Re-reads the activity once a title has had time to settle. Created on first use, on the EDT. */
    private var settleTimer: javax.swing.Timer? = null
    private var legacyCodexUpgradePending = false

    /**
     * Says the session's TUI is on screen, until the matching [unwatch]. While it is, nothing it does
     * is [unseen] — the user is looking at it happen.
     *
     * A count rather than a flag because two windows can hold tabs on one project, and a window that
     * stops showing the session must not unmark it for the one that still is.
     */
    fun watch() {
        watchers += 1
        unseen = false
    }

    /** The other half of [watch]. */
    fun unwatch() {
        watchers = (watchers - 1).coerceAtLeast(0)
    }

    /**
     * Records a turn-lifecycle signal from a CLI hook (see [AntigravityActivityHook]).
     *
     * Hooks inherit this tab's ticket into child subagents and nested CLI calls, so a signal carrying
     * another conversation's id is ignored once this run's own conversation is known (or when that
     * conversation already belongs to another tab).
     */
    internal fun reportActivity(
        state: String,
        conversationId: String = "",
        now: Long = System.currentTimeMillis(),
    ): AgentMessages.Outcome {
        val current = run
        if (ended || current.endReason != null) return AgentMessages.Outcome("ok")
        val conv = conversationId.trim()
        if (conv.isNotEmpty()) {
            val known = current.nativeSessionId
            if (known != null && conv != known) return AgentMessages.Outcome("ignored")
            if (known == null && LiveTranscripts.isForeign(conv, sessionId)) return AgentMessages.Outcome("ignored")
        }
        when (state) {
            "working" -> {
                current.userPromptSubmitted = true
                synchronized(current.tracker) { current.tracker.onTurnWorking() }
                refreshActivity(current.tracker, now)
            }
            "idle" -> {
                synchronized(current.tracker) { current.tracker.onTurnStopped(now) }
                refreshActivity(current.tracker, now)
            }
            else -> return AgentMessages.Outcome("unknown activity state: $state", isError = true)
        }
        return AgentMessages.Outcome("ok")
    }

    /**
     * Reads what [tracker] says now into [activity], and arms a re-read for when a title that has not
     * said anything yet will have stood still long enough to. On the UI thread.
     *
     * A tracker that is not the current run's is ignored: a title arriving from a TUI that a switch
     * has just replaced is news about a run that no longer exists.
     */
    internal fun refreshActivity(tracker: ActivityTracker, now: Long = System.currentTimeMillis()) {
        if (tracker !== run.tracker || ended) return
        val (tracked, settles, worked) = synchronized(tracker) {
            Triple(tracker.activity(now), tracker.settlesAt(), tracker.consumeWorked())
        }
        val next = if (!run.controlReady) {
            if (run.startupQuestion != null) Activity.Asking else Activity.Running
        } else tracked
        val was = live
        val didWork = run.controlReady && (worked || next == Activity.Working)
        if (didWork) {
            hasWorked = true
            // The CLI went back to work by itself — Claude Code does once its window resets,
            // or when a prompt is submitted — so clear any pending wait and let it work.
            if (resumeWait != null) {
                carriedOnDuringWait = true
                Log.info("${run.account.name} carried on by itself; clearing waited-out wall")
                stopResumeWait()
                run.waitedOutWallAt = Instant.ofEpochMilli(now)
                quotaWatcher.reset()
            }
        }
        if (next != was) {
            live = next
            activitySince = now
            noteChange(if (didWork && next == Activity.Idle) Activity.Working else was, next)
        } else if (didWork && next == Activity.Idle) {
            activitySince = now
            noteChange(Activity.Working, Activity.Idle)
        }
        if (next == Activity.Idle && !legacyCodexUpgradePending && account.usesCodex &&
            CodexLaunch.needsTerminalUpgrade(run.command) && run.session.pid() != null && !System.getProperty("os.name").startsWith("Windows", true)
        ) {
            val current = run
            legacyCodexUpgradePending = true
            javax.swing.Timer(1000) {
                if (run === current && activity == Activity.Idle && resumeWait == null && current.quota == null && quotaNotice == null &&
                    !current.session.mayHoldDraft() && !current.session.modelPickerOpen() && !current.session.submitting
                ) {
                    Log.info("refreshing $shortId's idle Codex terminal with its control socket and scrollback settings")
                    reopen()
                } else legacyCodexUpgradePending = false
            }.apply { isRepeats = false; start() }
        }
        if (settles != null && settles > now) {
            val timer = settleTimer ?: javax.swing.Timer(0) { refreshActivity(run.tracker) }
                .apply { isRepeats = false }
                .also { settleTimer = it }
            timer.initialDelay = (settles - now + SETTLE_SLACK_MS).toInt()
            timer.restart()
        }
    }

    /**
     * Whether a change of [activity] is something the user has not seen.
     *
     * Only a change away from work counts: a tab that was working and has now stopped — whether on a
     * question, at the end of its turn, or dead — is news. A tab starting up, or put back asleep, is
     * not. A question is news from anywhere, because nothing moves until it is answered.
     */
    private fun noteChange(was: Activity, next: Activity) {
        unseen = when {
            watchers > 0 -> false
            // Back at work by itself — a background task finishing, say — so whatever it stopped
            // for last time has been dealt with.
            next == Activity.Working -> false
            next == Activity.Asking -> true
            next == Activity.Idle || next == Activity.Ended ->
                unseen || was == Activity.Working || was == Activity.Asking
            else -> unseen
        }
    }

    /**
     * The handover this session made by itself, for the session bar to own up to. Null until one
     * happens, and again once the user has read it.
     *
     * A provider changing under a running tab is the one thing this feature does that the user did
     * not ask for at the moment it happens, so it says so. Without this the only evidence is the
     * account name in the bar quietly reading something else than it did a minute ago, which is
     * indistinguishable from having misremembered which tab you were in.
     */
    var autoHandover: AutoHandover? by mutableStateOf(null)
        private set

    /** Forgets the note above, once it has been read. */
    fun dismissAutoHandover() {
        autoHandover = null
    }

    /**
     * The wall the running CLI is sitting at with no account to take the work, until the user
     * dismisses it or the run is replaced. The CLI is left alone: its tab and history stay usable.
     */
    var quotaNotice: QuotaNotice? by mutableStateOf(null)
        private set

    /** Until when a dismissed wall stays dismissed, however often the CLI refuses again. */
    private var quotaQuietUntil: Instant? = null

    /** Stays on the same account: puts the notice away and leaves the CLI as it is. */
    fun dismissQuotaNotice() {
        quotaQuietUntil = quotaNotice?.resetAt
        quotaNotice = null
    }

    /**
     * The reasoning level a local account's server turned down on the last turn, until a turn gets
     * through, the user dismisses it or the run is replaced.
     */
    internal var refusedReasoning: LocalModel.RefusedReasoning? by mutableStateOf(null)
        private set

    fun dismissRefusedReasoning() {
        refusedReasoning = null
    }

    /** Takes [reply] as the latest word on whether the server accepts this run's reasoning level. */
    internal fun noteReasoning(reply: AgentEvent.AssistantMessage) {
        refusedReasoning = LocalModel.refusedReasoning(reply)
    }

    /** Restarts the CLI in the same conversation at reasoning [level]. */
    fun reopenWithReasoning(level: String) {
        if (handoverPending) return
        switchTo(account = account.copy(reasoning = level), resumeId = run.nativeSessionId, reason = EndReason.Switched)
    }

    /**
     * The wall this session is waiting out before it tells the CLI to resume, or null when it is not
     * waiting. See [Account.resumeAfterReset] and [resumeIfDue].
     */
    var resumeWait: ResumeWait? by mutableStateOf(null)
        private set

    /** Whether the CLI started a turn of its own while [resumeWait] was pending. */
    private var carriedOnDuringWait = false

    private var resumeTimer: javax.swing.Timer? = null

    init {
        // A wait the last nop was in the middle of, handed across a restart with the run itself.
        adoption?.first?.resumeAt?.let { at ->
            scheduleResume(run, ResumeWait(run.account.name, "usage limit", Instant.ofEpochMilli(at), true), Instant.now())
        }
    }

    /** The user calling the wait off: nothing is typed, and the CLI is left as it stands. */
    fun cancelResume() {
        if (resumeWait == null) return
        Log.info("resume of ${run.account.name} after its wall called off by the user")
        stopResumeWait()
    }

    private fun stopResumeWait() {
        resumeTimer?.stop()
        resumeTimer = null
        resumeWait = null
    }

    /** Waits until [at] (plus a little, so a CLI that resumes by itself has done so) then checks. */
    private fun scheduleResume(forRun: AgentRun, wait: ResumeWait, now: Instant) {
        resumeWait = wait
        resumeTimer?.stop()
        if (GraphicsEnvironment.isHeadless()) return
        val delay = Duration.between(now, wait.resumeAt).plus(RESUME_SLACK).toMillis()
            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        resumeTimer = javax.swing.Timer(delay) { if (run === forRun) resumeIfDue() }
            .apply { isRepeats = false }
            .also { it.start() }
    }

    /**
     * The moment a waited-out wall should have lifted: tells the CLI to carry on, unless it already
     * has, or the account still reads spent, or the tab cannot take a message yet — each of which
     * waits again rather than giving up.
     *
     * Internal, with [now], so a test can drive it; the timer that calls it for real is
     * [scheduleResume].
     */
    internal fun resumeIfDue(now: Instant = Instant.now()) {
        val wait = resumeWait ?: return
        val current = run
        if (current.endReason != null || current.account.name != wait.account) {
            stopResumeWait()
            return
        }
        if (carriedOnDuringWait || live == Activity.Working) {
            Log.info("${current.account.name} carried on by itself after its wall; nothing to type")
            stopResumeWait()
            current.waitedOutWallAt = now
            quotaWatcher.reset()
            return
        }
        if (now.isBefore(wait.resumeAt)) {
            scheduleResume(current, wait, now)
            return
        }
        if (hasRunOut(current.account) == true) {
            val next = spentUntil(current.account)?.takeIf { it.isAfter(now) }
            Log.info(
                "${current.account.name} still reads spent; resuming it at " +
                    (next?.toString() ?: "the next check, in ${RESUME_RECHECK.toMinutes()} min"),
            )
            scheduleResume(current, wait.copy(resumeAt = next ?: now.plus(RESUME_RECHECK), resetKnown = next != null), now)
            return
        }
        // `agy` sits at its quota menu until someone closes it, reset or no reset, and nothing can be
        // typed to it there. Esc is the menu's own "not now".
        if (current.account.provider == Provider.Antigravity && QuotaWatcher.menuOpen(current.session.screenText())) {
            Log.info("closing ${current.account.name}'s quota menu to resume it")
            current.session.closeWithEsc(QuotaWatcher::menuOpen) { closed ->
                // The user may have called the wait off, or the tab moved on, while the menu closed.
                if (run !== current || ended || resumeWait !== wait) return@closeWithEsc
                if (closed) {
                    resumeIfDue()
                } else {
                    Log.warn("${current.account.name}'s quota menu did not close; trying again")
                    scheduleResume(current, wait.copy(resumeAt = Instant.now().plus(RESUME_RETRY)), Instant.now())
                }
            }
            return
        }
        val notYet = AgentMessages.waitReason(this, now.toEpochMilli())
        if (notYet != null) {
            Log.info("${current.account.name} is due to resume, but not until $notYet")
            scheduleResume(current, wait.copy(resumeAt = now.plus(RESUME_RETRY)), now)
            return
        }
        Log.info("${current.account.name}'s wall has lifted; telling it to resume")
        stopResumeWait()
        // Anything redrawn from the old wall after this is that wall; a new one files a new refusal.
        current.waitedOutWallAt = now
        quotaWatcher.reset()
        submitAgentMessage(RESUME_PROMPT, { sent ->
            if (!sent && run === current && !ended) scheduleResume(current, wait.copy(resumeAt = now.plus(RESUME_RETRY)), now)
        })
    }

    /**
     * Kills the current run and starts [account]'s CLI in its place, optionally seeded with a
     * prompt or resuming a native session. The session id, tab and history entry all stay put.
     */
    fun switchTo(
        account: Account,
        seed: String? = null,
        resumeId: String? = null,
        reason: EndReason = EndReason.Switched,
        seededFromHandoff: Boolean = false,
        handoffPath: String? = null,
    ) {
        val wasStarted = run.session.isStarted
        val prevColors = run.session.themeColors
        val from = run.account.provider.id
        switching = true
        stopResumeWait()
        run.session.killAndWait()
        endRun(reason)
        run.session.dispose()
        CodexLaunch.cleanup(run.command)
        log.append(
            AgentEvent.ProviderSwitched(
                from = from,
                to = account.provider.id,
                reason = reason,
                handoffPath = handoffPath,
                at = System.currentTimeMillis(),
            ),
        )
        runIndex += 1
        run = start(account, seed, resumeId, seededFromHandoff)
        endedAt = 0
        switching = false
        // The new CLI has said nothing yet. What the last one was doing is not what this one is.
        live = Activity.Running
        activitySince = System.currentTimeMillis()
        hasWorked = false
        // Whatever the last run had to own up to belongs to that run. A switch the user made by
        // hand should not arrive carrying an explanation of one nop made ten minutes ago.
        autoHandover = null
        handoverError = null
        quotaNotice = null
        quotaQuietUntil = null
        refusedReasoning = null
        run.follower?.start()
        if (wasStarted) {
            startTerminal(prevColors)
        }
    }

    /**
     * Eagerly starts the terminal process for the current run so it works in the background even if
     * this tab is not currently focused (e.g. user is focused on another project or tab during handover).
     */
    internal fun startTerminal(colors: Triple<Color, Color, Color>? = null) {
        if (GraphicsEnvironment.isHeadless()) return
        val currentRun = run
        if (run === currentRun && !ended) {
            if (colors != null) {
                currentRun.session.getOrCreateWidget(colors.first, colors.second, colors.third)
            } else {
                currentRun.session.getOrCreateWidget()
            }
        }
    }

    /**
     * Records why the current run stopped, drains its tailer and logs the end.
     *
     * The drain is not tidiness. A CLI writes its last records as it exits — the final answer, and
     * the stop reason that says whether it reached one — and those are exactly what a handoff
     * summary is built out of, so stopping the tailer without one last read loses the most useful
     * part of the session.
     */
    fun endRun(reason: EndReason) {
        if (run.endReason != null) return
        run.endReason = reason
        run.follower?.stop()
        run.follower = null
        // The transcript stays claimed: it is still this tab's, and a sibling tab adopting it the
        // moment this run lets go is what sent Codex to do another tab's work — see [LiveTranscripts].
        log.append(AgentEvent.RunEnded(run.session.exitCode, reason, System.currentTimeMillis()))
        endedAt = System.currentTimeMillis()
        activitySince = endedAt
        noteChange(live, Activity.Ended)
        Usage.invalidate(run.account)
        // The CLI has just written its last lines, which is when a copy of them is worth having.
        if (!isPrivate) Backup.requestSoon()
    }

    /** Keeps the original tab and native history available while a branch becomes active. */
    fun shelveForBranch() {
        switching = true
        try {
            stopResumeWait()
            run.session.killAndWait()
            endRun(EndReason.Switched)
        } finally { switching = false }
    }

    /**
     * The prompt a handover to [target] would start it with, for the user to edit before
     * [handOver] sends it. Nothing is written yet: the summary is built when the handover happens.
     */
    fun handoverDraft(target: Account, toPrivate: Boolean = isPrivate): HandoverDraft {
        // A private session opened from an ordinary one has no folder yet: [handOver] puts its name in.
        val root = privateRun?.dir ?: PrivateRun.placeholder().takeIf { toPrivate } ?: Accounts.dataRoot()
        val path = Handoff.nextPath(sessionId, root)
        return HandoverDraft(target, path, Handoff.seedPrompt(run.account.provider, path), isPrivate || toPrivate)
    }

    /**
     * Hands the work to [target]: builds a summary of what has happened, writes it beside the log,
     * and opens the new provider pointed at it, with [draft]'s prompt when the user edited one.
     *
     * The summary is written before the new CLI starts, and the prompt is one line naming the file,
     * so a handoff that reads badly leaves something on disk to look at rather than only a process
     * that has already exited.
     *
     * [into] is the private session the work goes to, whose memory the summary is written in; a
     * private session's own when it has one. [start] opens the new provider, in this tab unless
     * [AgentSessions.handOver] says otherwise.
     */
    fun handOver(
        target: Account,
        reason: EndReason = EndReason.Switched,
        draft: HandoverDraft? = null,
        into: PrivateRun? = privateRun,
        start: (seed: String, written: Handoff.Written) -> Unit = { seed, written ->
            switchTo(target, seed = seed, reason = reason, seededFromHandoff = true, handoffPath = written.path.toString())
        },
    ): CompletableFuture<Handoff.Written> {
        if (switching) return CompletableFuture.failedFuture(IllegalStateException("A handover is already in progress"))
        val outgoing = run
        val completion = CompletableFuture<Handoff.Written>()
        switching = true
        stopResumeWait()
        handoverPending = true
        handoverError = null
        kotlin.concurrent.thread(isDaemon = true, name = "agent-handover") {
            var transcriptDrained = false
            val prepared = runCatching {
                if (target.usePi) {
                    check(CliTools.locatePi() != null) { "Pi is not installed." }
                    if (target.provider == Provider.OpenAI) Pi.requireCodexLogin(target)
                }
                outgoing.session.killAndWait()
                outgoing.follower?.stop()
                transcriptDrained = true
                // Build from everything the outgoing CLI wrote, including its last transcript records.
                val root = into?.dir ?: Accounts.dataRoot()
                val at = draft?.path?.takeIf { (into == null || it.startsWith(root)) && Handoff.isAvailable(it) } ?: Handoff.nextPath(sessionId, root)
                Handoff.write(log, at, stagingRoot = root)
            }
            SwingUtilities.invokeLater {
                if (run !== outgoing || outgoing.session.isDisposed) {
                    completion.completeExceptionally(IllegalStateException("The outgoing tab is no longer open"))
                    return@invokeLater
                }
                runCatching {
                    if (transcriptDrained) outgoing.follower = null
                    if (!outgoing.session.running) endRun(reason)
                    val written = prepared.getOrThrow()
                    // Before the new CLI starts, which is told what this says.
                    draft?.messages?.let { AgentMessages.setMaySend(this, it) }
                    val seed = draft?.prompt
                        ?.replace(draft.path.toAbsolutePath().toString(), written.path.toAbsolutePath().toString())
                        ?.takeIf { it.isNotBlank() }
                        ?: Handoff.seedPrompt(outgoing.account.provider, written.path)
                    start(seed, written)
                    written
                }.fold({ written ->
                    handoverPending = false
                    completion.complete(written)
                }, { error ->
                    switching = false
                    handoverPending = false
                    handoverError = error.message ?: error.javaClass.simpleName
                    Log.warn("could not hand over agent $shortId: $error")
                    completion.completeExceptionally(error)
                })
            }
        }
        return completion
    }

    var handoverPending by mutableStateOf(false)
        private set
    var handoverError by mutableStateOf<String?>(null)
        internal set

    /** [text] off the screen as nop's own log may have it, which is a file: not at all from a private session. */
    private fun forLog(text: String): String = if (isPrivate) "(private)" else text

    /**
     * What happens when the vendor says it will not continue.
     *
     * Either the work moves to the account this one nominated, or — with nobody nominated, or with
     * that account refused in this session and nothing to say it has rested since — the run ends and
     * the post-exit panel puts the choice in front of the user.
     *
     * Internal rather than private so its own test can drive it, and [now] is passed for the same
     * reason: every clock this decision reads is that one, so a test can put an earlier wall hours
     * behind the one it is making. Reaching it for real means a PTY printing a limit message, which
     * is not something a test can arrange; the parsing that leads here has [QuotaWatcher]'s tests,
     * and what is decided here has its own.
     */
    internal fun onQuotaWall(hit: QuotaHit, now: Instant = Instant.now()) {
        val current = run
        // Anything may have happened between the watcher firing and this reaching the UI thread —
        // the user quitting the TUI, or handing the work on themselves. A run that is already over
        // is not one to end again.
        if (current.endReason != null || current.quota != null || current.account.provider == Provider.Local) return

        // A session resumed simply to inspect or view must not trigger an auto-handover until
        // the user actually enters a question in this run. Otherwise, replaying the previous
        // screen output (which includes the quota message that ended the previous run) on a spent
        // account kills the session and overwrites the tab immediately.
        if (current.isResume && !current.userPromptSubmitted) {
            Log.info(
                "ignoring quota wall on ${current.account.name}: session was resumed to view and no " +
                    "question has been submitted yet — ${forLog(hit.line)}",
            )
            quotaWatcher.reset()
            return
        }

        // The screen said the account has run out; the provider's own numbers get to disagree.
        //
        // This is the difference between a session that ends because the vendor stopped serving it
        // and one that ends because it was *reading about* a vendor that stopped serving somebody.
        // A diff, a log, a test fixture, a message being replayed on resume — each of those puts a
        // limit message on the screen while the CLI is working perfectly, and acting on it kills a
        // session mid-turn with no undo. Worse, it does not end there: the text that triggered it is
        // in the conversation, so every resume replays it and is killed again within seconds, and
        // the session becomes one nop cannot get back into at all.
        //
        // Only a reading that actively contradicts the screen stops this. Not knowing (null) is left
        // to the transcript below — see [UsageReading.looksSpent].
        //
        // And it can only contradict the screen about a limit it reports. A refusal that times
        // itself — "Individual quota reached ... Resets in 7m31s" — names an allowance of minutes,
        // and the windows nop reads are five hours and a week: `agy` can refuse with both of its own
        // windows nearly untouched, and then "the account still has quota" is true and says nothing
        // about the wall in front of it. A reading with room in
        // every window it knows about is either about some other allowance or twenty minutes stale;
        // either way it is not evidence against a vendor that has just said when it will serve
        // again. The transcript below still gets its say.
        // And the transcript gets its say, whoever the provider is. A refusal the CLI filed just
        // now (Verdict.Refused) is ground truth that the vendor spoke, outranking any poller reading
        // that may be stale or measuring a different pool.
        val runOut = hasRunOut(current.account)
        val waitedOutAt = current.waitedOutWallAt
        val verdict = QuotaEcho.judge(
            current.transcriptPath,
            hit.matched,
            since = waitedOutAt?.let { maxOf(it, current.startedAt) } ?: current.startedAt,
            now = now,
        )
        // `agy` files no refusal nop can read, but stopping at its quota menu is one: the CLI is not
        // showing the words, it is waiting on them, whatever a reading minutes old says is left.
        val refused = verdict == QuotaEcho.Verdict.Refused || hit.menu
        // The menu can stay on screen, or be redrawn, long after its wall was dealt with. It is a new
        // wall only if something was sent to the CLI in between.
        val newMenu = hit.menu && waitedOutAt != null && current.session.lastSubmitAt > waitedOutAt.toEpochMilli()
        // After a wait for a reset, the screen is no evidence of its own. Claude Code carries on by
        // itself once the window resets, its redraw can put the old wall back in front of the
        // re-armed watcher, and a usage reading taken before the reset still reads spent — which
        // would hand the session over seconds after it started working again. Only a CLI that files
        // its refusals is waited for, so a new wall files a new refusal and reads as Refused.
        if (waitedOutAt != null && verdict != QuotaEcho.Verdict.Refused && !newMenu) {
            Log.info(
                "ignoring a usage-limit phrase on ${current.account.name}: it is the wall this run " +
                    "waited out at $waitedOutAt, redrawn, and the CLI has filed no refusal since — ${forLog(hit.line)}",
            )
            quotaWatcher.reset()
            return
        }
        if (!refused && runOut == false && hit.resetsIn == null) {
            Log.warn(
                "ignoring a usage-limit phrase on ${current.account.name}: the account still has " +
                    "quota, so this is output the agent was showing rather than the vendor " +
                    "refusing — ${forLog(hit.line)}",
            )
            // Armed again for the rest of the run, and with the tail it matched on dropped so the
            // same text cannot re-fire the moment the next byte lands.
            quotaWatcher.reset()
            return
        }
        val why = if (hit.menu) "the CLI is stopped at its quota menu" else when (verdict) {
            QuotaEcho.Verdict.Refused -> "the CLI filed the refusal"
            QuotaEcho.Verdict.Said -> {
                Log.warn(
                    "ignoring a usage-limit phrase on ${current.account.name}: \"${forLog(hit.matched)}\" is " +
                        "in the agent's own reply from moments ago, and the CLI has filed no refusal",
                )
                quotaWatcher.reset()
                return
            }
            QuotaEcho.Verdict.Shown, QuotaEcho.Verdict.Unrecorded -> when {
                runOut == true -> "its usage reading is spent"
                // Ahead of the exception above, and not behind it: a transcript that says the
                // phrase was being shown and a reading that says there is room are two answers to
                // the same question, and two of them are not weaker than one.
                verdict == QuotaEcho.Verdict.Shown -> {
                    Log.warn(
                        "ignoring a usage-limit phrase on ${current.account.name}: \"${forLog(hit.matched)}\" " +
                            "is in this session's own transcript and the CLI has filed no refusal this " +
                            "run, so it is output the agent was showing rather than the vendor refusing",
                    )
                    quotaWatcher.reset()
                    return
                }
                runOut == false -> "it timed its own reset, which is no window the reading covers"
                else -> "nothing in the transcript disputes it"
            }
        }

        val accountReset = spentUntil(current.account)?.takeIf { it.isAfter(now) }
        val wallReset = (hit.resetsIn?.let(now::plus) ?: hit.resetsAt)?.takeUnless { it.isBefore(now) }
        val resetAt = listOfNotNull(accountReset, wallReset).maxOrNull()

        // A wall that is about to lift is waited out, not acted on. Handing over costs the work its
        // conversation — the next account starts from a summary — and ending the run costs the user a
        // restart, both to save a few minutes; Claude Code carries on by itself once the window
        // rolls over. The watcher stays quiet until then, so the wall on screen is not re-judged at
        // every redraw, and is armed again afterwards for the walls still to come.
        //
        // Only for a CLI that does carry on, though. Waiting on one that has already given up is
        // not patience, it is a tab left sitting at a dead prompt with nobody coming back to it —
        // see [Provider.waitsOutItsOwnWall], which is what `agy` taught this.
        val waitToResume = resumesAfterReset(current.account)
        val untilReset = resetAt
            ?.takeIf { !waitToResume && accountReset != null && !current.account.usePi && current.account.provider.waitsOutItsOwnWall }
            ?.let { Duration.between(now, it) }
        if (untilReset != null && untilReset <= WAIT_FOR_RESET) {
            Log.info(
                "agent quota wall on ${current.account.name} ($why), but it resets in " +
                    "${untilReset.seconds}s; waiting for that rather than handing over: ${forLog(hit.line)}",
            )
            current.waitedOutWallAt = now
            javax.swing.Timer(untilReset.toMillis().toInt() + REARM_SLACK_MS) {
                if (run === current && current.endReason == null) quotaWatcher.reset()
            }.apply { isRepeats = false }.start()
            return
        }

        // Let each known spent window reset before sending anything. The usage reading can lag
        // the CLI's refusal, and a second spent window can outlast the one the CLI names.
        if (waitToResume) {
            Log.info(
                "agent quota wall on ${current.account.name} ($why); waiting " +
                    (resetAt?.let { "for its reset at $it" } ?: "${RESUME_RECHECK.toMinutes()} min, as nothing says when it resets") +
                    ", then telling it to resume: ${forLog(hit.line)}",
            )
            // Redraws of this wall while the CLI sits at it are this wall, not a new one.
            current.waitedOutWallAt = now
            carriedOnDuringWait = false
            scheduleResume(
                current,
                ResumeWait(current.account.name, hit.kind, resetAt ?: now.plus(RESUME_RECHECK), resetAt != null),
                now,
            )
            return
        }

        Log.info("agent quota wall on ${current.account.name} ($why): ${forLog(hit.line)}")
        current.quota = hit
        spent[current.account.name] = now

        val nominated = handoverTarget(current.account)
        val target = nominated?.takeIf { canTakeOver(it, now) }
        when (target?.provider) {
            Provider.Local -> kotlin.concurrent.thread(isDaemon = true, name = "local-handover-check") {
                val unavailable = LocalModel.status(target).unavailable
                SwingUtilities.invokeLater {
                    if (run !== current || ended || switching) return@invokeLater
                    if (unavailable == null && handoverTarget(current.account) == target) {
                        autoHandOver(current, target, hit)
                    } else {
                        stayAtWall(current, hit, resetAt, now, unavailable ?: "the handover target changed")
                    }
                }
            }
            null -> stayAtWall(current, hit, resetAt, now, nominated?.let { "${it.name} ran out in this session too" } ?: "it nominates nobody")
            else -> autoHandOver(current, target, hit)
        }
    }

    /**
     * Leaves the CLI running at its wall and says so. Killing it cost the user the tab's history
     * and left a restart as the only way to stay on the same account.
     */
    private fun stayAtWall(current: AgentRun, hit: QuotaHit, resetAt: Instant?, now: Instant, reason: String) {
        Log.info("${current.account.name} ran out and nothing took the work on: $reason; leaving it running")
        // Redraws of this wall are this wall; only a refusal filed after it is a new one.
        current.quota = null
        current.waitedOutWallAt = now
        quotaWatcher.reset()
        if (quotaQuietUntil?.isAfter(now) == true) return
        quotaNotice = QuotaNotice(hit, resetAt)
    }

    private fun autoHandOver(current: AgentRun, target: Account, hit: QuotaHit) {
        Log.info("${current.account.name} ran out; handing over to ${target.name} on ${target.model ?: DEFAULT_CHOICE}")
        val switched = handOver(target, EndReason.Quota).thenAccept {
            autoHandover = AutoHandover(from = current.account.name, to = target.name, kind = hit.kind)
        }
        // A synchronous quota check off the EDT can wait for its result.
        if (!SwingUtilities.isEventDispatchThread()) switched.join()
    }

    /**
     * Whether [target] can be handed the work: true unless it ran out earlier in this session and
     * nothing since says it has room again.
     *
     * Only the provider's own number gets an account back into the rotation, and only once the
     * wall it hit is [WAIT_FOR_RESET] behind it. Both halves are load-bearing. Without the reading,
     * a rested account stays struck off for the rest of the session — the 16:49 wall in [spent].
     * Without the delay, a pair could trade the session as fast as two CLIs start, because a
     * reading is not always about the allowance that refused: an `agy` account walls on one its
     * `/usage` never mentions and reads as having room throughout. nop declines to wait out a
     * reset closer than that anyway, so an account that handed its work on cannot have been inside
     * that window when it did.
     */
    private fun canTakeOver(target: Account, now: Instant): Boolean {
        val walledAt = spent[target.name] ?: return true
        if (hasRunOut(target) != false) return false
        return Duration.between(walledAt, now) >= WAIT_FOR_RESET
    }

    /** Starts the same account again in this tab, resuming the vendor's own session where it left off. */
    fun reopen(resumeId: String? = run.nativeSessionId) {
        if (handoverPending) return
        switchTo(account = authorizedAccount(), resumeId = resumeId, reason = EndReason.Switched)
    }

    /**
     * Starts the same account again in this tab with nothing carried over: no resume, no handoff —
     * the CLI as it would come up from a fresh shell.
     *
     * The sibling [reopen] needs. Resuming is usually right, but not always: a session can end
     * because the model has wedged itself, or because the work in it is finished and the next piece
     * is unrelated, and in both of those landing back in the old conversation is the one thing the
     * user does not want.
     */
    fun startFresh() {
        if (handoverPending) return
        switchTo(account = authorizedAccount(), resumeId = null, reason = EndReason.Switched)
    }

    private fun authorizedAccount(): Account = run.modelAuthorization.choice?.takeIf { account.usesCodex }
        ?.let { account.copy(model = it.model, reasoning = it.reasoning) } ?: account

    /**
     * This session as a row for the state file, or null for one that should not come back.
     *
     * A session whose run the user ended is one they are finished with: the
     * tab is still in the strip so its last frame can be read, but starting nop again is not a
     * reason to start that CLI again — the picker lists it among the past sessions, which is where
     * a deliberate return to it belongs. A CLI still starting has no native conversation id;
     * its saved launch prompt lets it finish starting without borrowing another tab's history.
     *
     * [EndReason.Killed] is explicitly not the first of those. It is nop's own doing — [dispose],
     * which is what quitting nop calls on every session it has — so reading it as "the user quit
     * this one" makes the rows disappear at exactly the moment they are needed: shutdown ends every
     * session, and whether the strip survives the restart then comes down to whether the save that
     * watches this ran before the process died. A tab the user really did close is dropped from the
     * strip in the same breath, so it never reaches this at all.
     */
    fun asOpenAgent(): Settings.OpenAgent? {
        if (isPrivate) return null
        // A restart during summary preparation can still reopen the outgoing conversation.
        if (ended && !handoverPending && run.endReason != EndReason.Killed) return null
        val native = run.nativeSessionId.orEmpty()
        return Settings.OpenAgent(
            sessionId = sessionId,
            provider = account.provider.id,
            account = account.name,
            nativeSessionId = native,
            title = title,
            titleIsUsers = titleIsUsers,
            baselineSha = baselineSha.orEmpty(),
            authorizedModel = run.modelAuthorization.choice?.model.orEmpty(),
            authorizedReasoning = run.modelAuthorization.choice?.reasoning.orEmpty(),
            pendingStart = if (native.isEmpty()) run.startupPrompt.orEmpty() else null,
            messagesOthers = messagesOthers,
        )
    }

    /**
     * The shell command that lands back in this session outside nop, or null while the vendor has
     * not named it yet.
     *
     * It exists because nop cannot make a session visible to a bare `claude` and should not pretend
     * otherwise. Every one of them keeps a session's transcript in the same directory as the
     * credentials for the account that wrote it — `$CLAUDE_CONFIG_DIR/projects/<slug>/`,
     * `$CODEX_HOME/sessions/`, `$HOME/.gemini/antigravity-cli/conversations/` — with no setting
     * that separates the two. So running several
     * accounts side by side, which is the point of the picker, splits the transcripts as a side
     * effect: a session nop ran under `claude-main` is not in the store a plain `claude` reads, and
     * no amount of work on nop's side changes where that CLI looks.
     *
     * What nop can do is say where it put it. One environment variable in front of the ordinary
     * command is the whole difference, and it is the same variable nop itself launches with.
     */
    fun resumeCommand(): String? {
        if (isPrivate) return null
        val native = run.nativeSessionId ?: return null
        if (account.usePi) return null
        val home = account.home
        return when (account.provider) {
            Provider.Anthropic -> "CLAUDE_CONFIG_DIR=$home claude --resume $native"
            Provider.OpenAI -> "CODEX_HOME=$home/.codex codex resume $native"
            Provider.Local -> null
            Provider.Antigravity -> "HOME=$home agy --conversation $native"
        }
    }

    /** Set once [handOff] has given the run to the next nop. */
    @Volatile
    internal var handedOver = false
        private set

    /**
     * Gives the running CLI to the next nop, which is about to take this process over (see
     * [Handover]): its terminal, and everything this session knows about the run that the next one
     * could not learn for itself. Null when there is no run going to give — the tab is asleep, or its
     * CLI has exited — and such a tab comes back the ordinary way.
     *
     * The terminal goes first: once it has stopped reading, the transcript is read one last time, so
     * the offset handed over is past everything the CLI wrote before its screen was taken. Nothing is
     * logged as ending, because nothing has: the run goes on, in the next nop's hands.
     */
    fun handOff(root: Path, projects: List<Path>, selected: Boolean): Pair<Handover.AgentRecord, PtyHandoff>? {
        val current = run
        // The next nop would need a record of it on disk to take it up.
        if (isPrivate) return null
        if (ended || current.endReason != null) return null
        val pty = current.session.handOff() ?: return null
        handedOver = true
        current.follower?.stop()
        val position = current.follower?.position()
        current.follower = null
        val record = Handover.AgentRecord(
            sessionId = sessionId,
            root = root.toString(),
            projects = projects.map { it.toString() },
            provider = current.account.provider.id,
            account = current.account.name,
            nativeSessionId = current.nativeSessionId,
            argv = current.command.argv,
            isResume = current.command.isResume,
            seededFromHandoff = current.seededFromHandoff,
            startedAt = current.startedAt.toEpochMilli(),
            userPromptSubmitted = current.userPromptSubmitted,
            waitedOutWallAt = current.waitedOutWallAt?.toEpochMilli(),
            resumeAt = resumeWait?.resumeAt?.toEpochMilli(),
            transcriptPath = position?.first?.toString(),
            transcriptOffset = position?.second,
            tracker = synchronized(current.tracker) { current.tracker.snapshot() },
            title = title,
            titleIsUsers = titleIsUsers,
            baselineSha = baselineSha,
            ticket = agentTicket,
            selected = selected,
            inbox = inboxRecords(),
            draftPending = current.session.draftPending,
            codexControlSocket = current.command.env[CodexLaunch.SOCKET_ENV],
            authorizedModel = current.modelAuthorization.choice?.model,
            authorizedReasoning = current.modelAuthorization.choice?.reasoning,
            startupPrompt = current.startupPrompt,
            messagesOthers = messagesOthers,
        )
        return record to pty
    }

    /** Kills the PTY and everything under it. Idempotent; called when the tab or project closes. */
    fun dispose() {
        if (handedOver) {
            // The run is the next nop's: nothing to end, kill or drain. Only this nop's hold on it goes.
            settleTimer?.stop()
            resumeTimer?.stop()
            run.session.dispose()
            log.close()
            return
        }
        endRun(EndReason.Killed)
        settleTimer?.stop()
        stopResumeWait()
        // Its folder can only be emptied once nothing is left running to write to it.
        if (isPrivate) runCatching { run.session.killAndWait() }.onFailure { Log.warn("private session $shortId: $it") }
        run.session.dispose()
        CodexLaunch.cleanup(run.command)
        log.close()
        privateRun?.close()
    }

    /**
     * [account] in the model the conversation [resumeId] was last in, when its transcript says, so
     * a resume carries on where the conversation was rather than on the account's model — see
     * [Transcripts.lastModel].
     */
    private fun inLastModel(account: Account, resumeId: String): Account {
        // Vendor telemetry records what ran, not who authorized a model change.
        if (account.provider == Provider.OpenAI || account.provider == Provider.Local) return account
        val last = Transcripts.lastModel(ownFiles(account), projectDir, resumeId) ?: return account
        val resumed = account.copy(
            model = last.model.takeIf { it != DEFAULT_CHOICE },
            reasoning = last.reasoning ?: account.reasoning,
        )
        if (resumed != account) {
            Log.info(
                "resuming $resumeId on ${resumed.model ?: DEFAULT_CHOICE}, the model it was last in, " +
                    "rather than ${account.name}'s ${account.model ?: DEFAULT_CHOICE}",
            )
        }
        return resumed
    }

    internal val usesControlDelivery: Boolean
        get() = account.usesCodex && run.command.env[CodexLaunch.SOCKET_ENV] != null

    internal fun submitAgentMessage(text: String, entered: (Boolean) -> Unit, messageId: String = UUID.randomUUID().toString(), retrySince: Long? = null) {
        val current = run
        if (ended || current.endReason != null) {
            entered(false)
            return
        }
        val conversation = current.nativeSessionId
        if (!current.account.usesCodex) {
            if (current.account.provider == Provider.Anthropic) current.session.submitAroundDraft(text, entered)
            else current.session.submit(text, entered)
            return
        }
        if (!usesControlDelivery) {
            current.session.submitToComposer(text, entered)
            return
        }
        current.session.submitting = true
        val authorized = current.modelAuthorization.choice
        val sendingAt = System.currentTimeMillis()
        kotlin.concurrent.thread(isDaemon = true, name = "agent-message-control") {
            val sent = runCatching {
                CodexControl.send(ownFiles(current.account), conversation, text, UUID.nameUUIDFromBytes(messageId.toByteArray()).toString(), authorized, retrySince,
                    current.command.env[CodexLaunch.SOCKET_ENV], stillCurrent = { run === current && !ended && current.endReason == null })
            }
            SwingUtilities.invokeLater {
                current.session.submitting = false
                if (run !== current || ended || current.endReason != null) {
                    entered(false)
                    return@invokeLater
                }
                if (sent.isSuccess) {
                    current.controlDeliveryError = null
                    current.userPromptSubmitted = true
                    sent.getOrNull()?.conversation?.let {
                        current.nativeSessionId = it
                        LiveTranscripts.claim(it, sessionId)
                    }
                    sent.getOrNull()?.takeIf {
                        current.modelAuthorization.choice?.model == authorized?.model && current.session.modelSelectionAt <= sendingAt
                    }?.let { observed ->
                        observed.model?.let { model ->
                            observeModel(current, AgentEvent.ModelObserved(model, observed.reasoning, System.currentTimeMillis()),
                                selectedAt = 0L, restored = observed.restored)
                        }
                    }
                } else {
                    current.controlDeliveryError = generateSequence(sent.exceptionOrNull()) { it.cause }.lastOrNull()?.message
                    Log.warn("agent message to $shortId failed on Codex's control socket: ${forLog(sent.exceptionOrNull().toString())}")
                }
                entered(sent.isSuccess)
            }
        }
    }

    private fun observeModel(current: AgentRun, event: AgentEvent.ModelObserved, selectedAt: Long = current.session.modelSelectionAt, restored: Boolean = false) {
        val authorization = current.modelAuthorization
        if (authorization.observe(ConversationModel(event.model, event.reasoning), event.at, selectedAt)) {
            authorization.choice?.let { log.append(AgentEvent.ModelAuthorized(it.model, it.reasoning, event.at)) }
        }
        if (restored) authorization.choice?.let(authorization::restored)
        val unexpected = authorization.change ?: return
        if (unexpected.restored || current.restoringModel || current !== run) return
        val conversation = current.nativeSessionId ?: return
        current.restoringModel = true
        Log.warn("$shortId observed model ${unexpected.observed.model}; restoring authorized model ${unexpected.expected.model}")
        kotlin.concurrent.thread(isDaemon = true, name = "agent-model-restore") {
            val restored = runCatching {
                CodexControl.restore(ownFiles(current.account), conversation, unexpected.expected, current.command.env[CodexLaunch.SOCKET_ENV],
                    expectedModel = unexpected.observed.model,
                    stillAuthorized = { authorization.choice == unexpected.expected && current.session.modelSelectionAt <= event.at })
            }
            SwingUtilities.invokeLater {
                current.restoringModel = false
                if (restored.getOrNull() == true) authorization.restored(unexpected.expected)
                else if (restored.isFailure) Log.warn("could not restore $shortId's authorized model: ${restored.exceptionOrNull()}")
            }
        }
    }

    /** [account] with the folder its CLI keeps its files in for this session. */
    private fun ownFiles(account: Account): Account = privateRun?.account(account) ?: account

    private fun start(
        launch: Account,
        seed: String?,
        resumeId: String?,
        seededFromHandoff: Boolean,
        /** A run the last nop handed over, carried on instead of started. See [handOff]. */
        adoption: Pair<Handover.AgentRecord, Adopted>? = null,
    ): AgentRun {
        val carried = adoption?.first
        val id = carried?.nativeSessionId ?: resumeId
        val requested = if (id == null) launch else launch.copy(usePi = launch.provider.supportsPi && Pi.owns(id))
        // A resume reads the CLI's own transcript and nothing of nop's. When the home has lost it the
        // backup may still have it, and it is put back before the CLI looks.
        val conversationMissing = carried == null && resumeId != null && Transcripts.missing(ownFiles(requested), projectDir, resumeId) &&
            (isPrivate || !Backup.restore(requested, projectDir, resumeId))
        if (conversationMissing) Log.info("${requested.name} has no transcript for conversation $resumeId")
        val account = if (carried?.authorizedModel != null) {
            requested.copy(model = carried.authorizedModel, reasoning = carried.authorizedReasoning)
        } else if (carried != null && requested.usesCodex) {
            val modelAt = carried.argv.indexOf("-m")
            requested.copy(model = carried.argv.getOrNull(modelAt + 1).takeIf { modelAt >= 0 } ?: requested.model)
        } else if (carried == null && resumeId != null && !conversationMissing) {
            inLastModel(requested, resumeId)
        } else {
            requested
        }
        // Where this run's CLI keeps its files. The account itself stays as configured: its usage and
        // its settings are the real one's, whichever folder a run of it writes in.
        val own = ownFiles(account)
        val command = if (carried != null) {
            // Already running: the argv is what it was started with, and its environment is its own.
            AgentCommand(carried.argv, carried.codexControlSocket?.let { mapOf(CodexLaunch.SOCKET_ENV to it) }.orEmpty(), carried.nativeSessionId, carried.isResume)
        } else if (account.usePi) {
            if (!isPrivate) AddressGuard.prepare(account)
            val opening = if (privateRun != null && !seed.isNullOrBlank()) privateRun.opening(seed) else seed
            Spawn.command(own, projectDir, opening, resumeId, isPrivate = isPrivate)
        } else if (privateRun != null) {
            Spawn.command(own, projectDir, seed?.takeIf { it.isNotBlank() }?.let(privateRun::opening), resumeId, isPrivate = true).also {
                VendorConfig.carryAnswers(from = account, to = own, projectDir.toPath().toAbsolutePath())
                VendorConfig.prepareForInteractive(own, isPrivate = true)
            }.let { if (account.usesCodex) CodexLaunch.wrap(it, Path.of("/tmp"), privateRun.dir, reachedIn = privateRun.control) else it }
        } else {
            // The MCP servers the user's own CLI would have, which the account's isolated home hides.
            val mcp = McpServers.prepare(account, projectDir)
            val messages = AgentMessages.maySend(this)
            Spawn.command(account, projectDir, seed, resumeId, mcp, messages = messages).also {
                // The vendor's TUI decides whether to run its first-run flow from its own config, not
                // from whether it has a token — so an account inherited with a perfectly good login
                // would be asked to sign in again. See VendorConfig.
                VendorConfig.prepareForInteractive(account, messages = messages)
                // The hook that keeps the user's addresses out of what the agent sends. See AddressGuard.
                AddressGuard.prepare(account)
                // Every run is told to read the memory first, so it has to be there to read.
                SharedMemory.ensure(projectDir.toPath())
            }.let { if (account.usesCodex) CodexLaunch.wrap(it) else it }
        }
        Log.info(
            "agent run ${account.provider.id}/${account.name} in ${projectDir.name}" +
                (adoption?.let { " carried over from the last nop (pid ${it.second.pty.pid()})" } ?: ""),
        )
        quotaWatcher.reset()
        val newRun: AgentRun
        val tracker = ActivityTracker()
        carried?.let { synchronized(tracker) { tracker.restore(it.tracker, System.currentTimeMillis()) } }
        // Only ever touched from the PTY's reader thread, which is the one thread the tap runs on.
        val titles = TitleReader()
        val terminal = TerminalSession.agent(
            command = command.argv,
            // Marked as nop's, so a nop the agent starts can tell it would be reaching into this one,
            // given what `nop-msg` needs to message the other tabs, and told where its project's
            // memory is, which `agy`'s instructions can only name this way.
            env = command.env + (SingleInstance.INSIDE_AGENT_ENV to sessionId) + if (isPrivate) emptyMap() else {
                AgentSocket.runEnv(agentTicket) +
                    (SharedMemory.PROJECT_ENV to SharedMemory.projectFile(projectDir.toPath()).toString())
            },
            dir = projectDir,
            title = account.name,
            adopted = adoption?.second,
            nopPrompts = NOP_PROMPTS,
            clearsStartUpdates = account.provider == Provider.Antigravity,
            screenClearsStartUpdates = account.usesCodex,
            prepareCommand = if (carried == null && (account.usePi || account.provider == Provider.Local || privateRun != null)) {
                {
                    // A resume can bypass the card, including after logout on this machine.
                    if (account.usePi && account.provider == Provider.OpenAI) Pi.requireCodexLogin(account)
                    val ready = if (account.provider == Provider.Local) LocalModel.prepare(own, command, projectDir, isPrivate) else command
                    if (account.usePi && isPrivate) PiTools.provide(Pi.profile(own, checkNotNull(command.nativeSessionId)))
                    privateRun?.wrap(ready, account, projectDir) ?: ready
                }
            } else null,
            imageDir = privateRun?.images,
            // Three jobs, one copy of the output, and none of them touches what is drawn. The
            // quota watcher is how nop learns the CLI has hit a wall — it announces that in its own
            // UI and nowhere else — and the screen tail is the fallback a handoff is built from
            // when the provider's transcript cannot be read. The title is where the CLI says
            // whether it is working, which is what the tab's mark shows — see [activity].
            outputTap = output@ { text ->
                if (switching || run.tracker !== tracker) return@output
                // Stripped once here, for all three of its readers.
                val clean = QuotaWatcher.stripAnsi(text)
                if (account.provider != Provider.Local) quotaWatcher.feedPlain(clean)
                log.appendScreenTail(clean)
                var titleChanged = false
                if (!account.usePi) titles.feed(text)?.let { title ->
                    synchronized(tracker) { tracker.onTitle(title, System.currentTimeMillis()) }
                    titleChanged = true
                }
                val questionChanged = synchronized(tracker) { tracker.onOutputPlain(clean) }
                if (titleChanged || questionChanged) {
                    SwingUtilities.invokeLater { refreshActivity(tracker) }
                }
            },
        )
        if (account.usesCodex) terminal.codexReplyHighlights = CodexReplyHighlights()
        newRun = AgentRun(
            account, command, terminal, seededFromHandoff, tracker, conversationMissing,
            startedAt = carried?.let { Instant.ofEpochMilli(it.startedAt) } ?: Instant.now(),
        )
        newRun.startupPrompt = seed ?: carried?.startupPrompt
        if (log.hadHistory && (resumeId != null || carried != null)) {
            terminal.restoreCommandHistory { consume -> ConversationSummary.forEachAssistantText(log.file, consume) }
        }
        if (!seed.isNullOrBlank()) {
            newRun.userPromptSubmitted = true
        }
        if (carried != null) {
            newRun.userPromptSubmitted = carried.userPromptSubmitted
            newRun.waitedOutWallAt = carried.waitedOutWallAt?.let(Instant::ofEpochMilli)
            // The prompt is the same one, so whatever the user left in it is still there.
            terminal.draftPending = carried.draftPending
        }
        terminal.onUserInput = {
            newRun.userPromptSubmitted = true
            val questionChanged = synchronized(tracker) { tracker.onUserInput() }
            if (questionChanged) {
                SwingUtilities.invokeLater { refreshActivity(tracker) }
            }
        }
        // Claimed here rather than when the transcript turns up, because the gap between the two is
        // exactly when a tab opened beside this one would mistake this session's file for a `/clear`
        // of its own. Claude's id is known before the spawn; Codex's is claimed in [onLocated]
        // below, as soon as the CLI has named it.
        LiveTranscripts.claim(command.nativeSessionId, sessionId)
        val startedAt = newRun.startedAt.toEpochMilli()
        log.beginRun()
        log.append(
            AgentEvent.RunStarted(
                provider = account.provider.id,
                account = account.name,
                home = account.home,
                model = account.model,
                reasoning = account.reasoning,
                nativeSessionId = command.nativeSessionId,
                argv = McpServers.redactArgv(command.argv),
                seededFromHandoff = seededFromHandoff,
                at = startedAt,
            ),
        )

        val context = RunContext(
            projectDir = projectDir.toPath(),
            home = own.homePath,
            nativeSessionId = command.nativeSessionId,
            startedAt = startedAt,
            // Everything nop is following *except* this run. It is what stops the tailer adopting
            // the transcript of another agent tab on the same project — see [LiveTranscripts].
            foreign = { id -> id != newRun.nativeSessionId && LiveTranscripts.isForeign(id, sessionId) },
            // A conversation this session has already written down: the tab came back from the
            // state file, or was reopened from the picker. Its transcript is not news, and reading
            // it as though it were would rename the tab back to whatever the CLI last called it. A
            // resume into a log with nothing in it — a vendor session nop has never followed — still
            // replays, because there the history is the whole point.
            resumingLoggedWork = (resumeId != null || carried != null) && log.hadHistory,
            joinAt = carried?.transcriptPath?.let { Path.of(it) to (carried.transcriptOffset ?: 0L) },
            pid = { terminal.pid() },
            knownNativeSessionId = { newRun.nativeSessionId },
            resolveNativeSessionId = command.env[CodexLaunch.SOCKET_ENV]?.let { socket ->
                {
                    val id = if (terminal.running) runCatching { CodexControl.conversation(own, socket, newRun.nativeSessionId) }.getOrNull() else null
                    SwingUtilities.invokeLater {
                        if (run === newRun && !ended) {
                            newRun.controlReady = id != null
                            newRun.startupQuestion = if (id == null) terminal.codexStartupQuestion() else null
                            refreshActivity(tracker)
                        }
                    }
                    id
                }
            },
        )
        val tailer = if (account.usePi) PiTailer() else when (account.provider) {
            Provider.Anthropic, Provider.Local -> ClaudeTailer(own.homePath)
            Provider.OpenAI -> CodexTailer(own.homePath) { terminal.recordCodexMessage(it) }
            Provider.Antigravity -> AntigravityTailer(own.homePath)
        }
        newRun.follower = TranscriptFollower(
            tailer = tailer,
            run = context,
            log = log,
            onEvent = { event ->
                if (event !is AgentEvent.SessionTitled) {
                    log.append(event)
                }
                if (event is AgentEvent.AssistantMessage) {
                    event.blocks.filterIsInstance<Block.Text>().forEach { terminal.recordAssistantText(it.text) }
                    if (account.provider == Provider.Local && event.at >= startedAt) {
                        SwingUtilities.invokeLater { if (run === newRun && !ended) noteReasoning(event) }
                    }
                }
                if (event is AgentEvent.ModelObserved && event.at >= startedAt) {
                    SwingUtilities.invokeLater { if (run === newRun) observeModel(newRun, event) }
                }
                // The CLI names its own session a turn or two in. That name says far more about
                // which of three open tabs this is than the account does.
                if (event is AgentEvent.SessionTitled) {
                    titleFromTranscript(event.title, seededFromHandoff, event.at)
                }
                if (event is AgentEvent.UserMessage) {
                    titleFromPrompt(event.text, seededFromHandoff, event.at)
                }
                if (event is AgentEvent.UserMessage && event.at >= startedAt - 5000) {
                    newRun.userPromptSubmitted = true
                }
                // A question lasts until answered or its turn ends — see [ActivityTracker].
                // Historical transcript lines replayed on reopening a past session do not describe
                // live work in this run.
                if (event.at >= startedAt - 5000 && (event is AgentEvent.ToolStarted || event is AgentEvent.ToolFinished ||
                    event is AgentEvent.UserMessage || event is AgentEvent.AssistantMessage)
                ) {
                    synchronized(tracker) { tracker.onEvent(event) }
                    SwingUtilities.invokeLater { refreshActivity(tracker) }
                }
            },
            // A second RunStarted, logged the moment the transcript is found rather than at spawn.
            // Deliberate, not a duplicate: the log is append-only, and the path, the offset and —
            // for a provider that names its own session — the id simply do not exist yet when the
            // CLI is launched. Everything that reads runs takes the last one.
            onLocated = { path, offset ->
                if (tailer is CodexTailer) terminal.restoreCodexMessages(tailer.restoreMessagePhases(path, offset))
                newRun.transcriptPath = path
                val previous = newRun.nativeSessionId
                newRun.nativeSessionId = tailer.nativeSessionId() ?: previous
                // The id can change under a run twice: a Codex session is named only once its first
                // rollout line lands, and a `/clear` typed in either TUI moves the run to a new one.
                // Both have to be claimed, or the session nop is now following is one the tab next
                // door is free to adopt. The one left behind stays this tab's.
                if (newRun.nativeSessionId != previous) {
                    LiveTranscripts.claim(newRun.nativeSessionId, sessionId)
                }
                log.append(
                    AgentEvent.RunStarted(
                        provider = account.provider.id,
                        account = account.name,
                        home = account.home,
                        model = account.model,
                        reasoning = account.reasoning,
                        nativeSessionId = newRun.nativeSessionId,
                        transcriptPath = path.toString(),
                        transcriptOffset = offset,
                        argv = McpServers.redactArgv(command.argv),
                        seededFromHandoff = seededFromHandoff,
                        at = System.currentTimeMillis(),
                    ),
                )
            },
        )

        // The tailer has to be stopped from the thread that notices the exit, not from whoever
        // happens to look at the session next: the last records are written on the way out. Guarded
        // on still being the current run, so a dying TUI a switch has already replaced cannot end
        // the one that took its place.
        terminal.onExit = { code ->
            if (run === newRun && newRun.endReason == null && !switching) {
                endRun(EndReason.Exited)
                // A clean exit is the user leaving; anything else is the CLI falling over, and the
                // tab is where the evidence of that is. Off this thread before the tab goes, for
                // the same reason the quota watcher hops threads: closing disposes the very
                // terminal whose watcher is calling us, which is the UI thread's work.
                if (code == 0) SwingUtilities.invokeLater { onExited(this) }
            }
        }
        return newRun
    }

    init {
        // The follower can immediately post to the EDT. Publish it after the tab state is ready.
        run.follower?.start()
    }

    companion object {
        /** What an agent tab is called before anything better is known. See [title]. */
        const val DEFAULT_TITLE: String = "Agent"

        /** Past the moment a title settles, so the re-read lands after it rather than just before. */
        private const val SETTLE_SLACK_MS = 50L

        /** How long a limit phrase waits for the transcript to catch up. See [quotaWatcher]. */
        private const val QUOTA_SETTLE_MS = 3_000

        /**
         * How close a reset has to be for a wall to be waited out rather than handed over. A few
         * minutes idle is cheaper than a conversation traded for a summary of it.
         */
        internal val WAIT_FOR_RESET: Duration = Duration.ofMinutes(10)

        /** Past the reset before the watcher listens again, so the poller has had a chance to see it. */
        private const val REARM_SLACK_MS = 5_000

        /**
         * Past the reset before nop types anything: long enough for a CLI that resumes by itself to
         * have started, and for the poller to have read the window as rolled over.
         */
        private val RESUME_SLACK: Duration = Duration.ofSeconds(60)

        /** How long to wait again when nothing says when a spent account resets. */
        internal val RESUME_RECHECK: Duration = Duration.ofMinutes(15)

        /** How long to wait again when the tab cannot take a message yet — asking a question, say. */
        private val RESUME_RETRY: Duration = Duration.ofMinutes(1)

        /** What nop types into a CLI whose wall has lifted. */
        internal const val RESUME_PROMPT: String =
            "Your usage limit has reset. Carry on with what you were doing."

        /**
         * How each prompt nop types into a CLI, or starts one with, begins: a delivered message, the
         * prompt that resumes a run, a handover's opening line. The terminal paints every other prompt
         * the CLI echoes as the user's.
         */
        private val NOP_PROMPTS = listOf(AgentMessages.ENVELOPE_START, RESUME_PROMPT, Handoff.SEED_START)
    }
}
