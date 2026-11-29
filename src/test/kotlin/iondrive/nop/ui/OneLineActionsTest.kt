package iondrive.nop.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.awt.EventQueue

/** The session bar's actions in a window too narrow for them: one line, least-used first to go. */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
class OneLineActionsTest {

    /** Which of four 50dp-wide items show, and the strip's height, in a row [width] wide. */
    private fun layout(width: Int): Pair<List<Int>, Int> {
        val shown = sortedSetOf<Int>()
        var height = 0
        EventQueue.invokeAndWait {
            val scene = ImageComposeScene(width, 200, Density(1f)) {
                Row(Modifier.fillMaxWidth()) {
                    Box(Modifier.size(40.dp, 20.dp))
                    Box(Modifier.weight(1f))
                    Box(Modifier.onGloballyPositioned { height = it.size.height }) {
                        OneLineActions(spacing = 10.dp, dropOrder = listOf(0, 1, 2, 3)) {
                            for (i in 0 until 4) {
                                Box(
                                    Modifier.width(50.dp).height(20.dp)
                                        .onGloballyPositioned { if (it.boundsInRoot().width > 0f) shown += i },
                                )
                            }
                        }
                    }
                }
            }
            try { scene.render() } finally { scene.close() }
        }
        return shown.toList() to height
    }

    @Test
    fun `every action shows when there is room`() {
        assertEquals(listOf(0, 1, 2, 3) to 20, layout(400))
    }

    @Test
    fun `a narrow row drops actions in order and stays one line high`() {
        // 40 for the leading item leaves 130: room for two 50s and a gap.
        assertEquals(listOf(2, 3) to 20, layout(170))
        assertEquals(emptyList<Int>() to 0, layout(60))
    }
}
