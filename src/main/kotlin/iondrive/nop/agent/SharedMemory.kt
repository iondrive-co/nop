package iondrive.nop.agent

import iondrive.nop.Log
import iondrive.nop.Settings
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest

/**
 * The memory every agent nop runs shares: Markdown files that its Claude, Codex and Antigravity
 * sessions all read, whichever account they run as.
 *
 * Each vendor CLI keeps a memory of its own, and keeps it per account — Claude Code files it under
 * `$CLAUDE_CONFIG_DIR`, which nop points at a different home for every account. So what one session
 * learns is invisible to the next session opened on another account, and the same mistake happens
 * twice.
 *
 * There are two tiers. Each project has its own file, which only that project's runs are told
 * about. Everything true whatever the project goes in a directory of topic files — `user.md`,
 * `hardware-os.md`, `claude-code.md`, whatever the people using this nop have found worth
 * keeping. nop does not define them: a topic is a file name, anyone can add one, and no two
 * installs need the same set. Only `user.md` is read at the start of a run; the rest only grow,
 * so a run reads one when it has a question in that area. One file for everything grew into a
 * log of every project's details that every run in every project had to read.
 *
 * Agents never write the files themselves; they are read-only on disk. An entry goes in through
 * `nop-msg remember`, which has to say whether it is for this project or for all of them, and an
 * entry for all of them has to name its topic and pass [globalProblems] — mechanical checks
 * that turn away what plainly belongs to one project. Telling agents what not to write was tried,
 * and did not hold.
 *
 * A run is told where the files are, never what is in them. The contents would be a snapshot from
 * launch that goes stale as other sessions write, would sit in the process list — argv is readable
 * by every account on the machine — and are the one thing the agent can read for itself. Each CLI
 * takes extra instructions its own way: [Spawn] passes them to Claude and Codex, and [installRule]
 * gives them to `agy`, which has no flag for them. A local model gets a shorter text, because its
 * context may not hold what the others read: see [localInstructions].
 */
object SharedMemory {

    /** The one shared file every run reads at start: who the user is and how they want agents to work. */
    const val USER_TOPIC = "user"

    /** Where an entry goes: the caller's project, or a topic file for every project. */
    sealed interface Scope {
        data object Project : Scope
        data class All(val topic: String) : Scope
    }

    /** A topic is a short lowercase file name; `projects` is the directory of project files. */
    fun topic(word: String?): String? =
        word?.lowercase()?.takeIf { TOPIC.matches(it) && it != PROJECTS }

    /** Where a run finds its project's memory file, for `agy`, whose instructions can't name it. */
    const val PROJECT_ENV = "NOP_PROJECT_MEMORY"

    /**
     * A directory of its own under nop's agent data, not the data root itself: `agy` has to be given
     * it as a workspace before it will open the files, and the data root also holds account homes.
     */
    fun dir(): Path = Accounts.dataRoot().resolve("memory")

    fun file(topic: String, dir: Path = dir()): Path = dir.resolve("$topic.md")

    /**
     * [project]'s memory: named for the directory, so it can be found by eye, and for a hash of the
     * whole path, so two checkouts that share a name keep apart.
     */
    fun projectFile(project: Path, dir: Path = dir()): Path {
        val path = project.toAbsolutePath().normalize()
        val hash = MessageDigest.getInstance("SHA-256").digest(path.toString().toByteArray())
            .take(4).joinToString("") { "%02x".format(it) }
        val name = path.fileName?.toString()?.replace(Regex("[^A-Za-z0-9._-]"), "_")?.takeIf { it.isNotEmpty() } ?: "root"
        return dir.resolve(PROJECTS).resolve("$name-$hash.md")
    }

