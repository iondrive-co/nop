package iondrive.nop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import iondrive.nop.agent.Account
import iondrive.nop.agent.UsageReading
import iondrive.nop.agent.PrivateRun
import iondrive.nop.agent.Provider
import java.awt.EventQueue
import java.nio.file.Path
import java.nio.file.Files
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Account choices reach both saved settings and the session being started. */
class AgentPickerTest {
    @TempDir
    lateinit var home: Path
    private lateinit var originalHome: String

    @BeforeEach
    fun installStubClis() {
        originalHome = System.getProperty("user.home")
        val bin = Files.createDirectories(home.resolve(".local/bin"))
        (Provider.entries.map { it.binary } + "pi").forEach {
            Files.writeString(bin.resolve(it), "#!/bin/sh\nexit 0\n").toFile().setExecutable(true)
        }
        System.setProperty("user.home", home.toString())
    }

    @AfterEach
    fun restoreHome() {
        System.setProperty("user.home", originalHome)
    }

    private val accounts = listOf(
        Account("claude-alpha", Provider.Anthropic, "/home/dev/.accounts/claude-alpha"),
        Account("codex-alpha", Provider.OpenAI, "/home/dev/.accounts/codex-alpha"),
    )

    @OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)
    private class Picker(
        initialAccounts: List<Account>,
        handover: Boolean = false,
        privateOnly: Boolean = false,
        persist: Boolean = true,
        width: Int = 700,
        messages: Boolean = false,
        readings: Map<String, UsageReading> = emptyMap(),
    ) : AutoCloseable {
        private var accounts by mutableStateOf(initialAccounts)
        val removed = mutableListOf<String>()
        val updated = mutableListOf<Account>()
        val launched = mutableListOf<Account>()
        val launchedPrivate = mutableListOf<String>()
        val launchedMessages = mutableListOf<Boolean?>()
        private var time = 0L
        // Every call into the scene is made on the AWT thread: see HandoverPromptEditorTest.
        private val scene = onEdt {
            ImageComposeScene(width, 600, Density(1f)) {
                IntUiTheme(isDark = false) {
                    val update: (Account) -> Unit = { changed ->
                        updated += changed
                        if (persist) accounts = accounts.map { if (it.name == changed.name) changed else it }
                    }
                    if (handover) {
                        HandoverProviderList(
                            accounts = accounts,
                            readings = readings,
                            modelsFor = { listOf("code-model") },
                            privateOnly = privateOnly,
                            messages = messages,
                            onHandOver = ::launch,
                            onUpdateAccount = update,
                        )
                    } else AgentPicker(
                        accounts = accounts,
                        readings = readings,
                        sessions = emptyList(),
                        projectDir = Path.of("/home/dev/project"),
                        modelsFor = { listOf("code-model") },
                        onUpdateAccount = update,
                        onRemoveAccount = { removed += it.name },
                        messages = messages,
                        onLaunch = ::launch,
                        onReopen = {},
                        onSettings = {},
                    )
                }
            }
        }

        private fun launch(account: Account, isPrivate: Boolean, messages: Boolean?) {
            launched += account
            launchedMessages += messages
            if (isPrivate) launchedPrivate += account.name
        }

        fun settle() = repeat(10) {
            time += 16_000_000
            onEdt { scene.render(time).close() }
            Thread.sleep(5)
        }

        /** Every node drawing exactly [text], top to bottom. */
        fun nodes(text: String): List<SemanticsNode> = onEdt {
            scene.semanticsOwners.flatMap { all(it.unmergedRootSemanticsNode) }
                .filter { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true }
                .sortedBy { it.boundsInRoot.top }
        }

        /** Whether any node draws text starting with [prefix]. */
        fun shows(prefix: String): Boolean = onEdt {
            scene.semanticsOwners.flatMap { all(it.unmergedRootSemanticsNode) }
                .any { node -> node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.startsWith(prefix) } == true }
        }

        fun click(node: SemanticsNode) {
            val at = node.boundsInRoot.center
            onEdt { scene.sendPointerEvent(PointerEventType.Move, at) }
            settle()
            onEdt { scene.sendPointerEvent(PointerEventType.Press, at, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary) }
            settle()
            onEdt { scene.sendPointerEvent(PointerEventType.Release, at, buttons = PointerButtons(), button = PointerButton.Primary) }
            settle()
        }

        fun snapshot(path: Path) {
            Files.createDirectories(path.parent)
            onEdt {
                scene.render(time).use { image ->
                    checkNotNull(image.encodeToData()).use { data -> Files.write(path, data.bytes) }
                }
            }
        }

        override fun close() = onEdt { scene.close() }

        private fun all(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::all)

        private fun <T> onEdt(block: () -> T): T {
            var result: Result<T>? = null
            EventQueue.invokeAndWait { result = runCatching(block) }
            return result!!.getOrThrow()
        }
    }

    @Test
    fun `Pi is an opt-in launch choice only for Codex and local cards`() {
        for (handover in listOf(false, true)) for (provider in Provider.entries) {
            val account = Account("alpha", provider, home.resolve(provider.id).toString())
            val auth = account.credentialFile
            Files.createDirectories(auth.parent)
            Files.writeString(auth, """{"tokens":{"account_id":"birch","access_token":"example"}}""")
            val readings = mapOf(account.name to UsageReading(null, null, java.time.Instant.now()))
            Picker(listOf(account), handover, readings = readings).use { picker ->
                picker.settle()
                val action = if (handover) "Hand over" else "Start"
                picker.click(picker.nodes(action).single())
                assertEquals(account, picker.launched.single())
                if (provider == Provider.OpenAI || provider == Provider.Local) {
                    picker.click(picker.nodes("Use Pi").single())
                    picker.click(picker.nodes(action).single())
                    assertEquals(account.copy(usePi = true), picker.launched.last())
                    assertTrue(picker.updated.isEmpty())
                } else assertTrue(picker.nodes("Use Pi").isEmpty())
            }
        }
    }

    @Test
    fun `a separate Pi login cannot stand in for the selected Codex login`() {
        val old = home.resolve(".pi/agent/auth.json")
        Files.createDirectories(old.parent)
        Files.writeString(old, """{"openai-codex":{"type":"oauth","accountId":"other"}}""")
        for (handover in listOf(false, true)) {
            val action = if (handover) "Hand over" else "Start"
            Picker(listOf(accounts.last().copy(home = home.toString())), handover).use { picker ->
                picker.settle()
                picker.click(picker.nodes("Use Pi").single())
                assertTrue(picker.shows("Sign in to Codex with ChatGPT"))
                picker.click(picker.nodes(action).single())
                assertTrue(picker.launched.isEmpty())
                picker.click(picker.nodes("Use Pi").single())
                picker.click(picker.nodes(action).single())
                assertTrue(!picker.launched.single().usePi)
            }
        }
    }

    @Test
    fun `each account card offers to remove it`() {
        Picker(accounts).use { picker ->
            picker.settle()
            assertEquals(2, picker.nodes("Remove").size)
        }
    }

    @Test
    fun `any account can start or take over as a private session, only when ticked`() {
        assumeTrue(PrivateRun.unavailable() == null)
        for (handover in listOf(false, true)) for (provider in Provider.entries) {
            val account = Account("account-alpha", provider, "/home/dev/.accounts/account-alpha")
            Picker(listOf(account), handover).use { picker ->
                val start = if (handover) "Hand over" else "Start"
                picker.settle()
                picker.click(picker.nodes(start).single())
                assertTrue(picker.launchedPrivate.isEmpty(), "$provider was private without being asked")
                picker.click(picker.nodes("Private").single())
                // With no server answering, work cannot be handed to a local model at all.
                if (handover && provider == Provider.Local) return@use
                picker.settle()
                picker.click(picker.nodes(start).single())
                assertEquals(listOf("account-alpha"), picker.launchedPrivate, "$provider, handover $handover")
            }
        }
    }

    @Test
    fun `messaging other agents starts as it is and changes only when picked`() {
        for (handover in listOf(false, true)) for (on in listOf(false, true)) {
            Picker(accounts.take(1), handover, messages = on).use { picker ->
                val start = if (handover) "Hand over" else "Start"
                val (now, other) = if (on) "On" to "Off" else "Off" to "On"
                picker.settle()
                picker.click(picker.nodes(start).single())
                picker.click(picker.nodes(now).single())
                picker.click(picker.nodes(other).single())
                assertTrue(picker.nodes(now).isEmpty(), "the list closes on a choice")
                picker.click(picker.nodes(start).single())
                assertEquals(listOf(null, !on), picker.launchedMessages, "handover $handover, on $on")
                assertTrue(picker.updated.isEmpty(), "it is the tab's, not the account's")
            }
        }
    }

    @Test
    fun `a private session is not offered messaging`() {
        Picker(accounts.take(1), handover = true, privateOnly = true).use { picker ->
            picker.settle()
            assertTrue(picker.nodes("Reasoning:").isNotEmpty())
            assertTrue(picker.nodes("Message other agents:").isEmpty())
        }
    }

    @Test
    fun `a private session is only handed over as a private one`() {
        assumeTrue(PrivateRun.unavailable() == null)
        Picker(accounts.take(1), handover = true, privateOnly = true).use { picker ->
            picker.settle()
            picker.click(picker.nodes("Private").single())
            picker.settle()
            picker.click(picker.nodes("Hand over").single())
            assertEquals(listOf("claude-alpha"), picker.launchedPrivate)
        }
    }

    @Test
    fun `remove asks before it removes`() {
        Picker(accounts).use { picker ->
            picker.settle()
            picker.click(picker.nodes("Remove").first())

            assertTrue(picker.removed.isEmpty(), "the first click only asks")
            assertTrue(picker.shows("Remove claude-alpha from nop?"))

            // The question replaces the first card's link, so the first Remove is now the other
            // card's and the one under the question is the answer.
            val question = picker.nodes("Keep it").single().boundsInRoot.top
            picker.click(picker.nodes("Remove").first { it.boundsInRoot.top >= question - 1f })

            assertEquals(listOf("claude-alpha"), picker.removed)
        }
    }

    @Test
    fun `keep it takes the question back without removing anything`() {
        Picker(accounts).use { picker ->
            picker.settle()
            picker.click(picker.nodes("Remove").first())
            picker.click(picker.nodes("Keep it").single())

            assertTrue(picker.removed.isEmpty())
            assertTrue(!picker.shows("Remove claude-alpha from nop?"))
            assertEquals(2, picker.nodes("Remove").size, "both cards offer Remove again")
        }
    }
    @Test
    fun `reasoning and model choices are saved together and used by Start`() {
        Picker(listOf(accounts.first())).use { picker ->
            picker.settle()
            picker.click(picker.nodes("default")[1])
            picker.click(picker.nodes("high").single())
            assertEquals("high", picker.updated.last().reasoning)

            picker.click(picker.nodes("default").single())
            picker.click(picker.nodes("code-model").single())
            assertEquals("high", picker.updated.last().reasoning)
            assertEquals("code-model", picker.updated.last().model)
            picker.click(picker.nodes("Start").single())
            assertEquals(picker.updated.last(), picker.launched.single())
        }
    }

    @Test
    fun `default clears an existing reasoning override`() {
        Picker(listOf(accounts.first().copy(reasoning = "high"))).use { picker ->
            picker.settle()
            picker.click(picker.nodes("high").single())
            picker.click(picker.nodes("default").last())
            picker.click(picker.nodes("Start").single())
            assertEquals(null, picker.updated.last().reasoning)
            assertEquals(null, picker.launched.single().reasoning)
        }
    }

    @Test
    fun `reasoning options follow the selected provider and only one list is open`() {
        Picker(accounts).use { picker ->
            picker.settle()
            picker.click(picker.nodes("default")[1])
            assertTrue(picker.shows("Ultracode"))
            picker.click(picker.nodes("default")[4])
            assertTrue(!picker.shows("Ultracode"))
            assertTrue(picker.shows("minimal"))
            picker.click(picker.nodes("medium").single())
            assertEquals("codex-alpha", picker.updated.single().name)
            assertEquals("medium", picker.updated.single().reasoning)
        }
    }

    @Test
    fun `a local account offers its reasoning and no model`() {
        Picker(listOf(Account("local-alpha", Provider.Local, "/home/dev/.accounts/local-alpha"))).use { picker ->
            picker.settle()
            assertTrue(picker.nodes("Model:").isEmpty())
            picker.click(picker.nodes("default").single())
            assertTrue(!picker.shows("Ultracode"))
            picker.click(picker.nodes("low").single())
            assertEquals("low", picker.updated.single().reasoning)
            picker.click(picker.nodes("Start").single())
            assertEquals("low", picker.launched.single().reasoning)
        }
    }

    @Test
    fun `handover keeps both choices without saving settings`() {
        Picker(listOf(accounts.first()), handover = true, persist = false).use { picker ->
            picker.settle()
            picker.click(picker.nodes("default")[1])
            picker.click(picker.nodes("high").single())
            picker.click(picker.nodes("default").single())
            picker.click(picker.nodes("code-model").single())
            picker.click(picker.nodes("Hand over").single())
            assertEquals("high", picker.launched.single().reasoning)
            assertEquals("code-model", picker.launched.single().model)
        }
    }

    @Test
    fun `choices and Start fit a narrow picker`() {
        Picker(listOf(accounts.first()), width = 350).use { picker ->
            picker.settle()
            for (label in listOf("Model:", "Reasoning:", "Message other agents:", "Start")) {
                val bounds = picker.nodes(label).single().boundsInRoot
                assertTrue(bounds.left >= 0 && bounds.right <= 350, "$label must fit the picker")
            }
            picker.snapshot(Path.of("build/test-screenshots/agent-picker-reasoning.png"))
        }
    }

}
