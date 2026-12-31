package io.github.happyx94.ratehdr

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import java.time.Duration
import java.time.Instant

private val NOW: Instant = Instant.parse("2026-12-22T02:15:00Z")

private fun hdr(vararg kv: String): List<Pair<String, String>> = kv.toList().chunked(2).map { it[0] to it[1] }

private fun parse(vararg kv: String) = RateLimitInfo.parseLines(hdr(*kv), NOW)

private fun after(d: Duration): Instant = NOW.plus(d)

private fun secs(n: Long) = Duration.ofSeconds(n)

private fun millis(n: Long) = Duration.ofMillis(n)

private fun lim(
    name: String,
    kind: Kind,
    scheme: Scheme,
    max: Long?,
    remaining: Long?,
    reset: Instant?,
    window: Duration? = null,
) = Limit(name, kind, scheme, max, remaining, null, reset, window)

class ParseTest {
    private class Case(
        val name: String,
        val headers: List<Pair<String, String>>,
        val source: Set<Scheme>,
        val limits: List<Limit> = emptyList(),
        val retryAfter: Duration? = null,
    )

    @TestFactory
    fun providers(): List<DynamicTest> = listOf(
        // Sample values from https://developers.openai.com/api/docs/guides/rate-limits
        Case(
            "openai",
            hdr(
                "Retry-After", "56",
                "x-ratelimit-limit-requests", "60",
                "x-ratelimit-limit-tokens", "150000",
                "x-ratelimit-remaining-requests", "59",
                "x-ratelimit-remaining-tokens", "149984",
                "x-ratelimit-reset-requests", "1s",
                "x-ratelimit-reset-tokens", "6m0s",
                "x-ratelimit-limit-project-tokens", "60000",
                "x-ratelimit-remaining-project-tokens", "57000",
                "x-ratelimit-reset-project-tokens", "3s",
                "x-request-id", "req_123",
            ),
            setOf(Scheme.RETRY_AFTER, Scheme.OPENAI),
            listOf(
                lim("project-tokens", Kind.TOKENS, Scheme.OPENAI, 60000, 57000, after(secs(3))),
                lim("requests", Kind.REQUESTS, Scheme.OPENAI, 60, 59, after(secs(1))),
                lim("tokens", Kind.TOKENS, Scheme.OPENAI, 150000, 149984, after(Duration.ofMinutes(6))),
            ),
            secs(56),
        ),
        // https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/quota
        Case(
            "azure openai",
            hdr(
                "x-ratelimit-limit-requests", "60",
                "x-ratelimit-limit-tokens", "150000",
                "x-ratelimit-remaining-requests", "59",
                "x-ratelimit-remaining-tokens", "149984",
                "x-ratelimit-reset-requests", "10",
                "x-ratelimit-reset-tokens", "300",
                "retry-after-ms", "2000",
            ),
            setOf(Scheme.RETRY_AFTER, Scheme.OPENAI),
            listOf(
                lim("requests", Kind.REQUESTS, Scheme.OPENAI, 60, 59, after(secs(10))),
                lim("tokens", Kind.TOKENS, Scheme.OPENAI, 150000, 149984, after(secs(300))),
            ),
            secs(2),
        ),
        // https://console.groq.com/docs/rate-limits
        Case(
            "groq",
            hdr(
                "retry-after", "2",
                "x-ratelimit-limit-requests", "14400",
                "x-ratelimit-limit-tokens", "18000",
                "x-ratelimit-remaining-requests", "14370",
                "x-ratelimit-remaining-tokens", "17997",
                "x-ratelimit-reset-requests", "2m59.56s",
                "x-ratelimit-reset-tokens", "7.66s",
            ),
            setOf(Scheme.RETRY_AFTER, Scheme.OPENAI),
            listOf(
                lim("requests", Kind.REQUESTS, Scheme.OPENAI, 14400, 14370, after(Duration.ofMinutes(2).plusMillis(59560))),
                lim("tokens", Kind.TOKENS, Scheme.OPENAI, 18000, 17997, after(millis(7660))),
            ),
            secs(2),
        ),
        // Mistral names carry the window and send no reset.
        // https://docs.mistral.ai/resources/known-limitations
        Case(
            "mistral",
            hdr(
                "x-ratelimit-limit-tokens-minute", "625000",
                "x-ratelimit-remaining-tokens-minute", "624988",
                "x-ratelimit-tokens-query-cost", "12",
                "x-ratelimit-limit-req-minute", "125",
                "x-ratelimit-limit-ocr-pages-minute", "1000",
                "x-ratelimit-remaining-ocr-pages-minute", "998",
            ),
            setOf(Scheme.OPENAI),
            listOf(
                lim("ocr-pages-minute", Kind("ocr_pages"), Scheme.OPENAI, 1000, 998, null, Duration.ofMinutes(1)),
                lim("req-minute", Kind.REQUESTS, Scheme.OPENAI, 125, null, null, Duration.ofMinutes(1)),
                lim("tokens-minute", Kind.TOKENS, Scheme.OPENAI, 625000, 624988, null, Duration.ofMinutes(1)),
            ),
        ),
        // https://platform.claude.com/docs/en/api/rate-limits
        Case(
            "anthropic",
            hdr(
                "retry-after", "30",
                "anthropic-ratelimit-requests-limit", "50",
                "anthropic-ratelimit-requests-remaining", "0",
                "anthropic-ratelimit-requests-reset", "2026-12-22T02:15:30Z",
                "anthropic-ratelimit-tokens-limit", "120000",
                "anthropic-ratelimit-tokens-remaining", "90000",
                "anthropic-ratelimit-tokens-reset", "2026-12-22T02:15:12Z",
                "anthropic-ratelimit-input-tokens-limit", "100000",
                "anthropic-ratelimit-input-tokens-remaining", "80000",
                "anthropic-ratelimit-input-tokens-reset", "2026-12-22T02:15:12Z",
                "anthropic-ratelimit-output-tokens-limit", "20000",
                "anthropic-ratelimit-output-tokens-remaining", "10000",
                "anthropic-ratelimit-output-tokens-reset", "2026-12-22T02:15:06.5Z",
                "anthropic-priority-input-tokens-limit", "5000",
                "anthropic-priority-input-tokens-remaining", "5000",
                "anthropic-priority-input-tokens-reset", "2026-12-22T02:16:00Z",
                "anthropic-ratelimit-unified-reset", "1790000000",
                "anthropic-organization-id", "org-1",
                "request-id", "req_1",
            ),
            setOf(Scheme.RETRY_AFTER, Scheme.ANTHROPIC),
            listOf(
                lim("input-tokens", Kind.INPUT_TOKENS, Scheme.ANTHROPIC, 100000, 80000, after(secs(12))),
                lim("output-tokens", Kind.OUTPUT_TOKENS, Scheme.ANTHROPIC, 20000, 10000, after(millis(6500))),
                lim("priority-input-tokens", Kind.INPUT_TOKENS, Scheme.ANTHROPIC, 5000, 5000, after(Duration.ofMinutes(1))),
                lim("requests", Kind.REQUESTS, Scheme.ANTHROPIC, 50, 0, after(secs(30))),
                lim("tokens", Kind.TOKENS, Scheme.ANTHROPIC, 120000, 90000, after(secs(12))),
            ),
            secs(30),
        ),
        // https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api
        Case(
            "github",
            hdr(
                "X-RateLimit-Limit", "5000",
                "X-RateLimit-Remaining", "0",
                "X-RateLimit-Used", "5000",
                "X-RateLimit-Reset", "1797906600", // 2026-12-22T02:30:00Z
                "X-RateLimit-Resource", "core",
            ),
            setOf(Scheme.X_RATELIMIT),
            listOf(Limit("core", Kind.REQUESTS, Scheme.X_RATELIMIT, 5000, 0, 5000, after(Duration.ofMinutes(15)))),
        ),
        // Reset in Unix milliseconds. https://openrouter.ai/docs/api-reference/limits
        Case(
            "openrouter",
            hdr(
                "X-RateLimit-Limit", "20",
                "X-RateLimit-Remaining", "0",
                "X-RateLimit-Reset", "1797905760000", // 2026-12-22T02:16:00Z
            ),
            setOf(Scheme.X_RATELIMIT),
            listOf(lim("default", Kind.REQUESTS, Scheme.X_RATELIMIT, 20, 0, after(Duration.ofMinutes(1)))),
        ),
        // Drafts 08-11 parameters, as sent by Cloudflare.
        // https://developers.cloudflare.com/fundamentals/api/reference/limits/
        Case(
            "cloudflare",
            hdr(
                "Ratelimit", "\"default\";r=50;t=30",
                "Ratelimit-Policy", "\"default\";q=100;w=60",
            ),
            setOf(Scheme.IETF),
            listOf(lim("default", Kind.REQUESTS, Scheme.IETF, 100, 50, after(secs(30)), Duration.ofMinutes(1))),
        ),
        // draft-ietf-httpapi-ratelimit-headers-12 examples.
        Case(
            "ietf draft 12",
            hdr(
                "RateLimit-Policy", "burst;q=100;w=60,\"daily\";q=1000;w=86400",
                "RateLimit", "default;a=50;w=30, DAILY;a=0;w=3600;c=1",
            ),
            setOf(Scheme.IETF),
            listOf(
                lim("burst", Kind.REQUESTS, Scheme.IETF, 100, null, null, Duration.ofMinutes(1)),
                lim("daily", Kind.REQUESTS, Scheme.IETF, 1000, 0, after(Duration.ofHours(1)), Duration.ofDays(1)),
                lim("default", Kind.REQUESTS, Scheme.IETF, null, 50, after(secs(30))),
            ),
        ),
        Case(
            "ietf quota unit and partition key",
            hdr(
                "RateLimit-Policy", "\"bytes\";q=1048576;qu=\"content-bytes\";w=60;pk=:dXNlcjE=:",
                "RateLimit", "\"bytes\";a=1024;pk=:dXNlcjE=:",
            ),
            setOf(Scheme.IETF),
            listOf(lim("bytes", Kind("content_bytes"), Scheme.IETF, 1048576, 1024, null, Duration.ofMinutes(1))),
        ),
        // draft-ietf-httpapi-ratelimit-headers-06 example.
        Case(
            "ietf legacy trio",
            hdr("RateLimit-Limit", "10", "RateLimit-Remaining", "1", "RateLimit-Reset", "7"),
            setOf(Scheme.IETF_LEGACY),
            listOf(lim("default", Kind.REQUESTS, Scheme.IETF_LEGACY, 10, 1, after(secs(7)))),
        ),
        Case(
            "ietf legacy with policy in limit",
            hdr("RateLimit-Limit", "100, 100;w=60, 1000;w=3600", "RateLimit-Remaining", "0", "RateLimit-Reset", "42"),
            setOf(Scheme.IETF_LEGACY),
            listOf(lim("default", Kind.REQUESTS, Scheme.IETF_LEGACY, 100, 0, after(secs(42)), Duration.ofMinutes(1))),
        ),
        Case("nothing", hdr("Content-Type", "application/json"), emptySet()),
    ).map { c ->
        DynamicTest.dynamicTest(c.name) {
            val got = RateLimitInfo.parseLines(c.headers, NOW)
            assertEquals(c.source, got.source, "source")
            assertEquals(c.retryAfter, got.retryAfter, "retryAfter")
            assertEquals(c.limits, got.limits)
        }
    }

