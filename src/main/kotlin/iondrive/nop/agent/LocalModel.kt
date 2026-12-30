package iondrive.nop.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant

internal object LocalModel {
    const val DEFAULT_ENDPOINT = "http://127.0.0.1:8000"

    private val timeout = Duration.ofSeconds(3)
    private val http = HttpClient.newBuilder().connectTimeout(timeout).build()

    fun endpoint(value: String): String {
        val url = runCatching { URI(value.trim()) }.getOrNull()
        require(url != null && url.scheme in setOf("http", "https") && url.host != null &&
            url.port in -1..65535 && url.userInfo == null && url.query == null && url.fragment == null
        ) { "Enter an HTTP or HTTPS server URL." }
        return url.toASCIIString().trimEnd('/').removeSuffix("/v1")
    }

    private data class Model(val id: String, val maxContext: Int?)

    private fun discover(url: String): Model {
        val request = HttpRequest.newBuilder(URI.create("$url/v1/models")).timeout(timeout).build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (_: IOException) {
            error("Could not reach the local model server at $url.")
        }
        check(response.statusCode() == 200) { "The local model list at $url/v1/models returned HTTP ${response.statusCode()}." }
        val data = runCatching {
            Json.parseToJsonElement(response.body()).obj()?.get("data").arr()
        }.getOrNull()
        checkNotNull(data) { "The server at $url did not return an OpenAI model list." }
        return data.firstNotNullOfOrNull {
            val entry = it.obj() ?: return@firstNotNullOfOrNull null
            val id = (entry["id"] as? JsonPrimitive)?.takeIf { id ->
                id.isString && id.content.isNotBlank() && id.content.none(Char::isISOControl)
            }?.content ?: return@firstNotNullOfOrNull null
            Model(id, entry["meta"].obj()?.get("n_ctx").int()?.takeIf { size -> size > 0 })
        }
            ?: error("The server at $url has no model available.")
    }

    fun status(account: Account): UsageReading = runCatching {
        discover(endpoint(account.endpoint ?: DEFAULT_ENDPOINT))
    }.fold(
        onSuccess = { UsageReading(null, null, Instant.now()) },
        onFailure = { UsageReading.unavailable(it.message ?: "Local model unavailable.") },
    )

    /** A reasoning level the server's chat template does not have, and the ones it says it has. */
    data class RefusedReasoning(val level: String, val supported: List<String>) {
        /** The [supported] levels an account can be set to. */
        val choices: List<String>
            get() = Provider.Local.reasoningLevels.filter { level -> supported.any { it.equals(level, ignoreCase = true) } }
    }

    private val refusal = Regex(
        """reasoning_effort \\?"([^"\\]+)\\?" is not supported by the chat template, supported levels: ([\w-]+(?:, *[\w-]+)*)""",
    )

    /**
     * What [reply] says about a refused reasoning level, or null when it is not such a refusal.
     *
     * llama-server lists the levels in this error and nowhere else. Only a message the CLI wrote
     * itself counts: a model can quote the same words.
     */
    fun refusedReasoning(reply: AgentEvent.AssistantMessage): RefusedReasoning? {
        if (reply.model != CLI_AUTHOR) return null
        return reply.blocks.filterIsInstance<Block.Text>().firstNotNullOfOrNull { refusal.find(it.text) }?.let { match ->
            RefusedReasoning(match.groupValues[1], match.groupValues[2].split(',').map(String::trim))
        }
    }

    /** The model Claude Code names on a message no model wrote, such as an API error. */
    private const val CLI_AUTHOR = "<synthetic>"

    /**
     * The built-in tools a local model is given, which is what `--tools` takes. Every tool's
     * description is sent with every turn, and all of them together, with the lists of skills and
     * subagents that come with two of them, can fill most of a local model's context before the user
     * has said anything.
     *
     * Left out are web search, which only Anthropic's own servers can run, and what an ordinary coding
     * session does without: subagents and workflows, which would share the one model, and schedules,
     * monitors, worktrees, notebooks and plan mode's own tools. The user's MCP servers are not
     * built-in tools and stay, and so does a skill the user types as a slash command.
     *
     * A list of what to keep, so a tool added to the CLI later is left out too. The CLI ignores a name
     * it does not have, such as PowerShell away from Windows.
     */
    val TOOLS: List<String> =
        listOf("Bash", "PowerShell", "Read", "Edit", "Write", "WebFetch", "AskUserQuestion", "TaskStop")

    /**
     * The most tokens one reply may take on a model with a context of [context]. The CLI compacts the
     * conversation once what is left is less than this and about 13,000 more, so its own 32,000, on a
     * context of that size, has it compact after every step.
     */
    internal fun replyAllowance(context: Int): Int = (context / 8).coerceAtMost(CLI_REPLY_ALLOWANCE)

