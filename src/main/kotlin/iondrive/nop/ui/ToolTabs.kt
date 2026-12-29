package iondrive.nop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.runtime.staticCompositionLocalOf
import java.nio.file.Path
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import iondrive.nop.StripDrag
import iondrive.nop.agent.Activity
import iondrive.nop.agent.AgentMessages
import iondrive.nop.agent.AgentSession
import iondrive.nop.agent.AgentSessions
import iondrive.nop.browser.SlackAttention
import iondrive.nop.browser.SlackWorkspace
import kotlinx.coroutines.launch
import org.jetbrains.jewel.foundation.ExperimentalJewelApi
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.ui.component.Text
import org.jetbrains.jewel.ui.component.Tooltip
import org.jetbrains.jewel.ui.component.styling.TabStyle
import org.jetbrains.jewel.ui.theme.defaultTabStyle

/**
 * Which half of the tool region a tab draws into — see [ToolTabs].
 *
 * [Session] is everything with a live process behind it, and they share one AWT card panel, so only
 * one of them can be visible at a time however the panes are arranged. [Tool] controls the upper
 * strip. Its Compose panels sit beside a session; Slack has an independent pane on their right.
 */
enum class ToolSide { Session, Tool }

enum class ToolTab(val label: String, val side: ToolSide) {
    /**
     * The terminals at the head of the strip. Unlike every other entry this is not one tab — the
     * strip draws one per open terminal and [RunSessions.selectedId] says which of them is on
     * screen. It is still an entry here so that "what is the tool panel showing" stays one value:
     * a separate "a terminal is selected" flag beside this enum could fall out of step with it.
     */
    Terminal("Terminal", ToolSide.Session),

    /**
     * The vendor coding agents. Like [Terminal] this is not one tab: each open session draws its
     * own, and its "+" opens the picker rather than a session, because which account to spend is a
     * choice and not a default. Selected with nothing picked, that picker is what shows.
     *
     * It has no fixed tab of its own — the "+" is how you get a new one, the way it is for the
     * terminals.
     */
    Agent("Agent", ToolSide.Session),
    Commit("Commit", ToolSide.Tool),

    /**
     * The changed files and their diffs, against HEAD, the branch, or the point the agent on the
     * left started from. It is nop's own answer to the review panel the vendor CLIs draw inside
     * their TUI — see [DiffPanel] for why it is worth having twice.
     */
    Diff("Diff", ToolSide.Tool),
    Search("Search", ToolSide.Tool),
    Usages("Usages", ToolSide.Tool),
    Stash("Stash", ToolSide.Tool),

    /** Rendered markdown for whichever .md file the editor is showing. */
    Preview("Preview", ToolSide.Tool),

    /**
     * The launcher runs. Like [Terminal] and [Agent] this is not one tab: each run started from the
     * ▶ menu draws its own, and [RunSessions.selectedId] says which of them is on screen.
     *
     * No "+" beside them, unlike the other two. A run is a *named script*, so the thing that makes
     * one is the launcher menu, which is where the names are; a "+" here would be a second entry
     * point that still had to open that menu to ask which script it meant.
     */
    Run("Run", ToolSide.Session),

    /**
     * The git logs. Like [Terminal], [Agent] and [Run] this is not one tab: each path whose log is
     * open draws its own, and [HistorySessions.selectedId] says which of them is on screen.
     *
     * No "+" beside them, for the same reason the runs have none. A log is *of* a path, so the
     * thing that opens one is the file — the tree's right-click menu, or the editor's — and a "+"
     * here would be a second entry point that still had to ask which path it meant.
     */
    History("History", ToolSide.Tool),
}

/**
 * The tool strip's tabs with a fixed label. Terminals, agent sessions, launcher runs and git logs
 * are all absent: they come and go, and each draws its own tab.
 */
private val FIXED_TOOL_TABS: List<ToolTab> =
    ToolTab.entries.filter { it.side == ToolSide.Tool && it != ToolTab.History }

/** Caps how wide one tab may grow, so a long terminal name can't push the rest off the strip. */
private val TAB_MAX_WIDTH = 160.dp

/** How far an arrow press moves the strip when the viewport hasn't been measured yet. */
private const val MIN_SCROLL_STEP = 80

/** Room for a renamed tab's text. Fixed: the strip measures its children against no width at all. */
private val RENAME_FIELD_WIDTH = 120.dp

/**
 * Marks the terminal tabs out from the fixed ones beside them. Drawn with the label rather than
 * stored in the name, so a tab the user has renamed to "build" is still visibly a terminal.
 */
private const val TERMINAL_GLYPH = "⌨"

/**
 * Marks the empty agent tab, the one holding the picker. A session's own tab carries its status mark
 * in this place instead — see [AgentStatusMark] — which says it is an agent and what it is doing at
 * once, and like this glyph is drawn beside the label rather than stored in it.
 */
private const val AGENT_GLYPH = "✦"

/**
 * Marks a launcher run's tab. Drawn here rather than kept in the session's name for the same reason
 * the other two are — and for one more: a run tab restored at the next start is rebuilt from the
 * launcher's own name, so a glyph baked into the title would come back doubled.
 */
private const val RUN_GLYPH = "▶"

/**
 * Marks a git log's tab. Drawn with the label like the other three, which here also keeps the tab
 * reading as the file it is a log of: the label is the plain file name, so two logs of `build.gradle.kts`
 * in different modules are told apart by position rather than by a decorated name.
 */
private const val HISTORY_GLYPH = "⎇"

/**
 * The tool region on the window's right edge: two strips of tabs, and under them the session on the
 * left beside whichever tool is selected on the right.
 *
 * The side-by-side split is the point of the arrangement. An agent session is a full-screen TUI
 * that wants every pixel it can get and is read for minutes at a time; a tool panel is glanced at.
 * As one strip, looking at a diff cost you sight of the agent that made it — so they sit beside
 * each other now, with the tool half collapsible for when the agent is all that matters.
 *
 * Which collection is on which side is a constraint, not a taste. Every terminal in the window —
 * shells, launcher runs and agent sessions alike — lives in one shared heavyweight AWT card panel
 * (see [TerminalView]), so exactly one of them can be on screen at any moment. Putting all three on
 * the left and only the Compose-drawn panels on the right is what keeps that invisible: the two
 * sides can never want a terminal at the same time.
 *
 * Selection is two values, one per side, both living in [App] so external triggers can flip either
 * without poking the strip — Ctrl+Shift+F for Search, Alt+F7 for Usages, selecting a markdown file
 * for Preview, starting a launcher for Run.
 *
 * Every panel is composed into its side's slot, so only the selected one exists at a time. That is
 * why the state each keeps alive across switches is hoisted into [App] — the commit message, the
 * search query, the terminals — rather than remembered inside the panel, which would lose it the
 * moment the user looked at something else.
 */
