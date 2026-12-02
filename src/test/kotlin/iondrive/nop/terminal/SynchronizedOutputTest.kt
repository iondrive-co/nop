package iondrive.nop.terminal

import com.jediterm.terminal.ArrayTerminalDataStream
import com.jediterm.terminal.TtyBasedArrayDataStream
import com.jediterm.terminal.TtyConnector
import com.jediterm.terminal.emulator.JediEmulator
import com.jediterm.terminal.ui.TerminalPanel
import com.jediterm.terminal.util.CharUtils
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.event.HierarchyEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities

class SynchronizedOutputTest {
    @Test
    fun `a replayed erase does not postpone painting the first live output`() {
        val output = SynchronizedOutput().apply { clearsStartUpdates = true }
        output.replay(true)
        output.eraseInDisplay(2)
        assertTrue(output.active)
        output.replay(false)
        assertFalse(output.active)
        output.eraseInDisplay(0)
        assertTrue(output.active, "live erases still hold painting until the redraw finishes")
    }

    @Test
    fun `a growing conversation redraw keeps the same table rows visible`() = growingRedraw(false, 1)

    @Test
    fun `Antigravity erases before its frame without clearing the visible table`() = growingRedraw(true, 1)

    @Test
    fun `queued Antigravity redraws keep the visible table until scrolling is restored`() = growingRedraw(true, 4)

    private fun growingRedraw(clearBeforeFrame: Boolean, redraws: Int) {
        val conversation = (1..120).joinToString("\r\n") { "Table row $it | Example | Value" } + "\r\nCurrent prompt"
        lateinit var widget: NopTerminalWidget
        lateinit var panel: NopTerminalPanel
        lateinit var before: List<String>
        lateinit var beforePixels: IntArray
        fun visible(): List<String> {
            val buffer = widget.terminalTextBuffer
            val origin = panel.verticalScrollModel.value
            return (origin until origin + buffer.height).map { buffer.getLine(it).text }
        }
        onEdt {
            widget = widget()
            panel = widget.terminalPanel as NopTerminalPanel
            panel.synchronizedOutput.clearsStartUpdates = clearBeforeFrame
            feed(panel, conversation)
            paint(panel)
        }
        try {
            onEdt {
                repeat(10) { wheel(panel, -1) }
                beforePixels = pixels(paint(panel))
                before = visible()
            }
            onEdt {
                repeat(redraws) { redraw ->
                    val clear = "\u001b[2J\u001b[3J\u001b[H"
                    feed(panel, if (clearBeforeFrame) clear else "\u001b[?2026h$clear")
                    assertArrayEquals(beforePixels, pixels(paint(panel)), "erases must preserve the last visible table")
                    feed(panel, (if (clearBeforeFrame) "\u001b[?2026h" else "") + conversation +
                        (1..15 * (redraw + 1)).joinToString("") { "\r\nNew result $it" } + "\u001b[?2026l")
                    assertArrayEquals(beforePixels, pixels(paint(panel)), "painting must wait for scroll restoration on the EDT")
                }
            }
            onEdt {
                assertArrayEquals(beforePixels, pixels(paint(panel)), "the completed redraw must display the same table")
                assertEquals(before, visible(), "new text below the table must not move the reader past its rows")
                assertTrue(widget.userScrolledUp)
            }
        } finally { onEdt { widget.close() } }
    }

    @Test
    fun `ordinary erases are immediate and Antigravity erases expire if no frame follows`() {
        var now = 0L
        val output = SynchronizedOutput(clock = { now })
        var captures = 0
        output.beforeScreenClear = { captures++ }
        fun erase(control: String) {
            val stream = SynchronizedOutputStream(ArrayTerminalDataStream(control.toCharArray()), output)
            assertEquals(control, buildString { while (!stream.isEmpty) append(stream.char) })
        }
        erase("\u001b[2J")
        assertFalse(output.active)
        assertEquals(0, captures)
        output.clearsStartUpdates = true
        erase("\u001b[2J")
        assertTrue(output.active)
        assertEquals(1, captures)
        output.begin()
        output.end()
        assertFalse(output.active, "the program's frame end also releases the preceding erase")
        erase("\u001b[J")
        assertTrue(output.active)
        now += 2_001
        output.expire()
        assertFalse(output.active, "a missing native frame must not hold the terminal forever")
    }

