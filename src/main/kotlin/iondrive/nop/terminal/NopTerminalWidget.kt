package iondrive.nop.terminal

import com.jediterm.terminal.CursorShape
import com.jediterm.terminal.DefaultTerminalCopyPasteHandler
import com.jediterm.terminal.HyperlinkStyle
import com.jediterm.terminal.TerminalColor
import com.jediterm.terminal.TerminalCopyPasteHandler
import com.jediterm.terminal.TerminalStarter
import com.jediterm.terminal.TextStyle
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.model.JediTerminal
import com.jediterm.terminal.model.StyleState
import com.jediterm.terminal.model.TerminalLine
import com.jediterm.terminal.model.TerminalTextBuffer
import com.jediterm.terminal.model.TextBufferChangesListener
import com.jediterm.terminal.ui.JediTermWidget
import com.jediterm.terminal.ui.TerminalPanel
import com.jediterm.terminal.ui.TerminalAction
import com.jediterm.terminal.ui.TerminalActionProvider
import com.jediterm.terminal.ui.hyperlinks.LinkInfoEx
import com.jediterm.terminal.ui.settings.SettingsProvider
import iondrive.nop.Log
import java.awt.Color
import java.awt.Composite
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsConfiguration
import java.awt.Image
import java.awt.Paint
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Shape
import java.awt.Stroke
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.io.File
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.HierarchyEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.font.FontRenderContext
import java.awt.font.GlyphVector
import java.awt.geom.AffineTransform
import kotlin.math.ceil
import kotlin.math.hypot
import java.awt.image.BufferedImage
import java.awt.image.BufferedImageOp
import java.awt.image.ImageObserver
import java.awt.image.RenderedImage
import java.awt.image.renderable.RenderableImage
import java.text.AttributedCharacterIterator
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JScrollBar
import javax.swing.JPopupMenu
import javax.swing.SwingUtilities
import javax.swing.Timer
import javax.swing.plaf.basic.BasicScrollBarUI

/**
 * JediTerm's widget with nop's scrollbar, adaptive WCAG AA contrast filtering, and auto-scrolling.
 *
 * The default is a plain Swing [JScrollBar] with the platform look — on Linux a white Metal bar
 * with arrow buttons, standing permanently down the right edge of an otherwise themed terminal,
 * whether or not there is anything above the screen to scroll back to. [TerminalScrollBar] replaces
 * it with a slim, theme-coloured bar that takes no space at all until the output runs off the top.
 */
internal class NopTerminalWidget(
    columns: Int,
    rows: Int,
    settings: NopTerminalSettings,
) : JediTermWidget(columns, rows, settings) {

    internal var userScrolledUp: Boolean = false
    @Volatile
    private var scrollScheduled: Boolean = false
    private var scrollBarRef: JScrollBar? = null

    /**
     * Set on an agent's terminal: the user's messages are painted apart from the rest (see
     * [NopTerminalPanel.userMessages]) and marked on the scrollbar, so they can be found again in a
     * long conversation.
     */
    @Volatile
    var userMessages: UserMessages? = null
        set(value) {
            field = value
            (terminalPanel as NopTerminalPanel).userMessages = value
            markMessagesSoon()
        }

    internal fun showCommandCopies(commands: TerminalCommands) {
        (terminalPanel as NopTerminalPanel).showCommandCopies(commands)
    }

    var onBranchHere: ((iondrive.nop.agent.ConversationClick) -> Unit)?
        get() = (terminalPanel as NopTerminalPanel).onBranchHere
        set(value) { (terminalPanel as NopTerminalPanel).onBranchHere = value }

    /** Set while a [markTimer] run is on its way, so a burst of output asks for one. */
    private val marksDue = AtomicBoolean(false)

    /** Leaves a terminal nobody can see alone until it is shown, when the marks are read afresh. */
    private val markTimer = Timer(MARK_DELAY_MS) { if (isShowing) markMessages() else marksDue.set(false) }
        .apply { isRepeats = false }

    init {
        val panel = terminalPanel as NopTerminalPanel
        panel.cursorRow = { terminal.cursorY - 1 }
        panel.onSynchronizedOutputFinished = { rowsAboveBottom ->
            markMessagesSoon()
            when {
                // The conversation was printed again from the top: the reader stays as far above
                // the bottom as before, or, at the bottom, stays there.
                rowsAboveBottom != null && rowsAboveBottom > 0 -> {
                    panel.showRowsAboveBottom(rowsAboveBottom)
                    userScrolledUp = panel.verticalScrollModel.value < 0
                }
                rowsAboveBottom != null || !userScrolledUp -> {
                    panel.flushPendingScroll()
                    scrollToBottom()
                }
            }
        }
        panel.onScrollbackRestored = { markMessagesSoon() }
        panel.onScrollInput = {
            settings.nudgeActive()
            userScrolledUp = panel.verticalScrollModel.value < 0
        }
        (scrollBarRef as? TerminalScrollBar)?.apply {
            beforeScrollInput = panel::flushPendingScroll
            afterScrollInput = { panel.invalidateHistoryAnchor(); panel.onScrollInput?.invoke() }
        }
        addHierarchyListener { e ->
            if (e.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L && isShowing) markMessagesSoon()
        }

        // Keep scroll at bottom on buffer updates unless the user has explicitly scrolled up
        terminalTextBuffer.addModelListener {
            settings.nudgeActive()
            if (panel.synchronizedOutput.active) return@addModelListener
            markMessagesSoon()
            if (!userScrolledUp && !scrollScheduled) {
                scrollScheduled = true
                SwingUtilities.invokeLater {
                    scrollScheduled = false
                    if (!userScrolledUp) {
                        scrollToBottom()
                    }
                }
            }
        }

        // Track when the viewport reaches bottom to reset userScrolledUp
        terminalPanel.verticalScrollModel.addChangeListener {
            settings.nudgeActive()
            if (terminalPanel.verticalScrollModel.value == 0) {
                userScrolledUp = false
            }
        }

        // Mouse wheel: scrolling up sets userScrolledUp; scrolling down checks if bottom reached
        terminalPanel.addMouseWheelListener { e ->
            settings.nudgeActive()
            if (e.wheelRotation < 0) {
                userScrolledUp = true
            } else if (e.wheelRotation > 0) {
                SwingUtilities.invokeLater {
                    if (terminalPanel.verticalScrollModel.value == 0) {
                        userScrolledUp = false
                    }
                }
            }
        }

        // Scrollbar thumb dragging: user dragging up into history sets userScrolledUp
        scrollBarRef?.addAdjustmentListener { e ->
            settings.nudgeActive()
            if (e.valueIsAdjusting && terminalPanel.verticalScrollModel.value < 0) {
                userScrolledUp = true
            } else if (terminalPanel.verticalScrollModel.value == 0) {
                userScrolledUp = false
            }
        }

        // Typing or submitting a command brings the viewport back to bottom
        terminalPanel.addCustomKeyListener(object : java.awt.event.KeyAdapter() {
            override fun keyPressed(e: java.awt.event.KeyEvent) {
                settings.nudgeActive()
                if (e.keyCode == java.awt.event.KeyEvent.VK_PAGE_UP || e.keyCode == java.awt.event.KeyEvent.VK_UP) {
                    return
                }
                if (userScrolledUp && (e.keyCode == java.awt.event.KeyEvent.VK_ENTER ||
                        e.keyChar in ' '..'~' || e.keyCode == java.awt.event.KeyEvent.VK_BACK_SPACE)
                ) {
                    userScrolledUp = false
                    scrollToBottom()
                }
            }
        })

        // Snap to bottom when focused or clicked, unless scrolled up into history
        terminalPanel.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                settings.nudgeActive()
                if (!userScrolledUp) {
                    scrollToBottom()
                }
            }
        })
        terminalPanel.addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) {
                settings.nudgeActive()
                if (!userScrolledUp) {
                    scrollToBottom()
                }
            }
        })
    }

    /** Marks the user's messages on the scrollbar [MARK_DELAY_MS] from now, once for all the output that arrives meanwhile. */
    private fun markMessagesSoon() {
        if (userMessages == null || !marksDue.compareAndSet(false, true)) return
        SwingUtilities.invokeLater { markTimer.start() }
    }

    /** Reads the whole buffer, scrollback and screen, for the user's messages and puts a mark on the scrollbar at each. */
    internal fun markMessages() {
        marksDue.set(false)
        if ((terminalPanel as NopTerminalPanel).synchronizedOutput.active) return
        val bar = scrollBarRef as? TerminalScrollBar ?: return
        val messages = userMessages ?: return bar.setMarks(emptyList(), 0)
        val buffer = terminalTextBuffer
        buffer.lock()
        try {
            val rows = UserMessages.rowsOf(buffer, mySettingsProvider.defaultStyle.background)
            val found = messages.find(rows, rows.top, rows.bottom, terminal.cursorY - 1)
            bar.setMarks(found.map { it.first - rows.top }, rows.bottom - rows.top)
        } finally {
            buffer.unlock()
        }
    }

    /** Where the scrollbar marks the user's messages, as [TerminalScrollBar.marks] counts them. */
    internal val messageMarks: List<Int> get() = (scrollBarRef as? TerminalScrollBar)?.marks.orEmpty()

    /** Scrolls the viewport down to the active prompt / live screen output. */
    fun scrollToBottom() {
        userScrolledUp = false
        val model = terminalPanel.verticalScrollModel
        if (model.value != 0) {
            model.value = 0
        }
    }

    /**
     * Takes the settings back off the base class rather than keeping a property of its own: JediTerm
     * builds the scrollbar from inside *its* constructor, before this class's fields are assigned,
     * so `private val settings` would still be null here. `mySettingsProvider` is set before that
     * call, and is the very object handed in above.
     */
    override fun createScrollBar(): JScrollBar {
        val bar = TerminalScrollBar(mySettingsProvider as NopTerminalSettings)
        scrollBarRef = bar
        return bar
    }

    override fun createTerminalPanel(
        settingsProvider: SettingsProvider,
        styleState: StyleState,
        textBuffer: TerminalTextBuffer,
    ): TerminalPanel =
        NopTerminalPanel(settingsProvider as NopTerminalSettings, textBuffer, styleState)

    override fun createTerminalStarter(terminal: JediTerminal, connector: TtyConnector): TerminalStarter =
        TerminalResize(terminal, connector, typeAheadManager, executorServiceManager,
            synchronizedOutput = (terminalPanel as NopTerminalPanel).synchronizedOutput)

    private companion object {
        /** How long output has to pause for before the scrollbar's marks are read again, at most. */
        const val MARK_DELAY_MS = 400
    }
}

