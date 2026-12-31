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
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

// Test vectors ported from the Go package (vendors_test.go and parse_test.go, v0.6.0).

private val T0: Instant = Instant.parse("2026-12-22T02:15:00Z")

private fun h(vararg kv: String): List<Pair<String, String>> = kv.toList().chunked(2).map { it[0] to it[1] }

private fun p(vararg kv: String) = RateLimitInfo.parseLines(h(*kv), T0)

private fun at(d: Duration): Instant = T0.plus(d)

private fun s(n: Long) = Duration.ofSeconds(n)

private fun unixS(d: Duration) = at(d).epochSecond.toString()

private fun unixMs(d: Duration) = at(d).toEpochMilli().toString()

private fun httpDate(t: Instant): String =
    DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC).format(t)

private fun l(
    name: String,
    kind: Kind,
    scheme: Scheme,
    max: Long?,
    remaining: Long?,
    reset: Instant? = null,
    window: Duration? = null,
    used: Long? = null,
) = Limit(name, kind, scheme, max, remaining, used, reset, window)

private val R = Kind.REQUESTS

private fun check(headers: List<Pair<String, String>>, source: Set<Scheme>, want: List<Limit>): RateLimitInfo {
    val got = RateLimitInfo.parseLines(headers, T0)
    assertEquals(source, got.source, "source for $headers")
    assertEquals(want, got.limits, "limits for $headers")
    return got
}

class VendorsTest {
    @Test
    fun linear() {
        // Header names from https://linear.app/developers/rate-limiting; resets are Unix milliseconds.
        check(
            h(
                "X-RateLimit-Requests-Limit", "2500",
                "X-RateLimit-Requests-Remaining", "2499",
                "X-RateLimit-Requests-Reset", unixMs(Duration.ofHours(1)),
                "X-Complexity", "66",
                "X-RateLimit-Complexity-Limit", "3000000",
                "X-RateLimit-Complexity-Remaining", "2999934",
                "X-RateLimit-Complexity-Reset", unixMs(Duration.ofHours(1)),
            ),
            setOf(Scheme.X_RATELIMIT_NAMED),
            listOf(
                l("complexity", Kind("complexity"), Scheme.X_RATELIMIT_NAMED, 3000000, 2999934, at(Duration.ofHours(1))),
                l("requests", R, Scheme.X_RATELIMIT_NAMED, 2500, 2499, at(Duration.ofHours(1))),
            ),
        )
    }

    @Test
    fun linearEndpointLimit() {
        val info = check(
            h(
                "Retry-After", "30",
                "X-RateLimit-Requests-Limit", "2500",
                "X-RateLimit-Requests-Remaining", "2400",
                "X-RateLimit-Requests-Reset", unixMs(Duration.ofHours(1)),
                "X-RateLimit-Complexity-Remaining", "2999934",
                "X-RateLimit-Endpoint-Requests-Limit", "10",
                "X-RateLimit-Endpoint-Requests-Remaining", "0",
                "X-RateLimit-Endpoint-Requests-Reset", unixMs(s(30)),
                "X-RateLimit-Endpoint-Name", "issueCreate",
            ),
            setOf(Scheme.RETRY_AFTER, Scheme.X_RATELIMIT_NAMED),
            listOf(
                l("complexity", Kind("complexity"), Scheme.X_RATELIMIT_NAMED, null, 2999934),
                l("issueCreate", R, Scheme.X_RATELIMIT_NAMED, 10, 0, at(s(30))),
                l("requests", R, Scheme.X_RATELIMIT_NAMED, 2500, 2400, at(Duration.ofHours(1))),
            ),
        )
        assertEquals(s(30), info.waitFor())
    }

    @Test
    fun linearEndpointNameFallback() {
        val base = arrayOf("X-RateLimit-Endpoint-Requests-Remaining", "3")
        val want = listOf(l("endpoint-requests", R, Scheme.X_RATELIMIT_NAMED, null, 3))
        check(h(*base), setOf(Scheme.X_RATELIMIT_NAMED), want)
        for (name in listOf("", "has space", "issue/create", "a".repeat(65))) {
            check(h(*base, "X-RateLimit-Endpoint-Name", name), setOf(Scheme.X_RATELIMIT_NAMED), want)
        }
        check(h("X-RateLimit-Endpoint-Name", "issueCreate"), emptySet(), emptyList())
    }

    @Test
    fun linearEndpointNameClash() {
        // A name equal to another bucket keeps the default so the name stays unique.
        for (name in listOf("requests", "Requests")) {
            check(
                h(
                    "X-RateLimit-Requests-Remaining", "5",
                    "X-RateLimit-Endpoint-Requests-Remaining", "3",
                    "X-RateLimit-Endpoint-Name", name,
                ),
                setOf(Scheme.X_RATELIMIT_NAMED),
                listOf(
                    l("endpoint-requests", R, Scheme.X_RATELIMIT_NAMED, null, 3),
                    l("requests", R, Scheme.X_RATELIMIT_NAMED, null, 5),
                ),
            )
        }
    }

