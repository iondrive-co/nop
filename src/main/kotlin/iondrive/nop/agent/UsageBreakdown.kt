package iondrive.nop.agent

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/** Time scope for the usage breakdown. */
enum class UsageScope(val label: String, val duration: Duration) {
    Session5h("Active session", Duration.ofHours(5)),
    Weekly7d("Current week", Duration.ofDays(7)),
}

/** Percentage share and token count for a specific model tier (e.g. GPT-6 Astra, GPT-6.1 Sol). */
data class ModelShare(
    val model: String,
    val displayName: String,
    val tokens: Long,
    val percent: Double,
)

/** One task or session that consumed quota in this window. */
data class SessionBreakdownItem(
    val sessionId: String,
    val title: String,
    val projectPath: String,
    val tokens: Long,
    val steps: Int,
    val percent: Double,
    val models: List<String>,
    val lastActiveAt: Instant,
)

/** Usage metrics for one period (either the active quota window or historical activity). */
data class PeriodBreakdown(
    val totalTokens: Long,
    val totalSteps: Int,
    val models: List<ModelShare>,
    val sessions: List<SessionBreakdownItem>,
)

/** Complete usage breakdown for one account in the selected time scope. */
data class AccountBreakdown(
    val account: Account,
    val reading: UsageReading?,
    val windowStart: Instant,
    val resetsAt: Instant?,
    val currentPeriod: PeriodBreakdown,
    val historicalPeriod: PeriodBreakdown,
) {
    val totalTokens: Long get() = currentPeriod.totalTokens
    val totalSteps: Int get() = currentPeriod.totalSteps
    val models: List<ModelShare> get() = currentPeriod.models
    val sessions: List<SessionBreakdownItem> get() = currentPeriod.sessions
}

/**
 * Aggregates turn-by-turn metrics across nop session logs and native transcripts to reveal
 * which agent, session and model consumed what portion of an account's quota.
 *
 * Clearly separates activity in the active quota window (since the last reset) from historical
 * activity that occurred before the reset (up to 30 days prior).
 */
object UsageBreakdown {
    private val json = Json { ignoreUnknownKeys = true }

    /** Determines the start of the current quota period for [account] based on vendor reset timing. */
    fun windowStartFor(
        account: Account,
        reading: UsageReading?,
        scope: UsageScope,
        now: Instant = Instant.now(),
    ): Instant {
        val window = when (scope) {
            UsageScope.Session5h -> reading?.session
            UsageScope.Weekly7d -> reading?.weekly
        }
        val defaultSpan = scope.duration
        val resetsAt = window?.resetsAt
        val length = window?.length ?: defaultSpan

        if (resetsAt != null) {
            val calculated = if (now.isAfter(resetsAt)) {
                resetsAt
            } else {
                resetsAt.minus(length)
            }
            return if (calculated.isAfter(now)) now.minus(defaultSpan) else calculated
        }
        return now.minus(defaultSpan)
    }

    /** Formats a window start timestamp into a human-friendly string (e.g. "Fri, Oct 2 at 9:15 AM"). */
    fun formatPeriodStart(start: Instant, now: Instant = Instant.now()): String {
        val zone = ZoneId.systemDefault()
        val startDt = start.atZone(zone)
        val nowDt = now.atZone(zone)
        val timeFormatter = DateTimeFormatter.ofPattern("h:mm a")
        val dateFormatter = DateTimeFormatter.ofPattern("EEE, MMM d 'at' h:mm a")

        val daysDiff = Duration.between(start, now).toDays()
        return if (daysDiff < 1 && startDt.dayOfYear == nowDt.dayOfYear) {
            "today at " + startDt.format(timeFormatter)
        } else if (daysDiff < 2 && startDt.dayOfYear == nowDt.minusDays(1).dayOfYear) {
            "yesterday at " + startDt.format(timeFormatter)
        } else {
            startDt.format(dateFormatter)
        }
    }

    /**
     * What every transcript and session log has shown so far: see [UsageLedger]. Every caller
     * shares it, so the second scope, the next poll and a reopened dialog read only what the
     * files gained in between.
     */
    internal val ledger = UsageLedger()