/**
 * TerminalPanel subclass applying contrast adjustments to ensure readable text on light or dark themes,
 * and resetting the scroll position when switching out of the alternate screen buffer.
 */
internal class NopTerminalPanel(
    private val settings: NopTerminalSettings,
    textBuffer: TerminalTextBuffer,
    styleState: StyleState,
) : TerminalPanel(settings, textBuffer, styleState) {

    /**
     * Called on the event thread once a synchronized update has been emulated. When the update
     * cleared the scrollback to print it again, it is passed how many rows above the bottom the
     * reader was, 0 at the bottom; otherwise null.
     */
    var onSynchronizedOutputFinished: ((rowsAboveBottom: Int?) -> Unit)? = null
    var onScrollbackRestored: (() -> Unit)? = null
    var preserveScrollback: Boolean = false
        set(value) {
            field = value
            synchronizedOutput.historyClearsStartUpdates = value
        }
    internal val scrollbackPreserver = ScrollbackPreserver()
    private var disposed = false
    private data class CompletedFrame(
        val image: BufferedImage,
        val scaleX: Double,
        val scaleY: Double,
        val width: Int,
        val height: Int,
    )
    private var completedFrame: CompletedFrame? = null

    /** A repaint asked for during an update, owed as soon as the update is complete. */
    private val repaintHeld = AtomicBoolean(false)
    /** The emulator can finish before the EDT restores the reader's position. */
    private val finishingUpdate = AtomicBoolean(false)
    private val updateGeneration = AtomicInteger()
    internal val synchronizedOutput = SynchronizedOutput(changed = ::synchronizedOutputChanged)

    /** JediTerm's own flag for a repaint on its timer's next tick, which its timer reads and clears. */
    private val repaintDue: AtomicBoolean? = runCatching {
        TerminalPanel::class.java.getDeclaredField("needRepaint").apply { isAccessible = true }.get(this) as AtomicBoolean
    }.onFailure { Log.warn("terminal repaints cannot be held for synchronized output: $it") }.getOrNull()

    /** Ends an update whose program stopped writing before it finished it. */
    private val expiryTimer = Timer(EXPIRY_CHECK_MS) { synchronizedOutput.expire() }

    /** Reconciles an unbracketed full-viewport wipe once its replacement screen settles. */
    private val wipeSettleTimer = Timer(WIPE_SETTLE_MS) { reconcileUnbracketedWipe() }.apply { isRepeats = false }

    /**
     * How many rows above the bottom the reader was when the update in progress cleared the
     * scrollback, or null while no update has.
     */
    @Volatile
    private var rebuiltFrom: Int? = null
    private data class HistoryAnchor(val rows: List<String>, val index: Int, val width: Int)
    private var rebuildAnchor: HistoryAnchor? = null
    /** Keep the painted rows even if several redraws arrive before the EDT can paint again. */
    @Volatile private var visibleAnchor: HistoryAnchor? = null

    /**
     * Every repaint of the terminal JediTerm asks for comes through here, to be painted on its
     * timer's next tick. During a synchronized update the request is held until the update is
     * complete, so the screen keeps the last finished frame: a CLI that prints its whole conversation
     * again, as Codex does on every resize and resume, is otherwise seen scrolling through it from
     * the top for as long as the emulator takes to read it.
     */
    override fun repaint() {
        // The superclass constructor calls this before the fields here are assigned.
        val output: SynchronizedOutput? = synchronizedOutput
        if (output != null && (output.active || finishingUpdate.get())) {
            repaintHeld.set(true)
            return
        }
        super.repaint()
    }

    /** Runs on the thread that started or finished the update, before or after the emulator reads it. */
    private fun synchronizedOutputChanged(active: Boolean) {
        if (active) {
            updateGeneration.incrementAndGet()
            finishingUpdate.set(true)
            // A repaint the timer has not got to yet would otherwise draw the update's first rows.
            if (repaintDue?.getAndSet(false) == true) repaintHeld.set(true)
            SwingUtilities.invokeLater {
                wipeSettleTimer.stop()
                if (!disposed && synchronizedOutput.active) expiryTimer.start()
            }
        } else {
            val generation = updateGeneration.get()
            val addedToBottom = if (preserveScrollback) scrollbackPreserver.reconcile(terminalTextBuffer) else 0
            val rowsAboveBottom = rebuildAnchor?.let(::findHistoryAnchor)
                ?: rebuiltFrom?.let { if (it > 0) it + addedToBottom else it }
            rebuiltFrom = null
            rebuildAnchor = null
            SwingUtilities.invokeLater {
                if (disposed) return@invokeLater
                if (!synchronizedOutput.active) expiryTimer.stop()
                onSynchronizedOutputFinished?.invoke(rowsAboveBottom)
                if (generation == updateGeneration.get() && !synchronizedOutput.active) {
                    finishingUpdate.set(false)
                    if (repaintHeld.getAndSet(false)) super.repaint()
                }
            }
        }
    }

    private fun reconcileUnbracketedWipe() {
        if (disposed || synchronizedOutput.active || !preserveScrollback) return
        val addedToBottom = scrollbackPreserver.reconcile(terminalTextBuffer)
        val rowsAboveBottom = rebuildAnchor?.let(::findHistoryAnchor)
            ?: rebuiltFrom?.let { if (it > 0) it + addedToBottom else it }
        rebuiltFrom = null
        rebuildAnchor = null
        if (addedToBottom > 0) {
            if (rowsAboveBottom != null && rowsAboveBottom > 0) showRowsAboveBottom(rowsAboveBottom)
            else flushPendingScroll()
            onScrollbackRestored?.invoke()
            super.repaint()
        }
    }

    override fun dispose() {
        disposed = true
        discardCompletedFrame()
        expiryTimer.stop()
        wipeSettleTimer.stop()
        scrollbackPreserver.clear()
        synchronizedOutput.reset()
        super.dispose()
    }

    @Volatile
    private var viewingHistory = false
    private val pendingHistoryScroll = AtomicInteger()

    var onScrollInput: (() -> Unit)? = null

    init {
        synchronizedOutput.beforeScreenClear = ::captureHistoryAnchor
        synchronizedOutput.beforeHistoryClear = {
            if (preserveScrollback) scrollbackPreserver.beforeHistoryClear(terminalTextBuffer)
        }
        synchronizedOutput.beforeViewportWipe = {
            if (preserveScrollback) {
                scrollbackPreserver.beforeViewportWipe(terminalTextBuffer)
            }
        }
        synchronizedOutput.onViewportWipeRow = { rows ->
            if (preserveScrollback && scrollbackPreserver.noteViewportWipeRow(terminalTextBuffer, rows)) {
                captureHistoryAnchor()
                if (!synchronizedOutput.active) {
                    SwingUtilities.invokeLater { if (!disposed && !synchronizedOutput.active) wipeSettleTimer.restart() }
                }
            }
        }
        verticalScrollModel.addChangeListener { viewingHistory = verticalScrollModel.value < 0 }
        terminalTextBuffer.addModelListener {
            if (codexReplyHighlights != null) replyBufferRevision.incrementAndGet()
            if (preserveScrollback && !synchronizedOutput.active && scrollbackPreserver.hasConfirmedViewportWipe) {
                SwingUtilities.invokeLater { if (!disposed && !synchronizedOutput.active) wipeSettleTimer.restart() }
            }
        }
        terminalTextBuffer.addChangesListener(object : TextBufferChangesListener {
            override fun historyCleared() {
                if (!synchronizedOutput.active || rebuiltFrom != null) return
                // What the reader was looking at is about to be printed again, at the same distance
                // from the bottom, so that distance is what to keep rather than a position in rows
                // that are going away.
                val pending = pendingHistoryScroll.getAndSet(0)
                rebuiltFrom = if (viewingHistory) -(verticalScrollModel.value + pending) else 0
            }
            override fun linesChanged(fromIndex: Int) = Unit
            override fun linesDiscardedFromHistory(lines: List<TerminalLine>) = Unit
            override fun widthResized() = Unit
        })
    }

    /** Capture the visible content before an erase, while the old history and screen still exist. */
    private fun captureHistoryAnchor() {
        if (rebuiltFrom != null) return
        val buffer = terminalTextBuffer
        buffer.lock()
        try {
            if (buffer.isUsingAlternateBuffer) return
            val pending = pendingHistoryScroll.getAndSet(0)
            val origin = if (viewingHistory) (verticalScrollModel.value + pending).coerceIn(-buffer.historyLinesCount, 0) else 0
            rebuiltFrom = -origin
            if (origin < 0) {
                rebuildAnchor = visibleAnchor?.takeIf { it.width == buffer.width } ?: historyAnchor(origin)
            }
        } finally { buffer.unlock() }
    }

    private fun historyAnchor(origin: Int): HistoryAnchor? {
        val buffer = terminalTextBuffer
        if (origin >= 0 || origin < -buffer.historyLinesCount) return null
        val rows = (origin until origin + minOf(5, buffer.height)).map { buffer.getLine(it).text.trimEnd() }
        return if (rows.any { it.isNotBlank() }) HistoryAnchor(rows, buffer.historyLinesCount + origin, buffer.width) else null
    }

    fun invalidateHistoryAnchor() { visibleAnchor = null }

    /** Locate the same rows after a redraw; appended text must not advance a reader through a table. */
    private fun findHistoryAnchor(anchor: HistoryAnchor): Int? {
        val buffer = terminalTextBuffer
        buffer.lock()
        try {
            if (buffer.isUsingAlternateBuffer || buffer.width != anchor.width) return null
            val history = buffer.historyLinesCount
            var best: Int? = null
            var distance = Int.MAX_VALUE
            for (row in -history..0) {
                if (row + anchor.rows.size > buffer.height) break
                if (buffer.getLine(row).text.trimEnd() != anchor.rows.first()) continue
                if (anchor.rows.indices.drop(1).any { buffer.getLine(row + it).text.trimEnd() != anchor.rows[it] }) continue
                val delta = kotlin.math.abs(history + row - anchor.index)
                if (delta < distance) { best = -row; distance = delta }
                if (delta == 0) break
            }
            return best
        } finally { buffer.unlock() }
    }

    /** Shows the rows [rows] above the bottom, or as near as the scrollback reaches. */
    fun showRowsAboveBottom(rows: Int) {
        val buffer = terminalTextBuffer
        buffer.lock()
        try {
            if (buffer.isUsingAlternateBuffer) return
            val model = verticalScrollModel
            val history = buffer.historyLinesCount
            model.setRangeProperties(-minOf(rows, history), model.extent, -history, model.maximum, false)
        } finally { buffer.unlock() }
    }

    override fun scrollArea(scrollRegionTop: Int, scrollRegionSize: Int, dy: Int) {
        // Only new primary-history rows move a view already reading that history. Accumulating
        // offsets at the live screen applies old output to the user's next scroll instead. Rows
        // printed again after the scrollback was cleared are placed when the update finishes.
        val followsHistory = viewingHistory && rebuiltFrom == null && !terminalTextBuffer.isUsingAlternateBuffer &&
            scrollRegionTop == 1 && dy < 0
        if (followsHistory) pendingHistoryScroll.addAndGet(dy)
        super.scrollArea(scrollRegionTop, scrollRegionSize, 0)
    }

    /** Apply output's movement before user input changes which rows the viewport is reading. */
    fun flushPendingScroll() {
        val buffer = terminalTextBuffer
        buffer.lock()
        try {
            val dy = pendingHistoryScroll.getAndSet(0)
            if (buffer.isUsingAlternateBuffer) return
            val model = verticalScrollModel
            val value = if (model.value == 0) 0 else (model.value + dy).coerceIn(-buffer.historyLinesCount, 0)
            model.setRangeProperties(value, model.extent, -buffer.historyLinesCount, model.maximum, model.valueIsAdjusting)
        } finally { buffer.unlock() }
    }

    override fun processMouseWheelEvent(event: MouseWheelEvent) {
        flushPendingScroll()
        invalidateHistoryAnchor()
        super.processMouseWheelEvent(event)
        onScrollInput?.invoke()
    }

    override fun processKeyEvent(event: KeyEvent) {
        flushPendingScroll()
        val origin = verticalScrollModel.value
        super.processKeyEvent(event)
        if (verticalScrollModel.value != origin) invalidateHistoryAnchor()
        onScrollInput?.invoke()
    }

    private var commandCopies: CommandCopyMenu? = null
    var onBranchHere: ((iondrive.nop.agent.ConversationClick) -> Unit)? = null
    private var copyMenuShown = false

    fun showCommandCopies(commands: TerminalCommands) {
        commandCopies = CommandCopyMenu(commands)
    }

    override fun processMouseEvent(event: MouseEvent) {
        flushPendingScroll()
        if ((commandCopies != null || onBranchHere != null) && (SwingUtilities.isRightMouseButton(event) || event.isPopupTrigger)) {
            if (event.id == MouseEvent.MOUSE_PRESSED) copyMenuShown = false
            if (event.isPopupTrigger || (event.id == MouseEvent.MOUSE_CLICKED && !copyMenuShown)) {
                if (!copyMenuShown) commandCopyPopup(event).show(this, event.x, event.y)
                copyMenuShown = true
            }
            event.consume()
            return
        }
        val origin = verticalScrollModel.value
        super.processMouseEvent(event)
        if (verticalScrollModel.value != origin) invalidateHistoryAnchor()
        onScrollInput?.invoke()
    }

    override fun processMouseMotionEvent(event: MouseEvent) {
        if (event.id == MouseEvent.MOUSE_DRAGGED) flushPendingScroll()
        if (commandCopies != null && event.modifiersEx and InputEvent.BUTTON3_DOWN_MASK != 0) {
            event.consume()
            return
        }
        val origin = verticalScrollModel.value
        super.processMouseMotionEvent(event)
        if (verticalScrollModel.value != origin) invalidateHistoryAnchor()
        if (event.id == MouseEvent.MOUSE_DRAGGED) onScrollInput?.invoke()
    }

    internal fun commandCopyPopup(event: MouseEvent): JPopupMenu {
        val row = myClientScrollOrigin + event.y / myCharSize.height.coerceAtLeast(1)
        val column = Math.floorDiv(event.x - insetX, myCharSize.width.coerceAtLeast(1))
        val buffer = terminalTextBuffer
        val link = if (column in 0 until buffer.width && row in -buffer.historyLinesCount until buffer.height) {
            buffer.lock()
            try { (buffer.getStyleAt(column, row) as? HyperlinkStyle)?.linkInfo }
            finally { buffer.unlock() }
        } else null
        val linkActions = link?.let { LinkInfoEx.getPopupMenuGroupProvider(it)?.getPopupMenuGroup(event) }.orEmpty()
        val provider = object : TerminalActionProvider {
            override fun getActions(): List<TerminalAction> = linkActions
            override fun getNextProvider(): TerminalActionProvider = this@NopTerminalPanel
            override fun setNextProvider(provider: TerminalActionProvider?) = Unit
        }
        return createPopupMenu(provider).apply {
            isLightWeightPopupEnabled = false
            commandCopies?.addTo(this, buffer, row, column, cursorRow())
            onBranchHere?.let { branch ->
                val click = run {
                    buffer.lock()
                    try {
                        val top = -buffer.historyLinesCount
                        iondrive.nop.agent.ConversationClick((top until buffer.height).map { buffer.getLine(it).text }, row - top)
                    } finally { buffer.unlock() }
                }
                insert(javax.swing.JMenuItem("Branch Here").apply { addActionListener { branch(click) } }, 0)
                insert(JPopupMenu.Separator(), 1)
            }
        }
    }

    /** Where a pasted image is kept. Null for the usual [dropsDir]. */
    var imageDir: java.nio.file.Path? = null

    /** Called while the panel is still being built, so the handler asks for the folder when it needs it. */
    override fun createCopyPasteHandler(): TerminalCopyPasteHandler =
        NopTerminalCopyPasteHandler { imageDir }

    /**
     * Substitutes a face that has the glyph whenever JetBrains Mono does not — see
     * [TerminalGlyphFallback]. JediTerm asks this once per grapheme cluster, on the way to drawing
     * it.
     */
    override fun getFontToDisplay(text: CharArray, start: Int, end: Int, style: TextStyle): Font =
        TerminalGlyphFallback.fontFor(super.getFontToDisplay(text, start, end, style), text, start, end)

    /**
     * JediTerm's own antialiasing, plus fractional metrics.
     *
     * Not about metrics so much as about *hinting*: OpenJDK's FreeType scaler loads glyphs
     * unhinted once fractional metrics are on, and hinting — stems snapped onto whole pixel
     * columns — is the whole of why the terminal read as a different, more "Linux" program than
     * the Compose-drawn code tabs beside it, which go through Skia and are not hinted. It does not
     * make the two rasterisers identical, but it takes the hard edge off the difference.
     *
     * A row cannot drift out of its cells from this: JediTerm splits a line into grapheme
     * clusters and draws each one at its own `column * cellWidth`, so no advance is ever summed
     * across a row. What the advance still has to do is fill the cell it was measured for —
     * JetBrains Mono's 0.6em is 9.0000354px at [NopTerminalSettings.FONT_SIZE] = 15, against the
     * 9px `charWidth` the grid is built from, so a glyph sits where its cell is. `NopTerminal
     * SettingsTest` fails if a change to that constant opens the two apart.
     */
    override fun setupAntialiasing(g: Graphics) {
        super.setupAntialiasing(g)
        (g as? Graphics2D)?.setRenderingHint(
            RenderingHints.KEY_FRACTIONALMETRICS,
            RenderingHints.VALUE_FRACTIONALMETRICS_ON,
        )
    }

    override fun setBlinkingPeriod(period: Int) {
        if (period >= NopTerminalSettings.IDLE_BLINKING_PERIOD_MS) {
            setDefaultCursorShape(CursorShape.STEADY_BLOCK)
            super.setBlinkingPeriod(period)
            repaint()
        } else {
            setDefaultCursorShape(CursorShape.BLINK_BLOCK)
            super.setBlinkingPeriod(period)
        }
    }

    /**
     * Set on an agent's terminal, whose user messages [paintComponent] then paints on
     * [NopTerminalSettings.userMessageBackground].
     */
    var userMessages: UserMessages? = null
    var codexReplyHighlights: CodexReplyHighlights? = null
    private val replyBufferRevision = AtomicInteger()
    private data class ReplyRows(
        val bufferRevision: Int, val messageRevision: Int, val origin: Int, val height: Int, val cursor: Int,
        val ranges: List<IntRange>,
    )
    private var replyRows: ReplyRows? = null

    /** The buffer row the cursor is on. The widget sets it, as the one holding the terminal. */
    var cursorRow: () -> Int = { Int.MIN_VALUE }

    override fun paintComponent(g: Graphics) {
        if (paintHeldFrame(g)) return
        val buffer = terminalTextBuffer
        buffer.lock()
        try {
            // The program can begin an update between the first check and acquiring the buffer.
            if (paintHeldFrame(g)) return
            flushPendingScroll()
            val frame = frameFor(g)
            if (frame == null) {
                discardCompletedFrame()
                paintTerminal(g)
            } else {
                val graphics = frame.image.createGraphics()
                try {
                    graphics.scale(frame.scaleX, frame.scaleY)
                    paintTerminal(graphics)
                } finally { graphics.dispose() }
                completedFrame = frame
                drawCompletedFrame(g, frame)
            }
            visibleAnchor = historyAnchor(myClientScrollOrigin)
        } finally {
            buffer.unlock()
        }
    }

    /** An expose must restore the completed pixels, including a clipped portion of a history table. */
    private fun paintHeldFrame(g: Graphics): Boolean {
        if (!synchronizedOutput.active && !finishingUpdate.get()) return false
        val frame = completedFrame
        // While nothing has cleared the buffer yet, paint it directly instead of blanking to the background.
        if (frame == null && rebuiltFrom == null) return false
        val graphics = g.create()
        try {
            graphics.color = settings.bg
            graphics.fillRect(0, 0, width, height)
            if (frame != null) drawCompletedFrame(graphics, frame)
        } finally { graphics.dispose() }
        repaintHeld.set(true)
        if (!synchronizedOutput.active && !finishingUpdate.get() && repaintHeld.getAndSet(false)) super.repaint()
        return true
    }

    private fun frameFor(g: Graphics): CompletedFrame? {
        val transform = (g as? Graphics2D)?.transform ?: return null
        val scaleX = hypot(transform.scaleX, transform.shearY)
        val scaleY = hypot(transform.shearX, transform.scaleY)
        val pixelWidth = ceil(width * scaleX).toInt()
        val pixelHeight = ceil(height * scaleY).toInt()
        if (pixelWidth <= 0 || pixelHeight <= 0 || pixelWidth.toLong() * pixelHeight > MAX_FRAME_PIXELS) return null
        val existing = completedFrame
        if (existing != null && existing.width == width && existing.height == height &&
            existing.scaleX == scaleX && existing.scaleY == scaleY) return existing
        existing?.image?.flush()
        return CompletedFrame(BufferedImage(pixelWidth, pixelHeight, BufferedImage.TYPE_INT_RGB), scaleX, scaleY, width, height)
    }

    private fun drawCompletedFrame(g: Graphics, frame: CompletedFrame) {
        val graphics = g.create()
        try {
            graphics.clipRect(0, 0, width, height)
            if (graphics is Graphics2D) {
                graphics.drawImage(frame.image, AffineTransform.getScaleInstance(1 / frame.scaleX, 1 / frame.scaleY), null)
            } else graphics.drawImage(frame.image, 0, 0, frame.width, frame.height, null)
        } finally { graphics.dispose() }
    }

    internal fun discardCompletedFrame() {
        completedFrame?.image?.flush()
        completedFrame = null
    }

    private fun paintTerminal(g: Graphics) {
        val graphics = g as? Graphics2D ?: run { super.paintComponent(g); return }
        val clip = graphics.clip
        val userFill = userMessages?.let(::UserRowFill)
        val replies = codexReplyHighlights?.let(::FinalReplyFill)
        val fill = if (userFill != null || replies != null) {
            { y: Int, height: Int, color: Color -> replies?.fill(y, height, color) ?: userFill?.fill(y, color) ?: color }
        } else null
        val wrapper = ContrastAdjustingGraphics2D(graphics, settings,
            fillColor = fill,
            paintClip = clip ?: Rectangle(0, 0, width, height))
        try { super.paintComponent(wrapper) } finally { graphics.clip = clip }
        replies?.paintAccent(graphics)
    }

    private inner class FinalReplyFill(private val highlights: CodexReplyHighlights) {
        private val background = settings.finalReplyBackground
        private val bands by lazy { finalReplyRows(highlights) }
        private val rowHeight get() = myCharSize.height

        fun fill(y: Int, height: Int, color: Color): Color? {
            if (rowHeight <= 0 || height != rowHeight || color != settings.bg) return null
            return background.takeIf { bands.any { y / rowHeight in it } }
        }

        fun paintAccent(graphics: Graphics2D) {
            if (rowHeight <= 0 || insetX <= 0 || bands.isEmpty()) return
            val brush = graphics.create()
            try {
                brush.color = settings.finalReplyAccent
                for (band in bands) brush.fillRect(0, band.first * rowHeight, minOf(3, insetX), band.count() * rowHeight)
            } finally {
                brush.dispose()
            }
        }
    }

    private fun finalReplyRows(highlights: CodexReplyHighlights): List<IntRange> {
        val buffer = terminalTextBuffer
        val origin = myClientScrollOrigin
        val height = buffer.height
        val cursor = cursorRow()
        val bufferRevision = replyBufferRevision.get()
        val messageRevision = highlights.revision
        val cached = replyRows
        if (cached != null && cached.bufferRevision == bufferRevision && cached.messageRevision == messageRevision &&
            cached.origin == origin && cached.height == height && cached.cursor == cursor) return cached.ranges
        val rows = UserMessages.rowsOf(buffer, settings.getDefaultStyle().background)
        val ranges = highlights.find(rows, origin, origin + height, cursor).map { (it.first - origin)..(it.last - origin) }
        replyRows = ReplyRows(bufferRevision, messageRevision, origin, height, cursor, ranges)
        return ranges
    }

    /**
     * Swaps the background of the user's messages, one paint's worth.
     *
     * Which rows those are is worked out at the first fill that could need it rather than before the
     * paint, because JediTerm moves the scroll origin on its way in when history grows under a view
     * scrolled back into it. Only the fill of the whole panel comes before that, and it is in the
     * terminal's own background; every fill after it is a run of cells, drawn with the buffer locked.
     */
    private inner class UserRowFill(private val messages: UserMessages) {
        private var rows: Array<Color?>? = null

        fun fill(y: Int, color: Color): Color {
            if (color == settings.bg || myCharSize.height <= 0) return color
            val replaced = (rows ?: userRows(messages).also { rows = it }).getOrNull(y / myCharSize.height)
            return if (color == replaced) settings.userMessageBackground else color
        }
    }

    /** For each row on screen, the background the CLI drew the user's message on it in, or null for a row without one. */
    private fun userRows(messages: UserMessages): Array<Color?> {
        val buffer = terminalTextBuffer
        buffer.lock()
        try {
            val rows = arrayOfNulls<Color>(buffer.height)
            val all = UserMessages.rowsOf(buffer, settings.getDefaultStyle().background)
            val origin = myClientScrollOrigin
            for (message in messages.find(all, origin, origin + rows.size, cursorRow())) {
                for (row in message) rows[row - origin] = all.background(row)?.let(::awtBackground)
            }
            return rows
        } finally {
            buffer.unlock()
        }
    }

    /** [color] as JediTerm paints it as a background. */
    private fun awtBackground(color: TerminalColor): Color {
        val c = if (color.isIndexed) settings.terminalColorPalette.getBackground(color) else color.toColor()
        return Color(c.red, c.green, c.blue)
    }

    override fun useAlternateScreenBuffer(enabled: Boolean) {
        super.useAlternateScreenBuffer(enabled)
        if (!enabled) {
            SwingUtilities.invokeLater {
                verticalScrollModel.value = 0
            }
        }
    }

    private companion object {
        /** Bound the optional completed-frame image to a 4K display. */
        const val MAX_FRAME_PIXELS = 8L * 1024 * 1024

        /** How often a held update checks whether its program has stopped writing. */
        const val EXPIRY_CHECK_MS = 250

        /** Quiet interval before an unbracketed full-viewport wipe reconciles its saved rows. */
        const val WIPE_SETTLE_MS = 250
    }
}

