package iondrive.nop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import iondrive.nop.agent.Account
import iondrive.nop.agent.AgentMessages
import iondrive.nop.agent.AgentSession
import iondrive.nop.agent.EndReason
import iondrive.nop.agent.HandoverDraft
import iondrive.nop.agent.QuotaNotice
import iondrive.nop.agent.UsageReading
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Text

/**
 * What appears when a run ends: why it ended, and what to do about it.
 *
 * It sits *over* the dead terminal rather than replacing it. The TUI's last frame is usually the
 * thing that answers the question the panel is asking — whether the work is finished, whether it
 * stopped mid-change, whether switching to another provider is worth doing — so covering it up
 * would hide the evidence at exactly the moment it is needed.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun AgentExitPanel(
    session: AgentSession,
    accounts: List<Account>,
    readings: Map<String, UsageReading>,
    fromScreenOnly: Boolean,
    modelsFor: (Account) -> List<String> = { it.provider.fallbackModels },
    onUpdateAccount: ((Account) -> Unit)? = null,
    onReopen: () -> Unit,
    onStartFresh: () -> Unit,
    onSwitch: (HandoverDraft) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val border = if (JewelTheme.isDark) Color(0xFF393B40) else Color(0xFFD3D5DB)
    val quota = session.run.quota
    val handoverAccounts = remember(accounts, session.account) {
        handoverAccountsFor(session.account, accounts)
    }
    val run = session.run

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(10.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(JewelTheme.globalColors.panelBackground)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(headline(session), fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = onDismiss) { Text("Dismiss") }
            OutlinedButton(onClick = onClose, modifier = Modifier.padding(start = 8.dp)) { Text("Close tab") }
        }

        if (quota != null) {
            Text(quota.line, color = AgentMuted)
            // The reset, from the poller rather than from the message: the CLI's own wording about
            // when a limit lifts is inconsistent, and the usage API says it exactly.
            readings[session.account.name]?.session?.eta()?.let {
                Text("${session.account.name} resets in $it", color = AgentMuted)
            }
        }

        if (session.run.conversationMissing) {
            Text(
                "Its transcript is no longer in ${session.account.home}, and no backup has it, so " +
                    "resuming would fail again. nop still has its own record of the session: carrying " +
                    "on from that starts ${session.account.name} on a summary of everything in it.",
                color = AgentMuted,
            )
        }

        if (fromScreenOnly) {
            // Said plainly, because it explains a first turn on the new provider that may be worse
            // than it looks: there was no transcript to read, so the summary is built from terminal
            // text and is less complete than a normal handoff.
            Text(
                "No transcript was readable for this run, so a handoff would be built from terminal " +
                    "output alone and will be less complete than usual.",
                color = ChangeColors.CONFLICT,
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Two ways back onto the same account, because they are different things. "Resume" lands
            // in the conversation that just ended; "New session" starts the CLI as a fresh shell would. A session that ended *because* it was
            // stuck, or because its work was done, wants the second one, and offering only the
            // first would make switching provider the sole way to get it.
            //
            // Resuming needs the vendor's own session id, and a run whose transcript was never
            // located hasn't got one — so with nothing to resume, the fresh start is the only
            // honest offer and takes the primary button.
            //
            // And a conversation whose transcript is gone has nothing to resume either, whatever its
            // id. The same account can still pick the work up from nop's own record, which is what a
            // handover to another provider would be built from anyway.
            if (session.run.conversationMissing) {
                DefaultButton(onClick = { run.exitDraft = session.handoverDraft(session.account) }) {
                    Text("Continue on ${session.account.name} from nop's record")
                }
                OutlinedButton(onClick = onStartFresh) { Text("New ${session.account.name} session") }
            } else if (session.run.nativeSessionId != null) {
                DefaultButton(onClick = onReopen) { Text("Resume ${session.account.name}") }
                OutlinedButton(onClick = onStartFresh) { Text("New ${session.account.name} session") }
            } else {
                DefaultButton(onClick = onStartFresh) { Text("New ${session.account.name} session") }
            }
        }

        val pending = run.exitDraft
        if (pending != null) {
            HandoverPromptEditor(
                draft = pending,
                actionLabel = if (pending.target.name == session.account.name) "Continue" else "Switch",
                onConfirm = { edited ->
                    run.exitDraft = null
                    onSwitch(edited)
                },
                onCancel = { run.exitDraft = null },
                onEdit = { text -> run.exitDraft = run.exitDraft?.copy(prompt = text) },
                modifier = Modifier.padding(top = 4.dp),
            )
        } else if (handoverAccounts.isNotEmpty()) {
            Text(
                "Or hand over to a provider:",
                color = AgentMuted,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(top = 4.dp),
            )
            key(session.id) {
                HandoverProviderList(
                    accounts = handoverAccounts,
                    readings = readings,
                    modelsFor = modelsFor,
                    actionLabel = "Switch",
                    privateOnly = session.isPrivate,
                    messages = AgentMessages.maySend(session),
                    onHandOver = { target, isPrivate, messages ->
                        run.exitDraft = session.handoverDraft(target, isPrivate).copy(messages = messages)
                    },
                    onUpdateAccount = onUpdateAccount,
                )
            }
        }
    }
}

/**
 * A usage limit nothing took over from, above a CLI that is still running. Staying on the same
 * account is the first choice and touches nothing; the accounts to hand over to open on request.
 */