    @Test
    fun resetHeuristic() {
        val cases = listOf<Pair<String, Instant?>>(
            "0" to NOW,
            "30" to after(secs(30)),
            "59.70" to after(millis(59700)),
            "999999999" to after(secs(999999999)), // just under the epoch threshold
            "1797906600" to Instant.ofEpochSecond(1797906600),
            "1797906600.5" to Instant.ofEpochSecond(1797906600, 500_000_000),
            "1797906600000" to Instant.ofEpochMilli(1797906600000),
            "20ms" to after(millis(20)),
            "1h2m3.5s" to after(Duration.ofHours(1).plusMinutes(2).plusMillis(3500)),
            "2026-12-22T02:15:30Z" to after(secs(30)),
            "2026-12-21T18:15:30-08:00" to after(secs(30)),
            "Tue, 22 Dec 2026 02:16:00 GMT" to after(Duration.ofMinutes(1)),
            "Tuesday, 22-Dec-26 02:16:00 GMT" to after(Duration.ofMinutes(1)),
            "Tue Dec 22 02:16:00 2026" to after(Duration.ofMinutes(1)),
            "-5" to null,
            "-5s" to null,
            "1e9" to null,
            "soon" to null,
            "" to null,
            "99999999999999999999" to null,
            "100000000000000" to Instant.ofEpochMilli(100000000000000), // upper cap, year 5138
            "100000000000001" to null,
            "1797906600000000" to null, // microseconds
            "1797906600000000000" to null, // nanoseconds
        )
        for ((input, want) in cases) {
            assertEquals(want, parseReset(input, NOW), "parseReset(\"$input\")")
        }
    }

