package iondrive.nop.agent

import iondrive.nop.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Whatever nop has to put in a vendor's own config before its TUI will run.
 *
 * Claude Code decides whether to show its first-run flow — theme picker, then sign in — from
 * `hasCompletedOnboarding` in `$CLAUDE_CONFIG_DIR/.claude.json`, and not from whether it has a
 * usable token. A home that has only ever run the CLI headless (`-p` skips onboarding entirely) has
 * a perfectly good `.credentials.json` and no such flag, so launching it interactively would ask
 * the user to sign in to an account that is already signed in — which looks exactly like a launcher
 * that lost your login.
 *
 * So nop sets the flag, and only when there are credentials beside it to make it true. An account
 * that has genuinely never signed in still gets the real flow, because for that account the flow is
 * the right answer.
 *
 * It sets one other thing while it is there: that Claude Code's diff sidebar starts closed. See
 * [DIFF_SIDEBAR_KEY].
 */
internal object VendorConfig {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private const val SKIP_BYPASS_KEY = "skipDangerousModePermissionPrompt"
    private const val TRUSTED_KEY = "hasTrustDialogAccepted"

    private const val ONBOARDING_KEY = "hasCompletedOnboarding"

    /**
     * Whether Claude Code opens its changed-files pane beside the transcript.
     *
     * Left unset, the CLI opens that pane by itself as soon as the terminal is wide enough and the
     * directory is a repository — which an agent pane in nop always is, so every session came up
     * with a second diff squeezed in beside the conversation, next to nop's own Diff tab that exists
     * to show the same thing without taking the TUI's width. `false` keeps it shut.
     *
     * Written only when the key is missing. `/diff` still opens the pane and writes the answer here
     * itself, so a user who asks for it in some account keeps it there: this is a default, not a
     * rule nop re-imposes on every launch.
     */
    private const val DIFF_SIDEBAR_KEY = "diffSidebarOpen"

    /**
     * Does whatever [account]'s provider needs before an interactive run. Safe to call every time.
     * [messages] is as [Spawn.command] takes it, for the CLI whose instructions are written here.
     */
    fun prepareForInteractive(account: Account, isPrivate: Boolean = false, messages: Boolean = false) {
        when (account.provider) {
            Provider.Local -> settle(account.homePath.resolve(".claude.json"))
            Provider.Anthropic -> {
                if (!Files.isRegularFile(account.credentialFile)) return
                settle(account.homePath.resolve(".claude.json"))
            }
            // The same first-run problem and more besides — which token store the CLI will use is
            // also decided at startup, and that decision is what isolates the account at all. Then
            // the shared memory's instructions, which this CLI takes only as a rule in its home.
            Provider.Antigravity -> {
                Antigravity.prepareHome(account)
                // One file for every tab on the account, so it says what the last one started may do.
                SharedMemory.installRule(
                    account.homePath,
                    text = if (isPrivate) PrivateRun.INSTRUCTIONS else SharedMemory.instructions(null, messages = messages),
                )
            }
            // Codex defaults modern models to "priority" (Fast mode) when service_tier is unset in
            // config.toml. Settle config.toml so it defaults to standard processing unless opted in.
            Provider.OpenAI -> {
                if (!Files.isRegularFile(account.credentialFile)) return
                settleCodex(account.homePath.resolve(".codex").resolve("config.toml"))
            }
        }
    }

