package iondrive.nop

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.LocalTextContextMenu
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.window.ApplicationScope
import androidx.compose.ui.window.LocalWindowExceptionHandlerFactory
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import iondrive.nop.agent.Accounts
import iondrive.nop.agent.AddressGuard
import iondrive.nop.agent.Activity
import iondrive.nop.agent.AgentConfig
import iondrive.nop.agent.AgentSessionStore
import iondrive.nop.agent.ProjectSyncStore
import kotlin.time.Duration.Companion.seconds
import iondrive.nop.agent.Backup
import iondrive.nop.agent.CliUpdates
import iondrive.nop.git.ProjectGitPoller
import iondrive.nop.git.RepoWatcher
import iondrive.nop.ipc.Handover
import iondrive.nop.ipc.Restart
import iondrive.nop.ipc.SingleInstance
import iondrive.nop.recovery.BrokenWindow
import iondrive.nop.recovery.EndSignals
import iondrive.nop.recovery.HeapRecovery
import iondrive.nop.recovery.LaunchJournal
import iondrive.nop.recovery.LocalWindowId
import iondrive.nop.recovery.WindowRecovery
import iondrive.nop.recovery.recoverFromLastLaunch
import iondrive.nop.spell.Dictionary
import iondrive.nop.ui.App
import iondrive.nop.ui.DoubleShiftDetector
import iondrive.nop.ui.LocalWindow
import iondrive.nop.ui.NopTextContextMenu
import iondrive.nop.ui.ProjectBar
import iondrive.nop.ui.ProjectTreeState
import iondrive.nop.ui.RestartDialog
import iondrive.nop.ui.SharePasswordDialog
import iondrive.nop.ui.TerminalStore
import iondrive.nop.browser.SlackBrowsers
import iondrive.nop.ui.SlackWindows
import iondrive.nop.ui.SlackFloatingWindows
import iondrive.nop.ui.ThemeFonts
import iondrive.nop.ui.UiStallWatchdog
import iondrive.nop.ui.projectAgentNews
import iondrive.nop.ui.WindowPickerPanel
import iondrive.nop.ui.nopMenuStyle
import iondrive.nop.ui.projectTint
import iondrive.nop.ui.projectWindowIcon
import iondrive.nop.update.SelfUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.ui.ComponentStyling
import org.jetbrains.jewel.ui.component.styling.LocalMenuStyle
import java.awt.Frame
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

// The size a window opens at when no saved geometry says otherwise.
private const val DEFAULT_WINDOW_WIDTH = 1000
private const val DEFAULT_WINDOW_HEIGHT = 700

// How often the workspace looks at whether each open project's dirty dot needs updating. A tick
// where nothing has changed on disk costs a counter comparison per project, so this stays short;
// what a tick may actually *walk* is bounded by ProjectGitPoller instead.
private const val PROJECT_GIT_POLL_MS = 3000L

// How long nop has to have been up, windows and all, before a newly installed version counts as working.
private const val HEALTHY_AFTER_MS = 10_000L

/** How long a thread that saw the heap run out waits for the UI thread to start the restart. */
private const val HEAP_RESTART_WAIT_S = 10L

