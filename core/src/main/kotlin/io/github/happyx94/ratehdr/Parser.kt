package io.github.happyx94.ratehdr

import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

// Epoch thresholds for the reset heuristic. 1e9 seconds is 2001-09-09 and 1e12 milliseconds is the
// same instant, so any real delta is far below the first and any epoch-seconds value is far below
// the second. Values above 1e14 ms (about year 5138) are most likely micro- or nanoseconds and are
// rejected rather than guessed at.
private const val EPOCH_SECONDS_MIN = 1e9
private const val EPOCH_MILLIS_MIN = 1e12
private const val EPOCH_MILLIS_MAX = 1e14

private const val NANOS_PER_SECOND = 1_000_000_000.0
private const val NANOS_PER_MILLI = 1_000_000.0

/** Used when a server sends a wait too large for a Long of nanoseconds, matching Go's time.Duration. */
internal val MAX_WAIT: Duration = Duration.ofNanos(Long.MAX_VALUE)

internal fun clampWait(d: Duration): Duration = if (d > MAX_WAIT) MAX_WAIT else d

private val MAX_WINDOW_SECONDS = Long.MAX_VALUE / 1_000_000_000L
private val MAX_WINDOW_MILLIS = Long.MAX_VALUE / 1_000_000L

internal object Parser {
    fun parse(headers: Iterable<Pair<String, String>>, now: Instant): RateLimitInfo {
        // Lower-cased name -> first non-empty value, plus every value of the structured fields,
        // which may span several lines.
        val vals = LinkedHashMap<String, String>()
        val rl = ArrayList<String>()
        val rlp = ArrayList<String>()
        for ((name, value) in headers) {
            when (val k = name.lowercase()) {
                "ratelimit" -> rl.add(value)
                "ratelimit-policy" -> rlp.add(value)
                else -> {
                    if (k in vals) continue
                    // A client or proxy may have joined repeated lines with ", ".
                    val pieces = if (',' in value) splitJoined(k, value) else listOf(value)
                    pieces.map { it.trim() }.firstOrNull { it.isNotEmpty() }?.let { vals[k] = it }
                }
            }
        }

        val source = ArrayList<Scheme>()
        val retryAfter = parseRetryAfter(vals, now)
        if (retryAfter != null) source.add(Scheme.RETRY_AFTER)
        val scope = vals["x-ratelimit-scope"]?.takeIf(::isLimitName)?.lowercase()
        val global = vals["x-ratelimit-global"].equals("true", ignoreCase = true) || scope == "global"

        val policy = rlp.joinToString(", ")
        val limits = ArrayList<Limit>()
        limits += parseIetf(rl, policy, now)
        limits += parseIetfLegacy(vals, policy, now)
        limits += parseSuffixed(vals, now)
        limits += parseAnthropic(vals, now)
        limits += parseXRateLimit(vals, now)
        limits += parseNamed(vals, now)
        limits += parseDashed(vals, now)
        limits += parseHubSpot(vals)
        limits += parseShopify(vals)
        limits += parseZendesk(vals, now)
        limits.forEach { source.add(it.scheme) }
        limits.sortWith(compareBy<Limit> { it.scheme.ordinal }.thenBy { it.name })

        return RateLimitInfo(
            now,
            schemeSet(source),
            java.util.Collections.unmodifiableList(limits),
            retryAfter,
            global,
            scope,
        )
    }

    // Retry-After (RFC 9110 section 10.2.3) and retry-after-ms. retry-after-ms wins when both are
    // present because it is more precise; the OpenAI SDKs do the same.
    private fun parseRetryAfter(vals: Map<String, String>, now: Instant): Duration? {
        vals["retry-after-ms"]?.let { v ->
            parsePlainDouble(v)?.let { return clampNanos(it * NANOS_PER_MILLI) }
        }
        val v = vals["retry-after"] ?: return null
        parseSeconds(v)?.let { return it }
        return HttpDate.parse(v, now)?.let { clampWait(nonNegative(Duration.between(now, it))) }
    }

