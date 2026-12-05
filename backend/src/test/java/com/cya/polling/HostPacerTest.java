package com.cya.polling;

import com.cya.config.PollingProperties;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

class HostPacerTest {

    // every host 100/s; Workday tenants 100/s each but 50/s all together
    private final HostRateLimiter limiter = new HostRateLimiter(new PollingProperties(false, Duration.ofSeconds(5), 4,
            Duration.ofHours(2), null, 0.2, Duration.ofMinutes(1), Duration.ofHours(1), 3, 3,
            new PollingProperties.RateLimit(100, 100, Map.of(".myworkdayjobs.com", new PollingProperties.HostLimit(100, 100)),
                    Map.of(".myworkdayjobs.com", new PollingProperties.HostLimit(50, 50)))));

    private static long elapsedMillis(Runnable r) {
        long t = System.nanoTime();
        r.run();
        return (System.nanoTime() - t) / 1_000_000;
    }

    private static void calls(HostPacer pacer, int threads, int perThread, String... hosts) {
        try (var ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int t = 0; t < threads; t++) {
                int ti = t;
                ex.submit(() -> {
                    for (int i = 0; i < perThread; i++) {
                        try {
                            pacer.pace(hosts[(ti + i) % hosts.length]);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                });
            }
        }
    }

    @Test
    void concurrentCallersTogetherStayUnderTheShare() {
        // 80% of 100/s = 80/s: 40 requests from 4 threads need 39 intervals of 12.5 ms = 487 ms
        var pacer = new HostPacer(limiter, 0.8);
        long ms = elapsedMillis(() -> calls(pacer, 4, 10, "api.smartrecruiters.com"));
        assertThat(ms).isGreaterThanOrEqualTo(480);
    }

    @Test
    void differentTenantsOfOnePlatformShareThePlatformsLimit() {
        // two tenant hosts, each 80/s alone, but the platform allows 80% of 50/s = 40/s: 40 requests >= ~975 ms
        var pacer = new HostPacer(limiter, 0.8);
        long ms = elapsedMillis(() -> calls(pacer, 4, 10, "a.wd1.myworkdayjobs.com", "b.wd5.myworkdayjobs.com"));
        assertThat(ms).isGreaterThanOrEqualTo(900);
    }

    @Test
    void aReservationElsewhereLeavesThisPacerOnlyTheRest() {
        // 80% share, but validation holds 40% of api.smartrecruiters.com: 40% of 100/s = 40/s, 40 requests >= ~975 ms
        var pacer = new HostPacer(limiter, 0.8, group -> group.equals("api.smartrecruiters.com") ? 0.4 : 0);
        long ms = elapsedMillis(() -> calls(pacer, 4, 10, "api.smartrecruiters.com"));
        assertThat(ms).isGreaterThanOrEqualTo(900);
        // another group is untouched: 80/s again
        long other = elapsedMillis(() -> calls(pacer, 4, 10, "api.lever.co"));
        assertThat(other).isLessThan(800);
    }

    @Test
    void fullShareDoesNotPace() {
        var pacer = new HostPacer(limiter, 1.0);
        assertThat(elapsedMillis(() -> calls(pacer, 2, 50, "api.smartrecruiters.com"))).isLessThan(200);
    }
}
