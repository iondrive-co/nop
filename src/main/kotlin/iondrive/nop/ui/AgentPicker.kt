package iondrive.nop.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import iondrive.nop.ShortPath
import iondrive.nop.agent.Account
import iondrive.nop.agent.CliTools
import iondrive.nop.Ago
import iondrive.nop.agent.DEFAULT_CHOICE
import iondrive.nop.agent.handoverTarget
import iondrive.nop.agent.PastSession
import iondrive.nop.agent.Provider
import iondrive.nop.agent.UsageReading
import java.nio.file.Path
import org.jetbrains.jewel.ui.component.Link
import org.jetbrains.jewel.ui.component.Text

/** The grey secondary text uses throughout the agent panels. */
internal val AgentMuted = ChangeColors.UNTRACKED

/**
 * What the Agent tab shows with no session open: the accounts you can launch.
 *
 * It is a picker rather than an empty panel because the choice it asks for is the one that matters
 * — which account, and so which quota and which model the next hour of work comes out of.
 *
 * It names [projectDir] as well, because there is a second choice being made here that nobody is
 * asked about: a session starts in whichever project tab happens to be in front. Get that wrong and
 * the CLI comes up in the wrong checkout and works across the boundary into the right one, which
 * looks like nothing at all until you go back to the project you thought you were in.
 */
@Composable
fun AgentPicker(
    accounts: List<Account>,
    readings: Map<String, UsageReading>,
    sessions: List<PastSession>,
    /** Where launching or resuming from here runs the CLI — this project's repository root. */
    projectDir: Path,
    modelsFor: (Account) -> List<String> = { it.provider.fallbackModels },
    /** Saves model and reasoning choices as the account's own, as the handover cards do. */
    onUpdateAccount: ((Account) -> Unit)? = null,
    /** Takes the account out of nop's list, as Settings' Remove does. */
    onRemoveAccount: ((Account) -> Unit)? = null,
    /** Whether an agent started here may message others unless another choice is made: the project's setting. */
    messages: Boolean = false,
    /**
     * Starts a session carrying the model and reasoning picked for the account, private if that was
     * ticked. The last is whether it may message other agents, or null when that was left alone.
     */
    onLaunch: (Account, isPrivate: Boolean, messages: Boolean?) -> Unit,
    onReopen: (PastSession) -> Unit,
    onSettings: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Accounts", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Link("Settings", onClick = onSettings)
        }
        // Above the rows rather than below them: it qualifies every launch on this screen, and a
        // footnote under the list is read after the click it was meant to inform. It is also what
        // makes "Earlier sessions here" mean something — "here" is this directory.
        Text(
            "Sessions start in ${ShortPath.of(projectDir, max = PICKER_PATH_MAX)}",
            color = AgentMuted,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))

        if (accounts.isEmpty()) {
            Text("Add an account in Settings to start an agent session.")
        }

        // One choice list open at a time, as in the handover panel.
        var openDropdown by remember { mutableStateOf<Pair<String, AgentChoice>?>(null) }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            accounts.forEach { account ->
                key(account.name, account.provider, account.home) {
                    AccountCard(
                        account = account,
                        reading = readings[account.name],
                        // Read on every composition, not remembered: the live list arrives after the
                        // picker is first drawn, and the read is what redraws it when it does.
                        models = modelOptionsFor(account, modelsFor(account)),
                        // Resolved against the configured accounts rather than taken off the account
                        // itself, so a nomination naming one that has since been removed says nothing
                        // here — exactly as it will do nothing when the wall is hit.
                        handsOverTo = accounts.handoverTarget(account)?.name,
                        openDropdown = openDropdown?.takeIf { it.first == account.name }?.second,
                        onToggleDropdown = { choice ->
                            val next = account.name to choice
                            openDropdown = if (openDropdown == next) null else next
                        },
                        onPicked = { openDropdown = null },
                        onUpdateAccount = onUpdateAccount,
                        onRemove = onRemoveAccount?.let { remove -> { remove(account) } },
                        messages = messages,
                        onLaunch = onLaunch,
                    )
                }
            }
        }

        // Only a session nop can actually get back into: the vendor left a transcript that is still
        // there, and there is something to run it as. The rest used to be listed greyed out as
        // "nothing to resume" — mostly tabs opened and closed before a word was typed — and a row
        // that cannot be clicked is just clutter in a list whose whole purpose is reopening.
        // The accounts decide this, not the row: whether nop can still run the account a session
        // names is a question about the settings. See PastSession.accountIn.
        val resumable = sessions.filter { it.accountIn(accounts) != null }
        if (resumable.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            Text("Earlier sessions here", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(4.dp))
            // The sessions that are *not* in the strip: one still open there is reached by its own
            // tab, and listing it here as well would offer to resume a conversation that is already
            // running, in a second tab beside it. Reopening one of these resumes the vendor's own
            // session rather than replaying a summary of it, so nothing is lost by closing a tab —
            // which is what makes this list, and not the strip, the thing that has to be reachable
            // while a session is running.
            //
            // Capped, because a list that includes the sessions nop did not run is not short: a
            // busy checkout can have hundreds. What a picker is for is getting back into work from the last day or
            // two, and a row five hundred deep is found by searching, which this is not.
            var showAll by remember(projectDir) { mutableStateOf(false) }
            val shown = if (showAll) resumable else resumable.take(EARLIER_SESSIONS_SHOWN)
            shown.forEach { past ->
                key(past.sessionId) {
                    PastSessionRow(past = past, onReopen = { onReopen(past) })
                }
            }
            val hidden = resumable.size - shown.size
            if (hidden > 0) {
                Spacer(Modifier.height(4.dp))
                Link("and $hidden older", onClick = { showAll = true })
            }
        }
    }
}

