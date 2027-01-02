package iondrive.nop.agent

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import iondrive.nop.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * One rate-limit window: how much of it is spent, when it rolls over, and how long it runs for.
 *
 * [length] is the window's whole span — five hours, seven days — which is the piece that turns
 * [resetsAt] into a position: spent against elapsed is the comparison that says whether a quota is
 * being burnt faster than it refills, and neither number alone can make it. It is null only when
 * the provider didn't say.
 */
data class UsageWindow(val percent: Double, val resetsAt: Instant?, val length: Duration? = null) {
    /**
     * "3h 12m" until the window resets, "5d" when that is days out, or null when nothing said when
     * it is.
     *
     * The day form is for the weekly window, which resets up to a week away: "163h 12m" is a number
     * the reader has to divide before it says anything, and to the hour is not a precision anyone
     * plans a week's work to. The session window is always inside its five hours, so it keeps the
     * minutes — those are what "wait for the reset or switch account" turns on.
     */
    fun eta(now: Instant = Instant.now()): String? {
        val at = resetsAt ?: return null
        val seconds = Duration.between(now, at).seconds.coerceAtLeast(0)
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        return when {
            hours >= HOURS_IN_DAYS -> "${Math.round(hours / 24.0)}d"
            hours > 0 -> "${hours}h ${minutes}m"
            else -> "${minutes}m"
        }
    }

    /**
     * How far through the window the clock is, 0..1, or null when its span or its reset is unknown.
     *
     * The window started [length] before it resets — providers report the end, not the beginning —
     * so this is what is left subtracted from the whole. A window whose reset has already passed
     * reads as 1.0 rather than going negative: the next poll will have rolled it over.
     */
    fun elapsed(now: Instant = Instant.now()): Double? {
        val at = resetsAt ?: return null
        val span = length?.seconds?.takeIf { it > 0 } ?: return null
        val remaining = Duration.between(now, at).seconds.coerceIn(0, span)
        return (span - remaining).toDouble() / span
    }

    private companion object {
        /** Past two days, the day count is the answer — the same line [iondrive.nop.Ago] draws. */
        const val HOURS_IN_DAYS = 48
    }
}

/**
 * A limit an account has besides the session and weekly windows nop governs it by: another model
 * family's allowance on an Antigravity account, or a weekly cap on one Claude model.
 *
 * Shown, never acted on. None of them is the wall the account's own model runs into, so none of
 * them decides whether the account is spent.
 */
data class OtherLimit(val label: String, val window: UsageWindow)

/**
 * What one account's quota looks like right now.
 *
 * [asOf] is when the reading was *taken*, which for Claude is now and for Codex is whenever that
 * account last ran a session. The distinction matters enough to show: a Codex reading is a snapshot
 * left behind by the CLI, not an answer to a question nop asked.
 */