    @Test
    fun linearEndpointNameJoined() {
        // The endpoint name must not change the kind or imply a window.
        check(
            h(
                "x-ratelimit-endpoint-name", " , Tokens-minute, issueCreate",
                "X-RATELIMIT-ENDPOINT-REQUESTS-REMAINING", "3, 2",
            ),
            setOf(Scheme.X_RATELIMIT_NAMED),
            listOf(l("Tokens-minute", R, Scheme.X_RATELIMIT_NAMED, null, 3)),
        )
    }

    @Test
    fun namedLeavesOtherFormsAlone() {
        // OpenAI, Mistral, Cerebras, GitHub, Discord and Fireworks keys all start with x-ratelimit-
        // and none of them may show up as a name-first bucket.
        val base = arrayOf(
            "x-ratelimit-limit-requests", "60",
            "x-ratelimit-remaining-requests", "59",
            "x-ratelimit-reset-requests", "1s",
            "x-ratelimit-reset-requests-day", "1h",
            "x-ratelimit-limit-ocr-pages-minute", "100",
            "x-ratelimit-remaining-ocr-pages-minute", "90",
            "x-ratelimit-limit", "5000",
            "x-ratelimit-remaining", "4999",
            "x-ratelimit-used", "1",
            "x-ratelimit-reset-after", "12",
            "x-ratelimit-resource", "core",
        )
        val extra = arrayOf(
            "x-ratelimit-bucket", "abc",
            "x-ratelimit-global", "true",
            "x-ratelimit-scope", "user",
            "x-ratelimit-over-limit", "1",
            "x-ratelimit-", "1",
            "x-ratelimit--limit", "1",
        )
        val want = p(*base)
        val got = p(*base, *extra)
        assertEquals(setOf(Scheme.OPENAI, Scheme.X_RATELIMIT), got.source)
        assertEquals(want.limits, got.limits)
        assertEquals(
            listOf("openai:ocr-pages-minute", "openai:requests", "openai:requests-day", "x-ratelimit:core"),
            got.limits.map { "${it.scheme.label}:${it.name}" },
        )
        for (v in listOf("yes", "1")) assertTrue(p("X-Ratelimit-Over-Limit", v).limits.isEmpty(), v)
    }

    @Test
    fun x() {
        // X API: per-endpoint window plus the 24-hour app and user limits on posting endpoints.
        // Resets are Unix seconds.
        val info = check(
            h(
                "x-rate-limit-limit", "100",
                "x-rate-limit-remaining", "99",
                "x-rate-limit-reset", unixS(Duration.ofMinutes(15)),
                "x-app-limit-24hour-limit", "10000",
                "x-app-limit-24hour-remaining", "9998",
                "x-app-limit-24hour-reset", unixS(Duration.ofHours(20)),
                "x-user-limit-24hour-limit", "100",
                "x-user-limit-24hour-remaining", "0",
                "x-user-limit-24hour-reset", unixS(Duration.ofHours(5)),
            ),
            setOf(Scheme.X_RATELIMIT_DASHED),
            listOf(
                l("app-24hour", R, Scheme.X_RATELIMIT_DASHED, 10000, 9998, at(Duration.ofHours(20)), Duration.ofHours(24)),
                l("default", R, Scheme.X_RATELIMIT_DASHED, 100, 99, at(Duration.ofMinutes(15))),
                l("user-24hour", R, Scheme.X_RATELIMIT_DASHED, 100, 0, at(Duration.ofHours(5)), Duration.ofHours(24)),
            ),
        )
        // The endpoint window has room, but the daily user cap is spent.
        assertEquals(Duration.ofHours(5), info.waitFor())
    }

    @Test
    fun xOnlyResetOrGarbage() {
        check(
            h("X-Rate-Limit-Reset", unixS(Duration.ofMinutes(1))),
            setOf(Scheme.X_RATELIMIT_DASHED),
            listOf(l("default", R, Scheme.X_RATELIMIT_DASHED, null, null, at(Duration.ofMinutes(1)))),
        )
        check(h("X-Rate-Limit-Limit", "lots", "x-app-limit-24hour-reset", "soon"), emptySet(), emptyList())
    }