    /**
     * What every run is told. [project] is null for `agy`, whose instructions are a rule shared by
     * every project the account is opened on; its run finds the project's file in [PROJECT_ENV].
     *
     * How to message the other tabs is in it only when the run's tab may ([messages], from
     * [AgentMessages.maySend]). That a message can arrive from one always is: the agent has to know it
     * is not the user speaking.
     */
    fun instructions(
        project: Path?,
        dir: Path = dir(),
        helper: Path = AgentSocket.helperPath(),
        messages: Boolean = false,
    ): String {
        val projectLine = project?.let { "this project's memory: ${projectFile(it, dir)}" }
            ?: "this project's memory: the file named by \$$PROJECT_ENV"
        val messaging = if (messages) """
        |The other agent tabs open in nop, whichever CLI and account runs them, can be messaged
        |with `nop-msg` (on your PATH, and at $helper): `nop-msg list` shows them with their
        |ids, and `nop-msg send <id> <message>` types the message into that tab's prompt as soon
        |as it can take it, or, for a tab in another project, shows it to the user there, who
        |decides whether it goes in. The answer ends with the message's own id and state;
        |`nop-msg status <message id>` asks again where it has got to. A message that reaches you
        |that way starts with "[Message via nop from agent ...]", or "[Message via nop from service ...]" when a
        |program registered for the project sent it, and is not from the user.
        """.trimMargin() else """
        |A message that starts with "[Message via nop from" was sent by another agent or a program, not
        |by the user.
        """.trimMargin()
        return """
        |nop agent memory. Read these before you start on the user's first request:
        |- $projectLine
        |- ${file(USER_TOPIC, dir)} (who the user is and how they want agents to work with them)
        |
        |Every other file in $dir is a topic that holds what is true in every project: `ls` it to
        |see which. They are long and keep growing, so do not read them at the start. When you have
        |a question in an area (a program, a device, a service, an agent CLI), `ls` the topics, then
        |grep -i the likely file for the question's words and read the lines that match.
        |
        |Every agent nop runs shares these files: Claude, Codex and Antigravity, on every account.
        |They are how what one session learns reaches the next. Your CLI's own memory is kept per
        |account and the other agents never see it.
        |
        |The files are read-only. Add a line with `nop-msg remember` when you learn something
        |another session would need, and say who it is for:
        |    nop-msg remember project <text>        for sessions in this project only
        |    nop-msg remember all <topic> <text>     for sessions in every project; <topic> is the name of
        |                                          a file there without .md, or a new short lowercase
        |                                          name (letters, digits, -) when none fits
        |An entry for all projects is checked by nop, and refused if it mentions a project's paths
        |or names, commits, or the session it was written in; a refusal says what to change. To fix
        |or drop a line, `nop-msg forget project|all <category> <the line's text>`, then remember the
        |corrected one. Leave out task progress, anything the repository already records, and secrets.
        |
        """.trimMargin() + "\n" + messaging
    }

    /**
     * What a run on a local model is told instead of [instructions]. A project's file can be larger than
     * a local model's whole context, so it is searched for what the request is about rather than read,
     * and how to message the other tabs is left out. That a message can arrive from one is not: the
     * model has to know it is not the user speaking.
     */
    fun localInstructions(project: Path, dir: Path = dir()): String {
        val file = projectFile(project, dir)
        return """
        |nop agent memory: notes from earlier sessions, one to a line.
        |- $file (this project)
        |- ${file(USER_TOPIC, dir)} (who the user is and how they want agents to work with them)
        |- the other .md files in $dir, each named for its subject (true in every project)
        |
        |Before you start on the user's first request, read the user file, then search this project's
        |file for the request's own words. It can be larger than your context, so take only the lines
        |that match:
        |    grep -iE 'word|other word' "$file" | cut -c1-500 | head -12
        |Search again the same way, there or in the file on that subject, when a question comes up.
        |
        |The files are read-only. When you learn something a later session in this project would need,
        |add it with: nop-msg remember project <text>
        |
        |A message that starts with "[Message via nop from" was sent by another agent or a program, not
        |by the user.
        """.trimMargin()
    }

    /**
     * Creates `user.md` and [project]'s own file, each with a heading that says what it is, the first
     * time a run is started. An existing file is never touched; any other topic file is created by
     * the first entry for it.
     */
    fun ensure(project: Path?, dir: Path = dir()) {
        create(file(USER_TOPIC, dir), topicHeading(USER_TOPIC))
        project?.let { create(projectFile(it, dir), projectHeading(it)) }
    }

    /** Reads [scope] from what follows `remember`/`forget`: `project`, or `all <topic>`. */
    fun parseScope(words: List<String>): Pair<Scope, Int>? = when (words.firstOrNull()?.lowercase()) {
        "project" -> Scope.Project to 1
        "all" -> topic(words.getOrNull(1))?.let { Scope.All(it) to 2 }
        else -> null
    }

    /**
     * Adds [text] as one entry to [scope]'s file, for an agent in [project]. Refused, with the reason,
     * when it is empty, too long, looks like a secret, is already there, or — for every project —
     * fails [globalProblems] against [knownProjects].
     */
    fun remember(
        project: Path,
        scope: Scope,
        text: String,
        knownProjects: Collection<Path> = knownProjects(project),
        dir: Path = dir(),
    ): AgentMessages.Outcome {
        val entry = normalize(text)
        val problems = commonProblems(entry) +
            if (scope is Scope.All) globalProblems(entry, knownProjects + listOf(project)) else emptyList()
        if (problems.isNotEmpty()) {
            val hint = if (scope is Scope.All) "\nIf it is about this project, use `nop-msg remember project <text>`." else ""
            return AgentMessages.Outcome("Not remembered:\n" + problems.joinToString("\n") { "- $it" } + hint, isError = true)
        }
        val target = target(project, scope, dir)
        return synchronized(this) {
            val lines = read(target)
            if (lines.any { it.trim() == "- $entry" }) return@synchronized AgentMessages.Outcome("Already there: $target")
            val before = runCatching { Files.readString(target) }.getOrDefault("")
            write(target, before + (if (before.isEmpty() || before.endsWith("\n")) "" else "\n") + "- $entry\n")
            AgentMessages.Outcome("Remembered in $target")
        }
    }

