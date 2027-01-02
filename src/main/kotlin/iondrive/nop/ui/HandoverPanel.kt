package iondrive.nop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import iondrive.nop.agent.Account
import iondrive.nop.agent.CliTools
import iondrive.nop.agent.DEFAULT_CHOICE
import iondrive.nop.agent.HandoverDraft
import iondrive.nop.agent.Pi
import iondrive.nop.agent.PiInstaller
import iondrive.nop.agent.PrivateRun
import iondrive.nop.agent.Provider
import iondrive.nop.agent.UsageReading
import kotlinx.coroutines.flow.drop
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.CheckboxRow
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.OutlinedButton
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.TextArea
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.theme.defaultTabStyle

/**
 * Builds the unique list of model options to offer for [account], starting with [DEFAULT_CHOICE],
 * including the account's configured model if set, and any live [discovered] models.
 */
fun modelOptionsFor(account: Account, discovered: List<String>): List<String> {
    val result = mutableListOf<String>()
    result.add(DEFAULT_CHOICE)
    account.model?.takeIf { it != DEFAULT_CHOICE && it.isNotBlank() }?.let {
        result.add(it)
    }
    for (m in discovered) {
        if (m.isNotBlank() && m !in result) {
            result.add(m)
        }
    }
    return result
}

/**
 * Prepares the list of accounts to offer for handover from [currentAccount], ensuring the account
 * itself is included alongside any configured [accounts].
 *
 * The tab's running model is offered first on its own account and on every other account of the
 * same provider, so a tab set to a cheaper model stays on it when its work moves between accounts.
 * Each account's own model applied before: a Sonnet tab handed from one Claude account to another
 * came back on that account's Opus (the hermes Data tab, November 2026). Another provider's
 * accounts keep their own model, since a model name never carries across providers.
 */
fun handoverAccountsFor(currentAccount: Account, accounts: List<Account>): List<Account> {
    val base = if (accounts.any { it.name == currentAccount.name }) accounts else listOf(currentAccount) + accounts
    val running = currentAccount.model?.takeIf { it != DEFAULT_CHOICE && it.isNotBlank() } ?: return base
    return base.map {
        if (it.name == currentAccount.name || it.provider == currentAccount.provider) it.copy(model = running) else it
    }
}

/** Formats an account's quota percentage and reset ETA for the handover card. */
fun usageDescription(reading: UsageReading?): String {
    if (reading == null) return ""
    if (reading.unavailable != null) return reading.unavailable
    val window = reading.session ?: reading.weekly ?: return ""
    val pct = "${window.percent.toInt()}% used"
    val eta = window.eta()
    return if (eta != null) "$pct · resets in $eta" else pct
}

/**
 * The structured list of available providers for handover.
 *
 * Replaces the cramped flow of buttons with individual provider cards, each with its quota reading,
 * CLI status, model and reasoning dropdowns, and an action button to start the handover.
 */