@OptIn(FlowPreview::class, ExperimentalComposeUiApi::class)
fun main(args: Array<String>) {
    // Before anything that can reach a running nop, or even write to its log: a launch that was
    // only asking what nop takes must not be one that restarts it. See [LaunchArgs].
    var adoptFrom: Path? = null
    val argPaths = when (val launch = LaunchArgs.parse(args)) {
        is LaunchArgs.Open -> launch.projects
        is LaunchArgs.Adopt -> {
            adoptFrom = launch.manifest
            emptyList()
        }
        LaunchArgs.Help -> {
            println(LaunchArgs.USAGE)
            exitProcess(0)
        }
        LaunchArgs.UpdateProbe -> {
            println(iondrive.nop.update.UpdateProbe.answer())
            exitProcess(0)
        }
        // Before the log's startup line, the single-instance check and any window: a worker is a
        // part of the nop that started it, not a nop of its own.
        LaunchArgs.Worker -> exitProcess(iondrive.nop.worker.WorkerProcess.serve(System.`in`, System.out))
        // Allowed from inside an agent's session, since it is what an agent should do instead of
        // starting a nop itself. It asks, and starts nothing.
        LaunchArgs.Restart -> exitProcess(requestRestart())
        LaunchArgs.RestartIntoRelease -> exitProcess(requestRestart(intoRelease = true))
        is LaunchArgs.Invalid -> {
            System.err.println("nop: ${launch.why}\n\n${LaunchArgs.USAGE}")
            exitProcess(2)
        }
    }

    // An agent has no business starting the user's nop: forwarding raises the user's windows, a
    // launch from a fresh build quits the running nop and ends every agent tab, and a nop started
    // from an agent's shell carries that session into every tab it runs. See [AgentLaunchGuard].
    AgentLaunchGuard.refusal(
        env = System.getenv(),
        configRoot = Settings.configRoot,
        usersConfigRoot = Paths.get(System.getProperty("user.home"), ".config"),
        running = { SingleInstance.isRunning(Settings.configRoot) },
    )?.let { refusal ->
        System.err.println(refusal)
        exitProcess(2)
    }

    // First thing, before any UI: route uncaught throwables to ~/.config/nop/nop.log. Without this
    // a crash on the AWT thread takes the window down and leaves no trace anywhere findable.
    Log.install(args)
    // An update being started for the first time has got past its launcher: see [SelfUpdate.noteStarted].
    SelfUpdate.noteStarted()
    // An OutOfMemoryError can land in any thread and leave it broken; the heap watcher restarts nop
    // in place instead, once the windows exist to hand over (see HeapRecovery.restart below).
    Log.onThrowable = HeapRecovery::outOfMemory
    HeapRecovery.install()
    // What the runtime on disk is now, to tell later whether it was replaced under this nop.
    iondrive.nop.update.RuntimeFiles.note()

    // A newer version of this install — staged by an earlier run, or already installed under the
    // user's home for a package install this launcher belongs to — starts in place of this one. Only
    // when no nop is running: there is nothing yet to carry over, and a launch that would only have
    // forwarded to a running nop must not become a different build that takes that nop over.
    if (adoptFrom == null && !SingleInstance.isRunning(Settings.configRoot)) {
        SelfUpdate.redirectAtStart()?.let { launcher ->
            val errno = Restart.execNow(launcher, args.toList())
            Log.error("update: could not start $launcher (errno $errno); carrying on as this version", null)
        }
    }

    // A restart in place: this process was the nop before, and the exec that made it this one kept
    // its pid, its children and the terminals it handed over (see [Handover]). It is the primary
    // already — there is nobody to forward to — so it takes those up and carries on starting. A
    // handover that turns out not to be this process's is any other launch.
    //
    // Otherwise, if another nop is already running, hand the requested paths off to it (or just ask
    // it to come to the foreground when no paths were supplied) and exit. The primary owns every
    // window, so it can raise the one that already holds the project rather than opening a second.
    if (adoptFrom == null && SingleInstance.tryForward(argPaths, Settings.configRoot)) exitProcess(0)
    LinuxMemoryScope.start(args, adopting = adoptFrom != null)
    // Before any window, so before this nop can have a private session of its own.
    runCatching { iondrive.nop.agent.PrivateRun.sweep() }.onFailure { Log.warn("could not look for old private sessions: $it") }
    LinuxSoftwareRendering.start(args, adopting = adoptFrom != null)
    if (adoptFrom != null && !Handover.adopt(adoptFrom) && SingleInstance.tryForward(argPaths, Settings.configRoot)) exitProcess(0)

    // Only the nop that owns the windows backs the sessions up — see [Backup].
    Backup.start()

    // And keeps the user's own email addresses out of what its agents send — see [AddressGuard].
    AddressGuard.start()

    // And keeps itself up to date, when it is a release install — see [SelfUpdate].
    SelfUpdate.start()

    CliUpdates.start()

    // The other way the UI thread fails without a trace: not by throwing, but by stopping. Only the
    // nop that owns the windows has a UI thread worth watching.
    UiStallWatchdog.start()

    // And the third: ended from outside by a signal, which the embedded browser's handlers would
    // otherwise answer by taking the process down with nothing logged. See [EndSignals].
    EndSignals.install()

    val startup = resolveStartup(argPaths.firstOrNull())
    if (startup.workspaces.isEmpty()) exitProcess(0)

    // What nop held back from drawing last time, and whether the last launch died on its way up —
    // in which case what it had on screen is held back too, rather than drawn again to the same end.
    // Before any window opens, so a tab that kills nop at startup does it once. See [LaunchJournal].
    recoverFromLastLaunch()
    // Set when a window's recovery restarts nop: that restart is not an ordinary end. See [WindowRecovery].
    var restartingToRecover = false

    // Register all carried tabs before composition can restore a second copy. Their visible
    // widgets are made by the windows; the hidden ones attach between frames below.
    val terminalsToAttach = Handover.incoming?.let { incoming ->
        RestartInPlace.reapStrays(incoming.strays)
        val accounts = Accounts.load().accounts
        val place = FutureTask { RestartInPlace.place(incoming, accounts) }
        SwingUtilities.invokeAndWait(place)
        place.get()
    }.orEmpty().toMutableList()

    // Read the spellchecker's word lists while the window is still being built. They're wanted the
    // moment a file or diff is on screen, and a diff checks its lines during composition — so
    // without this the ~90k-word load would be the first thing the UI thread does after opening one.
    Thread { Dictionary.warmUp() }.apply { isDaemon = true; name = "dictionary-warmup" }.start()

    // Before the first window: a window takes its class as it is created. See [WindowClass].
    WindowClass.apply()

    // Not exiting the process when the last window closes, so a restart can replace it instead.
    application(exitProcessOnExit = false) {
        // Every window the user has: a name, its own bar of project tabs, and whether it is showing.
        // Restored from disk (upgrading an older single-window layout on the way in — see
        // [Settings.loadWorkspaces]) and saved back on every change. A window the user closes stays
        // on this list with `open = false`, so its tabs are still there to come back to.
        val workspaces = remember { mutableStateListOf<Workspace>().apply { addAll(startup.workspaces) } }
        // Most-recently-used projects, newest first, backing the "Project" menu over every window's
        // file tree. Seeded from disk unioned with whatever's open now, so even a first run (before
        // this list was tracked) offers the current projects once they're closed.
        val recentProjects = remember {
            mutableStateListOf<Path>().apply {
                val open = Workspaces.allProjects(startup.workspaces)
                addAll((open + Settings.loadRecentProjects()).map { it.toAbsolutePath().normalize() }.distinct())
            }
        }
        var darkMode by remember { mutableStateOf(Settings.loadDarkMode()) }
        // The live windows, captured so a "show this window" click — and the IPC focus signal — can
        // raise one that is already on screen rather than doing nothing.
        val windowRefs = remember { mutableStateMapOf<Long, androidx.compose.ui.awt.ComposeWindow>() }
        // The window that last had the pointer or the keyboard in it, which is where a project
        // arriving from the command line lands when no window already holds it.
        var focusedId by remember { mutableStateOf(startup.focused) }
        // A `nop --restart` waiting on the user's answer: the session id of the agent tab that asked,
        // or "" when it came from outside one. Shown over the window in front — see [RestartDialog].
        var restartAsker by remember { mutableStateOf<String?>(null) }
        // The same question, asked by the user from the bar's restart button: see [requestRestart].
        var restartByUser by remember { mutableStateOf(false) }
        // Where a restart the user agrees to goes: null for the launcher this nop started from, else the
        // release `nop --restart --release` named — see [Restart.releaseLauncher].
        var restartInto by remember { mutableStateOf<Path?>(null) }

        fun bumpRecent(path: Path) {
            val norm = path.toAbsolutePath().normalize()
            recentProjects.remove(norm)
            recentProjects.add(0, norm)
        }

        /** Replaces the workspace with [id] in place, leaving the rest of the window list alone. */
        fun mutate(id: Long, transform: (Workspace) -> Workspace) {
            val idx = workspaces.indexOfFirst { it.id == id }
            if (idx >= 0) workspaces[idx] = transform(workspaces[idx])
        }

        fun raiseWindow(id: Long) {
            val w = windowRefs[id] ?: return
            if ((w.extendedState and Frame.ICONIFIED) != 0) {
                w.extendedState = w.extendedState and Frame.ICONIFIED.inv()
            }
            w.toFront()
            w.requestFocus()
        }

        /** Shows a window that was closed, and raises whichever window it is either way. */
        fun showWindow(id: Long) {
            mutate(id) { it.copy(open = true, closedAt = null) }
            focusedId = id
            // A window that has just been added to the composition has no AWT peer yet, so the raise
            // waits for the frame that creates it.
            SwingUtilities.invokeLater { raiseWindow(id) }
        }

        /**
         * Opens [path] as a new tab of the window with id [into], and shows it. A project that
         * already has a tab — in this window or another — gets a second one rather than the first
         * being reused: two tabs on one project are two places to work in it, and every gesture that
         * comes through here (the project menu, the browse dialog, the bar's "+") is the user asking
         * for a tab outright.
         */
        fun openProject(into: Long, path: Path) {
            val norm = path.toAbsolutePath().normalize()
            Log.info("open project $norm in window $into")
            val tabId = Workspaces.nextTabId(workspaces)
            mutate(into) { ws ->
                // At the end of the bar, where the "+" that opened it is: a new tab appearing in the
                // middle of the row shunts the rest along, and the tab you just made is then not
                // where you were looking. Dragging puts it wherever the user wants it.
                ws.copy(tabs = ws.tabs + ProjectTab(tabId, norm), active = tabId, open = true, closedAt = null)
            }
            focusedId = into
            bumpRecent(norm)
        }

        /** Renames a tab, or — on a blank name — hands it back to its project's directory name. */
        fun renameTab(id: Long, tabId: Long, name: String) {
            mutate(id) { ws ->
                ws.copy(tabs = ws.tabs.map { if (it.id == tabId) it.copy(name = name.trim()) else it })
            }
        }

        /** Another tab on the project the window with [id] is showing — the bar's "+". */
        fun newTab(id: Long) {
            val path = Workspaces.byId(workspaces, id)?.activeTab?.path ?: return
            openProject(id, path)
        }

        /**
         * Brings [path] into view in whichever window already has a tab on it, opening one in [into]
         * when none does, and raises that window. How a project arriving from outside lands —
         * `nop /some/dir`, or another instance forwarding its arguments: that asks to *see* a
         * project, where opening one by hand asks for a tab.
         */
        fun revealProject(into: Long, path: Path) {
            val norm = path.toAbsolutePath().normalize()
            val holder = Workspaces.containing(workspaces, norm)
            if (holder == null) {
                openProject(into, norm)
                SwingUtilities.invokeLater { raiseWindow(into) }
                return
            }
            val tab = holder.tabs.first { it.path == norm }
            mutate(holder.id) { it.copy(active = tab.id, open = true, closedAt = null) }
            focusedId = holder.id
            bumpRecent(norm)
            SwingUtilities.invokeLater { raiseWindow(holder.id) }
        }

        fun closeTab(id: Long, tabId: Long) {
            var closed: Path? = null
            mutate(id) { ws ->
                val tab = ws.tabs.firstOrNull { it.id == tabId } ?: return@mutate ws
                closed = tab.path
                ws.copy(
                    // The next active tab is read off the order as it stood before the removal.
                    active = ProjectTabs.activeAfterClose(ws.tabs, tabId, ws.active),
                    tabs = ws.tabs.filter { it.id != tabId },
                )
            }
            // Keep the just-closed project at the top of recents so it's one click to reopen.
            closed?.let { bumpRecent(it) }
        }

        /** A new, empty window, placed one cascade step off the window it was created from. */
        fun newWindow(name: String, from: Long): Long {
            val id = Workspaces.nextId(workspaces)
            val taken = workspaces.map { it.name }
            val fromWs = Workspaces.byId(workspaces, from)
            workspaces.add(
                Workspace(
                    id = id,
                    name = Workspaces.uniqueName(name, taken),
                    tabs = emptyList(),
                    geometry = Workspaces.cascade(fromWs?.geometry, 1),
                ),
            )
            focusedId = id
            return id
        }

        fun renameWindow(id: Long, name: String) {
            val taken = workspaces.filter { it.id != id }.map { it.name }
            mutate(id) { it.copy(name = Workspaces.uniqueName(name, taken)) }
        }

        /**
         * The user agreed to a restart: hand every running agent and terminal over, close the windows,
         * and let `main` replace this process with the build on disk — see [RestartInPlace]. The
         * windows are written down first, as [closeWindow] does before quitting: the save that follows
         * every change runs on the composition, which exiting takes down.
         *
         * [recovery] is nop restarting itself because something went wrong, which never moves to an
         * update: see [RestartInPlace.startedBy].
         */
        fun restartNow(recovery: Boolean = false) {
            restartAsker = null
            restartByUser = false
            val launcher = restartInto.takeUnless { recovery } ?: Restart.launcher() ?: return
            restartInto = null
            Settings.saveWorkspaces(workspaces.toList())
            RestartInPlace.prepare(launcher, recovery)
            exitApplication()
        }

        /**
         * The bar's restart button. Straight to the restart when nothing would be lost by it; when
         * something would — a launcher run that stops, or agents on a system nop cannot hand them
         * over on — the user is asked first.
         */
        fun requestRestart() {
            if (Handover.supported && RestartInPlace.runsThatStop().isEmpty()) restartNow() else restartByUser = true
        }

        /** Throws a parked window away, tabs and all — the picker's discard, once confirmed. */
        fun discardWindow(id: Long) {
            val idx = workspaces.indexOfFirst { it.id == id }
            if (idx >= 0 && !workspaces[idx].open) workspaces.removeAt(idx)
        }

        /**
         * Hands a project tab to another window, and brings that window out to receive it. The
         * windows are written back row by row rather than cleared and refilled: the list is what
         * gets persisted, and an emptied-then-rebuilt one can be seen — and saved — half done.
         */
        fun moveTab(tabId: Long, toId: Long) {
            val moved = Workspaces.moveTab(workspaces.toList(), tabId, toId)
            if (moved.size != workspaces.size) return
            moved.forEachIndexed { i, ws -> if (workspaces[i] != ws) workspaces[i] = ws }
            showWindow(toId)
        }

        /**
         * Closing a window puts it away rather than throwing it out: the workspace keeps its tabs and
         * comes back from any other window's picker. The last window on screen is different — there
         * is nowhere left to reopen it from, so closing that one quits nop, and it stays marked open
         * so the next launch starts where this one left off. So do the windows closed in quick
         * succession just before it: that was nop being put away a window at a time, not each of
         * them being parked (see [Workspaces.quitting]).
         */
        fun closeWindow(id: Long) {
            if (workspaces.count { it.open } <= 1) {
                val quitting = Workspaces.quitting(workspaces.toList(), System.currentTimeMillis())
                quitting.forEachIndexed { i, ws -> if (workspaces[i] != ws) workspaces[i] = ws }
                // Written here rather than left to the save that follows every change: that runs on
                // the composition, which quitting takes down before it gets the chance. Marking the
                // windows open doesn't flash them up either — the exit lands in the same frame.
                Settings.saveWorkspaces(quitting)
                exitApplication()
            } else {
                windowRefs.remove(id)
                val parked = Workspaces.park(workspaces.toList(), id, System.currentTimeMillis())
                if (parked.size == workspaces.size) {
                    // Parked: same list, one row changed.
                    parked.forEachIndexed { i, ws -> if (workspaces[i] != ws) workspaces[i] = ws }
                } else {
                    // A window with no tabs left in it isn't kept — there would be nothing to
                    // reopen, and the picker would offer an empty row for ever.
                    workspaces.removeAll { it.id == id }
                }
                if (focusedId == id) focusedId = workspaces.firstOrNull { it.open }?.id ?: id
            }
        }

        // Start the IPC server so subsequent `nop /some/path` invocations can forward to us.
        // Closed via DisposableEffect's onDispose when the app shuts down.
        DisposableEffect(Unit) {
            val handle = SingleInstance.bind(
                configRoot = Settings.configRoot,
                onOpen = { path ->
                    SwingUtilities.invokeLater {
                        val into = focusedId.takeIf { id -> workspaces.any { it.id == id && it.open } }
                            ?: workspaces.firstOrNull { it.open }?.id
                            ?: focusedId
                        revealProject(into, path)
                    }
                },
                onFocus = { SwingUtilities.invokeLater { raiseWindow(focusedId) } },
                onQuit = {
                    // A newer build is taking over the single-instance slot — step aside so the
                    // fresh code runs instead of this stale process lingering in the background.
                    SwingUtilities.invokeLater { exitApplication() }
                },
                onRestartIntoRelease = { asker ->
                    Restart.releaseLauncher().fold(
                        onSuccess = { release ->
                            Log.info("restart into the release at $release asked${asker?.let { " by agent session $it" } ?: ""}")
                            SwingUtilities.invokeLater {
                                restartInto = release
                                restartAsker = asker.orEmpty()
                                raiseWindow(focusedId)
                            }
                            null
                        },
                        onFailure = { it.message },
                    )
                },
                onRestart = { asker ->
                    if (Restart.launcher() == null) {
                        "this nop was not started from its launcher, so it has nothing to start again"
                    } else {
                        Log.info("restart asked${asker?.let { " by agent session $it" } ?: ""}")
                        SwingUtilities.invokeLater {
                            restartAsker = asker.orEmpty()
                            raiseWindow(focusedId)
                        }
                        null
                    }
                },
            )
            onDispose { handle?.close() }
        }

        // Persist the window list on every change — names, tabs, active tab, geometry, what's open.
        // An empty window list is saved too: the only way it empties is the user closing everything,
        // and that choice should survive a restart.
        LaunchedEffect(Unit) {
            snapshotFlow { workspaces.toList() }
                .distinctUntilChanged()
                .collectLatest { Settings.saveWorkspaces(it) }
        }
        // The active project of the focused window, kept as the single "what was in front last"
        // marker: it is what decides which window to open when a restored layout has none.
        LaunchedEffect(Unit) {
            snapshotFlow { workspaces.firstOrNull { it.id == focusedId }?.activeTab?.path }
                .distinctUntilChanged()
                .collectLatest { path -> withContext(Dispatchers.IO) { Settings.saveActiveProject(path) } }
        }
        LaunchedEffect(Unit) {
            snapshotFlow { recentProjects.toList() }
                .distinctUntilChanged()
                .collectLatest { Settings.saveRecentProjects(it) }
        }
        LaunchedEffect(darkMode) { Settings.saveDarkMode(darkMode) }
        // Up, with every window composed and the terminals handed over taken up: what tells an update
        // that it works, so the install's launchers move to it. See [SelfUpdate.markHealthy].
        LaunchedEffect(Unit) {
            for (terminal in terminalsToAttach) {
                withFrameNanos { }
                if (terminal.isStarted || terminal.isDisposed || terminal.handedOver) continue
                runCatching { terminal.getOrCreateWidget() }
                    .onFailure { Log.error("restart: could not attach terminal ${terminal.title}", it) }
            }
            if (terminalsToAttach.isNotEmpty()) Log.info("restart: attached ${terminalsToAttach.size} terminal reader(s)")
            // Do not keep closed terminals and their saved replay alive for this application's lifetime.
            terminalsToAttach.clear()
            // Messages in flight at restart can carry on once all terminal readers are attached.
            iondrive.nop.agent.AgentMessages.startPump()
            delay(HEALTHY_AFTER_MS)
            withContext(Dispatchers.IO) {
                LaunchJournal.up()
                SelfUpdate.markHealthy()
            }
        }
        // The last resort for a window that keeps failing with nothing on screen to blame: restart in
        // place, if that loses nothing — the same test as the bar's restart button skipping its question.
        SideEffect {
            WindowRecovery.restart = restart@{
                if (Restart.launcher() == null || !Handover.supported || RestartInPlace.runsThatStop().isNotEmpty()) return@restart false
                restartingToRecover = true
                LaunchJournal.recovering()
                SwingUtilities.invokeLater { restartNow(recovery = true) }
                true
            }
            // A full heap is no window's fault: no recovery is recorded, so nothing is held back at
            // the next start. Asked from whatever thread saw the heap run out; decided on this one.
            // The same restart answers a signal sent because the machine is short of memory, and
            // any other signal quits as closing the last window does — see [EndSignals].
            val restartKeepingWork: () -> Boolean = {
                val decide = FutureTask {
                    if (Restart.launcher() == null || !Handover.supported || RestartInPlace.runsThatStop().isNotEmpty()) {
                        false
                    } else {
                        restartNow(recovery = true)
                        true
                    }
                }
                if (SwingUtilities.isEventDispatchThread()) decide.run() else SwingUtilities.invokeLater(decide)
                runCatching { decide.get(HEAP_RESTART_WAIT_S, TimeUnit.SECONDS) }.getOrDefault(false)
            }
            HeapRecovery.restart = restartKeepingWork
            EndSignals.restart = restartKeepingWork
            EndSignals.quit = {
                SwingUtilities.invokeLater {
                    Settings.saveWorkspaces(workspaces.toList())
                    exitApplication()
                }
            }
        }

        // Per-project "has uncommitted changes" flags backing the dirty dot on each project tab,
        // shared by every window since a project's working tree is the same tree wherever its tab
        // sits. The project in front of each window is reported by its own App below, which already
        // holds a fresh status; every other open project is kept current by [ProjectGitPoller], which
        // watches working trees rather than re-walking them (see its docs for what that replaced).
        val projectDirty = remember { mutableStateMapOf<Path, Boolean>() }
        val repoWatcher = remember { RepoWatcher() }
        val projectPoller = remember { ProjectGitPoller(repoWatcher) }
        // The watcher outlives the poller: the active project's panel reads it too, so it is closed
        // second, after the poller has let go of its repositories.
        DisposableEffect(Unit) {
            onDispose {
                // Watch-service cleanup can wait for filesystem work too. The windows can close
                // while it finishes; the restart stops the worker independently.
                kotlin.concurrent.thread(isDaemon = true, name = "project-poller-close") {
                    projectPoller.close()
                    repoWatcher.close()
                }
            }
        }
        // The agent sessions are the one thing that outlives the window showing it (see
        // AgentSessionStore), so they are also the one thing nop has to put down on the way out: a
        // vendor CLI is a real process under a PTY, and quitting with one per tab still running would
        // leave them going with nothing able to reach them. The terminals likewise (see TerminalStore).
        DisposableEffect(Unit) {
            onDispose {
                AgentSessionStore.disposeAll()
                TerminalStore.disposeAll()
                SlackWindows.views.values.forEach { SlackWindows.save(it, it.placement()) }
                SlackBrowsers.disposeAll()
            }
        }
        // And the sessions of a project no window has a tab on any more. Parking a window is not
        // that: [Workspaces.allProjects] counts a parked window's tabs, so an agent carries on
        // working while the window it was started in is put away, and is still there when it comes
        // back. Closing the last tab on a project is — that is the user saying they are done with it.
        LaunchedEffect(Unit) {
            snapshotFlow { Workspaces.allProjects(workspaces) }
                .distinctUntilChanged()
                .collect { projects ->
                    AgentSessionStore.retain(projects)
                    ProjectSyncStore.retain(projects)
                    TerminalStore.retain(projects)
                    SlackWindows.retain(projects)
                    SlackBrowsers.retain(projects)
                }
        }
        // collectLatest restarts the loop when tabs open or close and when a window changes what it
        // is showing — the poller needs to know which projects to leave alone — dropping stale flags
        // first. A project whose window is closed still polls: its dot should be right the moment
        // that window comes back.
        LaunchedEffect(Unit) {
            snapshotFlow {
                Workspaces.allProjects(workspaces) to Workspaces.activeProjects(workspaces)
            }
                .distinctUntilChanged()
                .collectLatest { (paths, active) ->
                    projectDirty.keys.retainAll(paths.toSet())
                    projectPoller.retain(paths)
                    while (true) {
                        val swept = withContext(Dispatchers.IO) { projectPoller.sweep(active) }
                        // Only write flags that actually moved: a no-op write to snapshot state still
                        // counts as a write, and would recompose every bar on every tick.
                        for ((path, dirty) in swept) {
                            if (projectDirty[path] != dirty) projectDirty[path] = dirty
                        }
                        delay(PROJECT_GIT_POLL_MS)
                    }
                }
        }

        fun anchorBounds(project: Path): java.awt.Rectangle? {
            val norm = project.toAbsolutePath().normalize()
            val preferred = Workspaces.containing(workspaces, norm)?.takeIf { it.open }
                ?: workspaces.firstOrNull { it.open && it.id == focusedId }
                ?: workspaces.firstOrNull { it.open }
            val window = preferred?.let { windowRefs[it.id] } ?: return null
            return window.takeIf { it.isShowing && it.width > 0 && it.height > 0 }?.bounds
        }

        SlackFloatingWindows(
            dark = darkMode,
            anchorBounds = ::anchorBounds,
            onDock = { project -> revealProject(focusedId, project) },
        )
        val allWindows = workspaces.toList()
        val projectTreeStates = remember { mutableMapOf<Long, ProjectTreeState>() }
        SideEffect {
            projectTreeStates.keys.retainAll(allWindows.flatMap { it.tabs }.map { it.id }.toSet())
        }
        // The window nop's own questions — a restart, the backup share's password — are asked over: the
        // one in front, else any that is showing.
        val restartWindow = focusedId.takeIf { id -> allWindows.any { it.id == id && it.open } }
            ?: allWindows.firstOrNull { it.open }?.id
        for (workspace in allWindows) {
            if (!workspace.open) continue
            // Keyed on the window's identity so its state — geometry, key triggers, the App under it
            // — belongs to that window and isn't re-seated onto another when the list changes. And on
            // its generation, which [WindowRecovery] bumps to throw a failed window away and open it
            // again, fresh: Compose cannot recover a window whose drawing threw, only replace it.
            key(workspace.id, WindowRecovery.generation(workspace.id)) {
                val onFailure = remember { WindowRecovery.handlerFactory(workspace.id) }
                CompositionLocalProvider(
                    LocalWindowExceptionHandlerFactory provides onFailure,
                    LocalWindowId provides workspace.id,
                ) {
                    val broken = WindowRecovery.brokenReason(workspace.id)
                    if (broken != null) {
                        BrokenWindow(
                            name = workspace.name,
                            reason = broken,
                            onRetry = { WindowRecovery.retry(workspace.id) },
                            onClose = { closeWindow(workspace.id) },
                        )
                    } else {
                        WorkspaceWindow(
                            workspace = workspace,
                            windows = allWindows,
                            projectTreeStates = projectTreeStates,
                            onTreeLayoutChange = { tabId, layout ->
                                Workspaces.holdingTab(workspaces, tabId)?.let { owner ->
                                    mutate(owner.id) { ws ->
                                        ws.copy(tabs = ws.tabs.map { tab ->
                                            if (tab.id == tabId) tab.copy(treeLayout = layout) else tab
                                        })
                                    }
                                }
                            },
                            dirtyProjects = projectDirty.filterValues { it }.keys.toSet(),
                            repoWatcher = repoWatcher,
                            onProjectDirty = { path, dirty -> if (projectDirty[path] != dirty) projectDirty[path] = dirty },
                            recentProjects = recentProjects.toList(),
                            darkMode = darkMode,
                            onFocused = { focusedId = workspace.id },
                            onSelectTab = { tab -> mutate(workspace.id) { it.copy(active = tab) } },
                            onCloseTab = { tab -> closeTab(workspace.id, tab) },
                            onNewTab = { newTab(workspace.id) },
                            onRenameTab = { tab, name -> renameTab(workspace.id, tab, name) },
                            onOpenProject = { path -> openProject(workspace.id, path) },
                            onRevealProject = { path -> revealProject(workspace.id, path) },
                            onOpenOther = {
                                pickProjectDir(windowRefs[workspace.id], initial = workspace.activeTab?.path?.toFile())
                                    ?.let { openProject(workspace.id, it) }
                            },
                            onReorder = { tabs -> mutate(workspace.id) { it.copy(tabs = tabs) } },
                            onNewWindow = { name -> newWindow(name, workspace.id) },
                            onRenameWindow = { name -> renameWindow(workspace.id, name) },
                            onRenameOtherWindow = ::renameWindow,
                            onShowWindow = ::showWindow,
                            onDiscardWindow = ::discardWindow,
                            onMoveToWindow = ::moveTab,
                            onMoveToNewWindow = { tab, name -> moveTab(tab, newWindow(name, workspace.id)) },
                            onGeometry = { geometry -> mutate(workspace.id) { it.copy(geometry = geometry) } },
                            onToggleTheme = { darkMode = !darkMode },
                            onCloseWindow = { closeWindow(workspace.id) },
                            onRegister = { w -> windowRefs[workspace.id] = w },
                            onUnregister = { windowRefs.remove(workspace.id) },
                            restartAsker = restartAsker.takeIf { workspace.id == restartWindow },
                            restartInto = restartInto,
                            restartByUser = restartByUser && workspace.id == restartWindow,
                            asksForBackup = workspace.id == restartWindow,
                            onRestart = ::restartNow,
                            onRestartRequested = if (Restart.launcher() != null) ::requestRestart else null,
                            onNotRestarting = {
                                restartAsker = null
                                restartByUser = false
                                restartInto = null
                            },
                        )
                    }
                }
            }
        }
    }
    SlackBrowsers.awaitShutdown()
    // The windows are down. A restart replaces the process here; anything else is nop quitting.
    // Either way this launch ended rather than died — unless it is restarting to recover a window,
    // which the next launch has to know about to not do the same again.
    if (!restartingToRecover) LaunchJournal.stopped()
    // What a synced project's holder last changed goes to the remote before the process ends. A
    // restart is given less time: the next nop sends it anyway, and every terminal is waiting.
    ProjectSyncStore.disposeAll(if (RestartInPlace.pending != null) 5.seconds else 20.seconds)
    // Ended here rather than left to see its input close: a restart replaces this process without
    // closing what it holds, and the worker would wait on a pipe nothing writes to again.
    iondrive.nop.worker.ProjectWorker.stop()
    iondrive.nop.lang.GradleImports.stop()
    if (RestartInPlace.pending != null) RestartInPlace.carryOut()
    if (!iondrive.nop.agent.AgentInboxStore.awaitWrites()) Log.warn("timed out saving agent inboxes on exit")
    exitProcess(0)
}

