package iondrive.nop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import iondrive.nop.Settings
import iondrive.nop.agent.Account
import iondrive.nop.agent.ConversationSummaryState
import iondrive.nop.agent.ProjectSync
import iondrive.nop.agent.Provider
import iondrive.nop.agent.SyncFiles
import iondrive.nop.agent.SyncView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.Link
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Text
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant

/**
 * The agent pane of a project another machine holds, showing that machine's tabs as it last sent
 * them, each one's conversation readable and none of them running here, and the one way to have them
 * run here instead, which always asks first. [localTabs] counts this machine's own tabs, a click away
 * at [onShowLocal]; [onSetUpAccounts] opens the accounts, for a tab of one this machine lacks.
 */
@Composable
internal fun SyncViewerPanel(sync: ProjectSync, localTabs: Int, onShowLocal: () -> Unit, onSetUpAccounts: () -> Unit) {
    val view = sync.view
    var chosen by remember(sync) { mutableStateOf<String?>(null) }
    var confirming by remember(sync) { mutableStateOf(false) }
    val rows = view.rows
    val shown = rows.firstOrNull { it.sessionId == chosen } ?: rows.firstOrNull()
    Column(
        Modifier.fillMaxSize().background(JewelTheme.globalColors.panelBackground)
            .padding(bottom = LocalTerminalBottomInset.current),
    ) {
        SyncBanner(sync, view, localTabs, onShowLocal, onTakeOver = { confirming = true })
        Row(Modifier.fillMaxSize()) {
            Column(
                Modifier.width(240.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
            ) {
                if (rows.isEmpty()) {
                    Text(
                        if (view.pulled == 0) "Nothing fetched from ${sync.target} yet." else "No agent tabs are open there.",
                        color = AgentMuted,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
                rows.forEach { row -> ViewedRow(row, row.sessionId == shown?.sessionId) { chosen = row.sessionId } }
            }
            Box(Modifier.weight(1f).fillMaxHeight()) {
                if (shown != null) key(shown.sessionId) { ViewedConversation(sync, shown.sessionId, view.pulled) }
            }
        }
    }
    if (confirming) {
        TakeOverDialog(
            sync = sync,
            view = view,
            onConfirm = { onto ->
                confirming = false
                sync.takeOver(onto)
            },
            onCancel = { confirming = false },
            onSetUpAccounts = {
                confirming = false
                onSetUpAccounts()
            },
        )
    }
}

/**
 * The line over this machine's own tabs of a project another machine holds: they run here and are
 * sent nowhere until this machine takes the project over, and the other machine's tabs are a click
 * away at [onShowHeld].
 */
@Composable
internal fun SyncLocalBar(sync: ProjectSync, onShowHeld: () -> Unit) {
    val view = sync.view
    val holder = view.lease?.host?.ifEmpty { null } ?: "Another machine"
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "$holder holds this project's synced tabs. Tabs here stay on this machine, and join them when you take over.",
            color = AgentMuted,
            modifier = Modifier.weight(1f),
        )
        Link("Show $holder's tabs (${view.rows.size})", onClick = onShowHeld)
    }
    view.takenOverBy?.let {
        Text(
            "$it took this project over, so the tabs it took stopped here.",
            color = ChangeColors.CONFLICT,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
        )
    }
}

/** What stands in for the agent pane while the remote is first asked who holds the project. */
@Composable
internal fun SyncStartingPanel(sync: ProjectSync) {
    Box(Modifier.fillMaxSize().background(JewelTheme.globalColors.panelBackground).padding(16.dp)) {
        Text(
            sync.view.error?.let { syncProblem(sync.target, it) + "." }
                ?: "Checking with ${sync.target} whether another machine holds this project's agents…",
            color = AgentMuted,
        )
    }
}

/**
 * A line over the agent tabs of a synced project this machine runs, shown only when something is
 * worth saying: the remote has not answered yet, or has stopped answering, or a takeover left
 * something behind.
 */
@Composable
internal fun SyncStatusLine(sync: ProjectSync, starting: Boolean) {
    val view = sync.view
    val text = when {
        starting -> "Checking with ${sync.target} whether another machine holds this project's agents…"
        view.pending -> "Running this project's agents here, but ${sync.target} has not been told yet" +
            (view.error?.let { " ($it)" } ?: "") + ", so another machine may be running them too."
        view.error != null -> syncProblem(sync.target, view.error) + ". The tabs here are sent when it answers."
        else -> null
    }
    if (text != null) {
        Text(
            text,
            color = if (view.error != null) ChangeColors.CONFLICT else AgentMuted,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        )
    }
    view.notice?.let { notice ->
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Took over. $notice.", color = ChangeColors.CONFLICT, modifier = Modifier.weight(1f))
            Link("Dismiss", onClick = { sync.dismissNotice() })
        }
    }
}