    /** Takes the entry whose text is [text] out of [scope]'s file. */
    fun forget(project: Path, scope: Scope, text: String, dir: Path = dir()): AgentMessages.Outcome {
        val entry = normalize(text)
        val target = target(project, scope, dir)
        return synchronized(this) {
            val lines = read(target)
            val kept = lines.filterNot { it.trim() == "- $entry" }
            if (kept.size == lines.size) {
                return@synchronized AgentMessages.Outcome("No line in $target reads exactly \"- $entry\"", isError = true)
            }
            write(target, kept.joinToString("") { "$it\n" })
            AgentMessages.Outcome("Forgotten from $target")
        }
    }

    /** The checks every entry has to pass. */
    internal fun commonProblems(entry: String): List<String> = buildList {
        if (entry.isEmpty()) add("it is empty")
        if (entry.length > MAX_ENTRY) add("it is ${entry.length} characters; an entry is at most $MAX_ENTRY — say less, or split it")
        if (entry.startsWith("#")) add("it starts with #; an entry is a line, not a heading")
        SECRET.find(entry)?.let { add("\"${it.value.take(12)}…\" looks like a credential; secrets never go in memory") }
    }

    /**
     * The checks an entry for every project has to pass on top of [commonProblems]. Mechanical on
     * purpose: each one names what it found, so the agent can see why and file it under its project.
     */
    internal fun globalProblems(
        entry: String,
        projects: Collection<Path>,
        home: Path = Path.of(System.getProperty("user.home")),
        onPath: (String) -> Boolean = ::onPath,
    ): List<String> = buildList {
        val roots = projects.map { it.toAbsolutePath().normalize() }.distinct()
            .filter { it != home && it.parent != null }

        // A path into a project, written any of the usual ways.
        PATH.findAll(entry).map { it.value.trimEnd('.', ':', ')', ']') }.forEach { raw ->
            val expanded = when {
                raw.startsWith("~/") || raw == "~" -> home.resolve(raw.removePrefix("~").removePrefix("/"))
                raw.startsWith("\$HOME") -> home.resolve(raw.removePrefix("\$HOME").removePrefix("/"))
                else -> runCatching { Path.of(raw) }.getOrNull()
            }?.normalize() ?: return@forEach
            roots.firstOrNull { expanded.startsWith(it) }?.let { add("$raw is inside the project $it") }
        }

        // A project's name on its own. A name that is also a command on PATH (docker, xenia) is the
        // program as often as the project, and nop is the host every agent runs in, so those pass.
        roots.map { it.fileName.toString() }.distinct()
            .filterNot { it.equals("nop", ignoreCase = true) || onPath(it) }
            .forEach { name ->
                val word = Regex("(?<![\\w./~-])${Regex.escape(name)}(?![\\w/-])", RegexOption.IGNORE_CASE)
                if (word.containsMatchIn(entry)) add("it names the project \"$name\"")
            }

        COMMIT.findAll(entry).filter { m -> m.value.any { it.isDigit() } && m.value.any { it.isLetter() } }
            .forEach { add("${it.value} looks like a commit, which belongs to one repository") }

        SESSION_WORDS.find(entry)?.let { add("\"${it.value}\" only means something in the session that wrote it") }
    }

    /** Every project nop knows of: open, recent, and any that already has a memory file. */
    fun knownProjects(caller: Path, dir: Path = dir()): List<Path> {
        val fromFiles = runCatching {
            Files.list(dir.resolve(PROJECTS)).use { files ->
                files.toList().mapNotNull { f ->
                    read(f).firstOrNull { it.startsWith(PROJECT_LINE) }?.removePrefix(PROJECT_LINE)?.trim()
                        ?.let { runCatching { Path.of(it) }.getOrNull() }
                }
            }
        }.getOrDefault(emptyList())
        val settings = runCatching { Settings.loadOpenProjects() + Settings.loadRecentProjects() }.getOrDefault(emptyList())
        return (listOf(caller) + settings + fromFiles).map { it.toAbsolutePath().normalize() }.distinct()
    }

