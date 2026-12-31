package io.github.happyx94.ratehdr

import java.time.Duration
import java.time.Instant
import java.util.Collections
import java.util.EnumSet

/**
 * A header family. [RateLimitInfo.source] holds the schemes that matched.
 */
public enum class Scheme(public val label: String) {
    /** `Retry-After` or `retry-after-ms`. */
    RETRY_AFTER("retry-after"),

    /** The structured `RateLimit` / `RateLimit-Policy` pair. */
    IETF("ietf"),

    /** The older `RateLimit-Limit` / `-Remaining` / `-Reset` trio. */
    IETF_LEGACY("ietf-legacy"),

    /** `x-ratelimit-{limit,remaining,reset}-{name}`, also used by Azure OpenAI, Groq and Mistral. */
    OPENAI("openai"),

    /** `anthropic-*-{limit,remaining,reset}`. */
    ANTHROPIC("anthropic"),

    /**
     * `x-ratelimit-{limit,remaining,reset}` without a suffix, used by GitHub, OpenRouter, Discord,
     * Reddit and others.
     */
    X_RATELIMIT("x-ratelimit"),

    /** `x-ratelimit-{name}-{limit,remaining,reset}`, with the bucket name before the field (Linear). */
    X_RATELIMIT_NAMED("x-ratelimit-named"),

    /**
     * `x-rate-limit-{limit,remaining,reset}` plus the X API's `x-app-limit-24hour-*` and
     * `x-user-limit-24hour-*` families.
     */
    X_RATELIMIT_DASHED("x-rate-limit"),

    /** `x-hubspot-ratelimit-{max,remaining,interval-milliseconds}` and the daily pair. */
    HUBSPOT("hubspot"),

    /** `x-shopify-shop-api-call-limit`. */
    SHOPIFY("shopify"),

    /** `zendesk-ratelimit-{endpoint}` (`total=100; remaining=99; resets=41`). */
    ZENDESK("zendesk"),
}

/**
 * What a limit counts. The constants cover the common values. Other values are passed
 * through in lower case with `-` replaced by `_`, for example the IETF quota unit
 * `content_bytes`. Values are compared as is, so use lower case when you build one.
 */
public class Kind(public val value: String) {
    override fun equals(other: Any?): Boolean = other is Kind && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        @JvmField public val REQUESTS: Kind = Kind("requests")

        @JvmField public val TOKENS: Kind = Kind("tokens")

        @JvmField public val INPUT_TOKENS: Kind = Kind("input_tokens")

        @JvmField public val OUTPUT_TOKENS: Kind = Kind("output_tokens")

        /** The IETF `concurrent-requests` quota unit: a cap on requests in flight, not a count per window. */
        @JvmField public val CONCURRENT_REQUESTS: Kind = Kind("concurrent_requests")
    }
}

/**
 * One rate limit bucket reported by the server. Numbers the server did not send are null.
 *
 * A plain class rather than a data class, so fields can be added later without breaking
 * binary compatibility. Equality, hash code and [toString] compare all fields.
 */
public class Limit @JvmOverloads constructor(
    /**
     * Identifies the bucket within its scheme: `requests`, `project-tokens`,
     * `priority-input-tokens`, an IETF policy name, a GitLab throttle, a Discord bucket, or a
     * GitHub resource such as `core`. Never empty.
     */
    public val name: String,
    /** What the bucket counts. */
    public val kind: Kind,
    /** The header family this limit came from. */
    public val scheme: Scheme,
    /** Size of the bucket (`x-ratelimit-limit`, `q`, and so on). */
    public val max: Long? = null,
    public val remaining: Long? = null,
    /**
     * Only sent by some APIs (`x-ratelimit-used` on GitHub, `RateLimit-Observed` on GitLab,
     * Shopify's call limit).
     */
    public val used: Long? = null,
    /**
     * When the bucket is expected to be full again, or for IETF `RateLimit` the end of the
     * effective window.
     */
    public val reset: Instant? = null,
    /** Length of the quota window, if the server says so. */
    public val window: Duration? = null,
) {
    /** True when the server says nothing is left in this bucket. */
    public val isExhausted: Boolean get() = remaining == 0L

    internal fun copy(
        name: String = this.name,
        kind: Kind = this.kind,
        scheme: Scheme = this.scheme,
        max: Long? = this.max,
        remaining: Long? = this.remaining,
        used: Long? = this.used,
        reset: Instant? = this.reset,
        window: Duration? = this.window,
    ): Limit = Limit(name, kind, scheme, max, remaining, used, reset, window)

    override fun equals(other: Any?): Boolean =
        this === other || (
            other is Limit && name == other.name && kind == other.kind && scheme == other.scheme &&
                max == other.max && remaining == other.remaining && used == other.used &&
                reset == other.reset && window == other.window
            )

    override fun hashCode(): Int {
        var h = name.hashCode()
        h = 31 * h + kind.hashCode()
        h = 31 * h + scheme.hashCode()
        h = 31 * h + (max?.hashCode() ?: 0)
        h = 31 * h + (remaining?.hashCode() ?: 0)
        h = 31 * h + (used?.hashCode() ?: 0)
        h = 31 * h + (reset?.hashCode() ?: 0)
        h = 31 * h + (window?.hashCode() ?: 0)
        return h
    }

    override fun toString(): String =
        "Limit(name=$name, kind=$kind, scheme=$scheme, max=$max, remaining=$remaining, " +
            "used=$used, reset=$reset, window=$window)"
}

/**
 * Rate limit headers parsed into one shape. Build it with [parse]; parsing never fails,
 * unknown or malformed values are skipped.
 */