@Composable
fun HandoverProviderList(
    accounts: List<Account>,
    readings: Map<String, UsageReading>,
    modelsFor: (Account) -> List<String>,
    actionLabel: String = "Hand over",
    /** Set for a private session, which can only be handed over to another. */
    privateOnly: Boolean = false,
    /** Whether the tab may message other agents now, which it goes on doing unless another choice is made here. */
    messages: Boolean = false,
    /** The last is null when the choice about messages was left alone. */
    onHandOver: (Account, isPrivate: Boolean, messages: Boolean?) -> Unit,
    onUpdateAccount: ((Account) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var openDropdown by remember { mutableStateOf<Pair<String, AgentChoice>?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(max = 380.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        accounts.forEach { account ->
            key(account.name, account.provider, account.home) {
                // An account refresh can change the defaults while the user is choosing a handover.
                var modelOverride by remember { mutableStateOf<String?>(null) }
                var reasoningOverride by remember { mutableStateOf<String?>(null) }
                var isPrivate by remember { mutableStateOf(privateOnly) }
                var messagesOverride by remember { mutableStateOf<Boolean?>(null) }
                fun target() = account.copy(
                    model = (modelOverride ?: account.model)?.takeUnless { it == DEFAULT_CHOICE },
                    reasoning = (reasoningOverride ?: account.reasoning)?.takeUnless { it == DEFAULT_CHOICE },
                )
                // Not remembered: the live list can arrive after the panel is drawn.
                val availableModels = modelOptionsFor(account, modelsFor(account))
                HandoverProviderCard(
                    account = account,
                    reading = readings[account.name],
                    models = availableModels,
                    selectedModel = modelOverride ?: account.model ?: DEFAULT_CHOICE,
                    onSelectModel = { chosen ->
                        modelOverride = chosen
                        openDropdown = null
                        onUpdateAccount?.invoke(target())
                    },
                    selectedReasoning = reasoningOverride ?: account.reasoning ?: DEFAULT_CHOICE,
                    onSelectReasoning = { chosen ->
                        reasoningOverride = chosen
                        openDropdown = null
                        onUpdateAccount?.invoke(target())
                    },
                    openDropdown = openDropdown?.takeIf { it.first == account.name }?.second,
                    onToggleDropdown = { choice ->
                        val next = account.name to choice
                        openDropdown = if (openDropdown == next) null else next
                    },
                    actionLabel = actionLabel,
                    onAction = { pi -> onHandOver(target().copy(usePi = pi), isPrivate, messagesOverride) },
                    messages = messagesOverride ?: messages,
                    onSelectMessages = { chosen ->
                        messagesOverride = chosen
                        openDropdown = null
                    },
                    isPrivate = isPrivate,
                    onPrivateChange = { chosen: Boolean -> isPrivate = chosen }.takeUnless { privateOnly },
                    privateHint = "Nothing saved from here on, unless you approve it. Can read files.",
                    canAct = account.provider != Provider.Local || readings[account.name]?.asOf != null,
                )
            }
        }
    }
}

enum class AgentChoice(val label: String) {
    Model("Model"),
    Reasoning("Reasoning"),

    /** Whether the agent may message the ones in other tabs. See [iondrive.nop.agent.AgentMessages.maySend]. */
    Messages("Message other agents"),
}

private fun onOff(on: Boolean) = if (on) "On" else "Off"

/**
 * One provider card in the handover panel.
 *
 * Shows the account, usage, model and reasoning dropdowns, and the start/handover button.
 * The new-session picker uses it too, with its fuller usage line in [details].
 */
@Composable
fun HandoverProviderCard(
    account: Account,
    reading: UsageReading?,
    models: List<String>,
    selectedModel: String,
    onSelectModel: (String) -> Unit,
    selectedReasoning: String,
    onSelectReasoning: (String) -> Unit,
    openDropdown: AgentChoice?,
    onToggleDropdown: (AgentChoice) -> Unit,
    actionLabel: String,
    onAction: (usePi: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    /** The usage beside the name, or empty for none. */
    usage: String = if (account.provider == Provider.Local) localModelStatus(reading) else usageDescription(reading),
    /** Lines about the account between its name and its choices. */
    details: @Composable (usePi: Boolean) -> Unit = {},
    /** Drawn at the end of the name's row, after the usage. */
    headerAction: (@Composable () -> Unit)? = null,
    canAct: Boolean = true,
    isPrivate: Boolean = false,
    /** Null when the choice is already made. */
    onPrivateChange: ((Boolean) -> Unit)? = null,
    privateHint: String = "Nothing saved on this computer, unless you approve it. Can read files.",
    /** Whether the agent may message others. Not offered for a private session, which has no way to. */
    messages: Boolean = false,
    onSelectMessages: (Boolean) -> Unit = {},
) {
    val border = if (JewelTheme.isDark) Color(0xFF393B40) else Color(0xFFD3D5DB)
    val cardBackground = if (JewelTheme.isDark) Color(0xFF26282B) else Color(0xFFF7F8FA)
    val tint = if (JewelTheme.isDark) ProjectIconTintDark else ProjectIconTintLight
    var usePi by remember(account.name, account.provider, account.home) { mutableStateOf(false) }
    val piInstallStatus = if (usePi) PiInstaller.status else PiInstaller.Status.Idle
    val cli = if (usePi) CliTools.locatePi() else CliTools.locate(account.provider)
    val needsLogin = usePi && account.provider == Provider.OpenAI && !Pi.signedIn(account)
    val isCliInstalled = cli != null
    val local = account.provider == Provider.Local
    val reasoningInModel = account.provider == Provider.Antigravity && selectedModel != DEFAULT_CHOICE

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(cardBackground)
            .border(1.dp, border, RoundedCornerShape(6.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f, fill = false),
            ) {
                Text(
                    account.name,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text("·", color = AgentMuted)
                Text(
                    account.provider.label,
                    color = AgentMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (usage.isNotEmpty()) {
                Text(
                    usage,
                    color = AgentMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            headerAction?.invoke()
        }

        if (!isCliInstalled) {
            when {
                !usePi -> Text(
                    "${account.provider.binary} is not installed",
                    color = ChangeColors.REMOVED,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                piInstallStatus is PiInstaller.Status.Failed -> {
                    Text("Could not install Pi. ${piInstallStatus.reason}", color = ChangeColors.REMOVED)
                    OutlinedButton(onClick = PiInstaller::start) { Text("Retry Pi installation") }
                }
                else -> Text("Installing Pi…", color = AgentMuted)
            }
        }
        if (isCliInstalled && needsLogin) {
            Text(
                "Sign in to Codex with ChatGPT for ${account.name} in Agent settings first.",
                color = AgentMuted,
            )
        }
        details(usePi)

        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // A local server runs the one model it has loaded, so only the reasoning is a choice.
            AgentChoice.entries.filter {
                when (it) {
                    AgentChoice.Model -> !local
                    AgentChoice.Reasoning -> true
                    AgentChoice.Messages -> !isPrivate
                }
            }.forEach { choice ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${choice.label}:", color = AgentMuted)
                    OutlinedButton(
                        onClick = { onToggleDropdown(choice) },
                        enabled = isCliInstalled && (choice != AgentChoice.Reasoning || !reasoningInModel),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                when (choice) {
                                    AgentChoice.Model -> selectedModel
                                    AgentChoice.Reasoning -> selectedReasoning
                                    AgentChoice.Messages -> onOff(messages)
                                },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = 160.dp),
                            )
                            Canvas(Modifier.size(9.dp)) {
                                drawDisclosure(tint, collapsed = false)
                            }
                        }
                    }
                }
            }
            if (account.provider.supportsPi) {
                CheckboxRow(
                    text = "Use Pi",
                    checked = usePi,
                    onCheckedChange = {
                        usePi = it
                        if (it) PiInstaller.start()
                    },
                    modifier = Modifier.align(Alignment.CenterVertically),
                )
            }
            PrivateChoice(isPrivate, onPrivateChange, enabled = isCliInstalled, privateHint, Modifier.align(Alignment.CenterVertically))
            OutlinedButton(
                onClick = { onAction(usePi) },
                enabled = isCliInstalled && canAct && !needsLogin,
            ) {
                Text(actionLabel)
            }
        }

        if (reasoningInModel) {
            Text("This model includes its reasoning level.", color = AgentMuted)
        }

        val openChoice = openDropdown?.takeUnless {
            (it == AgentChoice.Reasoning && reasoningInModel) || (it == AgentChoice.Messages && isPrivate)
        }
        if (openChoice != null) {
            val options = when (openChoice) {
                AgentChoice.Model -> models
                AgentChoice.Reasoning -> (listOf(DEFAULT_CHOICE, selectedReasoning) + account.provider.reasoningLevels).distinct()
                AgentChoice.Messages -> listOf(onOff(false), onOff(true))
            }
            val selected = when (openChoice) {
                AgentChoice.Model -> selectedModel
                AgentChoice.Reasoning -> selectedReasoning
                AgentChoice.Messages -> onOff(messages)
            }
            val onSelect: (String) -> Unit = when (openChoice) {
                AgentChoice.Model -> onSelectModel
                AgentChoice.Reasoning -> onSelectReasoning
                AgentChoice.Messages -> { chosen -> onSelectMessages(chosen == onOff(true)) }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(JewelTheme.globalColors.panelBackground)
                    .border(1.dp, border, RoundedCornerShape(6.dp))
                    .heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                options.forEach { option ->
                    key(option) {
                        val interaction = remember { MutableInteractionSource() }
                        val hovered by interaction.collectIsHoveredAsState()
                        val isSelected = option == selected
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(4.dp))
                                .hoverable(interaction)
                                .background(
                                    if (hovered) JewelTheme.defaultTabStyle.colors.backgroundHovered
                                    else Color.Transparent,
                                )
                                .clickable {
                                    onSelect(option)
                                }
                                .padding(horizontal = 8.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                if (isSelected) "✓" else "  ",
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            )
                            Text(
                                option,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Whether the session about to start is a private one. See [PrivateRun]. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PrivateChoice(isPrivate: Boolean, onChange: ((Boolean) -> Unit)?, enabled: Boolean, hint: String, modifier: Modifier = Modifier) {
    val unavailable = remember { PrivateRun.unavailable() }
    Tooltip(
        tooltip = {
            Text(
                when {
                    unavailable != null -> unavailable
                    onChange == null -> "A private session can only be handed over to another private one."
                    else -> listOfNotNull(hint, PrivateRun.gap).joinToString("\n")
                },
            )
        },
        modifier = modifier,
    ) {
        CheckboxRow(
            text = "Private",
            checked = isPrivate,
            onCheckedChange = { onChange?.invoke(it) },
            enabled = enabled && onChange != null && unavailable == null,
        )
    }
}

/**
 * The prompt a chosen handover will start the incoming CLI with, open for editing before it goes.
 *
 * The CLI submits a prompt it is started with straight away, so this is the only place to add to
 * or change it without interrupting the new agent and typing it in a second time. The run being
 * handed over keeps going until [onConfirm]; its summary is built then.
 *
 * Every edit goes to [onEdit] as it is typed, for whoever holds [draft] to keep: this editor is
 * dropped whenever another tab is in front, and the draft it comes back with is all that survives.
 */
@Composable
fun HandoverPromptEditor(
    draft: HandoverDraft,
    actionLabel: String,
    onConfirm: (HandoverDraft) -> Unit,
    onCancel: () -> Unit,
    onEdit: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Keyed on the draft rather than on the slot: another tab's draft can take this editor's place
    // straight away, and must not inherit this one's text.
    val state = remember(draft.target, draft.path) { TextFieldState(draft.prompt) }
    val edit by rememberUpdatedState(onEdit)
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.drop(1).collect { edit(it) }
    }
    val target = draft.target
    val details = listOfNotNull(
        target.provider.label,
        "Pi".takeIf { target.usePi },
        if (target.provider == Provider.Local) null else target.model ?: DEFAULT_CHOICE,
        "private".takeIf { draft.isPrivate },
    ).joinToString(" · ")
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            "Prompt for ${target.name} ($details)",
            color = AgentMuted,
            fontWeight = FontWeight.SemiBold,
        )
        TextArea(
            state = state,
            modifier = Modifier.fillMaxWidth().height(110.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DefaultButton(onClick = { onConfirm(draft.copy(prompt = state.text.toString())) }) {
                Text(actionLabel)
            }
            OutlinedButton(onClick = onCancel) { Text("Cancel") }
        }
    }
}