    private fun parseIetf(rl: List<String>, policy: String, now: Instant): List<Limit> {
        if (rl.isEmpty() && policy.isEmpty()) return emptyList()
        val byName = LinkedHashMap<String, Limit>()
        fun get(id: String): Limit = byName.getOrPut(id.lowercase()) { Limit(id, Kind.REQUESTS, Scheme.IETF) }
        fun put(l: Limit) {
            byName[l.name.lowercase()] = l
        }

        StructuredFields.parseList(policy)?.forEach { item ->
            val q = item.intParam("q") ?: return@forEach // q is required
            if (item.value.isEmpty()) return@forEach
            var l = get(item.value).copy(max = q)
            // qu is a String in draft 12, but a Token is accepted on purpose: some servers send
            // qu=requests unquoted.
            item.strParam("qu")?.takeIf { qu -> qu.isNotEmpty() }?.let { qu -> l = l.copy(kind = kindOf(qu)) }
            item.intParam("w")?.takeIf { w -> w in 1 until MAX_WINDOW_SECONDS }?.let { w ->
                l = l.copy(window = Duration.ofSeconds(w))
            }
            put(l)
        }
        StructuredFields.parseList(rl.joinToString(", "))?.forEach { item ->
            val a = item.intParam("a") ?: item.intParam("r") ?: return@forEach
            if (item.value.isEmpty()) return@forEach
            var l = get(item.value).copy(remaining = a)
            val w = item.intParam("w") ?: item.intParam("t")
            if (w != null && w < MAX_WINDOW_SECONDS) l = l.copy(reset = plusClamped(now, Duration.ofSeconds(w)))
            put(l)
        }
        return byName.values.toList()
    }

    // RateLimit-Limit, RateLimit-Remaining and RateLimit-Reset from drafts 00 to 06. Reset is
    // delta-seconds by spec, but the size heuristic applies because some servers send a timestamp.
    // RateLimit-Limit may carry quota policies ("100, 100;w=60"); the first value is the limit and a
    // matching w parameter gives the window. If that window is absent, a matching quota in
    // RateLimit-Policy can supply it.
    //
    // GitLab adds RateLimit-Name (the throttle), RateLimit-Observed (requests counted in the window)
    // and, on a 429, RateLimit-ResetTime (an HTTP-date). It also rounds RateLimit-Limit to a
    // per-minute figure while Remaining is counted against the real limit, so with a one-hour window
    // the trio can say 120 max and 7150 remaining. When Observed is sent and something remains, Max
    // is taken from Remaining + Observed, which is the real limit.
    // https://docs.gitlab.com/administration/settings/user_and_ip_rate_limits/
    private fun parseIetfLegacy(vals: Map<String, String>, policy: String, now: Instant): List<Limit> {
        val lim = vals["ratelimit-limit"]
        val rem = vals["ratelimit-remaining"]
        val rst = vals["ratelimit-reset"]
        if (lim == null && rem == null && rst == null) return emptyList()
        val name = vals["ratelimit-name"]?.takeIf(::isLimitName) ?: "default"
        var max: Long? = null
        var window: Duration? = null
        if (lim != null) {
            val (m, w) = parseLegacyLimit(lim)
            max = m
            window = w
            if (m != null && w == null && policy.isNotEmpty()) window = legacyPolicyWindow(policy, m)
        }
        val remaining = rem?.let { parseCount(firstToken(it)) }
        val used = vals["ratelimit-observed"]?.let { parseCount(firstToken(it)) }
        if (remaining != null && remaining > 0 && used != null && remaining <= Long.MAX_VALUE - used) {
            val total = remaining + used
            if (total != max) {
                max = total
                window = null // the w parameter, if any, described the rounded figure
            }
        }
        var reset = rst?.let { parseReset(firstToken(it), now) }
        // RateLimit-ResetTime is only a fallback: GitLab always sends RateLimit-Reset next to it.
        if (reset == null) reset = vals["ratelimit-resettime"]?.let { HttpDate.parse(it, now) }
        val l = Limit(name, Kind.REQUESTS, Scheme.IETF_LEGACY, max, remaining, used, reset, window)
        return if (max == null && remaining == null && used == null && reset == null) emptyList() else listOf(l)
    }

