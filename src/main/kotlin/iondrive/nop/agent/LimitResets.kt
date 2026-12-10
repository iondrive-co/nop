package iondrive.nop.agent

import java.time.Instant

/**
 * The usage-limit resets one account holds, as its provider offers them: what can be used now, what
 * is held but cannot be used yet and why, or why there is nothing at all.
 */
data class LimitResets(
    val offers: List<ResetOffer> = emptyList(),
    /** Resets held that cannot be used now, each with why: "Fable reset · usable once you reach a limit it refills". */
    val blocked: List<String> = emptyList(),
    /** Why the account has no resets to show, when [offers] and [blocked] are both empty: "No resets left". */
    val none: String? = null,
    /** Set when these are the last resets the provider listed, because asking it again failed or a reset was just used. */
    val stale: Boolean = false,
) {
    /** These without [offerId], until the provider is asked again: a used or maybe-used credit is not offered twice. */
    internal fun without(offerId: String): LimitResets {
        val remaining = offers.filterNot { it.id == offerId }
        val none = if (remaining.isEmpty() && blocked.isEmpty()) "Waiting for updated resets" else none
        return copy(offers = remaining, none = none, stale = true)
    }
}

/** One kind of reset the account can use now. Using it spends one of [left]. */
data class ResetOffer(
    /** What the provider redeems: a Claude grant id, or a Codex credit id, empty for Codex's next credit. */
    val id: String,
    /** What it is called in a sentence: "5-hour reset", "Fable reset", "full reset". */
    val kind: String,
    val left: Int,
    /** When it expires; null when it does not, or the provider does not say. */
    val until: Instant?,
    /** What using it does: "Refills your 5-hour limit now". */
    val effect: String,
    /** The account's weekly reset, which using it does not move; null when unknown or not applicable. */
    val weekResets: Instant? = null,
    /** Set when using it now may waste it, as the question to ask before using it anyway. */
    val early: String? = null,
    /** What a successful use says: "5-hour limit reset". */
    val done: String,
) {
    /** "2 Fable resets", "1 full reset", "no 5-hour resets". */
    fun count(n: Int = left): String {
        if (n == 1) return "1 $kind"
        val name = kind.substringBefore(" (")
        val quantity = if (n == 0) "no" else n.toString()
        return "$quantity ${name}s${kind.removePrefix(name)}"
    }
}

/** [ok] is set on confirmation. [recheckOffer] requires a new reading before offering the same credit again. */
data class ResetOutcome(val ok: Boolean, val text: String, val recheckOffer: Boolean = ok)

internal const val UNCONFIRMED = "Couldn't confirm the reset · check your current usage and resets before trying again"

/** A claim the provider may have taken without saying so: treated as spent until a fresh check. */
internal val UNCONFIRMED_RESET = ResetOutcome(false, UNCONFIRMED, recheckOffer = true)