    /**
     * Gives the empty home of a private session in [projectDir] the answers [from] already has to what
     * Claude Code and Codex ask the first time: whether the folder is trusted, and whether running
     * without permission prompts is understood. A question not answered there is still asked. The model
     * and reasoning the CLI was left on come too, being what "default" means on the account's card.
     *
     * Only those. The rest of the settings name hooks and servers, which are programs to run.
     */
    internal fun carryAnswers(from: Account, to: Account, projectDir: Path) {
        fun read(home: Path, name: String): JsonObject? =
            runCatching { json.parseToJsonElement(Files.readString(home.resolve(name))).obj() }.getOrNull()
        fun write(name: String, value: JsonObject) =
            Files.writeString(OwnerOnly.file(to.homePath.resolve(name)), json.encodeToString(JsonObject.serializer(), value))

        // Once per home: a later run in the same tab has what the CLI has put there since.
        if (from.provider == Provider.OpenAI) return carryCodexAnswers(from, to, projectDir)
        if (!from.provider.usesClaude || Files.exists(to.homePath.resolve(".claude.json"))) return
        runCatching {
            val settings = read(from.homePath, "settings.json").orEmpty().filterKeys { it in CARRIED_SETTINGS }
            if (settings.isNotEmpty()) write("settings.json", JsonObject(settings))
            val trusted = read(from.homePath, ".claude.json")?.get("projects").obj().orEmpty().filter { (path, project) ->
                project.obj()?.get(TRUSTED_KEY)?.bool() == true && projectDir.startsWith(Path.of(path))
            }.keys
            write(".claude.json", buildJsonObject {
                put("projects", buildJsonObject { trusted.forEach { put(it, buildJsonObject { put(TRUSTED_KEY, true) }) } })
            })
        }.onFailure { Log.warn("could not carry ${from.name}'s answers into a private session: $it") }
    }

