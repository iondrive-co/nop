package iondrive.nop.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import iondrive.nop.Log
import iondrive.nop.Settings
import iondrive.nop.ipc.Handover
import iondrive.nop.terminal.Adopted
import java.io.File

/**
 * The agent sessions open in one project, and which of them the Agent tab is showing.
 *
 * A cousin of [RunSessions][iondrive.nop.ui.RunSessions] rather than a sibling, and the difference
 * is the lifetime. The runs are owned by the composition that draws them, so they die with it; these
 * are handed out by [AgentSessionStore] and live as long as nop does, because a model half-way
 * through a refactor is not something to throw away because the user looked at another window. What
 * ends a session is closing its tab, closing the project, or quitting nop — see [disposeAll].
 *
 * Unlike the terminals, nothing is opened eagerly. A vendor CLI is a real account and real quota,
 * so it starts when the user picks one — with no session, the Agent tab shows the picker. The tabs
 * that were open when nop last exited are the one exception, and even they run nothing until looked
 * at: see [restore].
 */
class AgentSessions {
    private val _sessions = mutableStateListOf<AgentSession>()
    val sessions: List<AgentSession> get() = _sessions

    /**
     * The session on screen, or null for the picker. Null is a normal state, not an empty one: it
     * is how you get back to the list to start a second session beside the first.
     */
    var selectedId: String? by mutableStateOf(null)
        private set

    val selected: AgentSession? get() = _sessions.firstOrNull { it.sessionId == selectedId }

    /**
     * Who a session hands its work to when the account running it runs out — set by the window that
     * owns the configured accounts, and handed to every session this collection makes.
     *
     * A function rather than the list itself, and set rather than passed, because both ends move:
     * the accounts are edited in a dialog that is reachable while sessions run, and the sessions
     * outlive the composition that draws them (see [AgentSessionStore]). A list captured at [open]
     * would be the list as it stood when that tab was started, which is the one answer nobody wants
     * an hour later.
     */
    var handoverTarget: (Account) -> Account? = { _ -> null }

    /**
     * Whether the poller's last reading agrees an account has run out, for the sessions to check
     * before they believe their own terminals. Set from the same place as [handoverTarget], and for
     * the same reason it is a function: the readings are refreshed on a timer that outlives nothing
     * and belongs to nobody in particular. See [AgentSession.hasRunOut].
     */
    var hasRunOut: (Account) -> Boolean? = { _ -> null }

    /** When an account can be served again, by the same readings. See [AgentSession.spentUntil]. */
    var spentUntil: (Account) -> java.time.Instant? = { _ -> null }

    /** Whether an account waits out its wall and is told to resume. See [Account.resumeAfterReset]. */
    var resumesAfterReset: (Account) -> Boolean = { _ -> false }

    /**
     * Launches [account] at [dir] as a new session and shows it, in the tab the picker was in.
     *
     * The picker is how a session is started, so the tab it was showing in is the tab the session
     * belongs in: leaving it there as well would put two tabs in the strip for one press, the
     * picker on one side of the new session and the "+" that opened it on the other. The "+" is how
     * an empty one comes back — see [pickerTabVisible].
     */
    fun open(
        dir: File,
        account: Account,
        seed: String? = null,
        resumeId: String? = null,
        /** HEAD as the caller sees it now — see [AgentSession.baselineSha]. */
        baselineSha: String? = null,
        /** The name the tab starts under, and whether the user chose it. See [reopen]. */
        title: String? = null,
        titleByUser: Boolean = false,
        /** Keeps the session in memory only. Throws when this computer cannot. See [PrivateRun]. */
        isPrivate: Boolean = false,
        /** Whether the tab may message others, or null to follow the project. See [AgentMessages.maySend]. */
        messages: Boolean? = null,
    ): AgentSession =
        open(dir, account, seed, resumeId, baselineSha, title, titleByUser, if (isPrivate) PrivateRun.create() else null, messages)

    private fun open(
        dir: File,
        account: Account,
        seed: String?,
        resumeId: String?,
        baselineSha: String?,
        title: String?,
        titleByUser: Boolean,
        privateRun: PrivateRun?,
        messages: Boolean? = null,
    ): AgentSession {
        val session = AgentSession(
            dir,
            account,
            seed,
            resumeId,
            restoredTitle = title,
            titleByUser = titleByUser,
            baselineSha = baselineSha,
            handoverTarget = { from -> handoverTarget(from) },
            hasRunOut = { of -> hasRunOut(of) },
            spentUntil = { of -> spentUntil(of) },
            resumesAfterReset = { of -> resumesAfterReset(of) },
            onExited = { ended -> close(ended.sessionId) },
            privateRun = privateRun,
            messages = AgentMessages.choice(dir, messages),
        )
        // A new tab has a new log, and this is the only name in it until the CLI offers one. Without
        // it the name would be gone the next time this conversation is reopened from the picker.
        if (title != null && session.title == title) {
            session.log.append(AgentEvent.SessionTitled(title, System.currentTimeMillis(), byUser = titleByUser))
        }
        _sessions.add(session)
        selectedId = session.sessionId
        pickerTabVisible = false
        return session
    }