@Composable
fun AgentQuotaPanel(
    session: AgentSession,
    notice: QuotaNotice,
    accounts: List<Account>,
    readings: Map<String, UsageReading>,
    modelsFor: (Account) -> List<String> = { it.provider.fallbackModels },
    onUpdateAccount: ((Account) -> Unit)? = null,
    onSwitch: (HandoverDraft) -> Unit,
) {
    val border = if (JewelTheme.isDark) Color(0xFF393B40) else Color(0xFFD3D5DB)
    val run = session.run
    val others = remember(accounts, session.account) {
        handoverAccountsFor(session.account, accounts).filter { it.name != session.account.name }
    }
    var choosing by remember(run, notice) { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(10.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(JewelTheme.globalColors.panelBackground)
            .border(1.dp, border, RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text("${session.account.name} ran out: ${notice.hit.kind}", fontWeight = FontWeight.SemiBold)
        Text(notice.hit.line, color = AgentMuted)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DefaultButton(onClick = {
                run.exitDraft = null
                session.dismissQuotaNotice()
            }) { Text("Stay on ${session.account.name}") }
            if (others.isNotEmpty() && !choosing) {
                OutlinedButton(onClick = { choosing = true }) { Text("Hand over…") }
            }
        }
        val pending = run.exitDraft
        if (choosing && pending != null) {
            HandoverPromptEditor(
                draft = pending,
                actionLabel = "Switch",
                onConfirm = { edited ->
                    run.exitDraft = null
                    onSwitch(edited)
                },
                onCancel = { run.exitDraft = null },
                onEdit = { text -> run.exitDraft = run.exitDraft?.copy(prompt = text) },
                modifier = Modifier.padding(top = 4.dp),
            )
        } else if (choosing) {
            key(session.id) {
                HandoverProviderList(
                    accounts = others,
                    readings = readings,
                    modelsFor = modelsFor,
                    actionLabel = "Switch",
                    privateOnly = session.isPrivate,
                    messages = AgentMessages.maySend(session),
                    onHandOver = { target, isPrivate, messages ->
                        run.exitDraft = session.handoverDraft(target, isPrivate).copy(messages = messages)
                    },
                    onUpdateAccount = onUpdateAccount,
                )
            }
        }
    }
}

/** Why the run ended, in the terms the user would use about it. */
private fun headline(session: AgentSession): String = if (session.run.conversationMissing) {
    "The conversation this tab resumes is gone"
} else when (session.run.endReason) {
    EndReason.Quota -> "${session.account.name} ran out: ${session.run.quota?.kind ?: "usage limit"}"
    EndReason.Killed -> "${session.account.name} was stopped"
    EndReason.Switched -> "${session.account.name} was replaced"
    EndReason.Exited, null -> {
        val code = session.run.session.exitCode
        if (code == null || code == 0) "${session.account.name} exited" else "${session.account.name} exited ($code)"
    }
}