/**
 * A face for the characters the terminal font has no glyph for, instead of the empty box AWT draws
 * when a physical font is asked for one it doesn't have.
 *
 * Codex animates its composer background with `·✦✧` (`chat_composer/sparkle.rs`). JetBrains Mono
 * has the middle dot and neither star, so two frames in three would come out a hollow rectangle and
 * the animation read as boxes crawling behind the prompt rather than as anything twinkling. The same
 * gap swallows the braille spinners other CLIs use (U+2800..U+28FF) and most of Dingbats.
 *
 * The stand-in is AWT's *logical* monospace. A font from `Font.createFont` — which is what the
 * terminal runs on, see [NopTerminalSettings.getTerminalFont] — is a single physical face with no
 * fallback behind it; a logical family is a composite over the platform's whole fallback chain, so
 * it covers whatever turns up instead of a list of symbols guessed in advance.
 *
 * Substituting per cluster is safe because JediTerm positions each cluster at `column * cellWidth`
 * and centres one narrower than its cell, so a face with different metrics cannot walk the row off
 * the grid.
 */
internal object TerminalGlyphFallback {
    private val cache = ConcurrentHashMap<Long, Font>()

    /**
     * [font] if it can draw `text[start until end]`, otherwise a logical monospace of the same
     * size and style.
     */
    fun fontFor(font: Font, text: CharArray, start: Int, end: Int): Font {
        // Nearly every cluster on screen is one ASCII character, and the terminal font has all of
        // those — so answer those without touching the font's character map at all.
        var nonAscii = false
        for (i in start until end) {
            if (text[i].code >= 0x80) {
                nonAscii = true
                break
            }
        }
        if (!nonAscii || font.canDisplayUpTo(text, start, end) < 0) return font
        return cache.computeIfAbsent((font.style.toLong() shl 32) or font.size.toLong()) {
            Font(Font.MONOSPACED, font.style, font.size)
        }
    }
}