data class UsageReading(
    val session: UsageWindow?,
    val weekly: UsageWindow?,
    val asOf: Instant?,
    /** Set when the reading could not be taken at all — logged out, offline, never run. */
    val unavailable: String? = null,
    /**
     * Set when these are not a fresh answer: why the provider was not asked again or did not reply,
     * such as the usage API rate-limiting nop. The windows are the last good reading, if there was
     * one, and keep its [asOf]. A reading with no windows and only a note is still signed in. It is
     * not [unavailable], which the accounts dialog shows as signed out.
     */
    val note: String? = null,
    /**
     * Weekly percent spent per session percent, as [WeeklyPace] has learnt it for this account; null
     * until it has seen enough of a session window to say.
     */
    val weeklyPerSession: Double? = null,
    /** Where [weeklyPerSession] came from; null when it is unknown. */
    val paceSource: PaceSource? = null,
    /**
     * The allowance [session] and [weekly] belong to, when the provider keeps several and says which
     * by name — "Gemini 4 Argon"; null when there is only the one.
     */
    val pool: String? = null,
    /** Every other limit the provider reported for the account; see [OtherLimit]. */
    val others: List<OtherLimit> = emptyList(),
    /** The usage-limit resets the account holds; null when the provider did not say. */
    val resets: LimitResets? = null,
) {
    /**
     * The session percent to aim for by the end of this window, in session percent, for the weekly
     * window to run out exactly at its reset; null when a window, its timing or [weeklyPerSession]
     * is unknown. Without [weeklyPerSession] it is 100: the end of the bar, which promises nothing
     * the black line does not already.
     *
     * The weekly quota that was left when this window opened, split evenly between this window and
     * every one still to come before the weekly reset. It holds still for the whole window — this
     * window's own spend is added back, so using it does not move its own target — and moves at the
     * next one: spend past it and the next window's target is lower, fall short and it is higher.
     * Below the black line it says not to spend the whole window; above it, past even 100%, it says
     * the week is going unspent.
     */
    fun weeklyPace(now: Instant = Instant.now()): Double? {
        val session = session ?: return null
        val weekly = weekly ?: return null
        val ratio = weeklyPerSession?.takeIf { it > 0 } ?: return 100.0
        val elapsed = session.elapsed(now) ?: return null
        val length = session.length?.seconds?.takeIf { it > 0 } ?: return null
        val weekLeft = Duration.between(now, weekly.resetsAt ?: return null).seconds.coerceAtLeast(0)
        val sinceOpen = elapsed * length
        val weeklyAtOpen = (weekly.percent - ratio * session.percent).coerceAtLeast(0.0)
        val budget = (100.0 - weeklyAtOpen).coerceAtLeast(0.0)
        // How many windows' worth of time the week had left when this one opened, at least this one.
        val windows = ((weekLeft + sinceOpen) / length).coerceAtLeast(1.0)
        return budget / windows / ratio
    }

    /**
     * Whether this reading is consistent with the vendor refusing to serve the account: true when a
     * window is at or past [SPENT_PERCENT], false when every window it knows about has room, and
     * null when it cannot say.
     *
     * It exists to contradict the terminal. [QuotaWatcher] decides an account has run out by finding
     * a phrase in the CLI's output, and output is not evidence about an account — a session that is
     * reading a diff, grepping a log or writing a test about quota handling prints those phrases as
     * *content*, and killing it for that is a false positive with no undo. This is the independent
     * answer: the provider's own number for how much of the window is gone. Where it says there is
     * room, the phrase on screen was something the agent was showing, not something the vendor said.
     *
     * Null is the honest answer more often than it looks. A Codex reading is scavenged from that
     * account's last session transcript, so it can be days old and says nothing about now; so can a
     * Claude reading nop has not managed to take. An answer nobody should act on is not one to guess
     * at — null leaves the decision to the rest of the evidence.
     */
    fun looksSpent(now: Instant = Instant.now()): Boolean? {
        val windows = current(now)?.takeIf { it.isNotEmpty() } ?: return null
        // A window whose reset has passed has rolled over since the reading was taken: whatever it
        // said then, it is empty now, and the next poll will say so.
        val worst = windows.filterNot { it.rolledOver(now) }.maxOfOrNull { it.percent } ?: return false
        return worst >= SPENT_PERCENT
    }

    /**
     * When this account can be served again, if the reading says it is spent and says when every
     * spent window resets; null otherwise.
     *
     * The latest of the spent windows' resets, since the account is out until the last of them rolls
     * over: a session window resetting in a minute is no use under a weekly one spent for three days.
     * A spent window with no reset time is null. So is a stale reading, for the same reason as in
     * [looksSpent].
     */
    fun spentUntil(now: Instant = Instant.now()): Instant? {
        val spent = current(now)?.filter { it.percent >= SPENT_PERCENT && !it.rolledOver(now) }
        if (spent.isNullOrEmpty()) return null
        return spent.map { it.resetsAt ?: return null }.max()
    }

    /** The windows, when the reading is about the present; null when it is not worth acting on. */
    private fun current(now: Instant): List<UsageWindow>? {
        if (unavailable != null) return null
        // A reading has to be about the present to contradict something happening in the present.
        val taken = asOf ?: return null
        if (Duration.between(taken, now) > FRESH_ENOUGH) return null
        return listOfNotNull(session, weekly)
    }

    private fun UsageWindow.rolledOver(now: Instant): Boolean = resetsAt?.isAfter(now) == false

    companion object {
        fun unavailable(why: String) = UsageReading(null, null, null, why)

        /**
         * How much of a window has to be gone before an account is considered spent.
         *
         * Kept at 99% so accounts with usage remaining (such as 96% or 98% on a weekly allowance)
         * are not incorrectly treated as out of quota while they still have usage left.
         */
        const val SPENT_PERCENT: Double = 99.0

        /**
         * How old a reading may be and still be worth contradicting the screen with. Longer than the
         * poll interval, so an account is not left ungoverned by one slow or failed poll, and far
         * shorter than the five-hour window it describes.
         */
        val FRESH_ENOUGH: Duration = Duration.ofMinutes(20)
    }
}

/**
 * Reads each account's remaining quota.
 *
 * The three providers could hardly be less alike here. Claude answers a question: an HTTPS GET with
 * the account's OAuth token, returning the live five-hour and seven-day windows. Codex answers
 * nothing — there is no endpoint — so its usage is scavenged from the `rate_limits` block the CLI
 * writes into its own session transcripts, which means **an OpenAI reading is only as fresh as that
 * account's last Codex session**. Antigravity has no endpoint either, but it does have a `/usage`
 * slash command, so its reading is taken by *running the account* — a CLI start of several seconds,
 * which is why it happens on the poller's thread and nowhere else (see [Antigravity]). All three are
 * surfaced with the age of the reading attached, because a stale 4% and a live 4% are different
 * facts.
 *
 * The Claude path also refreshes expired OAuth tokens, which is the one piece of this feature that
 * can damage something outside nop: a malformed `.credentials.json` breaks the account for the real
 * CLI too. So the write goes through a temp file and an atomic rename, the refresh token is spent
 * under a per-account lock (Anthropic's are single-use — two threads refreshing at once log a
 * working account out), and a refusal is remembered for a few minutes rather than retried on every
 * poll.
 */
object Usage {
    private val json = Json { ignoreUnknownKeys = true }