    // Reads a draft 06 list of integer quotas and returns the window of the quota equal to [quota].
    // Quotas with the same limit but different windows leave the window unknown.
    private fun legacyPolicyWindow(policy: String, quota: Long): Duration? {
        val items = StructuredFields.parseList(policy, integerItems = true) ?: return null
        var win: Duration? = null
        for (item in items) {
            if (item.quota != quota) continue
            val w = item.intParam("w") ?: continue
            if (w <= 0 || w >= MAX_WINDOW_SECONDS) continue
            val d = Duration.ofSeconds(w)
            if (win != null && win != d) return null
            win = d
        }
        return win
    }

    private fun firstToken(v: String): String {
        val i = v.indexOfAny(charArrayOf(',', ';'))
        return (if (i >= 0) v.substring(0, i) else v).trim()
    }

    private fun parseLegacyLimit(v: String): Pair<Long?, Duration?> {
        val n = parseCount(firstToken(v)) ?: return null to null
        for (item in v.split(',')) {
            val parts = item.split(';')
            if (parseCount(parts[0]) != n) continue
            for (p in parts.drop(1)) {
                val eq = p.indexOf('=')
                if (eq < 0 || p.substring(0, eq).trim() != "w") continue
                val s = parseCount(p.substring(eq + 1))
                if (s != null && s > 0 && s < MAX_WINDOW_SECONDS) return n to Duration.ofSeconds(s)
            }
        }
        return n to null
    }

    // x-ratelimit-{limit,remaining,reset}-{name}: OpenAI, Azure OpenAI, Groq, Mistral.
    private fun parseSuffixed(vals: Map<String, String>, now: Instant): List<Limit> {
        val groups = LinkedHashMap<String, Triple>()
        for ((k, v) in vals) {
            if (!k.startsWith("x-ratelimit-")) continue
            val rest = k.removePrefix("x-ratelimit-")
            val dash = rest.indexOf('-')
            if (dash < 0) continue
            val field = rest.substring(0, dash)
            val name = rest.substring(dash + 1)
            if (name.isEmpty() || field !in FIELDS) continue
            if (field == "reset" && name == "after") continue // x-ratelimit-reset-after, see parseXRateLimit
            groups.getOrPut(name) { Triple() }.set(field, v)
        }
        return buildLimits(groups, Scheme.OPENAI, now)
    }

    // anthropic-ratelimit-{name}-{limit,remaining,reset} and the anthropic-priority-* and
    // anthropic-fast-* families. The anthropic-ratelimit-unified-* headers are skipped: they are not
    // part of the documented API.
    private fun parseAnthropic(vals: Map<String, String>, now: Instant): List<Limit> {
        val groups = LinkedHashMap<String, Triple>()
        for ((k, v) in vals) {
            if (!k.startsWith("anthropic-")) continue
            val rest = k.removePrefix("anthropic-")
            val dash = rest.lastIndexOf('-')
            if (dash <= 0) continue
            val field = rest.substring(dash + 1)
            if (field !in FIELDS) continue
            val name = rest.substring(0, dash).removePrefix("ratelimit-")
            if (name.isEmpty() || name == "ratelimit" || name.startsWith("unified")) continue
            groups.getOrPut(name) { Triple() }.set(field, v)
        }
        return buildLimits(groups, Scheme.ANTHROPIC, now)
    }