    @Test
    fun retryAfter() {
        val maxDuration = Duration.ofNanos(Long.MAX_VALUE)
        val cases = listOf<Pair<List<Pair<String, String>>, Duration?>>(
            hdr("Retry-After", "120") to secs(120),
            hdr("Retry-After", "0") to Duration.ZERO,
            hdr("Retry-After", "1.5") to millis(1500),
            hdr("Retry-After", "Tue, 22 Dec 2026 02:15:15 GMT") to secs(15),
            hdr("Retry-After", "Wed, 21 Oct 2015 07:28:00 GMT") to Duration.ZERO,
            hdr("Retry-After", "1", "retry-after-ms", "750") to millis(750),
            hdr("Retry-After", "3", "retry-after-ms", "x") to secs(3),
            hdr("retry-after", "4") to secs(4),
            hdr("Retry-After", "-1") to null,
            hdr("Retry-After", "later") to null,
            hdr("Retry-After", "") to null,
            hdr("Retry-After", "9223372036.854776") to maxDuration,
            hdr("Retry-After", "9223372030") to secs(9223372030),
            hdr("Retry-After", "9".repeat(400)) to maxDuration,
            hdr("retry-after-ms", "9223372036854.776") to maxDuration,
            hdr("retry-after-ms", "1e3") to null,
        )
        for ((h, want) in cases) {
            val info = RateLimitInfo.parseLines(h, NOW)
            assertEquals(want, info.retryAfter, "$h")
            assertEquals(want != null, Scheme.RETRY_AFTER in info.source, "source for $h")
        }
    }

