package io.github.happyx94.ratehdr

import java.math.BigDecimal
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * HTTP-date (RFC 9110 section 5.6.7) in its three forms: IMF-fixdate, RFC 850 and asctime.
 * The day name is checked for shape only (three letters, or six to nine in RFC 850 dates); Go's
 * http.ParseTime also rejects names that are not real days.
 *
 * RFC 850 dates have a two-digit year. RFC 9110 says to read it as the nearest matching year that
 * is not more than 50 years after [now], so on 2026-12-22, 22-Dec-76 is 2076 but 01-Jan-77 is
 * 1977.
 */
internal object HttpDate {
    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    // Day and month names are matched in any case, as Go's time.Parse does.

    // Sun, 06 Nov 1994 08:49:37 GMT
    private val IMF = Regex("""[A-Za-z]{3}, (\d{2}) ([A-Za-z]{3}) (\d{4}) (\d{2}):(\d{2}):(\d{2}) GMT""")

    // Sunday, 06-Nov-94 08:49:37 GMT
    private val RFC850 = Regex("""[A-Za-z]{6,9}, (\d{2})-([A-Za-z]{3})-(\d{2}) (\d{2}):(\d{2}):(\d{2}) GMT""")

    // Sun Nov  6 08:49:37 1994
    private val ASCTIME = Regex("""[A-Za-z]{3} ([A-Za-z]{3}) ([ \d]\d) (\d{2}):(\d{2}):(\d{2}) (\d{4})""")

    fun parse(v: String, now: Instant): Instant? {
        IMF.matchEntire(v)?.destructured?.let { (d, mon, y, h, mi, s) ->
            return build(y.toInt(), mon, d.toInt(), h, mi, s)
        }
        RFC850.matchEntire(v)?.destructured?.let { (d, mon, yy, h, mi, s) ->
            return rfc850(yy.toInt(), mon, d.toInt(), h, mi, s, now)
        }
        ASCTIME.matchEntire(v)?.destructured?.let { (mon, d, h, mi, s, y) ->
            return build(y.toInt(), mon, d.trim().toInt(), h, mi, s)
        }
        return null
    }

    private fun rfc850(yy: Int, mon: String, day: Int, h: String, mi: String, s: String, now: Instant): Instant? {
        // The window (now - 50 years, now + 50 years] holds exactly one year with these last two
        // digits; null if that year has no such date (29 Feb).
        val (low, high, base) = try {
            val nowUtc = ZonedDateTime.ofInstant(now, ZoneOffset.UTC)
            Triple(
                nowUtc.minusYears(50).toInstant(),
                nowUtc.plusYears(50).toInstant(),
                nowUtc.year - Math.floorMod(nowUtc.year, 100) + yy,
            )
        } catch (ignored: DateTimeException) {
            return null // now is too close to the ends of the Instant range
        }
        for (year in intArrayOf(base, base - 100, base + 100)) {
            val t = build(year, mon, day, h, mi, s) ?: continue
            if (t > low && t <= high) return t
        }
        return null
    }

    private fun build(year: Int, mon: String, day: Int, h: String, mi: String, s: String): Instant? {
        val m = MONTHS.indexOfFirst { it.equals(mon, ignoreCase = true) } + 1
        if (m == 0) return null
        return try {
            LocalDateTime.of(year, m, day, h.toInt(), mi.toInt(), s.toInt()).toInstant(ZoneOffset.UTC)
        } catch (ignored: DateTimeException) {
            null
        }
    }
}

/**
 * Go's time.ParseDuration for non-negative values: one or more decimal numbers, each with a unit
 * (ns, us, µs, ms, s, m, h), such as `300ms` or `2h45m`. A bare `0` is allowed.
 */
internal object GoDuration {
    private val UNITS = mapOf(
        "ns" to 1L,
        "us" to 1_000L,
        "\u00b5s" to 1_000L, // micro sign
        "\u03bcs" to 1_000L, // Greek mu
        "ms" to 1_000_000L,
        "s" to 1_000_000_000L,
        "m" to 60_000_000_000L,
        "h" to 3_600_000_000_000L,
    ).mapValues { BigDecimal.valueOf(it.value) }

    private val MAX_NANOS = BigDecimal.valueOf(Long.MAX_VALUE)

    fun parse(raw: String): Duration? {
        var s = raw
        if (s.startsWith("+")) s = s.substring(1)
        if (s == "0") return Duration.ZERO
        if (s.isEmpty()) return null
        var total = BigDecimal.ZERO
        var i = 0
        while (i < s.length) {
            val numStart = i
            var dot = false
            var digits = 0
            while (i < s.length && (s[i].isAsciiDigit() || (s[i] == '.' && !dot))) {
                if (s[i] == '.') dot = true else digits++
                i++
            }
            if (digits == 0) return null
            val n = s.substring(numStart, i).toBigDecimalOrNull() ?: return null
            val unitStart = i
            while (i < s.length && !s[i].isAsciiDigit() && s[i] != '.') i++
            val unit = UNITS[s.substring(unitStart, i)] ?: return null
            total += n * unit
            if (total > MAX_NANOS) return null // Go reports overflow as an error
        }
        return Duration.ofNanos(total.toBigInteger().toLong())
    }

    private fun Char.isAsciiDigit() = this in '0'..'9'
}