@Composable
private fun SyncBanner(sync: ProjectSync, view: SyncView, localTabs: Int, onShowLocal: () -> Unit, onTakeOver: () -> Unit) {
    val border = if (JewelTheme.isDark) Color(0xFF393B40) else Color(0xFFD3D5DB)
    val since = sinceCheckIn(view)
    Column(
        Modifier.fillMaxWidth().padding(10.dp).clip(RoundedCornerShape(8.dp))
            .border(1.dp, border, RoundedCornerShape(8.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                view.lease?.let { "${it.host} is running this project's agents" } ?: "Another machine has this project's agents",
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            DefaultButton(onClick = onTakeOver, enabled = !view.busy) {
                Text(if (view.busy) "Taking over…" else "Take over")
            }
        }
        view.takenOverBy?.let {
            Text("$it took this project over, so the tabs it took stopped here.", color = ChangeColors.CONFLICT)
        }
        val lease = view.lease
        if (lease != null && since != null) {
            Text(
                "It last checked in with ${sync.target} ${ago(since)} ago" +
                    (if (since > STALE_SECONDS) ", so it may be off or asleep." else "."),
                color = AgentMuted,
            )
        }
        Text("Its tabs are shown here read-only. Taking over stops them there and starts them here.", color = AgentMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Tabs you open on this machine stay here until you take over, then join the synced ones.",
                color = AgentMuted,
                modifier = Modifier.weight(1f),
            )
            Link(if (localTabs == 0) "Open a tab here" else "This machine's tabs ($localTabs)", onClick = onShowLocal)
        }
        view.error?.let { Text(syncProblem(sync.target, it) + ".", color = ChangeColors.CONFLICT) }
    }
}

