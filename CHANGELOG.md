# Changelog

## Unreleased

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
