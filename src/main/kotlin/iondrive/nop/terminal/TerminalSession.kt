package iondrive.nop.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.model.TerminalLine
import com.jediterm.terminal.ui.JediTermWidget
import com.pty4j.PtyProcess
import com.pty4j.PtyProcessBuilder
import iondrive.nop.agent.AgentCommand
import iondrive.nop.agent.transcript.CodexTailer
import com.pty4j.unix.Pty
import com.pty4j.unix.UnixPtyProcess
import iondrive.nop.LinuxMemoryScope
import iondrive.nop.Log
import iondrive.nop.launchers.Launcher
import java.awt.Color
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.concurrent.thread

/**
 * A single PTY-backed terminal session: owns a pty4j [PtyProcess] and the JediTerm Swing widget
 * that renders it. Because the child runs under a real pseudo-terminal it sees a TTY (`isatty`
 * true), which is what makes password prompts, full-screen TUIs (vim/htop), colour and
 * `SIGWINCH`-on-resize work — none of which a pipe-based runner can do.
 *
 * Build one with [forLauncher], [shell] or [agent]. The widget + process are created lazily on the AWT
 * event dispatch thread via [getOrCreateWidget] (called by the terminal host's `SwingPanel`); the
 * host also drives [applyColors] when the theme changes. A launcher session can be re-run in place
 * with [restart]; [dispose] tears everything down when the tab closes.
 */