/**
 * Terminal copy/paste handler that intercepts paste when the clipboard holds an image or files.
 *
 * When an image is pasted into the terminal (e.g. via Ctrl+Shift+V or Shift+Insert), saves it as a
 * temporary PNG file and types the quoted file path with a trailing space into the prompt, matching
 * what [TerminalFileDrop] does when an image is dragged onto the terminal.
 *
 * Also handles dropped/copied file lists from the clipboard. If neither an image nor files are
 * present, delegates to [DefaultTerminalCopyPasteHandler] for standard text paste.
 */
internal class NopTerminalCopyPasteHandler(
    private val imageDir: () -> java.nio.file.Path? = { null },
) : DefaultTerminalCopyPasteHandler() {

    override fun getContents(useSystemSelectionClipboard: Boolean): String? {
        val clipboard = if (useSystemSelectionClipboard) {
            runCatching { Toolkit.getDefaultToolkit().systemSelection }.getOrNull()
                ?: Toolkit.getDefaultToolkit().systemClipboard
        } else {
            Toolkit.getDefaultToolkit().systemClipboard
        } ?: return null

        // 1. Image on the clipboard
        if (runCatching { clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor) }.getOrDefault(false)) {
            val image = runCatching { clipboard.getData(DataFlavor.imageFlavor) as? Image }.getOrNull()
            if (image != null) {
                val saved = saveImageToTemp(image, imageDir())
                if (saved != null) {
                    return quoteForPrompt(saved.toAbsolutePath().toString()) + " "
                }
            }
        }

        // 2. File list on the clipboard
        if (runCatching { clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor) }.getOrDefault(false)) {
            val files = runCatching {
                @Suppress("UNCHECKED_CAST")
                clipboard.getData(DataFlavor.javaFileListFlavor) as? List<File>
            }.getOrNull()
            if (!files.isNullOrEmpty()) {
                return files.joinToString(" ") { quoteForPrompt(it.absolutePath) } + " "
            }
        }

        // 3. Fall back to standard text
        return super.getContents(useSystemSelectionClipboard)
    }
}

