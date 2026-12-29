package iondrive.nop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import iondrive.nop.agent.Account
import iondrive.nop.agent.AgentMessages
import iondrive.nop.agent.AgentSessions
import iondrive.nop.agent.Handoff
import iondrive.nop.agent.PastSession
import iondrive.nop.agent.UsageReading
import org.jetbrains.jewel.ui.component.Text
import java.nio.file.Path
import javax.swing.JPanel

/**
 * The agent picker, or the selected conversation's live terminal or static reading view.
 * Controls sit above the terminal because its heavyweight AWT component covers Compose overlays.
 * Removing its SwingPanel from the composition leaves the widget and its process in [cards].
 */
@Composable
fun AgentPanel(
    state: AgentSessions,
    accounts: List<Account>,
    readings: Map<String, UsageReading>,
    sessions: List<PastSession>,
    /** The directory a session launched or resumed from here runs in. See [AgentPicker]. */
    projectDir: Path,
    cards: JPanel,
    modelsFor: (Account) -> List<String> = { it.provider.fallbackModels },
    onUpdateAccount: ((Account) -> Unit)? = null,
    onRemoveAccount: ((Account) -> Unit)? = null,
    onLaunch: (Account, isPrivate: Boolean, messages: Boolean?) -> Unit,
    onReopen: (PastSession) -> Unit,
    onSettings: () -> Unit,
) {
    val selected = state.selected
    var branch by remember { mutableStateOf<Pair<iondrive.nop.agent.AgentSession, iondrive.nop.agent.ConversationClick>?>(null) }
    DisposableEffect(selected, selected?.run) {
        val terminal = selected?.session
        if (selected != null && !selected.isPrivate) terminal?.onBranchHere = { click -> branch = selected to click }
        onDispose { terminal?.onBranchHere = null }
    }
    branch?.let { (source, click) ->
        ConversationBranchDialog(source, click, state, accounts, onClose = { branch = null })
    }
    if (selected == null) {
        AgentPicker(
            accounts = accounts,
            readings = readings,
            sessions = sessions,
            projectDir = projectDir,
            modelsFor = modelsFor,
            onUpdateAccount = onUpdateAccount,
            onRemoveAccount = onRemoveAccount,
            messages = AgentMessages.autoDelivers(projectDir.toFile()),
            onLaunch = onLaunch,
            onReopen = onReopen,
            onSettings = onSettings,
        )
        return
    }

    // Dismissed per ending, not per session: dismissing the exit choices on a reopen, a fresh
    // start or a switch must not suppress them for the next run, which after a switch is a
    // different provider entirely.
    var dismissedAt by remember(selected.sessionId) { mutableStateOf(0L) }
    val showExit = selected.ended && !selected.handoverPending && selected.endedAt > dismissedAt
    LaunchedEffect(selected, selected.summary.shown) {
        if (!selected.summary.shown) selected.session.requestFocus()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        AgentSessionBar(
            session = selected,
            accounts = accounts,
            readings = readings,
            modelsFor = modelsFor,
            onUpdateAccount = onUpdateAccount,
            onHandOver = { draft -> state.handOver(selected, draft) },
        )
        if (selected.handoverPending) Text("Preparing handover…")
        selected.handoverError?.takeUnless { selected.handoverPending }?.let { Text("Handover failed. $it") }
        // What other agents have sent this one, held until the user delivers or discards it.
        AgentInbox(selected)
        SaveRequestPanel(selected)
        selected.quotaNotice?.takeIf { !selected.ended && !selected.handoverPending }?.let { notice ->
            AgentQuotaPanel(
                session = selected,
                notice = notice,
                accounts = accounts,
                readings = readings,
                modelsFor = modelsFor,
                onUpdateAccount = onUpdateAccount,
                onSwitch = { draft -> state.handOver(selected, draft) },
            )
        }
        if (showExit) {
            var fromScreenOnly by remember(selected, selected.endedAt) { mutableStateOf(false) }
            LaunchedEffect(selected, selected.endedAt) {
                fromScreenOnly = withContext(Dispatchers.IO) { Handoff.fromScreenOnly(selected.log) }
            }
            AgentExitPanel(
                session = selected,
                accounts = accounts,
                readings = readings,
                fromScreenOnly = fromScreenOnly,
                modelsFor = modelsFor,
                onUpdateAccount = onUpdateAccount,
                onReopen = {
                    dismissedAt = selected.endedAt
                    selected.reopen()
                },
                onStartFresh = {
                    dismissedAt = selected.endedAt
                    selected.startFresh()
                },
                onSwitch = { draft -> state.handOver(selected, draft) },
                onDismiss = { dismissedAt = selected.endedAt },
                onClose = { state.close(selected.sessionId) },
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            if (selected.summary.shown) {
                AgentSummaryView(selected.summary, selected.log.file, onBranchHere = { if (!selected.isPrivate) branch = selected to it })
            } else {
                TerminalView(selected, cards)
            }
        }
    }
}
