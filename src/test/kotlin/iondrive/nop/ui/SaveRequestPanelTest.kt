package iondrive.nop.ui

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import iondrive.nop.agent.SaveRequests
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.junit.jupiter.api.io.TempDir
import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The prompt a private session's file is saved from: what its buttons do, and when they do nothing. */
class SaveRequestPanelTest {

    private class Panel(dir: Path, settleMs: Long) : AutoCloseable {
        val file: Path = Files.writeString(dir.toRealPath().resolve("plum.txt"), "ripe\n")
        val requests = SaveRequests()
        val request = run {
            requests.ask(file.toString(), "eaten\n".toByteArray(), 1)
            requests.waiting.single()
        }
        private var time = 0L

        // On the AWT thread, where Compose sends its own notifications: from another, the two can deadlock.
        private val scene = onEdt {
            ImageComposeScene(700, 400, Density(1f)) {
                IntUiTheme(isDark = false) { SaveRequestCard(requests, request, dir.toFile(), settleMs = settleMs) }
            }
        }

        fun settle() = repeat(10) {
            time += 16_000_000
            onEdt { scene.render(time) }
            Thread.sleep(5)
        }

        /** Clicks all the way down the column at [x], and so on the button there wherever the text above has put it. */
        fun clickDown(x: Float) {
            for (y in 30..150 step 10) {
                val at = Offset(x, y.toFloat())
                onEdt {
                    scene.sendPointerEvent(PointerEventType.Move, at)
                    scene.sendPointerEvent(PointerEventType.Press, at, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
                    scene.sendPointerEvent(PointerEventType.Release, at, buttons = PointerButtons(), button = PointerButton.Primary)
                }
            }
            settle()
        }

        fun clickUntilAnswered(x: Float) {
            val until = System.nanoTime() + 30_000_000_000
            while (requests.waiting.isNotEmpty()) {
                assertTrue(System.nanoTime() < until, "the button did nothing")
                clickDown(x)
            }
        }

        override fun close() = onEdt { scene.close() }

        private fun <T> onEdt(block: () -> T): T {
            var result: Result<T>? = null
            EventQueue.invokeAndWait { result = runCatching(block) }
            return result!!.getOrThrow()
        }
    }

    @Test
    fun `Save writes the file`(@TempDir dir: Path) = Panel(dir, settleMs = 0).use { panel ->
        panel.settle()
        assertEquals("ripe\n", Files.readString(panel.file))
        panel.clickUntilAnswered(SAVE_X)
        assertEquals("eaten\n", Files.readString(panel.file))
    }

    @Test
    fun `Don't save leaves it`(@TempDir dir: Path) = Panel(dir, settleMs = 0).use { panel ->
        panel.settle()
        panel.clickUntilAnswered(DECLINE_X)
        assertEquals("ripe\n", Files.readString(panel.file))
    }

    @Test
    fun `a click on its way when the prompt appears answers nothing`(@TempDir dir: Path) = Panel(dir, settleMs = 600_000).use { panel ->
        panel.settle()
        panel.clickDown(SAVE_X)
        panel.clickDown(DECLINE_X)
        assertEquals(1, panel.requests.waiting.size)
        assertEquals("ripe\n", Files.readString(panel.file))
    }

    private companion object {
        const val SAVE_X = 40f
        const val DECLINE_X = 150f
    }
}
