package iondrive.nop.terminal

import com.jediterm.core.util.TermSize
import com.jediterm.terminal.ArrayTerminalDataStream
import com.jediterm.terminal.RequestOrigin
import com.jediterm.terminal.emulator.JediEmulator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.CardLayout
import java.awt.Color
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import javax.swing.JPanel
import javax.swing.SwingUtilities

/**
 * Antigravity's redraw, in the shape its CLI writes it on a resize: an in-place repaint of the
 * live region in one synchronized update, then the screen and scrollback erased OUTSIDE any
 * update, then the whole conversation printed again inside a second one.
 */
class AntigravityRedrawTest {

    private val conversation = (1..100).map { "Turn line $it | demo" }

    private fun redraw(lines: List<String>) =
        "\u001b[?2026h\u001b[?25l\r\u001b[3A\u001b[J> \u001b[?25h\u001b[?2026l" +
            "\u001b[?2026h\u001b[?25l\r\u001b[3A\u001b[J\u001b[?2026l" +
            "\u001b[2J\u001b[3J" +
            "\u001b[?2026h\u001b[H" + lines.joinToString("\r\n") + "\r\n> \u001b[?25h\u001b[?2026l"

    @Test
    fun `a reader scrolled into history stays on the same lines across an Antigravity redraw`() {
        withWidget { widget, panel ->
            lateinit var before: List<String>
            onEdt {
                panel.preserveScrollback = true; panel.synchronizedOutput.clearsStartUpdates = true
                feed(panel, conversation.joinToString("\r\n") + "\r\n> ")
                paint(panel)
            }
            onEdt {
                repeat(8) { wheel(panel, -1) }
                paint(panel)
                before = visibleLines(widget, panel)
                assertTrue(panel.verticalScrollModel.value < -15)
            }
            onEdt { feed(panel, redraw(conversation)) }
            // Let the event-thread work queued by the update's end run.
            onEdt { paint(panel) }
            onEdt {
                assertEquals(before, visibleLines(widget, panel), "the reader must stay on the same lines")
                assertTrue(widget.userScrolledUp)
                val all = allLines(widget)
                assertEquals(1, all.count { it == "Turn line 50 | demo" }, "history must not be duplicated")
            }
        }
    }

    @Test
    fun `a reader scrolled into history keeps their lines when a taller pane makes Antigravity redraw`() =
        resizedRedraw(TermSize(56, 16))

    @Test
    fun `a reader scrolled into history keeps their lines when a shorter pane makes Antigravity redraw`() =
        resizedRedraw(TermSize(56, 9))

    @Test
    fun `a reader scrolled into history keeps their lines when a narrower pane makes Antigravity redraw`() =
        resizedRedraw(TermSize(50, 12))

    /** A tab shown again in a pane of another size: the terminal is resized, and agy redraws. */
    private fun resizedRedraw(size: TermSize) {
        withWidget { widget, panel ->
            lateinit var before: List<String>
            onEdt {
                panel.preserveScrollback = true; panel.synchronizedOutput.clearsStartUpdates = true
                feed(panel, conversation.joinToString("\r\n") + "\r\n> ")
                paint(panel)
            }
            onEdt {
                repeat(8) { wheel(panel, -1) }
                paint(panel)
                before = visibleLines(widget, panel).filter { it.isNotBlank() }
            }
            onEdt {
                widget.terminal.resize(size, RequestOrigin.User)
                paint(panel)
            }
            onEdt { feed(panel, redraw(conversation)) }
            onEdt { paint(panel) }
            onEdt {
                val after = visibleLines(widget, panel).filter { it.isNotBlank() }
                // A shorter pane keeps the bottom of the view, as terminals do; either way every
                // line still shown is one the reader was reading, in the same order.
                val start = before.indexOf(after.first())
                assertTrue(start >= 0, "the reader must stay on the same lines; was $before, now $after")
                assertEquals(before.drop(start).take(after.size), after.take(before.size - start),
                    "the reader must stay on the same lines; was $before, now $after")
                assertTrue(widget.userScrolledUp, "the reader must still count as scrolled up")
                assertEquals(1, allLines(widget).count { it == "Turn line 50 | demo" }, "history must not be duplicated")
            }
        }
    }