    @Test
    fun waitFor() {
        val cases = listOf<Pair<List<Pair<String, String>>, Duration?>>(
            hdr("Retry-After", "5", "x-ratelimit-remaining-requests", "0", "x-ratelimit-reset-requests", "1m") to secs(5),
            hdr(
                "x-ratelimit-remaining-requests", "0", "x-ratelimit-reset-requests", "10s",
                "x-ratelimit-remaining-tokens", "0", "x-ratelimit-reset-tokens", "20s",
            ) to secs(20),
            hdr(
                "x-ratelimit-remaining-requests", "0", "x-ratelimit-reset-requests", "10s",
                "x-ratelimit-remaining-tokens", "500", "x-ratelimit-reset-tokens", "5m",
            ) to secs(10),
            hdr("X-RateLimit-Remaining", "0", "X-RateLimit-Reset", "1797900000") to Duration.ZERO,
            hdr("x-ratelimit-remaining-requests", "3", "x-ratelimit-reset-requests", "10s") to null,
            hdr("x-ratelimit-remaining-tokens-minute", "0") to null,
            hdr("X-RateLimit-Remaining", "0", "X-RateLimit-Reset", "1797906600", "X-RateLimit-Reset-After", "2.5") to millis(2500),
            hdr("RateLimit", "\"x\";a=0;w=9") to secs(9),
            hdr() to null,
        )
        for ((h, want) in cases) {
            assertEquals(want, RateLimitInfo.parseLines(h, NOW).waitFor(), "$h")
        }
    }

    @Test
    fun waitForRetry() {
        val cases = listOf<Pair<List<Pair<String, String>>, Duration?>>(
            hdr("Retry-After", "7", "x-ratelimit-reset-tokens", "2s") to secs(7),
            hdr(
                "x-ratelimit-remaining-tokens", "0", "x-ratelimit-reset-tokens", "9s",
                "x-ratelimit-remaining-requests", "5", "x-ratelimit-reset-requests", "1s",
            ) to secs(9),
            hdr(
                "x-ratelimit-remaining-tokens", "100", "x-ratelimit-reset-tokens", "6m0s",
                "x-ratelimit-remaining-requests", "5", "x-ratelimit-reset-requests", "1s",
            ) to secs(1),
            hdr("anthropic-ratelimit-requests-remaining", "3", "anthropic-ratelimit-requests-reset", "2026-12-22T02:14:00Z") to null,
            hdr("Content-Type", "text/plain") to null,
        )
        for ((h, want) in cases) {
            assertEquals(want, RateLimitInfo.parseLines(h, NOW).waitForRetry(), "$h")
        }
    }