class TerminalSession private constructor(
    val title: String,
    private val command: List<String>,
    private val workingDir: File,
    /** Launcher sessions show a header with status + Stop/Re-run; a plain shell shows none. */
    val isLauncher: Boolean,
    /**
     * Extra environment for the child, merged over the inherited one. Empty for a shell or a
     * launcher run, which want exactly the environment nop was started with; an agent session uses
     * it to point the vendor CLI at one account's credential directory, which is the whole of how
     * several accounts stay apart.
     */
    private val env: Map<String, String> = emptyMap(),
    /**
     * Sees the child's output on its way to the screen, unchanged. Only an agent session sets one —
     * it is how nop notices a quota wall the vendor announced in its own UI, which nothing else
     * tells it about. See [PtyTtyConnector].
     */
    private val outputTap: ((String) -> Unit)? = null,
    /**
     * The launcher this run came from, for a session built by [forLauncher] and null for anything
     * else. Kept so the Run tabs can be written down and put back at the next start — a tab that
     * came back with no way to say what it would run would be a label and nothing else.
     */
    val launcher: Launcher? = null,
    deferred: Boolean = false,
    /**
     * The program the previous nop was running in this terminal, handed over across the restart —
     * see [handOff]. Null for a terminal that starts its own.
     */
    private val adopted: Adopted? = null,
    /**
     * How every prompt nop types into an agent's CLI begins, for an agent's terminal, which paints
     * the user's own prompts apart from those ([UserMessages]). Null for any other terminal.
     */
    private val nopPrompts: List<String>? = null,
    private val clearsStartUpdates: Boolean = false,
    private val screenClearsStartUpdates: Boolean = false,
    private val preserveScrollback: Boolean = false,
    private val prepareCommand: (() -> AgentCommand)? = null,
    /** Where images pasted, dropped or snipped into this terminal are kept. Null for the usual [dropsDir]. */
    private val imageDir: Path? = null,
) {
    /** Whether the child process is currently alive. Compose-observable so the header updates. */
    var running: Boolean by mutableStateOf(adopted?.pty?.isAlive == true)
        internal set

    /**
     * True for a run tab restored from the last time nop was open: the tab is back, the command has
     * not been run again, and [start] is what runs it.
     *
     * Restored rather than re-run deliberately. A launcher is an arbitrary shell command — a
     * deploy, a database migration, a release — and starting nop is not consent to run it. The tab
     * is the useful half of remembering it; pressing Run is the user's half.
     */
    var deferred: Boolean by mutableStateOf(deferred)
        internal set

    /**
     * What the last child exited with, or null while one is still running (or before any has run).
     * Compose-observable, because the agent panel's post-exit choices are drawn from it — "the TUI
     * quit" and "the TUI died" are different situations and only the code tells them apart.
     */
    var exitCode: Int? by mutableStateOf(null)
        private set

    /**
     * Called once on the watcher thread each time a child exits, with its exit code. Set by an
     * agent session so it can drain its tailer and close its log at the moment the run ends,
     * rather than noticing later from a poll.
     */
    @Volatile
    var onExit: ((Int) -> Unit)? = null

    /**
     * Called when Enter is sent to the session. Used by agent sessions to detect submitted prompts
     * and answers; navigating, pasting and adding a newline to a draft do not submit anything.
     */
    @Volatile
    var onUserInput: (() -> Unit)? = null

    /**
     * Whether the program's prompt may be holding text the user has not sent: something was typed,
     * pasted, dropped or recalled since the last Enter. A message from another agent is submitted
     * with Enter, which would send such a draft along with it as though it were one instruction, so
     * the inbox warns while this holds.
     *
     * It errs towards yes. A prompt cleared with Esc still reads as holding a draft until
     * the next Enter, because nop cannot see the prompt, and a warning nobody needed costs less than
     * a half-written instruction going out under another agent's message. Compose state, so the
     * warning comes and goes as the user types.
     */
    var draftPending: Boolean by mutableStateOf(false)
        internal set

    /** When input last left [draftPending] set, for [mayHoldDraft] to give the screen time to draw it. */
    private var draftAt = 0L

    /** A physical Enter in the model picker, distinct from nop submitting a message. */
    @Volatile
    internal var modelSelectionAt: Long = 0L
        private set

    /**
     * Whether text typed in and submitted now could take a draft with it: [draftPending], unless the
     * program's own screen shows its prompt empty ([promptLooksEmpty]).
     *
     * The keystrokes alone err towards yes and then stay there: an Esc, an arrow key or a line typed
     * and rubbed out leaves them saying draft until the next Enter, which held other agents' messages
     * for hours behind a prompt with nothing in it. The screen settles that, but only once it has had
     * [DRAFT_SETTLE_MS] to draw the last key, so a letter still on its way to the program is not
     * read as an empty prompt. A screen it cannot read the prompt off leaves the answer at yes.
     */
    fun mayHoldDraft(now: Long = System.currentTimeMillis()): Boolean =
        draftPending && (now - draftAt < DRAFT_SETTLE_MS || !promptShowsEmpty())

    /**
     * The user's word that the prompt holds nothing of theirs. [mayHoldDraft] errs towards yes and a
     * screen it cannot read leaves it there, so without this the only way past it was typing into the
     * prompt, and messages waited behind an empty prompt for as long as nobody did.
     */
    fun forgetDraft() {
        draftPending = false
        draftStayed = false
    }

    /** When the user last pressed a key here (or pasted, or dropped something in); nop's own typing does not count. */
    @Volatile
    var lastTypedAt: Long = 0L
        internal set

    /**
     * Whether [submitAroundDraft] pressed Claude Code's stash key and the draft did not go. Nothing is
     * tried again until the user next types, or says the prompt is empty ([forgetDraft]).
     */
    @Volatile
    internal var draftStayed: Boolean = false

    /** Whether [submitAroundDraft] can get past the user's draft: the screen shows it, in the prompt itself. */
    internal fun canSetDraftAside(): Boolean = !draftStayed && draftVisible(screenLines())

    private fun promptShowsEmpty(): Boolean {
        return promptLooksEmpty(screenLines())
    }

    private fun screenLines(): List<ScreenLine> {
        val buffer = widget?.terminalTextBuffer ?: return emptyList()
        buffer.lock()
        val lines = try {
            (0 until buffer.height).map { screenLine(buffer.getLine(it)) }
        } finally {
            buffer.unlock()
        }
        return lines
    }

    /** The rows on the screen now, as drawn; empty before the terminal has a widget. */
    internal fun screenText(): List<String> = screenLines().map { it.text }

    internal fun modelPickerOpen(): Boolean = modelPickerVisible(screenText())

    internal fun codexStartupQuestion(): String? = codexStartupQuestion(screenLines().map { it.text })

    /** When a prompt was last submitted (by the user or via [submit]) in this terminal. */
    var lastSubmitAt: Long = 0L
        internal set

    /**
     * Whether [submit] has typed its text in and not yet pressed the Enter that sends it. That text is
     * nop's own, on its way in, so it is not a draft of the user's ([draftPending]); but nothing else
     * may be typed in until its Enter has gone, or the two would go out as one.
     */
    var submitting: Boolean = false
        internal set

    private var pasting = false
    private val keysAfterPaste = mutableListOf<ByteArray>()

    private fun acceptInput(bytes: ByteArray): Boolean = synchronized(keysAfterPaste) {
        if (!pasting || isTerminalReport(bytes)) true
        else { keysAfterPaste.add(bytes.copyOf()); false }
    }

    private fun finishPaste() {
        val keys = synchronized(keysAfterPaste) {
            pasting = false
            keysAfterPaste.toList().also { keysAfterPaste.clear() }
        }
        for (bytes in keys) {
            noteInput(bytes)
            runCatching { process?.outputStream?.let { it.write(bytes); it.flush() } }
        }
    }

    /**
     * Whether the program in the terminal has asked for bracketed paste (`ESC [ ? 2004 h`) and not
     * turned it off since. Read off the output, because JediTerm keeps its own copy private.
     */
    @Volatile
    private var bracketedPaste = false

    private var widget: JediTermWidget? = null
    var onBranchHere: ((iondrive.nop.agent.ConversationClick) -> Unit)? = null
        set(value) {
            field = value
            (widget as? NopTerminalWidget)?.onBranchHere = value
        }
    private val commandCopies = nopPrompts?.let { TerminalCommands() }
    private var commandHistory: CommandHistory? = null
    internal var codexReplyHighlights: CodexReplyHighlights? = null

    internal fun recordCodexMessage(message: CodexTailer.DisplayMessage) {
        if (codexReplyHighlights?.record(message.text, message.final) == true) widget?.terminalPanel?.repaint()
    }

    internal fun restoreCodexMessages(messages: List<CodexTailer.DisplayMessage>) {
        val highlights = codexReplyHighlights ?: return
        highlights.clear()
        for (message in messages) highlights.record(message.text, message.final)
        widget?.terminalPanel?.repaint()
    }

    /** Register disk history without reading it during restart's tab registration. */
    internal fun restoreCommandHistory(read: ((String) -> Unit) -> Unit) {
        val copies = commandCopies ?: return
        commandHistory = CommandHistory {
            var changed = false
            read { text ->
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                if (copies.addMessage(text)) changed = true
            }
            if (changed) SwingUtilities.invokeLater { widget?.repaint() }
        }
    }

    var isDisposed: Boolean = false
        private set

    /** Original assistant text, received from the transcript rather than reconstructed from PTY output. */
    internal fun recordAssistantText(text: String) {
        recordAssistantTexts(listOf(text))
    }

    internal fun recordAssistantTexts(texts: Iterable<String>) {
        val copies = commandCopies ?: return
        var changed = false
        texts.forEach { if (copies.addMessage(it)) changed = true }
        if (changed) SwingUtilities.invokeLater { widget?.repaint() }
    }
    private var settings: NopTerminalSettings? = null
    @Volatile
    private var process: PtyProcess? = adopted?.pty
    private var connector: PtyTtyConnector? = null

    /**
     * What the program has drawn lately, kept so a restart can hand it to the next nop (see
     * [handOff]). Only for the terminals a restart hands over — agents and shells; a launcher run is
     * put back waiting to be run again, as it always was.
     */
    private val recorder: PtyRecorder? = if (isLauncher) null else PtyRecorder().also { r -> adopted?.let { r.seed(it.replay) } }

    /** Whether [adopted] has been attached yet. It is attached once; a later run spawns as usual. */
    private var adoptionUsed = false

    /**
     * Set once [handOff] has given the program to the next nop: nothing here may signal it, close
     * its PTY or read from it again.
     */
    @Volatile
    var handedOver: Boolean = false
        private set

    /** True once the widget has been created. */
    val isStarted: Boolean get() = widget != null || testStarted
    internal var testStarted: Boolean = false

    /** True for a terminal whose program the last nop handed over, rather than one this nop started. */
    val isAdopted: Boolean get() = adopted != null

    /** Current terminal theme colors, or null if not yet created. */
    val themeColors: Triple<Color, Color, Color>?
        get() = settings?.let { Triple(it.bg, it.fg, it.link) }

    @Volatile
    private var restarting = false

    /**
     * Builds the widget + starts the PTY on first call, returning the same widget thereafter (so
     * the host can re-attach it to its card without respawning). Must run on the AWT EDT.
     */
    fun getOrCreateWidget(
        bg: Color = DEFAULT_BG,
        fg: Color = DEFAULT_FG,
        link: Color = DEFAULT_LINK,
    ): JediTermWidget {
        check(!isDisposed) { "terminal has been disposed" }
        widget?.let { return it }
        val s = NopTerminalSettings(bg, fg, link)
        // An adopted program drew its screen at the size the last nop gave it, and the replay is
        // that drawing: a terminal of any other size would wrap it into nonsense before the panel
        // has even been laid out.
        val w = NopTerminalWidget(adopted?.columns ?: INITIAL_COLUMNS, adopted?.rows ?: INITIAL_ROWS, s)
        (w.terminalPanel as? NopTerminalPanel)?.imageDir = imageDir
        w.onBranchHere = onBranchHere
        (w.terminalPanel as NopTerminalPanel).apply {
            preserveScrollback = this@TerminalSession.preserveScrollback
            codexReplyHighlights = this@TerminalSession.codexReplyHighlights
            synchronizedOutput.apply {
                this.clearsStartUpdates = this@TerminalSession.clearsStartUpdates
                this.screenClearsStartUpdates = this@TerminalSession.screenClearsStartUpdates
            }
        }
        commandCopies?.let(w::showCommandCopies)
        // Underlines the http(s) URLs the run prints and makes them open in the browser on click.
        // Must be installed before the process starts writing, or early output misses out: JediTerm
        // only runs the filters over a line as it is written. Through CellStylePreservingLinks so a
        // link keeps the background drawn behind it — an agent's own selection highlight included.
        w.addAsyncHyperlinkFilter(
            CellStylePreservingLinks(w.terminalTextBuffer, UrlHyperlinkFilter(), s.hyperlinkColor, s.hyperlinkHighlightingMode),
        )
        // Dropped files are typed in as paths — see TerminalFileDrop. On the terminal panel rather
        // than on the widget: the panel is what fills the widget, so it is what the pointer is over.
        if (!GraphicsEnvironment.isHeadless()) {
            w.terminalPanel.dropTarget = DropTarget(
                w.terminalPanel,
                DnDConstants.ACTION_COPY,
                TerminalFileDrop(imageDir) { paths ->
                    // A trailing space so a second drop doesn't run into the first, and focus so the
                    // next keystroke — usually Enter — goes to the terminal rather than to whatever the
                    // drag started from.
                    sendText(paths.joinToString(" ") { quoteForPrompt(it) } + " ")
                    w.requestFocusInWindow()
                },
            )
        }
        // Shift+Enter writes a line feed rather than submitting the line — see [ShiftEnterNewline].
        // Added before the widget is started, which is what puts it in front of JediTerm's own key
        // handler in the panel's listener list: the panel adds that one when the session connects,
        // and only a listener that runs first can take the event off it.
        w.terminalPanel.addCustomKeyListener(ShiftEnterNewline { sendText(it) })
        w.terminalPanel.addCustomKeyListener(AltArrowKeys { sendText(it) })
        w.terminalPanel.addCustomKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                if (e.keyCode == java.awt.event.KeyEvent.VK_S &&
                    e.isControlDown && e.isShiftDown && !e.isAltDown
                ) {
                    e.consume()
                    snipArea()
                }
            }
        })
        nopPrompts?.let { w.userMessages = UserMessages(it) }
        settings = s
        widget = w
        val prepare = prepareCommand
        if (prepare == null) {
            runCatching { attach(w, startProcess()) }.onFailure {
                Log.warn("failed to start terminal process: ${it.message}")
                running = false
            }
        } else {
            thread(isDaemon = true, name = "terminal-prepare") {
                val prepared = runCatching(prepare)
                SwingUtilities.invokeLater {
                    if (widget !== w || isDisposed) return@invokeLater
                    runCatching {
                        val launch = prepared.getOrThrow()
                        attach(w, startProcess(launch.argv, launch.env))
                    }.onFailure {
                        val message = it.message ?: "Could not start the terminal process."
                        Log.warn("failed to start terminal process: $message")
                        w.terminal.writeCharacters(message.filterNot(Char::isISOControl))
                        w.terminalPanel.repaint()
                        exitCode = 1
                        onExit?.invoke(1)
                    }
                }
            }
        }
        commandHistory?.start()
        return w
    }

    /**
     * Runs a restored tab's command for the first time. No-op for a session that has already
     * started one.
     *
     * Nothing happens here beyond clearing the flag: the host draws a placeholder in place of the
     * terminal while [deferred] holds, so dropping it is what makes the host ask for a widget, and
     * asking for a widget is what spawns the process.
     */
    /** The program's pid, once it has been started. */
    fun pid(): Long? = process?.pid()

    fun start() {
        deferred = false
    }

    /** Repaints the terminal in new theme colours; no-op if nothing changed or not yet created. */
    fun applyColors(bg: Color, fg: Color, link: Color) {
        val s = settings ?: return
        if (s.bg == bg && s.fg == fg && s.link == link) return
        s.bg = bg
        s.fg = fg
        s.link = link
        widget?.let { w ->
            w.background = bg
            (w.terminalPanel as? NopTerminalPanel)?.discardCompletedFrame()
            w.terminalPanel.background = bg
            w.terminalPanel.repaint()
        }
    }

    /**
     * Kills the current process tree and starts a fresh one on the same widget (the Re-run button).
     *
     * The kill + relaunch happen on a background thread because we must *wait* for the old tree to
     * fully exit before launching the new run — otherwise a server's listening socket may still be
     * held and the fresh run dies with "address already in use". A naive kill-then-immediately-start
     * races on exactly that.
     */
    fun restart() {
        val w = widget ?: return
        if (restarting) return
        restarting = true
        val old = process
        process = null
        running = true // show Stop (not Re-run) during the brief teardown, and block a double Re-run
        connector?.releasing = true
        w.stop()
        thread(isDaemon = true, name = "terminal-restart") {
            old?.let { p ->
                val descendants = killTree(p)
                runCatching { p.waitFor() }
                descendants.forEach { runCatching { it.onExit().get(5, TimeUnit.SECONDS) } }
            }
            SwingUtilities.invokeLater {
                restarting = false
                if (widget === w) {
                    runCatching { attach(w, startProcess()) }.onFailure { running = false }
                }
            }
        }
    }

    /**
     * Interrupts the current run exactly as pressing Ctrl-C in the terminal would: writes the TTY
     * interrupt character (ETX, 0x03) to the PTY, so the kernel's line discipline raises SIGINT on
     * the foreground process group. Unlike the hard [killTree] used by [dispose]/[restart], this
     * lets the program shut down gracefully — flush output, remove pid files, stop child servers —
     * and, like a real Ctrl-C, leaves a process that deliberately ignores SIGINT still running.
     *
     * We deliberately don't flip `running` or drop the `process` reference here: the child exits
     * asynchronously (if at all), so the watcher thread from [startProcess] flips `running` false
     * when it actually dies, and keeping the reference lets a following Re-run still wait on it.
     */
    fun stop() {
        val proc = process ?: return
        runCatching {
            val out = proc.outputStream
            out.write(CTRL_C)
            out.flush()
        }
        draftPending = false
    }

    /**
     * Types [text] into the terminal, exactly as the keyboard would: the bytes go to the PTY, so
     * the child reads them from its stdin and the line discipline echoes them back onto the screen.
     * Nothing happens if no process is running — there is nothing to type at.
     */
    fun sendText(text: String) {
        settings?.nudgeActive()
        if (!acceptInput(text.toByteArray(Charsets.UTF_8))) return
        noteInput(text.toByteArray(Charsets.UTF_8))
        write(text)
    }

    /** Writes [text] to the program; false when there is no program to write to or the write failed. */
    private fun write(text: String): Boolean {
        val proc = process ?: return false
        val written = runCatching {
            val out = proc.outputStream
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
        }.isSuccess
        SwingUtilities.invokeLater {
            (widget as? NopTerminalWidget)?.scrollToBottom()
        }
        return written
    }

    /**
     * Types [text] into the program's prompt and presses Enter, as one message however many lines
     * it has. Must run on the AWT EDT, where the keyboard's own writes happen, so the two cannot
     * interleave.
     *
     * A newline typed into a TUI's prompt is Enter, so a multi-line message goes in as a bracketed
     * paste when the program has asked for those, and is joined onto one line when it has not. Enter
     * follows after [SUBMIT_DELAY_MS] rather than in the same write: a TUI that decides what is a
     * paste by how much arrives at once would otherwise take it for a newline inside the paste.
     *
     * Until that Enter the text is [submitting], not a draft: it is nop's, and it is already on its way.
     * [onEntered] is told, on the EDT, once the Enter has been written, and whether it reached a
     * running program.
     */
    fun submit(text: String, onEntered: ((Boolean) -> Unit)? = null) = submitText(text, false, onEntered)

    private fun submitText(text: String, requireComposer: Boolean, onEntered: ((Boolean) -> Unit)?) {
        settings?.nudgeActive()
        // Nothing in the text may reach the program as anything but text: an ESC would let it end
        // the paste early (`ESC [ 2 0 1 ~`) and carry on as keystrokes, and a bare CR or any other
        // control byte is a key of its own. Its sender cleans it too (AgentMessages); this is the
        // last line.
        val safe = text.replace("\r\n", "\n").replace('\r', '\n').filter { it == '\n' || it == '\t' || !it.isISOControl() }
        val body = if (bracketedPaste) {
            "$PASTE_START$safe$PASTE_END"
        } else {
            // Unbracketed, a newline is Enter and a tab is Tab (completion, in most of these TUIs).
            safe.trim().replace(LINE_BREAKS, " ").replace('\t', ' ')
        }
        submitting = true
        synchronized(keysAfterPaste) { pasting = true }
        write(body)
        javax.swing.Timer(SUBMIT_DELAY_MS) {
            val entered = (!requireComposer || composerVisible(screenLines().map { it.text })) && write("\r")
            if (entered) noteInput(byteArrayOf('\r'.code.toByte()), automated = true)
            // Enter sends the whole prompt, so whatever was in it has gone too.
            draftPending = false
            submitting = false
            finishPaste()
            onEntered?.invoke(entered)
        }.apply {
            isRepeats = false
            start()
        }
    }

    /**
     * [submit] for Claude Code, whatever the user has left unsent in its prompt. Its stash key
     * (Ctrl+S) sets the draft aside, [text] goes in alone, and Claude Code puts the draft back itself
     * once that is sent, mid-turn or not. Nothing is typed until the screen shows the prompt empty: if
     * it never does, [onEntered] is told false with [draftStayed] set, and the draft is as it was.
     *
     * Keys pressed meanwhile are kept back as they are for a paste, and follow the message in.
     */
    internal fun submitAroundDraft(text: String, onEntered: (Boolean) -> Unit) {
        if (!mayHoldDraft()) { submit(text, onEntered); return }
        submitting = true
        synchronized(keysAfterPaste) { pasting = true }
        write(STASH_DRAFT)
        submitOnceStashed(text, onEntered, 1)
    }

    private fun submitOnceStashed(text: String, onEntered: (Boolean) -> Unit, attempt: Int) {
        javax.swing.Timer(STASH_POLL_MS) {
            when {
                running && promptShowsEmpty() -> submitText(text, false) { entered ->
                    draftPending = true
                    draftAt = System.currentTimeMillis()
                    onEntered(entered)
                }
                running && attempt < STASH_POLLS -> submitOnceStashed(text, onEntered, attempt + 1)
                else -> {
                    draftStayed = running
                    submitting = false
                    finishPaste()
                    onEntered(false)
                }
            }
        }.apply { isRepeats = false; start() }
    }

    /**
     * Presses Esc once to close what [open] finds on the screen, and tells [onDone] whether it went.
     * Nothing is pressed when it is not there: Esc at a prompt would interrupt the program's work.
     */
    internal fun closeWithEsc(open: (List<String>) -> Boolean, onDone: (Boolean) -> Unit) {
        if (!open(screenText())) { onDone(true); return }
        if (!running || !write(ESC_KEY)) { onDone(false); return }
        awaitClosed(open, onDone, 1)
    }

    private fun awaitClosed(open: (List<String>) -> Boolean, onDone: (Boolean) -> Unit, attempt: Int) {
        javax.swing.Timer(CLOSE_POLL_MS) {
            when {
                !open(screenText()) -> onDone(running)
                running && attempt < CLOSE_POLLS -> awaitClosed(open, onDone, attempt + 1)
                else -> onDone(false)
            }
        }.apply { isRepeats = false; start() }
    }

    /** Boots a fresh Codex thread through its composer; established threads use the control socket. */
    internal fun submitToComposer(text: String, onEntered: (Boolean) -> Unit, attempt: Int = 0) {
        if (attempt == 0) submitting = true
        if (mayHoldDraft() || !running || attempt >= 20) { submitting = false; onEntered(false); return }
        if (promptShowsEmpty()) {
            submitText(text, true, onEntered)
        } else {
            // Esc backs out of a CLI picker without accepting its selected option.
            if (attempt == 0) write("\u001b")
            javax.swing.Timer(100) { submitToComposer(text, onEntered, attempt + 1) }
                .apply { isRepeats = false; start() }
        }
    }

    /** Requests focus for this session's terminal widget. */
    fun requestFocus() {
        widget?.requestFocusInWindow()
    }

    /**
     * Starts the interactive screen region selector tool and types the selected image's path into
     * this terminal's prompt ready to send.
     */
    fun snipArea() {
        settings?.nudgeActive()
        ScreenSnip.start(imageDir = imageDir) { path ->
            sendText(quoteForPrompt(path.toAbsolutePath().toString()) + " ")
            requestFocus()
        }
    }

    /**
     * Kills the child and everything under it, but leaves the widget — and so the last frame the
     * program drew — on screen.
     *
     * This is what ending an agent run on a quota wall needs. [dispose] would take the terminal
     * away with the process, and the last thing the CLI drew is usually the only thing that says
     * whether handing the work to another provider is the right call. The `process` reference is
     * kept deliberately, so the watcher thread still records the exit code and fires [onExit].
     */
    fun kill() {
        process?.let { killTree(it) }
    }

    /** A provider switch cannot start a replacement while the old CLI or its backend still runs. */
    fun killAndWait() {
        val old = process ?: return
        connector?.releasing = true
        val descendants = if (old.isAlive) killTree(old) else emptyList()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        check(old.waitFor(5, TimeUnit.SECONDS)) { "The previous terminal process did not exit" }
        for (child in descendants) {
            // An orphan can already be a zombie awaiting init's reap; it cannot execute work.
            fun canRun(): Boolean = child.isAlive && runCatching {
                Files.readString(Path.of("/proc/${child.pid()}/stat"))
                    .substringAfterLast(") ").first() != 'Z'
            }.getOrDefault(true)
            if (!canRun()) continue
            val left = deadline - System.nanoTime()
            if (left > 0) runCatching { child.onExit().get(left, TimeUnit.NANOSECONDS) }
            check(!canRun()) { "A previous terminal child is still running: ${child.pid()}" }
        }
        // Keep the actual exit code, and prevent dispose from signalling the old process group again.
        exitCode = old.exitValue()
        process = null
        running = false
    }

    /** Kills the process tree, detaches the widget from its host card, and disposes it. Idempotent. */
    fun dispose() {
        isDisposed = true
        commandHistory?.close()
        connector?.releasing = true
        killProcess()
        widget?.let { w ->
            (w.parent as? Container)?.remove(w)
            w.close()
        }
        widget = null
        // No session is left to close a connector whose reader died, and the PTY is still open.
        connector?.takeIf { it.readerLost }?.let { c -> runCatching { c.close() } }
    }

    /**
     * Whether the terminal is currently painted on a dark background, by the perceived brightness
     * of the colour nop's theme last pushed in. Defaults to light for a process that somehow starts
     * before the widget: black-on-white is what JediTerm itself falls back to.
     */
    private fun isDarkBackground(): Boolean {
        val bg = settings?.bg ?: return false
        return (0.299 * bg.red + 0.587 * bg.green + 0.114 * bg.blue) < 128
    }

    private fun startProcess(argv: List<String> = command, extraEnv: Map<String, String> = emptyMap()): PtyProcess {
        if (adopted != null && !adoptionUsed) {
            adoptionUsed = true
            return watch(adopted.pty)
        }
        val childEnv = InheritedEnvironment.of(System.getenv())
        // Advertise a colour terminal so tools enable ANSI output and full-screen rendering.
        childEnv["TERM"] = "xterm-256color"
        // And a *24-bit* one, which TERM alone cannot say: there is no termcap entry for truecolor,
        // so every CLI that can emit it (claude, codex, bat, delta, and anything else built on
        // chalk / supports-color / crossterm) decides by looking for COLORTERM and settles for the
        // 256-colour cube when it is absent. That downgrade is visible rather than academic —
        // Claude Code's inline-code lavender #b1b9f9 arrives here as #afd7ff, xterm index 153, and
        // every other colour in its theme is likewise snapped to the nearest of 240 entries, which
        // is what flattened output in nop against the same CLI in a plain terminal. JediTerm has
        // parsed `38;2;r;g;b` since long before 3.72 (`JediEmulator.getColor256`), so nothing on
        // this side needs to change to receive the real colours.
        childEnv["COLORTERM"] = "truecolor"
        // Which way round the terminal is, stated up front rather than left to be asked for.
        //
        // JediTerm does answer the OSC 11 "what colour is your background?" query, with the themed
        // colour NopTerminalSettings is holding at the time — but a CLI that asks has to have its
        // answer before it draws its first frame, and one that gives up waiting assumes a *dark*
        // terminal. That is what puts a near-black diff panel and pale-blue inline code on nop's
        // light theme: the CLI never learned the background is white. COLORFGBG is the same answer
        // in a form nothing can race — every TUI that reads it (claude, vim, delta, bat) reads it
        // before it renders. The pair is foreground;background as xterm colour indices, and only
        // the second half is read: 15 (white) means a light terminal, 0 (black) a dark one.
        //
        // It is a snapshot, not a subscription: a theme toggle repaints the terminal but cannot
        // reach a CLI already running in it. The next run gets the new value.
        childEnv["COLORFGBG"] = if (isDarkBackground()) "15;0" else "0;15"
        // Last, so an agent session's HOME / CLAUDE_CONFIG_DIR beats the inherited one. Overriding
        // HOME is the point rather than an accident: it is how the Codex CLI is made to read one
        // account's ~/.codex instead of the machine owner's.
        childEnv.putAll(env)
        childEnv.putAll(extraEnv)
        val factory = processFactory
        val proc = if (factory != null) {
            factory(argv, childEnv, workingDir)
        } else {
            PtyProcessBuilder()
                .setCommand(LinuxMemoryScope.workload(argv).toTypedArray())
                .setEnvironment(childEnv)
                .setDirectory(workingDir.absolutePath)
                .setInitialColumns(INITIAL_COLUMNS)
                .setInitialRows(INITIAL_ROWS)
                .start()
        }
        return watch(proc)
    }

    /** Makes [proc] this session's process, and starts watching for it to exit. */
    private fun watch(proc: PtyProcess): PtyProcess {
        process = proc
        running = true
        exitCode = null
        deferred = false
        // Daemon watcher flips `running` false the moment the child exits, so the header can swap
        // its Stop button for Re-run without polling.
        thread(isDaemon = true, name = "terminal-watch") {
            val code = runCatching { proc.waitFor() }.getOrDefault(-1)
            if (process === proc) {
                running = false
                exitCode = code
                onExit?.invoke(code)
            }
        }
        return proc
    }

    private fun attach(w: JediTermWidget, proc: PtyProcess) {
        // The replay belongs to the adopted program alone, and is drawn once.
        val replay = adopted?.takeIf { proc === it.pty }?.replay
        val c = PtyTtyConnector(
            process = proc,
            recorder = recorder,
            replay = replay,
            // The replay is history, so it skips [outputTap] — a quota wall in it is one the last nop
            // has already dealt with — but the paste mode it leaves on is the program's mode now.
            replayTap = { text -> noteBracketedPaste(text) },
            replayState = { active ->
                if (!active) (w.terminalStarter as? TerminalResize)?.replayFinished()
                (w.terminalPanel as? NopTerminalPanel)?.synchronizedOutput?.replay(active)
            },
            tap = { text ->
                noteBracketedPaste(text)
                outputTap?.invoke(text)
            },
            inputTap = { noteInput(it) },
            acceptInput = ::acceptInput,
        )
        connector = c
        c.onReaderLost = { resumeReading(w, c) { widget === w && connector === c && !handedOver } }
        w.ttyConnector = c
        w.start()
    }

    /**
     * Gives the program running here to the next nop, which is about to replace this one in the same
     * process (see [iondrive.nop.ipc.Handover]). Null when there is nothing to give: no program has
     * been started, it has exited, or this terminal does not keep what a handover needs.
     *
     * In this order, and each step is load-bearing. The connector is told first, because stopping the
     * reads ends JediTerm's session, and JediTerm closes a connector whose session ends — which would
     * SIGTERM the program and close its PTY. Then reads stop and the emulator finishes drawing them,
     * so the saved history and screen include everything read. Unread output waits in the PTY for
     * the next nop. From here on [dispose] leaves the program alone.
     */
    fun handOff(): PtyHandoff? {
        val proc = process ?: return null
        val rec = recorder ?: return null
        if (!proc.isAlive) return null
        val fd = masterFd(proc) ?: return null
        connector?.handedOver = true
        handedOver = true
        rec.freeze { wakeReader(proc) }
        val w = widget
        val drained = (w?.terminalStarter as? TerminalResize)?.awaitStopped() == true
        val raw = rec.replay()
        val replay = if (drained) runCatching {
            TerminalSnapshot.replay(w!!.terminal as com.jediterm.terminal.model.JediTerminal, rec.modePrefix(), raw)
        }.onFailure { Log.warn("could not snapshot the terminal; preserving its recorded output: $it") }.getOrNull() ?: raw else raw
        val (cols, rows) = Posix.windowSize(fd) ?: (INITIAL_COLUMNS to INITIAL_ROWS)
        return PtyHandoff(fd = fd, pid = proc.pid(), columns = cols, rows = rows, replay = replay, process = proc)
    }

    /** Records input from both JediTerm and [sendText], with submission only for an Enter key. */
    internal fun noteInput(bytes: ByteArray, automated: Boolean = false) {
        noteDraft(bytes)
        if (!automated && bytes.isNotEmpty() && !isTerminalReport(bytes)) {
            lastTypedAt = System.currentTimeMillis()
            draftStayed = false
        }
        // Enter arrives as its own carriage return. A paste may contain line breaks too, but
        // those are part of the draft, as is the line feed Shift+Enter inserts.
        if (!automated && bytes.size == 1 && (bytes[0] == '\r'.code.toByte() || bytes[0].toInt() in 49..57)) {
            if (modelPickerVisible(screenLines().map { it.text })) {
                modelSelectionAt = System.currentTimeMillis()
            }
        }
        if (bytes.size == 1 && bytes[0] == '\r'.code.toByte()) {
            lastSubmitAt = System.currentTimeMillis()
            onUserInput?.invoke()
        }
    }

    /** Keeps [draftPending] up to date with [bytes] on their way to the program. */
    private fun noteDraft(bytes: ByteArray) {
        draftPending = draftAfter(draftPending, bytes)
        if (draftPending && bytes.isNotEmpty() && !isTerminalReport(bytes)) draftAt = System.currentTimeMillis()
    }

    /** The last word in [text] on bracketed paste wins; a switch split across two reads is missed. */
    private fun noteBracketedPaste(text: String) {
        val on = text.lastIndexOf(BRACKETED_PASTE_ON)
        val off = text.lastIndexOf(BRACKETED_PASTE_OFF)
        if (on > off) bracketedPaste = true else if (off > on) bracketedPaste = false
    }

    private fun killProcess() {
        // A program handed to the next nop is not this one's to kill: the exec that follows carries it
        // across, still running.
        if (!handedOver) process?.let {
            killTree(it)
            // A tab can be closed between registration and its first frame. There is no widget
            // or connector yet to close this inherited master on its behalf.
            if (widget == null && it === adopted?.pty) runCatching { it.inputStream.close() }
        }
        process = null
        running = false
    }

    /**
     * SIGKILLs the whole process tree behind [p] and returns handles to its descendants (so a
     * caller that needs the port freed — see [restart] — can wait for them to exit).
     *
     * Two mechanisms, because neither alone is enough:
     *  - `destroyForcibly()` on the pty4j process does `killpg(SIGKILL)`, taking down the shell and
     *    everything still in its process group (gradle, npm, …). We must NOT use Process.descendants()
     *    the way a plain ProcessBuilder process would — pty4j processes don't implement toHandle(),
     *    so descendants() throws "toHandle() not supported".
     *  - `ProcessHandle.of(pid)` *does* work (it's independent of pty4j), so we also walk the OS
     *    subtree and kill descendants that left the shell's process group (e.g. a dev server that
     *    forks workers). A process that fully daemonizes (setsid + reparent to init) escapes both —
     *    nothing short of its own pid can reach it, which is inherent to detached processes.
     */
    private fun killTree(p: PtyProcess): List<ProcessHandle> {
        val descendants = runCatching {
            ProcessHandle.of(p.pid()).map { it.descendants().toList() }.orElse(emptyList())
        }.getOrDefault(emptyList())
        p.destroyForcibly()
        descendants.forEach { runCatching { it.destroyForcibly() } }
        return descendants
    }

    companion object {
        internal fun codexStartupQuestion(lines: List<String>): String? {
            val text = lines.joinToString("\n") { it.replace("\u0000", "").trim() }
            return if ("Hooks need review" in text && "Trust all and continue" in text &&
                "Continue without trusting" in text && "enter confirm" in text) "the hooks review in its terminal has been answered" else null
        }

        private const val INITIAL_COLUMNS = 80
        private const val INITIAL_ROWS = 24

        /**
         * Whether the prompt may hold a draft after [bytes] reach the program, given whether it did
         * before. An Enter sends what was there; Ctrl-C or Ctrl-U cancels/clears it; anything after the
         * last Enter/Ctrl-C/Ctrl-U is new draft, unless all of it is the terminal answering the program
         * rather than the user — see [isTerminalReport].
         */
        internal fun draftAfter(before: Boolean, bytes: ByteArray): Boolean {
            if (bytes.isEmpty() || isTerminalReport(bytes)) return before
            val clear = bytes.indexOfLast { it == '\r'.code.toByte() || it == CTRL_C.toByte() || it == CTRL_U.toByte() }
            if (clear < 0) return true
            return clear < bytes.size - 1 && !isTerminalReport(bytes.copyOfRange(clear + 1, bytes.size))
        }

        internal fun screenLine(line: TerminalLine): ScreenLine {
            val text = StringBuilder()
            val dim = ArrayList<Boolean>()
            val inverse = ArrayList<Boolean>()
            line.forEachEntry { entry ->
                val faint = entry.style.hasOption(TextStyle.Option.DIM)
                val reversed = entry.style.hasOption(TextStyle.Option.INVERSE)
                // By index: CharBuffer's own iterator never moves past its first character.
                val chars = entry.text
                for (i in 0 until chars.length) {
                    text.append(chars[i])
                    dim += faint
                    inverse += reversed
                }
            }
            return ScreenLine(text.toString(), dim.toBooleanArray(), inverse.toBooleanArray())
        }

        /**
         * Whether [lines], an agent CLI's screen, show its prompt with nothing typed in it.
         *
         * Claude (`❯`), Codex (`›`) and Antigravity (`>`) each draw their input as a marker at the
         * start of a row, optionally inside a box, with the text after it. Empty, the row holds nothing
         * after the marker but blanks, or a placeholder drawn dim (`Try "…"`, `Ask Codex to do
         * anything`, the next prompt Claude suggests), which typed text never is. Claude draws its own
         * caret over a placeholder's first character, in reverse video and not dim — see
         * [ScreenLine.holdsNothingTypedFrom]. The prompt is the lowest such row: it sits below the
         * conversation, where past prompts are echoed with the same marker. A placeholder too long
         * for its row runs on below it, dim all the way; past that, a draft can run onto the rows
         * beneath the prompt, so the next row has to end the prompt too: blank, or one of the rules or
         * box edges these CLIs draw under it.
         *
         * False whenever the screen does not read that way — a menu, a dialog, a CLI drawing something
         * else — which leaves the keystrokes' answer standing.
         */
        internal fun promptLooksEmpty(lines: List<ScreenLine>): Boolean {
            val at = lines.indexOfLast { promptStart(it.text) >= 0 }
            if (at < 0) return false
            if (!lines[at].holdsNothingTypedFrom(promptStart(lines[at].text))) return false
            var below = at + 1
            while (below < lines.size && !lines[below].isBlank() && lines[below].blankFrom(0)) below++
            val next = lines.getOrNull(below) ?: return true
            if (next.isBlank()) return true
            val first = next.text.first { !isBlank(it) }
            return first in PROMPT_ENDS
        }

        /** Whether [lines] show the prompt with typed text in it, rather than an empty one, a menu or no prompt at all. */
        internal fun draftVisible(lines: List<ScreenLine>): Boolean =
            composerVisible(lines.map { it.text }) && !promptLooksEmpty(lines)

        internal fun modelPickerVisible(lines: List<String>): Boolean = lines.any {
            it.trim().startsWith("Select model", ignoreCase = true) ||
                it.trim().startsWith("Select reasoning", ignoreCase = true)
        }

        internal fun composerVisible(lines: List<String>): Boolean {
            if (modelPickerVisible(lines)) return false
            val prompt = lines.lastOrNull { promptStart(it) >= 0 } ?: return false
            return !Regex("""^\d+[.)]\s""").containsMatchIn(prompt.substring(promptStart(prompt)).trimStart())
        }

        /** Where the text after a prompt marker starts on [text], or -1 when [text] is not a prompt row. */
        private fun promptStart(text: String): Int {
            var i = 0
            while (i < text.length && isBlank(text[i])) i++
            if (i < text.length && text[i] in BOX_SIDES) {
                i++
                while (i < text.length && isBlank(text[i])) i++
            }
            if (i >= text.length || text[i] !in PROMPT_MARKERS) return -1
            i++
            return if (i == text.length || isBlank(text[i])) i else -1
        }

        /** Space as a terminal row holds it: a cell never written, a no-break space, a wide character's second half. */
        internal fun isBlank(c: Char): Boolean = c.isWhitespace() || c == '\u0000' || c == '\u00a0' || c == '\uE000'

        private const val PROMPT_MARKERS = "❯›>"
        private const val BOX_SIDES = "│┃"
        private const val PROMPT_ENDS = "─━╰╯└┘│┃"

        /** How long a key has to draw before [mayHoldDraft] believes the screen over it. */
        internal const val DRAFT_SETTLE_MS = 1000L

        /** Ctrl+S, which Claude Code binds to stashing the prompt (`chat:stash`), and how long it gets to do it. */
        private const val STASH_DRAFT = "\u0013"
        private const val STASH_POLL_MS = 100
        private const val ESC_KEY = "\u001b"
        private const val CLOSE_POLL_MS = 200
        private const val CLOSE_POLLS = 15
        private const val STASH_POLLS = 15

        /**
         * Whether [bytes] are JediTerm replying to something the program asked it — the cursor's
         * position, the device's attributes, a mode's state, a colour, focus coming and going — or a
         * mouse report. None of those put anything in a prompt. Keys that do (arrows recalling
         * history, Alt+letters) are escape sequences too, and are not in this list.
         */
        internal fun isTerminalReport(bytes: ByteArray): Boolean {
            if (bytes.size < 2 || bytes[0] != ESC) return false
            val text = String(bytes, Charsets.ISO_8859_1)
            return REPORTS.any { it.matches(text) }
        }

        private val REPORTS = listOf(
            Regex("""\u001b\[\d+;\d+R"""),                  // cursor position
            Regex("""\u001b\[[?>=][\d;]*c"""),               // device attributes
            Regex("""\u001b\[\??[\d;]*\${'$'}y"""),              // mode state (DECRPM)
            Regex("""\u001b\[\d*n"""),                        // status
            Regex("""\u001b\[[IO]"""),                          // focus in / out
            Regex("""\u001b\[\?\d*u"""),                       // keyboard protocol flags
            Regex("""\u001b\[[\d;]*t"""),                      // window reports
            Regex("""\u001b\[<[\d;]*[Mm]"""),                  // SGR mouse
            Regex("""\u001b\[M[\s\S]{3}"""),                   // X10 mouse
            Regex("""\u001b\][\s\S]*(\u0007|\u001b\\)"""),   // OSC reply (colours, ...)
            Regex("""\u001bP[\s\S]*\u001b\\"""),                  // DCS reply
        )

        private const val ESC: Byte = 0x1b
        private const val BRACKETED_PASTE_ON = "\u001b[?2004h"
        private const val BRACKETED_PASTE_OFF = "\u001b[?2004l"
        private const val PASTE_START = "\u001b[200~"
        private const val PASTE_END = "\u001b[201~"
        private val LINE_BREAKS = Regex("""\s*\R\s*""")

        /** Between the text of a [submit] and its Enter. */
        private const val SUBMIT_DELAY_MS = 250

        val DEFAULT_BG: Color = Color(0x1E, 0x1F, 0x22)
        val DEFAULT_FG: Color = Color(0xDF, 0xE1, 0xE5)
        val DEFAULT_LINK: Color = Color(0x68, 0x97, 0xBB)

        internal var processFactory: ((List<String>, Map<String, String>, File) -> PtyProcess)? = null

        /** The TTY interrupt character (ETX) — what a terminal sends on Ctrl-C. See [stop]. */
        private const val CTRL_C = 3

        /** The line kill character (NAK) — what a terminal sends on Ctrl-U to clear the line. */
        private const val CTRL_U = 21

        private val isWindows: Boolean =
            System.getProperty("os.name").orEmpty().lowercase().startsWith("windows")

        /**
         * Runs [launcher]'s command through a shell.
         *
         * No ▶ in the name, for the reason a shell carries no keyboard glyph: the tool strip draws
         * the mark itself, so it survives a rename rather than being the first thing a rename
         * deletes.
         *
         * [deferred] builds the tab without running anything — see [TerminalSession.deferred]. It is
         * how a run tab comes back at the next start.
         */
        fun forLauncher(launcher: Launcher, dir: File, deferred: Boolean = false): TerminalSession =
            TerminalSession(
                title = launcher.name,
                command = if (isWindows) listOf("cmd.exe", "/c", launcher.command)
                else listOf("sh", "-c", launcher.command),
                workingDir = dir,
                isLauncher = true,
                launcher = launcher,
                deferred = deferred,
            )

        /**
         * Opens a plain interactive shell — a normal terminal, not tied to a launcher.
         *
         * Every one of them is called the same thing. Numbering them looked tidier until you closed
         * one: the count only ever goes up, so a strip holding a single terminal would label it
         * "Term 4". A name that is the user's to set (right-click the tab) beats one nop guesses at
         * from a number that means nothing to them.
         *
         * No keyboard glyph in the name, unlike the ▶ a launcher run carries: the tool strip draws
         * that itself, so it survives a rename rather than being the first thing a rename deletes.
         */
        fun shell(dir: File, adopted: Adopted? = null): TerminalSession =
            TerminalSession(
                title = "Term",
                command = if (isWindows) listOf("cmd.exe") else listOf(loginShell()),
                env = if (isWindows) emptyMap() else promptClock(loginShell(), System.getenv("PROMPT_COMMAND")),
                workingDir = dir,
                isLauncher = false,
                adopted = adopted,
            )

        /**
         * Runs a vendor coding agent's TUI: its own rendering, its own keybindings, nothing of
         * nop's in the way. [env] carries the account's credential directory — see [Spawn].
         *
         * `isLauncher = false`, so no Stop/Re-run header appears above it. The TUI owns the whole
         * interaction, including how it is quit; a Stop button beside it would be a second, worse
         * way to end a session that is already mid-turn.
         */
        fun agent(
            command: List<String>,
            env: Map<String, String>,
            dir: File,
            title: String,
            outputTap: ((String) -> Unit)? = null,
            /** The run the last nop handed over, when this one carries it on — see [handOff]. */
            adopted: Adopted? = null,
            /** How the prompts nop types in begin — see [TerminalSession.nopPrompts]. */
            nopPrompts: List<String>? = null,
            clearsStartUpdates: Boolean = false,
            screenClearsStartUpdates: Boolean = false,
            prepareCommand: (() -> AgentCommand)? = null,
            imageDir: Path? = null,
        ): TerminalSession =
            TerminalSession(
                title = title,
                command = command,
                workingDir = dir,
                isLauncher = false,
                env = env,
                outputTap = outputTap,
                adopted = adopted,
                nopPrompts = nopPrompts,
                clearsStartUpdates = clearsStartUpdates,
                screenClearsStartUpdates = screenClearsStartUpdates,
                preserveScrollback = true,
                prepareCommand = prepareCommand,
                imageDir = imageDir,
            )

        /** The PTY master behind [proc], for a process whose master this nop can name. */
        private fun masterFd(proc: PtyProcess): Int? = when (proc) {
            is UnixPtyProcess -> proc.pty.masterFD.takeIf { it >= 0 }
            is AdoptedPty -> proc.fd
            else -> null
        }

        /**
         * Unblocks a read waiting on [proc]'s PTY without closing it. pty4j keeps the one call that
         * does this, `Pty.breakRead`, package-private; it writes to the pipe its reads poll beside
         * the master, which is exactly a wake-up and nothing more.
         */
        private fun wakeReader(proc: PtyProcess) {
            when (proc) {
                is AdoptedPty -> proc.interruptReads()
                is UnixPtyProcess -> runCatching {
                    Pty::class.java.getDeclaredMethod("breakRead").apply { isAccessible = true }.invoke(proc.pty)
                }.onFailure { Log.warn("could not wake the reader of terminal ${proc.pid()}: $it") }
            }
        }

        /**
         * Puts a dim `HH:MM` in front of bash's prompt, so the scrollback says when things were done.
         *
         * PROMPT_COMMAND rather than PS1, because the user's bashrc sets PS1 after the environment is
         * read. It runs before every prompt, so it has to leave alone a prompt that already has the
         * time, whether from the last run or from the user. A PROMPT_COMMAND nop [inherited] is kept.
         */
        internal fun promptClock(shell: String, inherited: String?): Map<String, String> {
            if (File(shell).name != "bash") return emptyMap()
            val clock = """[[ ${'$'}PS1 == *'\A'* ]] || PS1='\[\e[90m\]\A\[\e[0m\] '"${'$'}PS1""""
            return mapOf("PROMPT_COMMAND" to listOfNotNull(inherited?.takeIf { it.isNotBlank() }, clock).joinToString("\n"))
        }

        private fun loginShell(): String =
            System.getenv("SHELL")?.takeIf { File(it).canExecute() }
                ?: listOf("/bin/bash", "/bin/sh").firstOrNull { File(it).canExecute() }
                ?: "/bin/sh"
    }
}

