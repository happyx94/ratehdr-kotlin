package io.github.happyx94.ratehdr

import java.math.BigDecimal
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * HTTP-date (RFC 9110 section 5.6.7) in its three forms: IMF-fixdate, RFC 850 and asctime.
 * The day name is checked for shape only, like Go's http.ParseTime.
 */
internal object HttpDate {
    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    // Sun, 06 Nov 1994 08:49:37 GMT
    private val IMF = Regex("""[A-Z][a-z]{2}, (\d{2}) ([A-Z][a-z]{2}) (\d{4}) (\d{2}):(\d{2}):(\d{2}) GMT""")

    // Sunday, 06-Nov-94 08:49:37 GMT
    private val RFC850 = Regex("""[A-Z][a-z]{5,8}, (\d{2})-([A-Z][a-z]{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2}) GMT""")

    // Sun Nov  6 08:49:37 1994
    private val ASCTIME = Regex("""[A-Z][a-z]{2} ([A-Z][a-z]{2}) ([ \d]\d) (\d{2}):(\d{2}):(\d{2}) (\d{4})""")

    fun parse(v: String): Instant? {
        IMF.matchEntire(v)?.destructured?.let { (d, mon, y, h, mi, s) ->
            return build(y.toInt(), mon, d.toInt(), h, mi, s)
        }
        RFC850.matchEntire(v)?.destructured?.let { (d, mon, yy, h, mi, s) ->
            val y2 = yy.toInt()
            return build(if (y2 >= 69) 1900 + y2 else 2000 + y2, mon, d.toInt(), h, mi, s)
        }
        ASCTIME.matchEntire(v)?.destructured?.let { (mon, d, h, mi, s, y) ->
            return build(y.toInt(), mon, d.trim().toInt(), h, mi, s)
        }
        return null
    }

    private fun build(year: Int, mon: String, day: Int, h: String, mi: String, s: String): Instant? {
        val m = MONTHS.indexOf(mon) + 1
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
