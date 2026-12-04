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

    public RateLimitedHttp(HttpFetcher http, HostRateLimiter limiter) {
        this.http = http;
        this.limiter = limiter;
    }

    @Override
    public HttpResult get(URI uri, Map<String, String> headers) throws IOException, InterruptedException {
        limiter.acquire(uri.getHost());
        requests.incrementAndGet();
        return http.get(uri, headers);
    }

    @Override
    public HttpResult post(URI uri, Map<String, String> headers, String jsonBody)
            throws IOException, InterruptedException {
        limiter.acquire(uri.getHost());
        requests.incrementAndGet();
        return http.post(uri, headers, jsonBody);
    }

    /** Requests sent through this wrapper so far. */
    public int requests() {
        return requests.get();
    }
}