/**
 * A terminal's program as one nop gives it to the next: the PTY master, the child, the size it was
 * drawn at, and what it was showing ([PtyRecorder.replay]).
 *
 * [process] is held only to keep this nop's own handle on the PTY alive until the exec: pty4j closes
 * a master whose handle is garbage collected, and closing it would hang the program up.
 */
class PtyHandoff(
    val fd: Int,
    val pid: Long,
    val columns: Int,
    val rows: Int,
    val replay: ByteArray,
    val process: Process? = null,
)

/** A handed-over program as this nop takes it up. See [TerminalSession.handOff]. */
class Adopted(val pty: AdoptedPty, val columns: Int, val rows: Int, val replay: ByteArray)

/** One row of a terminal's screen: its characters, and which of them are drawn dim (SGR 2) and reversed (SGR 7). */
internal class ScreenLine(val text: String, val dim: BooleanArray, val inverse: BooleanArray = BooleanArray(text.length)) {
    /** Whether nothing from [start] on is more than blank or dim. */
    fun blankFrom(start: Int): Boolean = (start until text.length).all { TerminalSession.isBlank(text[it]) || dim[it] }

    /** Whether the row holds nothing at all, dim or not. */
    fun isBlank(): Boolean = text.all { TerminalSession.isBlank(it) }

    /**
     * Whether the prompt text from [start] on is nothing the user typed: blank or dim ([blankFrom]), or
     * a placeholder with the CLI's caret on it — Claude Code draws its caret by reversing the cell
     * under it, so an empty prompt shows the placeholder's first character reversed and not dim, and
     * the rest dim straight after it.
     *
     * Typed text is never dim, and Claude shows a placeholder only while nothing is typed, so a
     * reversed character with no dim text after it is the caret on a draft. Only a letter, digit or
     * quote counts as a placeholder's first character, as the placeholders these CLIs show begin with
     * one; a symbol that starts a command (`/`, `@`, `!`) under the caret is left as a draft.
     */
    fun holdsNothingTypedFrom(start: Int): Boolean {
        var i = start
        while (i < text.length && TerminalSession.isBlank(text[i])) i++
        if (i < text.length && inverse[i] && !dim[i]) {
            val after = i + 1
            return (text[i].isLetterOrDigit() || text[i] in PLACEHOLDER_QUOTES) &&
                after < text.length && dim[after] && !TerminalSession.isBlank(text[after]) && blankFrom(after)
        }
        return blankFrom(start)
    }

    private companion object {
        const val PLACEHOLDER_QUOTES = "\"'“‘"
    }
}
