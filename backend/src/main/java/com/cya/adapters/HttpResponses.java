package com.cya.adapters;

import com.cya.adapters.HttpFetcher.HttpResult;

import java.util.Optional;

/** Shared mapping of HTTP status codes to {@link FetchResult}s for JSON API adapters. */
public final class HttpResponses {

    private HttpResponses() {}

    /**
     * Returns NotModified/Failure for non-2xx responses, or empty when the body should be parsed.
     * 404/410 = board gone (permanent); 401/403 = blocked or misconfigured (permanent);
     * 408/429/5xx = transient, honoring Retry-After.
     */
    public static Optional<FetchResult> nonSuccess(HttpResult res) {
        int s = res.status();
        if (s >= 200 && s < 300) return Optional.empty();
        if (s == 304) return Optional.of(new FetchResult.NotModified());
        boolean retryable = s == 408 || s == 429 || s >= 500;
        return Optional.of(new FetchResult.Failure("HTTP " + s, retryable, s, res.retryAfter().orElse(null)));
    }

    public static FetchResult.Success success(java.util.List<RawJob> jobs, HttpResult res) {
        return new FetchResult.Success(jobs, true, res.header("etag"), res.header("last-modified"), res.status());
    }
}