    @Test
    fun hugeWaitsAreClamped() {
        val max = Duration.ofNanos(Long.MAX_VALUE)
        assertEquals(max, parse("Retry-After", "Fri, 31 Dec 9999 23:59:59 GMT").retryAfter)
        val far = parse(
            "anthropic-ratelimit-requests-remaining", "0",
            "anthropic-ratelimit-requests-reset", "9999-12-31T23:59:59Z",
        )
        assertEquals(max, far.waitFor())
        assertEquals(max, far.waitForRetry())
    }

    @Test
    fun ietfMalformedIgnored() {
        for (v in listOf(
            "\"a\";r=1,",
            "\"a\";r=1 \"b\";r=2",
            "10;w=1", // draft-06 style policy item, not a token or string
            "\"unterminated;r=1",
            "(inner list);r=1",
            "\"a\";R=1",
        )) {
            assertEquals(emptyList<Limit>(), parse("RateLimit", v).limits, "RateLimit $v")
        }
        // Empty identifiers are skipped.
        assertEquals(emptyList<Limit>(), parse("RateLimit-Policy", "\"\";q=0", "RateLimit", "\"\";a=1").limits)
        // A missing required parameter skips only that item.
        val info = parse("RateLimit", "\"a\";w=1, \"b\";a=2")
        assertEquals(listOf("b"), info.limits.map { it.name })
    }

    @Test
    fun ietfMultipleFieldLines() {
        assertEquals(2, parse("RateLimit", "\"a\";a=1", "RateLimit", "\"b\";a=2").limits.size)
    }

    @Test
    fun ietfConcurrentRequests() {
        val info = parse("RateLimit-Policy", "\"conc\";q=10;qu=\"concurrent-requests\"", "RateLimit", "\"conc\";a=0")
        assertEquals(1, info.limits.size)
        assertEquals(Kind.CONCURRENT_REQUESTS, info.limits[0].kind)
        assertEquals(10L, info.limits[0].max)
        assertNull(info.find(Kind.REQUESTS), "concurrent-requests should not count as requests")
    }

    @Test
    fun countParsing() {
        val cases = mapOf("5" to 5L, " 7 " to 7L, "100.0" to 100L, "1.5" to null, "-3" to null, "abc" to null)
        for ((input, want) in cases) assertEquals(want, parseCount(input), "parseCount(\"$input\")")
    }

    @Test
    fun kinds() {
        val cases = mapOf(
            "requests" to Kind.REQUESTS,
            "req-minute" to Kind.REQUESTS,
            "tokens" to Kind.TOKENS,
            "tokens_usage_based" to Kind.TOKENS,
            "project-tokens" to Kind.TOKENS,
            "input-tokens" to Kind.INPUT_TOKENS,
            "priority-output-tokens" to Kind.OUTPUT_TOKENS,
            "fast-input-tokens" to Kind.INPUT_TOKENS,
            "content-bytes" to Kind("content_bytes"),
            "images" to Kind("images"),
            "concurrent-requests" to Kind.CONCURRENT_REQUESTS,
        )
        for ((input, want) in cases) assertEquals(want, kindOf(input), "kindOf(\"$input\")")
    }

    @Test
    fun find() {
        val info = parse("x-ratelimit-remaining-tokens", "9", "x-ratelimit-remaining-requests", "1")
        assertEquals(9L, info.find(Kind.TOKENS)?.remaining)
        assertNull(info.find(Kind.INPUT_TOKENS))
    }

    @Test
    fun emptyValuesSkipped() {
        val info = parse("x-ratelimit-remaining-requests", "", "x-ratelimit-remaining-requests", "4")
        assertEquals(listOf(4L), info.limits.map { it.remaining })
        assertTrue(parse("x-ratelimit-remaining-requests", "n/a").limits.isEmpty())
    }

    @Test
    fun mapInputCanonicalSpellingWins() {
        repeat(20) {
            val a = RateLimitInfo.parse(
                linkedMapOf("retry-after" to listOf("9"), "Retry-After" to listOf("1"), "RETRY-AFTER" to listOf("5")),
                NOW,
            )
            assertEquals(secs(1), a.retryAfter, "canonical key should win")
            val b = RateLimitInfo.parse(linkedMapOf("retry-after" to listOf("9"), "RETRY-AFTER" to listOf("5")), NOW)
            assertEquals(secs(5), b.retryAfter, "sorted order should win")
        }
    }

