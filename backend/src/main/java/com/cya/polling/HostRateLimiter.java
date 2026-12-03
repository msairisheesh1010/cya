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

    @org.springframework.beans.factory.annotation.Autowired
    public HostRateLimiter(PollingProperties props) {
        this(props.rateLimit(), System::nanoTime, nanos -> Thread.sleep(nanos / 1_000_000, (int) (nanos % 1_000_000)));
    }

    HostRateLimiter(PollingProperties.RateLimit config, LongSupplier clock, Sleeper sleeper) {
        this.config = config;
        this.clock = clock;
        this.sleeper = sleeper;
    }

    public void acquire(String host) throws InterruptedException {
        String key = host == null ? "" : host.toLowerCase(Locale.ROOT);
        buckets.computeIfAbsent(key, h -> {
            HostLimit l = limitFor(h);
            return new TokenBucket(l.perSecond(), Math.max(1, l.burst()));
        }).acquire();
    }

    HostLimit limitFor(String host) {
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

        TokenBucket(double perSecond, int burst) {
            this.perNano = perSecond / 1e9;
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
            } finally {
                lock.unlock();
            }
            if (waitNanos > 0) sleeper.sleepNanos(waitNanos);
        }
    }
}