/**
 * A delegating [Graphics2D] that intercepts text and line drawing in the terminal panel,
 * ensuring foreground text meets WCAG AA contrast (4.5:1) against the underlying cell background.
 *
 * Drawing colors are batched via [ensureBrush] so [delegate]'s color is only changed when the
 * target brush actually differs from what is active. In particular, text drawing calls do not
 * restore [currentColor] after each character cluster, allowing Java 2D's XRender pipeline to
 * batch glyph runs rather than flushing and rebinding pictures per character.
 *
 * [fillColor] may swap the colour a rectangle is filled with, given its top edge and height: JediTerm fills
 * each run of cells with its background before drawing the text over it, so this is where a row
 * can be given a background of nop's choosing. Text drawn on one is in the terminal's own colour:
 * whatever the program chose was chosen for the background it asked for.
 */
internal open class ContrastAdjustingGraphics2D(
    private val delegate: Graphics2D,
    private val settings: NopTerminalSettings,
    internal var currentBg: Color = settings.bg,
    internal var currentColor: Color = delegate.color ?: settings.fg,
    internal var adjustedColor: Color = TerminalContrast.cachedEnsureContrast(currentColor, currentBg),
    private val fillColor: ((y: Int, height: Int, color: Color) -> Color)? = null,
    paintClip: Shape? = null,
) : Graphics2D() {
    // Character drawing may replace its own clip, but must stay inside Swing's repaint region.
    private val paintBounds = paintClip?.let { delegate.transform.createTransformedShape(it) }
    private var currentPaintClip = paintClip

    init {
        if (paintClip != null) delegate.clip(paintClip)
    }

    private inline fun changeTransform(action: () -> Unit) {
        action()
        val bounds = paintBounds ?: return
        val transform = delegate.transform
        currentPaintClip = if (transform.determinant == 0.0) Rectangle()
            else transform.createInverse().createTransformedShape(bounds)
    }

    private var activeBrushColor: Color? = null

    /** Whether [currentBg] is one [fillColor] swapped in. */
    private var swappedBg = false

    private fun ensureBrush(color: Color) {
        if (activeBrushColor != color) {
            delegate.color = color
            activeBrushColor = color
        }
    }

    private fun updateAdjustedColor() {
        adjustedColor = TerminalContrast.cachedEnsureContrast(if (swappedBg) settings.fg else currentColor, currentBg)
    }

    override fun setColor(c: Color?) {
        if (c != null && c != currentColor) {
            currentColor = c
            updateAdjustedColor()
        }
    }

    override fun getColor(): Color = currentColor

    override fun fillRect(x: Int, y: Int, width: Int, height: Int) {
        val fill = fillColor?.invoke(y, height, currentColor) ?: currentColor
        val swapped = fill != currentColor && currentColor != settings.bg
        if (width > 0 && height > 0 && (currentBg != fill || swappedBg != swapped)) {
            currentBg = fill
            swappedBg = swapped
            updateAdjustedColor()
        }
        ensureBrush(fill)
        delegate.fillRect(x, y, width, height)
    }

    override fun drawChars(data: CharArray, offset: Int, length: Int, x: Int, y: Int) {
        ensureBrush(adjustedColor)
        delegate.drawChars(data, offset, length, x, y)
    }

    override fun drawString(str: String, x: Int, y: Int) {
        ensureBrush(adjustedColor)
        delegate.drawString(str, x, y)
    }

    override fun drawString(str: String, x: Float, y: Float) {
        ensureBrush(adjustedColor)
        delegate.drawString(str, x, y)
    }

    override fun drawString(iterator: AttributedCharacterIterator, x: Int, y: Int) {
        ensureBrush(adjustedColor)
        delegate.drawString(iterator, x, y)
    }

    override fun drawString(iterator: AttributedCharacterIterator, x: Float, y: Float) {
        ensureBrush(adjustedColor)
        delegate.drawString(iterator, x, y)
    }

    override fun drawGlyphVector(g: GlyphVector, x: Float, y: Float) {
        ensureBrush(adjustedColor)
        delegate.drawGlyphVector(g, x, y)
    }

    override fun drawLine(x1: Int, y1: Int, x2: Int, y2: Int) {
        ensureBrush(adjustedColor)
        delegate.drawLine(x1, y1, x2, y2)
    }

    override fun drawRect(x: Int, y: Int, width: Int, height: Int) {
        ensureBrush(adjustedColor)
        delegate.drawRect(x, y, width, height)
    }

    override fun create(): Graphics =
        ContrastAdjustingGraphics2D(delegate.create() as Graphics2D, settings, currentBg, currentColor, adjustedColor, fillColor, currentPaintClip)

    override fun create(x: Int, y: Int, width: Int, height: Int): Graphics {
        val child = delegate.create(x, y, width, height) as Graphics2D
        return ContrastAdjustingGraphics2D(
            child, settings, currentBg, currentColor, adjustedColor,
            fillColor?.let { fill -> { top: Int, height: Int, color: Color -> fill(top + y, height, color) } },
            if (paintBounds != null) child.clip else null,
        )
    }

    override fun translate(x: Int, y: Int) = changeTransform { delegate.translate(x, y) }
    override fun translate(tx: Double, ty: Double) = changeTransform { delegate.translate(tx, ty) }
    override fun rotate(theta: Double) = changeTransform { delegate.rotate(theta) }
    override fun rotate(theta: Double, x: Double, y: Double) = changeTransform { delegate.rotate(theta, x, y) }
    override fun scale(sx: Double, sy: Double) = changeTransform { delegate.scale(sx, sy) }
    override fun shear(shx: Double, shy: Double) = changeTransform { delegate.shear(shx, shy) }
    override fun transform(Tx: AffineTransform) = changeTransform { delegate.transform(Tx) }
    override fun setTransform(Tx: AffineTransform) = changeTransform { delegate.transform = Tx }
    override fun getTransform(): AffineTransform = delegate.transform
    override fun getPaint(): Paint = currentColor
    override fun setPaint(paint: Paint) {
        if (paint is Color && paint != currentColor) {
            currentColor = paint
            updateAdjustedColor()
        }
        delegate.paint = paint
        activeBrushColor = null
    }
    override fun getComposite(): Composite = delegate.composite
    override fun setBackground(color: Color) { delegate.background = color }
    override fun getBackground(): Color = delegate.background
    override fun getStroke(): Stroke = delegate.stroke
    override fun clip(s: Shape) = delegate.clip(s)
    override fun getFontRenderContext(): FontRenderContext = delegate.fontRenderContext
    override fun setPaintMode() = delegate.setPaintMode()
    override fun setXORMode(c1: Color) = delegate.setXORMode(c1)
    override fun getFont(): Font = delegate.font
    override fun setFont(font: Font) { delegate.font = font }
    override fun getFontMetrics(f: Font): FontMetrics = delegate.getFontMetrics(f)
    override fun getClipBounds(): Rectangle? = delegate.clipBounds
    override fun clipRect(x: Int, y: Int, width: Int, height: Int) = delegate.clipRect(x, y, width, height)
    override fun setClip(x: Int, y: Int, width: Int, height: Int) {
        delegate.setClip(x, y, width, height)
        currentPaintClip?.takeUnless { it.contains(x.toDouble(), y.toDouble(), width.toDouble(), height.toDouble()) }
            ?.let(delegate::clip)
    }
    override fun getClip(): Shape? = delegate.clip
    override fun setClip(clip: Shape?) {
        delegate.clip = clip ?: currentPaintClip
        if (clip != null) currentPaintClip?.takeUnless { it.contains(clip.bounds2D) }?.let(delegate::clip)
    }
    override fun copyArea(x: Int, y: Int, width: Int, height: Int, dx: Int, dy: Int) =
        delegate.copyArea(x, y, width, height, dx, dy)
    override fun clearRect(x: Int, y: Int, width: Int, height: Int) {
        val bg = background ?: settings.bg
        if (bg != currentBg || swappedBg) {
            currentBg = bg
            swappedBg = false
            updateAdjustedColor()
        }
        delegate.clearRect(x, y, width, height)
    }
    override fun drawRoundRect(x: Int, y: Int, width: Int, height: Int, arcWidth: Int, arcHeight: Int) {
        ensureBrush(adjustedColor)
        delegate.drawRoundRect(x, y, width, height, arcWidth, arcHeight)
    }
    override fun fillRoundRect(x: Int, y: Int, width: Int, height: Int, arcWidth: Int, arcHeight: Int) {
        ensureBrush(currentColor)
        delegate.fillRoundRect(x, y, width, height, arcWidth, arcHeight)
    }
    override fun drawOval(x: Int, y: Int, width: Int, height: Int) {
        ensureBrush(adjustedColor)
        delegate.drawOval(x, y, width, height)
    }
    override fun fillOval(x: Int, y: Int, width: Int, height: Int) {
        ensureBrush(currentColor)
        delegate.fillOval(x, y, width, height)
    }
    override fun drawArc(x: Int, y: Int, width: Int, height: Int, startAngle: Int, arcAngle: Int) {
        ensureBrush(adjustedColor)
        delegate.drawArc(x, y, width, height, startAngle, arcAngle)
    }
    override fun fillArc(x: Int, y: Int, width: Int, height: Int, startAngle: Int, arcAngle: Int) {
        ensureBrush(currentColor)
        delegate.fillArc(x, y, width, height, startAngle, arcAngle)
    }
    override fun drawPolyline(xPoints: IntArray, yPoints: IntArray, nPoints: Int) {
        ensureBrush(adjustedColor)
        delegate.drawPolyline(xPoints, yPoints, nPoints)
    }
    override fun drawPolygon(xPoints: IntArray, yPoints: IntArray, nPoints: Int) {
        ensureBrush(adjustedColor)
        delegate.drawPolygon(xPoints, yPoints, nPoints)
    }
    override fun fillPolygon(xPoints: IntArray, yPoints: IntArray, nPoints: Int) {
        ensureBrush(currentColor)
        delegate.fillPolygon(xPoints, yPoints, nPoints)
    }
    override fun drawBytes(data: ByteArray, offset: Int, length: Int, x: Int, y: Int) {
        ensureBrush(adjustedColor)
        delegate.drawBytes(data, offset, length, x, y)
    }
    override fun drawImage(img: Image, x: Int, y: Int, observer: ImageObserver?): Boolean =
        delegate.drawImage(img, x, y, observer)
    override fun drawImage(img: Image, x: Int, y: Int, width: Int, height: Int, observer: ImageObserver?): Boolean =
        delegate.drawImage(img, x, y, width, height, observer)
    override fun drawImage(img: Image, x: Int, y: Int, bgcolor: Color?, observer: ImageObserver?): Boolean =
        delegate.drawImage(img, x, y, bgcolor, observer)
    override fun drawImage(img: Image, x: Int, y: Int, width: Int, height: Int, bgcolor: Color?, observer: ImageObserver?): Boolean =
        delegate.drawImage(img, x, y, width, height, bgcolor, observer)
    override fun drawImage(img: Image, dx1: Int, dy1: Int, dx2: Int, dy2: Int, sx1: Int, sy1: Int, sx2: Int, sy2: Int, observer: ImageObserver?): Boolean =
        delegate.drawImage(img, dx1, dy1, dx2, dy2, sx1, sy1, sx2, sy2, observer)
    override fun drawImage(img: Image, dx1: Int, dy1: Int, dx2: Int, dy2: Int, sx1: Int, sy1: Int, sx2: Int, sy2: Int, bgcolor: Color?, observer: ImageObserver?): Boolean =
        delegate.drawImage(img, dx1, dy1, dx2, dy2, sx1, sy1, sx2, sy2, bgcolor, observer)
    override fun draw(s: Shape) {
        ensureBrush(adjustedColor)
        delegate.draw(s)
    }
    override fun drawImage(img: Image, xform: AffineTransform, obs: ImageObserver?): Boolean =
        delegate.drawImage(img, xform, obs)
    override fun drawImage(img: BufferedImage, op: BufferedImageOp?, x: Int, y: Int) =
        delegate.drawImage(img, op, x, y)
    override fun drawRenderedImage(img: RenderedImage, xform: AffineTransform) =
        delegate.drawRenderedImage(img, xform)
    override fun drawRenderableImage(img: RenderableImage, xform: AffineTransform) =
        delegate.drawRenderableImage(img, xform)
    override fun fill(s: Shape) {
        ensureBrush(currentColor)
        delegate.fill(s)
    }
    override fun hit(rect: Rectangle, s: Shape, onStroke: Boolean): Boolean =
        delegate.hit(rect, s, onStroke)
    override fun getDeviceConfiguration(): GraphicsConfiguration = delegate.deviceConfiguration
    override fun setComposite(comp: Composite) { delegate.composite = comp }
    override fun setStroke(s: Stroke) { delegate.stroke = s }
    override fun setRenderingHint(hintKey: RenderingHints.Key, hintValue: Any?) =
        delegate.setRenderingHint(hintKey, hintValue)
    override fun getRenderingHint(hintKey: RenderingHints.Key): Any? = delegate.getRenderingHint(hintKey)
    override fun setRenderingHints(hints: Map<*, *>) { delegate.setRenderingHints(hints) }
    override fun addRenderingHints(hints: Map<*, *>) { delegate.addRenderingHints(hints) }
    override fun getRenderingHints(): RenderingHints = delegate.renderingHints
    override fun dispose() = delegate.dispose()
}

