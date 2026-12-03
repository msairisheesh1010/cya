package com.cya.adapters;

import java.time.Duration;
import java.util.List;

/** Outcome of one adapter fetch. */
public sealed interface FetchResult {

    /** The source answered 304: nothing changed since the ETag / Last-Modified we sent. */
    record NotModified() implements FetchResult {}

    /**
     * @param jobs         every job the source currently lists (or the first page(s) if {@code complete} is false)
     * @param complete     true when {@code jobs} is the full list; closed-job detection only runs on complete results
     * @param etag         validator to send next time, or null
     * @param lastModified validator to send next time, or null
     */
    record Success(List<RawJob> jobs, boolean complete, String etag, String lastModified, int httpStatus)
            implements FetchResult {
        public Success {
            jobs = List.copyOf(jobs);
        }
    }

    /**
     * @param retryable  false for permanent problems (board removed, bad config) — counts toward BROKEN
     * @param httpStatus HTTP status if a response was received, else null
     * @param retryAfter server-requested wait (429/503 Retry-After), or null
     */
    record Failure(String reason, boolean retryable, Integer httpStatus, Duration retryAfter) implements FetchResult {
        public static Failure of(String reason, boolean retryable) {
            return new Failure(reason, retryable, null, null);
        }
    }
}