    @Test
    fun `screenClearsStartUpdates holds full erases while leaving partial erases immediate`() {
        var now = 0L
        val output = SynchronizedOutput(clock = { now })
        var captures = 0
        output.beforeScreenClear = { captures++ }
        output.screenClearsStartUpdates = true
        fun erase(control: String) {
            val stream = SynchronizedOutputStream(ArrayTerminalDataStream(control.toCharArray()), output)
            assertEquals(control, buildString { while (!stream.isEmpty) append(stream.char) })
        }
        erase("\u001b[J")
        assertFalse(output.active, "composer tail erases must not hold ordinary typing")
        assertEquals(0, captures)
        erase("\u001b[2J\u001b[3J")
        assertTrue(output.active, "full screen and scrollback clear must hold before the synchronized frame begins")
        assertEquals(2, captures)
        output.begin()
        output.end()
        assertFalse(output.active)
    }

    @Test
    fun `a clear before a synchronized reprint preserves the completed frame and a fresh panel paints existing text`() {
        lateinit var widget: NopTerminalWidget
        lateinit var panel: NopTerminalPanel
        lateinit var before: IntArray
        onEdt {
            widget = widget()
            panel = widget.terminalPanel as NopTerminalPanel
            panel.synchronizedOutput.screenClearsStartUpdates = true
            feed(panel, "Visible conversation row\r\nCurrent prompt\u001b[?25l")
            before = pixels(paint(panel))
            val hidden = HierarchyEvent(panel, HierarchyEvent.HIERARCHY_CHANGED, panel, panel, HierarchyEvent.SHOWING_CHANGED.toLong())
            panel.hierarchyListeners.forEach { it.hierarchyChanged(hidden) }
            feed(panel, "\u001b[H\u001b[2J\u001b[3J\u001b[H")
            assertArrayEquals(before, pixels(paint(panel)), "erasing before 2026h must keep the completed frame even after hiding")
            feed(panel, "\u001b[?2026hRebuilt row\r\nUpdated prompt")
            assertArrayEquals(before, pixels(paint(panel)), "the reprint must keep the completed frame until finished")
            feed(panel, "\u001b[?2026l")
        }
        try {
            onEdt {
                assertFalse(before.contentEquals(pixels(paint(panel))), "the finished reprint paints the updated screen")
            }
            lateinit var fresh: NopTerminalWidget
            onEdt {
                fresh = widget()
                val freshPanel = fresh.terminalPanel as NopTerminalPanel
                feed(freshPanel, "Initial screen\u001b[?25l\u001b[?2026h")
                val painted = pixels(paint(freshPanel))
                assertTrue(painted.any { it != Color.WHITE.rgb },
                    "an uncached non-clearing synchronized update must draw existing text rather than blank white")
                feed(freshPanel, "\u001b[?2026l")
            }
            onEdt { fresh.close() }
        } finally { onEdt { widget.close() } }
    }

    @Test
    fun `programs can negotiate synchronized redraws and query their current mode`() {
        val output = SynchronizedOutput()
        val reports = mutableListOf<String>()
        val query = "\u001b[?2026\$p"
        val text = query + "\u001b[?2026h" + query + "reply" + "\u001b[?2026l" + query + "!"
        val stream = SynchronizedOutputStream(ArrayTerminalDataStream(text.toCharArray()), output, reports::add)
        val visible = buildString { while (!stream.isEmpty) append(stream.char) }

        assertEquals("reply!", visible, "negotiation and mode controls must not appear as message text")
        assertEquals(listOf("\u001b[?2026;2\$y", "\u001b[?2026;1\$y", "\u001b[?2026;2\$y"), reports)
        assertFalse(output.active)

        output.replay(true)
        assertEquals(2, output.modeStatus(), "holding restoration is independent of the program's requested mode")
    }

    @Test
    fun `a handed-over terminal stays hidden through recorded redraw boundaries`() {
        val output = SynchronizedOutput()
        output.replay(true)
        repeat(3) {
            output.begin()
            output.end()
            assertTrue(output.active, "recorded frames must not reveal the unfinished restoration")
        }
        output.replay(false)
        assertFalse(output.active)
        output.replay(true)
        output.begin()
        output.replay(false)
        assertTrue(output.active, "a live frame that spans the handover keeps painting suspended")
        output.end()
        assertFalse(output.active)
    }

