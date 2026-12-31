package io.github.happyx94.ratehdr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JavaApiTest {
    @Test
    void parseFromJava() {
        Instant now = Instant.parse("2026-12-22T02:15:00Z");
        Map<String, List<String>> headers = Map.of(
                "x-ratelimit-remaining-tokens", List.of("0"),
                "x-ratelimit-reset-tokens", List.of("20s"));
        RateLimitInfo info = RateLimitInfo.parse(headers, now);
        assertEquals(Duration.ofSeconds(20), info.waitFor());
        assertTrue(info.getSource().contains(Scheme.OPENAI));
        Limit tokens = info.find(Kind.TOKENS);
        assertEquals(0L, tokens.getRemaining());
        assertNull(tokens.getMax());
        assertTrue(tokens.isExhausted());
        assertTrue(RateLimitInfo.parse(Map.of()).isEmpty());
        RateLimitInfo discord = RateLimitInfo.parse(Map.of("X-RateLimit-Scope", List.of("global")), now);
        assertTrue(discord.isGlobal());
        assertEquals("global", discord.getScope());
    }
}