    /** What Claude Code allows a reply when it is not told. */
    private const val CLI_REPLY_ALLOWANCE = 32_000

    /**
     * The most tokens of a file one read may return on a model with a context of [context]. The CLI's
     * own limit would let a single large file fill a small context. Past it the CLI returns the first
     * page, or says which lines to ask for.
     */
    internal fun readAllowance(context: Int): Int = (context / 8).coerceAtMost(CLI_READ_ALLOWANCE)

    /** What Claude Code returns of a file when it is not told. */
    private const val CLI_READ_ALLOWANCE = 25_000

    /**
     * The most characters of a command's output the model is sent, which at about four to a token is the
     * same share of [context] as [readAllowance]. The CLI saves longer output to a file and sends a
     * short preview with its path.
     */
    internal fun outputAllowance(context: Int): Int = (context / 2).coerceIn(CLI_OUTPUT_RANGE)

    /** The least Claude Code accepts for [OUTPUT_SETTING], and what it uses when it is not told. */
    private val CLI_OUTPUT_RANGE = 4_000..30_000

    /** `BASH_MAX_OUTPUT_LENGTH` is not this: alone, it does not change how much the model is sent. */
    private const val OUTPUT_SETTING = "bashOutputMaxChars"

    /**
     * Whether a settings file this run reads already has [OUTPUT_SETTING]. `--settings` beats all of
     * them, so nop's own value is only for a run where nobody chose one.
     */
    private fun choosesOutput(account: Account, projectDir: File): Boolean {
        val project = projectDir.toPath().resolve(".claude")
        return listOf(account.homePath, project).flatMap { listOf(it.resolve("settings.json"), it.resolve("settings.local.json")) }
            .any { file: Path ->
                runCatching { Json.parseToJsonElement(Files.readString(file)).obj()?.containsKey(OUTPUT_SETTING) }.getOrNull() == true
            }
    }

    fun prepare(account: Account, command: AgentCommand, projectDir: File, isPrivate: Boolean = false): AgentCommand {
        val url = endpoint(account.endpoint ?: DEFAULT_ENDPOINT)
        val model = discover(url)
        if (account.usePi) {
            val target = if (isPrivate) PrivateRun.localUrl(url) else url
            return Pi.prepareLocal(account, command, target, model.id, model.maxContext)
        }
        val environment = buildMap {
            put("ANTHROPIC_BASE_URL", url)
            put("ANTHROPIC_AUTH_TOKEN", "local")
            put("ANTHROPIC_API_KEY", "")
            put("CLAUDE_CODE_USE_BEDROCK", "0")
            put("CLAUDE_CODE_USE_VERTEX", "0")
            put("CLAUDE_CODE_USE_FOUNDRY", "0")
            put("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC", "1")
            put("CLAUDE_CODE_ATTRIBUTION_HEADER", "0")
            put("CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS", "1")
            // Standard Messages gateways expect system instructions before the conversation.
            put("CLAUDE_CODE_MODEL_CAPABILITIES", "*=-mid_conv_system,-mid_conv_tool_change")
            // This variable beats --effort, so it is blank when the account names a level. Otherwise
            // "unset" sends no level at all and the server's own default applies: the CLI's default
            // is one the model's chat template may not have, and the server refuses every turn over it.
            put("CLAUDE_CODE_EFFORT_LEVEL", if ("--effort" in command.argv) "" else "unset")
            put("ANTHROPIC_MODEL", model.id)
            // Claude Code also uses its smaller model tiers for background work.
            put("ANTHROPIC_DEFAULT_OPUS_MODEL", model.id)
            put("ANTHROPIC_DEFAULT_SONNET_MODEL", model.id)
            put("ANTHROPIC_DEFAULT_HAIKU_MODEL", model.id)
            put("ANTHROPIC_SMALL_FAST_MODEL", model.id)
            model.maxContext?.let {
                put("CLAUDE_CODE_MAX_CONTEXT_TOKENS", it.toString())
                put("CLAUDE_CODE_MAX_OUTPUT_TOKENS", replyAllowance(it).toString())
                put("CLAUDE_CODE_FILE_READ_MAX_OUTPUT_TOKENS", readAllowance(it).toString())
            }
        }
        val settings = model.maxContext?.takeUnless { choosesOutput(account, projectDir) }
            ?.let { listOf("--settings", """{"$OUTPUT_SETTING":${outputAllowance(it)}}""") }.orEmpty()
        return command.copy(
            argv = command.argv.take(1) + listOf("--model", model.id) + settings + command.argv.drop(1),
            env = command.env + environment,
        )
    }
}