    @Test
    fun `an update whose program stops writing expires so the terminal is painted again`() {
        var now = 0L
        val changes = mutableListOf<Boolean>()
        val output = SynchronizedOutput(changes::add) { now }
        output.begin()
        repeat(5) {
            now += 1_000
            output.touch()
            output.expire()
            assertTrue(output.active, "a long redraw continues while output arrives")
        }
        assertEquals(5_000, output.age)
        now += 2_001
        output.expire()
        assertFalse(output.active)
        output.end()
        assertEquals(listOf(true, false), changes)

        output.begin()
        repeat(29) {
            now += 1_000
            output.touch()
            output.expire()
        }
        assertTrue(output.active)
        now += 1_000
        output.touch()
        output.expire()
        assertFalse(output.active, "output that never finishes its update is shown after all")
    }

    @Test
    fun `reset is observed only after the final screen is emulated even with one character reads`() = onEdt {
        for (chunk in listOf(1, 7, 1_024)) {
            val widget = widget()
            try {
                var completed = false
                val output = SynchronizedOutput(changed = { active ->
                    if (!active) {
                        completed = true
                        assertTrue(screen(widget).contains("Final prompt"))
                        assertTrue(widget.terminalTextBuffer.historyLinesCount > 150)
                    }
                })
                val text = "\u001b[?2026h" + (1..200).joinToString("") { "History row $it 雨\r\n" } +
                    "Final prompt\u001b[?2026l"
                var offset = 0
                val connector = object : TtyConnector {
                    override fun read(buf: CharArray, start: Int, length: Int): Int {
                        if (offset == text.length) return -1
                        val size = minOf(length, chunk, text.length - offset)
                        text.toCharArray(buf, start, offset, offset + size)
                        offset += size
                        return size
                    }
                    override fun write(bytes: ByteArray) = Unit
                    override fun write(text: String) = Unit
                    override fun isConnected() = offset < text.length
                    override fun waitFor() = 0
                    override fun ready() = true
                    override fun getName() = "synchronized-output"
                    override fun close() = Unit
                }
                val emulator = JediEmulator(SynchronizedOutputStream(TtyBasedArrayDataStream(connector), output), widget.terminal)
                while (emulator.hasNext()) emulator.next()
                assertTrue(completed)
                assertFalse(output.active)
                assertEquals("History row 1 雨", widget.terminalTextBuffer.getLine(-widget.terminalTextBuffer.historyLinesCount)
                    .text.replace(CharUtils.DWC.toString(), ""))
            } finally { widget.close() }
        }
    }

    @Test
    fun `mode text in titles and string controls does not hide the terminal`() {
        val output = SynchronizedOutput()
        val replies = mutableListOf<String>()
        for (text in listOf("\u001b]2;example \u001b[?2026h\u0007", "\u001bPexample \u001b[?2026h\u001b\\",
            "\u001b]2;example \u001b[?2026\$p\u0007", "\u001bPexample \u001b[?2026\$p\u001b\\")) {
            val stream = SynchronizedOutputStream(ArrayTerminalDataStream(text.toCharArray()), output, replies::add)
            repeat(text.length) { stream.char }
            assertFalse(output.active)
        }
        assertTrue(replies.isEmpty(), "a query quoted inside a string control is not a request")
        val begin = "\u001b[?25;2026h"
        val stream = SynchronizedOutputStream(ArrayTerminalDataStream(begin.toCharArray()), output)
        while (!stream.isEmpty) stream.char
        assertTrue(output.active)
    }