    @Test
    fun hubSpot() {
        // Header names from https://developers.hubspot.com/docs/developer-tooling/platform/usage-guidelines
        // The -Secondly pair is deprecated and skipped.
        val info = check(
            h(
                "X-HubSpot-RateLimit-Daily", "1000000",
                "X-HubSpot-RateLimit-Daily-Remaining", "999999",
                "X-HubSpot-RateLimit-Interval-Milliseconds", "10000",
                "X-HubSpot-RateLimit-Max", "190",
                "X-HubSpot-RateLimit-Remaining", "189",
                "X-HubSpot-RateLimit-Secondly", "19",
                "X-HubSpot-RateLimit-Secondly-Remaining", "18",
            ),
            setOf(Scheme.HUBSPOT),
            listOf(
                l("daily", R, Scheme.HUBSPOT, 1000000, 999999, null, Duration.ofHours(24)),
                l("interval", R, Scheme.HUBSPOT, 190, 189, null, s(10)),
            ),
        )
        assertNull(info.waitFor(), "no reset times, so no wait")
    }

    @Test
    fun hubSpotOAuthAndBadInterval() {
        // OAuth responses carry no daily pair.
        check(
            h(
                "X-HubSpot-RateLimit-Max", "110",
                "X-HubSpot-RateLimit-Remaining", "0",
                "X-HubSpot-RateLimit-Interval-Milliseconds", "-5",
            ),
            setOf(Scheme.HUBSPOT),
            listOf(l("interval", R, Scheme.HUBSPOT, 110, 0)),
        )
        check(h("X-HubSpot-RateLimit-Max", "x", "X-HubSpot-RateLimit-Daily", ""), emptySet(), emptyList())
    }

    @Test
    fun shopify() {
        // https://shopify.dev/docs/api/admin-rest/usage/rate-limits
        check(
            h("X-Shopify-Shop-Api-Call-Limit", "32/40"),
            setOf(Scheme.SHOPIFY),
            listOf(l("default", R, Scheme.SHOPIFY, 40, 8, used = 32)),
        )
        val full = check(
            h("X-Shopify-Shop-Api-Call-Limit", " 40 / 40 ", "Retry-After", "2.0"),
            setOf(Scheme.RETRY_AFTER, Scheme.SHOPIFY),
            listOf(l("default", R, Scheme.SHOPIFY, 40, 0, used = 40)),
        )
        assertEquals(s(2), full.waitFor())
        check(
            h("X-Shopify-Shop-Api-Call-Limit", "41/40"),
            setOf(Scheme.SHOPIFY),
            listOf(l("default", R, Scheme.SHOPIFY, 40, 0, used = 41)),
        )
        for (v in listOf("40", "a/40", "32/", "/40", "-1/40", "32/40/2", "40/0")) {
            assertTrue(p("X-Shopify-Shop-Api-Call-Limit", v).limits.isEmpty(), v)
        }
    }

    @Test
    fun newSchemeLabels() {
        assertEquals(
            "x-ratelimit|x-ratelimit-named|x-rate-limit|hubspot|shopify|zendesk",
            listOf(
                Scheme.X_RATELIMIT, Scheme.X_RATELIMIT_NAMED, Scheme.X_RATELIMIT_DASHED,
                Scheme.HUBSPOT, Scheme.SHOPIFY, Scheme.ZENDESK,
            ).joinToString("|") { it.label },
        )
    }

    @Test
    fun mixedSortOrder() {
        // One response with several families: limits come out by scheme, then name.
        val got = p(
            "X-Shopify-Shop-Api-Call-Limit", "1/40",
            "x-rate-limit-remaining", "5",
            "X-RateLimit-Requests-Remaining", "7",
            "x-ratelimit-remaining", "9",
            "X-HubSpot-RateLimit-Remaining", "3",
        )
        assertEquals(
            listOf(Scheme.X_RATELIMIT, Scheme.X_RATELIMIT_NAMED, Scheme.X_RATELIMIT_DASHED, Scheme.HUBSPOT, Scheme.SHOPIFY),
            got.limits.map { it.scheme },
        )
    }

    private fun gitlab(name: String, max: Long?, remaining: Long?, used: Long?, reset: Instant?) =
        Limit(name, R, Scheme.IETF_LEGACY, max, remaining, used, reset)

    @Test
    fun gitLab() {
        // Header set from https://docs.gitlab.com/administration/settings/user_and_ip_rate_limits/
        // and lib/gitlab/rack_attack/request_throttle_data.rb.
        check(
            h(
                "RateLimit-Name", "throttle_authenticated_api",
                "RateLimit-Limit", "2000",
                "RateLimit-Observed", "67",
                "RateLimit-Remaining", "1933",
                "RateLimit-Reset", unixS(s(30)),
            ),
            setOf(Scheme.IETF_LEGACY),
            listOf(gitlab("throttle_authenticated_api", 2000, 1933, 67, at(s(30)))),
        )
    }