    /**
     * Opens [past] from the picker as a new tab resuming its conversation, under the name it had.
     *
     * A name the user typed stays theirs. One the CLI or a first request gave it is only the starting
     * point, and the CLI can still replace it, as it could in the tab this one continues.
     */
    fun reopen(past: PastSession, dir: File, account: Account, baselineSha: String? = null): AgentSession =
        open(
            dir = dir,
            account = account,
            resumeId = past.lastNativeSessionId,
            baselineSha = baselineSha,
            title = past.title,
            titleByUser = past.titleByUser,
        )

    fun select(id: String?) {
        if (id == null || _sessions.any { it.sessionId == id }) selectedId = id
    }

    /**
     * Hands [source]'s work over as [draft] says: in its own tab, or, going from an ordinary session to a
     * private one, in a private tab that takes its place. The ordinary one's record is on disk and can
     * only go on being kept there, so it is closed like any other and stays among the earlier sessions.
     */
    fun handOver(source: AgentSession, draft: HandoverDraft) {
        if (!draft.isPrivate || source.isPrivate) {
            source.handOver(draft.target, draft = draft)
            return
        }
        val privateRun = runCatching { PrivateRun.create() }.getOrElse {
            source.handoverError = it.message ?: it.javaClass.simpleName
            return
        }
        val wasStarted = source.run.session.isStarted
        val colors = source.run.session.themeColors
        source.handOver(draft.target, draft = draft, into = privateRun, start = { seed, _ ->
            val index = _sessions.indexOf(source)
            check(index >= 0) { "The outgoing tab is no longer open" }
            val shown = selectedId
            val opened = open(source.projectDir, draft.target, seed, null, source.baselineSha, source.title, source.titleIsUsers, privateRun)
            close(source.sessionId)
            move(_sessions.indexOf(opened), index)
            if (shown != source.sessionId) selectedId = shown
            if (wasStarted) opened.startTerminal(colors)
        }).whenComplete { _, error -> if (error != null) privateRun.close() }
    }

    /** The caller creates the native branch off the UI thread before shelving the source. */
    fun branch(source: AgentSession, point: ConversationBranchPoint, nativeId: String?, question: String): AgentSession {
        require(question.isNotBlank())
        check(source in _sessions) { "The original conversation has been closed." }
        check(!source.isPrivate) { "A private session cannot be branched." }
        val index = _sessions.indexOf(source)
        source.shelveForBranch()
        return open(source.projectDir, point.account, seed = question, resumeId = nativeId,
            baselineSha = source.baselineSha, title = "${source.title} · branch", titleByUser = true,
            messages = source.messagesOthers).also {
            it.log.append(AgentEvent.ConversationBranched(source.sessionId, point.conversation, point.boundary, System.currentTimeMillis()))
            close(source.sessionId)
            move(_sessions.indexOf(it), index)
        }
    }

    /**
     * Whether [restore] has already run for this project. Once per nop run, not once per look at the
     * project: this collection outlives the composition that draws it (see [AgentSessionStore]), so
     * coming back to the project — or the accounts being re-read behind the settings dialog — must
     * not put a second copy of every tab in the strip.
     */
    private var restored = false

    /**
     * Puts back the agent tabs [rows] records, in order, each resuming the conversation it was in.
     *
     * Nothing is selected afterwards, for the same reason a restored run or git log isn't: bringing
     * the strip back is one claim, and deciding which session the user wants to be looking at first
     * thing after a start is a different and worse one.
     *
     * Nothing is spawned here either, and that is not an accident of the implementation — a session
     * starts no PTY until the panel asks it for a widget, so the CLI behind a restored tab is run
     * when the user opens that tab and not before. Six sleeping tabs cost six event-log handles.
     *
     * A row whose account is no longer configured is skipped: the row names which quota to spend,
     * and an account the user has since deleted is not one nop may pick a replacement for.
     */
    fun restore(rows: List<Settings.OpenAgent>, dir: File, accounts: List<Account>) {
        if (restored) return
        restored = true
        // Logged even when there is nothing, because "no tabs came back" has two causes that look
        // identical on screen — a state file with no rows in it, and a restore that never ran — and
        // only one of them is a bug.
        Log.info("restoring ${rows.size} agent tab(s) in ${dir.name}")
        put(rows, dir, accounts, reorder = true)
    }

