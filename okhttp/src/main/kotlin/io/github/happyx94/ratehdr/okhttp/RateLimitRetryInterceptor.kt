package io.github.happyx94.ratehdr.okhttp

import io.github.happyx94.ratehdr.RateLimitInfo
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ThreadLocalRandom

/**
 * Called before each wait with the request, the response being retried (its body is unread and
 * is closed after this returns), the retry number starting at 1, and the wait.
 */
public fun interface WaitListener {
    public fun onWait(request: Request, response: Response, retry: Int, wait: Duration)
}

/** Decides whether a response should be retried. */
public fun interface RetryPredicate {
    public fun shouldRetry(response: Response): Boolean
}

/**
 * An OkHttp application interceptor that retries responses with status 429 or 503, waiting as
 * long as the response headers ask (see [RateLimitInfo.waitForRetry]). When the headers give no
 * wait, or say zero, it uses capped exponential backoff with jitter.
 *
 * Add it with `OkHttpClient.Builder.addInterceptor`, not as a network interceptor, so each retry
 * is a fresh call down the chain. OkHttp itself already retries a 503 with `Retry-After: 0` once
 * before this interceptor sees the response.
 *
 * Any request whose body can be sent again is retried, POST included: no body, or a body that is
 * not one-shot. A 429 or 503 normally means the server did not act on the request, but if a
 * duplicate would hurt, send an idempotency key, narrow [Builder.retryOn], or set
 * [Builder.maxRetries] to 0. Network errors are thrown as is.
 *
 * Waits block the calling thread and count against the call timeout. A wait that would run past
 * the call timeout is not started; the response is returned instead. Cancelling the call ends a
 * pending wait with an [IOException].
 */
public class RateLimitRetryInterceptor private constructor(builder: Builder) : Interceptor {
    private val maxRetries = builder.maxRetries
    private val maxWait = builder.maxWait
    private val retryOn = builder.retryOn
    private val listener = builder.listener
    private val clock = builder.clock
    private val sleeper = builder.sleeper

    /** Same as `Builder().build()`. */
    public constructor() : this(Builder())

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val start = System.nanoTime()
        var attempt = 0
        while (true) {
            val response = chain.proceed(request)
            val retry = try {
                attempt < maxRetries && replayable(request) && retryOn.shouldRetry(response)
            } catch (t: Throwable) {
                response.close()
                throw t
            }
            if (!retry) return response

            val info = RateLimitInfo.parseLines(response.headers, clock.instant())
            val rw = info.waitForRetry()
            val stated = rw != null && info.waitFor() != null
            var wait = when {
                // The server asked for longer than we are willing to wait.
                rw != null && stated && rw > maxWait -> return response
                rw != null && !rw.isZero -> rw.plus(smallJitter(rw))
                // No usable header, or a wait of zero (Retry-After: 0, a date or reset already
                // passed). Back off anyway so retries do not fire back to back.
                else -> backoff(attempt)
            }
            if (wait > maxWait) wait = maxWait

            // Do not start a wait that would run past the call timeout; hand back the response.
            val timeout = chain.call().timeout().timeoutNanos()
            if (timeout > 0 && wait.toNanosSaturated() > timeout - (System.nanoTime() - start)) return response

            try {
                listener?.onWait(request, response, attempt + 1, wait)
            } finally {
                response.close()
            }

            sleeper.sleep(chain, wait)
            attempt++
        }
    }

    private fun replayable(request: Request): Boolean {
        val body = request.body ?: return true
        return !body.isOneShot() && !body.isDuplex()
    }

    internal fun interface Sleeper {
        fun sleep(chain: Interceptor.Chain, d: Duration)

        companion object {
            private const val SLICE_MS = 50L

            val THREAD = Sleeper { chain, d ->
                val deadline = System.nanoTime() + d.toNanosSaturated()
                while (true) {
                    if (chain.call().isCanceled()) throw IOException("Canceled")
                    val left = deadline - System.nanoTime()
                    if (left <= 0) return@Sleeper
                    try {
                        Thread.sleep(minOf(SLICE_MS, (left + 999_999) / 1_000_000))
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException("interrupted while waiting to retry").apply { initCause(e) }
                    }
                }
            }
        }
    }

    /** Configures a [RateLimitRetryInterceptor]. */
    public class Builder {
        internal var maxRetries = DEFAULT_MAX_RETRIES
        internal var maxWait: Duration = DEFAULT_MAX_WAIT
        internal var retryOn: RetryPredicate = RetryPredicate { it.code == 429 || it.code == 503 }
        internal var listener: WaitListener? = null
        internal var clock: Clock = Clock.systemUTC()
        internal var sleeper: Sleeper = Sleeper.THREAD

        /** Retries after the first attempt. Default 2; 0 disables retries. */
        public fun maxRetries(n: Int): Builder = apply {
            require(n >= 0) { "maxRetries < 0" }
            maxRetries = n
        }

        /**
         * Longest single wait. If the server asks for longer, the response is returned to the
         * caller instead. Default one minute.
         */
        public fun maxWait(d: Duration): Builder = apply {
            require(!d.isNegative && !d.isZero) { "maxWait must be positive" }
            maxWait = d
        }

        /** Decides whether a response should be retried. Default: status 429 or 503. */
        public fun retryOn(predicate: RetryPredicate): Builder = apply { retryOn = predicate }

        /** Called before each wait. */
        public fun onWait(listener: WaitListener?): Builder = apply { this.listener = listener }

        /** The clock used to resolve relative header values. For tests. */
        public fun clock(clock: Clock): Builder = apply { this.clock = clock }

        public fun build(): RateLimitRetryInterceptor = RateLimitRetryInterceptor(this)
    }

    public companion object {
        public const val DEFAULT_MAX_RETRIES: Int = 2

        @JvmField public val DEFAULT_MAX_WAIT: Duration = Duration.ofMinutes(1)

        private val BASE_DELAY: Duration = Duration.ofMillis(500)
        private val MAX_DELAY: Duration = Duration.ofSeconds(30)

        /** Delay before retry n+1 when the server gave none: base*2^n capped at 30s, upper half jittered. */
        internal fun backoff(n: Int): Duration {
            var d = MAX_DELAY
            if (n < 16) {
                val e = BASE_DELAY.multipliedBy(1L shl n)
                if (e < d) d = e
            }
            val half = d.toNanos() / 2
            return Duration.ofNanos(half + ThreadLocalRandom.current().nextLong(half + 1))
        }

        /** Spreads out clients told to wait the same amount: up to 10% of d, at most one second. */
        internal fun smallJitter(d: Duration): Duration {
            var j = d.toNanosSaturated() / 10
            if (j > 1_000_000_000L) j = 1_000_000_000L
            if (j <= 0) return Duration.ZERO
            return Duration.ofNanos(ThreadLocalRandom.current().nextLong(j + 1))
        }
    }
}

internal fun Duration.toNanosSaturated(): Long = try {
    toNanos()
} catch (ignored: ArithmeticException) {
    if (isNegative) Long.MIN_VALUE else Long.MAX_VALUE
}