    @Test
    fun gitLabRoundedLimit() {
        // Self-managed defaults: 7200 requests per 3600s. GitLab rounds RateLimit-Limit to a
        // per-minute figure (120) but counts Remaining against the real limit, so Max comes from
        // Remaining + Observed.
        check(
            h(
                "RateLimit-Name", "throttle_authenticated_api",
                "RateLimit-Limit", "120",
                "RateLimit-Observed", "50",
                "RateLimit-Remaining", "7150",
                "RateLimit-Reset", unixS(Duration.ofMinutes(20)),
            ),
            setOf(Scheme.IETF_LEGACY),
            listOf(gitlab("throttle_authenticated_api", 7200, 7150, 50, at(Duration.ofMinutes(20)))),
        )
        // A period shorter than a minute rounds the other way: 10 per 30s is sent as 20.
        check(
            h("RateLimit-Limit", "20", "RateLimit-Observed", "4", "RateLimit-Remaining", "6"),
            setOf(Scheme.IETF_LEGACY),
            listOf(gitlab("default", 10, 6, 4, null)),
        )
    }

    @Test
    fun gitLabThrottled() {
        // Over the limit: Remaining is 0, so the real limit can't be recovered and the sent figure
        // stays.
        val reset = at(s(30))
        val info = check(
            h(
                "Retry-After", "30",
                "RateLimit-Name", "throttle_unauthenticated_api",
                "RateLimit-Limit", "60",
                "RateLimit-Observed", "67",
                "RateLimit-Remaining", "0",
                "RateLimit-Reset", reset.epochSecond.toString(),
                "RateLimit-ResetTime", httpDate(reset),
            ),
            setOf(Scheme.RETRY_AFTER, Scheme.IETF_LEGACY),
            listOf(gitlab("throttle_unauthenticated_api", 60, 0, 67, reset)),
        )
        assertEquals(s(30), info.waitFor())
    }

    @Test
    fun gitLabResetTimeFallback() {
        val reset = at(Duration.ofMinutes(1))
        val date = httpDate(reset)
        check(
            h("RateLimit-Limit", "60", "RateLimit-Remaining", "0", "RateLimit-ResetTime", date),
            setOf(Scheme.IETF_LEGACY),
            listOf(gitlab("default", 60, 0, null, reset)),
        )
        // A joined HTTP-date is split back without cutting the date in half.
        check(
            h("RateLimit-Limit", "60", "RateLimit-Remaining", "0", "RateLimit-ResetTime", "$date, $date"),
            setOf(Scheme.IETF_LEGACY),
            listOf(gitlab("default", 60, 0, null, reset)),
        )
    }

    @Test
    fun joinedValuesInNewFamilies() {
        val info = p(
            "X-Shopify-Shop-Api-Call-Limit", "32/40, 32/40",
            "x-rate-limit-remaining", "5, 5",
            "x-user-limit-24hour-remaining", "0, 0",
            "X-HubSpot-RateLimit-Remaining", "3, 3",
            "X-RateLimit-Requests-Remaining", "7, 7",
            "Zendesk-RateLimit-Tickets-Index", "total=100; remaining=99; resets=10, total=100; remaining=99; resets=10",
        )
        assertEquals(listOf<Long?>(7, 5, 0, 3, 8, 99), info.limits.map { it.remaining })
    }

    @Test
    fun legacyNameValidated() {
        for (n in listOf("has space", "semi;colon", "a".repeat(65), "caf\u00e9")) {
            check(
                h("RateLimit-Name", n, "RateLimit-Limit", "10", "RateLimit-Remaining", "5"),
                setOf(Scheme.IETF_LEGACY),
                listOf(l("default", R, Scheme.IETF_LEGACY, 10, 5)),
            )
        }
        // Name alone, with no limit headers, is not a limit.
        assertTrue(p("RateLimit-Name", "x").limits.isEmpty())
    }

    @Test
    fun legacyWithoutObservedUnchanged() {
        // Servers that don't send RateLimit-Observed parse as before, even when Remaining exceeds
        // Limit.
        check(
            h("RateLimit-Limit", "100, 100;w=60", "RateLimit-Remaining", "150"),
            setOf(Scheme.IETF_LEGACY),
            listOf(l("default", R, Scheme.IETF_LEGACY, 100, 150, null, Duration.ofMinutes(1))),
        )
    }