    // The unsuffixed x-ratelimit-* family. GitHub sends reset as Unix seconds, OpenRouter as Unix
    // milliseconds; the size heuristic in parseReset tells them apart. x-ratelimit-reset-after, if
    // sent, is seconds from now and wins over x-ratelimit-reset.
    //
    // The name is x-ratelimit-resource (GitHub), else x-ratelimit-bucket (Discord's id for routes
    // that count against the same limit, minus the channel, guild or webhook id), else "default".
    // When no limit is sent but used and remaining are (Reddit), Max is their sum.
    // https://docs.discord.com/developers/topics/rate-limits
    // https://support.reddithelp.com/hc/en-us/articles/16160319875092-Reddit-Data-API-Wiki
    private fun parseXRateLimit(vals: Map<String, String>, now: Instant): List<Limit> {
        val lim = vals["x-ratelimit-limit"]
        val rem = vals["x-ratelimit-remaining"]
        val rst = vals["x-ratelimit-reset"]
        val after = vals["x-ratelimit-reset-after"]
        val used = vals["x-ratelimit-used"]
        if (lim == null && rem == null && rst == null && after == null && used == null) return emptyList()
        val name = vals["x-ratelimit-resource"] ?: vals["x-ratelimit-bucket"]?.takeIf(::isLimitName) ?: "default"
        var reset = after?.let { parseSeconds(it) }?.let { plusClamped(now, it) }
        if (reset == null && rst != null) reset = parseReset(rst, now)
        val remaining = rem?.let(::parseCount)
        val usedN = used?.let(::parseCount)
        var max = lim?.let(::parseCount)
        if (max == null && usedN != null && remaining != null && remaining <= Long.MAX_VALUE - usedN) {
            max = usedN + remaining
        }
        val l = Limit(
            name = name,
            kind = Kind.REQUESTS,
            scheme = Scheme.X_RATELIMIT,
            max = max,
            remaining = remaining,
            used = usedN,
            reset = reset,
        )
        return if (l.max == null && l.remaining == null && l.used == null && l.reset == null) emptyList() else listOf(l)
    }

    // x-ratelimit-{name}-{limit,remaining,reset}, where the bucket name comes before the field.
    // Linear sends requests, complexity and endpoint-requests buckets this way, with resets in Unix
    // milliseconds. The endpoint-requests bucket takes its name from X-RateLimit-Endpoint-Name when
    // that is a valid name and does not clash with another bucket.
    //
    // Keys whose first part is limit, remaining, reset or used belong to the OpenAI form
    // (x-ratelimit-limit-requests) or the unsuffixed family, so they are left to those parsers. That
    // also keeps Mistral's x-ratelimit-limit-ocr-pages-minute out of here. Other APIs that put the
    // bucket name first are read the same way; resets go through the usual size heuristic.
    // https://linear.app/developers/rate-limiting
    private fun parseNamed(vals: Map<String, String>, now: Instant): List<Limit> {
        val groups = LinkedHashMap<String, Triple>()
        for ((k, v) in vals) {
            if (!k.startsWith("x-ratelimit-")) continue
            val rest = k.removePrefix("x-ratelimit-")
            val dash = rest.lastIndexOf('-')
            if (dash <= 0) continue
            val name = rest.substring(0, dash)
            val field = rest.substring(dash + 1)
            if (field !in FIELDS) continue
            if (name.substringBefore('-') in NOT_NAMED) continue
            if (name == "over") continue // x-ratelimit-over-limit: yes (Fireworks), a flag, not a bucket
            groups.getOrPut(name) { Triple() }.set(field, v)
        }
        val limits = buildLimits(groups, Scheme.X_RATELIMIT_NAMED, now)
        // Kind and window come from the bucket, so rename only after buildLimits. A name that
        // matches another bucket would make the name ambiguous; keep the default then.
        val endpoint = vals["x-ratelimit-endpoint-name"]
        if (endpoint == null || !isLimitName(endpoint) || endpoint.lowercase() in groups) return limits
        return limits.map { if (it.name == "endpoint-requests") it.copy(name = endpoint) else it }
    }

    private val NOT_NAMED = setOf("limit", "remaining", "reset", "used")

    // x-rate-limit-{limit,remaining,reset} and the X API's 24-hour families x-app-limit-24hour-* and
    // x-user-limit-24hour-*. X sends resets as Unix seconds; the size heuristic applies as for the
    // other families.
    //
    // Two neighbors share the default family. Zendesk sends the account limit as a bare
    // x-rate-limit next to x-rate-limit-remaining; it is used as Max when x-rate-limit-limit is
    // absent. Mapbox adds x-rate-limit-interval, the window in seconds.
    // https://docs.x.com/x-api/fundamentals/rate-limits
    // https://developer.zendesk.com/documentation/api-basics/best-practices/best-practices-for-avoiding-rate-limiting
    // https://docs.mapbox.com/api/
    private fun parseDashed(vals: Map<String, String>, now: Instant): List<Limit> {
        val out = ArrayList<Limit>()
        for ((prefix, name, window) in DASHED_FAMILIES) {
            var lim = vals[prefix + "limit"]
            if (lim == null && name == "default") lim = vals["x-rate-limit"]
            val rem = vals[prefix + "remaining"]
            val rst = vals[prefix + "reset"]
            if (lim == null && rem == null && rst == null) continue
            var w = window
            if (name == "default") {
                val s = vals["x-rate-limit-interval"]?.let(::parseCount)
                if (s != null && s > 0 && s < MAX_WINDOW_SECONDS) w = Duration.ofSeconds(s)
            }
            val l = Limit(
                name = name,
                kind = Kind.REQUESTS,
                scheme = Scheme.X_RATELIMIT_DASHED,
                max = lim?.let(::parseCount),
                remaining = rem?.let(::parseCount),
                reset = rst?.let { parseReset(it, now) },
                window = w,
            )
            if (l.max == null && l.remaining == null && l.reset == null) continue
            out.add(l)
        }
        return out
    }

