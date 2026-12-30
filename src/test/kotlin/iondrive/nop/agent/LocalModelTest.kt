package iondrive.nop.agent

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LocalModelTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `Pi uses the server model and context through chat completions`() {
        withModels("""{"data":[{"id":"garden/iris","meta":{"n_ctx":65536}}]}""") { endpoint ->
            val account = Account("orchard", Provider.Local, dir.toString(), reasoning = "high", endpoint = endpoint, usePi = true)
            val command = Spawn.command(account, dir.toFile(), seed = "Check the inventory")
            val launch = LocalModel.prepare(account, command, dir.toFile())
            assertEquals(listOf("--provider", "nop-local", "--model", "garden/iris"), launch.argv.slice(1..4))
            assertEquals(listOf("--", "Check the inventory"), launch.argv.takeLast(2))
            assertFalse("ANTHROPIC_BASE_URL" in launch.env)
            fun config(run: AgentCommand): String {
                val profile = Path.of(run.argv[run.argv.indexOf("--agent-dir") + 1])
                return Files.readString(profile.resolve("models.json"))
            }
            val models = config(launch)
            assertTrue(models.contains("$endpoint/v1"))
            assertTrue(models.contains("openai-completions"))
            assertTrue(models.contains("garden/iris"))
            assertTrue(models.contains("65536"))
            assertTrue(models.contains("8192"))

            val privateLaunch = LocalModel.prepare(account, Spawn.command(account, dir.toFile(), isPrivate = true), dir.toFile(), isPrivate = true)
            assertTrue(config(privateLaunch).contains(PrivateRun.localUrl(endpoint) + "/v1"))
            assertEquals(models, config(launch))
        }
    }

    @Test
    fun `discovers the model and configures the Messages client for a resumed session`() {
        withModels("""{"data":[{"id":"local-orchid","meta":{"n_ctx":32768}}]}""") { endpoint ->
            val home = dir.resolve("account")
            val account = Account("local", Provider.Local, home.toString(), endpoint = "$endpoint/v1/")
            val command = Spawn.command(account, dir.toFile(), seed = "Continue.", resumeId = "previous-session")
            val launch = LocalModel.prepare(account, command, dir.toFile())

            assertEquals(endpoint, launch.env["ANTHROPIC_BASE_URL"])
            assertEquals(home.toString(), launch.env["CLAUDE_CONFIG_DIR"])
            assertEquals("local-orchid", launch.env["ANTHROPIC_DEFAULT_HAIKU_MODEL"])
            assertEquals("32768", launch.env["CLAUDE_CODE_MAX_CONTEXT_TOKENS"])
            assertEquals("4096", launch.env["CLAUDE_CODE_MAX_OUTPUT_TOKENS"])
            assertEquals("", launch.env["ANTHROPIC_API_KEY"])
            assertTrue(launch.env.getValue("CLAUDE_CODE_MODEL_CAPABILITIES").contains("-mid_conv_system"))
            assertEquals(listOf("--model", "local-orchid"), launch.argv.slice(1..2))
            assertEquals(listOf("--resume", "previous-session"), launch.argv.dropWhile { it != "--resume" }.take(2))
            assertEquals("Continue.", launch.argv.last())
            assertNull(LocalModel.status(account).unavailable)
        }
    }

    @Test
    fun `a reply is allowed a share of the context, and never more than the CLI would allow it`() {
        assertEquals(16_384, LocalModel.replyAllowance(131_072))
        assertEquals(32_000, LocalModel.replyAllowance(1_000_000))
        withModels("""{"data":[{"id":"local-orchid"}]}""") { endpoint ->
            val account = Account("local", Provider.Local, dir.toString(), endpoint = endpoint)
            val launch = LocalModel.prepare(account, Spawn.command(account, dir.toFile()), dir.toFile())
            assertFalse("CLAUDE_CODE_MAX_OUTPUT_TOKENS" in launch.env, "a context of unknown size leaves the CLI's own limit")
        }
    }

    @Test
    fun `a file or a command's output may take a share of the context, and never more than the CLI would send`() {
        assertEquals(4_096, LocalModel.readAllowance(32_768))
        assertEquals(25_000, LocalModel.readAllowance(1_000_000))
        assertEquals(16_384, LocalModel.outputAllowance(32_768))
        assertEquals(4_000, LocalModel.outputAllowance(4_096), "the least the CLI accepts")
        assertEquals(30_000, LocalModel.outputAllowance(1_000_000))

        val project = Files.createDirectories(dir.resolve("orchard"))
        val home = Files.createDirectories(dir.resolve("account"))
        fun launch(endpoint: String): AgentCommand {
            val account = Account("local", Provider.Local, home.toString(), endpoint = endpoint)
            return LocalModel.prepare(account, Spawn.command(account, project.toFile(), seed = "Continue."), project.toFile())
        }
        withModels("""{"data":[{"id":"local-orchid","meta":{"n_ctx":32768}}]}""") { endpoint ->
            val run = launch(endpoint)
            assertEquals("4096", run.env["CLAUDE_CODE_FILE_READ_MAX_OUTPUT_TOKENS"])
            assertEquals(listOf("--settings", """{"bashOutputMaxChars":16384}"""), run.argv.dropWhile { it != "--settings" }.take(2))
            assertEquals(listOf("--", "Continue."), run.argv.takeLast(2))

            for (file in listOf(home.resolve("settings.json"), project.resolve(".claude/settings.json"), project.resolve(".claude/settings.local.json"))) {
                Files.createDirectories(file.parent)
                Files.writeString(file, """{"env":{}}""")
                assertTrue("--settings" in launch(endpoint).argv, "$file says nothing about it")
                Files.writeString(file, """{"bashOutputMaxChars":6000}""")
                assertFalse("--settings" in launch(endpoint).argv, "--settings would beat the choice in $file")
                Files.delete(file)
            }
        }
        withModels("""{"data":[{"id":"local-orchid"}]}""") { endpoint ->
            val run = launch(endpoint)
            assertFalse("CLAUDE_CODE_FILE_READ_MAX_OUTPUT_TOKENS" in run.env || "--settings" in run.argv, "a context of unknown size leaves the CLI's own limits")
        }
    }

    @Test
    fun `an empty catalog reports an error instead of launching with a default model`() {
        withModels("""{"data":[]}""") { endpoint ->
            val account = Account("local", Provider.Local, dir.toString(), endpoint = endpoint)
            assertNotNull(LocalModel.status(account).unavailable)
            val error = assertFailsWith<IllegalStateException> {
                LocalModel.prepare(account, Spawn.command(account, dir.toFile()), dir.toFile())
            }
            assertTrue(error.message.orEmpty().contains("no model available"))
        }
    }

    @Test
    fun `the reasoning flag is not overridden, and by default no level is sent at all`() {
        withModels("""{"data":[{"id":"local-orchid"}]}""") { endpoint ->
            fun launch(reasoning: String?) = Account("local", Provider.Local, dir.toString(), reasoning = reasoning, endpoint = endpoint)
                .let { LocalModel.prepare(it, Spawn.command(it, dir.toFile()), dir.toFile()) }

            // The CLI takes this variable over --effort. Blank leaves the flag in charge; "unset" sends no level.
            assertEquals("", launch("low").env["CLAUDE_CODE_EFFORT_LEVEL"])
            assertEquals("unset", launch(null).env["CLAUDE_CODE_EFFORT_LEVEL"])
        }
    }

    @Test
    fun `a refused reasoning level names the ones the server accepts`() {
        val said = """reasoning_effort "xhigh" is not supported by the chat template, supported levels: low, medium, deep"""
        fun reply(text: String, model: String) =
            AgentEvent.AssistantMessage(listOf(Block.Text(text)), model = model, at = 1L)

        for (text in listOf("API Error: 400 $said", """API Error: 400 {"message":"${said.replace("\"", "\\\"")}"}""")) {
            val refused = assertNotNull(LocalModel.refusedReasoning(reply(text, "<synthetic>")), text)
            assertEquals("xhigh", refused.level)
            assertEquals(listOf("low", "medium", "deep"), refused.supported)
            assertEquals(listOf("low", "medium"), refused.choices, "only levels an account can be set to are offered")
        }
        assertNull(LocalModel.refusedReasoning(reply(said, "local-orchid")), "a model quoting the error is not the error")
        assertNull(LocalModel.refusedReasoning(reply("API Error: 400 context too long", "<synthetic>")))
    }

    private fun withModels(body: String, test: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/models") { request ->
            val bytes = body.toByteArray()
            request.sendResponseHeaders(200, bytes.size.toLong())
            request.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }
}