/**
 * The terminal's scrollbar: a thin thumb in the terminal's own colours that paints only when the
 * buffer extends beyond the visible screen.
 *
 * It keeps a fixed width of [WIDTH_PX] down the right edge rather than resizing between 0 and 10px.
 * Toggling preferred width dynamically between 0 and 10px causes the terminal panel beside it to
 * lose and gain a column every time output runs off the top of the viewport, sending `SIGWINCH`
 * to the running process and triggering an infinite layout/redraw loop with TUIs like Antigravity.
 * When the buffer fits on screen, the gutter blends seamlessly into the terminal background; when
 * scrollable, the thumb appears.
 */
private class TerminalScrollBar(private val settings: NopTerminalSettings) : JScrollBar(VERTICAL) {

    var beforeScrollInput: (() -> Unit)? = null
    var afterScrollInput: (() -> Unit)? = null

    override fun processMouseEvent(event: MouseEvent) {
        beforeScrollInput?.invoke()
        super.processMouseEvent(event)
        afterScrollInput?.invoke()
    }

    override fun processMouseMotionEvent(event: MouseEvent) {
        if (event.id == MouseEvent.MOUSE_DRAGGED) beforeScrollInput?.invoke()
        super.processMouseMotionEvent(event)
        if (event.id == MouseEvent.MOUSE_DRAGGED) afterScrollInput?.invoke()
    }