    @Test
    fun `a long redraw leaves the last finished frame on screen until it is complete`() {
        lateinit var widget: NopTerminalWidget
        lateinit var panel: NopTerminalPanel
        lateinit var before: IntArray
        onEdt {
            widget = widget()
            panel = widget.terminalPanel as NopTerminalPanel
            feed(panel, "Previous screen\u001b[?25l")
            before = pixels(paint(panel))
            assertTrue(repaintDue(panel), "ordinary output is painted on the next tick")
            feed(panel, "\u001b[?2026h\u001b[3J\u001b[2J\u001b[H" + (1..300).joinToString("") { "Example reply $it\r\n" } +
                "Current prompt")
            assertFalse(repaintDue(panel), "nothing is painted while the redraw is in progress, not even output from before it")
            assertArrayEquals(before, pixels(paint(panel)), "an immediate expose must keep the completed frame")
        }
        try {
            Thread.sleep(150)
            onEdt {
                assertArrayEquals(before, pixels(paint(panel)),
                    "a paint Swing asks for during a long redraw must keep the completed frame")
                feed(panel, "\u001b[?2026l")
                assertArrayEquals(before, pixels(paint(panel)), "the completed frame waits for EDT scroll restoration")
            }
            onEdt {
                assertFalse(before.contentEquals(pixels(paint(panel))), "the finished redraw becomes visible after scroll restoration")
                val buffer = widget.terminalTextBuffer
                assertEquals(0, panel.verticalScrollModel.value)
                assertTrue(screen(widget).contains("Current prompt"))
                assertEquals("Example reply 1", buffer.getLine(-buffer.historyLinesCount).text.trimEnd())
            }
        } finally { onEdt { widget.close() } }
    }

    @Test
    fun `a reader scrolled up stays as far above the bottom when the conversation is printed again`() {
        val conversation = (1..300).joinToString("") { "Example reply $it\r\n" } + "Current prompt"
        lateinit var widget: NopTerminalWidget
        lateinit var panel: NopTerminalPanel
        var before = 0
        var reading = ""
        onEdt {
            widget = widget()
            panel = widget.terminalPanel as NopTerminalPanel
            feed(panel, conversation)
            paint(panel)
        }
        // After the scroll to the bottom a new terminal queues for itself.
        onEdt {
            repeat(10) { wheel(panel, -1) }
            paint(panel)
            before = panel.verticalScrollModel.value
            reading = widget.terminalTextBuffer.getLine(before).text
        }
        try {
            assertTrue(before < -20 && before > -widget.terminalTextBuffer.historyLinesCount)
            onEdt { feed(panel, "\u001b[?2026h\u001b[3J\u001b[2J\u001b[H" + conversation + "\u001b[?2026l") }
            onEdt {
                assertEquals(before, panel.verticalScrollModel.value, "not thrown to the top of the reprinted scrollback")
                assertEquals(reading, widget.terminalTextBuffer.getLine(panel.verticalScrollModel.value).text)
                assertTrue(widget.userScrolledUp)
            }
        } finally { onEdt { widget.close() } }
    }

    private fun feed(panel: NopTerminalPanel, text: String) {
        val widget = SwingUtilities.getAncestorOfClass(NopTerminalWidget::class.java, panel) as NopTerminalWidget
        val emulator = JediEmulator(SynchronizedOutputStream(ArrayTerminalDataStream(text.toCharArray()), panel.synchronizedOutput), widget.terminal)
        while (emulator.hasNext()) emulator.next()
    }

    private fun paint(panel: NopTerminalPanel): BufferedImage {
        val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().let { try { panel.paintComponent(it) } finally { it.dispose() } }
        return image
    }

    private fun wheel(panel: NopTerminalPanel, rotation: Int) {
        panel.dispatchEvent(MouseWheelEvent(panel, MouseWheelEvent.MOUSE_WHEEL, System.currentTimeMillis(),
            0, 20, 20, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, rotation))
    }

    /** Whether JediTerm's timer will paint the terminal on its next tick. */
    private fun repaintDue(panel: TerminalPanel): Boolean =
        (TerminalPanel::class.java.getDeclaredField("needRepaint").apply { isAccessible = true }.get(panel) as AtomicBoolean).get()

    private fun widget() = NopTerminalWidget(48, 12, NopTerminalSettings(Color.WHITE, Color.BLACK, Color.BLUE)).apply {
        terminalPanel.setSize(terminalPanel.preferredSize)
    }
    private fun pixels(image: BufferedImage) = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
    private fun screen(widget: NopTerminalWidget) = (0 until widget.terminalTextBuffer.height)
        .joinToString("\n") { widget.terminalTextBuffer.getLine(it).text }
    private fun onEdt(action: () -> Unit) = SwingUtilities.invokeAndWait(action)
}