    private val http: HttpClient by lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    }

    // Anthropic's OAuth client id for Claude Code, and the endpoint that spends a refresh token.
    private const val OAUTH_CLIENT_ID = "9d1c250a-e61b-44d9-88ed-5944d1962f5e"
    private const val OAUTH_TOKEN_URL = "https://platform.claude.com/v1/oauth/token"
    internal var claudeApiBase: String = ClaudeResets.API_BASE
    private const val MODELS_URL = "https://api.anthropic.com/v1/models?limit=100"
    private const val OAUTH_BETA = "oauth-2025-04-20"
    private const val USER_AGENT = "claude-code/2.1.270"
    private const val USER_AGENT_CODEX = "codex/0.154.0"
    private const val CODEX_USAGE_URL = "https://chatgpt.com/backend-api/wham/usage"
    internal var codexUsageUrl: String = CODEX_USAGE_URL

    /**
     * A refused refresh means the account is signed out until the user signs in again, so retrying
     * it on every poll only adds latency to a state only they can fix.
     */
    private const val REFUSAL_TTL_MS = 5 * 60 * 1000L

    private val refusedAt = ConcurrentHashMap<String, Long>()
    private val refreshLocks = ConcurrentHashMap<String, Any>()

    /** Forgets remembered refusals — after a fresh login, and in tests. */
    fun clearAuthCache() {
        refusedAt.clear()
        liveCodex.clear()
        codexResets.clear()
        gate.clear()
        claudeApiBase = ClaudeResets.API_BASE
        codexUsageUrl = CODEX_USAGE_URL
        codexBinary = { CliTools.locate(Provider.OpenAI) }
    }

    /** Schedules a fresh usage reading for [account] when the provider can be asked again. */
    fun invalidate(account: Account) {
        gate.invalidate(gateKey(account))
        liveCodex.remove(account.homePath.toAbsolutePath().normalize())
    }

    /**
     * Rations the asks that cost something: the Claude usage API and the Antigravity CLI start.
     *
     * Every project tab and every window polls for itself, and a project switch starts a new poll
     * at once, so a few quick switches would send a burst of requests per account, and Anthropic's
     * usage endpoint answers a burst with 429 and `Retry-After`. The gate stands between all of those callers and
     * the provider. See [UsageGate].
     */
    private val gate = UsageGate()

    /** Learns each account's session-to-weekly rate from the readings; see [WeeklyPace]. */
    private val pace = WeeklyPace { iondrive.nop.Settings.configRoot.resolve("nop").resolve("usage-pace") }

    /** [reading] with the latest weekly pace ratio, without learning from it. */
    fun withPace(account: Account, reading: UsageReading): UsageReading =
        if (UsageFixture.file != null) reading else pace.annotate(account.name, reading, learn = false)

    /** When a caller last took its turn at [estimatePace]; see [paceEstimateDue]. */
    private val paceEstimatedAt = AtomicLong(0L)

    /**
     * Whether it is time to run [estimatePace] again, at most once per [intervalMs] across the whole
     * process — true to exactly one caller, which then owns the run. Every window polls usage on a
     * loop of its own, and the estimate is a property of the account rather than of the window, so
     * one run serves them all: the others pick it up with their next reading.
     */
    fun paceEstimateDue(intervalMs: Long, now: Long = System.currentTimeMillis()): Boolean {
        val last = paceEstimatedAt.get()
        return now - last >= intervalMs && paceEstimatedAt.compareAndSet(last, now)
    }

    /**
     * Estimates each account's weekly pace ratio from its transcripts, for the accounts that have
     * not been watched long enough to have one of their own (see [WeeklyPace.estimateOf]). Blocking,
     * and it reads every transcript of the last month, so it is for a background thread every so
     * often. Returns whether any account wanted one.
     */
    fun estimatePace(accounts: List<Account>, readings: Map<String, UsageReading>): Boolean {
        val wanting = accounts.filter { pace.wantsEstimate(it.name) }
        if (wanting.isEmpty() || UsageFixture.file != null) return false
        // An account with no quota windows, or one too early in its session, has no estimate to
        // give, and finding that out from its transcripts would cost a read of all of them.
        val (able, unable) = wanting.partition { account ->
            val reading = readings[account.name]
            WeeklyPace.canEstimate(reading?.session?.percent ?: 0.0, reading?.weekly?.percent ?: 0.0)
        }
        for (account in unable) pace.estimate(account.name, null)
        if (able.isEmpty()) return true
        val started = System.nanoTime()
        val session = UsageBreakdown.compute(able, readings, UsageScope.Session5h)
        val week = UsageBreakdown.compute(able, readings, UsageScope.Weekly7d)
        for (account in able) {
            val reading = readings[account.name]
            val ratio = WeeklyPace.estimateOf(
                sessionTokens = session[account.name]?.totalTokens ?: 0,
                session = reading?.session?.percent ?: 0.0,
                weekTokens = week[account.name]?.totalTokens ?: 0,
                weekly = reading?.weekly?.percent ?: 0.0,
            )
            pace.estimate(account.name, ratio)
        }
        Log.info("weekly pace estimated from transcripts in ${(System.nanoTime() - started) / 1_000_000} ms")
        return true
    }

    /** Blocking; call it off the UI thread. */
    fun read(account: Account): UsageReading {
        // The screenshot's canned numbers, when it has set some — see UsageFixture.
        if (account.provider != Provider.Local) UsageFixture.file?.let { return UsageFixture.read(it, account) }
        val reading = readProvider(account)
        return if (account.provider == Provider.Local) reading else pace.annotate(account.name, reading)
    }

    private fun readProvider(account: Account): UsageReading {
        return when (account.provider) {
            Provider.Anthropic -> readClaude(account)
            Provider.OpenAI -> readCodex(account).let { reading ->
                val resets = codexResets[account.homePath.toAbsolutePath().normalize()]
                if (resets == null || reading.unavailable == "not signed in") reading else reading.copy(resets = resets)
            }
            Provider.Local -> LocalModel.status(account)
            Provider.Antigravity -> gate.held(gateKey(account))
                ?: gate.answered(gateKey(account), Antigravity.readUsage(account))
        }
    }

    private fun gateKey(account: Account) = "${account.provider.name}:${account.home}"

    /** Whether the account's credentials still work — not merely whether the file is there. */
    fun signedIn(account: Account): Boolean = when (account.provider) {
        // An expired access token is the normal state for an account idle a few hours; the CLI
        // refreshes it on use. Signed out is when the refresh itself is refused, which is the only
        // part the user can do anything about.
        Provider.Anthropic -> ClaudeKeychain.oauth(account)?.hasKeychainLogin() == true || fileClaudeToken(account) != null
        Provider.OpenAI -> codexAuth(account) != null
        Provider.Local -> false
        // The refresh token, for the same reason: the CLI spends it for a new access token on use.
        Provider.Antigravity -> Antigravity.signedIn(account)
    }

    /** Increments whenever [refreshModels] completes so open windows reload their model dropdowns. */
    var modelCatalogGeneration: Long by mutableStateOf(0L)
        private set

    /**
     * The models the picker should offer for [account], asked of whoever can answer.
     *
     * Claude's come from the Models API over the account's own token; Antigravity's from `agy
     * models`; Codex's from its app-server `model/list`. Both CLI queries run under the account's
     * own home, so their catalogs follow the same configuration as an interactive session.
     */
    fun discoverModels(account: Account, force: Boolean = false): List<String> {
        UsageFixture.file?.let { return UsageFixture.models(it, account) }
        // Kept for the life of nop once found, so a project switch does not ask again: another HTTPS
        // GET for Claude, another CLI start for Codex or Antigravity.
        val key = gateKey(account)
        if (!force) discovered[key]?.let { return it }
        val now = Instant.now()
        val lastTry = modelsTriedAt[key]
        if (!force && lastTry != null && Duration.between(lastTry, now) < UsageGate.HOLD) return emptyList()
        modelsTriedAt[key] = now
        val found = when (account.provider) {
            Provider.Anthropic -> discoverClaudeModels(account)
            Provider.Antigravity -> Antigravity.models(account)
            Provider.OpenAI -> CodexModels.discover(account)
            Provider.Local -> emptyList()
        }
        if (found.isNotEmpty()) discovered[key] = found
        return if (found.isNotEmpty()) found else discovered[key].orEmpty()
    }

    /**
     * Re-queries the live model catalog for every account in [accounts], bypassing cached lists
     * and retry holds, and bumps [modelCatalogGeneration] so open windows update their dropdowns.
     */
    fun refreshModels(accounts: List<Account>) {
        val seen = HashSet<String>()
        for (account in accounts) {
            if (!seen.add(gateKey(account))) continue
            runCatching { discoverModels(account, force = true) }
                .onFailure { Log.warn("could not refresh models for ${account.name}: $it") }
        }
        modelCatalogGeneration++
    }

    private val discovered = ConcurrentHashMap<String, List<String>>()
    private val modelsTriedAt = ConcurrentHashMap<String, Instant>()

    // ── Claude ──

    private val claudeUsageLocks = ConcurrentHashMap<String, Any>()

    private fun readClaude(account: Account): UsageReading =
        synchronized(claudeUsageLocks.computeIfAbsent(gateKey(account)) { Any() }) { queryClaudeUsage(account) }

    /** Serializes claims with usage reads so an in-flight read cannot restore a used offer. */
    internal fun claimClaudeReset(account: Account, offer: ResetOffer): ResetOutcome {
        if (UsageFixture.file != null) return ResetOutcome(false, ClaudeResets.FIXTURE)
        val key = gateKey(account)
        return synchronized(claudeUsageLocks.computeIfAbsent(key) { Any() }) {
            val current = gate.latest(key)?.resets?.offers?.firstOrNull { it.id == offer.id }
                ?: return@synchronized ResetOutcome(false, "This reset needs a fresh usage reading")
            if (current != offer) return@synchronized ResetOutcome(false, "This reset changed · review the updated offer")
            if (current.until?.isAfter(Instant.now()) == false) {
                return@synchronized ResetOutcome(false, "This reset has expired")
            }
            val outcome = ClaudeResets.claim(account, current, claudeApiBase)
            gate.invalidate(key) { reading ->
                if (!outcome.recheckOffer) return@invalidate reading
                val updated = reading.copy(resets = reading.resets?.without(current.id))
                if (outcome.ok) updated.awaitingUsage() else updated
            }
            outcome
        }
    }

    /**
     * After a confirmed reset the windows are wrong, and the bars and quota decisions would act on
     * a spent number the provider has just cleared: none are shown until it is asked again.
     */
    private fun UsageReading.awaitingUsage(): UsageReading =
        UsageReading(null, null, asOf, note = "waiting for updated usage", pool = pool, resets = resets)

    private fun queryClaudeUsage(account: Account): UsageReading {
        val key = gateKey(account)
        fun signedOut(): UsageReading {
            gate.forget(key)
            return UsageReading.unavailable("not signed in")
        }
        val keychain = ClaudeKeychain.oauth(account)
        val keychainToken = keychain?.freshClaudeAccess()
        if (keychainToken == null && keychain?.hasKeychainLogin() == true) {
            // Claude Code owns renewal in Keychain. Poll again after it has refreshed the login.
            gate.forget(key)
            return UsageReading(null, null, Instant.now(), note = "signed in · open Claude to refresh usage")
        }
        if (keychainToken == null && !Files.isRegularFile(account.credentialFile)) return signedOut()
        gate.held(key)?.let { return it }
        val token = keychainToken ?: fileClaudeToken(account) ?: return signedOut()
        fun unanswered(why: String, retryAfter: Duration? = null): UsageReading {
            Log.info("usage for ${account.name}: $why" + (retryAfter?.let { " (Retry-After ${it.seconds}s)" } ?: ""))
            return gate.unanswered(key, why, retryAfter)
        }
        // Only a client that says it is the CLI is told which resets the account holds.
        val answer = get("$claudeApiBase/api/oauth/usage?${ClaudeResets.PROGRAM}=1", token, ClaudeResets.headers())
            ?: return unanswered("no answer from the usage API")
        when (answer.status) {
            200 -> {}
            429 -> return unanswered("usage API rate-limited", answer.retryAfter)
            // The token was accepted for a refresh but refused here, which only signing in again
            // fixes. Held, so a dead token is not sent every poll.
            401, 403 -> return gate.answered(key, UsageReading.unavailable("usage API refused the sign-in"))
            else -> return unanswered("usage API error ${answer.status}", answer.retryAfter)
        }
        val data = runCatching { json.parseToJsonElement(answer.body).jsonObject }.getOrNull()
            ?: return unanswered("unreadable usage response")
        return gate.answered(
            key,
            UsageReading(
                // The spans are named by the fields themselves and are not in the payload, so they
                // are written down here rather than inferred from a reset that may be minutes away.
                session = claudeWindow(data["five_hour"], Duration.ofHours(5)),
                weekly = claudeWindow(data["seven_day"], Duration.ofDays(7)),
                asOf = Instant.now(),
                others = claudeOtherLimits(data["limits"]),
                resets = ClaudeResets.resets(data[ClaudeResets.PROGRAM]),
            ),
        )
    }

    /**
     * The limits in the usage API's `limits` list other than the plain session and weekly ones,
     * which `five_hour` and `seven_day` already carry: a weekly cap on one model, such as Fable's.
     * Each is named by what it is scoped to, as the API names it.
     */
    internal fun claudeOtherLimits(element: kotlinx.serialization.json.JsonElement?): List<OtherLimit> {
        val limits = element as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return limits.mapNotNull { item ->
            val limit = item.obj() ?: return@mapNotNull null
            val kind = limit["kind"].str() ?: return@mapNotNull null
            if (kind == "session" || kind == "weekly_all") return@mapNotNull null
            val percent = limit["percent"].double() ?: return@mapNotNull null
            val scope = limit["scope"].obj()
            val name = scope?.get("model").obj()?.get("display_name").str()
                ?: scope?.get("surface").obj()?.get("display_name").str()
                ?: scope?.get("surface").str()
                ?: kind.replace('_', ' ')
            val (span, length) = when (limit["group"].str()) {
                "session" -> "session" to Duration.ofHours(5)
                "weekly" -> "weekly" to Duration.ofDays(7)
                else -> (limit["group"].str() ?: "limit") to null
            }
            OtherLimit(
                "$name · $span",
                UsageWindow(percent.coerceIn(0.0, 100.0), limit["resets_at"].str()?.let(::parseInstant), length),
            )
        }
    }

    private fun claudeWindow(
        element: kotlinx.serialization.json.JsonElement?,
        length: Duration,
    ): UsageWindow? {
        val obj = element.obj() ?: return null
        val raw = obj["utilization"].double() ?: return null
        val resets = obj["resets_at"].str()?.let(::parseInstant)
        return UsageWindow(normalizePercent(raw), resets, length)
    }

    /**
     * The API returns either a fraction (0..1) or an outright percentage, so anything below 1.0 is
     * scaled. 1.0 itself is ambiguous and treated as 1%: real full usage produces a quota error
     * rather than a tidy number.
     */
    internal fun normalizePercent(value: Double): Double {
        if (value.isNaN() || value.isInfinite()) return 0.0
        val scaled = if (value >= 0.0 && value < 1.0) value * 100.0 else value
        return scaled.coerceIn(0.0, 100.0)
    }

    /**
     * Current Claude model ids for this account, straight from the Models API, so the picker offers
     * what the account may actually use instead of a list baked into nop to go stale.
     */
    fun discoverClaudeModels(account: Account): List<String> {
        if (account.provider != Provider.Anthropic) return account.provider.fallbackModels
        val token = claudeToken(account) ?: return emptyList()
        val body = get(MODELS_URL, token, mapOf("anthropic-version" to "2023-06-01", "anthropic-beta" to OAUTH_BETA))
            ?.takeIf { it.status == 200 }?.body
            ?: return emptyList()
        return runCatching {
            json.parseToJsonElement(body).jsonObject["data"]!!.jsonArray
                .mapNotNull { it.jsonObject["id"].str() }
        }.getOrDefault(emptyList())
    }

    /** A usable access token for [account]. Claude Code renews Keychain tokens itself. */
    internal fun claudeToken(account: Account): String? {
        val keychain = ClaudeKeychain.oauth(account)
        return if (keychain?.hasKeychainLogin() == true) keychain.freshClaudeAccess() else fileClaudeToken(account)
    }

    private fun JsonObject.freshClaudeAccess(): String? =
        this["accessToken"].str()?.takeIf { it.isNotBlank() && (this["expiresAt"].long() ?: 0L) > System.currentTimeMillis() }

    private fun JsonObject.hasKeychainLogin(): Boolean =
        freshClaudeAccess() != null || !this["refreshToken"].str().isNullOrBlank()

    private fun fileClaudeToken(account: Account): String? {
        val file = account.credentialFile
        val oauth = readOauth(file) ?: return null
        val token = oauth["accessToken"].str()?.takeIf { it.isNotBlank() } ?: return null
        val expiresAt = oauth["expiresAt"].long() ?: 0L
        if (expiresAt > System.currentTimeMillis()) return token

        synchronized(refreshLocks.computeIfAbsent(file.toString()) { Any() }) {
            // Another thread may have refreshed while we waited for the lock. Anthropic's refresh
            // tokens are single-use, so spending one twice signs a working account out.
            val current = readOauth(file)
            val fresh = current?.get("accessToken").str()
            val currentExpiry = current?.get("expiresAt").long() ?: 0L
            if (fresh != null && currentExpiry > System.currentTimeMillis()) return fresh

            val refusal = refusedAt[file.toString()]
            if (refusal != null && System.currentTimeMillis() - refusal < REFUSAL_TTL_MS) return null

            val refreshed = refreshClaudeToken(file, current ?: oauth)
            if (refreshed != null) {
                refusedAt.remove(file.toString())
                return refreshed
            }
            refusedAt[file.toString()] = System.currentTimeMillis()
            return null
        }
    }

    private fun readOauth(file: Path): JsonObject? = runCatching {
        json.parseToJsonElement(Files.readString(file)).jsonObject["claudeAiOauth"]?.jsonObject
    }.getOrNull()

    /**
     * Spends the refresh token and writes the new one back into the credentials file.
     *
     * The write is the dangerous part — this file belongs to the real CLI as much as to nop — so it
     * re-reads the whole document, edits only the three fields it owns, and lands through a temp
     * file and an atomic rename. A crash mid-write then loses nothing.
     */
    private fun refreshClaudeToken(file: Path, oauth: JsonObject): String? {
        val refreshToken = oauth["refreshToken"].str()?.takeIf { it.isNotBlank() }
            ?: return null
        val form = listOf(
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "client_id" to OAUTH_CLIENT_ID,
        ).joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, StandardCharsets.UTF_8)}" }

        val request = HttpRequest.newBuilder(URI.create(OAUTH_TOKEN_URL))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .timeout(Duration.ofSeconds(10))
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build()
        val body = send(request) ?: return null

        val token = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        return mergeRefreshedToken(file, token)
    }

    /**
     * Folds a token-endpoint response into the credentials file and returns the new access token.
     *
     * Split out from the HTTP call because this is the half that can do damage: `.credentials.json`
     * belongs to the real CLI too, so the rewrite has to preserve every key it doesn't own — other
     * top-level sections, and the scopes and account fields inside `claudeAiOauth` — and land whole
     * or not at all. Returns null when the response carried no usable token.
     */
    internal fun mergeRefreshedToken(file: Path, token: JsonObject): String? {
        val access = token["access_token"].str()?.takeIf { it.isNotBlank() }
            ?: return null

        val written = runCatching {
            val whole = json.parseToJsonElement(Files.readString(file)).jsonObject
            val existing = whole["claudeAiOauth"]?.jsonObject ?: JsonObject(emptyMap())
            val updated = buildJsonObject {
                existing.forEach { (k, v) -> put(k, v) }
                put("accessToken", access)
                token["refresh_token"].str()?.let { put("refreshToken", it) }
                token["expires_in"].long()?.let {
                    put("expiresAt", System.currentTimeMillis() + it * 1000)
                }
            }
            val next = buildJsonObject {
                whole.forEach { (k, v) -> if (k != "claudeAiOauth") put(k, v) }
                put("claudeAiOauth", updated)
            }
            writeAtomically(file, json.encodeToString(JsonObject.serializer(), next))
        }
        if (written.isFailure) {
            // The token is spent either way. Returning it lets this poll succeed; the next one
            // re-reads the unchanged file, finds it expired, and tries again.
            Log.warn("could not write the refreshed Claude token to $file: ${written.exceptionOrNull()}")
        }
        return access
    }

    private fun writeAtomically(file: Path, content: String) {
        val tmp = Files.createTempFile(file.parent, ".credentials", ".tmp")
        Files.writeString(tmp, content)
        runCatching { Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(file)) }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    // ── Codex ──

    private val liveCodex = ConcurrentHashMap<Path, Pair<JsonObject, Instant>>()

    /** Each Codex account's reset credits, as its CLI last told [refreshCodexResets]. */
    private val codexResets = ConcurrentHashMap<Path, LimitResets>()

    /** Serializes each Codex home's reset reads and claims, so a read in flight cannot restore a used credit. */
    private val codexResetLocks = ConcurrentHashMap<Path, Any>()

    /** The Codex CLI that reads and spends reset credits; a seam for the tests. */
    internal var codexBinary: () -> Path? = { CliTools.locate(Provider.OpenAI) }

    /**
     * Asks [account]'s Codex CLI which reset credits it holds, and keeps the answer for its readings
     * to carry: the usage endpoint the polls read knows nothing of them. Blocking, and a CLI start,
     * so it is for when the accounts are being looked at and after a reset, not for every poll.
     *
     * A CLI that does not answer — rate-limited along with the account, or slow to start — leaves the
     * last credits it listed in place, marked [LimitResets.stale], rather than taking them off screen.
     */
    fun refreshCodexResets(account: Account): LimitResets? {
        if (account.provider != Provider.OpenAI || UsageFixture.file != null) return null
        val home = account.homePath.toAbsolutePath().normalize()
        return synchronized(codexResetLocks.computeIfAbsent(home) { Any() }) {
            if (!Login.hasCredentials(account)) {
                codexResets.remove(home)
                return@synchronized null
            }
            val resets = CodexResets.read(account, codexBinary())
            if (resets != null) resets.also { codexResets[home] = it }
            else codexResets.computeIfPresent(home) { _, last -> last.copy(stale = true) }
        }
    }

    /**
     * Spends [offer] for [account] through its Codex CLI, once. A credit that was or may have been
     * spent is taken off the list until the CLI lists them again, and a confirmed reset takes the
     * spent windows off the bars until the usage endpoint is asked again.
     */
    internal fun claimCodexReset(account: Account, offer: ResetOffer): ResetOutcome {
        if (UsageFixture.file != null) return ResetOutcome(false, CodexResets.FIXTURE)
        val home = account.homePath.toAbsolutePath().normalize()
        return synchronized(codexResetLocks.computeIfAbsent(home) { Any() }) {
            val current = codexResets[home]?.offers?.firstOrNull { it.id == offer.id }
                ?: return@synchronized ResetOutcome(false, "This reset needs a fresh check of your resets")
            if (current != offer) return@synchronized ResetOutcome(false, "This reset changed · review the updated offer")
            val outcome = CodexResets.consume(account, current, codexBinary())
            if (outcome.recheckOffer) codexResets.computeIfPresent(home) { _, last -> last.without(current.id) }
            liveCodex.remove(home)
            gate.invalidate(gateKey(account)) { if (outcome.ok) it.awaitingUsage() else it }
            outcome
        }
    }

    /**
     * Records a live `rate_limits` snapshot arrived during a running session tail.
     */
    fun recordCodexLimits(home: Path, limits: JsonObject) {
        if (limits["primary"] is JsonObject || limits["secondary"] is JsonObject) {
            liveCodex[home.toAbsolutePath().normalize()] = limits to Instant.now()
        }
    }

    /**
     * The freshest live reading recorded from a running Codex session, if available.
     */
    fun liveCodexReading(home: Path): UsageReading? {
        val (limits, at) = liveCodex[home.toAbsolutePath().normalize()] ?: return null
        val (session, weekly) = codexWindows(limits)
        return UsageReading(session, weekly, at)
    }

    /**
     * Reads Codex usage from the ChatGPT backend API, or scavenges transcripts if unavailable.
     *
     * An OpenAI reading queries ChatGPT's `/wham/usage` endpoint when signed in with ChatGPT OAuth
     * credentials, giving live five-hour and weekly quota numbers and reflecting resets immediately.
     * If the endpoint cannot be reached or the account uses legacy credentials, it falls back to
     * scavenging the newest `rate_limits` snapshot from session transcripts.
     */
    private fun readCodex(account: Account): UsageReading {
        val auth = codexAuth(account) ?: return UsageReading.unavailable("not signed in")

        val key = gateKey(account)
        gate.held(key)?.let { return it }

        val tokens = auth["tokens"].obj()
        val accessToken = tokens?.get("access_token").str()?.takeIf { it.isNotBlank() }
        val accountId = tokens?.get("account_id").str()?.takeIf { it.isNotBlank() }

        // Only call the network if the URL is test-configured or the token looks like a real JWT.
        val canCallApi = accessToken != null && (codexUsageUrl != CODEX_USAGE_URL || accessToken.startsWith("ey"))
        if (canCallApi) {
            val apiReading = queryCodexApi(key, account, accessToken!!, accountId)
            if (apiReading != null) return apiReading
        }

        liveCodexReading(account.homePath)?.let { live ->
            if (live.asOf != null && Duration.between(live.asOf, Instant.now()) < UsageReading.FRESH_ENOUGH) {
                return live
            }
        }

        return scavengeCodex(account)
    }

    private fun queryCodexApi(
        key: String,
        account: Account,
        accessToken: String,
        accountId: String?,
    ): UsageReading? {
        val headers = mutableMapOf("User-Agent" to USER_AGENT_CODEX)
        if (accountId != null) headers["chatgpt-account-id"] = accountId

        val answer = get(codexUsageUrl, accessToken, headers) ?: return null
        when (answer.status) {
            200 -> {}
            429 -> {
                Log.info("usage for ${account.name}: usage API rate-limited" + (answer.retryAfter?.let { " (Retry-After ${it.seconds}s)" } ?: ""))
                return gate.unanswered(key, "usage API rate-limited", answer.retryAfter)
            }
            401, 403 -> return null
            else -> return null
        }

        val data = runCatching { json.parseToJsonElement(answer.body).jsonObject }.getOrNull() ?: return null
        val rateLimit = data["rate_limit"].obj() ?: return null
        val (session, weekly) = codexApiWindows(rateLimit)
        if (session == null && weekly == null) return null

        val reading = UsageReading(
            session = session,
            weekly = weekly,
            asOf = Instant.now(),
        )
        liveCodex.remove(account.homePath.toAbsolutePath().normalize())
        return gate.answered(key, reading)
    }

    internal fun codexApiWindows(rateLimit: JsonObject): Pair<UsageWindow?, UsageWindow?> {
        val windows = listOfNotNull(
            apiWindow(rateLimit["primary_window"].obj()),
            apiWindow(rateLimit["secondary_window"].obj()),
        )
        val short = windows.filter { it.first <= CODEX_SESSION_MAX_MINUTES }.minByOrNull { it.first }?.second
        val long = windows.filter { it.first > CODEX_SESSION_MAX_MINUTES }.maxByOrNull { it.first }?.second
        return short to long
    }

    private fun apiWindow(w: JsonObject?): Pair<Long, UsageWindow>? {
        if (w == null) return null
        val used = w["used_percent"].double() ?: return null
        val seconds = w["limit_window_seconds"].long()
            ?: w["window_minutes"].long()?.let { it * 60 }
            ?: return null
        val resets = (w["reset_at"].long() ?: w["resets_at"].long())?.let(Instant::ofEpochSecond)
        val rolled = resets != null && !Instant.now().isBefore(resets)
        val window = UsageWindow(
            percent = if (rolled) 0.0 else normalizePercent(used),
            resetsAt = resets,
            length = Duration.ofSeconds(seconds),
        )
        return (seconds / 60) to window
    }

    private fun scavengeCodex(account: Account): UsageReading {
        val searchDirs = buildList {
            add(account.homePath.resolve(".codex").resolve("sessions"))
            val userSessions = Path.of(System.getProperty("user.home"), ".codex", "sessions")
            if (userSessions != account.homePath.resolve(".codex").resolve("sessions") && sharesAccountId(account)) {
                add(userSessions)
            }
        }.filter { Files.isDirectory(it) }

        if (searchDirs.isEmpty()) return UsageReading.unavailable("no sessions yet")

        val files = runCatching {
            searchDirs.flatMap { dir ->
                Files.walk(dir).use { stream ->
                    stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".jsonl") }
                        .toList()
                }
            }
        }.getOrDefault(emptyList())
            .sortedByDescending { runCatching { Files.getLastModifiedTime(it).toMillis() }.getOrDefault(0L) }

        for (file in files) {
            val limits = latestRateLimits(file) ?: continue
            val (session, weekly) = codexWindows(limits)
            val asOf = runCatching { Instant.ofEpochMilli(Files.getLastModifiedTime(file).toMillis()) }.getOrNull()
            return UsageReading(session, weekly, asOf)
        }
        return UsageReading.unavailable("no usage recorded yet")
    }

    private fun sharesAccountId(account: Account): Boolean {
        val accountAuth = codexAuth(account) ?: return false
        val accountId = accountAuth["tokens"].obj()?.get("account_id").str() ?: return false
        val userAuthFile = Path.of(System.getProperty("user.home"), ".codex", "auth.json")
        if (!Files.isRegularFile(userAuthFile)) return false
        val userAuth = runCatching { json.parseToJsonElement(Files.readString(userAuthFile)).jsonObject }.getOrNull()
        val userAccountId = userAuth?.get("tokens").obj()?.get("account_id").str()
        return accountId == userAccountId
    }

    /**
     * The last `token_count` snapshot in [file] that carries real window data.
     *
     * A trivial turn can report a snapshot whose windows are all null — a different limit bucket
     * that says nothing about the five-hour or weekly pools — and taking that would clobber a good
     * reading with a blank one.
     */
    internal fun latestRateLimits(file: Path): JsonObject? {
        var found: JsonObject? = null
        runCatching {
            Files.newBufferedReader(file).use { reader ->
                reader.lineSequence().forEach { line ->
                    if ("rate_limits" !in line) return@forEach
                    val record = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull()
                        ?: return@forEach
                    if (record["type"].str() != "event_msg") return@forEach
                    val payload = record["payload"].obj() ?: return@forEach
                    if (payload["type"].str() != "token_count") return@forEach
                    val limits = payload["rate_limits"].obj() ?: return@forEach
                    if (limits["primary"] is JsonObject || limits["secondary"] is JsonObject) found = limits
                }
            }
        }
        return found
    }

    /**
     * Sorts a snapshot's two slots into (session, weekly).
     *
     * The slot names are not roles. A team-plan account reports its seven-day window in `primary`
     * with `secondary` empty, so reading `primary` as the session window puts a weekly figure — and
     * a reset a week away — in the session row. `window_minutes` is what actually says which is
     * which, and a window without one cannot be placed at all.
     */
    internal fun codexWindows(limits: JsonObject): Pair<UsageWindow?, UsageWindow?> {
        val windows = listOf("primary", "secondary").mapNotNull { slot ->
            val w = limits[slot].obj() ?: return@mapNotNull null
            val minutes = w["window_minutes"].long() ?: return@mapNotNull null
            minutes to w
        }
        fun window(entry: Pair<Long, JsonObject>): UsageWindow? {
            val (minutes, w) = entry
            val used = w["used_percent"].double() ?: return null
            val resets = w["resets_at"].long()?.let(Instant::ofEpochSecond)
            // `used_percent` is a point in time. If the window has rolled over since the snapshot
            // was written, current usage in the new window is zero — reporting the old figure would
            // show a maxed-out account that has in fact been free for hours.
            val rolled = resets != null && !Instant.now().isBefore(resets)
            return UsageWindow(
                percent = if (rolled) 0.0 else used.coerceIn(0.0, 100.0),
                resetsAt = resets,
                // `window_minutes` is the span, and the same field that sorted the two slots.
                length = Duration.ofMinutes(minutes),
            )
        }
        val short = windows.filter { it.first <= CODEX_SESSION_MAX_MINUTES }.minByOrNull { it.first }
        val long = windows.filter { it.first > CODEX_SESSION_MAX_MINUTES }.maxByOrNull { it.first }
        return short?.let(::window) to long?.let(::window)
    }

    /** Longer than this and it is a weekly-style pool, not the rolling session one. */
    private const val CODEX_SESSION_MAX_MINUTES = 24L * 60

    /** The account's Codex auth document, or null when it has never been signed in. */
    private fun codexAuth(account: Account): JsonObject? = runCatching {
        json.parseToJsonElement(Files.readString(account.credentialFile)).jsonObject
            .takeIf { it["tokens"].obj()?.get("access_token") != null }
    }.getOrNull()

    // ── HTTP ──

    /** A reply from the provider, whatever its status. Null from [get] means there was none. */
    private class Answer(val status: Int, val body: String, val retryAfter: Duration?)

    private fun get(url: String, token: String, headers: Map<String, String>): Answer? {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .setHeader("Authorization", "Bearer $token")
            .setHeader("User-Agent", headers["User-Agent"] ?: USER_AGENT)
            .timeout(Duration.ofSeconds(10))
            .GET()
        headers.filterKeys { it != "User-Agent" }.forEach { (k, v) -> builder.setHeader(k, v) }
        return runCatching {
            val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
            val retryAfter = response.headers().firstValue("Retry-After").orElse(null)
                ?.trim()?.toLongOrNull()?.let(Duration::ofSeconds)
            Answer(response.statusCode(), response.body(), retryAfter)
        }.getOrNull()
    }

    private fun send(request: HttpRequest): String? = runCatching {
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() == 200) response.body() else null
    }.getOrNull()

    private fun parseInstant(value: String): Instant? =
        runCatching { Instant.parse(value.replace("+00:00", "Z")) }.getOrNull()
}