    @Test
    fun `a tab shown again keeps its reader's place and paints what the buffer holds`() {
        withWidget { widget, panel ->
            val cards = JPanel(iondrive.nop.ui.TerminalCardLayout())
            lateinit var before: List<String>
            onEdt {
                cards.add(widget, "agy")
                cards.add(JPanel(), "other")
                cards.setSize(widget.preferredSize)
                (cards.layout as CardLayout).show(cards, "agy")
                cards.doLayout()
                panel.preserveScrollback = true; panel.synchronizedOutput.clearsStartUpdates = true
                feed(panel, conversation.joinToString("\r\n") + "\r\n> ")
                paint(panel)
            }
            onEdt {
                repeat(8) { wheel(panel, -1) }
                paint(panel)
                before = visibleLines(widget, panel)
            }
            onEdt { (cards.layout as CardLayout).show(cards, "other"); cards.doLayout() }
            // While the tab is hidden agy streams a reply, then prints the whole conversation again.
            val streamed = conversation + (1..20).map { "Reply line $it | demo" }
            onEdt {
                feed(panel, "\u001b[?2026h\r\u001b[J" + (1..20).joinToString("\r\n") { "Reply line $it | demo" } + "\r\n> \u001b[?2026l")
                feed(panel, redraw(streamed))
            }
            onEdt { (cards.layout as CardLayout).show(cards, "agy"); cards.doLayout() }
            onEdt {
                val shown = paint(panel)
                assertEquals(before, visibleLines(widget, panel), "the reader must stay on the same lines")
                panel.discardCompletedFrame()
                val fresh = paint(panel)
                assertTrue(pixels(shown).contentEquals(pixels(fresh)), "the tab must paint what the buffer holds, not a stale frame")
            }
        }
    }

    @Test
    fun `a reader at the bottom stays at the bottom across an Antigravity redraw`() {
        withWidget { widget, panel ->
            onEdt {
                panel.preserveScrollback = true; panel.synchronizedOutput.clearsStartUpdates = true
                feed(panel, conversation.joinToString("\r\n") + "\r\n> ")
                paint(panel)
            }
            onEdt { feed(panel, redraw(conversation)) }
            onEdt { paint(panel) }
            onEdt {
                assertEquals(0, panel.verticalScrollModel.value)
                assertTrue(visibleLines(widget, panel).any { it.startsWith("Turn line 100 ") })
            }
        }
    }

    private fun withWidget(block: (NopTerminalWidget, NopTerminalPanel) -> Unit) {
        lateinit var widget: NopTerminalWidget
        lateinit var panel: NopTerminalPanel
        onEdt {
            widget = NopTerminalWidget(56, 12, NopTerminalSettings(Color.WHITE, Color.BLACK, Color.BLUE)).apply {
                terminalPanel.setSize(terminalPanel.preferredSize)
            }
            panel = widget.terminalPanel as NopTerminalPanel
        }
        try {
            block(widget, panel)
        } finally {
            onEdt { widget.close() }
        }
    }

    private fun feed(panel: NopTerminalPanel, text: String) {
        val widget = SwingUtilities.getAncestorOfClass(NopTerminalWidget::class.java, panel) as NopTerminalWidget
        val emulator = JediEmulator(SynchronizedOutputStream(ArrayTerminalDataStream(text.toCharArray()), panel.synchronizedOutput), widget.terminal)
        while (emulator.hasNext()) emulator.next()
    }

    private fun allLines(widget: NopTerminalWidget): List<String> {
        val buffer = widget.terminalTextBuffer
        return (-buffer.historyLinesCount until buffer.height).map { buffer.getLine(it).text.trimEnd() }
    }

    private fun visibleLines(widget: NopTerminalWidget, panel: NopTerminalPanel): List<String> {
        val buffer = widget.terminalTextBuffer
        val origin = panel.verticalScrollModel.value
        return (origin until origin + buffer.height).map { buffer.getLine(it).text.trimEnd() }
    }

    private fun paint(panel: NopTerminalPanel): BufferedImage {
        val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_RGB)
        image.createGraphics().let { try { panel.paintComponent(it) } finally { it.dispose() } }
        return image
    }

    private fun pixels(image: BufferedImage) = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)

    private fun wheel(panel: NopTerminalPanel, rotation: Int) {
        panel.dispatchEvent(MouseWheelEvent(panel, MouseWheelEvent.MOUSE_WHEEL, System.currentTimeMillis(),
            0, 20, 20, 0, false, MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, rotation))
    }

    private fun onEdt(action: () -> Unit) = SwingUtilities.invokeAndWait(action)
}
