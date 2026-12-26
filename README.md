# ratehdr-kotlin

[![CI](https://github.com/happyx94/ratehdr-kotlin/actions/workflows/ci.yml/badge.svg)](https://github.com/happyx94/ratehdr-kotlin/actions/workflows/ci.yml)

Parse rate limit headers (Retry-After, IETF RateLimit, OpenAI, Anthropic, GitHub) on the JVM, and
retry 429s politely with OkHttp.

Every API spells its limits differently: OpenAI sends `6m0s`, Anthropic sends an RFC 3339 time,
GitHub sends Unix seconds, OpenRouter sends Unix milliseconds, Cloudflare sends an IETF structured
field. `ratehdr-core` reads all of them into one shape and has no dependencies besides the Kotlin standard library. `ratehdr-okhttp`
adds an interceptor that waits the right amount of time on 429 and 503.

Kotlin port of [ratehdr](https://github.com/happyx94/ratehdr) (Go) and
[ratehdr](https://www.npmjs.com/package/ratehdr) (npm), with the same parsing rules and test cases. One difference: two-digit years in RFC 850
dates follow RFC 9110 here (nearest year no more than 50 years ahead) instead of the fixed 1969
pivot the Go and npm versions use.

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
`window`. Numbers the server did not send are null.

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
| `IETF_LEGACY` | `RateLimit-Limit`, `-Remaining`, `-Reset` | seconds | [draft 06](https://datatracker.ietf.org/doc/html/draft-ietf-httpapi-ratelimit-headers-06) |
| `OPENAI` | `x-ratelimit-{limit,remaining,reset}-{name}` | `1s`, `6m0s`, `20ms`, or seconds | [OpenAI](https://developers.openai.com/api/docs/guides/rate-limits), [Azure OpenAI](https://learn.microsoft.com/en-us/azure/ai-foundry/openai/how-to/quota), [Groq](https://console.groq.com/docs/rate-limits), [Mistral](https://docs.mistral.ai/resources/known-limitations) |
| `ANTHROPIC` | `anthropic-ratelimit-{name}-{limit,remaining,reset}`, `anthropic-priority-*`, `anthropic-fast-*` | RFC 3339 | [Anthropic](https://platform.claude.com/docs/en/api/rate-limits) |
| `X_RATELIMIT` | `x-ratelimit-{limit,remaining,used,reset,resource}` | Unix s or ms | [GitHub](https://docs.github.com/en/rest/using-the-rest-api/rate-limits-for-the-rest-api), [OpenRouter](https://openrouter.ai/docs/api-reference/limits) |

`info.source` is a set, since one response often carries several schemes (`Retry-After` plus
`x-ratelimit-*`).

### Notes

- **Reset values without a unit.** A bare number is read by size: 1e12 and up is Unix milliseconds,
  1e9 and up is Unix seconds, anything smaller is seconds from now. Values above 1e14 (Unix ms for
  the year 5138) are dropped, since they are likely microseconds or nanoseconds. Duration strings,
  RFC 3339 and HTTP-dates are accepted in any reset header.
- **Huge waits.** A `Retry-After` larger than about 292 years is clamped there, so the interceptor
  returns the response instead of retrying.
- **IETF draft versions.** Draft 12 renamed the `RateLimit` parameters `r`/`t` to `a`/`w`. Both are
  read, because Cloudflare still sends `r`/`t`. Per the draft, a field that is not a valid
  structured field is ignored as a whole.
- **Anthropic** rounds token `remaining` to the nearest thousand, so 0 does not always mean empty.
  The undocumented `anthropic-ratelimit-unified-*` headers are skipped.
- **Clock skew.** Absolute resets (Anthropic, GitHub, OpenRouter) are compared with your clock.
- Header names are matched case-insensitively.

## Java

```java
RateLimitInfo info = RateLimitInfo.parse(httpResponse.headers().map());
Duration wait = info.waitFor(); // null if the headers don't say
RateLimitInfo fromOkHttp = OkHttpRateLimits.rateLimitInfo(okResponse);
```

## License

Apache 2.0. Copyright 2026 Lu Labs (happyx94).
