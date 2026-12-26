# Changelog

## 0.1.0

First release. Port of the Go package github.com/happyx94/ratehdr and the npm package ratehdr 0.1.2.

- `ratehdr-core`: `RateLimitInfo.parse` / `parseLines`, no dependencies besides the Kotlin standard library.
- `ratehdr-okhttp`: `RateLimitRetryInterceptor` and `Response.rateLimitInfo()`.