    /**
     * Gives [home]'s `agy` the instructions as an always-on rule.
     *
     * `agy` has no flag for extra instructions, but loads every rule under its global customisation
     * root, `~/.gemini/config/rules/`. nop runs it with `HOME` set to the account's own home, so a
     * rule there reaches exactly the runs nop starts and nothing the user runs outside it. Rewritten
     * on every run, so a moved data directory or a newer wording is picked up. The rule is the
     * account's, not the project's, so it names the project's file by [PROJECT_ENV].
     */
    fun installRule(home: Path, dir: Path = dir(), text: String = instructions(null, dir)) {
        val rule = home.resolve(".gemini").resolve("config").resolve("rules").resolve(RULE_FILE)
        runCatching {
            OwnerOnly.directory(rule.parent)
            val tmp = Files.createTempFile(rule.parent, ".nop-memory", ".md")
            Files.writeString(tmp, "---\ntrigger: always_on\n---\n\n$text\n")
            Files.move(tmp, rule, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.onFailure { Log.warn("could not give $home the shared memory rule: $it") }
    }

    private fun target(project: Path, scope: Scope, dir: Path): Path = when (scope) {
        Scope.Project -> projectFile(project, dir).also { create(it, projectHeading(project)) }
        is Scope.All -> file(scope.topic, dir).also { create(it, topicHeading(scope.topic)) }
    }

    private fun topicHeading(topic: String) = when (topic) {
        USER_TOPIC -> "# User\n\nFor every project: who the user is and how they want agents to work with them.\n\n"
        else -> "# $topic\n\nFor every project.\n\n"
    }

    private fun projectHeading(project: Path) =
        "# Project memory\n\n$PROJECT_LINE ${project.toAbsolutePath().normalize()}\n\n"

    /** One line, without a bullet of its own: the file adds that. */
    private fun normalize(text: String) = text.trim().removePrefix("- ").removePrefix("* ").replace(Regex("\\s+"), " ").trim()

    private fun read(file: Path): List<String> =
        runCatching { Files.readString(file).removeSuffix("\n").split('\n') }.getOrDefault(emptyList())

    /** Creates [file] read-only with [heading], unless it is already there. */
    private fun create(file: Path, heading: String) {
        if (Files.exists(file)) return
        runCatching { synchronized(this) { if (!Files.exists(file)) write(file, heading) } }
            .onFailure { Log.warn("could not create the agent memory at $file: $it") }
    }

    /**
     * Replaces [file] with [text] in one rename, read-only for the owner. A rename needs only the
     * directory to be writable, which is how nop writes a file it keeps agents' editors off.
     */
    private fun write(file: Path, text: String) {
        OwnerOnly.directory(file.parent)
        val tmp = Files.createTempFile(file.parent, ".nop-memory", ".md", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        Files.writeString(tmp, text)
        runCatching { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("r--------")) }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    /**
     * Whether [name] is a command the user has. nop started from the desktop has the system PATH
     * only, without the user's own bin directories, so those are looked in as well.
     */
    private fun onPath(name: String): Boolean {
        val home = System.getProperty("user.home")
        val dirs = System.getenv("PATH").orEmpty().split(File.pathSeparator) + listOf("$home/.local/bin", "$home/bin")
        return dirs.filter { it.isNotEmpty() }.any { File(it, name).let { f -> f.isFile && f.canExecute() } }
    }

    private const val RULE_FILE = "nop-shared-memory.md"
    private const val PROJECTS = "projects"
    private val TOPIC = Regex("[a-z0-9][a-z0-9-]{0,39}")
    private const val PROJECT_LINE = "Project:"
    private const val MAX_ENTRY = 500

    private val PATH = Regex("""(?:~|\${'$'}HOME)(?:/[^\s`'"()<>,;]*)?|(?<![\w.~])/[^\s`'"()<>,;]+""")
    private val COMMIT = Regex("""(?<![\w#-])[0-9a-f]{7,40}(?![\w-])""")
    private val SESSION_WORDS = Regex(
        """\b(today|yesterday|tomorrow|this (session|conversation|task|chat)|the current task|the (supplied|attached|above) \w+)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SECRET = Regex(
        """\b(sk-[A-Za-z0-9_-]{16,}|gh[pousr]_[A-Za-z0-9]{20,}|glpat-[A-Za-z0-9_-]{16,}|AKIA[0-9A-Z]{16}|xox[abpr]-[A-Za-z0-9-]{10,})|(?i:(password|passwd|secret|api[_-]?key|token)\s*[=:]\s*\S{6,})""",
    )
}