@Composable
private fun ViewedRow(row: Settings.OpenAgent, selected: Boolean, onClick: () -> Unit) {
    val highlight = if (JewelTheme.isDark) Color(0xFF2E436E) else Color(0xFFD5E1FF)
    Column(
        Modifier.fillMaxWidth().clickable(onClick = onClick)
            .background(if (selected) highlight else Color.Transparent)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    ) {
        Text(row.title.ifBlank { "Untitled" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val provider = Provider.entries.firstOrNull { it.id == row.provider }?.label ?: row.provider
        Text("$provider · ${row.account}", color = AgentMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * One tab's conversation as last fetched, read again when a fetch has brought a newer copy of it.
 */
@Composable
private fun ViewedConversation(sync: ProjectSync, sessionId: String, pulled: Int) {
    val fetched by produceState<Fetched?>(null, pulled) {
        value = withContext(Dispatchers.IO) {
            val log = sync.files.viewedLog(sessionId)
            Fetched(log, log?.let { runCatching { Files.size(it) to Files.getLastModifiedTime(it).toMillis() }.getOrNull() })
        }
    }
    val now = fetched ?: return
    val log = now.log
    if (log == null) {
        Box(Modifier.fillMaxSize().padding(16.dp)) {
            Text("No conversation has been fetched for this tab yet.", color = AgentMuted)
        }
        return
    }
    val state = remember { ConversationSummaryState() }
    val seen = remember { mutableStateOf(now.stamp) }
    LaunchedEffect(now.stamp) {
        if (now.stamp != seen.value) {
            seen.value = now.stamp
            state.refresh()
        }
    }
    AgentSummaryView(state, log, hint = "Take over to type in it")
}

private class Fetched(val log: Path?, val stamp: Pair<Long, Long>?)

/**
 * Asks once, however many tabs are open, before taking the project from the machine that holds it,
 * saying what that machine was working on next to what this checkout is. The holder's latest tabs
 * are fetched first, so what it asks about is what the takeover brings.
 *
 * Tabs that ran on an account this machine has none by the name of are named here by account, each
 * with the choice of a local account to carry on on: one of the same kind resumes the conversation,
 * one of another kind carries on from a handoff brief, as a handover does. Or they can stay running
 * on the other machine. Which account's quota a conversation spends is never picked for the user
 * across kinds: an account of the same kind is offered first, and with none the tabs stay unless
 * the user chooses. [onSetUpAccounts] is for setting up the account they ran on here instead.
 */
@Composable
private fun TakeOverDialog(
    sync: ProjectSync,
    view: SyncView,
    onConfirm: (Map<String, String>) -> Unit,
    onCancel: () -> Unit,
    onSetUpAccounts: () -> Unit,
) {
    val lease = view.lease
    var fetched by remember(sync) { mutableStateOf(false) }
    LaunchedEffect(sync) {
        sync.refresh().join()
        fetched = true
    }
    val unmatched by produceState<List<UnmatchedAccount>?>(null, sync, view.pulled, fetched) {
        if (!fetched) return@produceState
        value = withContext(Dispatchers.IO) {
            runCatching {
                sync.files.unmatchedAccounts(view.rows).map { (key, row) ->
                    UnmatchedAccount(key, row, view.rows.count { SyncFiles.accountKey(it) == key }, sync.files.accountsFor(row))
                }
            }.getOrDefault(emptyList())
        }
    }
    val onto = remember(sync) { mutableStateMapOf<String, String>() }
    // An account of the tabs' own kind is the one to carry on on unless the user says otherwise.
    LaunchedEffect(unmatched) {
        unmatched?.forEach { missing ->
            if (missing.key !in onto) missing.options.firstOrNull { it.provider.id == missing.row.provider }?.let { onto[missing.key] = it.name }
        }
    }
    val here by produceState<Pair<String, Boolean>?>(null, sync) {
        value = withContext(Dispatchers.IO) { runCatching { sync.localHead() to sync.localDirty() }.getOrNull() }
    }
    val holder = lease?.host ?: "the other machine"
    val tabs = view.rows.size
    DialogFrame(title = "Take over this project's agents?", onClose = onCancel, size = DpSize(520.dp, Dp.Unspecified)) {
        Text("Take over this project's agents?", fontWeight = FontWeight.SemiBold)
        if (!fetched || unmatched == null) {
            Text("Fetching the latest tabs from $holder…", color = AgentMuted)
        } else {
            val brought = when (tabs) {
                0 -> "$holder has no agent tabs open."
                1 -> "The tab $holder has open is fetched and started here."
                else -> "The $tabs tabs $holder has open are fetched and started here."
            }
            Text(
                "$brought The tabs open on this machine stay open beside them. $holder stops the tabs taken " +
                    "and becomes a read-only view the next time it checks in, within about a minute if it is " +
                    "running; if it is off, when it next starts.",
            )
        }
        view.error?.let { Text("Could not fetch from ${sync.target}: $it", color = ChangeColors.CONFLICT) }
        if (lease != null) {
            val theirs = lease.head.take(10).ifEmpty { "unknown" } + if (lease.dirty) ", with uncommitted changes" else ""
            Text("$holder's checkout: $theirs", color = AgentMuted)
        }
        val mine = here
        Text(
            "This checkout: " + when (mine) {
                null -> "reading…"
                else -> mine.first.take(10).ifEmpty { "unknown" } + if (mine.second) ", with uncommitted changes" else ""
            },
            color = AgentMuted,
        )
        if (lease != null && mine != null && lease.head.isNotEmpty() && mine.first.isNotEmpty() && lease.head != mine.first) {
            Text(
                "The two checkouts are at different commits: the agents will carry on here from conversations " +
                    "about the code as it is there.",
                color = ChangeColors.CONFLICT,
            )
        }
        if (lease?.dirty == true) {
            Text("Uncommitted changes there stay there: only the agents' conversations come across.", color = ChangeColors.CONFLICT)
        }
        unmatched.orEmpty().forEach { missing ->
            val what = if (missing.tabs == 1) "1 tab ran" else "${missing.tabs} tabs ran"
            val kind = providerLabel(missing.row.provider)
            val stay = "Leave ${if (missing.tabs == 1) "it" else "them"} running on $holder"
            val labels = missing.options.associateBy { account ->
                if (account.provider.id == missing.row.provider) account.name
                else "${account.name} (${account.provider.label}, from a handoff brief)"
            }
            Text("$what on $kind account ${missing.row.account}, which this machine does not have.", color = ChangeColors.CONFLICT)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) {
                    ChoicePicker(
                        label = "Carry on on",
                        options = labels.keys.toList() + stay,
                        selected = labels.entries.firstOrNull { it.value.name == onto[missing.key] }?.key ?: stay,
                        onSelect = { label ->
                            val account = labels[label]
                            if (account == null) onto.remove(missing.key) else onto[missing.key] = account.name
                        },
                    )
                }
                Link("Set up an account…", onClick = onSetUpAccounts)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            OutlinedButton(onClick = onCancel) { Text("Cancel") }
            DefaultButton(onClick = { onConfirm(onto.toMap()) }, enabled = fetched && unmatched != null) { Text("Take over") }
        }
    }
}

/** An account the holder's tabs ran on that this machine has none by the name of, and the local accounts that could carry on. */
private class UnmatchedAccount(val key: String, val row: Settings.OpenAgent, val tabs: Int, val options: List<Account>)

private fun providerLabel(id: String): String = Provider.entries.firstOrNull { it.id == id }?.label ?: id

/** Seconds since the holder last checked in, counted on from when the remote said, or null when it has not. */
@Composable
private fun sinceCheckIn(view: SyncView): Long? {
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            tick++
        }
    }
    @Suppress("UNUSED_VARIABLE") val ticking = tick
    val age = view.age ?: return null
    val checked = view.checked ?: return age
    return age + (Instant.now().epochSecond - checked.epochSecond).coerceAtLeast(0)
}

private fun ago(seconds: Long): String = when {
    seconds < 60 -> "${seconds}s"
    seconds < 3600 -> "${seconds / 60} min"
    seconds < 86_400 -> "${seconds / 3600} h ${seconds % 3600 / 60} min"
    else -> "${seconds / 86_400} days"
}

/** Three check-ins missed. */
private const val STALE_SECONDS = 90L

/**
 * A sync error as a sentence. Most already say what failed ("could not reach <host>: …"); only
 * those that do not are put in terms of [target], so the banner never says "could not reach" twice.
 */
internal fun syncProblem(target: String, error: String): String {
    val said = error.trim().removeSuffix(".")
    return when {
        said.startsWith(target) -> said
        said.startsWith("could not", ignoreCase = true) || target in said -> said.replaceFirstChar { it.uppercaseChar() }
        else -> "Could not sync with $target: $said"
    }
}
