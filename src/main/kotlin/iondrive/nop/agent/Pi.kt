package iondrive.nop.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Empty text leaves Pi's own prompt selection alone, including any project configuration. */
@Serializable
data class PiPrompt(val text: String = "", val replace: Boolean = false)

/** Pi is a harness for a run. The account still identifies the model server and quota. */
internal object Pi {
    private const val CODEX = "openai-codex"
    private const val LOCAL = "nop-local"
    const val SESSIONS = ".pi/sessions"

    // A Pi session is opened by file name. Keep its namespace in the resume id so every
    // restore path (including an adopted PTY) can tell which CLI owns the file.
    private val idPattern = Regex("pi-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")
    fun owns(id: String?): Boolean = id != null && idPattern.matches(id)

    fun transcript(home: Path, id: String): Path {
        require(owns(id))
        return home.resolve(SESSIONS).resolve("$id.jsonl")
    }

    // A separate profile ignores any login from an older Pi run. Only the selected
    // native Codex home supplies credentials, including after a resume or handover.
    internal fun profile(account: Account, id: String): Path =
        if (account.provider == Provider.Local) account.homePath.resolve(".pi/local").resolve(id)
        else account.homePath.resolve(".pi/nop-codex")

    fun signedIn(account: Account): Boolean = runCatching {
        val tokens = Json.parseToJsonElement(Files.readString(account.credentialFile)).obj()
            ?.get("tokens").obj() ?: return false
        !tokens["account_id"].str().isNullOrBlank() && !tokens["access_token"].str().isNullOrBlank()
    }.getOrDefault(false)

    fun requireCodexLogin(account: Account) {
        check(signedIn(account)) { "Sign in to Codex with ChatGPT for ${account.name} in Agent settings first." }
    }

    private fun codexExtension(home: Path): Path {
        val file = home.resolve(".pi/nop-codex.mjs")
        val source = checkNotNull(javaClass.getResourceAsStream("/iondrive/nop/agent/pi-codex.mjs"))
            .bufferedReader().use { it.readText() }
        val cli = CliTools.locate(Provider.OpenAI)?.toString() ?: "codex"
        AddressGuard.writeIfChanged(file, source.replace("\"@@CODEX@@\"", JsonPrimitive(cli).toString()), "rw-------")
        return file
    }

    private fun extension(root: Path) = root.resolve("bin/nop-pi.mjs")

    fun writeExtension(root: Path, python: String) {
        val source = checkNotNull(javaClass.getResourceAsStream("/iondrive/nop/agent/pi-hooks.mjs"))
            .bufferedReader().use { it.readText() }
        AddressGuard.writeIfChanged(extension(root), source.replace("\"@@PYTHON@@\"", JsonPrimitive(python).toString()), "rw-------")
    }

    fun command(account: Account, projectDir: File, seed: String?, resumeId: String?, isPrivate: Boolean): AgentCommand {
        require(account.provider.supportsPi)
        val id = resumeId ?: "pi-${UUID.randomUUID()}"
        val file = transcript(account.homePath, id)
        val argv = buildList {
            add(CliTools.locatePi()?.toString() ?: "pi")
            addAll(listOf("--agent-dir", profile(account, id).toString()))
            addAll(listOf("--session-dir", file.parent.toString(), "--session", file.toString()))
            addAll(listOf("--tui-mode", "regular"))
            if (account.provider == Provider.OpenAI) {
                addAll(listOf("--extension", codexExtension(account.homePath).toString()))
                val model = account.model?.takeUnless { it.isBlank() || it == DEFAULT_CHOICE }
                if (model == null) addAll(listOf("--models", "$CODEX/*"))
                else addAll(listOf("--provider", CODEX, "--model", model))
            }
            account.provider.reasoningLevels.firstOrNull { it.equals(account.reasoning, ignoreCase = true) }
                ?.let { addAll(listOf("--thinking", it)) }
            val prompt = Accounts.load().piPromptFor(projectDir.toPath())
            if (prompt.text.isNotBlank()) {
                // Pi accepts either literal text or a path. A file keeps the text out of argv
                // and prevents prompts that happen to name a file from reading it instead.
                // One per project, as projects sharing an account can start at the same moment.
                val path = account.homePath.resolve(".pi/nop-prompts")
                    .resolve(SharedMemory.projectFile(projectDir.toPath()).fileName).toAbsolutePath()
                writeAtomically(path, prompt.text)
                addAll(listOf(if (prompt.replace) "--system-prompt" else "--append-system-prompt", path.toString()))
            }
            if (isPrivate) {
                addAll(listOf("--offline", "--no-approve", "--no-extensions", "--no-mcp", "--no-skills",
                    "--no-context-files", "--append-system-prompt", PrivateRun.INSTRUCTIONS))
            } else {
                val hooks = extension(Accounts.dataRoot())
                if (Files.isRegularFile(hooks)) addAll(listOf("--extension", hooks.toString()))
            }
            seed?.takeIf(String::isNotBlank)?.let { addAll(listOf("--", it)) }
        }
        return AgentCommand(argv, mapOf("HOME" to account.home), id, isResume = resumeId != null)
    }

    /** A separate models.json per conversation keeps concurrent launches on their own endpoint. */
    fun prepareLocal(account: Account, command: AgentCommand, url: String, model: String, context: Int?): AgentCommand {
        val config = buildJsonObject {
            putJsonObject("providers") {
                putJsonObject(LOCAL) {
                    put("baseUrl", "$url/v1")
                    put("api", "openai-completions")
                    put("apiKey", "local")
                    putJsonObject("compat") { put("supportsReasoningEffort", true) }
                    putJsonArray("models") {
                        addJsonObject {
                            put("id", model)
                            if (command.argv.takeWhile { it != "--" }.contains("--thinking")) {
                                put("reasoning", true)
                                putJsonObject("thinkingLevelMap") {
                                    put("xhigh", "xhigh")
                                    put("max", "max")
                                }
                            }
                            context?.let {
                                put("contextWindow", it)
                                put("maxTokens", LocalModel.replyAllowance(it).coerceAtLeast(1))
                            }
                        }
                    }
                }
            }
        }
        val dir = profile(account, requireNotNull(command.nativeSessionId))
        Files.writeString(OwnerOnly.file(dir.resolve("models.json")), config.toString())
        return command.copy(argv = command.argv.take(1) + listOf("--provider", LOCAL, "--model", model) + command.argv.drop(1))
    }
}
