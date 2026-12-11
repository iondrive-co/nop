package iondrive.nop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.jewel.foundation.theme.JewelTheme

private val LINE_NUMBER_FONT_SIZE = 12.sp
private val LINE_NUMBER_PAD_START = 8.dp
private val LINE_NUMBER_PAD_END = 6.dp

/**
 * The 1-based line number to show beside each visual line in [firstVisual]..[lastVisual], or 0 for
 * a visual line that continues a soft-wrapped line and so gets no number. [visualStart] gives the
 * text offset a visual line starts at; [starts] are the logical line starts ([lineStartOffsets]).
 */
internal fun lineNumbersForVisualLines(
    firstVisual: Int,
    lastVisual: Int,
    starts: IntArray,
    visualStart: (Int) -> Int,
): IntArray = IntArray((lastVisual - firstVisual + 1).coerceAtLeast(0)) { i ->
    val offset = visualStart(firstVisual + i)
    val logical = logicalLineForOffset(starts, offset)
    if (starts[logical] == offset) logical + 1 else 0
}

/**
 * Line numbers in a column to the left of a file's text, right-aligned and sized to the file's
 * last line number. The caret's line is drawn brighter. Aligned to the text the way [BlameGutter]
 * is: it shares the editor's [layout] and [scrollState], and numbers only the first visual line of
 * a soft-wrapped line.
 */
@Composable
fun LineNumberGutter(
    layout: TextLayoutResult?,
    scrollState: ScrollState,
    text: String,
    caretOffset: Int,
    modifier: Modifier = Modifier,
) {
    val isDark = JewelTheme.isDark
    val numberColor = if (isDark) Color(0xFF606570) else Color(0xFFAEB3C2)
    val caretColor = if (isDark) Color(0xFFA1A3AB) else Color(0xFF5B5F6A)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val starts = remember(text) { lineStartOffsets(text) }
    val style = remember(numberColor) {
        TextStyle(fontFamily = NopFonts.Mono, fontSize = LINE_NUMBER_FONT_SIZE, color = numberColor)
    }
    val digits = starts.size.toString().length.coerceAtLeast(2)
    val digitWidth = remember(measurer, style, density) {
        with(density) { (measurer.measure("0".repeat(10), style).size.width / 10f).toDp() }
    }
    val caretLine = logicalLineForOffset(starts, caretOffset.coerceIn(0, text.length)) + 1

    Canvas(
        modifier = modifier
            .width(LINE_NUMBER_PAD_START + digitWidth * digits + LINE_NUMBER_PAD_END)
            .fillMaxHeight()
            .clipToBounds(),
    ) {
        val tl = layout ?: return@Canvas
        if (tl.lineCount == 0) return@Canvas
        val scroll = scrollState.value.toFloat()
        val first = tl.getLineForVerticalPosition(scroll)
        val last = tl.getLineForVerticalPosition(scroll + size.height)
        val textLen = tl.layoutInput.text.length
        val numbers = lineNumbersForVisualLines(first, last, starts) { tl.getLineStart(it).coerceAtMost(textLen) }
        val right = size.width - LINE_NUMBER_PAD_END.toPx()
        for (i in numbers.indices) {
            val number = numbers[i]
            if (number == 0) continue
            val vline = first + i
            val measured = measurer.measure(
                number.toString(),
                style = if (number == caretLine) style.copy(color = caretColor) else style,
            )
            // Sit on the text's baseline, not its line top: the numbers are a size smaller.
            val y = tl.getLineBaseline(vline) - scroll - measured.firstBaseline
            drawText(measured, topLeft = Offset(right - measured.size.width, y))
        }
    }
}
