package com.cya.polling;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Spaces requests so that everything sharing this pacer uses at most {@code share} of each host's limit, and of its
 * platform's aggregate limit (all Workday tenants together). Thread-safe: one pacer shared by many concurrent
 * workers (discovery validations) keeps their combined rate under the share, which per-request token buckets alone
 * don't (they allow the full limit).
 */
public class HostPacer {

    /** The pacer never slows below this share, whatever is reserved elsewhere. */
    static final double MIN_SHARE = 0.05;

    private final HostRateLimiter limiter;
    private final double share;
    private final java.util.function.ToDoubleFunction<String> reservedFor;
    private final Map<String, Long> nextAt = new ConcurrentHashMap<>();

    public HostPacer(HostRateLimiter limiter, double share) {
        this(limiter, share, group -> 0);
    }

    /**
     * @param reservedFor share of a rate-limit group (platform suffix, else host) that other work in this process
     *                    holds (FullSyncGate reservations): this pacer uses only what is left of its share
     */
    public HostPacer(HostRateLimiter limiter, double share, java.util.function.ToDoubleFunction<String> reservedFor) {
        this.limiter = limiter;
        this.share = share;
        this.reservedFor = reservedFor;
    }

    public double share() {
        return share;
    }

    /** Waits until a request to this host fits both the host's and its platform's paced rate. */
    public void pace(String host) throws InterruptedException {
        if (share >= 1.0 || host == null) return;
        String platform = limiter.platformFor(host);
        var platformLimit = platform == null ? null : limiter.platformLimit(platform);
        double effective = Math.max(MIN_SHARE, share - reservedFor.applyAsDouble(platform != null ? platform : host));
        long hostInterval = interval(limiter.limitFor(host).perSecond(), effective);
        long wait;
        synchronized (nextAt) {
            long now = System.nanoTime();
            long at = Math.max(now, nextAt.getOrDefault(host, now));
            if (platformLimit != null) at = Math.max(at, nextAt.getOrDefault("platform:" + platform, now));
            nextAt.put(host, at + hostInterval);
            if (platformLimit != null) nextAt.put("platform:" + platform, at + interval(platformLimit.perSecond(), effective));
            wait = at - now;
        }
        if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
    }

    private static long interval(double perSecond, double share) {
        return (long) (1_000_000_000L / (perSecond * share));
    }
}