    @Test
    fun gitLabEdgeCases() {
        val src = setOf(Scheme.IETF_LEGACY)
        // The w parameter described the rounded figure, so it goes when Max changes.
        check(
            h("RateLimit-Limit", "120, 120;w=60", "RateLimit-Observed", "50", "RateLimit-Remaining", "7150"),
            src,
            listOf(gitlab("default", 7200, 7150, 50, null)),
        )
        // When the sum matches the sent limit, the window stays.
        check(
            h("RateLimit-Limit", "100, 100;w=60", "RateLimit-Observed", "40", "RateLimit-Remaining", "60"),
            src,
            listOf(Limit("default", R, Scheme.IETF_LEGACY, 100, 60, 40, null, Duration.ofMinutes(1))),
        )
        // A sum that would overflow keeps the sent limit.
        check(
            h("RateLimit-Limit", "120", "RateLimit-Observed", "1", "RateLimit-Remaining", "9223372036854775807"),
            src,
            listOf(gitlab("default", 120, Long.MAX_VALUE, 1, null)),
        )
        // A bad Observed is ignored.
        check(
            h("RateLimit-Limit", "120", "RateLimit-Observed", "lots", "RateLimit-Remaining", "7150"),
            src,
            listOf(gitlab("default", 120, 7150, null, null)),
        )
        // Observed without Remaining is reported but can't fix Max.
        check(
            h("RateLimit-Limit", "120", "RateLimit-Observed", "50"),
            src,
            listOf(gitlab("default", 120, null, 50, null)),
        )
        // A name joined by a proxy uses the first value.
        check(
            h(
                "RateLimit-Name", "throttle_authenticated_api, throttle_authenticated_api",
                "RateLimit-Limit", "10",
                "RateLimit-Remaining", "5",
            ),
            src,
            listOf(gitlab("throttle_authenticated_api", 10, 5, null, null)),
        )
    }

    @Test
    fun discord() {
        // https://docs.discord.com/developers/topics/rate-limits
        // X-RateLimit-Reset-After wins over the absolute reset, and the bucket id names the limit.
        val info = check(
            h(
                "X-RateLimit-Limit", "5",
                "X-RateLimit-Remaining", "0",
                "X-RateLimit-Reset", unixS(Duration.ofHours(1)), // a skewed clock would show this
                "X-RateLimit-Reset-After", "1.250",
                "X-RateLimit-Bucket", "abcd1234",
            ),
            setOf(Scheme.X_RATELIMIT),
            listOf(l("abcd1234", R, Scheme.X_RATELIMIT, 5, 0, at(Duration.ofMillis(1250)))),
        )
        assertEquals(Duration.ofMillis(1250), info.waitFor())
        assertFalse(info.global)
        assertNull(info.scope)

        // A global 429 carries Retry-After, Global and Scope. They add no limit.
        val g = p("Retry-After", "65", "X-RateLimit-Global", "true", "X-RateLimit-Scope", "global")
        assertEquals(setOf(Scheme.RETRY_AFTER), g.source)
        assertTrue(g.limits.isEmpty())
        assertEquals(s(65), g.retryAfter)
        assertTrue(g.global)
        assertEquals("global", g.scope)

        // Per-route and shared 429s keep the route headers and are not global.
        val u = p(
            "Retry-After", "2", "X-RateLimit-Limit", "10", "X-RateLimit-Remaining", "0",
            "X-RateLimit-Bucket", "abcd", "X-RateLimit-Scope", "User",
        )
        assertFalse(u.global)
        assertEquals("user", u.scope)
        assertEquals(listOf("abcd"), u.limits.map { it.name })
        val shared = p("X-RateLimit-Scope", "shared, shared")
        assertFalse(shared.global)
        assertEquals("shared", shared.scope)
        assertTrue(shared.isEmpty)

        // Global alone, Scope global alone, and values that don't count.
        val cases = listOf(
            h("X-RateLimit-Global", "True") to (true to null),
            h("X-RateLimit-Scope", "global") to (true to "global"),
            h("X-RateLimit-Global", "false", "X-RateLimit-Scope", "user") to (false to "user"),
            h("X-RateLimit-Global", "1") to (false to null),
            h("X-RateLimit-Scope", "a b") to (false to null),
            h("X-RateLimit-Scope", "\u212Aey") to (false to null),
        )
        for ((headers, want) in cases) {
            val got = RateLimitInfo.parseLines(headers, T0)
            assertEquals(want, got.global to got.scope, headers.toString())
        }

        // GitHub's resource still wins, and an odd bucket value is not used.
        check(
            h("X-RateLimit-Remaining", "1", "X-RateLimit-Resource", "core", "X-RateLimit-Bucket", "abcd"),
            setOf(Scheme.X_RATELIMIT),
            listOf(l("core", R, Scheme.X_RATELIMIT, null, 1)),
        )
        check(
            h("X-RateLimit-Remaining", "1", "X-RateLimit-Bucket", "a b"),
            setOf(Scheme.X_RATELIMIT),
            listOf(l("default", R, Scheme.X_RATELIMIT, null, 1)),
        )
    }

