package iondrive.nop.ui

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import iondrive.nop.Settings
import iondrive.nop.agent.Account
import iondrive.nop.agent.AgentMessages
import iondrive.nop.agent.AgentSessions
import iondrive.nop.agent.Provider
import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Where the user says whether agents may message each other: the project's setting, and a tab's menu. */
class TabMessagesTest {
    @TempDir
    lateinit var config: Path
    private lateinit var originalRoot: Path

    @BeforeEach
    fun useOwnSettings() {
        originalRoot = Settings.configRoot
        Settings.configRoot = config
        AgentMessages.forgetAutoDeliver()
    }

    @AfterEach
    fun restoreSettings() {
        Settings.configRoot = originalRoot
        AgentMessages.forgetAutoDeliver()
    }

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    @Test
    fun `the project's setting says which project it is for, on or off`(@TempDir root: Path) {
        val project = root.resolve("orchid-shop").toFile()
        for (on in listOf(false, true)) {
            val texts = onEdt {
                AgentMessages.setAutoDeliver(project, on)
                val scene = ImageComposeScene(560, 170, Density(1f)) {
                    IntUiTheme(isDark = false) { TabMessagesSection(project) }
                }
                try {
                    scene.render(0L).close()
                    scene.render(16_000_000L).use { image ->
                        val shot = Files.createDirectories(Path.of("build/test-screenshots")).resolve("tab-messages-$on.png")
                        checkNotNull(image.encodeToData()).use { Files.write(shot, it.bytes) }
                    }
                    scene.semanticsOwners.flatMap { all(it.unmergedRootSemanticsNode) }
                        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }
                } finally {
                    scene.close()
                }
            }
            assertTrue("Messages between agents in the orchid-shop project" in texts, "$texts")
            assertTrue("Let agents in the orchid-shop project message each other" in texts, "$texts")
            assertTrue(texts.any { "Every other project has its own setting" in it }, "$texts")
        }
    }

    @Test
    fun `a tab's menu turns its messages on and off, starting from its project's setting`(@TempDir project: Path) {
        val state = AgentSessions()
        try {
            val tab = state.open(project.toFile(), Account("claude-alpha", Provider.Anthropic, "/homes/claude-alpha"))
            assertEquals("Allow messages to other agents", messagesMenuItem(tab)!!.label)
            onEdt { messagesMenuItem(tab)!!.onClick() }
            assertTrue(AgentMessages.maySend(tab))
            assertEquals("Stop messages to other agents", messagesMenuItem(tab)!!.label)
            onEdt { messagesMenuItem(tab)!!.onClick() }
            assertEquals("Allow messages to other agents", messagesMenuItem(tab)!!.label)

            onEdt { AgentMessages.setAutoDeliver(project.toFile(), true) }
            assertEquals("Stop messages to other agents", messagesMenuItem(tab)!!.label, "not chosen for, it follows the project")
        } finally {
            state.sessions.forEach { runCatching { Files.deleteIfExists(it.log.file) } }
            state.disposeAll()
        }
    }

    private fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)

    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        EventQueue.invokeAndWait { result = runCatching(block) }
        return result!!.getOrThrow()
    }
}