@Composable
fun ToolTabs(
    /** The tool on the right. Always a [ToolSide.Tool] tab; [App] guarantees it. */
    selected: ToolTab,
    onSelect: (ToolTab) -> Unit,
    /**
     * Which collection the left pane is drawing, or null for none — which shows the agent picker,
     * because a region with no session in it is one whose next move is to start one.
     */
    sessionTab: ToolTab?,
    /** Whether the tool half is folded away, leaving the whole region to the session. */
    collapsed: Boolean,
    onHideSidePanel: () -> Unit,
    paneRatio: Float,
    onPaneRatioChange: (Float) -> Unit,
    terminals: RunSessions,
    onNewTerminal: () -> Unit,
    onSelectTerminal: (String) -> Unit,
    onCloseTerminal: (String) -> Unit,
    onReorderTerminal: (from: Int, to: Int) -> Unit = { from, to -> terminals.move(from, to) },
    agents: AgentSessions,
    onShowPicker: () -> Unit,
    onSelectAgent: (String) -> Unit,
    onCloseAgent: (String) -> Unit,
    onRenameAgent: (String, String) -> Unit,
    onReorderAgent: (from: Int, to: Int) -> Unit = { from, to -> agents.move(from, to) },
    onSendAgentToProject: (String, Path) -> Unit = { _, _ -> },
    otherProjects: List<Path> = emptyList(),
    runs: RunSessions,
    onSelectRun: (String) -> Unit,
    onCloseRun: (String) -> Unit,
    histories: HistorySessions,
    onSelectHistory: (String) -> Unit,
    onCloseHistory: (String) -> Unit,
    terminal: @Composable () -> Unit,
    agent: @Composable () -> Unit,
    commit: @Composable () -> Unit,
    diff: @Composable () -> Unit,
    search: @Composable () -> Unit,
    usages: @Composable () -> Unit,
    stash: @Composable () -> Unit,
    preview: @Composable () -> Unit,
    run: @Composable () -> Unit,
    history: @Composable () -> Unit,
    slack: @Composable () -> Unit,
    slackVisible: Boolean,
    slackFloating: Boolean,
    onToggleSlack: () -> Unit,
    onDockSlack: () -> Unit = {},
    onFloatSlack: () -> Unit = {},
    slackPaneRatio: Float,
    onSlackPaneRatioChange: (Float) -> Unit,
    slackWorkspaces: List<SlackWorkspace>,
    knownSlackWorkspaces: List<SlackWorkspace>,
    slackAttention: Map<String, SlackAttention>,
    onCloseSlack: (String?) -> Unit,
    selectedSlackId: String?,
    onSelectSlack: (String?) -> Unit,
    onNewSlack: () -> Unit,
) {
    // Hoisted out of the two branches below so the composable identity survives a collapse: the
    // session pane holds a SwingPanel, and one that is torn down and rebuilt takes the terminal's
    // scroll position and focus with it every time the tools are folded away.
    val sessionPane: @Composable () -> Unit = {
        Box(modifier = Modifier.fillMaxSize()) {
            when (sessionTab) {
                ToolTab.Terminal -> terminal()
                ToolTab.Run -> run()
                // Agent, and nothing-selected, which is the picker — see [sessionTab].
                else -> agent()
            }
        }
    }
    val toolPane: @Composable () -> Unit = {
        // Where this pane is, for the dropdowns inside it to stay within: the terminal beside it is
        // drawn over any popup that strays across. See PanelDropdown.
        var bounds by remember { mutableStateOf<Rect?>(null) }
        Box(modifier = Modifier.fillMaxSize().onGloballyPositioned { bounds = it.boundsInWindow() }) {
            CompositionLocalProvider(LocalPanelBounds provides bounds) {
                when (selected) {
                    ToolTab.Commit -> commit()
                    ToolTab.Diff -> diff()
                    ToolTab.Search -> search()
                    ToolTab.Usages -> usages()
                    ToolTab.Stash -> stash()
                    ToolTab.Preview -> preview()
                    ToolTab.History -> history()
                    // A session tab can never be the tool selection; drawing nothing beats drawing
                    // a second copy of the pane beside it.
                    ToolTab.Terminal, ToolTab.Agent, ToolTab.Run -> Unit
                }
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        ToolStrip(
            selected = selected,
            onSelect = onSelect,
            collapsed = collapsed,
            onHideSidePanel = onHideSidePanel,
            histories = histories,
            onSelectHistory = onSelectHistory,
            onCloseHistory = onCloseHistory,
            slackVisible = slackVisible,
            slackFloating = slackFloating,
            onToggleSlack = onToggleSlack,
            onDockSlack = onDockSlack,
            onFloatSlack = onFloatSlack,
            slackWorkspaces = slackWorkspaces,
            knownSlackWorkspaces = knownSlackWorkspaces,
            slackAttention = slackAttention,
            onCloseSlack = onCloseSlack,
            selectedSlackId = selectedSlackId,
            onSelectSlack = onSelectSlack,
            onNewSlack = onNewSlack,
        )
        SessionStrip(
            sessionTab = sessionTab,
            terminals = terminals,
            onNewTerminal = onNewTerminal,
            onSelectTerminal = onSelectTerminal,
            onCloseTerminal = onCloseTerminal,
            onReorderTerminal = onReorderTerminal,
            agents = agents,
            onShowPicker = onShowPicker,
            onSelectAgent = onSelectAgent,
            onCloseAgent = onCloseAgent,
            onRenameAgent = onRenameAgent,
            onReorderAgent = onReorderAgent,
            onSendAgentToProject = onSendAgentToProject,
            otherProjects = otherProjects,
            runs = runs,
            onSelectRun = onSelectRun,
            onCloseRun = onCloseRun,
        )
        val workPane: @Composable () -> Unit = {
            if (collapsed) {
                sessionPane()
            } else {
                HorizontalSplit(
                    modifier = Modifier.fillMaxSize(),
                    ratio = paneRatio,
                    onRatioChange = onPaneRatioChange,
                    minFirstDp = 200.dp,
                    minSecondDp = 200.dp,
                    first = sessionPane,
                    second = toolPane,
                )
            }
        }
        if (slackVisible && !slackFloating) {
            HorizontalSplit(
                modifier = Modifier.fillMaxSize(),
                ratio = slackPaneRatio,
                onRatioChange = onSlackPaneRatioChange,
                minFirstDp = if (collapsed) 200.dp else 404.dp,
                minSecondDp = 320.dp,
                first = workPane,
                second = slack,
            )
        } else {
            workPane()
        }
    }
}

/**
 * The upper strip: the git logs, then the fixed tool tabs, then the side-panel hide control.
 *
 * The chevron sits outside the scrolling half so it is reachable whatever the strip is scrolled to
 * — it is the control in the strip that hides the whole right-hand side panel (including the
 * session strip and agent tab), while clicking the tool tab that is already showing folds the
 * tool half away beside the session pane.
 *
 * With the tool half folded away, no tab draws as the current one — there is no panel for it to be
 * current in, and a highlighted tab over an empty half of the region reads as a panel that has
 * failed to draw. [selected] is still the tab that comes back, so the strip forgets nothing by
 * showing nothing.
 */
@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun ToolStrip(
    selected: ToolTab,
    onSelect: (ToolTab) -> Unit,
    collapsed: Boolean,
    onHideSidePanel: () -> Unit,
    histories: HistorySessions,
    onSelectHistory: (String) -> Unit,
    onCloseHistory: (String) -> Unit,
    slackVisible: Boolean,
    slackFloating: Boolean,
    onToggleSlack: () -> Unit,
    onDockSlack: () -> Unit,
    onFloatSlack: () -> Unit,
    slackWorkspaces: List<SlackWorkspace>,
    knownSlackWorkspaces: List<SlackWorkspace>,
    slackAttention: Map<String, SlackAttention>,
    onCloseSlack: (String?) -> Unit,
    selectedSlackId: String?,
    onSelectSlack: (String?) -> Unit,
    onNewSlack: () -> Unit,
) {
    val style = JewelTheme.defaultTabStyle
    val isDark = JewelTheme.isDark
    StripRow(
        style = style,
        isDark = isDark,
        trailing = {
            SidePanelToggleButton(collapsed = false, isDark = isDark, onClick = onHideSidePanel)
        },
    ) {
        // The git logs lead, for the same reason the sessions lead their own strip: they are the
        // user's own collection, arriving one at a time and closeable, and the chrome that is
        // always there stays together at the tail.
        histories.sessions.forEach { log ->
            key(log.id) {
                // Brought into view on selection because the menu that opened it is at the other
                // end of the window, so the tab has to come to the user rather than wait behind a
                // scroll arrow to be found.
                val requester = remember { BringIntoViewRequester() }
                val isSelected =
                    !collapsed && selected == ToolTab.History && log.id == histories.selectedId
                LaunchedEffect(isSelected) { if (isSelected) requester.bringIntoView() }
                ToolStripTab(
                    label = "$HISTORY_GLYPH ${log.title}",
                    selected = isSelected,
                    isDark = isDark,
                    style = style,
                    onClick = { onSelectHistory(log.id) },
                    onClose = { onCloseHistory(log.id) },
                    // No rename: the label is the path the log is *of*, and a log the user has
                    // called something else is one they can no longer tell apart from the next.
                    onRename = null,
                    modifier = Modifier.bringIntoViewRequester(requester),
                )
            }
        }
        FIXED_TOOL_TABS.forEach { tab ->
            key(tab) {
                val requester = remember { BringIntoViewRequester() }
                val isSelected = !collapsed && selected == tab
                RevealWhenSelected(requester, isSelected)
                ToolStripTab(
                    label = tab.label,
                    selected = isSelected,
                    isDark = isDark,
                    style = style,
                    onClick = { onSelect(tab) },
                    onClose = null,
                    modifier = Modifier.bringIntoViewRequester(requester),
                )
            }
        }
        slackWorkspaces.forEach { workspace ->
            key(workspace.id) {
                val requester = remember { BringIntoViewRequester() }
                val isSelected = slackVisible && selectedSlackId == workspace.id
                val attention = slackAttention[workspace.id] ?: SlackAttention()
                RevealWhenSelected(requester, isSelected)
                ToolStripTab(
                    label = workspace.name, selected = isSelected, isDark = isDark, style = style,
                    onClick = { if (isSelected) onToggleSlack() else onSelectSlack(workspace.id) }, onClose = { onCloseSlack(workspace.id) },
                    contextMenu = {
                        if (slackFloating) {
                            buildList {
                                add(TabMenuItem.Item("Dock in window") {
                                    onSelectSlack(workspace.id)
                                    onDockSlack()
                                })
                                if (!isSelected) {
                                    add(TabMenuItem.Item("Show floating window") { onSelectSlack(workspace.id) })
                                }
                            }
                        } else {
                            listOf(
                                TabMenuItem.Item("Float in separate window") {
                                    onSelectSlack(workspace.id)
                                    onFloatSlack()
                                },
                            )
                        }
                    },
                    leading = { SlackTabIcon(attention) },
                    emphasis = if (attention.unread) JewelTheme.globalColors.text.normal else null,
                    modifier = Modifier.bringIntoViewRequester(requester),
                )
            }
        }
        if (slackVisible && selectedSlackId == null) {
            ToolStripTab(label = "Sign in…", selected = true, isDark = isDark, style = style,
                leading = { SlackTabIcon() },
                onClick = onToggleSlack, onClose = { onCloseSlack(null) },
                contextMenu = {
                    if (slackFloating) {
                        listOf(TabMenuItem.Item("Dock in window", onClick = onDockSlack))
                    } else {
                        listOf(TabMenuItem.Item("Float in separate window", onClick = onFloatSlack))
                    }
                })
        }
        if (slackFloating) {
            Tooltip(tooltip = { Text("Reattach Slack to this window") }) {
                ToolStripTab(
                    label = "Dock",
                    selected = false,
                    isDark = isDark,
                    style = style,
                    onClick = onDockSlack,
                    onClose = null,
                )
            }
        }
        val window = LocalWindow.current
        Tooltip(tooltip = { Text("Add or reopen Slack workspace") }) {
            ToolStripTab(label = "+", selected = false, isDark = isDark, style = style,
                leading = { SlackTabIcon() }, onClose = null,
                onClick = {
                    if (knownSlackWorkspaces.isEmpty() || window == null) onNewSlack()
                    else showTabContextMenu(window, isDark,
                        knownSlackWorkspaces.map { workspace ->
                            TabMenuItem.Item(workspace.name) { onSelectSlack(workspace.id) }
                        } + TabMenuItem.Item("Sign in to another workspace…", onClick = onNewSlack))
                })
        }
    }
}

@Composable
internal fun SlackTabIcon(attention: SlackAttention = SlackAttention()) {
    val status = attention.sanitized()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Canvas(Modifier.size(14.dp).semantics { contentDescription = "Slack" }) {
            val scale = size.width / 54f
            fun pill(color: Color, x: Float, y: Float, w: Float, h: Float) {
                drawRoundRect(color, Offset(x * scale, y * scale),
                    androidx.compose.ui.geometry.Size(w * scale, h * scale),
                    androidx.compose.ui.geometry.CornerRadius(6.5f * scale))
            }
            val blue = Color(0xff36c5f0)
            val green = Color(0xff2eb67d)
            val yellow = Color(0xffecb22e)
            val red = Color(0xffe01e5a)
            pill(blue, 13f, 0f, 13f, 26f); pill(blue, 0f, 13f, 13f, 13f)
            pill(green, 28f, 13f, 26f, 13f); pill(green, 28f, 0f, 13f, 13f)
            pill(yellow, 28f, 28f, 13f, 26f); pill(yellow, 41f, 28f, 13f, 13f)
            pill(red, 0f, 28f, 26f, 13f); pill(red, 13f, 41f, 13f, 13f)
        }
        if (status.unread) {
            val label = when {
                status.mentions > 99 -> "99+"
                status.mentions > 0 -> status.mentions.toString()
                else -> "Unread"
            }
            val description = when (status.mentions) {
                0 -> "Unread messages"
                1 -> "1 unread mention"
                else -> "${status.mentions} unread mentions"
            }
            Text(
                label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 11.sp,
                maxLines = 1,
                modifier = Modifier
                    .background(if (status.mentions > 0) Color(0xffc43c4c) else Color(0xff1750eb),
                        androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                    .padding(horizontal = 5.dp, vertical = 1.dp)
                    .semantics { contentDescription = description },
            )
        }
    }
}

/**
 * The lower strip: the terminals and their "+", the agent sessions and theirs, then the launcher
 * runs — every tab whose panel is a live process, in the order they were added to nop.
 *
 * One rename field for the whole strip rather than one per collection: only one tab can be being
 * renamed at a time, and the three collections' ids cannot collide.
 */
@Composable
private fun SessionStrip(
    sessionTab: ToolTab?,
    terminals: RunSessions,
    onNewTerminal: () -> Unit,
    onSelectTerminal: (String) -> Unit,
    onCloseTerminal: (String) -> Unit,
    onReorderTerminal: (Int, Int) -> Unit,
    agents: AgentSessions,
    onShowPicker: () -> Unit,
    onSelectAgent: (String) -> Unit,
    onCloseAgent: (String) -> Unit,
    onRenameAgent: (String, String) -> Unit,
    onReorderAgent: (Int, Int) -> Unit,
    onSendAgentToProject: (String, Path) -> Unit = { _, _ -> },
    otherProjects: List<Path> = emptyList(),
    runs: RunSessions,
    onSelectRun: (String) -> Unit,
    onCloseRun: (String) -> Unit,
) {
    val style = JewelTheme.defaultTabStyle
    val isDark = JewelTheme.isDark
    val palette = remember(isDark) { StripPalette(isDark) }
    // The tab currently being renamed in place, if any.
    var renamingId by remember { mutableStateOf<String?>(null) }
    val terminalReorder = remember { StripTabReorder() }
    val agentReorder = remember { StripTabReorder() }

    // Opening a terminal scrolls the "+" back into view, not the tab it just made. The tab sits
    // immediately left of the "+" so it comes along anyway, and stopping at the tab would leave the
    // button that made it off the end of the strip — with "and so on" then costing a press of the
    // right arrow first. Only a *new* terminal does this: closing one must not move the strip.
    val plus = remember { BringIntoViewRequester() }
    var openTerminals by remember { mutableStateOf(terminals.sessions.size) }
    LaunchedEffect(terminals.sessions.size) {
        val now = terminals.sessions.size
        if (now > openTerminals) plus.bringIntoView()
        openTerminals = now
    }
    // The agents' "+" does the same, and counts the empty tab the picker sits in as one of them:
    // pressing it when no account can be guessed makes a tab like any other, and a tab the user
    // cannot see is one they will press the button for a second time.
    val agentPlus = remember { BringIntoViewRequester() }
    val showPickerTab = agents.sessions.isEmpty() && agents.pickerTabVisible
    val agentTabs = agents.sessions.size + if (showPickerTab) 1 else 0
    var openAgents by remember { mutableStateOf(agentTabs) }
    LaunchedEffect(agentTabs) {
        if (agentTabs > openAgents) agentPlus.bringIntoView()
        openAgents = agentTabs
    }

    StripRow(style = style, isDark = isDark) {
        terminals.sessions.forEach { run ->
            // Keyed by run id so a tab's hover state follows the terminal it belongs to when one
            // further left is closed.
            key(run.id) {
                ReorderableStripTab(
                    key = run.id,
                    items = terminals.sessions,
                    keyOf = { it.id },
                    reorder = terminalReorder,
                    onMove = onReorderTerminal,
                    enabled = run.id != renamingId,
                ) { dragging ->
                    if (run.id == renamingId) {
                        TabRenameField(
                            initial = run.title,
                            style = style,
                            onCommit = { name ->
                                terminals.rename(run.id, name)
                                renamingId = null
                            },
                            onCancel = { renamingId = null },
                        )
                    } else {
                        ToolStripTab(
                            label = "$TERMINAL_GLYPH ${run.title}",
                            selected = sessionTab == ToolTab.Terminal && run.id == terminals.selectedId,
                            isDark = isDark,
                            style = style,
                            onClick = { onSelectTerminal(run.id) },
                            onClose = { onCloseTerminal(run.id) },
                            onRename = { renamingId = run.id },
                            dragging = dragging,
                        )
                    }
                }
            }
        }
        NewTerminalButton(
            isDark = isDark,
            onClick = onNewTerminal,
            modifier = Modifier.bringIntoViewRequester(plus),
        )
        agents.sessions.forEach { agentSession ->
            key(agentSession.sessionId) {
                ReorderableStripTab(
                    key = agentSession.sessionId,
                    items = agents.sessions,
                    keyOf = { it.sessionId },
                    reorder = agentReorder,
                    onMove = onReorderAgent,
                    enabled = agentSession.sessionId != renamingId,
                ) { dragging ->
                    if (agentSession.sessionId == renamingId) {
                        TabRenameField(
                            initial = agentSession.title,
                            style = style,
                            onCommit = { name ->
                                onRenameAgent(agentSession.sessionId, name)
                                renamingId = null
                            },
                            onCancel = { renamingId = null },
                        )
                    } else {
                        val selected = sessionTab == ToolTab.Agent &&
                            agentSession.sessionId == agents.selectedId
                        // The tab on screen is the one being watched: nothing it does is news to anyone.
                        // See [AgentSession.unseen].
                        DisposableEffect(agentSession, selected) {
                            if (selected) agentSession.watch()
                            onDispose { if (selected) agentSession.unwatch() }
                        }
                        // A message from another agent waits on the user exactly as a question does,
                        // so it is marked as one until it is delivered or discarded. So does a file to save.
                        val held = agentSession.needsAnswer
                        val activity = if (held) Activity.Asking else agentSession.activity
                        val unseen = (agentSession.unseen || held) && !selected
                        val colors = remember(isDark) { AgentStatusColors(isDark) }
                        val emphasis = if (unseen) colors.label(activity, isDark) ?: palette.selectedText else null
                        ToolStripTab(
                            label = agentSession.title,
                            selected = selected,
                            isDark = isDark,
                            style = style,
                            onClick = { onSelectAgent(agentSession.sessionId) },
                            onClose = { onCloseAgent(agentSession.sessionId) },
                            onRename = { renamingId = agentSession.sessionId },
                            contextMenu = {
                                listOfNotNull(
                                    TabMenuItem.Item("Rename…") { renamingId = agentSession.sessionId },
                                    messagesMenuItem(agentSession),
                                    if (agentSession.isPrivate) null else TabMenuItem.Submenu(
                                        "Send to project",
                                        if (otherProjects.isEmpty()) {
                                            listOf(TabMenuItem.Item("No other open projects", enabled = false) {})
                                        } else {
                                            otherProjects.map { project ->
                                                val label = projectMenuLabel(project, otherProjects)
                                                TabMenuItem.Item(label) {
                                                    onSendAgentToProject(agentSession.sessionId, project)
                                                }
                                            }
                                        },
                                    ),
                                )
                            },
                            leading = {
                                AgentStatusMark(
                                    activity = activity,
                                    unseen = unseen,
                                    since = agentSession.activitySince,
                                    isDark = isDark,
                                )
                            },
                            emphasis = emphasis,
                            // A question nobody has seen tints the whole tab, not only its name: it is the
                            // one state where the agent can do nothing at all until somebody comes.
                            wash = if (unseen && activity == Activity.Asking) colors.asking.copy(alpha = 0.16f) else null,
                            dragging = dragging,
                        )
                    }
                }
            }
        }
        // The selector tab for the sessions, which is also called Agent, only shows if there are no
        // sessions running; otherwise that functionality is only accessible from the + button.
        if (showPickerTab) {
            ToolStripTab(
                label = "$AGENT_GLYPH ${AgentSession.DEFAULT_TITLE}",
                // Only when the pane is actually holding the picker. Without the second clause this
                // tab and the selected session's would both draw as the current one; the first
                // covers a pane that has not been pointed anywhere yet, which is a fresh project —
                // the picker is what such a pane holds, so this is the tab it is holding it in.
                selected = (sessionTab == null || sessionTab == ToolTab.Agent) &&
                    agents.selectedId == null,
                isDark = isDark,
                style = style,
                onClick = onShowPicker,
                // Closes like a terminal's does, and reserves the same room whether or not the × is
                // showing. What it closes is the tab and nothing else — no session hangs off it —
                // which is the same thing closing the last terminal does to the strip. The "+" puts
                // another one there.
                onClose = { agents.hidePickerTab() },
            )
        }
        NewAgentButton(
            isDark = isDark,
            onClick = onShowPicker,
            modifier = Modifier.bringIntoViewRequester(agentPlus),
        )
        // The launcher runs close the strip. They arrive from the ▶ menu rather than from a "+"
        // here, so there is no button after them.
        runs.sessions.forEach { run ->
            key(run.id) {
                if (run.id == renamingId) {
                    TabRenameField(
                        initial = run.title,
                        style = style,
                        onCommit = { name ->
                            runs.rename(run.id, name)
                            renamingId = null
                        },
                        onCancel = { renamingId = null },
                    )
                } else {
                    // Starting a script selects its tab, and the ▶ menu that started it is at the
                    // other end of the window — so the tab has to come to the user rather than wait
                    // behind the scroll arrow for them to go and find it.
                    val requester = remember { BringIntoViewRequester() }
                    val isSelected = sessionTab == ToolTab.Run && run.id == runs.selectedId
                    // Not [RevealWhenSelected], which sits out the first pass so a project doesn't
                    // open scrolled along to whatever was selected when it was laid out. A run tab's
                    // first pass *is* the moment the user started it, and a restored one is never
                    // the selected tab, so there is nothing to sit out.
                    LaunchedEffect(isSelected) { if (isSelected) requester.bringIntoView() }
                    ToolStripTab(
                        label = "$RUN_GLYPH ${run.title}",
                        selected = isSelected,
                        isDark = isDark,
                        style = style,
                        onClick = { onSelectRun(run.id) },
                        onClose = { onCloseRun(run.id) },
                        onRename = { renamingId = run.id },
                        modifier = Modifier.bringIntoViewRequester(requester),
                    )
                }
            }
        }
    }
}

/** Shared drag-reorder state for a flat run of tabs in the strip. */
private class StripTabReorder {
    var draggingKey by mutableStateOf<String?>(null)
    var delta by mutableStateOf(0f)
    val widths = mutableStateMapOf<String, Int>()

    fun settle() {
        draggingKey = null
        delta = 0f
    }
}

/**
 * Wraps one tab in the session strip with drag-to-reorder. While dragging, the tab follows the
 * pointer (translation + raised above its neighbours); each time it travels past half a
 * neighbour's width we swap it with that neighbour so the strip reflows live — see [StripDrag.step].
 */
@Composable
private fun <T> ReorderableStripTab(
    key: String,
    items: List<T>,
    keyOf: (T) -> String,
    reorder: StripTabReorder,
    onMove: (from: Int, to: Int) -> Unit,
    enabled: Boolean = true,
    content: @Composable (dragging: Boolean) -> Unit,
) {
    val itemsUpdated by rememberUpdatedState(items)
    val onMoveUpdated by rememberUpdatedState(onMove)
    val dragging = reorder.draggingKey == key

    Box(
        modifier = Modifier
            .fillMaxHeight()
            .onSizeChanged { reorder.widths[key] = it.width }
            .zIndex(if (dragging) 1f else 0f)
            .graphicsLayer { translationX = if (dragging) reorder.delta else 0f }
            .pointerInput(key, enabled) {
                if (!enabled) return@pointerInput
                detectDragGestures(
                    onDragStart = {
                        reorder.draggingKey = key
                        reorder.delta = 0f
                    },
                    onDragEnd = { reorder.settle() },
                    onDragCancel = { reorder.settle() },
                    onDrag = { change, amount ->
                        change.consume()
                        reorder.delta += amount.x
                        val cur = itemsUpdated
                        val from = cur.indexOfFirst { keyOf(it) == key }
                        val sizes = cur.map { reorder.widths[keyOf(it)] ?: 0 }
                        val step = StripDrag.step(sizes, from, reorder.delta)
                        if (step != null) {
                            onMoveUpdated(from, step.to)
                            reorder.delta -= step.travelled
                        }
                    },
                )
            },
    ) {
        content(dragging)
    }
}

/**
 * One row of tabs: the scrolling run of them, an arrow at each end once they overflow, and an
 * optional control pinned past the right-hand arrow.
 *
 * Drawn here rather than with Jewel's `TabStrip` for the same reason the editor bar is (see
 * [TabStripBar]): these strips are not flat lists of tabs. They have buttons wedged between their
 * halves, and they need the scroll position that `TabStrip` keeps to itself — a tool region is only
 * a few hundred pixels wide, so a couple of terminals is all it takes to push the rest off the end,
 * and arrows the user can press are the way back. The tab itself is still drawn from the theme's
 * tab style, so it looks like the Jewel strip it replaces.
 */
@Composable
private fun StripRow(
    style: TabStyle,
    isDark: Boolean,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    // maxValue is Int.MAX_VALUE until the row has been measured once; treating that as overflow
    // would flash both arrows on the first frame every time a project opens.
    val overflowing = scroll.maxValue in 1 until Int.MAX_VALUE
    val step = (scroll.viewportSize * 3 / 4).coerceAtLeast(MIN_SCROLL_STEP)

    val palette = remember(isDark) { StripPalette(isDark) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(style.metrics.tabHeight)
            .background(palette.strip)
            .drawWithContent {
                drawContent()
                drawLine(
                    palette.divider,
                    Offset(0f, size.height - 0.5f),
                    Offset(size.width, size.height - 0.5f),
                    strokeWidth = 1f,
                )
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (overflowing) {
            ScrollArrow(pointsLeft = true, enabled = scroll.canScrollBackward, isDark = isDark) {
                scope.launch { scroll.animateScrollTo(scroll.value - step) }
            }
        }
        Row(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalScroll(scroll)
                .selectableGroup(),
        ) {
            content()
        }
        if (overflowing) {
            ScrollArrow(pointsLeft = false, enabled = scroll.canScrollForward, isDark = isDark) {
                scope.launch { scroll.animateScrollTo(scroll.value + step) }
            }
        }
        trailing?.invoke()
    }
}

/** Folds the entire right-hand side panel (sessions and tools) away, and brings it back. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun SidePanelToggleButton(collapsed: Boolean, isDark: Boolean, onClick: () -> Unit) {
    val tint = if (isDark) ProjectIconTintDark else ProjectIconTintLight
    Tooltip(tooltip = { Text(if (collapsed) "Show the side panel" else "Hide the side panel") }) {
        Box(
            modifier = Modifier.size(22.dp).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Text(if (collapsed) "◀" else "▶", color = tint)
        }
    }
}

/**
 * The narrow right-edge rail shown while the side panel is hidden, keeping the restore button at
 * the top-right corner where the hide button sat.
 */
@Composable
internal fun CollapsedSidePanelStrip(onExpand: () -> Unit) {
    val isDark = JewelTheme.isDark
    val style = JewelTheme.defaultTabStyle
    val palette = remember(isDark) { StripPalette(isDark) }
    val divider = if (isDark) Color(0xFF323438) else Color(0xFFD0D2D5)
    Row(modifier = Modifier.fillMaxHeight().background(palette.strip)) {
        Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(divider))
        Column(modifier = Modifier.width(22.dp).fillMaxHeight()) {
            Box(
                modifier = Modifier.fillMaxWidth().height(style.metrics.tabHeight),
                contentAlignment = Alignment.Center,
            ) {
                SidePanelToggleButton(collapsed = true, isDark = isDark, onClick = onExpand)
            }
        }
    }
}

/**
 * The strips' own colours, in place of the theme's tab style.
 *
 * The theme's selected tab is a shade off its neighbours with a thin rule under it, and on a strip
 * of agent tabs all called after their conversations that is not enough to keep track of which one
 * you are in. So the strip sits a step darker than the panels, the tabs are divided from
 * each other, and the selected one is lifted to the panel's own colour, set in bold, and ruled in
 * the accent — three marks at once, any one of which would say it.
 */
internal class StripPalette(isDark: Boolean) {
    val strip = if (isDark) Color(0xFF1E1F22) else Color(0xFFE8EAED)
    val selected = if (isDark) Color(0xFF2B2D30) else Color(0xFFFFFFFF)
    val hovered = if (isDark) Color(0xFF26282B) else Color(0xFFDDE0E4)
    val divider = if (isDark) Color(0xFF393B40) else Color(0xFFCDD0D5)
    val text = if (isDark) Color(0xFF8B8F99) else Color(0xFF5E636B)
    val selectedText = if (isDark) Color(0xFFDFE1E5) else Color(0xFF1F2329)
    val accent = if (isDark) Color(0xFF548AF7) else Color(0xFF3574F0)
}

/** The accent rule under the selected tab. Heavier than the theme's, which is the point of it. */
private val SELECTED_RULE = 3.dp

/** Formats a project path for the "Send to project" menu, disambiguating if multiple projects share a name. */
private fun projectMenuLabel(project: Path, all: List<Path>): String {
    val name = project.fileName?.toString() ?: project.toString()
    val duplicates = all.count { (it.fileName?.toString() ?: it.toString()) == name } > 1
    return if (duplicates) {
        val parent = project.parent?.fileName?.toString()
        if (parent != null) "$parent/$name" else project.toString()
    } else {
        name
    }
}

val LocalWindow = staticCompositionLocalOf<java.awt.Window?> { null }

/** Turns [session]'s messages to other agents on or off, or null for a private tab, which has none. */
internal fun messagesMenuItem(session: AgentSession): TabMenuItem.Item? {
    if (session.isPrivate) return null
    val on = AgentMessages.maySend(session)
    return TabMenuItem.Item(if (on) "Stop messages to other agents" else "Allow messages to other agents") {
        AgentMessages.setMaySend(session, !on)
    }
}

/** An entry in a tool strip tab's context menu. */
internal sealed interface TabMenuItem {
    class Item(val label: String, val enabled: Boolean = true, val onClick: () -> Unit) : TabMenuItem
    class Submenu(val label: String, val items: List<TabMenuItem>) : TabMenuItem
}

/**
 * Displays a context menu for a strip tab using a heavyweight Swing [javax.swing.JPopupMenu].
 *
 * This uses a Swing heavyweight popup (`isLightWeightPopupEnabled = false`) rather than Compose's
 * `ContextMenuArea` because the area directly beneath the strip is a [SwingPanel] hosting JediTerm
 * (a heavyweight AWT component). Compose popups are lightweight and composited underneath heavyweight
 * components, cutting off all items that extend past the strip into the terminal area. A heavyweight
 * Swing popup is backed by a native [javax.swing.JWindow], floating above all AWT components.
 */
internal fun showTabContextMenu(
    window: java.awt.Window,
    isDark: Boolean,
    items: List<TabMenuItem>,
) {
    val mouseLoc = java.awt.MouseInfo.getPointerInfo()?.location ?: return
    val pt = java.awt.Point(mouseLoc)
    javax.swing.SwingUtilities.convertPointFromScreen(pt, window)

    val bg = if (isDark) java.awt.Color(0x2B, 0x2D, 0x30) else java.awt.Color(0xFF, 0xFF, 0xFF)
    val fg = if (isDark) java.awt.Color(0xDF, 0xE1, 0xE5) else java.awt.Color(0x1F, 0x23, 0x29)
    val disabledFg = if (isDark) java.awt.Color(0x6F, 0x73, 0x7A) else java.awt.Color(0x99, 0x9D, 0xA6)
    val selBg = java.awt.Color(0x35, 0x74, 0xF0)
    val selFg = java.awt.Color.WHITE
    val borderColor = if (isDark) java.awt.Color(0x43, 0x45, 0x4A) else java.awt.Color(0xD0, 0xD2, 0xD5)
    val font = java.awt.Font(java.awt.Font.SANS_SERIF, java.awt.Font.PLAIN, 12)

    val menu = javax.swing.JPopupMenu().apply {
        isLightWeightPopupEnabled = false
        background = bg
        border = javax.swing.BorderFactory.createCompoundBorder(
            javax.swing.BorderFactory.createLineBorder(borderColor, 1),
            javax.swing.BorderFactory.createEmptyBorder(4, 0, 4, 0),
        )
    }

    fun styleItem(item: javax.swing.JMenuItem, enabled: Boolean) {
        item.font = font
        item.background = bg
        item.foreground = if (enabled) fg else disabledFg
        item.isEnabled = enabled
        item.isOpaque = true
        item.border = javax.swing.BorderFactory.createEmptyBorder(5, 14, 5, 14)
        item.setUI(object : javax.swing.plaf.basic.BasicMenuItemUI() {
            override fun installDefaults() {
                super.installDefaults()
                selectionBackground = selBg
                selectionForeground = selFg
                disabledForeground = disabledFg
            }
        })
    }

    fun styleMenu(submenu: javax.swing.JMenu) {
        submenu.font = font
        submenu.background = bg
        submenu.foreground = fg
        submenu.isOpaque = true
        submenu.border = javax.swing.BorderFactory.createEmptyBorder(5, 14, 5, 14)
        submenu.popupMenu.isLightWeightPopupEnabled = false
        submenu.popupMenu.background = bg
        submenu.popupMenu.border = javax.swing.BorderFactory.createCompoundBorder(
            javax.swing.BorderFactory.createLineBorder(borderColor, 1),
            javax.swing.BorderFactory.createEmptyBorder(4, 0, 4, 0),
        )

        val arrow = object : javax.swing.Icon {
            override fun getIconWidth() = 6
            override fun getIconHeight() = 8
            override fun paintIcon(c: java.awt.Component?, g: java.awt.Graphics, x: Int, y: Int) {
                val g2 = g.create() as java.awt.Graphics2D
                g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
                g2.color = if ((c as? javax.swing.JMenuItem)?.isArmed == true) selFg else fg
                val p = java.awt.geom.Path2D.Float()
                p.moveTo(x.toFloat(), y.toFloat())
                p.lineTo((x + 5).toFloat(), (y + 4).toFloat())
                p.lineTo(x.toFloat(), (y + 8).toFloat())
                p.closePath()
                g2.fill(p)
                g2.dispose()
            }
        }

        submenu.setUI(object : javax.swing.plaf.basic.BasicMenuUI() {
            override fun installDefaults() {
                super.installDefaults()
                selectionBackground = selBg
                selectionForeground = selFg
                disabledForeground = disabledFg
                arrowIcon = arrow
            }
        })
    }

    fun populate(container: javax.swing.JComponent, entries: List<TabMenuItem>) {
        for (entry in entries) {
            when (entry) {
                is TabMenuItem.Item -> {
                    val item = javax.swing.JMenuItem(entry.label)
                    styleItem(item, entry.enabled)
                    if (entry.enabled) {
                        item.addActionListener { entry.onClick() }
                    }
                    container.add(item)
                }
                is TabMenuItem.Submenu -> {
                    val sub = javax.swing.JMenu(entry.label)
                    styleMenu(sub)
                    populate(sub, entry.items)
                    container.add(sub)
                }
            }
        }
    }

    populate(menu, items)
    menu.show(window, pt.x, pt.y)
}

/**
 * One tab in the strip: its label, the selected marks (see [StripPalette]), and — for a closeable
 * one — a close "x" once the pointer is on it, and [onRename] on a right-click.
 *
 * [leading] is drawn in front of the label: an agent tab's status mark. [emphasis] colours the label
 * and sets it in bold whether or not the tab is selected, and [wash] tints the whole tab — both for a
 * tab that has something to say that nobody has seen yet.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun ToolStripTab(
    label: String,
    selected: Boolean,
    isDark: Boolean,
    style: TabStyle,
    onClick: () -> Unit,
    onClose: (() -> Unit)?,
    onRename: (() -> Unit)? = null,
    contextMenu: (() -> List<TabMenuItem>)? = null,
    modifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    emphasis: Color? = null,
    wash: Color? = null,
    dragging: Boolean = false,
) {
    val window = LocalWindow.current
    val palette = remember(isDark) { StripPalette(isDark) }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val background = when {
        selected -> palette.selected
        wash != null -> wash
        dragging || hovered -> palette.hovered
        else -> Color.Transparent
    }
    val content = emphasis ?: if (selected) palette.selectedText else palette.text

    Box(
        modifier = modifier
            .fillMaxHeight()
            .background(background)
            .tabUnderline(selected, palette.accent, SELECTED_RULE)
            .let { m -> if (selected || dragging) m else m.tabDivider(palette.divider) }
            .hoverable(interaction)
            // Right-click: if a context menu is provided, show it as a heavyweight Swing menu
            // so it floats above the heavyweight AWT terminal panel instead of being composited
            // underneath it. Otherwise, fall back to onRename directly.
            .let { m ->
                if (contextMenu != null && window != null) {
                    m.pointerInput(contextMenu, isDark, window) {
                        secondaryClicks {
                            showTabContextMenu(window, isDark, contextMenu())
                        }
                    }
                } else if (onRename != null) {
                    m.pointerInput(onRename) { secondaryClicks(onRename) }
                } else {
                    m
                }
            }
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxHeight().padding(start = 10.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(style.metrics.closeContentGap),
        ) {
            if (leading != null) leading()
            Text(
                text = label,
                color = content,
                fontWeight = if (selected || emphasis != null) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = TAB_MAX_WIDTH),
            )
            if (onClose != null) {
                // Reserve the close zone whether or not it's showing, so the label doesn't shift as
                // the pointer moves across the strip. Shown on hover or when selected.
                Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                    if (hovered || selected) CloseButton(isDark = isDark, onClose = onClose)
                }
            } else {
                Box(modifier = Modifier.width(4.dp))
            }
        }
    }
}

/**
 * A hairline down a tab's right edge, stopping short of top and bottom, so neighbouring tabs read as
 * separate things rather than one run of text. Painted for the reason [tabUnderline] is.
 */
private fun Modifier.tabDivider(color: Color): Modifier = drawWithContent {
    drawContent()
    val inset = size.height * 0.25f
    val x = size.width - 0.5f
    drawLine(color, Offset(x, inset), Offset(x, size.height - inset), strokeWidth = 1f)
}

/**
 * Calls [onRightClick] for every press of the secondary button, taking the event on the
 * [Initial][PointerEventPass.Initial] pass and consuming it so nothing behind this node — the tab's
 * own `clickable` included — treats it as a click of its own.
 */
internal suspend fun PointerInputScope.secondaryClicks(onRightClick: () -> Unit) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                event.changes.forEach { it.consume() }
                onRightClick()
            }
        }
    }
}