    @Test
    fun reddit() {
        // https://support.reddithelp.com/hc/en-us/articles/16160319875092-Reddit-Data-API-Wiki
        // No limit header: Max is used + remaining. Reset is seconds to the end of the period.
        val src = setOf(Scheme.X_RATELIMIT)
        check(
            h("X-Ratelimit-Used", "2", "X-Ratelimit-Remaining", "98.0", "X-Ratelimit-Reset", "388"),
            src,
            listOf(l("default", R, Scheme.X_RATELIMIT, 100, 98, at(s(388)), used = 2)),
        )
        // A sent limit is never replaced.
        check(
            h("X-RateLimit-Limit", "60", "X-RateLimit-Remaining", "10", "X-RateLimit-Used", "49"),
            src,
            listOf(l("default", R, Scheme.X_RATELIMIT, 60, 10, used = 49)),
        )
        // Only one of the two: nothing to add up.
        check(h("X-RateLimit-Used", "3"), src, listOf(l("default", R, Scheme.X_RATELIMIT, null, null, used = 3)))
        // Overflow is left alone.
        check(
            h("X-RateLimit-Used", "1", "X-RateLimit-Remaining", Long.MAX_VALUE.toString()),
            src,
            listOf(l("default", R, Scheme.X_RATELIMIT, null, Long.MAX_VALUE, used = 1)),
        )
    }

    @Test
    fun zendesk() {
        // https://developer.zendesk.com/documentation/api-basics/best-practices/best-practices-for-avoiding-rate-limiting
        check(
            h(
                "X-Rate-Limit", "700",
                "Ratelimit-Limit", "700",
                "X-Rate-Limit-Remaining", "699",
                "Ratelimit-Remaining", "699",
                "Ratelimit-Reset", "41",
                "Zendesk-Ratelimit-Tickets-Index", "total=100; remaining=99; resets=41",
            ),
            setOf(Scheme.IETF_LEGACY, Scheme.X_RATELIMIT_DASHED, Scheme.ZENDESK),
            listOf(
                l("default", R, Scheme.IETF_LEGACY, 700, 699, at(s(41))),
                l("default", R, Scheme.X_RATELIMIT_DASHED, 700, 699),
                l("tickets-index", R, Scheme.ZENDESK, 100, 99, at(s(41))),
            ),
        )
        // Several endpoints, odd spacing and case, a joined value, and a bad one.
        val info = check(
            h(
                "zendesk-ratelimit-tickets-update", " Total = 100 ;REMAINING=0;resets=7 ",
                "zendesk-ratelimit-tickets-index-deep-pagination",
                "total=30; remaining=29; resets=60, total=30; remaining=28; resets=60",
                "zendesk-ratelimit-search-index", "garbage",
                "zendesk-ratelimit-", "total=1",
            ),
            setOf(Scheme.ZENDESK),
            listOf(
                l("tickets-index-deep-pagination", R, Scheme.ZENDESK, 30, 29, at(Duration.ofMinutes(1))),
                l("tickets-update", R, Scheme.ZENDESK, 100, 0, at(s(7))),
            ),
        )
        assertEquals(s(7), info.waitFor())
        // x-rate-limit-limit, when sent, wins over the bare header.
        check(
            h("X-Rate-Limit", "700", "X-Rate-Limit-Limit", "900"),
            setOf(Scheme.X_RATELIMIT_DASHED),
            listOf(l("default", R, Scheme.X_RATELIMIT_DASHED, 900, null)),
        )
    }

    @Test
    fun mapbox() {
        // https://docs.mapbox.com/api/
        check(
            h(
                "X-Rate-Limit-Interval", "60",
                "X-Rate-Limit-Limit", "100000",
                "X-Rate-Limit-Reset", unixS(s(30)),
            ),
            setOf(Scheme.X_RATELIMIT_DASHED),
            listOf(l("default", R, Scheme.X_RATELIMIT_DASHED, 100000, null, at(s(30)), Duration.ofMinutes(1))),
        )
        // The interval alone is not a limit, and a bad one is ignored.
        assertTrue(p("X-Rate-Limit-Interval", "60").limits.isEmpty())
        check(
            h("X-Rate-Limit-Interval", "-5", "X-Rate-Limit-Limit", "10"),
            setOf(Scheme.X_RATELIMIT_DASHED),
            listOf(l("default", R, Scheme.X_RATELIMIT_DASHED, 10, null)),
        )
    }

