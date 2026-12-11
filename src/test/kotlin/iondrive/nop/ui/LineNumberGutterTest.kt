package iondrive.nop.ui

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test

class LineNumberGutterTest {
    private val text = "class A {\n    void aVeryLongMethodNameThatWraps() {}\n}\n"
    private val starts = lineStartOffsets(text)

    @Test
    fun `numbers each line when nothing wraps`() {
        val visualStarts = starts
        assertArrayEquals(intArrayOf(1, 2, 3, 4), lineNumbersForVisualLines(0, 3, starts) { visualStarts[it] })
    }

    @Test
    fun `leaves the rows a wrapped line continues onto blank`() {
        // Line 2 wraps onto a second visual row starting partway through it.
        val visualStarts = intArrayOf(starts[0], starts[1], starts[1] + 20, starts[2], starts[3])
        assertArrayEquals(intArrayOf(1, 2, 0, 3, 4), lineNumbersForVisualLines(0, 4, starts) { visualStarts[it] })
    }

    @Test
    fun `numbers only the visible rows`() {
        val visualStarts = intArrayOf(starts[0], starts[1], starts[1] + 20, starts[2], starts[3])
        assertArrayEquals(intArrayOf(0, 3), lineNumbersForVisualLines(2, 3, starts) { visualStarts[it] })
    }
}