    /**
     * Adds the agent tabs [rows] records after the ones open, as [restore] does but at any time: tabs
     * a synced project's takeover brought from another machine, or ones it gave up and got back. A
     * tab already open is left as it is.
     */
    fun addRestored(rows: List<Settings.OpenAgent>, dir: File, accounts: List<Account>) {
        val fresh = rows.filter { row -> _sessions.none { it.sessionId == row.sessionId } }
        if (fresh.isEmpty()) return
        Log.info("adding ${fresh.size} agent tab(s) in ${dir.name}")
        put(fresh, dir, accounts, reorder = false)
    }

    private fun put(rows: List<Settings.OpenAgent>, dir: File, accounts: List<Account>, reorder: Boolean) {
        // A tab carried across a restart is already here (see [adopt]). It keeps its place in the
        // strip, which is the place its row has, so the strip is put in row order once all are in.
        val carried = _sessions.toList()
        rows.forEach { row ->
            if (_sessions.any { it.sessionId == row.sessionId }) return@forEach
            val account = accounts.firstOrNull {
                it.name == row.account && it.provider.id == row.provider
            }
            if (account == null) {
                Log.warn("not restoring agent tab ${row.title}: no account called ${row.account}")
                return@forEach
            }
            Log.info("restoring agent tab ${row.title} on ${row.account}")
            _sessions.add(
                AgentSession(
                    projectDir = dir,
                    account = if (row.authorizedModel.isNotBlank()) account.copy(
                        model = row.authorizedModel,
                        reasoning = row.authorizedReasoning.takeIf { it.isNotBlank() },
                    ) else account,
                    resumeId = if (account.provider.usesClaude) {
                        EventLog.ownConversation(row.sessionId, row.nativeSessionId)
                    } else {
                        row.nativeSessionId.takeIf { it.isNotBlank() }
                    },
                    seed = row.pendingStart?.takeIf { row.nativeSessionId.isBlank() && it.isNotEmpty() },
                    sessionId = row.sessionId,
                    restoredTitle = row.title,
                    titleByUser = row.titleIsUsers,
                    baselineSha = row.baselineSha.takeIf { it.isNotBlank() },
                    // Read through this collection's own property rather than out of [accounts]
                    // above: that list is the one restoring matches names against, and a nomination
                    // has to follow the settings as they stand whenever the wall is actually hit.
                    handoverTarget = { from -> handoverTarget(from) },
                    hasRunOut = { of -> hasRunOut(of) },
                    spentUntil = { of -> spentUntil(of) },
                    resumesAfterReset = { of -> resumesAfterReset(of) },
                    onExited = { ended -> close(ended.sessionId) },
                    messages = row.messagesOthers,
                ),
            )
        }
        if (reorder && carried.isNotEmpty()) {
            val order = rows.map { it.sessionId }
            val sorted = _sessions.sortedBy { s -> order.indexOf(s.sessionId).let { if (it < 0) Int.MAX_VALUE else it } }
            if (sorted != _sessions.toList()) {
                _sessions.clear()
                _sessions.addAll(sorted)
            }
        }
        if (_sessions.isNotEmpty()) {
            pickerTabVisible = false
        }
        if (_sessions.any { it.inbox.any { held -> held.approved } }) AgentMessages.startPump()
    }

    /**
     * Puts back an agent tab whose CLI the last nop handed over across a restart, still running, and
     * starts reading its terminal at once — a CLI writing to a terminal nobody reads stops when the
     * PTY fills. See [Handover] and [AgentSession.handOff].
     *
     * Ahead of [restore], which then finds the tab already here and leaves it be. Shown again if it
     * was the one on screen, which is the one thing a restart the user did not ask to lose their place
     * in should not lose.
     */
    fun adopt(record: Handover.AgentRecord, adopted: Adopted, dir: File, account: Account): AgentSession {
        val session = AgentSession(
            projectDir = dir,
            account = account,
            sessionId = record.sessionId,
            restoredTitle = record.title,
            titleByUser = record.titleIsUsers,
            baselineSha = record.baselineSha?.takeIf { it.isNotBlank() },
            handoverTarget = { from -> handoverTarget(from) },
            hasRunOut = { of -> hasRunOut(of) },
            spentUntil = { of -> spentUntil(of) },
            resumesAfterReset = { of -> resumesAfterReset(of) },
            onExited = { ended -> close(ended.sessionId) },
            adoption = record to adopted,
            messages = record.messagesOthers,
        )
        // What the run was doing comes back with it; read it now rather than at the next title.
        session.refreshActivity(session.run.tracker)
        _sessions.add(session)
        if (record.selected) selectedId = session.sessionId
        session.persistInbox()
        pickerTabVisible = false
        return session
    }