    @Test
    fun v040Edges() {
        fun name(vararg kv: String) = p(*kv).limits.firstOrNull()?.name ?: ""
        assertEquals("abcd", name("X-RateLimit-Remaining", "1", "X-RateLimit-Bucket", "abcd, abcd"), "joined bucket")
        assertEquals(
            "abcd",
            name("X-RateLimit-Remaining", "1", "X-RateLimit-Bucket", "abcd", "X-RateLimit-Bucket", "abcd"),
            "repeated bucket",
        )
        assertEquals("a".repeat(64), name("X-RateLimit-Remaining", "1", "X-RateLimit-Bucket", "a".repeat(64)))
        assertEquals("default", name("X-RateLimit-Remaining", "1", "X-RateLimit-Bucket", "a".repeat(65)))
        assertEquals(
            listOf<Long?>(10),
            p("X-RateLimit-Limit", "abc", "X-RateLimit-Used", "1", "X-RateLimit-Remaining", "9").limits.map { it.max },
            "unreadable limit",
        )
        assertEquals(
            listOf<Long?>(null),
            p("X-RateLimit-Used", "-1", "X-RateLimit-Remaining", "9").limits.map { it.max },
            "negative used",
        )
        assertEquals(listOf(l("default", R, Scheme.X_RATELIMIT_DASHED, 700, null)), p("X-Rate-Limit", "700").limits)
        assertEquals(
            listOf<Duration?>(null),
            p("X-Rate-Limit-Interval", "9223372037", "X-Rate-Limit-Limit", "10").limits.map { it.window },
            "huge interval",
        )
        val day = p("X-Rate-Limit-Interval", "60", "x-app-limit-24hour-limit", "10").limits
        assertEquals(listOf("app-24hour" to Duration.ofHours(24)), day.map { it.name to it.window }, "interval must not touch 24h family")
        assertEquals(
            listOf(l("tickets-update", R, Scheme.ZENDESK, null, null, at(s(7)))),
            p(
                "zendesk-ratelimit-deleted-tickets-destroy_many", "remaining=-1; resets=soon; total=",
                "zendesk-ratelimit-tickets-update", "resets=7",
                "zendesk-ratelimit-" + "a".repeat(65), "total=1",
            ).limits,
            "zendesk edges",
        )
    }
}

class LegacyPolicyTest {
    private class Case(val name: String, val limit: String, val policy: String, val max: Long, val window: Duration?)

    @TestFactory
    fun windowFromPolicy(): List<DynamicTest> {
        // https://datatracker.ietf.org/doc/html/draft-ietf-httpapi-ratelimit-headers-06
        val policy = "100;w=60, 1000;w=3600"
        return listOf(
            Case("first quota matches", "100", policy, 100, Duration.ofMinutes(1)),
            Case("second quota matches", "1000", policy, 1000, Duration.ofHours(1)),
            Case("no quota matches", "200", policy, 200, null),
            Case("window in limit wins", "100, 100;w=30", policy, 100, s(30)),
            Case("zero window", "100", "100;w=0", 100, null),
            Case("negative window", "100", "100;w=-1", 100, null),
            Case("decimal window", "100", "100;w=60.5", 100, null),
            Case("decimal quota", "100", "100.0;w=60", 100, null),
            Case("malformed policy", "100", "100;w=60, 1000;w=", 100, null),
            Case("mixed policy", "100", "100;w=60, \"daily\";q=1000;w=86400", 100, null),
            Case("string params", "100", "100;w=60;comment=\"fixed window\"", 100, Duration.ofMinutes(1)),
            Case("extra params", "12", "12;w=1;burst=1000;policy=\"leaky bucket\"", 12, s(1)),
            Case("zero quota", "0", "0;w=60", 0, Duration.ofMinutes(1)),
            Case("same quota same window", "100", "100;w=60, 100;w=60", 100, Duration.ofMinutes(1)),
            Case("same quota other window", "100", "100;w=1, 100;w=3600", 100, null),
            Case("huge window", "100", "100;w=999999999999999", 100, null),
            Case("uppercase key", "100", "100;W=60", 100, null),
        ).map { c ->
            DynamicTest.dynamicTest(c.name) {
                check(
                    h("RateLimit-Limit", c.limit, "RateLimit-Remaining", "1", "RateLimit-Reset", "7", "RateLimit-Policy", c.policy),
                    setOf(Scheme.IETF_LEGACY),
                    listOf(l("default", R, Scheme.IETF_LEGACY, c.max, 1, at(s(7)), c.window)),
                )
            }
        }
    }

    @Test
    fun multipleFieldLines() {
        check(
            h("RateLimit-Limit", "1000", "RateLimit-Policy", "100;w=60", "RateLimit-Policy", "1000;w=3600"),
            setOf(Scheme.IETF_LEGACY),
            listOf(l("default", R, Scheme.IETF_LEGACY, 1000, null, null, Duration.ofHours(1))),
        )
    }

    @Test
    fun namedPolicyWithLegacyTrio() {
        check(
            h(
                "RateLimit-Policy", "\"burst\";q=100;w=60",
                "RateLimit-Limit", "100",
                "RateLimit-Remaining", "1",
                "RateLimit-Reset", "7",
            ),
            setOf(Scheme.IETF, Scheme.IETF_LEGACY),
            listOf(
                l("burst", R, Scheme.IETF, 100, null, null, Duration.ofMinutes(1)),
                l("default", R, Scheme.IETF_LEGACY, 100, 1, at(s(7))),
            ),
        )
    }
}