@OptIn(FlowPreview::class, ExperimentalFoundationApi::class)
@Composable
private fun ApplicationScope.WorkspaceWindow(
    workspace: Workspace,
    windows: List<Workspace>,
    projectTreeStates: MutableMap<Long, ProjectTreeState>,
    onTreeLayoutChange: (Long, ProjectTreeLayout) -> Unit,
    dirtyProjects: Set<Path>,
    repoWatcher: RepoWatcher,
    onProjectDirty: (Path, Boolean) -> Unit,
    recentProjects: List<Path>,
    darkMode: Boolean,
    onFocused: () -> Unit,
    onSelectTab: (Long) -> Unit,
    onCloseTab: (Long) -> Unit,
    onNewTab: () -> Unit,
    onRenameTab: (Long, String) -> Unit,
    onOpenProject: (Path) -> Unit,
    onOpenOther: () -> Unit,
    onRevealProject: (Path) -> Unit = {},
    onReorder: (List<ProjectTab>) -> Unit,
    onNewWindow: (String) -> Unit,
    onRenameWindow: (String) -> Unit,
    onRenameOtherWindow: (Long, String) -> Unit,
    onShowWindow: (Long) -> Unit,
    onDiscardWindow: (Long) -> Unit,
    onMoveToWindow: (Long, Long) -> Unit,
    onMoveToNewWindow: (Long, String) -> Unit,
    onGeometry: (WindowGeometry) -> Unit,
    onToggleTheme: () -> Unit,
    onCloseWindow: () -> Unit,
    onRegister: (androidx.compose.ui.awt.ComposeWindow) -> Unit = {},
    onUnregister: () -> Unit = {},
    restartAsker: String? = null,
    /** Where the restart [restartAsker] asks for goes, when not to the build on disk — see [Restart.releaseLauncher]. */
    restartInto: Path? = null,
    restartByUser: Boolean = false,
    /** Whether the backup share's request for a password is put to the user over this window. */
    asksForBackup: Boolean = false,
    onRestart: () -> Unit = {},
    /** The bar's restart button, or null to show none (a nop with no launcher to start again). */
    onRestartRequested: (() -> Unit)? = null,
    onNotRestarting: () -> Unit = {},
) {
    val activeTab = workspace.activeTab
    val activeProject = activeTab?.path
    // Read once, at the composition that opens this window: from here on the window state is the
    // authority on where the window is, and it reports changes back through [onGeometry]. A window
    // with nothing of its own falls back to the geometry the single-window builds saved, then to a
    // default — either way [asked] is the size this window was actually given, which is what the
    // first reading is measured against.
    val saved = remember { workspace.geometry ?: Settings.loadWindowGeometry() }
    val asked = remember {
        WindowGeometry(
            width = saved?.width ?: DEFAULT_WINDOW_WIDTH,
            height = saved?.height ?: DEFAULT_WINDOW_HEIGHT,
            x = saved?.x,
            y = saved?.y,
        )
    }
    val windowState = rememberWindowState(
        size = DpSize(asked.width.dp, asked.height.dp),
        position = if (asked.x != null && asked.y != null) {
            WindowPosition(asked.x.dp, asked.y.dp)
        } else {
            WindowPosition.PlatformDefault
        },
    )

    LaunchedEffect(windowState) {
        // What the window over-reports its own size by, measured off its first settled reading and
        // taken off every reading after that — without it the window grows by the decoration on
        // every launch. See [WindowOverhead].
        var overhead: WindowOverhead? = null
        snapshotFlow {
            WindowGeometry(
                width = windowState.size.width.value.toInt().coerceAtLeast(200),
                height = windowState.size.height.value.toInt().coerceAtLeast(200),
                x = windowState.position.x.takeIf { it.isSpecified }?.value?.toInt(),
                y = windowState.position.y.takeIf { it.isSpecified }?.value?.toInt(),
            )
        }
            .debounce(500)
            .distinctUntilChanged()
            .collectLatest { reported ->
                val gap = overhead ?: WindowOverhead.measure(asked, reported).also { overhead = it }
                onGeometry(gap.applyTo(reported))
            }
    }

    // Window icon tinted from the active project's path — gives the taskbar/dock entry a colour
    // that tracks whichever project is in front. Recomputed on theme flip so it stays legible.
    val windowIcon = remember(activeProject, darkMode) {
        activeProject?.let { projectWindowIcon(projectTint(it, isDark = darkMode)) }
    }

    // Two-tap-Shift triggers a project-wide file search. Tracked at window level via
    // onPreviewKeyEvent so it fires regardless of which child (tree, editor, …) has focus.
    val shiftDetector = remember { DoubleShiftDetector() }
    var fileSearchTrigger by remember { mutableStateOf(0) }
    // Ctrl+Shift+F focuses the bottom "Find in files" tab — same window-level wiring as the
    // double-shift detector so it works from any focused child.
    var findInFilesTrigger by remember { mutableStateOf(0) }
    // Ctrl+F opens the in-file search bar above the currently-focused file viewer.
    var findInFileTrigger by remember { mutableStateOf(0) }
    // Ctrl+R opens the same bar with its replacement half showing.
    var replaceInFileTrigger by remember { mutableStateOf(0) }
    // F4 ("jump to source", IntelliJ-style) opens the real working file behind the active diff.
    var jumpToSourceTrigger by remember { mutableStateOf(0) }
    // F5 reloads what's in front: git status, plus the active tab's content from disk.
    var refreshTrigger by remember { mutableStateOf(0) }
    // Ctrl+S writes the active editor's buffer now, rather than waiting out the autosave debounce.
    var saveTrigger by remember { mutableStateOf(0) }
    // Ctrl+Shift+S triggers screen area snip to send to the active agent session.
    var snipTrigger by remember { mutableStateOf(0) }
    // Alt+F7 lists where the Java name under the caret is used; Shift+F6 renames it everywhere.
    // Both are IntelliJ's bindings, which is the muscle memory anyone arriving at this feature has.
    var findUsagesTrigger by remember { mutableStateOf(0) }
    var renameSymbolTrigger by remember { mutableStateOf(0) }
    // Ctrl+Alt+Left (or Ctrl+Alt+Backspace) navigates back to the previous file in navigation history;
    // Ctrl+Alt+Right navigates forward. Matches IntelliJ's Navigate -> Back / Forward bindings.
    var navigateBackTrigger by remember { mutableStateOf(0) }
    var navigateForwardTrigger by remember { mutableStateOf(0) }

    Window(
        state = windowState,
        onCloseRequest = onCloseWindow,
        // The window goes by the name the user gave it — a window is what a group of projects is
        // now, so "games" names one outright. An unnamed window falls back to the project it is
        // showing. scripts/screenshot.sh greps the title to find a running instance.
        title = workspace.title,
        icon = windowIcon,
        onPreviewKeyEvent = { event ->
            val isShift = event.key == Key.ShiftLeft || event.key == Key.ShiftRight
            val fired = when (event.type) {
                KeyEventType.KeyDown -> shiftDetector.onKeyDown(isShift)
                KeyEventType.KeyUp -> shiftDetector.onKeyUp(isShift)
                else -> false
            }
            if (fired) fileSearchTrigger += 1
            if (event.type == KeyEventType.KeyDown &&
                event.isCtrlPressed && event.isShiftPressed && event.key == Key.F
            ) {
                findInFilesTrigger += 1
                return@Window true
            }
            if (event.type == KeyEventType.KeyDown &&
                event.isCtrlPressed && !event.isShiftPressed && event.key == Key.F
            ) {
                findInFileTrigger += 1
                return@Window true
            }
            // Ctrl+R widens that bar into find-and-replace. Consumed like Ctrl+F so it can't also
            // reach the field underneath; a terminal tab keeps its own Ctrl+R (reverse history
            // search) because focus there sits in the Swing terminal widget, which this preview
            // handler never sees.
            if (event.type == KeyEventType.KeyDown &&
                event.isCtrlPressed && !event.isShiftPressed && !event.isAltPressed &&
                event.key == Key.R
            ) {
                replaceInFileTrigger += 1
                return@Window true
            }
            // Ctrl+S saves the active editor immediately. Autosave already writes on a debounce,
            // so this is mostly about the answer it gives back: a save the user asked for reports
            // when it can't write, where the silent one behind it never could. Consumed so the
            // keystroke can't also reach the text field underneath.
            if (event.type == KeyEventType.KeyDown &&
                event.isCtrlPressed && !event.isShiftPressed && !event.isAltPressed &&
                event.key == Key.S
            ) {
                saveTrigger += 1
                return@Window true
            }
            // Ctrl+Shift+S selects an area of the screen and feeds it directly to the running agent.
            if (event.type == KeyEventType.KeyDown &&
                event.isCtrlPressed && event.isShiftPressed && !event.isAltPressed &&
                event.key == Key.S
            ) {
                snipTrigger += 1
                return@Window true
            }
            // Alt+F7 — find usages of the name under the caret. Consumed so the editor beneath
            // never sees it; F7 alone is unbound, so only the Alt combination is claimed.
            if (event.type == KeyEventType.KeyDown && event.key == Key.F7 &&
                event.isAltPressed && !event.isCtrlPressed && !event.isShiftPressed
            ) {
                findUsagesTrigger += 1
                return@Window true
            }
            // Shift+F6 — rename it. Consumed for the same reason, and gated on Shift alone so a
            // bare F6 stays free.
            if (event.type == KeyEventType.KeyDown && event.key == Key.F6 &&
                event.isShiftPressed && !event.isCtrlPressed && !event.isAltPressed
            ) {
                renameSymbolTrigger += 1
                return@Window true
            }
            // Plain F4 jumps from the active diff to its working file. Exclude Alt so Alt+F4
            // (close window) keeps working.
            if (event.type == KeyEventType.KeyDown && event.key == Key.F4 &&
                !event.isAltPressed && !event.isCtrlPressed && !event.isShiftPressed
            ) {
                jumpToSourceTrigger += 1
                return@Window true
            }
            // Ctrl+Alt+Left (or Ctrl+Alt+Backspace) — go back to the previous file in navigation history.
            if (event.type == KeyEventType.KeyDown &&
                event.isCtrlPressed && event.isAltPressed && !event.isShiftPressed &&
                (event.key == Key.DirectionLeft || event.key == Key.Backspace)
            ) {
                navigateBackTrigger += 1
                return@Window true
            }
            // Ctrl+Alt+Right — go forward to the next file in navigation history.
            if (event.type == KeyEventType.KeyDown &&
                event.isCtrlPressed && event.isAltPressed && !event.isShiftPressed &&
                event.key == Key.DirectionRight
            ) {
                navigateForwardTrigger += 1
                return@Window true
            }
            // F5 re-reads the world: git status and whatever the active tab is showing. Left
            // unconsumed, unlike F4 — a full-screen program running in a terminal tab may bind it
            // too, and refreshing nop's own view of the repo alongside that does no harm.
            if (event.type == KeyEventType.KeyDown && event.key == Key.F5 &&
                !event.isAltPressed && !event.isCtrlPressed && !event.isShiftPressed
            ) {
                refreshTrigger += 1
            }
            // Never consume — the underlying field/tree still needs to see the key.
            false
        },
    ) {
        DisposableEffect(Unit) {
            onRegister(window)
            // Whichever window the user last touched is where a project handed to nop from the
            // command line lands, so the focus listener is how that question gets answered.
            val listener = object : java.awt.event.WindowAdapter() {
                override fun windowActivated(e: java.awt.event.WindowEvent?) = onFocused()
            }
            window.addWindowListener(listener)
            onDispose {
                window.removeWindowListener(listener)
                onUnregister()
            }
        }
        IntUiTheme(
            theme = ThemeFonts.theme(darkMode),
            styling = ComponentStyling.default().provide(LocalMenuStyle provides nopMenuStyle(darkMode)),
        ) {
            // nop's own text-field context menu, in place of Jewel's icon-carrying one — see
            // [NopTextContextMenu].
            CompositionLocalProvider(
                LocalTextContextMenu provides NopTextContextMenu,
                LocalWindow provides window,
            ) {
            // The project bar spans the top of the window, under the title; the workspace for the
            // active project fills everything under it.
            Column(modifier = Modifier.fillMaxSize()) {
                ProjectBar(
                    tabs = workspace.tabs,
                    activeTab = workspace.active,
                    dirtyProjects = dirtyProjects,
                    // Read here, in composition, so each session's state is observed and a question
                    // asked behind another project re-marks the bar the moment it is asked.
                    agentNews = workspace.tabs.mapNotNull { tab ->
                        projectAgentNews(AgentSessionStore.sessionsFor(tab.path))?.let { tab.path to it }
                    }.toMap(),
                    windows = windows,
                    windowId = workspace.id,
                    onSelect = onSelectTab,
                    onClose = onCloseTab,
                    onNewTab = onNewTab,
                    onRenameTab = onRenameTab,
                    onReorder = onReorder,
                    onOpenOther = onOpenOther,
                    onNewWindow = onNewWindow,
                    onRenameWindow = onRenameWindow,
                    onRenameOtherWindow = onRenameOtherWindow,
                    onShowWindow = onShowWindow,
                    onDiscardWindow = onDiscardWindow,
                    onMoveToWindow = onMoveToWindow,
                    onMoveToNewWindow = onMoveToNewWindow,
                    onToggleTheme = onToggleTheme,
                    onRestart = onRestartRequested,
                    isDark = darkMode,
                )
                val usageStripHeight = remember { mutableStateOf(0.dp) }
                val toolRegionWidth = remember { mutableStateOf(0.dp) }
                val agentConfig = remember { mutableStateOf<AgentConfig?>(null) }
                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    if (activeTab != null && activeProject != null) {
                        // Recreate each tab's workers and project resources when it becomes active.
                        // Its tree layout belongs to the tab and survives outside that composition.
                        key(activeTab.id) {
                            val treeState = projectTreeStates.getOrPut(activeTab.id) {
                                ProjectTreeState(activeTab.treeLayout)
                            }
                            val layout = treeState.snapshot()
                            SideEffect {
                                if (layout != null && layout != activeTab.treeLayout) {
                                    onTreeLayoutChange(activeTab.id, layout)
                                }
                            }
                            App(
                                projectPath = activeProject,
                                projectTreeState = treeState,
                                usageStripHeightState = usageStripHeight,
                                toolRegionWidthState = toolRegionWidth,
                                agentConfigState = agentConfig,
                                repoWatcher = repoWatcher,
                                onDirtyChange = { dirty -> onProjectDirty(activeProject, dirty) },
                                recentProjects = recentProjects,
                                openProjects = workspace.projects,
                                allOpenProjects = Workspaces.allProjects(windows),
                                onOpenProject = onOpenProject,
                                onOpenOtherProject = onOpenOther,
                                onRevealProject = onRevealProject,
                                fileSearchTrigger = fileSearchTrigger,
                                findInFilesTrigger = findInFilesTrigger,
                                findInFileTrigger = findInFileTrigger,
                                replaceInFileTrigger = replaceInFileTrigger,
                                jumpToSourceTrigger = jumpToSourceTrigger,
                                refreshTrigger = refreshTrigger,
                                saveTrigger = saveTrigger,
                                snipTrigger = snipTrigger,
                                findUsagesTrigger = findUsagesTrigger,
                                renameSymbolTrigger = renameSymbolTrigger,
                                navigateBackTrigger = navigateBackTrigger,
                                navigateForwardTrigger = navigateForwardTrigger,
                            )
                        }
                    } else {
                        WindowPickerPanel(
                            parked = Workspaces.parked(windows),
                            thisWindow = workspace,
                            onOpenWindow = onShowWindow,
                            onRenameWindow = onRenameOtherWindow,
                            onDiscardWindow = onDiscardWindow,
                            onNewWindow = { onNewWindow("") },
                            onOpenProject = onOpenOther,
                        )
                    }
                }
            }
            if (restartAsker != null || restartByUser) {
                val others = AgentSessionStore.all().filter { it.sessionId != restartAsker && !it.ended }
                RestartDialog(
                    asker = AgentSessionStore.all().firstOrNull { it.sessionId == restartAsker }?.title,
                    byUser = restartByUser,
                    carriesOver = Handover.supported,
                    stopping = RestartInPlace.runsThatStop(),
                    working = others.filter { it.activity == Activity.Working }.map { it.title },
                    asking = others.filter { it.activity == Activity.Asking }.map { it.title },
                    onRestart = onRestart,
                    onCancel = onNotRestarting,
                    update = SelfUpdate.status as? SelfUpdate.Status.Ready,
                    into = restartInto?.let { "the release installed at ${it.parent?.parent}" } ?: "the build now on disk",
                )
            }
            if (asksForBackup) Backup.passwordPrompt?.let { SharePasswordDialog(it) }
            }
        }
    }
}