    /**
     * Adds Claude Code's onboarding flag to [file], and the diff sidebar's default if it has none,
     * leaving every other key exactly as it was.
     *
     * This is someone else's config: the rewrite re-reads the whole document, adds only what is
     * missing, and lands through a temp file and an atomic rename, so a crash mid-write cannot cost
     * the user their CLI settings. A file that already says both is not touched at all. A file that
     * can't be read is left alone — writing a fresh one over something unparseable would turn a
     * puzzling prompt into lost configuration.
     */
    private fun settle(file: Path) {
        val existing = if (Files.isRegularFile(file)) {
            runCatching { json.parseToJsonElement(Files.readString(file)).obj() }.getOrNull()
                ?: return Log.warn("left $file alone: it is not readable as JSON")
        } else {
            JsonObject(emptyMap())
        }
        val missing = buildMap {
            if (existing[ONBOARDING_KEY]?.bool() != true) put(ONBOARDING_KEY, JsonPrimitive(true))
            if (DIFF_SIDEBAR_KEY !in existing) put(DIFF_SIDEBAR_KEY, JsonPrimitive(false))
        }
        if (missing.isEmpty()) return

        runCatching {
            val next = buildJsonObject {
                existing.forEach { (k, v) -> put(k, v) }
                missing.forEach { (k, v) -> put(k, v) }
            }
            OwnerOnly.directory(file.parent)
            val tmp = Files.createTempFile(file.parent, ".claude", ".json")
            Files.writeString(tmp, json.encodeToString(JsonObject.serializer(), next))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.onFailure { Log.warn("could not update $file: $it") }
    }

    private val CODEX_SERVICE_TIER_REGEX = Regex("""(?m)^\s*service_tier\s*=""")
    private val CODEX_FAST_OPT_OUT_REGEX = Regex("""(?m)^\s*fast_default_opt_out\s*=""")
    private val TOML_TABLE_HEADER_REGEX = Regex("""^\s*\[""")
    private val TOML_NOTICE_TABLE_REGEX = Regex("""^\s*\[notice\]\s*$""")

    /**
     * Ensures Codex defaults to standard speed rather than /fast mode, and suppresses the fast-mode
     * onboarding prompt across CLI updates.
     *
     * Codex's model descriptors specify `default_service_tier = "priority"` (Fast mode) for modern
     * models. When `service_tier` is unset in config.toml, sessions launch in /fast mode and burn
     * quota faster. Setting `service_tier = "default"` when missing keeps launches on the standard
     * tier, while `/fast` in the TUI still lets the user toggle it and persist their choice.
     * Setting `fast_default_opt_out = true` under `[notice]` prevents Codex from prompting to opt
     * into fast defaults when updated.
     */
    private fun carryCodexAnswers(from: Account, to: Account, projectDir: Path) {
        val file = to.homePath.resolve(".codex").resolve("config.toml")
        val real = from.homePath.resolve(".codex").resolve("config.toml")
        if (Files.exists(file) || !Files.isRegularFile(real)) return
        runCatching {
            val lines = Files.readString(real).lines()
            val firstTable = lines.indexOfFirst { TOML_TABLE_HEADER_REGEX.containsMatchIn(it) }.let { if (it < 0) lines.size else it }
            val defaults = lines.take(firstTable).filter { CODEX_DEFAULTS_REGEX.containsMatchIn(it) }
            val trusted = lines.indices.filter { at ->
                val path = CODEX_PROJECT_REGEX.find(lines[at])?.groupValues?.get(1) ?: return@filter false
                projectDir.startsWith(Path.of(path)) && lines.drop(at + 1)
                    .takeWhile { !TOML_TABLE_HEADER_REGEX.containsMatchIn(it) }.any { CODEX_TRUSTED_REGEX.containsMatchIn(it) }
            }.flatMap { listOf(lines[it], "trust_level = \"trusted\"") }
            OwnerOnly.directory(file.parent)
            Files.writeString(OwnerOnly.file(file), (defaults + trusted).joinToString("\n", postfix = "\n"))
        }.onFailure { Log.warn("could not carry ${from.name}'s answers into a private session: $it") }
    }

    private val CODEX_DEFAULTS_REGEX = Regex("""^\s*(model|model_reasoning_effort)\s*=""")
    private val CODEX_PROJECT_REGEX = Regex("""^\s*\[projects\.["'](.+)["']]""")
    private val CODEX_TRUSTED_REGEX = Regex("""^\s*trust_level\s*=\s*["']trusted["']""")
    private val CARRIED_SETTINGS = setOf(SKIP_BYPASS_KEY, "model", "effortLevel", "modelSettings")

    internal fun settleCodex(file: Path) {
        val existing = if (Files.isRegularFile(file)) {
            runCatching { Files.readString(file) }.getOrNull()
                ?: return Log.warn("left $file alone: it could not be read")
        } else {
            ""
        }

        val hasServiceTier = CODEX_SERVICE_TIER_REGEX.containsMatchIn(existing)
        val hasFastOptOut = CODEX_FAST_OPT_OUT_REGEX.containsMatchIn(existing)
        val hasModelNudgeOptOut = Regex("""(?m)^\s*hide_rate_limit_model_nudge\s*=""").containsMatchIn(existing)
        if (hasServiceTier && hasFastOptOut && hasModelNudgeOptOut) return

        runCatching {
            val lines = if (existing.isEmpty()) mutableListOf() else existing.lines().toMutableList()

            if (!hasServiceTier) {
                val firstTable = lines.indexOfFirst { TOML_TABLE_HEADER_REGEX.containsMatchIn(it) }
                if (firstTable >= 0) {
                    lines.add(firstTable, "service_tier = \"default\"")
                } else {
                    lines.add("service_tier = \"default\"")
                }
            }

            if (!hasFastOptOut) {
                val noticeIdx = lines.indexOfFirst { TOML_NOTICE_TABLE_REGEX.matches(it) }
                if (noticeIdx >= 0) {
                    lines.add(noticeIdx + 1, "fast_default_opt_out = true")
                } else {
                    if (lines.isNotEmpty() && lines.last().isNotBlank()) {
                        lines.add("")
                    }
                    lines.add("[notice]")
                    lines.add("fast_default_opt_out = true")
                }
            }

            if (!hasModelNudgeOptOut) {
                val noticeIdx = lines.indexOfFirst { TOML_NOTICE_TABLE_REGEX.matches(it) }
                if (noticeIdx >= 0) {
                    lines.add(noticeIdx + 1, "hide_rate_limit_model_nudge = true")
                } else {
                    lines.add("[notice]")
                    lines.add("hide_rate_limit_model_nudge = true")
                }
            }

            OwnerOnly.directory(file.parent)
            val tmp = Files.createTempFile(file.parent, ".config", ".toml")
            Files.writeString(tmp, lines.joinToString("\n", postfix = "\n"))
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            OwnerOnly.tighten(file)
        }.onFailure { Log.warn("could not update $file: $it") }
    }
}