/**
 * A terminal tab mid-rename: the label swapped for an editable one, filled with the current name and
 * selected, so typing replaces it. Enter keeps the new name, Esc — or clicking anywhere else —
 * leaves the old one.
 *
 * Renaming happens here in the strip rather than through a menu or a dialog because the strip is the
 * only part of the tool panel that is certain to be on screen: the terminal under it is a
 * heavyweight AWT component, and every Compose popup — a context menu included — is composited
 * *below* it, so a menu opened over a terminal is drawn behind it and all the user sees is the
 * sliver that overhangs the strip.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun TabRenameField(
    initial: String,
    style: TabStyle,
    onCommit: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val state = rememberTextFieldState(initial, TextRange(0, initial.length))
    val palette = StripPalette(JewelTheme.isDark)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    // The field is composed unfocused and asks for focus a beat later, so "lost focus" only means
    // the user clicked away once it has actually had it — without this the first callback, which
    // arrives before the request lands, cancels the rename the instant it opens.
    var everFocused by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxHeight()
            .background(palette.selected)
            .tabUnderline(true, palette.accent, SELECTED_RULE)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        BasicTextField(
            state = state,
            modifier = Modifier
                .width(RENAME_FIELD_WIDTH)
                .focusRequester(focus)
                // A rename left open on a tab the user has moved on from is a trap — the next click
                // in the strip would be typing into it. Losing focus drops it.
                .onFocusChanged { focusState ->
                    if (focusState.isFocused) everFocused = true else if (everFocused) onCancel()
                }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Enter, Key.NumPadEnter -> { onCommit(state.text.toString()); true }
                        Key.Escape -> { onCancel(); true }
                        else -> false
                    }
                },
            textStyle = JewelTheme.defaultTextStyle.copy(color = style.colors.contentSelected),
            lineLimits = TextFieldLineLimits.SingleLine,
            cursorBrush = SolidColor(style.colors.contentSelected),
        )
    }
}

/**
 * Scrolls a tab into view when it becomes the selected one, which is what makes a jump made from
 * outside the strip — Ctrl+Shift+F to Search, Alt+F7 to Usages — land somewhere the user can see.
 *
 * Skipped on the first pass: the strip should open at its start, showing the terminals, rather than
 * scrolled along to whichever tab happened to be selected when the project was laid out.
 */