/**
 * `nop --restart`: ask the running nop to restart, and say what came of asking. Starts nothing, and
 * writes nothing to nop's log, whatever the answer. Returns the exit status.
 */
private fun requestRestart(intoRelease: Boolean = false): Int =
    when (val reply = SingleInstance.requestRestart(Settings.configRoot, System.getenv(SingleInstance.INSIDE_AGENT_ENV), intoRelease)) {
        SingleInstance.RestartReply.Asked -> {
            val into = if (intoRelease) "the release installed under ~/.local/opt/nop" else "the build now on disk"
            println(
                "nop: asked the running nop to restart. It asks the user first and restarts only if " +
                    "they agree, starting $into; until then nothing changes.",
            )
            0
        }
        SingleInstance.RestartReply.NotRunning -> {
            System.err.println(
                "nop: no nop is running with this config (${Settings.configRoot.resolve("nop")}), so there " +
                    "is nothing to restart. Starting one is the user's to do.",
            )
            1
        }
        is SingleInstance.RestartReply.Refused -> {
            System.err.println("nop: the running nop will not restart: ${reply.why}.")
            1
        }
    }

/** The window list nop starts with, and which of those windows the user is taken to. */
private data class Startup(val workspaces: List<Workspace>, val focused: Long)

/**
 * Works out what to put on screen. Normally that is the saved window list, with the windows that
 * were showing when nop last exited showing again.
 *
 * A project [arg] from the command line is added to the picture rather than replacing it: the window
 * that already holds that project is opened and focused, and if no window does, it joins the first
 * window that was going to open anyway. A launch that finds nothing saved at all — a first run —
 * asks for a directory and makes one unnamed window for it.
 */
