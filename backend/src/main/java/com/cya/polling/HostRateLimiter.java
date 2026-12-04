package com.cya.polling;

import com.cya.config.PollingProperties;
import com.cya.config.PollingProperties.HostLimit;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * One token bucket per host (e.g. boards-api.greenhouse.io), so thousands of sources on the same ATS
 * never exceed a polite request rate to that ATS. {@link #acquire(String)} blocks until a token is free;
 * that is cheap on virtual threads. Uses ReentrantLock rather than synchronized so a sleeping virtual
 * thread never pins its carrier.
 */
@Component
public class HostRateLimiter {

    /** Sleeps for the given nanos; swapped out in tests. */
    interface Sleeper {
        void sleepNanos(long nanos) throws InterruptedException;
    }

    private final PollingProperties.RateLimit config;
    private final LongSupplier clock;
    private final Sleeper sleeper;
    private final Map<String, TokenBucket> buckets = new ConcurrentHashMap<>();
    private final Map<String, TokenBucket> platformBuckets = new ConcurrentHashMap<>();

    /**
     * Requests granted for one host since startup.
     * @param perSecond requests / time between the first and last grant (0 with fewer than 2 requests)
     */
    public record HostStats(long requests, double perSecond, double limitPerSecond) {}

    @org.springframework.beans.factory.annotation.Autowired
    public HostRateLimiter(PollingProperties props) {
        this(props.rateLimit(), System::nanoTime, nanos -> Thread.sleep(nanos / 1_000_000, (int) (nanos % 1_000_000)));
    }

    HostRateLimiter(PollingProperties.RateLimit config, LongSupplier clock, Sleeper sleeper) {
        this.config = config;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    /**
     * Waits for the host's own bucket, then for its platform's shared bucket (if the host falls under a
     * configured platform suffix). Taking them one after the other keeps both limits exact.
     */
    public void acquire(String host) throws InterruptedException {
        String key = host == null ? "" : host.toLowerCase(Locale.ROOT);
        buckets.computeIfAbsent(key, h -> {
            HostLimit l = limitFor(h);
            return new TokenBucket(l.perSecond(), Math.max(1, l.burst()));
        }).acquire();
        String platform = platformFor(key);
        if (platform != null) {
            platformBuckets.computeIfAbsent(platform, p -> {
                HostLimit l = config.platforms().get(p);
                return new TokenBucket(l.perSecond(), Math.max(1, l.burst()));
            }).acquire();
        }
    }

    /** Measured request rate per host since startup (CLAUDE.md Phase 7: requests/sec per host). */
    public Map<String, HostStats> stats() {
        var out = new java.util.TreeMap<String, HostStats>();
        buckets.forEach((host, b) -> out.put(host, b.stats()));
        return out;
    }

    /** Measured request rate per platform (all hosts under the suffix together), keyed like "*.icims.com". */
    public Map<String, HostStats> platformStats() {
        var out = new java.util.TreeMap<String, HostStats>();
        platformBuckets.forEach((p, b) -> out.put("*" + p, b.stats()));
        return out;
    }

    /** The configured platform suffix a host belongs to (".myworkdayjobs.com"), or null. Longest match wins. */
    public String platformFor(String host) {
        if (host == null) return null;
        String h = host.toLowerCase(Locale.ROOT);
        String best = null;
        for (String suffix : config.platforms().keySet()) {
            if ((h.endsWith(suffix) || h.equals(suffix.substring(1))) && (best == null || suffix.length() > best.length())) {
                best = suffix;
            }
        }
        return best;
    }

    /** The aggregate limit of a platform suffix, or null if none is configured. */
    public HostLimit platformLimit(String suffix) {
        return suffix == null ? null : config.platforms().get(suffix);
    }

    public HostLimit limitFor(String host) {
        HostLimit exact = config.hosts().get(host);
        if (exact != null) return exact;
        for (var e : config.hosts().entrySet()) {
            if (e.getKey().startsWith(".") && host.endsWith(e.getKey())) return e.getValue();
        }
        return new HostLimit(config.defaultPerSecond(), config.defaultBurst());
    }

    final class TokenBucket {
        private final double perNano;
        private final double capacity;
        private final ReentrantLock lock = new ReentrantLock(true); // fair: FIFO among waiting pollers
        private double tokens;
        private long last;
        private final double perSecond;
        private long granted;
        private long firstGrant;
        private long lastGrant;

        TokenBucket(double perSecond, int burst) {
            this.perNano = perSecond / 1e9;
            this.perSecond = perSecond;
            this.capacity = burst;
            this.tokens = burst;
            this.last = clock.getAsLong();
        }

        /** Reserves a token, possibly going negative, then sleeps until that reservation is due. */
        void acquire() throws InterruptedException {
            long waitNanos;
            lock.lock();
            try {
                long now = clock.getAsLong();
                tokens = Math.min(capacity, tokens + (now - last) * perNano);
                last = now;
                tokens -= 1;
                waitNanos = tokens >= 0 ? 0 : (long) Math.ceil(-tokens / perNano);
                // Grant time = now + wait: the moment this request is allowed to go out.
                long grantAt = now + waitNanos;
                if (granted++ == 0) firstGrant = grantAt;
                lastGrant = Math.max(lastGrant, grantAt);
            } finally {
                lock.unlock();
            }
            if (waitNanos > 0) sleeper.sleepNanos(waitNanos);
        }

        HostStats stats() {
            lock.lock();
            try {
                double seconds = (lastGrant - firstGrant) / 1e9;
                return new HostStats(granted, granted > 1 && seconds > 0 ? (granted - 1) / seconds : 0, perSecond);
            } finally {
                lock.unlock();
            }
        }
    }
}