    private val DASHED_FAMILIES = listOf(
        kotlin.Triple("x-rate-limit-", "default", null as Duration?),
        kotlin.Triple("x-app-limit-24hour-", "app-24hour", Duration.ofHours(24)),
        kotlin.Triple("x-user-limit-24hour-", "user-24hour", Duration.ofHours(24)),
    )

    // HubSpot's headers. The rolling window (x-hubspot-ratelimit-max, -remaining,
    // -interval-milliseconds) becomes the "interval" limit; x-hubspot-ratelimit-daily and
    // -daily-remaining become "daily". HubSpot sends no reset time for either, so reset stays null
    // and waitFor ignores them. The deprecated -secondly pair is skipped.
    // https://developers.hubspot.com/docs/developer-tooling/platform/usage-guidelines
    private fun parseHubSpot(vals: Map<String, String>): List<Limit> {
        val p = "x-hubspot-ratelimit-"
        val out = ArrayList<Limit>()
        val maxV = vals[p + "max"]
        val rem = vals[p + "remaining"]
        if (maxV != null || rem != null) {
            val ms = vals[p + "interval-milliseconds"]?.let(::parseCount)
            val l = Limit(
                name = "interval",
                kind = Kind.REQUESTS,
                scheme = Scheme.HUBSPOT,
                max = maxV?.let(::parseCount),
                remaining = rem?.let(::parseCount),
                window = if (ms != null && ms > 0 && ms < MAX_WINDOW_MILLIS) Duration.ofMillis(ms) else null,
            )
            if (l.max != null || l.remaining != null) out.add(l)
        }
        val day = vals[p + "daily"]
        val dayRem = vals[p + "daily-remaining"]
        if (day != null || dayRem != null) {
            val l = Limit(
                name = "daily",
                kind = Kind.REQUESTS,
                scheme = Scheme.HUBSPOT,
                max = day?.let(::parseCount),
                remaining = dayRem?.let(::parseCount),
                window = Duration.ofHours(24),
            )
            if (l.max != null || l.remaining != null) out.add(l)
        }
        return out
    }

    // x-shopify-shop-api-call-limit from Shopify's REST Admin API. The value is "used/size" for a
    // leaky bucket, such as "32/40". Used and Max come straight from it and Remaining is the
    // difference. Shopify sends no reset time; the bucket drains at a rate that depends on the plan.
    // https://shopify.dev/docs/api/admin-rest/usage/rate-limits
    private fun parseShopify(vals: Map<String, String>): List<Limit> {
        val v = vals["x-shopify-shop-api-call-limit"] ?: return emptyList()
        val slash = v.indexOf('/')
        if (slash < 0) return emptyList()
        val used = parseCount(v.substring(0, slash)) ?: return emptyList()
        val size = parseCount(v.substring(slash + 1))
        if (size == null || size <= 0) return emptyList()
        return listOf(
            Limit(
                name = "default",
                kind = Kind.REQUESTS,
                scheme = Scheme.SHOPIFY,
                max = size,
                remaining = maxOf(size - used, 0),
                used = used,
            ),
        )
    }