    @Test
    fun mapInputIgnoresNullKeysAndValues() {
        val m = HashMap<String?, List<String?>?>()
        m[null] = listOf("HTTP/1.1 429 Too Many Requests")
        m["Retry-After"] = listOf(null, "3")
        m["X-Other"] = null
        assertEquals(secs(3), RateLimitInfo.parse(m, NOW).retryAfter)
    }

    @Test
    fun linesFirstNonEmptyWins() {
        assertEquals(secs(2), parse("retry-after", " ", "Retry-After", "2", "RETRY-AFTER", "8").retryAfter)
    }

    @Test
    fun exhaustedAndEmpty() {
        assertTrue(Limit("x", Kind.REQUESTS, Scheme.OPENAI, remaining = 0).isExhausted)
        assertFalse(Limit("x", Kind.REQUESTS, Scheme.OPENAI).isExhausted)
        assertTrue(parse().isEmpty)
        assertFalse(parse("Retry-After", "1").isEmpty)
    }

    @Test
    fun limitValueSemantics() {
        val a = Limit("core", Kind.REQUESTS, Scheme.X_RATELIMIT, 10, 3, 7, NOW, secs(60))
        val b = Limit("core", Kind.REQUESTS, Scheme.X_RATELIMIT, 10, 3, 7, NOW, secs(60))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFalse(a == Limit("core", Kind.REQUESTS, Scheme.X_RATELIMIT, 10, 2, 7, NOW, secs(60)))
        assertFalse(a == a.copy(window = null))
        assertEquals(
            "Limit(name=core, kind=requests, scheme=X_RATELIMIT, max=10, remaining=3, used=7, " +
                "reset=2026-12-22T02:15:00Z, window=PT1M)",
            a.toString(),
        )
    }

    @Test
    fun goDurations() {
        assertEquals(Duration.ofNanos(1500), GoDuration.parse("1.5us"))
        assertEquals(Duration.ofNanos(2000), GoDuration.parse("2\u00b5s"))
        assertEquals(Duration.ZERO, GoDuration.parse("0"))
        assertEquals(millis(500), GoDuration.parse(".5s"))
        assertNull(GoDuration.parse("5"))
        assertNull(GoDuration.parse("1 s"))
        assertNull(GoDuration.parse("3d"))
        assertNull(GoDuration.parse("9999999999h"))
    }

    @Test
    fun toStringIsReadable() {
        val s = parse("Retry-After", "1", "x-ratelimit-remaining-requests", "0").toString()
        assertTrue(s.contains("source=retry-after|openai"), s)
    }
}

class FuzzTest {
    @Test
    fun randomValuesNeverThrow() {
        val rnd = java.util.Random(94)
        val names = listOf(
            "retry-after", "retry-after-ms", "ratelimit", "ratelimit-policy", "ratelimit-limit",
            "ratelimit-remaining", "ratelimit-reset", "x-ratelimit-limit", "x-ratelimit-reset",
            "x-ratelimit-reset-after", "x-ratelimit-remaining-tokens", "x-ratelimit-reset-requests",
            "anthropic-ratelimit-tokens-reset", "x-ratelimit-used",
            "x-ratelimit-requests-reset", "x-ratelimit-endpoint-requests-remaining", "x-ratelimit-endpoint-name",
            "x-rate-limit", "x-rate-limit-reset", "x-rate-limit-interval", "x-app-limit-24hour-limit",
            "x-hubspot-ratelimit-max", "x-hubspot-ratelimit-interval-milliseconds", "x-hubspot-ratelimit-daily",
            "x-shopify-shop-api-call-limit", "zendesk-ratelimit-tickets-index", "ratelimit-observed",
            "ratelimit-name", "ratelimit-resettime", "x-ratelimit-bucket", "x-ratelimit-scope", "x-ratelimit-global",
        )
        val alphabet = "0123456789.;=,\"-:*?aqwrtcAZ ()\\/eEsmhnu\u00b5\t"
        repeat(20_000) {
            val h = (0..rnd.nextInt(4)).map {
                val len = rnd.nextInt(40)
                names[rnd.nextInt(names.size)] to String(CharArray(len) { alphabet[rnd.nextInt(alphabet.length)] })
            }
            val info = RateLimitInfo.parseLines(h, NOW)
            info.waitFor()
            info.waitForRetry()
        }
        for (v in listOf("9".repeat(5000), "1" + "0".repeat(400) + "h", "\"a\";a=999999999999999", "\"a\";w=9223372036")) {
            for (n in names) RateLimitInfo.parseLines(listOf(n to v), NOW).waitForRetry()
        }
    }
}