@Composable
private fun RevealWhenSelected(requester: BringIntoViewRequester, selected: Boolean) {
    var settled by remember { mutableStateOf(false) }
    LaunchedEffect(selected) {
        if (selected && settled) requester.bringIntoView()
        settled = true
    }
}

/** The "+" after the terminals: opens another one at the project root, to the right of the last. */
@OptIn(ExperimentalJewelApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun NewTerminalButton(isDark: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tint = if (isDark) ProjectIconTintDark else ProjectIconTintLight
    Tooltip(tooltip = { Text("New terminal at the project root") }) {
        Box(
            modifier = modifier.fillMaxHeight().width(24.dp).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(13.dp)) { drawPlusIcon(tint) }
        }
    }
}

/**
 * The "+" after the agent sessions: an empty agent tab, holding the picker, which becomes a session
 * once an account is chosen in it. Drawn exactly as the terminals' is.
 */
@OptIn(ExperimentalJewelApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun NewAgentButton(isDark: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val tint = if (isDark) ProjectIconTintDark else ProjectIconTintLight
    Tooltip(tooltip = { Text("New agent tab") }) {
        Box(
            modifier = modifier.fillMaxHeight().width(24.dp).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(13.dp)) { drawPlusIcon(tint) }
        }
    }
}

/**
 * One end of the strip when it has more tabs than it can show. Both arrows appear together — an
 * arrow that comes and goes as the strip reaches its ends is a moving target — and the one with
 * nothing left to reveal greys out.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ScrollArrow(pointsLeft: Boolean, enabled: Boolean, isDark: Boolean, onClick: () -> Unit) {
    val base = if (isDark) ProjectIconTintDark else ProjectIconTintLight
    val tint = if (enabled) base else base.copy(alpha = 0.35f)
    Box(
        modifier = Modifier.fillMaxHeight().width(18.dp).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(9.dp)) { drawChevron(tint, pointsLeft) }
    }
}