    // Zendesk's per-endpoint headers, zendesk-ratelimit-{name}: total=100; remaining=99; resets=41.
    // total is the allocation, remaining what is left and resets the seconds until it refills. The
    // name is the endpoint ("tickets-index", "tickets-update", "search-index"). Zendesk's
    // account-wide limit arrives in x-rate-limit and the RateLimit-* trio, read by the other parsers.
    // https://developer.zendesk.com/documentation/api-basics/best-practices/best-practices-for-avoiding-rate-limiting
    private fun parseZendesk(vals: Map<String, String>, now: Instant): List<Limit> {
        val p = "zendesk-ratelimit-"
        val out = ArrayList<Limit>()
        for ((k, v) in vals) {
            if (!k.startsWith(p)) continue
            val name = k.removePrefix(p)
            if (!isLimitName(name)) continue
            var max: Long? = null
            var remaining: Long? = null
            var reset: Instant? = null
            for (part in v.split(';')) {
                val eq = part.indexOf('=')
                if (eq < 0) continue
                val value = part.substring(eq + 1).trim()
                when (part.substring(0, eq).trim().lowercase()) {
                    "total" -> max = parseCount(value)
                    "remaining" -> remaining = parseCount(value)
                    "resets" -> parseSeconds(value)?.let { d -> reset = plusClamped(now, d) }
                }
            }
            if (max == null && remaining == null && reset == null) continue
            out.add(Limit(name, Kind.REQUESTS, Scheme.ZENDESK, max, remaining, null, reset))
        }
        return out
    }

    private val FIELDS = setOf("limit", "remaining", "reset")

    private class Triple {
        var limit: String? = null
        var remaining: String? = null
        var reset: String? = null

        fun set(field: String, v: String) {
            when (field) {
                "limit" -> limit = v
                "remaining" -> remaining = v
                "reset" -> reset = v
            }
        }
    }

    private fun buildLimits(groups: Map<String, Triple>, scheme: Scheme, now: Instant): List<Limit> =
        groups.mapNotNull { (name, g) ->
            val l = Limit(
                name = name,
                kind = kindOf(name),
                scheme = scheme,
                max = g.limit?.let(::parseCount),
                remaining = g.remaining?.let(::parseCount),
                reset = g.reset?.let { parseReset(it, now) },
                window = windowOf(name),
            )
            if (l.max == null && l.remaining == null && l.reset == null) null else l
        }
}

private val WINDOW_SUFFIXES = listOf(
    "-second" to Duration.ofSeconds(1),
    "-minute" to Duration.ofMinutes(1),
    "-hour" to Duration.ofHours(1),
    "-day" to Duration.ofDays(1),
)

/** Maps a bucket name to a [Kind]. */
internal fun kindOf(name: String): Kind {
    var n = name.replace('_', '-').lowercase()
    WINDOW_SUFFIXES.firstOrNull { n.endsWith(it.first) }?.let { n = n.removeSuffix(it.first) }
    return when {
        n.endsWith("input-tokens") -> Kind.INPUT_TOKENS
        n.endsWith("output-tokens") -> Kind.OUTPUT_TOKENS
        "tokens" in n -> Kind.TOKENS
        n == "concurrent-requests" -> Kind.CONCURRENT_REQUESTS
        n == "requests" || n == "req" || n.endsWith("-requests") || n.endsWith("-req") -> Kind.REQUESTS
        else -> Kind(n.replace('-', '_'))
    }
}

/** Infers the window from names such as `tokens-minute` (Mistral). */
internal fun windowOf(name: String): Duration? = WINDOW_SUFFIXES.firstOrNull { name.endsWith(it.first) }?.second

/**
 * Accepts a short header token (letters, digits, `_`, `-`, `.`) as a limit name, so odd values
 * never end up in logs or metrics labels.
 */
internal fun isLimitName(v: String): Boolean =
    v.isNotEmpty() && v.length <= 64 &&
        v.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_' || it == '-' || it == '.' }

// Lower-cased header names whose values are split back at the commas by splitJoined.
private val SPLIT_PREFIXES = listOf(
    "retry-after", "x-ratelimit-", "ratelimit-", "anthropic-", "x-rate-limit", "x-app-limit-", "x-user-limit-",
    "x-hubspot-ratelimit-", "x-shopify-shop-api-call-limit", "zendesk-ratelimit-",
)

private val DAY_NAMES = listOf(
    "Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun",
    "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday",
)