class HttpDateTest {
    @Test
    fun rfc850TwoDigitYear() {
        fun at(iso: String) = Instant.parse(iso)
        val now = at("2026-12-22T02:15:00Z")
        val cases = listOf(
            "Tuesday, 22-Dec-26 02:16:00 GMT" to at("2026-12-22T02:16:00Z"),
            "Sunday, 06-Nov-94 08:49:37 GMT" to at("1994-11-06T08:49:37Z"),
            "Friday, 01-Jan-27 00:00:00 GMT" to at("2027-01-01T00:00:00Z"),
            "Monday, 01-Jan-70 00:00:00 GMT" to at("2070-01-01T00:00:00Z"), // the old 1969 pivot said 1970
            "Tuesday, 22-Dec-76 02:15:00 GMT" to at("2076-12-22T02:15:00Z"), // exactly 50 years ahead
            "Tuesday, 22-Dec-76 02:15:01 GMT" to at("1976-12-22T02:15:01Z"), // one second past that
            "Saturday, 01-Jan-77 00:00:00 GMT" to at("1977-01-01T00:00:00Z"),
            "Monday, 29-Feb-00 00:00:00 GMT" to at("2000-02-29T00:00:00Z"),
            "Monday, 30-Feb-00 00:00:00 GMT" to null,
        )
        for ((input, want) in cases) {
            assertEquals(want, HttpDate.parse(input, now), input)
        }
        // Across a century: in 2099, "01" is 2101 and "50" is 2050.
        val late = at("2099-06-01T00:00:00Z")
        assertEquals(at("2101-01-01T00:00:00Z"), HttpDate.parse("Saturday, 01-Jan-01 00:00:00 GMT", late))
        assertEquals(at("2050-01-01T00:00:00Z"), HttpDate.parse("Saturday, 01-Jan-50 00:00:00 GMT", late))
        // In 2099, "48" is 2148: 2048 is more than 50 years back.
        assertEquals(at("2148-02-29T00:00:00Z"), HttpDate.parse("Saturday, 29-Feb-48 00:00:00 GMT", late))
        // The other two forms keep their four-digit year whatever now is.
        assertEquals(at("1994-11-06T08:49:37Z"), HttpDate.parse("Sun, 06 Nov 1994 08:49:37 GMT", late))
        assertEquals(at("1994-11-06T08:49:37Z"), HttpDate.parse("Sun Nov  6 08:49:37 1994", late))
    }

    @Test
    fun rfc850AroundLeapDayAndExtremeNow() {
        val leap = Instant.parse("2028-02-29T12:00:00Z")
        assertNull(HttpDate.parse("Tuesday, 29-Feb-78 12:00:00 GMT", leap)) // 2078 has no 29 Feb
        assertEquals(Instant.parse("2078-02-28T12:00:00Z"), HttpDate.parse("Monday, 28-Feb-78 12:00:00 GMT", leap))
        // Out-of-range now values skip the date instead of throwing.
        for (now in listOf(Instant.MAX, Instant.MIN)) {
            assertNull(HttpDate.parse("Sunday, 06-Nov-94 08:49:37 GMT", now))
            RateLimitInfo.parseLines(listOf("Retry-After" to "Sunday, 06-Nov-94 08:49:37 GMT"), now)
        }
    }

    @Test
    fun resetHeaderRfc850UsesNow() {
        val now = Instant.parse("2026-12-22T02:15:00Z")
        assertEquals(Instant.parse("2070-01-01T00:00:00Z"), parseReset("Wednesday, 01-Jan-70 00:00:00 GMT", now))
    }

    @Test
    fun runsOnRequestedJdk() {
        // Guards the JDK 11 CI job: a typo in -PtestJdk would otherwise run on 17 and pass.
        val want = System.getProperty("ratehdr.testJdk") ?: return
        assertEquals(want.toInt(), Runtime.version().feature())
    }

    @Test
    fun retryAfterRfc850UsesNow() {
        val now = Instant.parse("2026-12-22T02:15:00Z")
        val info = RateLimitInfo.parseLines(listOf("Retry-After" to "Tuesday, 22-Dec-26 02:15:30 GMT"), now)
        assertEquals(Duration.ofSeconds(30), info.retryAfter)
    }
}
