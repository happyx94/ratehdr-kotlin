package io.github.happyx94.ratehdr.okhttp

import io.github.happyx94.ratehdr.Kind
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RateLimitRetryInterceptorTest {
    private lateinit var server: MockWebServer
    private val waits = mutableListOf<Duration>()

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterEach
    fun tearDown() {
        server.close()
    }

    private fun interceptor(configure: RateLimitRetryInterceptor.Builder.() -> Unit = {}): RateLimitRetryInterceptor =
        RateLimitRetryInterceptor.Builder().apply(configure).apply {
            sleeper = RateLimitRetryInterceptor.Sleeper { _, d -> waits.add(d) }
        }.build()

    private fun client(i: RateLimitRetryInterceptor) = OkHttpClient.Builder().addInterceptor(i).build()

    private fun get(i: RateLimitRetryInterceptor) = client(i).newCall(Request.Builder().url(server.url("/")).build()).execute()

    private fun status(code: Int, vararg headers: String): MockResponse {
        val b = MockResponse.Builder().code(code).body("body $code")
        headers.toList().chunked(2).forEach { b.addHeader(it[0], it[1]) }
        return b.build()
    }

    @Test
    fun waitsForRetryAfterThenSucceeds() {
        server.enqueue(status(429, "Retry-After", "2"))
        server.enqueue(status(200))
        val events = mutableListOf<String>()
        val i = interceptor { onWait { req, resp, retry, _ -> events.add("${req.method} ${resp.code} $retry") } }
        get(i).use {
            assertEquals(200, it.code)
            assertEquals("body 200", it.body.string())
        }
        assertEquals(2, server.requestCount)
        assertEquals(listOf("GET 429 1"), events)
        assertEquals(1, waits.size)
        assertTrue(waits[0] >= Duration.ofSeconds(2) && waits[0] <= Duration.ofMillis(2200), "${waits[0]}")
    }

    @Test
    fun givesUpAfterMaxRetries() {
        // 429, not 503: OkHttp itself retries a 503 with Retry-After: 0 once.
        repeat(3) { server.enqueue(status(429, "Retry-After", "0")) }
        get(interceptor()).use { assertEquals(429, it.code) }
        assertEquals(3, server.requestCount)
        assertEquals(2, waits.size)
        // Retry-After: 0 still backs off: 250-500ms, then 500-1000ms.
        assertTrue(waits[0] >= Duration.ofMillis(250) && waits[0] <= Duration.ofMillis(500), "${waits[0]}")
        assertTrue(waits[1] >= Duration.ofMillis(500) && waits[1] <= Duration.ofMillis(1000), "${waits[1]}")
    }

    @Test
    fun returnsResponseWhenServerAsksForTooLong() {
        server.enqueue(status(429, "Retry-After", "120"))
        get(interceptor()).use { assertEquals(429, it.code) }
        assertEquals(1, server.requestCount)
        assertEquals(emptyList<Duration>(), waits)
    }

    @Test
    fun guessedWaitIsCappedNotRefused() {
        // No bucket is exhausted, so the 10 minute reset is a guess: wait the cap instead of giving up.
        server.enqueue(status(429, "x-ratelimit-remaining-tokens", "5", "x-ratelimit-reset-tokens", "10m"))
        server.enqueue(status(200))
        get(interceptor { maxWait(Duration.ofSeconds(5)) }).use { assertEquals(200, it.code) }
        assertEquals(listOf(Duration.ofSeconds(5)), waits)
    }

    @Test
    fun earliestResetWhenNoBucketIsExhausted() {
        server.enqueue(
            status(
                429,
                "x-ratelimit-remaining-requests", "5", "x-ratelimit-reset-requests", "1s",
                "x-ratelimit-remaining-tokens", "100", "x-ratelimit-reset-tokens", "6m0s",
            ),
        )
        server.enqueue(status(200))
        get(interceptor()).use { assertEquals(200, it.code) }
        assertTrue(waits.single() >= Duration.ofSeconds(1) && waits.single() <= Duration.ofMillis(1100), "$waits")
    }

    @Test
    fun maxRetriesZeroDisables() {
        server.enqueue(status(429, "Retry-After", "1"))
        get(interceptor { maxRetries(0) }).use { assertEquals(429, it.code) }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun otherStatusesPassThrough() {
        server.enqueue(status(500, "Retry-After", "1"))
        get(interceptor()).use { assertEquals(500, it.code) }
        server.enqueue(status(200, "Retry-After", "1"))
        get(interceptor()).use { assertEquals(200, it.code) }
        assertEquals(2, server.requestCount)
        assertTrue(waits.isEmpty())
    }

    @Test
    fun customRetryOn() {
        server.enqueue(status(500, "Retry-After", "1"))
        server.enqueue(status(200))
        get(interceptor { retryOn { it.code >= 500 } }).use { assertEquals(200, it.code) }
        assertEquals(2, server.requestCount)
    }

    private class CountingBody(private val oneShot: Boolean) : RequestBody() {
        var writes = 0

        override fun contentType(): MediaType = "text/plain".toMediaType()

        override fun isOneShot(): Boolean = oneShot

        override fun writeTo(sink: BufferedSink) {
            writes++
            sink.writeUtf8("payload")
        }
    }

    private fun post(i: RateLimitRetryInterceptor, body: RequestBody) =
        client(i).newCall(Request.Builder().url(server.url("/")).post(body).build()).execute()

    @Test
    fun replayablePostIsRetried() {
        server.enqueue(status(429, "Retry-After", "1"))
        server.enqueue(status(200))
        val body = CountingBody(oneShot = false)
        post(interceptor(), body).use { assertEquals(200, it.code) }
        assertEquals(2, body.writes)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun oneShotBodyIsNotRetried() {
        server.enqueue(status(429, "Retry-After", "1"))
        val body = CountingBody(oneShot = true)
        post(interceptor(), body).use { assertEquals(429, it.code) }
        assertEquals(1, body.writes)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun waitPastCallTimeoutIsNotStarted() {
        server.enqueue(status(429, "Retry-After", "30"))
        val c = OkHttpClient.Builder().addInterceptor(interceptor()).callTimeout(Duration.ofSeconds(5)).build()
        c.newCall(Request.Builder().url(server.url("/")).build()).execute().use { assertEquals(429, it.code) }
        assertEquals(1, server.requestCount)
        assertEquals(emptyList<Duration>(), waits)
    }

    @Test
    fun cancelEndsPendingWait() {
        server.enqueue(status(429, "Retry-After", "30"))
        val i = RateLimitRetryInterceptor() // real sleeper
        val call = client(i).newCall(Request.Builder().url(server.url("/")).build())
        val pool = Executors.newSingleThreadScheduledExecutor()
        try {
            pool.schedule({ call.cancel() }, 300, TimeUnit.MILLISECONDS)
            val start = System.nanoTime()
            assertThrows<IOException> { call.execute() }
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun responseExtensionParsesHeaders() {
        server.enqueue(status(200, "anthropic-ratelimit-tokens-remaining", "900", "anthropic-ratelimit-tokens-limit", "1000"))
        OkHttpClient().newCall(Request.Builder().url(server.url("/")).build()).execute().use {
            val info = it.rateLimitInfo()
            assertEquals(900L, info.find(Kind.TOKENS)?.remaining)
            assertEquals(1000L, it.headers.rateLimitInfo().find(Kind.TOKENS)?.max)
        }
    }

    @Test
    fun backoffIsCapped() {
        repeat(100) {
            val d = RateLimitRetryInterceptor.backoff(it)
            assertTrue(d <= Duration.ofSeconds(30) && d >= Duration.ofMillis(250), "$d")
        }
    }

    @Test
    fun builderSleeperIsUsedAndDefaultIsReal() {
        // Each built interceptor keeps the sleeper its builder had; a later change to the builder
        // does not reach it.
        val b = RateLimitRetryInterceptor.Builder()
        val first = mutableListOf<Duration>()
        b.sleeper = RateLimitRetryInterceptor.Sleeper { _, d -> first.add(d) }
        val i = b.build()
        b.sleeper = RateLimitRetryInterceptor.Sleeper { _, _ -> error("not this one") }
        server.enqueue(status(429, "Retry-After", "7"))
        server.enqueue(status(200))
        get(i).use { assertEquals(200, it.code) }
        assertEquals(1, first.size)
        assertTrue(first[0] >= Duration.ofSeconds(7), "${first[0]}")
        assertTrue(RateLimitRetryInterceptor.Builder().sleeper === RateLimitRetryInterceptor.Sleeper.THREAD)
    }

    @Test
    fun threadSleeperInterruptKeepsFlag() {
        server.enqueue(status(429, "Retry-After", "30"))
        // Real sleeper. Interrupt the calling thread right before the wait starts.
        val i = RateLimitRetryInterceptor.Builder().onWait { _, _, _, _ -> Thread.currentThread().interrupt() }.build()
        val call = client(i).newCall(Request.Builder().url(server.url("/")).build())
        try {
            // Same thread on purpose; fails instead of hanging 30s if the interrupt is ignored.
            org.junit.jupiter.api.Assertions.assertTimeout(Duration.ofSeconds(5)) {
                val e = assertThrows<java.io.InterruptedIOException> { call.execute() }
                assertTrue(e.cause is InterruptedException, "${e.cause}")
                assertTrue(Thread.currentThread().isInterrupted)
            }
        } finally {
            Thread.interrupted() // clear it for the next test
        }
    }
}
