package iondrive.nop.agent

import iondrive.nop.Settings
import iondrive.nop.agent.transcript.PiTailer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PiTest {
    @TempDir lateinit var dir: Path

    private fun account(provider: Provider) =
        Account("oak", provider, dir.resolve("profile").toString(), reasoning = "medium", usePi = true)

    @Test
    fun `only supported providers can launch Pi and the account never saves the choice`() {
        for (provider in listOf(Provider.Anthropic, Provider.Antigravity)) {
            assertFailsWith<IllegalArgumentException> { Spawn.command(account(provider), dir.toFile()) }
        }
        val codex = account(Provider.OpenAI).copy(model = "code-model")
        assertFalse(Json.decodeFromString<Account>(Json.encodeToString(codex)).usePi)
        val launch = Spawn.command(codex, dir.toFile(), seed = "--continue the work")
        assertTrue(launch.argv.first().endsWith("pi"))
        assertEquals(listOf("--", "--continue the work"), launch.argv.takeLast(2))
        assertEquals(listOf("--provider", "openai-codex", "--model", "code-model", "--thinking", "medium"),
            launch.argv.dropWhile { it != "--provider" }.take(6))
        assertEquals(mapOf("HOME" to codex.home), launch.env)
        assertTrue(codex.homePath.resolve(".pi/nop-codex").toString() in launch.argv)
        assertFalse("--system-prompt" in launch.argv || "--append-system-prompt" in launch.argv)
        assertFalse(Pi.owns("pi-../../outside"))
        assertFailsWith<IllegalArgumentException> { Spawn.command(codex, dir.toFile(), resumeId = "other") }
    }

    @Test
    fun `Pi follows a native token renewal but refuses another workspace or member`() {
        val node = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparator)
            .map { Path.of(it, "node") }.firstOrNull { Files.isExecutable(it) }
        org.junit.jupiter.api.Assumptions.assumeTrue(node != null, "requires Node for the Pi extension")
        val account = account(Provider.OpenAI)
        val cmd = Spawn.command(account, dir.toFile())
        val extension = Path.of(cmd.argv[cmd.argv.indexOf("--extension") + 1])
        // Only the Pi registration interface is needed. No package download or network calls.
        val stub = Files.createDirectories(dir.resolve("node_modules/@earendil-works/pi-ai"))
        Files.writeString(stub.resolve("package.json"), """{"exports":{"./providers/all":"./index.mjs"}}""")
        Files.writeString(stub.resolve("index.mjs"), """
            export function builtinProviders() { return [{id:"openai-codex", auth:{oauth:{}}}] }
        """.trimIndent())
        val scenario = dir.resolve("check.mjs")
        Files.writeString(scenario, """
            import assert from "node:assert/strict"
            import { mkdirSync, writeFileSync, unlinkSync } from "node:fs"
            import install from "./profile/.pi/nop-codex.mjs"
            const file = ".codex/auth.json"
            mkdirSync(".codex")
            function login(account, user, generation) {
                const claims = {exp: Math.floor(Date.now()/1000)+3600, generation,
                    "https://api.openai.com/auth": {chatgpt_account_id:account, chatgpt_user_id:user}}
                const token = "test." + Buffer.from(JSON.stringify(claims)).toString("base64url") + ".demo"
                writeFileSync(file, JSON.stringify({tokens:{account_id:account, access_token:token}}))
                return token
            }
            const first = login("orchard","rose",1)
            let provider
            install({registerProvider(p) { provider=p }})
            assert.equal(provider.id, "openai-codex")
            assert.equal(provider.auth.oauth, undefined)
            const api = provider.auth.apiKey
            assert.equal(api.login, undefined)
            assert.equal((await api.resolve()).auth.apiKey, first)
            const second = login("orchard","rose",2)
            assert.equal((await api.resolve()).auth.apiKey, second)
            login("orchard","violet",3)
            await assert.rejects(api.resolve(), /account changed/)
            login("garden","rose",4)
            await assert.rejects(api.resolve(), /account changed/)
            unlinkSync(file)
            await assert.rejects(api.resolve(), /Sign in to Codex/)
        """.trimIndent())
        assertTrue(Files.isRegularFile(extension))
        val process = ProcessBuilder(node.toString(), scenario.toString()).directory(account.homePath.toFile())
            .apply { environment().putAll(cmd.env) }.redirectErrorStream(true).start()
        assertTrue(process.waitFor(15, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
    }

    @Test
    fun `Pi applies the project prompt on launch and resume and keeps private instructions last`() {
        val previous = Settings.configRoot
        try {
            Settings.configRoot = dir.resolve("config")
            val text = "Work in small steps.\nKeep a checklist."
            for (provider in listOf(Provider.OpenAI, Provider.Local)) {
                val account = account(provider)
                val launch = Spawn.command(account, dir.toFile())
                assertFalse("--system-prompt" in launch.argv || "--append-system-prompt" in launch.argv)
                for (replace in listOf(false, true)) {
                    val prompt = PiPrompt(text, replace)
                    Accounts.save(AgentConfig().withPiPrompt(dir, prompt))
                    assertEquals(prompt, Accounts.load().piPromptFor(dir))
                    val flag = if (replace) "--system-prompt" else "--append-system-prompt"
                    for (resume in listOf(null, launch.nativeSessionId)) {
                        val args = Spawn.command(account, dir.toFile(), seed = "Proceed", resumeId = resume).argv
                        assertTrue(flag in args)
                        assertEquals(text, Files.readString(Path.of(args[args.indexOf(flag) + 1])))
                        assertFalse(text in args)
                        assertEquals(listOf("--", "Proceed"), args.takeLast(2))
                    }
                    val privateArgs = Spawn.command(account, dir.toFile(), isPrivate = true).argv
                    assertTrue(privateArgs.indexOf(flag) in 1 until privateArgs.lastIndexOf("--append-system-prompt"))
                    assertEquals(PrivateRun.INSTRUCTIONS, privateArgs.last())
                    assertFalse(text in Spawn.command(account.copy(usePi = false), dir.toFile()).argv)
                }
                Accounts.save(AgentConfig())
                val reset = Spawn.command(account, dir.toFile(), resumeId = launch.nativeSessionId)
                assertFalse("--system-prompt" in reset.argv || "--append-system-prompt" in reset.argv)
            }
        } finally {
            Settings.configRoot = previous
        }
    }

    @Test
    fun `each project has its own Pi prompt, in its own file`() {
        val previous = Settings.configRoot
        try {
            Settings.configRoot = dir.resolve("config")
            val account = account(Provider.OpenAI)
            val (orchard, garden, meadow) = listOf("orchard", "garden", "meadow").map { dir.resolve(it) }
            Accounts.save(
                AgentConfig().withPiPrompt(orchard, PiPrompt("Prune first.")).withPiPrompt(garden, PiPrompt("Water first.", replace = true)),
            )
            fun promptFile(root: Path, flag: String) =
                Spawn.command(account, root.toFile()).argv.let { Path.of(it[it.indexOf(flag) + 1]) }
            val first = promptFile(orchard, "--append-system-prompt")
            val second = promptFile(garden, "--system-prompt")
            assertEquals("Prune first.", Files.readString(first))
            assertEquals("Water first.", Files.readString(second))
            val none = Spawn.command(account, meadow.toFile()).argv
            assertFalse("--system-prompt" in none || "--append-system-prompt" in none)
            val cleared = Accounts.load().withPiPrompt(orchard, PiPrompt())
            assertEquals(PiPrompt(), cleared.piPromptFor(orchard))
            assertEquals(PiPrompt("Water first.", replace = true), cleared.piPromptFor(garden))
        } finally {
            Settings.configRoot = previous
        }
    }

    @Test
    fun `a Pi run resumes by its own file even when the account defaults to the vendor harness`() {
        for (provider in listOf(Provider.OpenAI, Provider.Local)) {
            val account = account(provider)
            val state = AgentSessions()
            try {
                val tab = state.open(dir.toFile(), account)
                assertFalse(tab.usesControlDelivery)
                val id = assertNotNull(tab.asOpenAgent()).nativeSessionId
                val file = Pi.transcript(account.homePath, id)
                assertTrue(file.toString() in tab.run.command.argv)
                Files.createDirectories(file.parent)
                Files.writeString(file, """{"type":"session","version":3}""" + "\n")
                assertEquals(file, Transcripts.find(provider, account.homePath, dir.toFile(), id))
                val restored = state.open(dir.toFile(), account.copy(usePi = false), resumeId = id)
                assertTrue(restored.account.usePi)
                assertTrue(restored.run.command.isResume)
                assertEquals(tab.run.command.argv, restored.run.command.argv)
                assertFalse(restored.run.conversationMissing)
                assertFalse(restored.usesControlDelivery)
                assertTrue(Pi.SESSIONS in Backup.keptIn(provider))
            } finally {
                state.disposeAll()
            }
        }
    }

    @Test
    fun `handover passes the edited seed to Pi and the next handover reads its work`() {
        val original = System.getProperty("user.home")
        val state = AgentSessions()
        try {
            val bin = Files.createDirectories(dir.resolve(".local/bin"))
            Files.writeString(bin.resolve("pi"), "#!/bin/sh\nexit 0\n").toFile().setExecutable(true)
            System.setProperty("user.home", dir.toString())
            val target = account(Provider.OpenAI)
            val auth = target.credentialFile
            Files.createDirectories(auth.parent)
            Files.writeString(auth, """{"tokens":{"account_id":"alpine","access_token":"example"}}""")
            val other = Account("pine", Provider.Anthropic, dir.resolve("pine").toString())
            val tab = state.open(dir.toFile(), other)
            val draft = tab.handoverDraft(target).copy(prompt = "Check the drawings.")
            tab.handOver(target, draft = draft).get(30, TimeUnit.SECONDS)
            assertEquals(target, tab.account)
            assertEquals(draft.prompt, tab.run.command.argv.last())
            assertFalse(tab.usesControlDelivery)
            val file = Pi.transcript(target.homePath, assertNotNull(tab.run.nativeSessionId))
            Files.createDirectories(file.parent)
            Files.writeString(file, """
                {"type":"message","message":{"role":"user","timestamp":15,"content":[{"type":"text","text":"Review the order."}]}}
                {"type":"message","message":{"role":"assistant","timestamp":25,"content":[{"type":"text","text":"Order confirmed."}],"stopReason":"stop"}}
            """.trimIndent() + "\n")
            val brief = tab.handOver(other).get(30, TimeUnit.SECONDS)
            val text = Files.readString(brief.path)
            assertTrue("Review the order." in text && "Order confirmed." in text, text)
            assertFalse(tab.account.usePi)
        } finally {
            state.disposeAll()
            System.setProperty("user.home", original)
        }
    }

    @Test
    fun `Pi records carry tool calls and results into an unfinished handoff`() {
        val tailer = PiTailer()
        val events = listOf(
            """{"type":"message","message":{"role":"user","timestamp":1,"content":"Find the damaged parts."}}""",
            """{"type":"message","message":{"role":"assistant","timestamp":2,"stopReason":"toolUse","usage":{"input":34,"output":12},"content":[
               {"type":"toolCall","id":"search","name":"bash","arguments":{"command":"inspect parts"}}]}}""",
            """{"type":"message","message":{"role":"toolResult","toolCallId":"search","timestamp":3,"content":[{"type":"text","text":"Wheel bent"}]}}""",
        ).flatMap(tailer::parse)
        assertEquals(TokenUsage(34, 12), events.filterIsInstance<AgentEvent.AssistantMessage>().single().usage)
        assertEquals("Bash", events.filterIsInstance<AgentEvent.ToolStarted>().single().tool)
        val brief = Handoff.summary(events, Provider.OpenAI)
        assertTrue("inspect parts" in brief && "Wheel bent" in brief, brief)
    }
}
