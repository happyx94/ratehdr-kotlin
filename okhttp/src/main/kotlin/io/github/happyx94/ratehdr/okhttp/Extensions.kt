@file:JvmName("OkHttpRateLimits")

package io.github.happyx94.ratehdr.okhttp

import io.github.happyx94.ratehdr.RateLimitInfo
import okhttp3.Headers
import okhttp3.Response
import java.time.Instant

/** Parses the rate limit headers in these headers, resolving relative values against [now]. */
@JvmOverloads
public fun Headers.rateLimitInfo(now: Instant = Instant.now()): RateLimitInfo = RateLimitInfo.parseLines(this, now)

/**
 * Parses the rate limit headers of this response. Relative values are resolved against the time
 * OkHttp received the response.
 */
public fun Response.rateLimitInfo(): RateLimitInfo =
    RateLimitInfo.parseLines(headers, Instant.ofEpochMilli(receivedResponseAtMillis))
