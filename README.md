# ratehdr-kotlin

[![CI](https://github.com/happyx94/ratehdr-kotlin/actions/workflows/ci.yml/badge.svg)](https://github.com/happyx94/ratehdr-kotlin/actions/workflows/ci.yml)

Parse rate limit headers (Retry-After, IETF RateLimit, OpenAI, Anthropic, GitHub, GitLab, X, Linear,
HubSpot, Shopify, Discord, Reddit, Zendesk, Mapbox) on the JVM, and retry 429s politely with OkHttp.

Every API spells its limits differently: OpenAI sends `6m0s`, Anthropic sends an RFC 3339 time,
GitHub sends Unix seconds, OpenRouter sends Unix milliseconds, Cloudflare sends an IETF structured
field. `ratehdr-core` reads all of them into one shape and has no dependencies besides the Kotlin standard library. `ratehdr-okhttp`
adds an interceptor that waits the right amount of time on 429 and 503.

Kotlin port of [ratehdr](https://github.com/happyx94/ratehdr) (Go) and
[ratehdr](https://www.npmjs.com/package/ratehdr) (npm), with the same parsing rules and test cases.

```kotlin
dependencies {
    implementation("io.github.happyx94:ratehdr-okhttp:0.1.0") // or ratehdr-core alone
}
```

Java 11 or later. Works from Java too.

## Parse

```kotlin
val info = response.rateLimitInfo() // OkHttp
// or RateLimitInfo.parse(httpResponse.headers().map()) for java.net.http
// or RateLimitInfo.parseLines(listOf("retry-after" to "5"))

for (l in info.limits) {
    println("${l.scheme.label} ${l.name}: ${l.remaining} of ${l.max} left, resets ${l.reset}")
}
val tokensLeft = info.find(Kind.TOKENS)?.remaining
if (tokensLeft != null && tokensLeft < 1000) {
    // slow down before the server makes you
}
info.waitFor()?.let { println("safe to retry in $it") }
```

`Limit` has `name`, `kind` (`requests`, `tokens`, `input_tokens`, `output_tokens`,
`concurrent_requests`, or the raw unit), `max`, `remaining`, `used`, `reset` (an `Instant`) and
`window`. Numbers the server did not send are null. `info.global` and `info.scope` carry Discord's
`X-RateLimit-Global` and `X-RateLimit-Scope`.

`waitFor()` uses `Retry-After` when present, otherwise the latest reset among limits with nothing
remaining. It returns null when the headers do not say, so you can fall back to your own backoff.
`waitForRetry()` is for a response that was already a 429 or 503: if `waitFor()` has no answer it
uses the earliest future reset of any limit, since OpenAI often rejects without showing an empty
bucket.

## Retry with OkHttp

```kotlin
val client = OkHttpClient.Builder()
    .addInterceptor(
        RateLimitRetryInterceptor.Builder()
            .maxRetries(3)                    // default 2; 0 disables
            .maxWait(Duration.ofSeconds(30))  // longer server waits are returned to you, not slept
            .onWait { req, resp, retry, wait -> log.info("${req.url.host} ${resp.code}: retry $retry in $wait") }
            .build(),
    )
    .build()
```

- Add it with `addInterceptor`, not `addNetworkInterceptor`.
- Retries 429 and 503 by default. Use `retryOn` to change that (for example GitHub's 403 with
  `x-ratelimit-remaining: 0`).
- Waits what the headers say (`waitForRetry()`), plus up to 10% jitter (at most 1s). If
  `Retry-After` or an empty bucket asks for more than `maxWait`, the response is returned. A wait
  guessed from the earliest reset is capped at `maxWait` instead.
- With no usable header, or a wait of zero, it backs off exponentially from 500ms, capped at 30s and
  at `maxWait`, with jitter.
- Retries any request whose body can be sent again, POST included: no body, or a body that is not
  one-shot or duplex. If a duplicate POST would be a problem, send an idempotency key, narrow
  `retryOn`, or set `maxRetries(0)`.
- Waits block the calling thread and count against OkHttp's call timeout. A wait that would run
  past the call timeout is not started and the response is returned. `call.cancel()` ends a
  pending wait with an `IOException`.
- Network errors are passed through untouched.

## Supported headers

| Scheme | Headers | Reset format | Docs |
| --- | --- | --- | --- |
| `RETRY_AFTER` | `Retry-After`, `retry-after-ms` | seconds, HTTP-date, ms | [RFC 9110](https://www.rfc-editor.org/rfc/rfc9110#section-10.2.3), [Azure OpenAI](https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/quota) |
| `IETF` | `RateLimit`, `RateLimit-Policy` | seconds | [draft 12](https://www.ietf.org/archive/id/draft-ietf-httpapi-ratelimit-headers-12.html), [Cloudflare](https://developers.cloudflare.com/fundamentals/api/reference/limits/) |
| `IETF_LEGACY` | `RateLimit-Limit`, `-Remaining`, `-Reset`, plus GitLab's `-Name`, `-Observed`, `-ResetTime` | seconds, Unix s (GitLab) | [draft 06](https://datatracker.ietf.org/doc/html/draft-ietf-httpapi-ratelimit-headers-06), [GitLab](https://docs.gitlab.com/administration/settings/user_and_ip_rate_limits/) |
| `OPENAI` | `x-ratelimit-{limit,remaining,reset}-{name}` | `1s`, `6m0s`, `20ms`, or seconds | [OpenAI](https://developers.openai.com/api/docs/guides/rate-limits), [Azure OpenAI](https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/quota), [Groq](https://console.groq.com/docs/rate-limits), [Mistral](https://docs.mistral.ai/resources/known-limitations) |
| `ANTHROPIC` | `anthropic-ratelimit-{name}-{limit,remaining,reset}`, `anthropic-priority-*`, `anthropic-fast-*` | RFC 3339 | [Anthropic](https://platform.claude.com/docs/en/api/rate-limits) |
| `X_RATELIMIT` | `x-ratelimit-{limit,remaining,used,reset,resource}`, plus Discord's `-reset-after` and `-bucket` (and `-global` and `-scope` on a 429, read into `global` and `scope`) | Unix s or ms, seconds (`-reset-after`) | [GitHub](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api), [OpenRouter](https://openrouter.ai/docs/api-reference/limits), [Discord](https://docs.discord.com/developers/topics/rate-limits), [Reddit](https://support.reddithelp.com/hc/en-us/articles/16160319875092-Reddit-Data-API-Wiki) |
| `X_RATELIMIT_NAMED` | `x-ratelimit-{name}-{limit,remaining,reset}`, plus Linear's `X-RateLimit-Endpoint-Name` | Unix ms (Linear), or by size | [Linear](https://linear.app/developers/rate-limiting#query--and-mutation--specific-request-limits) |
| `X_RATELIMIT_DASHED` | `x-rate-limit-{limit,remaining,reset}`, `x-app-limit-24hour-*`, `x-user-limit-24hour-*`, plus Mapbox's `-interval` and Zendesk's bare `x-rate-limit` | Unix s | [X](https://docs.x.com/x-api/fundamentals/rate-limits), [Mapbox](https://docs.mapbox.com/api/), [Zendesk](https://developer.zendesk.com/documentation/api-basics/best-practices/best-practices-for-avoiding-rate-limiting) |
| `HUBSPOT` | `X-HubSpot-RateLimit-{Max,Remaining,Interval-Milliseconds}`, `-Daily`, `-Daily-Remaining` | none | [HubSpot](https://developers.hubspot.com/docs/developer-tooling/platform/usage-guidelines) |
| `SHOPIFY` | `X-Shopify-Shop-Api-Call-Limit` (`32/40`) | none | [Shopify](https://shopify.dev/docs/api/admin-rest/usage/rate-limits) |
| `ZENDESK` | `Zendesk-RateLimit-{endpoint}` (`total=100; remaining=99; resets=41`) | seconds | [Zendesk](https://developer.zendesk.com/api-reference/ticketing/tickets/tickets/) |

`info.source` is a set, since one response often carries several schemes (`Retry-After` plus
`x-ratelimit-*`).

### Notes

- **Reset values without a unit.** A bare number is read by size: 1e12 and up is Unix milliseconds,
  1e9 and up is Unix seconds, anything smaller is seconds from now. Values above 1e14 (Unix ms for
  the year 5138) are dropped, since they are likely microseconds or nanoseconds. Duration strings,
  RFC 3339 and HTTP-dates are accepted in any reset header.
- **Two-digit years.** The old RFC 850 date form (`Sunday, 06-Nov-94 08:49:37 GMT`) reads its year
  the way RFC 9110 asks: the nearest matching year no more than 50 years after `now`.
- **Huge waits.** A `Retry-After` larger than about 292 years is clamped there, so the interceptor
  returns the response instead of retrying.
- **IETF draft versions.** Draft 12 renamed the `RateLimit` parameters `r`/`t` to `a`/`w`. Both are
  read, because Cloudflare still sends `r`/`t`. Per the draft, a field that is not a valid
  structured field is ignored as a whole. For draft 06, `RateLimit-Limit` supplies the window when
  it includes one. Otherwise a positive integer `w` from the matching quota in an integer
  `RateLimit-Policy` list is used. For example, a limit of `1000` with policy
  `100;w=60, 1000;w=3600` has a one-hour window. Matching quotas that disagree leave it null.
- **Anthropic** rounds token `remaining` to the nearest thousand, so 0 does not always mean empty.
  The undocumented `anthropic-ratelimit-unified-*` headers are skipped.
- **Linear** sends `requests` and `complexity` buckets. When an endpoint has its own request limit,
  `X-RateLimit-Endpoint-Name` supplies its `name` (for example `issueCreate`). If the header is
  missing, invalid or the name of another bucket, the name stays `endpoint-requests`. Valid names
  are 1 to 64 ASCII letters, digits, underscores, hyphens or dots. `X-Complexity` is ignored. Other
  APIs that put the bucket name first are read the same way.
- **X** names the per-endpoint window (15 minutes on most endpoints) `default` and the posting caps
  `app-24hour` and `user-24hour`. When the daily user cap is spent, `waitFor()` returns the time
  until it resets, which can be hours; the interceptor hands that response back instead of sleeping
  past `maxWait`.
- **HubSpot** sends no reset time. The rolling window is `interval` (its `window` comes from
  `-Interval-Milliseconds`) and the daily cap is `daily`, which resets at midnight in the account's
  time zone. On a 429 without `Retry-After` the interceptor falls back to backoff. The deprecated
  `-Secondly` pair is skipped.
- **GitLab** sends the draft 06 trio with a Unix-seconds reset, plus `RateLimit-Name` (the limit's
  `name`, such as `throttle_authenticated_api`) and `RateLimit-Observed` (`used`). It rounds
  `RateLimit-Limit` to a per-minute figure but counts `Remaining` against the real limit, so with a
  one-hour window the headers can say 120 max and 7150 remaining. When `Observed` is sent and
  something remains, `max` is `remaining + used` instead. When `Remaining` is 0 the real limit can't
  be recovered, so `max` stays the per-minute figure.
- **Shopify** REST reports a leaky bucket as `used/size`. `used` and `max` come from it and
  `remaining` is the difference. There is no reset time.
- **Discord** names each limit by `X-RateLimit-Bucket`. The bucket leaves out the channel, guild or
  webhook id, so key a queue on the bucket plus that id. `X-RateLimit-Reset-After` wins over the
  absolute reset. On a 429 Discord also sends `X-RateLimit-Scope` (`user`, `global` or `shared`),
  which fills `scope`, and on a global one `X-RateLimit-Global: true`. Either sets `global`: pause
  every queue, not just this route's.
- **Reddit** sends `X-Ratelimit-Used` and `-Remaining` but no limit, so `max` is their sum. The same
  happens whenever `x-ratelimit-limit` is missing or unreadable and both others are present.
- **Zendesk** sends the account limit twice: the `RateLimit-*` trio (`IETF_LEGACY`) and
  `X-Rate-Limit` with `-Remaining` (`X_RATELIMIT_DASHED`, `max` from the bare header when
  `X-Rate-Limit-Limit` is absent). Some endpoints also send `Zendesk-RateLimit-{endpoint}`, which
  becomes a `ZENDESK` limit named after the endpoint.
- **Mapbox** sends `X-Rate-Limit-Interval`, which becomes `window`, and no remaining count.
- **Clock skew.** Absolute resets (Anthropic, GitHub, GitLab, OpenRouter, Linear, X, Mapbox) are
  compared with your clock.
- **Repeated headers.** The first non-empty value of an unstructured header wins and every
  `RateLimit` line is read. Some proxies join repeated lines with `", "`, so `Retry-After: 5` sent
  twice arrives as `5, 5`. Those values are split back at the commas (HTTP-dates stay whole) and the
  first non-empty piece is used. `RateLimit`, `RateLimit-Policy` and `RateLimit-Limit` are lists and
  are read whole.
- Header names are matched case-insensitively.

## Java

```java
RateLimitInfo info = RateLimitInfo.parse(httpResponse.headers().map());
Duration wait = info.waitFor(); // null if the headers don't say
RateLimitInfo fromOkHttp = OkHttpRateLimits.rateLimitInfo(okResponse);
```

## License

Apache 2.0. Copyright 2026 Lu Labs (happyx94).
