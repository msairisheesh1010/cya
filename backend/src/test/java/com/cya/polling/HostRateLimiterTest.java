package com.cya.polling;

import com.cya.config.PollingProperties;
import com.cya.config.PollingProperties.HostLimit;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Uses a fake clock whose "sleep" advances time, so the tests are exact and instant. */
class HostRateLimiterTest {

    private long now = 0;
    private long slept = 0;

    private HostRateLimiter limiter(double perSecond, int burst, Map<String, HostLimit> hosts) {
        return new HostRateLimiter(new PollingProperties.RateLimit(perSecond, burst, hosts), () -> now, nanos -> {
            slept += nanos;
            now += nanos;
        });
    }

    @Test
    void burstIsFreeThenRequestsAreSpacedAtTheRate() throws InterruptedException {
        var l = limiter(2.0, 2, Map.of());
        l.acquire("api.lever.co");
        l.acquire("api.lever.co");
        assertThat(slept).isZero();

        l.acquire("api.lever.co"); // 3rd within the same instant: wait 0.5s at 2 req/s
        assertThat(slept).isEqualTo(500_000_000L);
        l.acquire("api.lever.co");
        assertThat(slept).isEqualTo(1_000_000_000L);
    }

    @Test
    void hostsHaveIndependentBuckets() throws InterruptedException {
        var l = limiter(1.0, 1, Map.of());
        l.acquire("boards-api.greenhouse.io");
        l.acquire("api.ashbyhq.com");
        assertThat(slept).isZero();
    }

    @Test
    void tokensRefillOverTime() throws InterruptedException {
        var l = limiter(1.0, 1, Map.of());
        l.acquire("a.com");
        now += 1_000_000_000L; // one second passes
        l.acquire("a.com");
        assertThat(slept).isZero();
    }

    @Test
    void statsReportRequestsAndRatePerHost() throws InterruptedException {
        var l = limiter(2.0, 1, Map.of());
        for (int i = 0; i < 5; i++) l.acquire("api.lever.co");   // granted at 0, .5, 1, 1.5, 2 s
        l.acquire("api.ashbyhq.com");

        var lever = l.stats().get("api.lever.co");
        assertThat(lever.requests()).isEqualTo(5);
        assertThat(lever.perSecond()).isEqualTo(2.0);
        assertThat(lever.limitPerSecond()).isEqualTo(2.0);
        assertThat(l.stats().get("api.ashbyhq.com").perSecond()).isZero(); // one request: no rate yet
    }

    @Test
    void perHostAndSubdomainOverrides() {
        var l = limiter(2.0, 2, Map.of("api.lever.co", new HostLimit(5, 5),
                ".myworkdayjobs.com", new HostLimit(1, 1)));
        assertThat(l.limitFor("api.lever.co").perSecond()).isEqualTo(5);
        assertThat(l.limitFor("acme.wd5.myworkdayjobs.com").perSecond()).isEqualTo(1);
        assertThat(l.limitFor("other.com").perSecond()).isEqualTo(2);
    }
}