/**
 * Splits a value that was joined from repeated header lines with `", "`, in order. A piece that is
 * only a day name is kept together with the next one, so `Wed, 21 Oct 2015 07:28:00 GMT` (and the
 * RFC 850 form) stays whole. [name] must be lower case. Only rate limit headers are split, and not
 * the lists (`ratelimit`, `ratelimit-policy`, `ratelimit-limit`).
 */
internal fun splitJoined(name: String, value: String): List<String> {
    if (',' !in value || name == "ratelimit-limit" || name == "ratelimit-policy" ||
        SPLIT_PREFIXES.none { name.startsWith(it) }
    ) {
        return listOf(value)
    }
    val parts = value.split(',')
    val out = ArrayList<String>(parts.size)
    var i = 0
    while (i < parts.size) {
        val t = parts[i].trim()
        if (i + 1 < parts.size && DAY_NAMES.any { it.equals(t, ignoreCase = true) }) {
            out.add(parts[i] + "," + parts[i + 1])
            i += 2
            continue
        }
        out.add(parts[i])
        i++
    }
    return out
}

/** Digits with at most one dot. */
internal fun isPlainNumber(v: String): Boolean {
    if (v.isEmpty()) return false
    var dot = false
    for (c in v) {
        when {
            c in '0'..'9' -> {}
            c == '.' && !dot -> dot = true
            else -> return false
        }
    }
    return true
}

/** Parses a plain number. Values too large for a double come back as +Infinity. */
internal fun parsePlainDouble(v: String): Double? = if (isPlainNumber(v)) v.toDoubleOrNull() else null

/**
 * A non-negative decimal number of seconds. The spec only allows integers, but fractions show up in
 * the wild. Values too large are clamped, so a caller still sees that the server asked for a very
 * long wait.
 */
internal fun parseSeconds(v: String): Duration? = parsePlainDouble(v)?.let { clampNanos(it * NANOS_PER_SECOND) }

internal fun clampNanos(ns: Double): Duration = when {
    ns.isNaN() || ns <= 0 -> Duration.ZERO
    ns >= Long.MAX_VALUE.toDouble() -> MAX_WAIT
    else -> Duration.ofNanos(ns.toLong())
}

internal fun parseCount(raw: String): Long? {
    val v = raw.trim()
    v.toLongOrNull()?.let { return if (it >= 0) it else null }
    // Some servers send "100.0".
    val f = parsePlainDouble(v) ?: return null
    return if (f < Long.MAX_VALUE.toDouble() && f == Math.floor(f)) f.toLong() else null
}

private fun plusClamped(now: Instant, d: Duration): Instant? = try {
    now.plus(d)
} catch (ignored: ArithmeticException) {
    null
} catch (ignored: java.time.DateTimeException) {
    null
}

/**
 * Turns a reset value into an instant. Accepts RFC 3339 timestamps (Anthropic), HTTP-dates, Go
 * duration strings such as `1s`, `6m0s`, `20ms` (OpenAI, Groq), and bare numbers resolved by size:
 * at least 1e12 is Unix milliseconds (OpenRouter), at least 1e9 is Unix seconds (GitHub), anything
 * smaller is seconds from now (IETF, Azure OpenAI). Values above 1e14 are rejected.
 */
internal fun parseReset(raw: String, now: Instant): Instant? {
    val v = raw.trim()
    if (v.isEmpty()) return null
    parsePlainDouble(v)?.let { f ->
        return when {
            f.isInfinite() -> null
            f >= EPOCH_MILLIS_MIN -> if (f > EPOCH_MILLIS_MAX) null else Instant.ofEpochMilli(f.toLong())
            f >= EPOCH_SECONDS_MIN -> {
                val sec = Math.floor(f)
                Instant.ofEpochSecond(sec.toLong(), ((f - sec) * NANOS_PER_SECOND).toLong())
            }
            else -> plusClamped(now, Duration.ofNanos((f * NANOS_PER_SECOND).toLong()))
        }
    }
    try {
        return OffsetDateTime.parse(v, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant()
    } catch (ignored: DateTimeParseException) {
        // not RFC 3339
    }
    HttpDate.parse(v, now)?.let { return it }
    return GoDuration.parse(v)?.let { plusClamped(now, it) }
}