/**
 * How many earlier sessions the picker lists by default. See the comment at the call site for why
 * there is a default limit at all.
 */
private const val EARLIER_SESSIONS_SHOWN = 50

/**
 * How much path the picker spells out before it starts dropping leading directories. Longer than
 * [ShortPath.DEFAULT_MAX] because this line has the panel's whole width to itself, where the session
 * bar's copy shares a row with an account name and two controls.
 */
private const val PICKER_PATH_MAX = 44

/** One earlier session in this project: what it was about, and the account that was doing it. */
@Composable
private fun PastSessionRow(past: PastSession, onReopen: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .hoverable(interaction)
            .clickable(onClick = onReopen)
            .padding(vertical = 5.dp),
    ) {
        Text(
            past.title,
            fontWeight = if (hovered) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(Ago.of(past.lastActiveAt), color = AgentMuted)
            past.lastAccount?.let { Text(it, color = AgentMuted) }
        }
    }
}

/**
 * One launchable account with model and reasoning choices, initially set to its saved settings.
 */
@Composable
private fun AccountCard(
    account: Account,
    reading: UsageReading?,
    models: List<String>,
    /** Who takes over when this one runs out, or null when the choice is left to the user. */
    handsOverTo: String?,
    openDropdown: AgentChoice?,
    onToggleDropdown: (AgentChoice) -> Unit,
    onPicked: () -> Unit,
    onUpdateAccount: ((Account) -> Unit)?,
    onRemove: (() -> Unit)?,
    messages: Boolean,
    onLaunch: (Account, isPrivate: Boolean, messages: Boolean?) -> Unit,
) {
    // Follow settings changes while retaining choices when no persistence callback is supplied.
    var selected by remember(account.model) { mutableStateOf(account.model ?: DEFAULT_CHOICE) }
    var reasoning by remember(account.reasoning) { mutableStateOf(account.reasoning ?: DEFAULT_CHOICE) }
    val chosenAccount = account.copy(
        model = selected.takeIf { it != DEFAULT_CHOICE },
        reasoning = reasoning.takeIf { it != DEFAULT_CHOICE },
    )
    // Asked for each session rather than saved with the account, so it is never on unnoticed.
    var isPrivate by remember { mutableStateOf(false) }
    var messagesOverride by remember { mutableStateOf<Boolean?>(null) }
    // Asked once before it happens: this card is clicked to start work, and a Remove taken by a
    // stray click loses the account's model and handover settings with it.
    var confirmingRemove by remember { mutableStateOf(false) }

    HandoverProviderCard(
        account = account,
        reading = reading,
        models = models,
        selectedModel = selected,
        onSelectModel = { chosen ->
            selected = chosen
            onPicked()
            onUpdateAccount?.invoke(chosenAccount.copy(model = chosen.takeIf { it != DEFAULT_CHOICE }))
        },
        selectedReasoning = reasoning,
        onSelectReasoning = { chosen ->
            reasoning = chosen
            onPicked()
            onUpdateAccount?.invoke(chosenAccount.copy(reasoning = chosen.takeIf { it != DEFAULT_CHOICE }))
        },
        openDropdown = openDropdown,
        onToggleDropdown = onToggleDropdown,
        actionLabel = "Start",
        onAction = { pi -> onLaunch(chosenAccount.copy(usePi = pi), isPrivate, messagesOverride) },
        messages = messagesOverride ?: messages,
        onSelectMessages = { chosen ->
            messagesOverride = chosen
            onPicked()
        },
        isPrivate = isPrivate,
        onPrivateChange = { isPrivate = it },
        usage = "",
        details = { pi ->
            // The same numbers as the corner strip, spelled out: choosing which account to spend the
            // next hour on is exactly the decision this card is asking about.
            Text(if (account.provider == Provider.Local) localModelStatus(reading) else usageLine(reading), color = AgentMuted)
            // And where the hour after that comes from, when it has been decided in advance. Only
            // when it has: a line on every card saying nobody is nominated would be the settings
            // dialog's list printed into the picker, where the answer is almost always "nobody".
            handsOverTo?.let { Text("hands over to $it when it runs out", color = AgentMuted) }
            // Looked up on composition rather than cached for the session: a CLI installed while nop
            // was open should stop the card claiming it is missing, without needing a restart.
            if (!pi && CliTools.locate(account.provider) == null) {
                val install = CliTools.installCommand(account.provider)
                Text(
                    if (install != null) {
                        "run `$install` to install it"
                    } else {
                        // Nothing to paste for this one: see CliTools.installCommand.
                        "get it from ${CliTools.installPage(account.provider)}"
                    },
                    color = ChangeColors.REMOVED,
                )
            }
            if (confirmingRemove && onRemove != null) {
                Text(
                    "Remove ${account.name} from nop? Its folder, sign-in and conversations stay on disk.",
                    color = ChangeColors.REMOVED,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Link("Remove", onClick = onRemove)
                    Link("Keep it", onClick = { confirmingRemove = false })
                }
            }
        },
        headerAction = onRemove?.takeIf { !confirmingRemove }?.let {
            { Link("Remove", onClick = { confirmingRemove = true }) }
        },
    )
}