    /**
     * Renames the tab behind [id]. The terminals have had this since they arrived, and an agent tab
     * needs it more: "claude-main" says which account is running, never which piece of work it is
     * doing, and two tabs on one account are otherwise indistinguishable.
     */
    fun rename(id: String, title: String) {
        _sessions.firstOrNull { it.sessionId == id }?.rename(title)
    }

    /**
     * Reorders a session from [from] to [to]. Out-of-bounds indices are ignored.
     */
    fun move(from: Int, to: Int) {
        if (from !in _sessions.indices || to !in _sessions.indices || from == to) return
        _sessions.add(to, _sessions.removeAt(from))
    }

    /**
     * Detaches the session behind [id] without closing or disposing it.
     * Used when moving a session to another project.
     * Returns the removed [AgentSession], or null if not found.
     */
    fun detach(id: String): AgentSession? {
        val idx = _sessions.indexOfFirst { it.sessionId == id }
        if (idx < 0) return null
        val session = _sessions.removeAt(idx)
        if (selectedId == id) {
            selectedId = (_sessions.getOrNull(idx) ?: _sessions.getOrNull(idx - 1))?.sessionId
        }
        if (_sessions.isEmpty()) {
            pickerTabVisible = true
        }
        return session
    }

    /**
     * Attaches an existing [session] (from another project) to this collection.
     * Re-wires its lifecycle callbacks to this collection and selects it.
     */
    fun attach(session: AgentSession) {
        if (_sessions.any { it.sessionId == session.sessionId }) return
        session.onExited = { ended -> close(ended.sessionId) }
        session.handoverTarget = { from -> handoverTarget(from) }
        session.hasRunOut = { of -> hasRunOut(of) }
        session.spentUntil = { of -> spentUntil(of) }
        session.resumesAfterReset = { of -> resumesAfterReset(of) }
        _sessions.add(session)
        selectedId = session.sessionId
        pickerTabVisible = false
    }

    /**
     * Whether the selector tab for the sessions ("Agent") is showing in the strip.
     *
     * Only shows if there are no sessions running. While sessions are running, session selection /
     * creation is accessible only from the "+" button, so the selector tab does not appear.
     */
    var pickerTabVisible: Boolean by mutableStateOf(true)
        private set

    /** Shows the picker without disturbing any running session. */
    fun showPicker() {
        selectedId = null
        if (_sessions.isEmpty()) {
            pickerTabVisible = true
        }
    }

    /** Takes the picker's tab out of the strip. The "+" is how it comes back. */
    fun hidePickerTab() {
        pickerTabVisible = false
    }

    /** Called when an open session closes, so the window can refresh that account's usage. */
    var onSessionClosed: ((Account) -> Unit)? = null

    /**
     * Kills the session behind [id] and drops it from the strip.
     *
     * Falls to a neighbour, the way closing a terminal does, and makes no empty tab on the way out.
     * When the last session closes, the selector tab returns to the strip.
     */
    fun close(id: String) {
        val idx = _sessions.indexOfFirst { it.sessionId == id }
        if (idx < 0) return
        val session = _sessions.removeAt(idx)
        session.dispose()
        Usage.invalidate(session.account)
        onSessionClosed?.invoke(session.account)
        if (selectedId == id) {
            selectedId = (_sessions.getOrNull(idx) ?: _sessions.getOrNull(idx - 1))?.sessionId
        }
        if (_sessions.isEmpty()) {
            pickerTabVisible = true
        }
    }

    /**
     * Kills every session in the project — the project's last tab closed, or nop exiting.
     *
     * Not a look at another window or another project tab: a running agent must not be something the
     * user can lose by clicking on the wrong thing. See [AgentSessionStore] for what calls this.
     */
    fun disposeAll() {
        _sessions.forEach { it.dispose() }
        _sessions.clear()
        selectedId = null
        pickerTabVisible = true
        // A project whose tabs were all closed gets them back from [restore] when it is next opened.
        restored = false
    }
}