    /** Computes the breakdown for all [accounts] within [scope]. Blocking; reads transcripts. */
    fun compute(
        accounts: List<Account>,
        readings: Map<String, UsageReading>,
        scope: UsageScope,
        now: Instant = Instant.now(),
        nopSessionsDir: Path = EventLog.sessionsDir(),
    ): Map<String, AccountBreakdown> {
        val historyDuration = Duration.ofDays(30)
        val historyCutoff = now.minus(historyDuration)
        val historyCutoffMs = historyCutoff.toEpochMilli()
        val historyCutoffSec = historyCutoff.epochSecond

        val windowStarts = accounts.associate { acc ->
            acc.name to windowStartFor(acc, readings[acc.name], scope, now)
        }
        val windowStartsMs = windowStarts.mapValues { it.value.toEpochMilli() }
        val windowStartsSec = windowStarts.mapValues { it.value.epochSecond }

        val currentStatsByAccount = mutableMapOf<String, MutableMap<String, MutableSessionStat>>()
        val historicalStatsByAccount = mutableMapOf<String, MutableMap<String, MutableSessionStat>>()

        synchronized(ledger) {
            // 1. nop's own session logs: every run of every tab, whichever account it ran on.
            val seenNativeIds = mutableSetOf<String>()
            val logs = recentFiles(nopSessionsDir, 1, historyCutoffMs) { it.endsWith(".jsonl") }
            ledger.retain(nopSessionsDir, logs.toSet())
            for (file in logs) {
                val entry = ledger.refresh(file, UsageLedger.Kind.NopLog) ?: continue
                seenNativeIds += entry.nativeIds
                val sessionId = file.fileName.toString().removeSuffix(".jsonl")
                entry.forEachRow { account, model, tokens, turns, lastAt ->
                    val windowStart = account?.let { windowStartsMs[it] } ?: return@forEachRow
                    if (lastAt < historyCutoffMs) return@forEachRow
                    val target = if (lastAt >= windowStart) currentStatsByAccount else historicalStatsByAccount
                    target.getOrPut(account) { mutableMapOf() }
                        .getOrPut(sessionId) {
                            MutableSessionStat(sessionId, entry.projectPath, entry.title ?: entry.firstPrompt)
                        }
                        .add(model, tokens, turns, lastAt)
                }
            }

            // 2. Native transcripts, for the work no nop tab drove (headless and delegated workers).
            for (account in accounts) {
                val startMs = windowStartsMs.getValue(account.name)
                val stats = { id: String, entry: UsageLedger.Entry, title: String ->
                    nativeStats(account.name, id, title, entry, startMs, historyCutoffMs, currentStatsByAccount, historicalStatsByAccount)
                }
                when (account.provider) {
                    Provider.Anthropic -> {
                        val root = account.homePath.resolve("projects")
                        val read = mutableSetOf<Path>()
                        for (file in recentFiles(root, 2, historyCutoffMs) { it.endsWith(".jsonl") }) {
                            val nativeId = file.fileName.toString().removeSuffix(".jsonl")
                            if (nativeId in seenNativeIds) continue
                            val entry = ledger.refresh(file, UsageLedger.Kind.Claude) ?: continue
                            read.add(file)
                            stats(nativeId, entry, entry.firstPrompt ?: nativeId.take(8))
                        }
                        ledger.retain(root, read)
                    }
                    Provider.OpenAI -> {
                        val root = account.homePath.resolve(".codex").resolve("sessions")
                        val read = mutableSetOf<Path>()
                        val files = recentFiles(root, 4, historyCutoffMs) { it.startsWith("rollout-") && it.endsWith(".jsonl") }
                        for (file in files) {
                            // A rollout's name ends with its thread id, so one a nop tab drove is
                            // passed over without opening it.
                            val stem = file.fileName.toString().removePrefix("rollout-").removeSuffix(".jsonl")
                            if (stem.length > THREAD_ID_LENGTH && stem[stem.length - THREAD_ID_LENGTH - 1] == '-' &&
                                stem.takeLast(THREAD_ID_LENGTH) in seenNativeIds
                            ) continue
                            val entry = ledger.refresh(file, UsageLedger.Kind.Codex) ?: continue
                            read.add(file)
                            val id = entry.threadId ?: stem
                            if (id !in seenNativeIds) stats(id, entry, "Codex task $id")
                        }
                        ledger.retain(root, read)
                    }
                    Provider.Antigravity -> Unit // Handled via conversation_summaries.db
                    Provider.Local -> Unit
                }
            }
        }

        // 3. For Antigravity accounts, query conversation_summaries.db
        val antigravitySummaries = mutableMapOf<String, Pair<List<SessionBreakdownItem>, List<SessionBreakdownItem>>>()
        for (account in accounts.filter { it.provider == Provider.Antigravity }) {
            val startSec = windowStartsSec[account.name] ?: (now.epochSecond - scope.duration.seconds)
            antigravitySummaries[account.name] = queryAntigravitySummaries(account, startSec, historyCutoffSec)
        }

        // 4. Assemble AccountBreakdown for each account
        val result = mutableMapOf<String, AccountBreakdown>()
        for (account in accounts) {
            val reading = readings[account.name]
            val winStart = windowStarts[account.name] ?: now.minus(scope.duration)
            val window = when (scope) {
                UsageScope.Session5h -> reading?.session
                UsageScope.Weekly7d -> reading?.weekly
            }

            if (account.provider == Provider.Antigravity) {
                val (currentItems, histItems) = antigravitySummaries[account.name]
                    ?: (emptyList<SessionBreakdownItem>() to emptyList())
                val currentPeriod = buildAntigravityPeriod(account, currentItems)
                val histPeriod = buildAntigravityPeriod(account, histItems)

                result[account.name] = AccountBreakdown(
                    account = account,
                    reading = reading,
                    windowStart = winStart,
                    resetsAt = window?.resetsAt,
                    currentPeriod = currentPeriod,
                    historicalPeriod = histPeriod,
                )
            } else {
                val currentMap = currentStatsByAccount[account.name].orEmpty()
                val histMap = historicalStatsByAccount[account.name].orEmpty()

                result[account.name] = AccountBreakdown(
                    account = account,
                    reading = reading,
                    windowStart = winStart,
                    resetsAt = window?.resetsAt,
                    currentPeriod = buildPeriodBreakdown(currentMap),
                    historicalPeriod = buildPeriodBreakdown(histMap),
                )
            }
        }

        return result
    }

