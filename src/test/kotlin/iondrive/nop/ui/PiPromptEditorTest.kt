package iondrive.nop.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import iondrive.nop.agent.PiPrompt
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import java.awt.EventQueue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class PiPromptEditorTest {
    private fun SemanticsNode.tree(): Sequence<SemanticsNode> = sequenceOf(this) + children.asSequence().flatMap { it.tree() }

    @Test
    fun `prompt changes and restoring the default only take effect on Save`() {
        val initial = PiPrompt("Keep notes.")
        var saved = initial
        var cancelled = false
        EventQueue.invokeAndWait {
            val scene = ImageComposeScene(640, 450, Density(1f)) {
                IntUiTheme(isDark = false) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PiPromptEditor(
                            File("/work/orchard"), initial,
                            onSave = { saved = it }, onCancel = { cancelled = true },
                        )
                    }
                }
            }
            fun nodes(): Sequence<SemanticsNode> {
                scene.render().close()
                return scene.semanticsOwners.single().rootSemanticsNode.tree()
            }
            fun click(label: String) {
                val node = nodes().single {
                    it.config.getOrNull(SemanticsActions.OnClick) != null &&
                        it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { item -> item.text == label }
                }
                assertTrue(checkNotNull(node.config[SemanticsActions.OnClick].action).invoke())
            }
            try {
                val editor = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
                assertEquals(initial.text, editor.config[SemanticsProperties.EditableText].text)
                val text = "Review changes.\nReport issues."
                assertTrue(checkNotNull(editor.config[SemanticsActions.SetText].action).invoke(AnnotatedString(text)))
                click("Save")
                assertEquals(PiPrompt(text), saved)
                click("Replace Pi’s built-in prompt")
                click("Save")
                assertEquals(PiPrompt(text, replace = true), saved)
                click("Restore default")
                click("Cancel")
                assertTrue(cancelled)
                assertEquals(PiPrompt(text, replace = true), saved)
                click("Save")
                assertEquals(PiPrompt(), saved)
            } finally {
                scene.close()
            }
        }
    }
}