class JoinedValuesTest {
    @Test
    fun retryAfter() {
        // Some clients and proxies join repeated lines with ", ".
        val date = "Tue, 22 Dec 2026 02:15:30 GMT"
        val cases = listOf(
            h("Retry-After", "5, 5") to s(5),
            h("retry-after", " , 7, 9") to s(7),
            h("retry-after-ms", "250, 250") to Duration.ofMillis(250),
            h("Retry-After", date) to s(30),
            h("Retry-After", "$date, $date") to s(30),
            h("Retry-After", "$date, 5") to s(30),
            h("Retry-After", "Tuesday, 22-Dec-26 02:15:40 GMT, Tuesday, 22-Dec-26 02:15:40 GMT") to s(40),
            h("Retry-After", "Tue Dec 22 02:15:50 2026, Tue Dec 22 02:15:50 2026") to s(50),
            h("Retry-After", "tue, 22 dec 2026 02:15:30 GMT") to s(30),
        )
        for ((headers, want) in cases) {
            assertEquals(want, RateLimitInfo.parseLines(headers, T0).retryAfter, headers.toString())
        }
    }

    @Test
    fun limits() {
        check(
            h(
                "X-RateLimit-Limit", "60, 60",
                "X-RateLimit-Remaining", "0, 0",
                "X-RateLimit-Reset", "1797905760, 1797905760",
                "X-RateLimit-Resource", "core, core",
            ),
            setOf(Scheme.X_RATELIMIT),
            listOf(l("core", R, Scheme.X_RATELIMIT, 60, 0, at(Duration.ofMinutes(1)))),
        )
        val date = "Tue, 22 Dec 2026 02:16:00 GMT"
        check(
            h("X-RateLimit-Remaining", "0", "X-RateLimit-Reset", "$date, $date"),
            setOf(Scheme.X_RATELIMIT),
            listOf(l("default", R, Scheme.X_RATELIMIT, null, 0, at(Duration.ofMinutes(1)))),
        )
        check(
            h("x-ratelimit-remaining-tokens", "10, 10", "x-ratelimit-reset-tokens", "6m0s, 6m0s"),
            setOf(Scheme.OPENAI),
            listOf(l("tokens", Kind.TOKENS, Scheme.OPENAI, null, 10, at(Duration.ofMinutes(6)))),
        )
        val an = p(
            "anthropic-ratelimit-requests-remaining", "3, 3",
            "anthropic-ratelimit-requests-reset", "2026-12-22T02:16:00Z, 2026-12-22T02:16:00Z",
        )
        assertEquals(listOf(3L to at(Duration.ofMinutes(1))), an.limits.map { it.remaining to it.reset })

        // Lists are read whole.
        val ietf = p("RateLimit", "\"a\";r=1;t=5, \"b\";r=2", "RateLimit-Policy", "\"a\";q=10, \"b\";q=20")
        assertEquals(listOf("a", "b"), ietf.limits.map { it.name })
        assertEquals(20L, ietf.limits[1].max)
        val legacy = p("RateLimit-Limit", "100, 100;w=60", "RateLimit-Remaining", "40, 40")
        assertEquals(listOf(Duration.ofMinutes(1) to 40L), legacy.limits.map { it.window to it.remaining })
    }

    @Test
    fun split() {
        val cases = listOf(
            Triple("retry-after", "5", listOf("5")),
            Triple("retry-after", "5, 6", listOf("5", " 6")),
            Triple("retry-after", "5, Wed", listOf("5", " Wed")),
            Triple("retry-after", "Wed", listOf("Wed")),
            Triple("retry-after", "Wed,", listOf("Wed,")),
            Triple("ratelimit-limit", "1, 1;w=1", listOf("1, 1;w=1")),
            Triple("ratelimit-policy", "a, b", listOf("a, b")),
            Triple("link", "<a>, <b>", listOf("<a>, <b>")),
        )
        for ((name, value, want) in cases) assertEquals(want, splitJoined(name, value), "$name: $value")
    }

    @Test
    fun extremeNowNeverThrows() {
        val headers = listOf(
            h("RateLimit-Reset", "7"),
            h("X-Rate-Limit-Reset", "30"),
            h("RateLimit", "\"a\";a=0;w=9"),
            h("Zendesk-RateLimit-Tickets-Index", "remaining=0; resets=9"),
            h("Retry-After", "5"),
        )
        for (now in listOf(Instant.MAX, Instant.MIN)) {
            for (hs in headers) RateLimitInfo.parseLines(hs, now).waitForRetry()
        }
    }

    @Test
    fun scopeInToString() {
        val s = p("Retry-After", "1", "X-RateLimit-Scope", "global").toString()
        assertTrue(s.endsWith("global=true, scope=global)"), s)
        assertFalse(p("Retry-After", "1").toString().contains("global"))
    }
}