    override fun processMouseWheelEvent(event: MouseWheelEvent) {
        beforeScrollInput?.invoke()
        super.processMouseWheelEvent(event)
        afterScrollInput?.invoke()
    }

    /** Whether the buffer currently extends past the visible screen. */
    var scrollable: Boolean = false
        private set

    init {
        isOpaque = false
        isFocusable = false
        setUI(TerminalScrollBarUI(settings))
        addAdjustmentListener { refresh() }
    }

    override fun getPreferredSize(): Dimension {
        val height = super.getPreferredSize().height
        return Dimension(WIDTH_PX, height)
    }

    /** Where the user's messages start, as rows from the top of the scrollback, out of [markedRows] rows in all. */
    var marks: List<Int> = emptyList()
        private set
    var markedRows: Int = 0
        private set

    fun setMarks(marks: List<Int>, rows: Int) {
        if (marks == this.marks && rows == markedRows) return
        this.marks = marks
        markedRows = rows
        repaint()
    }

    private fun refresh() {
        val model = model ?: return
        val needed = model.maximum - model.minimum > model.extent
        if (needed == scrollable) return
        scrollable = needed
        repaint()
    }

    private companion object {
        /** Slim, like an IDE's overlay scrollbars — it is a position indicator, not a control. */
        const val WIDTH_PX = 10
    }
}