private fun resolveStartup(arg: Path?): Startup {
    val saved = Workspaces.opened(Settings.loadWorkspaces(), Settings.loadActiveProject())
    if (arg != null) {
        val holder = Workspaces.containing(saved, arg)
        if (holder != null) {
            // Whichever of that window's tabs is on the project — a project may have more than one,
            // and the first is as good an answer as any to "show me this".
            val tab = holder.tabs.first { it.path == arg }
            val opened = Workspaces.update(saved, holder.id) { it.copy(open = true, active = tab.id) }
            return Startup(opened, holder.id)
        }
        val into = saved.firstOrNull { it.open } ?: saved.firstOrNull()
        if (into != null) {
            val tab = ProjectTab(Workspaces.nextTabId(saved), arg)
            val opened = Workspaces.update(saved, into.id) {
                it.copy(open = true, tabs = it.tabs + tab, active = tab.id)
            }
            return Startup(opened, into.id)
        }
        return Startup(listOf(singleTabWindow(arg)), 0)
    }
    if (saved.isNotEmpty()) {
        return Startup(saved, saved.first { it.open }.id)
    }
    val picked = pickProjectDir(owner = null, initial = null) ?: return Startup(emptyList(), 0)
    return Startup(listOf(singleTabWindow(picked)), 0)
}

/** The one window a launch with nothing saved starts with: [project], and nothing else. */
private fun singleTabWindow(project: Path): Workspace {
    val tabs = ProjectTabs.of(listOf(project))
    return Workspace(id = 0, name = "", tabs = tabs, active = tabs.first().id)
}

/**
 * Shows a directory chooser over [owner], so it opens on the screen nop is on; with no window up yet
 * it is centred on the default screen. Returns null if the user cancelled.
 */
private fun pickProjectDir(owner: java.awt.Window?, initial: File?): Path? {
    val chooser = JFileChooser().apply {
        dialogTitle = "nop — choose a project directory"
        fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
        currentDirectory = initial ?: File(System.getProperty("user.home"))
    }
    val res = chooser.showOpenDialog(owner)
    if (res != JFileChooser.APPROVE_OPTION) return null
    val selected = chooser.selectedFile ?: return null
    return selected.toPath().toAbsolutePath().normalize()
}
