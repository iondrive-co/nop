package iondrive.nop.terminal

import com.jediterm.terminal.ArrayTerminalDataStream
import com.jediterm.terminal.emulator.JediEmulator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.Color
import java.awt.image.BufferedImage

class CodexReplyHighlightsTest {
    @Test
    fun `a wrapped markdown reply is matched within the viewport`() {
        val highlights = CodexReplyHighlights()
        highlights.record("I’ll compare the samples.", final = false)
        highlights.record("The **last sample** passed.\n\n- See [the report](report.md).\n- Run `check samples`.", final = true)
        val rows = rows(
            "• I’ll compare the samples.",
            "• Ran check samples",
            "• The last sample",
            "  passed.",
            "",
            "  • See the report.",
            "  • Run check samples.",
            "",
            "  Worked for 4s",
            "› Checking the next sample.",
        )
        assertEquals(listOf(2..6), highlights.find(rows, 0, rows.bottom, 9))
        assertEquals(listOf(4..6), highlights.find(rows, 4, 7, 9))
    }

    @Test
    fun `progress or unrelated output with similar text gets no highlight`() {
        val highlights = CodexReplyHighlights()
        highlights.record("Complete.", final = true)
        highlights.record("Complete. The next pass is running.", final = false)
        highlights.record("Ready.", final = true)
        highlights.record("Ready.", final = false)
        val rows = rows("› Complete.", "• Ready.", "• Complete.", "  The next pass is running.", "• Complete.")
        assertEquals(listOf(4..4), highlights.find(rows, 0, rows.bottom, 9))
    }

    @Test
    fun `headings lists and rendered link destinations remain part of the reply`() {
        val highlights = CodexReplyHighlights()
        highlights.record("## Measurements\n\n1. See [the readings](docs/readings.md).\n\n```sh\nshow readings\n```", final = true)
        val rows = rows("• ## Measurements", "", "  1. See the readings (docs/readings.md).", "", "  show readings", "› Next")
        assertEquals(listOf(0..4), highlights.find(rows, 0, rows.bottom, 5))
    }

    @Test
    fun `the terminal paints the reply in place and keeps surrounding output on its usual background`() {
        val settings = NopTerminalSettings(Color.WHITE, Color.BLACK, Color.BLUE)
        val widget = NopTerminalWidget(60, 10, settings)
        val panel = widget.terminalPanel as NopTerminalPanel
        panel.codexReplyHighlights = CodexReplyHighlights().apply { record("The sample passed.", final = true) }
        val output = "• I’ll check.\r\n• The sample\r\n  passed.\r\n› Check the next one.\r\n"
        val emulator = JediEmulator(ArrayTerminalDataStream(output.toCharArray()), widget.terminal)
        while (emulator.hasNext()) emulator.next()
        panel.setSize(60 * 9, 10 * 21)
        val image = BufferedImage(panel.width, panel.height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try { panel.paintComponent(graphics) } finally { graphics.dispose(); panel.dispose() }
        val height = panel.pixelHeight / 10
        val column = panel.pixelWidth - 15
        fun background(row: Int) = Color(image.getRGB(column, row * height + height / 2))
        assertEquals(Color.WHITE, background(0))
        assertEquals(settings.finalReplyBackground, background(1))
        assertEquals(settings.finalReplyBackground, background(2))
        assertEquals(Color.WHITE, background(3))
    }

    private fun rows(vararg lines: String) = object : UserMessages.Rows {
        override val top = 0
        override val bottom = lines.size
        override fun background(row: Int) = null
        override fun text(row: Int) = lines[row]
    }
}
