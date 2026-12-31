# Changelog

## Unreleased

Header parsing matches Go ratehdr v0.6.0.

- New header families, each with its own `Scheme`:
  - `X_RATELIMIT_NAMED`: `x-ratelimit-{name}-{limit,remaining,reset}` (Linear). An endpoint limit
    takes its name from `X-RateLimit-Endpoint-Name` when that is a valid name and not another
    bucket's (Go change by @SuNeK9 in happyx94/ratehdr#5).
  - `X_RATELIMIT_DASHED`: X's `x-rate-limit-*`, `x-app-limit-24hour-*` and `x-user-limit-24hour-*`,
    Mapbox's `x-rate-limit-interval` and Zendesk's bare `x-rate-limit`.
  - `HUBSPOT`: the `interval` and `daily` limits.
  - `SHOPIFY`: `x-shopify-shop-api-call-limit` (`32/40`).
  - `ZENDESK`: `zendesk-ratelimit-{endpoint}`.
- GitLab: `RateLimit-Name` names the legacy limit, `RateLimit-Observed` fills `used`, and
  `RateLimit-ResetTime` is a fallback reset. When Observed is sent and something remains, `max` is
  `remaining + used`, since GitLab rounds `RateLimit-Limit` to a per-minute figure.
- Draft 06: when `RateLimit-Limit` has no window, a matching integer quota in `RateLimit-Policy`
  supplies it (Go change by @Phoenix0531-sudo in happyx94/ratehdr#4).
- Discord: `x-ratelimit-bucket` names the limit when `x-ratelimit-resource` is absent, and the new
  `RateLimitInfo.global` and `scope` carry `X-RateLimit-Global` and `X-RateLimit-Scope`.
- Reddit: with no `x-ratelimit-limit`, `max` is `used + remaining`.
- Values joined by a proxy with `", "` (`Retry-After: 5, 5`) are split back and the first non-empty
  piece is used. HTTP-dates stay whole. Before, such values did not parse.
- HTTP-dates now match day and month names in any case (`tue, 22 dec 2026 ...`), like the Go
  package.
- Behaviour changes to check: some limits get new names (a Discord bucket, a GitLab throttle), a
  bare `X-Rate-Limit` now yields a limit, `max` can now be filled from `used + remaining`, and an
  exhaustive `when` over `Scheme` needs the five new values.
- RFC 850 dates (`Sunday, 06-Nov-94 08:49:37 GMT`) now read the two-digit year the way RFC 9110
  asks: the nearest matching year no more than 50 years ahead of the parse time. Before, a fixed
  1969 pivot was used, so in 2026 a year like `70` was read as 1970 instead of 2070. Only this rare
  date form changes. The Go (v0.1.1) and npm (0.1.3) versions got the same fix.
- Internal: the interceptor's test sleep hook moved to the builder.
- CI now also runs the tests on JDK 11.

## 0.1.0

First release. Port of the Go package github.com/happyx94/ratehdr and the npm package ratehdr 0.1.2.

- `ratehdr-core`: `RateLimitInfo.parse` / `parseLines`, no dependencies besides the Kotlin standard library.
- `ratehdr-okhttp`: `RateLimitRetryInterceptor` and `Response.rateLimitInfo()`.