    /** A Codex thread id, the UUID that ends a rollout's file name. */
    private const val THREAD_ID_LENGTH = 36

    /** The files under [root], at most [depth] down, named to [accept] and modified since [sinceMs]. */
    private fun recentFiles(root: Path, depth: Int, sinceMs: Long, accept: (String) -> Boolean): List<Path> {
        if (!Files.isDirectory(root)) return emptyList()
        return runCatching {
            Files.walk(root, depth).use { stream ->
                stream.filter {
                    accept(it.fileName.toString()) &&
                        runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) >= sinceMs
                }.toList()
            }
        }.getOrDefault(emptyList())
    }

    /** Adds one native transcript's turns to [account]'s current and historical sessions. */
    private fun nativeStats(
        account: String,
        id: String,
        title: String,
        entry: UsageLedger.Entry,
        windowStartMs: Long,
        historyCutoffMs: Long,
        currentStats: MutableMap<String, MutableMap<String, MutableSessionStat>>,
        historicalStats: MutableMap<String, MutableMap<String, MutableSessionStat>>,
    ) {
        val current = MutableSessionStat(id, entry.projectPath, title)
        val historical = MutableSessionStat(id, entry.projectPath, title)
        entry.forEachRow { _, model, tokens, turns, lastAt ->
            if (lastAt < historyCutoffMs) return@forEachRow
            (if (lastAt >= windowStartMs) current else historical).add(model, tokens, turns, lastAt)
        }
        if (current.totalTokens > 0) currentStats.getOrPut(account) { mutableMapOf() }[id] = current
        if (historical.totalTokens > 0) historicalStats.getOrPut(account) { mutableMapOf() }[id] = historical
    }

    private class MutableSessionStat(
        val sessionId: String,
        var projectPath: String? = null,
        var title: String? = null,
        var firstPrompt: String? = null,
        var totalTokens: Long = 0L,
        var turnCount: Int = 0,
        var lastActiveAtMs: Long = 0L,
        val modelTokens: MutableMap<String, Long> = mutableMapOf(),
    ) {
        fun add(model: String, tokens: Long, turns: Int, at: Long) {
            totalTokens += tokens
            turnCount += turns
            modelTokens[model] = (modelTokens[model] ?: 0L) + tokens
            if (at > lastActiveAtMs) lastActiveAtMs = at
        }
    }

    private fun queryAntigravitySummaries(
        account: Account,
        windowStartSec: Long,
        historyCutoffSec: Long,
    ): Pair<List<SessionBreakdownItem>, List<SessionBreakdownItem>> {
        val db = account.homePath.resolve(".gemini/antigravity-cli/conversation_summaries.db")
        if (!Files.isRegularFile(db)) return emptyList<SessionBreakdownItem>() to emptyList()

        return runCatching {
            val cmd = listOf(
                "sqlite3",
                db.toString(),
                "SELECT conversation_id, title, step_count, last_modified_time, workspace_uris FROM conversation_summaries WHERE last_modified_time >= datetime('now', '-30 days') ORDER BY last_modified_time DESC LIMIT 100;",
            )
            val process = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor(3, TimeUnit.SECONDS)

            val current = mutableListOf<SessionBreakdownItem>()
            val historical = mutableListOf<SessionBreakdownItem>()

            for (line in output.lineSequence()) {
                val parts = line.split('|')
                if (parts.size < 5) continue
                val cid = parts[0].trim()
                val title = parts[1].trim()
                val steps = parts[2].trim().toIntOrNull() ?: 0
                val mtimeStr = parts[3].trim()
                val urisStr = parts[4].trim()

                val mtime = runCatching { Instant.parse(mtimeStr.replace(" ", "T")) }.getOrNull() ?: continue
                if (mtime.epochSecond < historyCutoffSec) continue

                var proj = "unknown"
                runCatching {
                    val arr = json.parseToJsonElement(urisStr).jsonArray
                    val lastUri = arr.lastOrNull()?.jsonPrimitive?.content.orEmpty()
                    if (lastUri.startsWith("file://")) {
                        proj = lastUri.removePrefix("file://")
                    }
                }

                val item = SessionBreakdownItem(
                    sessionId = cid,
                    title = title.ifBlank { cid.take(8) },
                    projectPath = proj,
                    tokens = 0L,
                    steps = steps,
                    percent = 0.0,
                    models = listOf(account.model ?: "gemini-3.8-flash"),
                    lastActiveAt = mtime,
                )

                if (mtime.epochSecond >= windowStartSec) {
                    current.add(item)
                } else {
                    historical.add(item)
                }
            }

            current to historical
        }.getOrDefault(emptyList<SessionBreakdownItem>() to emptyList())
    }

    private fun buildAntigravityPeriod(account: Account, items: List<SessionBreakdownItem>): PeriodBreakdown {
        val totalSteps = items.sumOf { it.steps }
        val sessionsWithPercent = items.map { item ->
            val pct = if (totalSteps > 0) (item.steps.toDouble() / totalSteps) * 100.0 else 0.0
            item.copy(percent = pct)
        }.sortedByDescending { it.steps }

        val modelName = account.model ?: "gemini-3.8-flash"
        val models = if (totalSteps > 0) {
            listOf(ModelShare(modelName, formatModelName(modelName), totalSteps.toLong(), 100.0))
        } else {
            emptyList()
        }

        return PeriodBreakdown(
            totalTokens = 0L,
            totalSteps = totalSteps,
            models = models,
            sessions = sessionsWithPercent,
        )
    }

    private fun buildPeriodBreakdown(stats: Map<String, MutableSessionStat>): PeriodBreakdown {
        val totalTokens = stats.values.sumOf { it.totalTokens }
        val totalSteps = stats.values.sumOf { it.turnCount }

        val modelTotals = mutableMapOf<String, Long>()
        for (stat in stats.values) {
            for ((m, tok) in stat.modelTokens) {
                modelTotals[m] = (modelTotals[m] ?: 0L) + tok
            }
        }
        val models = modelTotals.map { (m, tok) ->
            val pct = if (totalTokens > 0) (tok.toDouble() / totalTokens) * 100.0 else 0.0
            ModelShare(m, formatModelName(m), tok, pct)
        }.sortedByDescending { it.tokens }

        val sessions = stats.values.map { stat ->
            val pct = if (totalTokens > 0) (stat.totalTokens.toDouble() / totalTokens) * 100.0 else 0.0
            SessionBreakdownItem(
                sessionId = stat.sessionId,
                title = stat.title ?: stat.firstPrompt ?: stat.sessionId.take(8),
                projectPath = stat.projectPath ?: "unknown",
                tokens = stat.totalTokens,
                steps = stat.turnCount,
                percent = pct,
                models = stat.modelTokens.keys.toList(),
                lastActiveAt = Instant.ofEpochMilli(stat.lastActiveAtMs),
            )
        }.sortedByDescending { it.tokens }

        return PeriodBreakdown(
            totalTokens = totalTokens,
            totalSteps = totalSteps,
            models = models,
            sessions = sessions,
        )
    }

    fun formatModelName(model: String): String = when (model.lowercase()) {
        "gpt-6-astra" -> "GPT-6 Astra"
        "gpt-6.1-sol" -> "GPT-6.1 Sol"
        "gpt-6-sol" -> "GPT-6 Sol"
        "gpt-5.6-sol" -> "GPT-5.6 Sol"
        "claude-opus-5-5" -> "Claude Opus 5.5"
        "claude-fable-5-1" -> "Claude Fable 5.1"
        "claude-sonnet-4-6" -> "Claude Sonnet 4.6"
        "claude-haiku-4-5" -> "Claude Haiku 4.5"
        "gemini-3.8-flash" -> "Gemini 3.8 Flash"
        "gemini-3.8-pro" -> "Gemini 3.8 Pro"
        else -> model
    }

    fun formatTokens(tokens: Long): String = when {
        tokens >= 1_000_000_000L -> "%.1fB".format(tokens / 1_000_000_000.0)
        tokens >= 1_000_000L -> "%.1fM".format(tokens / 1_000_000.0)
        tokens >= 1_000L -> "%.1fK".format(tokens / 1_000.0)
        else -> tokens.toString()
    }
}