public class RateLimitInfo internal constructor(
    /** The time passed to [parse]. Relative values are resolved against it. */
    public val at: Instant,
    /** The schemes that matched at least one header. */
    public val source: Set<Scheme>,
    /** Sorted by scheme, then name. */
    public val limits: List<Limit>,
    /**
     * The delay the server asked for, or null. A `Retry-After` date in the past gives zero.
     * Waits too large for [Duration] nanoseconds are clamped to about 292 years, here and in
     * [waitFor] and [waitForRetry].
     */
    public val retryAfter: Duration?,
    /**
     * True when the server says a 429 came from a limit on all of the caller's requests, not one
     * route: Discord's `X-RateLimit-Global: true` or `X-RateLimit-Scope: global`. Pause every
     * queue, not just the one for this route. `isGlobal()` from Java.
     */
    @get:JvmName("isGlobal")
    public val global: Boolean = false,
    /**
     * Discord's `X-RateLimit-Scope` in lower case, sent only on a 429: `user` (a per-route limit
     * for this bot or user), `global` (the caller's limit across all routes) or `shared` (a limit
     * on the resource, which doesn't count toward Discord's invalid request limit). Null when not
     * sent.
     */
    public val scope: String? = null,
) {
    /**
     * True when no limit or `Retry-After` header matched. [global] and [scope] add no scheme, so
     * they can be set on an empty result.
     */
    public val isEmpty: Boolean get() = source.isEmpty()

    /** The first limit with the given kind, or null. */
    public fun find(kind: Kind): Limit? = limits.firstOrNull { it.kind == kind }

    /**
     * How long to wait, measured from [at], before a retry is expected to succeed.
     * `Retry-After` wins when present. Otherwise it is the latest reset among exhausted
     * limits. Null when the headers give no basis for a wait; fall back to your own backoff.
     *
     * Some APIs round remaining counts (Anthropic rounds token counts to the nearest
     * thousand), so an exhausted bucket on a successful response is only a hint.
     */
    public fun waitFor(): Duration? {
        retryAfter?.let { return it }
        var wait: Duration? = null
        for (l in limits) {
            val reset = l.reset ?: continue
            if (!l.isExhausted) continue
            val d = clampWait(nonNegative(Duration.between(at, reset)))
            if (wait == null || d > wait) wait = d
        }
        return wait
    }

    /**
     * [waitFor] for a response that was already rejected (429 or 503). When [waitFor] has
     * no answer it falls back to the earliest future reset among all limits: a server that
     * refused the request without saying which bucket is empty (OpenAI often does this)
     * will usually accept it again once the next bucket refills. Null if no limit has a
     * future reset.
     */
    public fun waitForRetry(): Duration? = retryWait()?.wait

    internal class RetryWait(val wait: Duration, val stated: Boolean)

    internal fun retryWait(): RetryWait? {
        waitFor()?.let { return RetryWait(it, stated = true) }
        var best: Duration? = null
        for (l in limits) {
            val reset = l.reset ?: continue
            if (!reset.isAfter(at)) continue
            val d = clampWait(Duration.between(at, reset))
            if (best == null || d < best) best = d
        }
        return best?.let { RetryWait(it, stated = false) }
    }

    override fun toString(): String =
        "RateLimitInfo(at=$at, source=${source.joinToString("|") { it.label }}, " +
            "limits=$limits, retryAfter=$retryAfter" +
            (if (global) ", global=true" else "") +
            (scope?.let { ", scope=$it" } ?: "") + ")"

    public companion object {
        /**
         * Parses rate limit headers from a name to values map, such as
         * `java.net.http.HttpHeaders.map()` or `HttpURLConnection.getHeaderFields()`.
         * Names are matched case-insensitively. Null keys (the status line in
         * `getHeaderFields()`) are ignored. If the map holds the same name under several
         * spellings, the canonical spelling (`Retry-After`) wins, then the others in sorted
         * order.
         *
         * @param now when the response was received; relative values are resolved against it.
         */
        @JvmStatic
        @JvmOverloads
        public fun parse(headers: Map<out String?, List<String?>?>, now: Instant = Instant.now()): RateLimitInfo {
            val entries = headers.entries
                .mapNotNull { e -> e.key?.let { k -> k to e.value } }
                .sortedWith(compareBy<Pair<String, List<String?>?>> { if (it.first == canonicalHeaderKey(it.first)) 0 else 1 }.thenBy { it.first })
            val lines = ArrayList<Pair<String, String>>()
            for ((k, vs) in entries) {
                vs?.forEach { v -> if (v != null) lines.add(k to v) }
            }
            return parseLines(lines, now)
        }

        /**
         * Parses rate limit headers from name and value pairs in wire order. OkHttp's
         * `Headers` is such an iterable. Names are matched case-insensitively; for the
         * unstructured headers the first non-empty value wins.
         *
         * @param now when the response was received; relative values are resolved against it.
         */
        @JvmStatic
        @JvmOverloads
        public fun parseLines(headers: Iterable<Pair<String, String>>, now: Instant = Instant.now()): RateLimitInfo =
            Parser.parse(headers, now)
    }
}

internal fun nonNegative(d: Duration): Duration = if (d.isNegative) Duration.ZERO else d

internal fun schemeSet(schemes: Collection<Scheme>): Set<Scheme> =
    if (schemes.isEmpty()) {
        emptySet()
    } else {
        Collections.unmodifiableSet(EnumSet.copyOf(schemes))
    }

/** Go's http.CanonicalHeaderKey for ASCII names: upper case after start and each '-'. */
internal fun canonicalHeaderKey(k: String): String {
    val sb = StringBuilder(k.length)
    var upper = true
    for (c in k) {
        if (c.code > 0x7f || c == ' ') return k
        sb.append(if (upper) c.uppercaseChar() else c.lowercaseChar())
        upper = c == '-'
    }
    return sb.toString()
}
