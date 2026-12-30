package iondrive.nop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.Canvas
import iondrive.nop.ShortPath
import iondrive.nop.agent.Account
import iondrive.nop.agent.AgentMessages
import iondrive.nop.agent.AgentSession
import iondrive.nop.agent.HandoverDraft
import iondrive.nop.agent.LocalModel
import iondrive.nop.agent.UsageReading
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.CheckboxRow
import org.jetbrains.jewel.ui.component.Link
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip

/**
 * The one row of nop's own chrome above a running agent TUI.
 *
 * It exists for handing over mid-session: you are in a Codex session and want to be in a Claude
 * one, carrying the work across. The post-exit panel offers that only once the CLI has quit — and
 * quitting is precisely what you do *not* want to do when the reason to switch is that this
 * provider is going badly.
 *
 * Collapsed it is a single line saying what the agent is doing and naming the account. Expanded it
 * lists available accounts with what each has left, because "which one instead" is the same question the
 * usage strip answers. The list is drawn inline rather than in a popup: the terminal below is a
 * heavyweight AWT component, and Compose composites popups underneath it, so a menu opened here would
 * simply not be on screen.
 *
 * It is also where a handover nop made *by itself* owns up to having made one — see
 * [AgentSession.autoHandover]. A tab whose provider changed under it while the user was in another
 * window is otherwise indistinguishable from a tab they have misremembered.
 */
