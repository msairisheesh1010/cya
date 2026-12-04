package com.cya.polling;

import com.cya.config.PollingProperties;
import com.cya.registry.PollTier;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PollTimingTest {

    static PollingProperties props() {
        return props(new PollingProperties.RateLimit(2, 2, Map.of(), Map.of()));
    }

    static PollingProperties props(PollingProperties.RateLimit rateLimit) {
        return new PollingProperties(true, Duration.ofSeconds(5), 8, Duration.ofMinutes(10),
                new PollingProperties.Tiers(Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(6)),
                0.2, Duration.ofMinutes(1), Duration.ofHours(6), 3, 3, rateLimit);
    }

    private final Instant now = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void successUsesTierIntervalWithinJitterBounds() {
        var low = new PollTiming(props(), () -> 0.0);      // -20%
        var high = new PollTiming(props(), () -> 0.9999);  // ~+20%
        assertThat(Duration.between(now, low.nextAfterSuccess(PollTier.HOT, now))).isEqualTo(Duration.ofMinutes(4));
        assertThat(Duration.between(now, high.nextAfterSuccess(PollTier.WARM, now)))
                .isBetween(Duration.ofMinutes(35), Duration.ofMinutes(36));
        var mid = new PollTiming(props(), () -> 0.5);
        assertThat(Duration.between(now, mid.nextAfterSuccess(PollTier.COLD, now))).isEqualTo(Duration.ofHours(6));
    }

    @Test
    void backoffDoublesAndCaps() {
        var t = new PollTiming(props(), () -> 0.5); // no jitter
        assertThat(t.backoff(1, null)).isEqualTo(Duration.ofMinutes(1));
        assertThat(t.backoff(2, null)).isEqualTo(Duration.ofMinutes(2));
        assertThat(t.backoff(4, null)).isEqualTo(Duration.ofMinutes(8));
        assertThat(t.backoff(30, null)).isEqualTo(Duration.ofHours(6));
    }

    @Test
    void retryAfterIsAFloor() {
        var t = new PollTiming(props(), () -> 0.5);
        assertThat(t.backoff(1, Duration.ofMinutes(15))).isEqualTo(Duration.ofMinutes(15));
        assertThat(t.backoff(4, Duration.ofSeconds(10))).isEqualTo(Duration.ofMinutes(8));
    }
}