/**
 * A flat scrollbar with no arrow buttons, painted from the terminal's live colours so it re-themes
 * with everything else when the user toggles light/dark.
 */
private class TerminalScrollBarUI(private val settings: NopTerminalSettings) : BasicScrollBarUI() {

    override fun createDecreaseButton(orientation: Int): JButton = hiddenButton()

    override fun createIncreaseButton(orientation: Int): JButton = hiddenButton()

    private fun hiddenButton(): JButton = JButton().apply {
        val none = Dimension(0, 0)
        preferredSize = none
        minimumSize = none
        maximumSize = none
        isFocusable = false
        border = null
    }

    override fun paintTrack(g: Graphics, c: JComponent, bounds: Rectangle) {
        g.color = settings.bg
        g.fillRect(bounds.x, bounds.y, bounds.width, bounds.height)
    }

    override fun paintThumb(g: Graphics, c: JComponent, bounds: Rectangle) {
        val bar = scrollbar as? TerminalScrollBar
        if (bar != null && !bar.scrollable) return
        if (bounds.isEmpty || !scrollbar.isEnabled) return
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = thumbColor()
            val inset = 2
            val width = bounds.width - inset * 2
            g2.fillRoundRect(bounds.x + inset, bounds.y + inset, width, bounds.height - inset * 2, width, width)
        } finally {
            g2.dispose()
        }
    }

    /**
     * The thumb, then a small square for each of the user's messages, over it so a message the view is
     * on still shows. The scrollbar spans the same rows the marks count, from the top of the scrollback
     * to the bottom of the screen, so a mark sits where the thumb would be to show its message.
     */
    override fun paint(g: Graphics, c: JComponent) {
        super.paint(g, c)
        val bar = scrollbar as? TerminalScrollBar ?: return
        if (!bar.scrollable || bar.marks.isEmpty() || bar.markedRows <= 0 || trackRect.isEmpty) return
        val g2 = g.create() as Graphics2D
        try {
            val size = trackRect.width - MARK_INSET * 2
            val fill = settings.userMessageBackground
            // A pale square needs an edge to show on a pale track; a dark one shows by itself.
            val edge = if (TerminalContrast.relativeLuminance(settings.bg) < 0.5) null else fill.darker()
            for (mark in bar.marks) {
                val centre = trackRect.y + (mark.toLong() * trackRect.height / bar.markedRows).toInt()
                val top = (centre - size / 2).coerceIn(trackRect.y, trackRect.y + trackRect.height - size)
                g2.color = fill
                g2.fillRect(trackRect.x + MARK_INSET, top, size, size)
                if (edge != null) {
                    g2.color = edge
                    g2.drawRect(trackRect.x + MARK_INSET, top, size - 1, size - 1)
                }
            }
        } finally {
            g2.dispose()
        }
    }

    /** The text colour, well faded: legible against either background without competing with output. */
    private fun thumbColor(): Color =
        Color(settings.fg.red, settings.fg.green, settings.fg.blue, if (isThumbRollover) 160 else 96)

    private companion object {
        /** The marks are squares as wide as the bar, less this much each side. */
        const val MARK_INSET = 1
    }
}