@OptIn(
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class,
)
@Composable
fun AgentSessionBar(
    session: AgentSession,
    accounts: List<Account>,
    readings: Map<String, UsageReading>,
    modelsFor: (Account) -> List<String> = { it.provider.fallbackModels },
    onUpdateAccount: ((Account) -> Unit)? = null,
    onHandOver: (HandoverDraft) -> Unit,
) {
    val handoverAccounts = remember(accounts, session.account) {
        handoverAccountsFor(session.account, accounts)
    }
    // Open again on coming back to a tab with a handover prompt still unsent, so it is in view.
    var expanded by remember(session.sessionId) { mutableStateOf(session.run.barDraft != null) }
    val run = session.run
    // Reset per run, so the confirmation belongs to the command actually on the clipboard rather
    // than to one copied before a handoff changed which account is running.
    var copied by remember(session.id) { mutableStateOf(false) }
    val tint = if (JewelTheme.isDark) ProjectIconTintDark else ProjectIconTintLight

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(JewelTheme.globalColors.panelBackground)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // What the agent is doing, in words and with a time, first in the row. The strip's mark
            // says the same in a glyph; this is where "since when" fits, which is the half of it that
            // says whether a question has been waiting a minute or all night.
            val isDark = JewelTheme.isDark
            val activity = session.activity
            val statusColors = remember(isDark) { AgentStatusColors(isDark) }
            AgentStatusMark(
                activity = activity,
                unseen = false,
                since = session.activitySince,
                isDark = isDark,
            )
            Text(
                activityText(activity, session.activitySince, rememberNow(), session.hasWorked),
                color = statusColors.label(activity, isDark) ?: AgentMuted,
                maxLines = 1,
            )
            Text("·", color = AgentMuted)
            Text(
                session.account.name + (if (session.account.usePi) " · Pi" else "") + (if (session.isPrivate) " (private)" else ""),
                color = AgentMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // Which checkout the CLI is actually running in, which nothing on this screen used to
            // say. A session is started from whichever project tab is in front, the panel below is
            // the vendor's own full-screen UI, and the tab above it is named after the conversation
            // — so an agent launched from the wrong project looked exactly like one launched from
            // the right one, and stayed that way for as long as nobody checked. It takes the slack
            // in the row rather than the account name: the account is a short label that is always
            // whole, and a path is the thing that needs the room.
            Text(
                ShortPath.of(session.projectDir.toPath()),
                color = AgentMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // The one thing nop cannot do for you, offered as the command that does it. A vendor
            // keeps a session's transcript beside the credentials of the account that wrote it, so
            // a session nop ran under one account is not in the store a bare `claude` reads — and
            // nothing nop does to its own state changes where that CLI looks. See
            // [AgentSession.resumeCommand].
            // The actions keep to one line whatever the width: in a narrow window the ones used least
            // give way (see [actionsDropOrder]) rather than each being squeezed into a column of
            // letters that makes the whole bar tall.
            val resume = session.resumeCommand()
            val showHandover = handoverAccounts.isNotEmpty()
            val slots = listOfNotNull(
                Action.Resume.takeIf { resume != null },
                Action.Snip,
                Action.Summary,
                Action.HandOver.takeIf { showHandover },
            )
            OneLineActions(spacing = 8.dp, dropOrder = slots.sortedBy { it.dropRank }.map { slots.indexOf(it) }) {
                for (slot in slots) when (slot) {
                    Action.Resume -> Text(
                        if (copied) "Copied" else "Copy resume command",
                        color = AgentMuted,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.clickable {
                            Toolkit.getDefaultToolkit().systemClipboard
                                .setContents(StringSelection(resume), null)
                            copied = true
                        },
                    )
                    Action.Snip -> Tooltip(tooltip = { Text("Select an area of the screen to show the agent (Ctrl+Shift+S)") }) {
                        Text(
                            "Snip area",
                            color = AgentMuted,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.clickable { session.session.snipArea() },
                        )
                    }
                    Action.Summary -> Tooltip(tooltip = { Text("Read a snapshot of prompts and replies, without tools or thinking") }) {
                        CheckboxRow(
                            text = "Summary",
                            checked = session.summary.shown,
                            onCheckedChange = { session.summary.toggle() },
                        )
                    }
                    Action.HandOver -> Row(
                        modifier = Modifier.clickable { expanded = !expanded },
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Hand over", color = AgentMuted, maxLines = 1, softWrap = false)
                        Canvas(Modifier.size(9.dp)) { drawDisclosure(tint, collapsed = !expanded) }
                    }
                }
            }
        }

        // Above the list rather than below it: it is news about the run that is on screen now, and
        // it explains why the account named in the row above is not the one this tab was started
        // on. Dismissed by reading it, which is all there is to do about it.
        run.modelAuthorization.change?.let { change ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Codex changed to ${change.observed.model} without a model selection. " +
                        if (change.restored) "Restored ${change.expected.model} for subsequent turns."
                        else "Restoring ${change.expected.model}; messages continue to be delivered.",
                    color = AgentMuted,
                    modifier = Modifier.weight(1f),
                )
                Text("Dismiss", color = AgentMuted, modifier = Modifier.clickable { run.modelAuthorization.dismiss() })
            }
        }
        session.autoHandover?.let { note ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "${note.from} hit its ${note.kind} — ${note.to} picked the work up from a " +
                        "summary of that run.",
                    color = ChangeColors.MODIFIED,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "Dismiss",
                    color = AgentMuted,
                    modifier = Modifier.clickable { session.dismissAutoHandover() },
                )
            }
        }

        session.refusedReasoning?.let { refused ->
            RefusedReasoningNotice(
                accountName = session.account.name,
                refused = refused,
                onUse = { level ->
                    // The configured account, not the run's copy of it: other settings may have changed since.
                    accounts.firstOrNull { it.name == session.account.name }
                        ?.let { onUpdateAccount?.invoke(it.copy(reasoning = level)) }
                    session.reopenWithReasoning(level)
                },
                onDismiss = { session.dismissRefusedReasoning() },
            )
        }

        // A tab sitting at its wall on purpose looks exactly like one that died there; this says
        // which, and when it will be told to carry on.
        session.resumeWait?.let { wait ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val at = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
                    .format(wait.resumeAt.atZone(java.time.ZoneId.systemDefault()))
                Text(
                    "${wait.account} hit its ${wait.kind} — " +
                        (if (wait.resetKnown) "it resets at $at, and nop will tell it to resume then."
                        else "nothing says when it resets; nop checks again at $at and tells it to resume."),
                    color = ChangeColors.MODIFIED,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "Don't resume",
                    color = AgentMuted,
                    modifier = Modifier.clickable { session.cancelResume() },
                )
            }
        }

        if (expanded && handoverAccounts.isNotEmpty()) {
            Text(
                "Ends this run, writes a summary of it, and opens the chosen account on that summary " +
                    "with a prompt you can edit first.",
                color = AgentMuted,
                modifier = Modifier.padding(top = 4.dp, bottom = 6.dp),
            )
            val pending = run.barDraft
            if (pending != null) {
                HandoverPromptEditor(
                    draft = pending,
                    actionLabel = "Hand over",
                    onConfirm = { edited ->
                        run.barDraft = null
                        expanded = false
                        onHandOver(edited)
                    },
                    onCancel = { run.barDraft = null },
                    onEdit = { text -> run.barDraft = run.barDraft?.copy(prompt = text) },
                )
            } else {
                key(session.id) {
                    HandoverProviderList(
                        accounts = handoverAccounts,
                        readings = readings,
                        modelsFor = modelsFor,
                        actionLabel = "Hand over",
                        privateOnly = session.isPrivate,
                        messages = AgentMessages.maySend(session),
                        onHandOver = { target, isPrivate, messages ->
                            run.barDraft = session.handoverDraft(target, isPrivate).copy(messages = messages)
                        },
                        onUpdateAccount = onUpdateAccount,
                    )
                }
            }
            Box(modifier = Modifier.padding(bottom = 2.dp))
        }
    }
}

