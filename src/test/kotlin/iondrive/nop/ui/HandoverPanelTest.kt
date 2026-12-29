package iondrive.nop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import iondrive.nop.agent.Account
import iondrive.nop.agent.DEFAULT_CHOICE
import iondrive.nop.agent.Provider
import iondrive.nop.agent.UsageReading
import iondrive.nop.agent.UsageWindow
import java.awt.EventQueue
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class HandoverPanelTest {

    private fun account(name: String, provider: Provider = Provider.Anthropic, model: String? = null) =
        Account(name, provider, "/tmp/$name", model = model)

    @Test
    fun `modelOptionsFor includes default and discovered models`() {
        val acct = account("claude-test")
        val options = modelOptionsFor(acct, listOf("claude-3-5-sonnet", "claude-3-opus"))

        assertEquals(
            listOf(DEFAULT_CHOICE, "claude-3-5-sonnet", "claude-3-opus"),
            options,
        )
    }

    @Test
    fun `modelOptionsFor includes account model even when not in discovered list`() {
        val acct = account("claude-test", model = "claude-custom-1")
        val options = modelOptionsFor(acct, listOf("claude-3-5-sonnet"))

        assertEquals(
            listOf(DEFAULT_CHOICE, "claude-custom-1", "claude-3-5-sonnet"),
            options,
        )
    }

    @Test
    fun `modelOptionsFor deduplicates account model if present in discovered list`() {
        val acct = account("claude-test", model = "claude-3-5-sonnet")
        val options = modelOptionsFor(acct, listOf("claude-3-5-sonnet", "claude-3-opus"))

        assertEquals(
            listOf(DEFAULT_CHOICE, "claude-3-5-sonnet", "claude-3-opus"),
            options,
        )
    }

    @Test
    fun `modelOptionsFor handles empty discovered models`() {
        val acct = account("agy-test", provider = Provider.Antigravity)
        val options = modelOptionsFor(acct, emptyList())

        assertEquals(
            listOf(DEFAULT_CHOICE),
            options,
        )
    }

    @Test
    fun `usageDescription formats percentage and reset ETA when available`() {
        val reading = UsageReading(
            session = UsageWindow(72.0, Instant.now().plus(Duration.ofMinutes(108))),
            weekly = null,
            asOf = Instant.now(),
        )
        val desc = usageDescription(reading)
        assertTrue(desc.startsWith("72% used · resets in "), "expected ETA in '$desc'")
    }

    @Test
    fun `usageDescription formats percentage when no ETA available`() {
        val reading = UsageReading(
            session = UsageWindow(35.0, null),
            weekly = null,
            asOf = Instant.now(),
        )
        assertEquals("35% used", usageDescription(reading))
    }

    @Test
    fun `usageDescription reports unavailable state`() {
        val reading = UsageReading.unavailable("rate-limited")
        assertEquals("rate-limited", usageDescription(reading))
    }

    @Test
    fun `usageDescription returns empty string for null reading`() {
        assertEquals("", usageDescription(null))
    }

    @Test
    fun `handoverAccountsFor includes current account alongside other providers`() {
        val current = account("claude-alpha")
        val other = account("codex", provider = Provider.OpenAI)
        val result = handoverAccountsFor(current, listOf(current, other))

        assertEquals(listOf("claude-alpha", "codex"), result.map { it.name })
    }

    @Test
    fun `handoverAccountsFor includes accounts of the same provider`() {
        val current = account("claude-alpha")
        val sibling = account("claude-bravo")
        val other = account("codex", provider = Provider.OpenAI)
        val result = handoverAccountsFor(current, listOf(current, sibling, other))

        assertEquals(listOf("claude-alpha", "claude-bravo", "codex"), result.map { it.name })
    }

    @Test
    fun `handoverAccountsFor preserves current account active model`() {
        val current = account("claude-alpha", model = "claude-haiku-4-5")
        val configured = account("claude-alpha", model = "claude-3-5-sonnet")
        val other = account("codex", provider = Provider.OpenAI)
        val result = handoverAccountsFor(current, listOf(configured, other))

        assertEquals("claude-haiku-4-5", result.first { it.name == "claude-alpha" }.model)
    }

    @Test
    fun `handoverAccountsFor carries the running model to accounts of the same provider only`() {
        val current = account("claude-alpha", model = "claude-sonnet-5-5")
        val sibling = account("claude-bravo", model = "claude-opus-5-5")
        val other = account("codex", provider = Provider.OpenAI, model = "gpt-6.1-sol")
        val result = handoverAccountsFor(current, listOf(current, sibling, other)).associate { it.name to it.model }

        assertEquals("claude-sonnet-5-5", result["claude-bravo"])
        assertEquals("gpt-6.1-sol", result["codex"])
    }

    @Test
    fun `handoverAccountsFor leaves each account's model when the tab runs its default`() {
        val current = account("claude-alpha", model = null)
        val sibling = account("claude-bravo", model = "claude-opus-5-5")
        val result = handoverAccountsFor(current, listOf(current, sibling))

        assertEquals("claude-opus-5-5", result.first { it.name == "claude-bravo" }.model)
    }

    @Test
    fun `handoverAccountsFor includes current account when missing from accounts list`() {
        val current = account("claude-alpha")
        val other = account("codex", provider = Provider.OpenAI)
        val result = handoverAccountsFor(current, listOf(other))

        assertEquals(listOf("claude-alpha", "codex"), result.map { it.name })
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `account refresh keeps the selected handover model and effort`(@TempDir home: Path) {
        val config = account("codex-alpha", Provider.OpenAI, model = "model-cedar").copy(reasoning = "medium")
        var accounts by mutableStateOf(listOf(config))
        var selected: Account? = null
        val cli = Files.createDirectories(home.resolve(".local/bin")).resolve(Provider.OpenAI.binary)
        Files.createFile(cli).toFile().setExecutable(true)
        val originalHome = System.getProperty("user.home")
        System.setProperty("user.home", home.toString())
        try {
            onEdt {
                val scene = ImageComposeScene(600, 380, Density(1f)) {
                    IntUiTheme(isDark = false) {
                        HandoverProviderList(
                            accounts = accounts,
                            readings = emptyMap(),
                            modelsFor = { listOf("model-cedar", "model-juniper") },
                            onHandOver = { target, _, _ -> selected = target },
                        )
                    }
                }
                try {
                    scene.click("model-cedar")
                    scene.click("model-juniper")
                    scene.click("medium")
                    scene.click("high")
                    accounts = listOf(config.copy(resumeAfterReset = true))
                    scene.click("Hand over")
                    assertEquals(config.copy(model = "model-juniper", reasoning = "high", resumeAfterReset = true), selected)
                } finally {
                    scene.close()
                }
            }
        } finally {
            System.setProperty("user.home", originalHome)
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    private fun ImageComposeScene.click(label: String) {
        render().close()
        val node = semanticsOwners.single().rootSemanticsNode.descendants().single {
            it.config.getOrNull(SemanticsActions.OnClick) != null &&
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == label }
        }
        assertTrue(checkNotNull(node.config[SemanticsActions.OnClick].action).invoke())
    }

    private fun SemanticsNode.descendants(): Sequence<SemanticsNode> =
        sequenceOf(this) + children.asSequence().flatMap { it.descendants() }

    private fun onEdt(block: () -> Unit) {
        var result: Result<Unit>? = null
        EventQueue.invokeAndWait { result = runCatching(block) }
        result!!.getOrThrow()
    }
}
