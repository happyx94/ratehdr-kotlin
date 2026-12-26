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
                    val v = value.trim()
                    if (v.isNotEmpty() && k !in vals) vals[k] = v
                }
            }
        }

        val source = ArrayList<Scheme>()
        val retryAfter = parseRetryAfter(vals, now)
        if (retryAfter != null) source.add(Scheme.RETRY_AFTER)

        val limits = ArrayList<Limit>()
        limits += parseIetf(rl, rlp, now)
        limits += parseIetfLegacy(vals, now)
        limits += parseSuffixed(vals, now)
        limits += parseAnthropic(vals, now)
        limits += parseXRateLimit(vals, now)
        limits.forEach { source.add(it.scheme) }
        limits.sortWith(compareBy<Limit> { it.scheme.ordinal }.thenBy { it.name })

        return RateLimitInfo(now, schemeSet(source), java.util.Collections.unmodifiableList(limits), retryAfter)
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

    private fun parseIetf(rl: List<String>, rlp: List<String>, now: Instant): List<Limit> {
        if (rl.isEmpty() && rlp.isEmpty()) return emptyList()
        val byName = LinkedHashMap<String, Limit>()
        fun get(id: String): Limit = byName.getOrPut(id.lowercase()) { Limit(id, Kind.REQUESTS, Scheme.IETF) }
        fun put(l: Limit) {
            byName[l.name.lowercase()] = l
        }

        StructuredFields.parseList(rlp.joinToString(", "))?.forEach { item ->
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
            if (w != null && w < MAX_WINDOW_SECONDS) l = l.copy(reset = now.plusSeconds(w))
            put(l)
        }
        return byName.values.toList()
    }

    // RateLimit-Limit, RateLimit-Remaining and RateLimit-Reset from drafts 00 to 06. Reset is
    // delta-seconds by spec, but the size heuristic applies because some servers send a timestamp.
    private fun parseIetfLegacy(vals: Map<String, String>, now: Instant): List<Limit> {
        val lim = vals["ratelimit-limit"]
        val rem = vals["ratelimit-remaining"]
        val rst = vals["ratelimit-reset"]
        if (lim == null && rem == null && rst == null) return emptyList()
        var l = Limit("default", Kind.REQUESTS, Scheme.IETF_LEGACY)
        if (lim != null) {
            val (max, window) = parseLegacyLimit(lim)
            l = l.copy(max = max, window = window)
        }
        if (rem != null) l = l.copy(remaining = parseCount(firstToken(rem)))
        if (rst != null) l = l.copy(reset = parseReset(firstToken(rst), now))
        return if (l.max == null && l.remaining == null && l.reset == null) emptyList() else listOf(l)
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
    private fun parseXRateLimit(vals: Map<String, String>, now: Instant): List<Limit> {
        val lim = vals["x-ratelimit-limit"]
        val rem = vals["x-ratelimit-remaining"]
        val rst = vals["x-ratelimit-reset"]
        val after = vals["x-ratelimit-reset-after"]
        val used = vals["x-ratelimit-used"]
        if (lim == null && rem == null && rst == null && after == null && used == null) return emptyList()
        val name = vals["x-ratelimit-resource"] ?: "default"
        var reset = after?.let { parseSeconds(it) }?.let { plusClamped(now, it) }
        if (reset == null && rst != null) reset = parseReset(rst, now)
        val l = Limit(
            name = name,
            kind = Kind.REQUESTS,
            scheme = Scheme.X_RATELIMIT,
            max = lim?.let(::parseCount),
            remaining = rem?.let(::parseCount),
            used = used?.let(::parseCount),
            reset = reset,
        )
        return if (l.max == null && l.remaining == null && l.used == null && l.reset == null) emptyList() else listOf(l)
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
            else -> now.plusNanos((f * NANOS_PER_SECOND).toLong())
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
