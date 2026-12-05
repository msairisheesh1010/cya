package com.cya.polling;

import com.cya.adapters.HttpFetcher;
import com.cya.config.PollingProperties;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Regular polls share one 80% pacer. Before, only first and full syncs were paced: a regular poll that fell back from
 * a busy full-sync slot (iCIMS: every list page plus details, 24 requests) ran at 100% of its tenant's 0.5/s bucket.
 */
class RateLimitedHttpPacingTest {

    // iCIMS-like, scaled up so the test is quick: each tenant 20/s, all tenants together 20/s; burst 20 lets an
    // unpaced fetch go as fast as the bucket allows
    private final HostRateLimiter limiter = new HostRateLimiter(new PollingProperties(false, Duration.ofSeconds(5), 4,
            Duration.ofHours(2), null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
            new PollingProperties.RateLimit(100, 100, Map.of(".icims.com", new PollingProperties.HostLimit(20, 20)),
                    Map.of(".icims.com", new PollingProperties.HostLimit(20, 20)))));

    /** Records when each request reached the network. */
    private static final class Recorder implements HttpFetcher {
        final List<Long> at = Collections.synchronizedList(new ArrayList<>());

        @Override
        public HttpResult get(URI uri, Map<String, String> headers) {
            at.add(System.nanoTime());
            return new HttpResult(200, "", Map.of());
        }

        /** Smallest gap between two consecutive requests, in ms. */
        double minGapMillis() {
            var sorted = new ArrayList<>(at);
            Collections.sort(sorted);
            long min = Long.MAX_VALUE;
            for (int i = 1; i < sorted.size(); i++) min = Math.min(min, sorted.get(i) - sorted.get(i - 1));
            return min / 1e6;
        }

        /** Time from the first to the last request, in ms. */
        double spanMillis() {
            return (Collections.max(at) - Collections.min(at)) / 1e6;
        }
    }

    // Slots are booked exactly one interval apart; a thread waking a few ms late can shorten a single gap, never the
    // span. So: every gap within jitter of the interval, and the whole span at least (n - 1) intervals.
    private static final double JITTER_MS = 8;

    private static void fetch(HttpFetcher http, String host, int requests) {
        try {
            for (int i = 0; i < requests; i++) http.get(URI.create("https://" + host + "/jobs/search?pr=" + i), Map.of());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void withoutThePollPacerAManyRequestPollRunsAtTheFullBucketRate() {
        var net = new Recorder();
        fetch(new RateLimitedHttp(net, limiter), "careers-axway.icims.com", 17);
        assertThat(net.minGapMillis()).isLessThan(10); // the burst: 100% of the host and more
    }

    @Test
    void aRegularPollThroughThePollPacerNeverGoesAboveEightyPercentOfItsHost() {
        var net = new Recorder();
        var pollPacer = new HostPacer(limiter, 0.8, g -> 0);
        fetch(new RateLimitedHttp(net, limiter, null, pollPacer), "careers-axway.icims.com", 17);
        // 80% of 20/s = 16/s: gaps of 62.5 ms, so at no moment above 80%
        assertThat(net.minGapMillis()).isGreaterThanOrEqualTo(62.5 - JITTER_MS);
        assertThat(net.spanMillis()).isGreaterThanOrEqualTo(16 * 62.5 - 1);
    }

    @Test
    void concurrentPollsOfDifferentTenantsTogetherStayUnderEightyPercentOfThePlatform() {
        var net = new Recorder();
        var pollPacer = new HostPacer(limiter, 0.8, g -> 0);
        try (var ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String host : List.of("careers-a.icims.com", "careers-b.icims.com", "careers-c.icims.com")) {
                ex.submit(() -> fetch(new RateLimitedHttp(net, limiter, null, pollPacer), host, 6));
            }
        }
        // three tenants, but one platform at 20/s: together 16/s, gaps of 62.5 ms
        assertThat(net.at).hasSize(18);
        assertThat(net.minGapMillis()).isGreaterThanOrEqualTo(62.5 - JITTER_MS);
        assertThat(net.spanMillis()).isGreaterThanOrEqualTo(17 * 62.5 - 1);
    }

    @Test
    void aGatedFullSyncKeepsItsOwnSlowerPaceToo() {
        var net = new Recorder();
        var pollPacer = new HostPacer(limiter, 0.8, g -> 0);
        var groupShare = new HostPacer(limiter, 0.4); // FullSyncGate.share: regular polls already use half the room
        fetch(new RateLimitedHttp(net, limiter, groupShare, pollPacer), "careers-axway.icims.com", 9);
        // 40% of 20/s = 8/s: gaps of 125 ms
        assertThat(net.minGapMillis()).isGreaterThanOrEqualTo(125 - JITTER_MS);
        assertThat(net.spanMillis()).isGreaterThanOrEqualTo(8 * 125 - 1);
    }

    @Test
    void validationsReservationLeavesPollsOnlyTheRest() {
        var net = new Recorder();
        var pollPacer = new HostPacer(limiter, 0.8, g -> g.equals(".icims.com") ? 0.4 : 0);
        fetch(new RateLimitedHttp(net, limiter, null, pollPacer), "careers-axway.icims.com", 9);
        // 80% - 40% reserved = 40% of 20/s = 8/s: gaps of 125 ms
        assertThat(net.minGapMillis()).isGreaterThanOrEqualTo(125 - JITTER_MS);
        assertThat(net.spanMillis()).isGreaterThanOrEqualTo(8 * 125 - 1);
    }
}
