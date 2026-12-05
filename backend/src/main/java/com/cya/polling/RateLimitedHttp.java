package com.cya.polling;

import com.cya.adapters.HttpFetcher;

import java.io.IOException;
import java.net.URI;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Wraps the real HTTP client for one fetch: every request first waits for its host's token bucket and its
 * platform's shared bucket, and is counted. The count goes into poll_runs.requests, so load projections use
 * the real number of requests a poll costs (paged and per-job detail calls included), not "1 per poll".
 */
public final class RateLimitedHttp implements HttpFetcher {

    private final HttpFetcher http;
    private final HostRateLimiter limiter;
    private final AtomicInteger requests = new AtomicInteger();
    /** Paces requests below a share of the host's limit; null = the host bucket alone decides. */
    private final HostPacer pacer;
    /**
     * The process-wide pacer every poll shares (80% of each host and platform), applied after {@link #pacer} and
     * right before the token bucket, so that cap holds for everything the process sends; null = none.
     */
    private final HostPacer shared;

    public RateLimitedHttp(HttpFetcher http, HostRateLimiter limiter) {
        this(http, limiter, (HostPacer) null);
    }

    /**
     * @param maxShare at most this share of each host's limit for the requests of this wrapper. Full and baseline
     *                 syncs use 0.8 (or less, see {@link FullSyncGate#share}): a long full sync then never takes its
     *                 tenant host above 80%, and leaves room for the host's regular polls.
     */
    public RateLimitedHttp(HttpFetcher http, HostRateLimiter limiter, double maxShare) {
        this(http, limiter, maxShare >= 1.0 ? null : new HostPacer(limiter, maxShare));
    }

    /** With a pacer shared by several wrappers (concurrent discovery validations): their combined rate is paced. */
    public RateLimitedHttp(HttpFetcher http, HostRateLimiter limiter, HostPacer pacer) {
        this(http, limiter, pacer, null);
    }

    /**
     * @param pacer  this fetch's own pace (a gated full sync: its group's share), or null
     * @param shared the pacer shared by all polls of the process, or null
     */
    public RateLimitedHttp(HttpFetcher http, HostRateLimiter limiter, HostPacer pacer, HostPacer shared) {
        this.http = http;
        this.limiter = limiter;
        this.pacer = pacer;
        this.shared = shared;
    }

    private void pace(String host) throws InterruptedException {
        if (pacer != null) pacer.pace(host);
        if (shared != null) shared.pace(host);
    }

    @Override
    public HttpResult get(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        pace(uri.getHost());
        limiter.acquire(uri.getHost());
        requests.incrementAndGet();
        return http.get(uri, headers);
    }

    @Override
    public HttpResult post(URI uri, Map<String, String> headers, String jsonBody)
            throws IOException, InterruptedException {
        pace(uri.getHost());
        limiter.acquire(uri.getHost());
        requests.incrementAndGet();
        return http.post(uri, headers, jsonBody);
    }

    /** Requests sent through this wrapper so far. */
    public int requests() {
        return requests.get();
    }
}