/**
 * Says which reasoning levels a local account's server takes, after it refused a turn over one it
 * does not, and offers to save one of them to the account and reopen the conversation with it.
 */
@Composable
internal fun RefusedReasoningNotice(
    accountName: String,
    refused: LocalModel.RefusedReasoning,
    onUse: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "$accountName's server does not accept reasoning level ${refused.level}. It accepts " +
                "${refused.supported.joinToString(", ")}; set the account's reasoning to one of these, then send your message again.",
            color = ChangeColors.MODIFIED,
            modifier = Modifier.weight(1f),
        )
        refused.choices.forEach { level -> Link("Use $level", onClick = { onUse(level) }) }
        Text("Dismiss", color = AgentMuted, modifier = Modifier.clickable(onClick = onDismiss))
    }
}

/** The actions at the end of the session bar. [dropRank]: the lower, the sooner it gives way to a narrow window. */
private enum class Action(val dropRank: Int) {
    Resume(0),
    Snip(1),
    Summary(2),
    HandOver(3),
}

/**
 * [content]'s items side by side on one line, each at its natural width. When they do not all fit
 * the width there is, items are left out in [dropOrder] (indices into [content]'s items) until the
 * rest do — never squeezed, so the line is never taller than its tallest item. Takes only the width
 * the items it shows need, leaving the rest of a [Row] to whatever is weighted there.
 */
@Composable
internal fun OneLineActions(spacing: Dp, dropOrder: List<Int>, content: @Composable () -> Unit) {
    Layout(content = content) { measurables, constraints ->
        val gap = spacing.roundToPx()
        val placeables = measurables.map { it.measure(Constraints(maxHeight = constraints.maxHeight)) }
        val shown = BooleanArray(placeables.size) { true }
        fun width() = placeables.indices.filter { shown[it] }
            .let { idx -> idx.sumOf { placeables[it].width } + gap * (idx.size - 1).coerceAtLeast(0) }
        val drops = dropOrder.filter { it in placeables.indices }.iterator()
        while (width() > constraints.maxWidth && drops.hasNext()) shown[drops.next()] = false
        val w = width().coerceIn(constraints.minWidth, constraints.maxWidth)
        val h = placeables.indices.filter { shown[it] }.maxOfOrNull { placeables[it].height } ?: 0
        layout(w, h.coerceIn(constraints.minHeight, constraints.maxHeight)) {
            var x = 0
            for (i in placeables.indices) if (shown[i]) {
                placeables[i].placeRelative(x, (h - placeables[i].height) / 2)
                x += placeables[i].width + gap
            }
        }
    }
}
